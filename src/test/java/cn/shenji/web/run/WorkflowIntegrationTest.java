package cn.shenji.web.run;

import static cn.shenji.web.workflow.WorkflowDefinition.*;
import static org.junit.jupiter.api.Assertions.*;

import cn.shenji.web.database.ProjectDatabaseService;
import cn.shenji.web.project.ProjectService;
import cn.shenji.web.workflow.WorkflowDefinition;
import cn.shenji.web.workflow.WorkflowService;
import cn.shenji.web.workspace.WorkspaceService;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.apache.poi.ss.usermodel.WorkbookFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "shenji.worker.dispatch-delay-ms=600000")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class WorkflowIntegrationTest {
    private static final JsonMapper JSON = new JsonMapper();
    @TempDir static Path home;
    @LocalServerPort int port;
    @Autowired ProjectService projects;
    @Autowired WorkspaceService workspace;
    @Autowired WorkflowService definitions;
    @Autowired WorkflowRunService workflowRuns;
    @Autowired ProjectDatabaseService databases;
    @Autowired RunService runs;
    @Autowired JdbcTemplate jdbc;

    @DynamicPropertySource static void home(DynamicPropertyRegistry registry) {
        registry.add("shenji.home", home::toString);
    }

    @Test void importsAndRunsTheSamePinnedAuditFromThreeEntrypoints() throws Exception {
        String project = projects.create("流水核对一", "").id();
        byte[] original;
        try (InputStream stream = getClass().getResourceAsStream("/workflows/bank-legacy.flow.json")) {
            original = stream.readAllBytes();
        }
        var preview = definitions.preview(project, original);
        assertEquals(7, preview.definition().nodes().size());
        assertEquals(8, preview.definition().edges().size());
        assertEquals(List.of("input", "aggregate", "validate", "candidates", "branch", "export", "output"),
                preview.definition().nodes().stream().map(Node::id).toList());
        assertEquals(128.75083154458292, preview.definition().nodes().get(0).x());
        assertEquals(4, preview.mappings().size());
        assertEquals(List.of(), preview.diagnostics());
        assertThrows(ResponseStatusException.class, () -> definitions.importDraft(project, original, "other"));
        var draft = definitions.importDraft(project, original, preview.sha256());
        var published = definitions.publish(project, draft.id(), draft.revision());
        definitions.expose(project, draft.id(), new WorkflowService.Exposure(1, 1));
        definitions.configure(project, new WorkflowService.SettingsWrite(true, true, true));
        String token = definitions.rotate(project).token();
        String other = projects.create("隔离项目", "").id();
        definitions.configure(other, new WorkflowService.SettingsWrite(true, true, true));
        String otherToken = definitions.rotate(other).token();
        var bank = sample(project, "bank.xlsx", "01-银行流水.xlsx");
        var voucher = sample(project, "vouchers.xlsx", "02-记账凭证.xlsx");
        var invalid = sample(project, "vouchers-missing-amount.xlsx", "03-记账凭证-缺金额列.xlsx");
        var input = Map.<String, Object>of("bank_file", bank.id(), "voucher_file", voucher.id(), "date_window", 2);
        var body = new WorkflowRunService.Start(input, "canvas-once", false, null, null);
        var canvas = workflowRuns.start(project, draft.id(), 1, "canvas", body, null);
        assertEquals(canvas.id(), workflowRuns.start(project, draft.id(), 1, "canvas", body, null).id());
        assertThrows(ResponseStatusException.class, () -> workflowRuns.get(other, canvas.id()));
        runs.executeNext();
        var actual = workflowRuns.get(project, canvas.id());
        assertEquals("completed", actual.status(), actual.error());
        var summary = JSON.valueToTree(actual.result().get("summary"));
        assertEquals(5, summary.path("matched_rows").asInt());
        assertEquals(3, summary.path("review_rows").asInt());
        assertEquals(4, summary.path("unmatched_rows").asInt());
        assertWorkbook(project, actual);

        String chat = "/projects/" + project + "/runs";
        String chatRun = post(chat, Map.of("kind", "workflow", "prompt", "请运行流水对账",
                "inputs", Map.of("workflowId", draft.id(), "workflowVersion", 1, "arguments", input))).path("id").asString();
        assertEquals(404, http("/runs/" + chatRun + "?projectId=" + other, null, null).statusCode());
        runs.executeNext();
        assertEquivalent(actual, workflowRuns.get(project, chatRun));

        var initialized = mcp(token, "initialize", Map.of("protocolVersion", "2025-11-25"));
        assertEquals("2025-11-25", initialized.path("result").path("protocolVersion").asString());
        var tools = mcp(token, "tools/list", Map.of()).path("result").path("tools");
        assertEquals(published.identifier(), tools.get(0).path("name").asString());
        var mcpArgs = Map.of("name", published.identifier(), "arguments", Map.of("inputs", input, "idempotencyKey", "mcp-once"));
        String mcpRun = structured(mcp(token, "tools/call", mcpArgs)).path("runId").asString();
        assertEquals(mcpRun, structured(mcp(token, "tools/call", mcpArgs)).path("runId").asString());
        runs.executeNext();
        assertEquivalent(actual, workflowRuns.get(project, mcpRun));
        Map<String, Object> getResult = Map.of("name", "workflow_result", "arguments", Map.of("runId", mcpRun));
        var result = structured(mcp(token, "tools/call", getResult)).path("result");
        String download = result.path("artifacts").get(0).path("downloadUrl").asString().replaceFirst("^/api/v1", "");
        assertEquals(200, http(download, null, token).statusCode());
        assertEquals(404, http(download, null, otherToken).statusCode());
        assertTrue(mcp(otherToken, "tools/call", getResult).has("error"));
        definitions.rotate(project);
        assertEquals(401, http("/mcp/workflows", rpc("tools/list", Map.of()), token).statusCode());

        var blocked = workflowRuns.start(project, draft.id(), 1, "canvas", new WorkflowRunService.Start(
                Map.of("bank_file", bank.id(), "voucher_file", invalid.id()), null, false, null, null), null);
        runs.executeNext();
        blocked = workflowRuns.get(project, blocked.id());
        assertEquals("blocked", blocked.status());
        assertTrue(blocked.error().contains("金额"));
        assertTrue(blocked.error().contains("03-记账凭证-缺金额列.xlsx"));
        assertEquals(List.of(), blocked.result().get("artifacts"));
        assertTrue(runs.events(blocked.id(), 0, 100).stream().anyMatch(event -> event.type().equals("workflow.node_blocked")
                && "validate".equals(event.data().get("nodeId"))));
        assertFalse(runs.events(blocked.id(), 0, 100).stream().anyMatch(event -> event.type().equals("artifact.ready")));
    }

    @Test void approvalResumeAndQueuedRecoveryPreserveCheckpointsAndDraftEdits() throws Exception {
        String project = projects.create("复核恢复", "").id();
        var draft = definitions.create(project, "bank", null, null);
        var first = draft.definition();
        var withApproval = new WorkflowDefinition(first.name(), first.description(), first.nodes().stream()
                .map(node -> !"export".equals(node.id()) ? node : new Node(node.id(), node.type(), node.label(),
                        node.x(), node.y(), node.params(), true)).toList(), first.edges(), first.viewport());
        draft = definitions.save(project, draft.id(), draft.revision(), withApproval);
        var version = definitions.publish(project, draft.id(), draft.revision());
        String id = draft.id();
        int oldRevision = draft.revision();
        var edited = new WorkflowDefinition("下一版草稿", first.description(), first.nodes(), first.edges(), first.viewport());
        definitions.save(project, id, oldRevision, edited);
        assertThrows(ResponseStatusException.class, () -> definitions.save(project, id, oldRevision, first));
        assertEquals(withApproval.name(), definitions.published(project, id, 1).compiled().definition().name());
        var request = new WorkflowRunService.Start(Map.of("bank_file", sample(project, "bank.xlsx", "流水.xlsx").id(),
                "voucher_file", sample(project, "vouchers.xlsx", "凭证.xlsx").id()), "approved-once", true, null, null);
        String runId = workflowRuns.start(project, id, version.version(), "canvas", request, null).id();
        runs.executeNext();
        var beforeInput = workflowRuns.get(project, runId);
        assertEquals("input", beforeInput.approval().nodeId());
        approve(beforeInput);
        runs.executeNext();
        var beforeExport = workflowRuns.get(project, runId);
        assertEquals("export", beforeExport.approval().nodeId());
        assertThrows(ResponseStatusException.class, () -> runs.decide(runId,
                new RunRecords.Decision(true, "", beforeInput.approval().requestHash())));
        approve(beforeExport);
        jdbc.update("UPDATE runs SET status='running' WHERE id=?", runId);
        runs.recover();
        jdbc.execute("""
                CREATE TRIGGER refuse_test_output BEFORE INSERT ON workspace_versions
                WHEN NEW.source_run_id IS NOT NULL BEGIN SELECT RAISE(ABORT, 'test publication interruption'); END
                """);
        try {
            runs.executeNext();
            assertEquals("failed", workflowRuns.get(project, runId).status());
            assertFalse(workspace.tree(project).stream().anyMatch(file -> runId.equals(file.sourceRunId())));
            assertFalse(runs.events(runId, 0, 200).stream().anyMatch(event -> "artifact.ready".equals(event.type())));
        } finally {
            jdbc.execute("DROP TRIGGER refuse_test_output");
        }
        assertEquals("queued", workflowRuns.retry(project, runId).status());
        runs.executeNext();
        var actual = workflowRuns.get(project, runId);
        assertEquals("completed", actual.status(), actual.error());
        var journal = runs.events(runId, 0, 200);
        assertEquals(1, journal.stream().filter(event -> "validate".equals(event.data().get("nodeId"))
                && "workflow.node_completed".equals(event.type())).count());
        assertEquals(1, journal.stream().filter(event -> "artifact.ready".equals(event.type())).count());
        assertTrue(journal.stream().anyMatch(event -> "run.recovered".equals(event.type())));
        assertEquals("completed", workflowRuns.start(project, id, 1, "canvas", request, null).status());
        var cancelled = workflowRuns.start(project, id, 1, "canvas",
                new WorkflowRunService.Start(request.inputs(), null, null, null, null), null);
        assertEquals("cancelled", runs.cancel(cancelled.id()).status());
        assertFalse(workspace.tree(project).stream().anyMatch(file -> cancelled.id().equals(file.sourceRunId())));
    }

    @Test void databaseUsesFrozenWorkspaceVersionAndRejectsMutations() throws Exception {
        String project = projects.create("只读库", "").id();
        Path fixture = home.resolve("fixture.sqlite3");
        try (var connection = DriverManager.getConnection("jdbc:sqlite:" + fixture); var sql = connection.createStatement()) {
            sql.execute("CREATE TABLE voucher(id INTEGER PRIMARY KEY, amount INTEGER, memo TEXT)");
            sql.execute("INSERT INTO voucher VALUES (1, 1250, '测试')");
            sql.execute("INSERT INTO voucher VALUES (2, 760, NULL)");
        }
        var file = workspace.publish(project, "资料/底稿.sqlite3", fixture, null);
        assertEquals(List.of(new ProjectDatabaseService.Table("voucher", "table")), databases.tables(project, file.id(), file.versionId()));
        assertEquals(3, databases.columns(project, file.id(), file.versionId(), "voucher").size());
        var result = databases.query(project, file.id(), file.versionId(), "SELECT * FROM voucher ORDER BY id", 1);
        assertEquals(1, result.rows().size());
        assertTrue(result.truncated());
        assertEquals(file.sha256(), result.sha256());
        assertThrows(IllegalArgumentException.class, () -> databases.query(project, file.id(), file.versionId(),
                "WITH v AS (SELECT 1) DELETE FROM voucher RETURNING id", 100));
        assertEquals(2, databases.query(project, file.id(), file.versionId(), "SELECT * FROM voucher", 100).rows().size());
    }

    @Test void conditionsAndBoundedSubflowUseTypedFixedVersions() {
        String project = projects.create("条件与循环", "").id();
        Field item = new Field("item", "any", true);
        Field index = new Field("index", "number", false);
        var child = definitions.create(project, "blank", "循环体", "");
        var body = new WorkflowDefinition("循环体", "", List.of(
                node("input", "workflow_input", Map.of("fields", List.of(item, index))),
                node("output", "workflow_output", Map.of("fields", List.of(item, index)))),
                List.of(edge("input", "item", "output", "item"), edge("input", "index", "output", "index")), null);
        child = definitions.save(project, child.id(), child.revision(), body);
        definitions.publish(project, child.id(), child.revision());

        var parent = definitions.create(project, "blank", "并行核验", "");
        Field supplied = new Field("items", "array", true);
        Field flag = new Field("flag", "boolean", true);
        var definition = new WorkflowDefinition("并行核验", "", List.of(
                node("input", "workflow_input", Map.of("fields", List.of(supplied, flag))),
                node("loop", "loop", Map.of("workflowId", child.id(), "version", 1, "limit", 2)),
                node("condition", "condition", Map.of()),
                node("output", "workflow_output", Map.of("fields", List.of(new Field("results", "array", true),
                        new Field("passed", "boolean", false), new Field("declined", "boolean", false))))),
                List.of(edge("input", "items", "loop", "items"), edge("input", "flag", "condition", "value"),
                        edge("loop", "results", "output", "results"), edge("condition", "true", "output", "passed"),
                        edge("condition", "false", "output", "declined")), null);
        assertTrue(definitions.validate(project, definition).diagnostics().isEmpty());
        parent = definitions.save(project, parent.id(), parent.revision(), definition);
        definitions.publish(project, parent.id(), parent.revision());
        var run = workflowRuns.start(project, parent.id(), 1, "canvas", new WorkflowRunService.Start(
                Map.of("flag", false, "items", List.of("第一条", "第二条")), null, false, null, null), null);
        runs.executeNext();
        run = workflowRuns.get(project, run.id());
        assertEquals("completed", run.status(), run.error());
        var output = JSON.valueToTree(run.result().get("output"));
        assertFalse(output.has("passed"));
        assertTrue(output.has("declined"));
        assertEquals("第二条", output.path("results").get(1).path("item").asString());
        assertEquals(1, output.path("results").get(1).path("index").asInt());
        var over = workflowRuns.start(project, parent.id(), 1, "canvas", new WorkflowRunService.Start(
                Map.of("flag", true, "items", List.of(1, 2, 3)), null, false, null, null), null);
        runs.executeNext();
        assertEquals("blocked", workflowRuns.get(project, over.id()).status());
    }

    private static Node node(String id, String type, Map<String, Object> params) {
        return new Node(id, type, id, 0, 0, params, false);
    }

    private static Edge edge(String from, String port, String to, String target) {
        return new Edge(from + "-" + port + "-" + to, from, port, to, target);
    }

    private void assertWorkbook(String project, RunRecords.RunView run) throws Exception {
        var artifact = JSON.valueToTree(run.result().get("artifacts")).get(0);
        Path staged = workspace.stage(project, artifact.path("fileId").asString(), artifact.path("versionId").asString());
        try (var book = WorkbookFactory.create(staged.toFile(), null, true)) {
            assertEquals(5, book.getSheet("已匹配").getLastRowNum());
            assertEquals(3, book.getSheet("待人工复核").getLastRowNum());
            assertEquals(4, book.getSheet("未匹配").getLastRowNum());
        }
    }

    private void assertEquivalent(RunRecords.RunView expected, RunRecords.RunView actual) {
        assertEquals("completed", actual.status(), actual.error());
        for (String key : List.of("summary", "sections", "sourceVersions", "ruleVersions", "workflowSha256")) {
            assertEquals(expected.result().get(key), actual.result().get(key), key);
        }
    }

    private WorkspaceService.Entry sample(String project, String name, String display) {
        return workspace.publish(project, "资料/" + display, Path.of("frontend", "public", "samples", name), null);
    }

    private void approve(RunRecords.RunView run) {
        assertEquals("queued", runs.decide(run.id(), new RunRecords.Decision(true, "已核对资料", run.approval().requestHash())).status());
    }

    private JsonNode post(String path, Object body) throws Exception {
        var response = http(path, body, null);
        assertEquals(202, response.statusCode(), response.body());
        return JSON.readTree(response.body());
    }

    private JsonNode mcp(String token, String method, Map<String, ?> params) throws Exception {
        var response = http("/mcp/workflows", rpc(method, params), token);
        assertEquals(200, response.statusCode(), response.body());
        return JSON.readTree(response.body());
    }

    private static Map<String, Object> rpc(String method, Map<String, ?> params) {
        return Map.of("jsonrpc", "2.0", "id", 1, "method", method, "params", params);
    }

    private static JsonNode structured(JsonNode response) { return response.path("result").path("structuredContent"); }

    private HttpResponse<String> http(String path, Object json, String token) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/v1" + path));
        if (token != null) request.header("Authorization", "Bearer " + token);
        if (json != null) request.header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(json)));
        return HttpClient.newHttpClient().send(request.build(), HttpResponse.BodyHandlers.ofString());
    }
}
