package cn.shenji.web.model;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.sqlite.SQLiteDataSource;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.env.MockEnvironment;
import tools.jackson.databind.json.JsonMapper;

class ModelServiceTest {
    @TempDir Path home;

    private JdbcTemplate jdbc;
    private ModelService models;

    @BeforeEach
    void setup() {
        var source = new SQLiteDataSource();
        source.setUrl("jdbc:sqlite:" + home.resolve("tests.db"));
        jdbc = new JdbcTemplate(source);
        jdbc.execute("CREATE TABLE settings (key TEXT PRIMARY KEY, value TEXT NOT NULL)");
        var catalog = new ModelCatalog(jdbc, new MockEnvironment(), new LocalModelSecrets(home.toString()));
        models = new ModelService(jdbc, new LocalMockModel(), catalog);
    }

    @Test
    void preservesButDoesNotExposeStoredKeyAndClearsOnEndpointChange() {
        String key = "synthetic-model-key";
        var info = models.save("review", config("https://fake.example", key));
        assertThat(info.apiKeyConfigured()).isTrue();
        assertThat(jdbc.queryForObject("SELECT value FROM settings", String.class)).doesNotContain(key);
        assertThat(new JsonMapper().writeValueAsString(info)).doesNotContain(key);
        assertThat(models.save("review", config("https://fake.example", null)).apiKeyConfigured()).isTrue();
        assertThat(models.save("review", config("https://other.example", null)).apiKeyConfigured()).isFalse();
        assertThat(models.defaultId()).isEqualTo(ModelService.LOCAL_ID);
    }

