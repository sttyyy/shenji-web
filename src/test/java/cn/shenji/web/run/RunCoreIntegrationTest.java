package cn.shenji.web.run;

import static org.junit.jupiter.api.Assertions.*;

import cn.shenji.web.workspace.WorkspaceService;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "shenji.worker.dispatch-delay-ms=40")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class RunCoreIntegrationTest {
    private static final JsonMapper JSON = new JsonMapper();
    private static final AtomicReference<String> SEARCH_QUERY = new AtomicReference<>();
    private static HttpServer search;
    private final HttpClient http = HttpClient.newHttpClient();

    @TempDir
    static Path home;

    @LocalServerPort
    int port;

    @Autowired
    RunService runs;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    TransactionTemplate transactions;

    @Autowired
    WorkspaceService workspace;

    @DynamicPropertySource
    static void home(DynamicPropertyRegistry properties) {
        properties.add("shenji.home", () -> home.toString());
        search = searchFixture();
        properties.add("SHENJI_BRAVE_SEARCH_API_KEY", () -> "");
        properties.add("SHENJI_SEARXNG_URL", () -> "http://127.0.0.1:" + search.getAddress().getPort());
        properties.add("DEEPSEEK_API_KEY", () -> "");
    }

    @org.junit.jupiter.api.Test
    void creationKeepsTranscriptAndMediaInOneThread() throws Exception {
        String project = project("创作会话");
        var first = runs.saveCreation(project,null,"【图片识别】","ocr","预算86000元",null,null,null);
        Path asset = java.nio.file.Files.createTempFile(home,"test",".wav");
        java.nio.file.Files.writeString(asset,"fixture");
        var second = runs.saveCreation(project,first.id(),"【文字朗读】预算","tts","预算",asset,"wav",null);
        assertEquals(first.id(),second.threadId());
        assertTrue(second.result().containsKey("mediaFile"));
        assertEquals(2,jdbc.queryForObject("select count(*) from context_turns where thread_id=?",Integer.class,first.id()));
        assertEquals("预算86000元",jdbc.queryForObject("select assistant_text from context_turns where run_id=?",String.class,first.id()));
        assertThrows(org.springframework.web.server.ResponseStatusException.class,
            () -> runs.checkCreation(project("其他项目"),first.id()));
    }

    @AfterAll
    static void stopSearchFixture() {
        if (search != null) {
            search.stop(0);
        }
    }

    private static HttpServer searchFixture() {
        try {
            var fixture = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            fixture.createContext("/search", exchange -> {
                try (exchange) {
                    String form = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                    SEARCH_QUERY.set(URLDecoder.decode(form.split("&", 2)[0].substring(2), StandardCharsets.UTF_8));
                    byte[] response = """
                            {"results":[{"title":"Fixture public weather","url":"https://weather.gov/",
                              "content":"Synthetic result. No actual weather was retrieved."}]}
                            """.getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(200, response.length);
                    exchange.getResponseBody().write(response);
                }
            });
            fixture.start();
            return fixture;
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    @Test
    void routesGenericConversationAndCurrentQuestionsToDifferentWorkflows() throws Exception {
        String project = project("Synthetic conversation routes");
        String submit = "/projects/" + project + "/runs";

        String chatId = send("POST", submit, Map.of("prompt", "请用例子解释什么是抽样误差",
                "kind", "auto", "modelId", "local-mock"), 202).path("id").asText();
        var chat = await(chatId, "completed");
        assertEquals("chat", chat.path("intent").asText());
        assertEquals(3, chat.path("result").path("followUps").size());
        assertFalse(send("GET", "/runs/" + chatId + "/journal", null, 200).toString().contains("model.usage"));

        String query = "请查询北京今天的天气";
        String webId = send("POST", submit, Map.of("prompt", query + "\n\n工作区引用｜原表\nSYNTHETIC PRIVATE QUOTE",
                "kind", "auto", "modelId", "local-mock"), 202).path("id").asText();
        JsonNode online = await(webId, "completed");
        assertEquals("web", online.path("intent").asText());
        assertEquals("https://weather.gov/", online.path("result").path("webSources").get(0).path("url").asText());
        assertTrue(online.path("result").path("followUps").toString().contains("天气"));
        assertEquals(query, SEARCH_QUERY.get());
        JsonNode events = send("GET", "/runs/" + webId + "/journal", null, 200);
        var types = new java.util.HashSet<String>();
        for (var event : events) types.add(event.path("type").asText());
        assertTrue(types.containsAll(List.of("intent.recognized", "tool.started", "tool.completed", "web.retrieved")));
        assertTrue(events.toString().contains("\"node\":\"web\""));

        SEARCH_QUERY.set(null);
        String offlineId = send("POST", submit, Map.of("prompt", query, "webSearch", false, "modelId", "local-mock"),
                202).path("id").asText();
        var offline = await(offlineId, "blocked");
        assertTrue(offline.path("result").path("webSources").isEmpty());
        assertNull(SEARCH_QUERY.get());
    }

    @Test
    void approvalBindsIdempotentSubmissionAndReplaysPersistedEvents() throws Exception {
        String project = project("审批和恢复流");
        String path = "/projects/" + project + "/runs";
        Map<String, Object> request = costRequest("审批提交");
        String id = send("POST", path, request, 202).path("id").asText();
        assertEquals(id, send("POST", path, request, 202).path("id").asText());
        var conflict = new java.util.LinkedHashMap<>(request);
        conflict.put("prompt", "不同参数");
        send("POST", path, conflict, 409);

        JsonNode pending = await(id, "waiting_approval");
        assertFalse(pending.path("approval").path("requestHash").asText().isBlank());
        send("POST", "/runs/" + id + "/decision", Map.of("approve", true, "reason", "复核通过"), 200);
        JsonNode completed = await(id, "completed");
        assertEquals("approved", completed.path("approval").path("status").asText());
        assertEquals(0, new BigDecimal("8.00").compareTo(new BigDecimal(
                completed.path("result").path("summary").path("total_delta").asText())));
        assertEquals(2, completed.path("result").path("artifacts").size());

        HttpRequest stream = HttpRequest.newBuilder(uri("/runs/" + id + "/events"))
                .timeout(Duration.ofSeconds(7)).header("Last-Event-ID", "1").GET().build();
        var response = http.send(stream, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode());
        assertFalse(response.body().contains("id:1\n"));
        assertTrue(response.body().contains("event:approval.requested"));
        assertTrue(response.body().contains("event:artifact.ready"));
        assertTrue(response.body().contains("event:run.completed"));
    }

    @Test
    void cancelledApprovalCannotResumeAndRecoveredRunFinishesOnce() throws Exception {
        String project = project("中断恢复");
        String path = "/projects/" + project + "/runs";
        String cancelled = send("POST", path, costRequest("取消单"), 202).path("id").asText();
        await(cancelled, "waiting_approval");
        send("POST", "/runs/" + cancelled + "/cancel", null, 200);
        send("POST", "/runs/" + cancelled + "/decision", Map.of("approve", true), 409);
        assertEquals("cancelled", await(cancelled, "cancelled").path("approval").path("status").asText());

        String interrupted = send("POST", path, costRequest("重启单"), 202).path("id").asText();
        await(interrupted, "waiting_approval");
        transactions.executeWithoutResult(status -> {
            jdbc.update("UPDATE run_approvals SET status = 'approved' WHERE run_id = ?", interrupted);
            jdbc.update("UPDATE runs SET status = 'running' WHERE id = ?", interrupted);
        });
        runs.recover();
        assertEquals(2, await(interrupted, "completed").path("result").path("artifacts").size());
        JsonNode journal = send("GET", "/runs/" + interrupted + "/journal", null, 200);
        int recovered = 0;
        int publication = 0;
        for (JsonNode entry : journal) {
            if (entry.path("type").asText().equals("run.recovered")) {
                recovered++;
            }
            if (entry.path("type").asText().equals("artifact.ready")) {
                publication++;
            }
        }
        assertEquals(1, recovered);
        assertEquals(2, publication);
    }

    @Test
    void chatPlansBankSkillAndFollowUpRetainsFrozenInputs() throws Exception {
        Path fixtures = Path.of("src", "test", "resources", "fixtures", "bank-reconciliation");
        String project = project("按聊天输入核对流水");
        String path = "/projects/" + project + "/runs";
        var bank = workspace.publish(project, "资料/01-银行流水.xlsx", fixtures.resolve("01-银行流水.xlsx"), null);
        var voucher = workspace.publish(project, "资料/02-记账凭证.xlsx", fixtures.resolve("02-记账凭证.xlsx"), null);
        String runId = send("POST", path, Map.of("prompt", "请把这两份银行流水和凭证对账，日期窗口为2天",
                "kind", "auto", "fileIds", List.of(voucher.id(), bank.id()), "formats", List.of("xlsx")), 202)
                .path("id").asText();
        JsonNode reconciled = await(runId, "completed");
        assertEquals("reconcile", reconciled.path("kind").asText());
        assertEquals("bank-flow-reconciliation", reconciled.path("skillId").asText());
        assertFalse(reconciled.path("skillVersion").asText().isBlank());
        var summary = reconciled.path("result").path("summary");
        assertEquals(5, summary.path("matched_rows").asInt());
        assertEquals(3, summary.path("review_rows").asInt());
        assertEquals(4, summary.path("unmatched_rows").asInt());
        JsonNode eventJournal = send("GET", "/runs/" + runId + "/journal", null, 200);
        assertTrue(eventJournal.toString().contains("agent.planned"));
        assertTrue(eventJournal.toString().contains("skill.loaded"));

        String followUp = send("POST", path, Map.of("prompt", "把日期窗口改为0天再跑一次",
                "kind", "auto", "parentRunId", runId, "formats", List.of()), 202).path("id").asText();
        JsonNode repeated = await(followUp, "completed");
        assertEquals(runId, repeated.path("parentRunId").asText());
        assertEquals(0, repeated.path("result").path("summary").path("date_window").asInt());
        assertEquals(reconciled.path("inputVersions"), repeated.path("inputVersions"));

        String other = project("独立项目");
        send("POST", "/projects/" + other + "/runs", Map.of("prompt", "再跑一次", "parentRunId", runId), 404);
    }

    @Test
    void asksForMissingInputsAndRunsExplicitSkillFromNaturalText() throws Exception {
        String project = project("聊天澄清");
        String path = "/projects/" + project + "/runs";
        JsonNode unknown = send("POST", path, Map.of("prompt", "帮我看一下"), 202);
        assertEquals("blocked", unknown.path("status").asText());
        assertTrue(unknown.path("result").path("needsInput").asBoolean());
        assertEquals("auditGoal", unknown.path("result").path("requiredInputs").path(0).path("key").asText());

        JsonNode missing = send("POST", path, Map.of("prompt", "请给我把银行流水和记账凭证对账"), 202);
        assertEquals("reconcile", missing.path("kind").asText());
        assertEquals(2, missing.path("result").path("requiredInputs").size());
        String journal = send("GET", "/runs/" + missing.path("id").asText() + "/journal", null, 200).toString();
        assertTrue(journal.contains("agent.clarification"));
        assertFalse(journal.contains("tool.started"));

        JsonNode skills = send("GET", "/skills", null, 200);
        assertEquals(3, skills.size());
        String cost = send("POST", path, Map.of("skillId", "construction-cost-review", "formats", List.of(),
                "prompt", "按这组数复核：清单工程量 +2.5m²，清单单价 1,200.00元，结算工程量 3.0m²，结算单价 +1,100.00元。"),
                202).path("id").asText();
        var evaluated = await(cost, "completed");
        assertEquals("construction-cost-review", evaluated.path("skillId").asText());
        assertEquals(0, new BigDecimal("300.00").compareTo(new BigDecimal(evaluated.path("result")
                .path("summary").path("total_delta").asText())));
    }

    @Test
    void superModeRunsTwoRolesAndClearKeepsThreadHistory() throws Exception {
        String project = project("M3b synthetic graph");
        String path = "/projects/" + project + "/runs";
        String first = send("POST", path, Map.of("prompt", "核查一项虚构工程量价差", "kind", "cost",
                "modelId", "local-mock", "reasoningMode", "super", "formats", List.of("json"),
                "inputs", Map.of("bidQuantity", "2", "bidPrice", "5",
                        "settlementQuantity", "3", "settlementPrice", "6")), 202).path("id").asText();
        var completed = await(first, "completed");
        assertEquals("super", completed.path("reasoningMode").asText());
        String thread = completed.path("threadId").asText();
        assertFalse(thread.isBlank());
        JsonNode journal = send("GET", "/runs/" + first + "/journal", null, 200);
        var graphEngineSeen = false;
        var roles = new java.util.HashSet<String>();
        for (var entry : journal) {
            String type = entry.path("type").asText();
            if (type.equals("graph.node")) {
                graphEngineSeen |= entry.path("data").path("engine").asText().equals("spring-ai-alibaba-graph");
            }
            if (type.equals("subagent.completed")) {
                roles.add(entry.path("data").path("role").asText());
            }
        }
        assertTrue(graphEngineSeen);
        assertEquals(2, roles.size());

        String context = "/projects/" + project + "/context";
        assertEquals(1, send("GET", context + "?threadId=" + thread, null, 200).path("turns").size());
        String clear = send("POST", path, Map.of("prompt", "/clear", "kind", "auto",
                "modelId", "local-mock", "parentRunId", first), 202).path("id").asText();
        assertEquals(thread, await(clear, "completed").path("threadId").asText());
        assertEquals(0, send("GET", context + "?threadId=" + thread, null, 200).path("turns").size());
        assertEquals(1, send("GET", context + "/history?threadId=" + thread, null, 200).size());
    }

    private Map<String, Object> costRequest(String idempotencyKey) {
        return Map.of("prompt", "复核造价量价差", "kind", "cost", "mode", "work", "idempotencyKey", idempotencyKey,
                "requireApproval", true, "inputs", Map.of("bidQuantity", "2", "bidPrice", "5",
                        "settlementQuantity", "3", "settlementPrice", "6"), "formats", List.of("xlsx", "html"));
    }

    private String project(String name) throws Exception {
        return send("POST", "/projects", Map.of("name", name), 201).path("id").asText();
    }

    private JsonNode await(String id, String status) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        JsonNode state;
        do {
            state = send("GET", "/runs/" + id, null, 200);
            if (status.equals(state.path("status").asText())) {
                return state;
            }
            Thread.sleep(40);
        } while (System.nanoTime() < deadline);
        fail("Expected " + status + " but got " + state);
        return state;
    }

    private JsonNode send(String method, String path, Object body, int status) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(uri(path)).timeout(Duration.ofSeconds(5));
        if (body == null) {
            request.method(method, HttpRequest.BodyPublishers.noBody());
        } else {
            request.header("Content-Type", "application/json");
            request.method(method, HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
        }
        var result = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(status, result.statusCode(), result.body());
        return JSON.readTree(result.body());
    }

    private URI uri(String path) {
        return URI.create("http://127.0.0.1:" + port + "/api/v1" + path);
    }
}
