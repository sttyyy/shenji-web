package cn.shenji.web.search;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.util.HtmlUtils;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@Service
public class WebSearchService {
    private static final URI BRAVE = URI.create("https://api.search.brave.com/res/v1/web/search");
    private static final Duration TIMEOUT = Duration.ofSeconds(8);
    private static final int MAX_RESPONSE = 1024 * 1024;
    private static final int MAX_HITS = 20;
    private static final Set<String> LOCAL_HOSTS = Set.of("localhost", "127.0.0.1", "[::1]");
    private static final Set<String> PRIVATE_SUFFIXES = Set.of("local", "localhost", "localdomain", "internal", "intranet",
            "lan", "corp", "home", "test", "invalid", "example", "onion", "arpa");
    private static final Pattern SPACES = Pattern.compile("(?U)\\s+");
    private static final Pattern TAGS = Pattern.compile("<[^<>]{1,512}>");
    private static final Pattern CONTROLS = Pattern.compile("[\\p{Cc}\\p{Cf}&&[^\\r\\n\\t]]");
    private final JsonMapper json = new JsonMapper();
    private final HttpClient http;
    private final Duration timeout;
    private final Config config;

    @Autowired
    public WebSearchService(Environment environment) {
        this(environment.getProperty("SHENJI_BRAVE_SEARCH_API_KEY"), environment.getProperty("SHENJI_SEARXNG_URL"),
                BRAVE, HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3))
                        .followRedirects(HttpClient.Redirect.NEVER).build(), TIMEOUT);
    }

    WebSearchService(String braveKey, String searxngUrl, URI braveUrl, HttpClient http, Duration timeout) {
        this.http = http;
        this.timeout = timeout;
        this.config = configure(braveKey, searxngUrl, braveUrl);
    }

    public boolean available() { return config.endpoint() != null; }

    public String provider() { return config.provider(); }

    public List<Hit> search(String query, int limit) {
        String text = searchQuery(query);
        if (limit < 1 || limit > MAX_HITS) throw new IllegalArgumentException("联网检索结果数应为 1 至 20");
        if (!available()) throw failure(HttpStatus.CONFLICT, config.problem());
        HttpRequest request = searchRequest(text, limit);
        var exchange = http.sendAsync(request, received -> new LimitedBody());
        HttpResponse<byte[]> response;
        try {
            response = exchange.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException failure) {
            exchange.cancel(true);
            throw failure(HttpStatus.GATEWAY_TIMEOUT, "搜索服务响应超时");
        } catch (InterruptedException failure) {
            exchange.cancel(true);
            Thread.currentThread().interrupt();
            throw failure(HttpStatus.BAD_GATEWAY, "联网检索已中断");
        } catch (ExecutionException failure) {
            if (failure.getCause() instanceof HttpTimeoutException) {
                throw failure(HttpStatus.GATEWAY_TIMEOUT, "搜索服务响应超时");
            }
            throw failure(HttpStatus.BAD_GATEWAY, "无法读取搜索服务的响应");
        }
        if (response.statusCode() != 200) throw upstreamError(response.statusCode());
        return searchHits(response.body(), limit);
    }

    private HttpRequest searchRequest(String query, int limit) {
        var request = HttpRequest.newBuilder(config.endpoint()).timeout(timeout).header("Accept", "application/json");
        if (config.provider().equals("brave")) {
            boolean han = query.codePoints().anyMatch(codePoint -> Character.UnicodeScript.of(codePoint) == Character.UnicodeScript.HAN);
            String body = json.writeValueAsString(Map.of("q", query, "count", limit,
                    "country", "ALL", "text_decorations", false, "result_filter", List.of("web"),
                    "search_lang", han ? "zh-hans" : "en", "ui_lang", han ? "zh-CN" : "en-US"));
            return request.header("Content-Type", "application/json").header("X-Subscription-Token", config.key())
                    .POST(HttpRequest.BodyPublishers.ofString(body)).build();
        }
        String body = "q=" + URLEncoder.encode(query, StandardCharsets.UTF_8) + "&format=json&categories=general";
        return request.header("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
    }

    private List<Hit> searchHits(byte[] bytes, int limit) {
        JsonNode payload;
        try {
            payload = json.readTree(bytes);
        } catch (RuntimeException malformed) {
            throw failure(HttpStatus.BAD_GATEWAY, "搜索服务未返回有效的 JSON");
        }
        if (payload == null || !payload.isObject() || payload.has("error")) {
            throw failure(HttpStatus.BAD_GATEWAY, "搜索服务返回了错误的结果格式");
        }
        boolean brave = config.provider().equals("brave");
        if (brave && !payload.has("web") && payload.path("query").isObject()) return List.of();
        JsonNode results = brave ? payload.path("web").path("results") : payload.path("results");
        if (!results.isArray()) throw failure(HttpStatus.BAD_GATEWAY, "搜索服务返回了错误的结果格式");
        var links = new HashSet<URI>();
        var hits = new ArrayList<Hit>();
        for (JsonNode result : results) {
            String rawUrl = result.path("url").asString("").strip();
            if (config.key() != null && rawUrl.contains(config.key())) continue;
            URI link = publicLink(rawUrl);
            if (link == null || !links.add(link)) continue;
            String title = plainText(result.path("title").asString(""), 250);
            String snippet = plainText(result.path(brave ? "description" : "content").asString(""), 800);
            hits.add(new Hit(title.isEmpty() ? link.getHost() : title, link.toASCIIString(), snippet));
            if (hits.size() == limit) break;
        }
        return List.copyOf(hits);
    }

    private String plainText(String raw, int limit) {
        String cleaned = config.key() == null ? raw : raw.replace(config.key(), "");
        String text = cleaned.substring(0, Math.min(cleaned.length(), limit * 8));
        text = TAGS.matcher(HtmlUtils.htmlUnescape(text)).replaceAll(" ");
        if (config.key() != null) text = text.replace(config.key(), "");
        text = SPACES.matcher(CONTROLS.matcher(text).replaceAll("")).replaceAll(" ").strip();
        return text.substring(0, text.offsetByCodePoints(0, Math.min(limit, text.codePointCount(0, text.length()))));
    }

    private static URI publicLink(String value) {
        if (value.isEmpty() || value.length() > 2_048) return null;
        URI uri;
        try { uri = URI.create(value); } catch (IllegalArgumentException invalid) { return null; }
        if (!("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))
                || uri.getHost() == null || uri.getUserInfo() != null || uri.getPort() == 0 || uri.getPort() > 65_535) return null;
        String host = uri.getHost().toLowerCase(Locale.ROOT).replaceFirst("\\.$", "");
        int dot = host.lastIndexOf('.');
        if (dot < 1) return null;
        String suffix = host.substring(dot + 1);
        if (!suffix.matches("[a-z]{2,63}|xn--[a-z0-9-]{2,59}") || PRIVATE_SUFFIXES.contains(suffix)) return null;
        return uri.normalize();
    }

    private static Config configure(String braveReference, String searxngReference, URI braveUrl) {
        if (braveReference != null && !braveReference.isBlank()) {
            String key = braveReference.strip();
            if (!key.matches("[\\x21-\\x7e]{1,512}")) return disabled("Brave Search 凭据格式无效");
            return new Config("brave", braveUrl, key, null);
        }
        if (searxngReference != null && !searxngReference.isBlank()) {
            try {
                URI url = URI.create(searxngReference.strip());
                String host = url.getHost();
                if (host != null && url.getUserInfo() == null && url.getQuery() == null && url.getFragment() == null
                        && url.getPort() != 0 && url.getPort() <= 65_535
                        && ("https".equalsIgnoreCase(url.getScheme()) || ("http".equalsIgnoreCase(url.getScheme())
                        && LOCAL_HOSTS.contains(host.toLowerCase(Locale.ROOT))))) {
                    String path = url.getRawPath().replaceFirst("/+$", "");
                    if (!path.endsWith("/search")) path += "/search";
                    return new Config("searxng", URI.create(url.getScheme() + "://" + url.getRawAuthority() + path), null, null);
                }
            } catch (IllegalArgumentException invalid) {
                // Keep the rest of the workbench usable when a provider is misconfigured.
            }
            return disabled("SearXNG 地址须为 HTTPS 或本机 HTTP，且不含凭据、查询参数和片段");
        }
        return disabled("联网检索未配置，请设置 SHENJI_BRAVE_SEARCH_API_KEY 或 SHENJI_SEARXNG_URL");
    }

    private static String searchQuery(String query) {
        if (query == null || query.length() > 2400) throw new IllegalArgumentException("检索词应为 1 至 600 个字符");
        String text = SPACES.matcher(query).replaceAll(" ").strip();
        if (text.isEmpty() || text.codePointCount(0, text.length()) > 600 || text.split(" ").length > 75
                || CONTROLS.matcher(text).find()) {
            throw new IllegalArgumentException("检索词应为 1 至 600 个字符，最多 75 个词");
        }
        return text;
    }

    private static Config disabled(String reason) { return new Config("none", null, null, reason); }

    private static ResponseStatusException upstreamError(int status) {
        if (status == 401 || status == 403) return failure(HttpStatus.BAD_GATEWAY, "搜索服务拒绝请求，请检查凭据或 JSON 接口权限");
        if (status == 429) return failure(HttpStatus.SERVICE_UNAVAILABLE, "搜索服务暂时受配额或频率限制");
        return failure(HttpStatus.BAD_GATEWAY, "搜索服务返回异常状态");
    }

    private static ResponseStatusException failure(HttpStatus status, String message) {
        return new ResponseStatusException(status, message);
    }

    private record Config(String provider, URI endpoint, String key, String problem) {}

    public record Hit(String title, String url, String snippet) {}

    private static class LimitedBody implements HttpResponse.BodySubscriber<byte[]> {
        private final CompletableFuture<byte[]> body = new CompletableFuture<>();
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        private Flow.Subscription subscription;

        @Override public CompletionStage<byte[]> getBody() { return body; }

        @Override public void onSubscribe(Flow.Subscription subscription) {
            this.subscription = subscription;
            subscription.request(1);
        }

        @Override public void onNext(List<ByteBuffer> buffers) {
            for (ByteBuffer buffer : buffers) {
                if (buffer.remaining() > MAX_RESPONSE - bytes.size()) {
                    subscription.cancel();
                    body.completeExceptionally(new IOException("Search response exceeds size limit"));
                    return;
                }
                byte[] chunk = new byte[buffer.remaining()];
                buffer.get(chunk);
                bytes.writeBytes(chunk);
            }
            subscription.request(1);
        }

        @Override public void onError(Throwable error) { body.completeExceptionally(error); }
        @Override public void onComplete() { body.complete(bytes.toByteArray()); }
    }
}
