package cn.shenji.web.capability;

import static org.junit.jupiter.api.Assertions.*;

import cn.shenji.web.project.ProjectService;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpStatus;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class CapabilityIntegrationTest {
    private static final JsonMapper JSON = new JsonMapper();
    private static final String SKILL = """
            ---
            name: cost-evidence
            description: 工程量价差复核材料及证据
            metadata:
              keywords: [造价复核, 量价差]
            ---
            以清单和结算作对照。
            """;

    @TempDir static Path home;
    @LocalServerPort int port;
    @Autowired ProjectService projects;
    @Autowired CapabilityService service;
    @Autowired CapabilityConnectorClient clients;

    @DynamicPropertySource
    static void home(DynamicPropertyRegistry properties) {
        properties.add("shenji.home", () -> home.toString());
    }

    @Test
    void catalogDistinguishesCountedEvidenceFromCallableTools() throws Exception {
        String project = projects.create("能力目录", null).id();
        URI uri = URI.create("http://127.0.0.1:" + port + "/api/v1/projects/" + project + "/capabilities/catalog");
        var result = HttpClient.newHttpClient().send(HttpRequest.newBuilder(uri).GET().build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, result.statusCode());
        JsonNode catalog = JSON.readTree(result.body());
        assertFalse(catalog.path("claimVerified").asBoolean());
        assertEquals(255, catalog.path("claimedToolCount").asInt());
        assertEquals(37, catalog.path("verifiedRegistryCount").asInt());
        assertEquals(28, catalog.path("templateEntries").asInt());
        assertEquals(21, catalog.path("bundledGisCount").asInt());
        assertEquals(23, catalog.path("bundledSuperDocCount").asInt());
        assertEquals(84, catalog.path("tools").size());
    }

    @Test
    void skillsImportAsInertDraftsAndPublishingFreezesPriorContent() throws IOException {
        String project = projects.create("资产范围", null).id();
        String other = projects.create("其他范围", null).id();
        byte[] zip = archive(Map.of("cost/SKILL.md", SKILL, "cost/references/示例.txt", "输入资料"));
        var draft = service.importSkill(project, "cost.zip", zip);
        assertNull(draft.publishedVersion());
        assertEquals("references/示例.txt", draft.attachments().get(0).path());
        assertThrows(ResponseStatusException.class, () -> service.resolveSkill(project, draft.id()));
        assertEquals(HttpStatus.NOT_FOUND, assertThrows(ResponseStatusException.class,
                () -> service.resolveSkill(other, draft.id())).getStatusCode());
        var published = service.publishSkill(project, draft.id(), draft.revision());
        assertEquals(1, published.publishedVersion());
        assertArrayEquals(zip, service.skillArchive(project, draft.id(), 1));
        assertEquals(1, service.applicableSkills(project, "请完成造价复核").size());
        assertEquals(HttpStatus.CONFLICT, assertThrows(ResponseStatusException.class,
                () -> service.createSkill(project, SKILL)).getStatusCode());

        var revised = service.updateSkill(project, draft.id(), SKILL.replace("作对照", "执行复核"), draft.revision());
        assertTrue(service.resolveSkill(project, draft.id()).instructions().contains("作对照"));
        assertEquals(HttpStatus.CONFLICT, assertThrows(ResponseStatusException.class,
                () -> service.publishSkill(project, draft.id(), draft.revision())).getStatusCode());
        assertEquals(2, service.publishSkill(project, revised.id(), revised.revision()).publishedVersion());
        assertEquals(2, service.skillVersions(project, draft.id()).size());
        service.enableSkill(project, draft.id(), false);
        assertTrue(service.applicableSkills(project, "造价复核").isEmpty());

        byte[] outside = archive(Map.of("../SKILL.md", SKILL));
        assertThrows(IllegalArgumentException.class, () -> service.importSkill(project, "unsafe.zip", outside));
        assertThrows(IllegalArgumentException.class, () -> service.createSkill(project, SKILL.replace("metadata:", "name: duplicate\nmetadata:")));
    }

    @Test
    void localAgentPublishesOnlyWhenConfiguredDependenciesAreAvailable() {
        String id = projects.create("智能体定义", null).id();
        var skill = service.createSkill(id, SKILL);
        var input = new CapabilityService.AgentWrite("量价审计", "对照依据", "展示差异和依据。", "local-mock",
                List.of(skill.id()), List.of("local:cost", "load_skill", "knowledge_search"), null);
        var draft = service.createAgent(id, input);
        assertThrows(ResponseStatusException.class, () -> service.publishAgent(id, draft.id(), 1));
        service.publishSkill(id, skill.id(), 1);
        service.publishAgent(id, draft.id(), 1);
        var snapshot = service.resolveAgent(id, draft.id());
        assertEquals("1", snapshot.version());
        assertEquals(List.of("local:cost", "load_skill", "knowledge_search"), snapshot.toolIds());
        var updated = service.updateAgent(id, draft.id(), new CapabilityService.AgentWrite("量价审计", "对照依据",
                "补充每项页码。", "local-mock", List.of(skill.id()), List.of("local:cost", "load_skill", "knowledge_search"), 1));
        assertEquals(2, updated.revision());
        assertEquals("展示差异和依据。", service.resolveAgent(id, draft.id()).instructions());
    }

    @Test
    void approvedMcpAndA2aUseActualLocalProtocolRequests() throws IOException {
        String project = projects.create("外部连接", null).id();
        var methods = new CopyOnWriteArrayList<String>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/mcp", exchange -> {
            if (exchange.getRequestMethod().equals("DELETE")) {
                methods.add("delete:" + exchange.getRequestHeaders().getFirst("Mcp-Session-Id"));
                send(exchange, 204, "", "application/json");
                return;
            }
            JsonNode body = JSON.readTree(exchange.getRequestBody());
            String method = body.path("method").asString();
            methods.add(method);
            switch (method) {
                case "initialize" -> {
                    exchange.getResponseHeaders().set("Mcp-Session-Id", "demo");
                    send(exchange, 200, rpc(body, Map.of("protocolVersion", "2025-11-25", "capabilities", Map.of("tools", Map.of()))), "application/json");
                }
                case "notifications/initialized" -> send(exchange, 202, "", "application/json");
                case "tools/list" -> {
                    if (!"demo".equals(exchange.getRequestHeaders().getFirst("Mcp-Session-Id"))) {
                        send(exchange, 400, "", "application/json");
                        return;
                    }
                    Map<String, Object> tool = Map.of("name", "check", "description", "核对", "inputSchema", Map.of("type", "object"));
                    send(exchange, 200, "data: " + rpc(body, Map.of("tools", List.of(tool))) + "\r\n\r\n", "text/event-stream");
                }
                case "tools/call" -> send(exchange, 200,
                        rpc(body, Map.of("content", List.of(Map.of("type", "text", "text", "已核对")))), "application/json");
                default -> send(exchange, 400, "", "application/json");
            }
        });
        server.createContext("/modern", exchange -> {
            JsonNode request = JSON.readTree(exchange.getRequestBody());
            if (!"tools/list".equals(exchange.getRequestHeaders().getFirst("Mcp-Method"))
                    || !"2026-07-28".equals(request.path("params").path("_meta").path("io.modelcontextprotocol/protocolVersion").asString())) {
                send(exchange, 400, "", "application/json");
                return;
            }
            send(exchange, 200, rpc(request, Map.of("tools", List.of())), "application/json");
        });
        server.createContext("/.well-known/agent-card.json", exchange -> send(exchange, 200, """
                {"name":"本地模拟智能体","version":"1.0","skills":[{"id":"review","name":"复核"}],
                 "capabilities":{"streaming":true}}
                """, "application/json"));
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            var mcp = service.createConnector(project, connector("MCP", "mcp", base + "/mcp", null, true, null));
            assertFalse(mcp.approved());
            assertThrows(ResponseStatusException.class, () -> clients.probe(project, mcp.id()));
            assertTrue(methods.isEmpty());
            service.updateConnector(project, mcp.id(), connector("MCP", "mcp", base + "/mcp", null, true, 1));
            assertEquals(HttpStatus.CONFLICT, assertThrows(ResponseStatusException.class,
                    () -> clients.listTools(project, mcp.id(), 1)).getStatusCode());
            assertTrue(methods.isEmpty());
            assertEquals("check", clients.listTools(project, mcp.id()).get(0).name());
            assertEquals("已核对", clients.invokeMcpTool(project, mcp.id(), 2, "check", Map.of()).path("content").get(0).path("text").asString());
            assertTrue(methods.containsAll(List.of("initialize", "notifications/initialized", "tools/list", "tools/call", "delete:demo")));

            var modern = service.createConnector(project, connector("新版", "mcp", base + "/modern", "2026-07-28", false, null));
            service.updateConnector(project, modern.id(), connector("新版", "mcp", base + "/modern", "2026-07-28", true, 1));
            assertTrue(clients.probe(project, modern.id()).tools().isEmpty());
            var a2a = service.createConnector(project, connector("A2A", "a2a", base, null, false, null));
            service.updateConnector(project, a2a.id(), connector("A2A", "a2a", base, null, true, 1));
            assertEquals("review", clients.probe(project, a2a.id()).agentCard().skills().get(0).id());

            var acp = service.createConnector(project, connector("ACP", "acp", null, "local-registered", false, null));
            assertFalse(clients.probe(project, acp.id()).live());
            assertThrows(IllegalArgumentException.class, () -> service.createConnector(project,
                    connector("原始命令", "acp", null, "any shell command", false, null)));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void a2aDelegatesTextAndControlsTasksAtTheFrozenSameOriginInterface() throws IOException {
        String project = projects.create("A2A 委派", null).id();
        List<String> requests = new CopyOnWriteArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        String origin = "http://127.0.0.1:" + server.getAddress().getPort();
        server.createContext("/.well-known/agent-card.json", exchange -> {
            Map<String, String> otherOrigin = Map.of("protocolBinding", "JSONRPC", "protocolVersion", "1.0",
                    "url", "http://localhost:" + server.getAddress().getPort() + "/unapproved");
            Map<String, String> approved = Map.of("protocolBinding", "JSONRPC", "protocolVersion", "1.0",
                    "url", origin + "/rpc", "tenant", "audit-test");
            send(exchange, 200, JSON.writeValueAsString(Map.of("name", "复核代理", "skills", List.of(),
                    "supportedInterfaces", List.of(otherOrigin, approved))), "application/json");
        });
        server.createContext("/unapproved", exchange -> {
            requests.add("unapproved");
            send(exchange, 403, "", "application/json");
        });
        server.createContext("/rpc", exchange -> {
            JsonNode body = JSON.readTree(exchange.getRequestBody());
            JsonNode params = body.path("params");
            String method = body.path("method").asString("");
            requests.add(method);
            if (!"1.0".equals(exchange.getRequestHeaders().getFirst("A2A-Version"))
                    || !"audit-test".equals(params.path("tenant").asString(""))) {
                send(exchange, 400, "", "application/json");
                return;
            }
            Map<String, Object> task = Map.of("id", "task-1", "contextId", "trial-audit",
                    "status", Map.of("state", "TASK_STATE_COMPLETED"),
                    "artifacts", List.of(Map.of("parts", List.of(Map.of("text", "复核完成")))));
            switch (method) {
                case "SendMessage" -> {
                    JsonNode message = params.path("message");
                    if (!"ROLE_USER".equals(message.path("role").asString()) || !"run-1".equals(message.path("messageId").asString())
                            || !"请复核".equals(message.path("parts").get(0).path("text").asString())
                            || !params.path("configuration").path("returnImmediately").asBoolean()) {
                        send(exchange, 400, "", "application/json");
                        return;
                    }
                    send(exchange, 200, rpc(body, Map.of("task", Map.of("id", "task-1", "contextId", "trial-audit",
                            "status", Map.of("state", "TASK_STATE_WORKING")))), "application/json");
                }
                case "GetTask" -> send(exchange, 200, rpc(body, task), "application/json");
                case "CancelTask" -> send(exchange, 200, rpc(body, Map.of("id", "task-1",
                        "status", Map.of("state", "TASK_STATE_CANCELED"))), "application/json");
                default -> send(exchange, 400, "", "application/json");
            }
        });
        server.start();
        try {
            var connection = service.createConnector(project, connector("委派", "a2a", origin, null, false, null));
            assertThrows(ResponseStatusException.class, () -> clients.openA2a(project, connection.id(), 1));
            var approved = service.updateConnector(project, connection.id(), connector("委派", "a2a", origin, null, true, 1));
            assertEquals(HttpStatus.CONFLICT, assertThrows(ResponseStatusException.class,
                    () -> clients.openA2a(project, connection.id(), 1)).getStatusCode());
            var session = clients.openA2a(project, approved.id(), approved.revision());
            var delegated = session.sendMessage("请复核", "run-1");
            assertEquals("working", delegated.state());
            assertEquals("task-1", delegated.taskId());
            assertEquals("trial-audit", delegated.contextId());

            service.updateConnector(project, connection.id(), connector("委派", "a2a", origin + "/different-card", null, true, 2));
            assertEquals("复核完成", session.getTask(delegated.taskId()).text());
            assertEquals("canceled", session.cancelTask(delegated.taskId()).state());
            assertEquals(List.of("SendMessage", "GetTask", "CancelTask"), requests);
        } finally {
            server.stop(0);
        }
    }

    private static CapabilityService.ConnectorWrite connector(String name, String protocol, String endpoint, String profile,
            boolean approved, Integer revision) {
        return new CapabilityService.ConnectorWrite(name, protocol, endpoint, profile, null, approved, revision);
    }

    private static String rpc(JsonNode request, Map<String, Object> result) {
        return JSON.writeValueAsString(Map.of("jsonrpc", "2.0", "id", request.path("id"), "result", result));
    }

    private static void send(HttpExchange exchange, int status, String body, String contentType) throws IOException {
        try (exchange) {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", contentType);
            exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
            if (bytes.length > 0) exchange.getResponseBody().write(bytes);
        }
    }

    private static byte[] archive(Map<String, String> files) throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var archive = new ZipOutputStream(bytes)) {
            for (var file : files.entrySet()) {
                archive.putNextEntry(new ZipEntry(file.getKey()));
                archive.write(file.getValue().getBytes(StandardCharsets.UTF_8));
                archive.closeEntry();
            }
        }
        return bytes.toByteArray();
    }
}
