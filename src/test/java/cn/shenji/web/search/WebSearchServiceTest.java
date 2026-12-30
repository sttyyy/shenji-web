package cn.shenji.web.search;

import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;

class WebSearchServiceTest {
    private static final JsonMapper JSON = new JsonMapper();
    private static final String TEST_KEY = "fixture-secret-do-not-return";
    private final HttpClient transport = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
    private HttpServer server;
    private String base;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        base = "http://127.0.0.1:" + server.getAddress().getPort();
        server.start();
    }

    @AfterEach
    void stop() { server.stop(0); }

    @Test
    void braveUsesOfficialPayloadAndFiltersCitations() {
        var credential = new AtomicReference<String>();
        var requestBody = new AtomicReference<String>();
        var method = new AtomicReference<String>();
        server.createContext("/brave", exchange -> {
            credential.set(exchange.getRequestHeaders().getFirst("X-Subscription-Token"));
            method.set(exchange.getRequestMethod());
            requestBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            respond(exchange, 200, """
                    {"web":{"results":[
                        {"title":"非法协议","url":"javascript:alert(0)"},
                        {"title":"本机","url":"http://127.0.0.1/secret"},
                        {"title":"内网","url":"https://audit.internal/files"},
                        {"title":"账号前缀","url":"https://user@www.gov.cn/policy"},
                        {"title":"<strong>审计</strong> &amp; 规章","url":"https://www.gov.cn/policy#a","description":"政策片段 fixture-secret-do-not-return"},
                        {"title":"同一链接","url":"https://WWW.GOV.CN/policy#a"},
                        {"url":"http://example.org/second","description":"另一来源"},
                        {"title":"第三项","url":"https://example.net/third"}
                    ]}}
                    """);
        });
        var service = service(TEST_KEY, base, Duration.ofSeconds(5));
        assertTrue(service.available());
        assertEquals("brave", service.provider());
        var results = service.search("  财务\n审计 法规 ", 2);
        assertEquals("POST", method.get());
        assertEquals(TEST_KEY, credential.get());
        var request = JSON.readTree(requestBody.get());
        assertEquals("财务 审计 法规", request.path("q").asString());
        assertEquals(2, request.path("count").asInt());
        assertEquals("zh-hans", request.path("search_lang").asString());
        assertEquals("zh-CN", request.path("ui_lang").asString());
        assertFalse(request.path("text_decorations").asBoolean(true));
        assertEquals(List.of(new WebSearchService.Hit("审计 & 规章", "https://www.gov.cn/policy#a", "政策片段"),
                new WebSearchService.Hit("example.org", "http://example.org/second", "另一来源")), results);
    }

    @Test
    void searxngUsesExplicitEndpointWithoutBraveCredentials() {
        var parameters = new AtomicReference<String>();
        var token = new AtomicReference<String>();
        server.createContext("/search-site/search", exchange -> {
            parameters.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            token.set(exchange.getRequestHeaders().getFirst("X-Subscription-Token"));
            respond(exchange, 200, """
                    {"results":[{"title":"摘录","url":"https://example.org/q","content":"<em>来源</em>文字"}]}
                    """);
        });
        var service = service("", base + "/search-site/", Duration.ofSeconds(5));
        assertEquals("searxng", service.provider());
        assertEquals("来源 文字", service.search("audit & policy", 10).get(0).snippet());
        assertEquals("q=audit+%26+policy&format=json&categories=general", parameters.get());
        assertNull(token.get());
    }

    @Test
    void rejectsInvalidRequestsBeforeCallingAProvider() {
        var hits = new AtomicInteger();
        server.createContext("/brave", exchange -> {
            hits.incrementAndGet();
            respond(exchange, 200, "{}");
        });
        var noProvider = service(null, null, Duration.ofSeconds(5));
        assertFalse(noProvider.available());
        assertEquals("none", noProvider.provider());
        assertEquals(HttpStatus.CONFLICT, status(() -> noProvider.search("审计", 1)));
        assertFalse(service(null, "http://example.org", Duration.ofSeconds(5)).available());
        assertFalse(service(null, "https://name:password@example.org/search", Duration.ofSeconds(5)).available());
        assertFalse(service("bad\nkey", null, Duration.ofSeconds(5)).available());
        var service = service(TEST_KEY, null, Duration.ofSeconds(5));
        assertThrows(IllegalArgumentException.class, () -> service.search(" ", 2));
        assertThrows(IllegalArgumentException.class, () -> service.search("词".repeat(601), 2));
        assertThrows(IllegalArgumentException.class, () -> service.search("a ".repeat(76), 2));
        assertThrows(IllegalArgumentException.class, () -> service.search("审计", 21));
        assertEquals(0, hits.get());
    }

    @Test
    void capsBodiesAndReportsProviderErrorsWithoutReadingOutputIntoMessages() {
        server.createContext("/brave", exchange -> respond(exchange, 401, TEST_KEY));
        server.createContext("/large/search", exchange -> respond(exchange, 200, "x".repeat(1024 * 1024 + 1)));
        var result = assertThrows(ResponseStatusException.class,
                () -> service(TEST_KEY, null, Duration.ofSeconds(5)).search("政策", 1));
        assertEquals(HttpStatus.BAD_GATEWAY, result.getStatusCode());
        assertFalse(result.getMessage().contains(TEST_KEY));
        assertEquals(HttpStatus.BAD_GATEWAY,
                status(() -> service(null, base + "/large", Duration.ofSeconds(5)).search("政策", 1)));
    }

    @Test
    void deadlineIncludesReadingTheBody() {
        var released = new CountDownLatch(1);
        server.createContext("/brave", exchange -> {
            try (exchange) {
                exchange.sendResponseHeaders(200, 0);
                exchange.getResponseBody().write('{');
                exchange.getResponseBody().flush();
                try { released.await(3, TimeUnit.SECONDS); }
                catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
            }
        });
        try {
            assertEquals(HttpStatus.GATEWAY_TIMEOUT,
                    status(() -> service(TEST_KEY, null, Duration.ofMillis(500)).search("法规", 1)));
        } finally {
            released.countDown();
        }
    }

    private WebSearchService service(String key, String searxng, Duration timeout) {
        return new WebSearchService(key, searxng, URI.create(base + "/brave"), transport, timeout);
    }

    private static HttpStatus status(Runnable action) {
        return HttpStatus.valueOf(assertThrows(ResponseStatusException.class, action::run).getStatusCode().value());
    }

    private static void respond(HttpExchange exchange, int code, String payload) throws IOException {
        try (exchange) {
            byte[] bytes = payload.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(code, bytes.length);
            exchange.getResponseBody().write(bytes);
        }
    }
}
