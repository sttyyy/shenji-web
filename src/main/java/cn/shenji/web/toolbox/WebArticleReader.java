package cn.shenji.web.toolbox;

import static cn.shenji.web.toolbox.SpecialistToolbox.rows;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.jsoup.Jsoup;
import org.springframework.core.env.Environment;

final class WebArticleReader {
    private final Set<String> hosts;
    WebArticleReader(Environment environment) {
        hosts = Arrays.stream(environment.getProperty("SHENJI_WEB_FETCH_HOSTS",
                        "www.audit.gov.cn,www.gov.cn,www.mof.gov.cn,www.stats.gov.cn").split(","))
                .map(String::strip).map(value -> value.toLowerCase(Locale.ROOT))
                .filter(host -> !host.isBlank()).collect(Collectors.toUnmodifiableSet());
    }
    Set<String> hosts() { return hosts; }

    URI validate(String target) {
        URI uri;
        try { uri = URI.create(target); }
        catch (IllegalArgumentException failure) { throw new IllegalArgumentException("请填写获准的 HTTPS 网页地址"); }
        if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null
                || !hosts.contains(uri.getHost().toLowerCase(Locale.ROOT)) || uri.getRawUserInfo() != null
                || uri.getRawFragment() != null || uri.getRawQuery() != null || uri.getPort() != -1 && uri.getPort() != 443) {
            throw new IllegalArgumentException("请输入设置中已批准的 HTTPS 站点页面地址，移除登录、查询和锚点参数");
        }
        return uri;
    }

    SpecialistToolbox.Result read(String submitted) throws IOException {
        URI uri = validate(submitted);
        var connection = (HttpURLConnection) uri.toURL().openConnection();
        try {
            connection.setConnectTimeout(8_000);
            connection.setReadTimeout(8_000);
            connection.setInstanceFollowRedirects(false);
            connection.setRequestProperty("Accept", "text/html, application/xhtml+xml, text/plain");
            connection.setRequestProperty("User-Agent", "Shenji Audit Workbench/1");
            if (connection.getResponseCode() != 200) throw new IllegalArgumentException("网页未返回可读取正文，请核对完整发布地址与站点状态");
            String type = connection.getContentType();
            if (type == null || !type.matches("(?i)^(text/html|application/xhtml\\+xml|text/plain)(?:;.*)?$"))
                throw new IllegalArgumentException("该页面返回的格式不属于可读取正文");
            byte[] content;
            try (var stream = connection.getInputStream()) { content = stream.readNBytes(2_000_001); }
            if (content.length > 2_000_000) throw new IllegalArgumentException("页面超过 2 MB，请提供正文文件");
            var page = Jsoup.parse(new java.io.ByteArrayInputStream(content), null, uri.toString());
            page.select("script,style,nav,footer,header,aside,noscript,iframe,form,[hidden]").remove();
            var main = page.selectFirst("article,main,[role=main],.article-content,.TRS_Editor,#UCAP-CONTENT");
            String text = (main == null ? page.body() : main).wholeText().strip();
            if (text.isBlank()) throw new IllegalArgumentException("当前页没有可读取正文，请下载发布文件再取证");
            String excerpt = text.substring(0, Math.min(50_000, text.length()));
            String now = Instant.now().toString();
            return new SpecialistToolbox.Result(rows("来源 URL", uri.toASCIIString(), "网页标题", page.title(),
                    "取证时间（UTC）", now, "正文 SHA-256", DocumentTools.hash(excerpt), "正文截断", text.length() > excerpt.length()),
                    Map.of("正文证据", List.of(rows("来源 URL", uri.toASCIIString(), "取证时间（UTC）", now,
                            "摘录", excerpt.substring(0, Math.min(1500, excerpt.length()))))),
                    List.of(new SpecialistToolbox.Artifact("网页正文.txt", (uri + "\n" + now + "\n\n" + excerpt)
                            .getBytes(StandardCharsets.UTF_8))));
        } finally { connection.disconnect(); }
    }
}