    @Test
    void deepSeekUsesConfiguredKeyAndHonestNativeEffort() throws IOException {
        var authorization = new AtomicReference<String>();
        var body = new AtomicReference<String>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat/completions", exchange -> {
            authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            body.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            byte[] reply = """
                    {"id":"fake","object":"chat.completion","model":"fixture","created":1,
                    "choices":[{"index":0,"message":{"role":"assistant","content":"OK"},"finish_reason":"stop"}]}
                    """.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, reply.length);
            try (var response = exchange.getResponseBody()) {
                response.write(reply);
            }
        });
        server.start();
        try {
            models.save("review", config("http://127.0.0.1:" + server.getAddress().getPort(), "synthetic-key"));
            assertThat(models.answer("review", "Synthetic health check", "高")).isEqualTo("OK");
            assertThat(authorization.get()).isEqualTo("Bearer synthetic-key");
            var request = new JsonMapper().readTree(body.get());
            assertThat(request.path("model").asText()).isEqualTo("fixture");
            assertThat(request.path("thinking").path("type").asText()).isEqualTo("enabled");
            assertThat(request.path("reasoning_effort").asText()).isEqualTo("max");
            assertThat(models.resolveMode("review", "中").reasoningEffort()).isEqualTo("high");
            assertThat(models.resolveMode("review", "超级").subagents()).isTrue();
            assertThat(models.resolveMode("review", "低").thinking()).isFalse();
        } finally {
            server.stop(0);
        }
    }

    @Test
    void localStreamReturnsMessageAndDoesNotClaimProviderThinking() {
        var text = new ArrayList<String>();
        var usage = new ArrayList<ModelService.TokenUsage>();
        var message = models.agentTurn(ModelService.LOCAL_ID, List.of(new UserMessage("测试")), List.of(),
                "超级", text::add, usage::add);
        assertThat(text).containsExactly(message.getText());
        assertThat(usage).isEmpty();
        assertThat(models.resolveMode(ModelService.LOCAL_ID, "超级").thinking()).isFalse();
    }

    @Test
    void deepSeekStreamingPreservesReasoningForToolReplayWithoutDisplayingIt() throws IOException {
        var bodies = new ArrayList<String>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat/completions", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            int round;
            synchronized (bodies) {
                bodies.add(body);
                round = bodies.size();
            }
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            String events = round == 1 ? """
                    data: {"id":"first","model":"fixture","object":"chat.completion.chunk","created":1,"choices":[{"index":0,"delta":{"role":"assistant","reasoning_content":"hidden-note"},"finish_reason":null}]}

                    data: {"id":"first","model":"fixture","object":"chat.completion.chunk","created":1,"choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"id":"fixture-tool-1","type":"function","function":{"name":"check","arguments":"{}"}}]},"finish_reason":null}]}

                    data: {"id":"first","model":"fixture","object":"chat.completion.chunk","created":1,"choices":[{"index":0,"delta":{},"finish_reason":"tool_calls"}],"usage":{"prompt_tokens":9,"completion_tokens":4,"total_tokens":13}}

                    data: [DONE]

                    """ : """
                    data: {"id":"second","model":"fixture","object":"chat.completion.chunk","created":1,"choices":[{"index":0,"delta":{"role":"assistant","content":"完成"},"finish_reason":null}]}

                    data: {"id":"second","model":"fixture","object":"chat.completion.chunk","created":1,"choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}

                    data: [DONE]

                    """;
            byte[] bytes = events.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            try (var response = exchange.getResponseBody()) {
                response.write(bytes);
            }
        });
        server.start();
        try {
            models.save("review", config("http://127.0.0.1:" + server.getAddress().getPort(), "synthetic-key"));
            var callback = new org.springframework.ai.tool.ToolCallback() {
                public org.springframework.ai.tool.definition.ToolDefinition getToolDefinition() {
                    return org.springframework.ai.tool.definition.ToolDefinition.builder().name("check")
                            .description("Synthetic check").inputSchema("{\"type\":\"object\"}").build();
                }

                public String call(String input) {
                    throw new AssertionError("the provider API must not execute tools");
                }
            };
            var text = new ArrayList<String>();
            var usage = new ArrayList<ModelService.TokenUsage>();
            var user = new UserMessage("Synthetic model run");
            var first = models.agentTurn("review", List.of(user), List.of(callback), "medium", text::add, usage::add);
            assertThat(first.getToolCalls()).hasSize(1);
            assertThat(first.getToolCalls().get(0).id()).isEqualTo("fixture-tool-1");
            assertThat(first.getReasoning()).hasSize(1);
            assertThat(text).isEmpty();
            var tool = org.springframework.ai.chat.messages.ToolResponseMessage.builder().responses(List.of(
                    new org.springframework.ai.chat.messages.ToolResponseMessage.ToolResponse(
                            "fixture-tool-1", "check", "{}"))).build();
            assertThat(usage).containsExactly(new ModelService.TokenUsage(9, 4, 13));
            var second = models.agentTurn("review", List.of(user, first, tool), List.of(callback), "medium",
                    text::add, usage::add);
            assertThat(second.getText()).isEqualTo("完成");
            assertThat(text).containsExactly("完成");
            assertThat(usage).containsExactly(new ModelService.TokenUsage(9, 4, 13));
            var replayed = new JsonMapper().readTree(bodies.get(1));
            assertThat(replayed.path("messages").get(1).path("reasoning_content").asText()).isEqualTo("hidden-note");
            assertThat(replayed.path("messages").get(2).path("tool_call_id").asText()).isEqualTo("fixture-tool-1");
        } finally {
            server.stop(0);
        }
    }


    @Test
    void routesCompatibleModelsToTheirConfiguredEndpoint() throws IOException {
        var authorization = new AtomicReference<String>();
        var body = new AtomicReference<String>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            body.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            boolean streaming = new JsonMapper().readTree(body.get()).path("stream").asBoolean();
            exchange.getResponseHeaders().set("Content-Type", streaming ? "text/event-stream" : "application/json");
            String payload = streaming ? """
                    data: {"id":"fixture","object":"chat.completion.chunk","model":"custom-fixture","created":1,"choices":[{"index":0,"delta":{"role":"assistant","content":"OK"},"finish_reason":null}]}

                    data: {"id":"fixture","object":"chat.completion.chunk","model":"custom-fixture","created":1,"choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}

                    data: {"id":"fixture","object":"chat.completion.chunk","model":"custom-fixture","created":1,"choices":[],"usage":{"prompt_tokens":5,"completion_tokens":1,"total_tokens":6}}

                    data: [DONE]

                    """ : """
                    {"id":"fixture","object":"chat.completion","model":"custom-fixture","created":1,
                    "choices":[{"index":0,"message":{"role":"assistant","content":"OK"},"finish_reason":"stop",
                    "logprobs":null}],"usage":{"prompt_tokens":5,"completion_tokens":1,"total_tokens":6}}
                    """;
            byte[] reply = payload.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, reply.length);
            try (var response = exchange.getResponseBody()) {
                response.write(reply);
            }
        });
        server.start();
        try {
            String endpoint = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
            models.save("compatible", new ModelService.ModelInput("兼容模型", "openai-compatible", "custom-fixture",
                    endpoint, "synthetic-compatible-key", true, true));
            assertThat(models.answer("compatible", "Synthetic health check", "medium")).isEqualTo("OK");
            assertThat(authorization.get()).isEqualTo("Bearer synthetic-compatible-key");
            var request = new JsonMapper().readTree(body.get());
            assertThat(request.path("model").asText()).isEqualTo("custom-fixture");
            assertThat(request.path("enable_thinking").asBoolean()).isTrue();
            assertThat(request.path("reasoning_effort").asText()).isEqualTo("medium");
            var usage = new ArrayList<ModelService.TokenUsage>();
            var answer = models.agentTurn("compatible", List.of(new UserMessage("Synthetic streaming test")),
                    List.of(), "medium", null, usage::add);
            assertThat(answer.getText()).isEqualTo("OK");
            assertThat(usage).containsExactly(new ModelService.TokenUsage(5, 1, 6));
            request = new JsonMapper().readTree(body.get());
            assertThat(request.path("stream_options").path("include_usage").asBoolean()).isTrue();
        } finally {
            server.stop(0);
        }
    }


    private ModelService.ModelInput config(String baseUrl, String key) {
        return new ModelService.ModelInput("模拟供应商", "deepseek", "fixture", baseUrl, key, true, true);
    }

    @Test
    void discoversModelsAndStreamsResponsesWithConfiguredLimits() throws IOException {
        var requests = new java.util.concurrent.CopyOnWriteArrayList<tools.jackson.databind.JsonNode>();
        var json = new JsonMapper();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/models", exchange -> {
            assertThat(exchange.getRequestHeaders().getFirst("Authorization")).isEqualTo("Bearer responses-fixture");
            writeFixture(exchange, "application/json", """
                    {"data":[{"id":"fixture-response","name":"Test profile"},{"id":"fixture-response"}]}
                    """);
        });
        server.createContext("/v1/responses", exchange -> {
            var input = json.readTree(exchange.getRequestBody());
            requests.add(input);
            if (!input.path("stream").asBoolean()) {
                writeFixture(exchange, "application/json", """
                        {"status":"completed","output":[{"type":"message","content":[{"type":"output_text","text":"OK"}]}]}
                        """);
            } else if (requests.size() == 2) {
                writeFixture(exchange, "text/event-stream", """
                        data: {"type":"response.completed","response":{"status":"completed","output":[{"type":"function_call","call_id":"source-check","name":"check","arguments":"{}"}],"usage":{"input_tokens":8,"output_tokens":3,"total_tokens":11}}}

                        """);
            } else {
                writeFixture(exchange, "text/event-stream", """
                        data: {"type":"response.output_text.delta","delta":"结果"}

                        data: {"type":"response.completed","response":{"status":"completed","output":[{"type":"message","content":[{"type":"output_text","text":"结果"}]}],"usage":{"input_tokens":12,"output_tokens":4,"total_tokens":16}}}

                        """);
            }
        });
        server.start();
        try {
            String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
            var input = new ModelService.ModelInput("Responses 测试档案", "openai-compatible", "fixture-response",
                    url, "responses-fixture", false, false, 512, .1, 10, 2048, "responses/v1", "测试");
            assertThat(models.discover("responses-test", input)).containsExactly(new ModelService.RemoteModel("fixture-response", "Test profile"));
            assertThat(models.list()).noneMatch(profile -> profile.id().equals("responses-test"));
            var saved = models.save("responses-test", input);
            assertThat(saved.protocol()).isEqualTo("responses/v1");
            assertThat(json.writeValueAsString(saved)).doesNotContain("responses-fixture");
            assertThat(models.answer(saved.id(), "Synthetic probe")).isEqualTo("OK");
            assertThat(requests.get(0).path("max_output_tokens").asInt()).isEqualTo(512);
            assertThat(requests.get(0).path("temperature").asDouble()).isEqualTo(.1);
            assertThat(requests.get(0).path("store").asBoolean()).isFalse();
            var user = new UserMessage("Run one source check");
            var call = models.agentTurn(saved.id(), List.of(user), List.of(), "low", null);
            assertThat(call.getToolCalls().get(0).id()).isEqualTo("source-check");
            var result = org.springframework.ai.chat.messages.ToolResponseMessage.builder().responses(List.of(
                    new org.springframework.ai.chat.messages.ToolResponseMessage.ToolResponse("source-check", "check", "{}"))).build();
            var visible = new ArrayList<String>();
            var usage = new ArrayList<ModelService.TokenUsage>();
            var finalAnswer = models.agentTurn(saved.id(), List.of(user, call, result), List.of(), "low", visible::add, usage::add);
            assertThat(finalAnswer.getText()).isEqualTo("结果");
            assertThat(visible).containsExactly("结果");
            assertThat(usage).containsExactly(new ModelService.TokenUsage(12, 4, 16));
            assertThat(requests.get(2).path("input").get(2).path("call_id").asText()).isEqualTo("source-check");
        } finally {
            server.stop(0);
        }
    }

    private static void writeFixture(com.sun.net.httpserver.HttpExchange exchange, String contentType, String text) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", contentType);
        byte[] encoded = text.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(200, encoded.length);
        try (var reply = exchange.getResponseBody()) { reply.write(encoded); }
    }
}
