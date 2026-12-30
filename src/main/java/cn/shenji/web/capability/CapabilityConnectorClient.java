package cn.shenji.web.capability;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@Service
public class CapabilityConnectorClient {
    private static final JsonMapper JSON = new JsonMapper();
    private static final Set<String> LEGACY_VERSIONS = Set.of("2025-06-18", "2025-11-25");
    private static final String MODERN = "2026-07-28";
    private static final Map<String, String> CLIENT_INFO = Map.of("name", "shenji-web", "version", "0.1.0");
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(8);
    private static final int BODY_LIMIT = 1024 * 1024;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3))
            .followRedirects(HttpClient.Redirect.NEVER).build();
    private final CapabilityService capabilities;
    private final ManagedMcpStdio stdio;
    private final Map<DiscoveryKey, Discovery> discovered = new ConcurrentHashMap<>();

    CapabilityConnectorClient(CapabilityService capabilities, ManagedMcpStdio stdio) {
        this.capabilities = capabilities;
        this.stdio = stdio;
    }

    public Probe probe(String projectId, String id) {
        CapabilityService.Connector connector = capabilities.connector(projectId, id);
        if (connector.protocol().equals("acp")) return new Probe("acp", List.of(), null, false);
        return connector.protocol().equals("mcp")
                ? new Probe("mcp", discover(projectId, connector, true), null, true)
                : new Probe("a2a", List.of(), agentCard(target(connector)), true);
    }

    public List<RemoteTool> listTools(String projectId, String id) {
        return listTools(projectId, id, null);
    }

    public List<RemoteTool> listTools(String projectId, String id, Integer expectedRevision) {
        return discover(projectId, mcpConnection(projectId, id, expectedRevision), false);
    }

    List<String> stdioProfiles() { return stdio.profiles(); }

    public A2aSession openA2a(String projectId, String id, Integer expectedRevision) {
        CapabilityService.Connector connector = capabilities.connector(projectId, id);
        if (!connector.protocol().equals("a2a")) throw new IllegalArgumentException("此连接未配置 A2A 协议");
        requireRevision(connector, expectedRevision);
        Target configured = target(connector);
        JsonNode card = readAgentCard(configured);
        for (JsonNode entry : card.path("supportedInterfaces")) {
            if (!"JSONRPC".equals(entry.path("protocolBinding").asString())
                    || !"1.0".equals(entry.path("protocolVersion").asString())) continue;
            URI endpoint;
            try {
                endpoint = CapabilityService.connectorUri(entry.path("url").asString(""));
            } catch (IllegalArgumentException unusable) {
                continue;
            }
            if (!sameOrigin(configured.uri(), endpoint)) continue;
            String tenant = entry.path("tenant").asString("");
            if (tenant.length() > 512 || tenant.chars().anyMatch(Character::isISOControl)) continue;
            return new A2aSession(new Target(endpoint, configured.profile(), configured.token()), tenant);
        }
        throw upstream("A2A 智能体未提供与连接同源的 1.0 JSON-RPC 接口");
    }

    public A2aResult delegateA2a(String projectId, String id, Integer expectedRevision, String text) {
        return openA2a(projectId, id, expectedRevision).sendMessage(text);
    }

    private static boolean sameOrigin(URI left, URI right) {
        return left.getScheme().equalsIgnoreCase(right.getScheme()) && left.getHost().equalsIgnoreCase(right.getHost())
                && effectivePort(left) == effectivePort(right);
    }

    private static int effectivePort(URI uri) {
        return uri.getPort() >= 0 ? uri.getPort() : "https".equals(uri.getScheme()) ? 443 : 80;
    }

    public JsonNode invokeMcpTool(String projectId, String id, String toolName, Map<String, Object> arguments) {
        return invokeMcpTool(projectId, id, null, toolName, arguments);
    }

    public JsonNode invokeMcpTool(String projectId, String id, Integer expectedRevision, String toolName,
            Map<String, Object> arguments) {
        var connector = mcpConnection(projectId, id, expectedRevision);
        if (toolName == null || toolName.isBlank() || toolName.length() > 128) {
            throw new IllegalArgumentException("请输入已公开的 MCP 工具名称");
        }
        try {
            if (discover(projectId, connector, false).stream().noneMatch(tool -> tool.name().equals(toolName))) {
                throw new IllegalArgumentException("该连接未公开指定工具");
            }
            try (var session = openMcp(connector)) {
                var result = redact(session.call("tools/call", Map.of("name", toolName,
                        "arguments", arguments == null ? Map.of() : arguments)), session.credential());
                capabilities.recordMcp(connector, "tools/call", toolName, !result.path("isError").asBoolean(false));
                return result;
            }
        } catch (RuntimeException failure) {
            capabilities.recordMcp(connector, "tools/call", null, false);
            throw failure;
        }
    }

    private CapabilityService.Connector mcpConnection(String projectId, String id, Integer expectedRevision) {
        CapabilityService.Connector connector = capabilities.connector(projectId, id);
        if (!connector.protocol().equals("mcp")) throw new IllegalArgumentException("此连接未配置 MCP 协议");
        requireRevision(connector, expectedRevision);
        if (!connector.approved()) throw failure(HttpStatus.CONFLICT, "请在项目连接配置中启用该连接");
        return connector;
    }

    private void requireRevision(CapabilityService.Connector connector, Integer expectedRevision) {
        if (expectedRevision != null && expectedRevision != connector.revision()) {
            throw failure(HttpStatus.CONFLICT, "外部连接已更新，请重新确认运行配置");
        }
    }

    private Target target(CapabilityService.Connector connector) {
        if (!connector.approved()) throw failure(HttpStatus.CONFLICT, "请在项目连接配置中启用该连接");
        URI uri = CapabilityService.connectorUri(connector.endpoint());
        String token = connector.credentialEnv() == null ? null : System.getenv(connector.credentialEnv());
        if (connector.credentialEnv() != null && (token == null || token.isBlank() || token.length() > 4096
                || token.chars().anyMatch(Character::isISOControl))) {
            throw failure(HttpStatus.CONFLICT, "连接凭据未配置或格式无效");
        }
        return new Target(uri, connector.profile(), token);
    }

    private McpLink openMcp(CapabilityService.Connector connector) {
        return connector.profile() != null && connector.profile().startsWith("stdio:")
                ? stdio.open(connector.profile().substring(6)) : new McpSession(target(connector));
    }

    private List<RemoteTool> discover(String project, CapabilityService.Connector connector, boolean refresh) {
        if (!connector.approved()) throw failure(HttpStatus.CONFLICT, "请在项目连接配置中启用该连接");
        var key = new DiscoveryKey(project, connector.id(), connector.revision());
        var cached = discovered.get(key);
        long now = System.nanoTime();
        if (!refresh && cached != null && cached.expiresAt() > now) return cached.tools();
        try (var session = openMcp(connector)) {
            List<RemoteTool> items = listTools(session).stream().filter(tool -> matchesMask(connector.toolMask(), tool.name())).toList();
            if (discovered.size() >= 128) discovered.clear();
            discovered.put(key, new Discovery(System.nanoTime() + TimeUnit.SECONDS.toNanos(60), items));
            capabilities.recordMcp(connector, "tools/list", null, true);
            return items;
        } catch (RuntimeException failure) {
            discovered.remove(key);
            capabilities.recordMcp(connector, "tools/list", null, false);
            throw failure;
        }
    }

    private static boolean matchesMask(String mask, String name) {
        if (mask == null || mask.isBlank()) return true;
        return java.util.Arrays.stream(mask.split(",")).map(String::strip).filter(pattern -> !pattern.isEmpty())
                .anyMatch(pattern -> {
                    StringBuilder expression = new StringBuilder();
                    for (char part : pattern.toCharArray()) {
                        expression.append(part == '*' ? ".*" : part == '?' ? "." : java.util.regex.Pattern.quote(String.valueOf(part)));
                    }
                    return name.matches(expression.toString());
                });
    }

    List<RemoteResource> resources(String projectId, String id) {
        var connector = mcpConnection(projectId, id, null);
        try (var session = openMcp(connector)) {
            var items = resources(session);
            capabilities.recordMcp(connector, "resources/list", null, true);
            return items;
        } catch (RuntimeException failure) {
            capabilities.recordMcp(connector, "resources/list", null, false);
            throw failure;
        }
    }

    JsonNode readResource(String projectId, String id, String uri) {
        var connector = mcpConnection(projectId, id, null);
        try (var session = openMcp(connector)) {
            if (uri == null || resources(session).stream().noneMatch(resource -> resource.uri().equals(uri))) {
                throw new IllegalArgumentException("请从项目连接已发现的资源中选择");
            }
            var result = redact(session.call("resources/read", Map.of("uri", uri)), session.credential());
            capabilities.recordMcp(connector, "resources/read", null, true);
            return result;
        } catch (RuntimeException failure) {
            capabilities.recordMcp(connector, "resources/read", null, false);
            throw failure;
        }
    }

    private List<RemoteResource> resources(McpLink session) {
        var results = new LinkedHashMap<String, RemoteResource>();
        var cursors = new HashSet<String>();
        String cursor = "";
        for (int page = 0; page < 8; page++) {
            var result = session.call("resources/list", cursor.isEmpty() ? Map.of() : Map.of("cursor", cursor));
            if (!result.path("resources").isArray()) throw upstream("MCP 响应缺少资源列表");
            for (var item : result.path("resources")) {
                String uri = item.path("uri").asString("");
                if (uri.length() > 2048 || uri.isBlank() || session.credential() != null && uri.contains(session.credential())) continue;
                results.putIfAbsent(uri, new RemoteResource(uri, safeText(item.path("name"), session.credential()),
                        safeText(item.path("description"), session.credential())));
                if (results.size() > 512) throw upstream("MCP 资源超过分页上限");
            }
            cursor = result.path("nextCursor").asString("");
            if (cursor.isEmpty()) return List.copyOf(results.values());
            if (cursor.length() > 2048 || !cursors.add(cursor)) throw upstream("MCP 资源分页标识无效");
        }
        throw upstream("MCP 资源超过分页上限");
    }

    private List<RemoteTool> listTools(McpLink session) {
        var tools = new LinkedHashMap<String, RemoteTool>();
        var cursors = new HashSet<String>();
        String cursor = "";
        for (int page = 0; page < 8; page++) {
            JsonNode result = session.call("tools/list", cursor.isEmpty() ? Map.of() : Map.of("cursor", cursor));
            JsonNode items = result.path("tools");
            if (!items.isArray()) throw upstream("MCP 响应缺少工具列表");
            for (JsonNode item : items) {
                String name = item.path("name").asString("");
                JsonNode schema = item.path("inputSchema");
                if (name.isBlank() || name.length() > 128 || !schema.isObject()
                        || session.credential() != null && name.contains(session.credential())) {
                    throw upstream("MCP 工具描述或输入结构无效");
                }
                JsonNode sanitized = redact(schema, session.credential());
                tools.putIfAbsent(name, new RemoteTool(name, safeText(item.path("description"), session.credential()),
                        JSON.convertValue(sanitized, new TypeReference<Map<String, Object>>() {})));
                if (tools.size() > 512) throw upstream("MCP 工具目录超过分页上限");
            }
            cursor = result.path("nextCursor").asString("");
            if (cursor.isEmpty()) return List.copyOf(tools.values());
            if (cursor.length() > 2048 || !cursors.add(cursor)) throw upstream("MCP 工具目录分页标识无效");
        }
        throw upstream("MCP 工具目录超过分页上限");
    }

    private AgentCard agentCard(Target target) {
        JsonNode card = readAgentCard(target);
        String title = safeText(card.path("name"), target.token());
        List<CardSkill> skills = new ArrayList<>();
        for (JsonNode skill : card.path("skills")) {
            if (skills.size() == 128) break;
            skills.add(new CardSkill(safeText(skill.path("id"), target.token()),
                    safeText(skill.path("name"), target.token()), safeText(skill.path("description"), target.token())));
        }
        return new AgentCard(title, safeText(card.path("description"), target.token()),
                safeText(card.path("version"), target.token()), List.copyOf(skills), card.path("capabilities").path("streaming").asBoolean(false));
    }

    private JsonNode readAgentCard(Target target) {
        URI address = target.uri();
        if (address.getPath().isEmpty() || address.getPath().equals("/")) {
            address = address.resolve("/.well-known/agent-card.json");
        }
        var response = request(builder(target, address).GET().header("Accept", "application/json")
                .header("A2A-Version", "1.0").build(), null);
        requireSuccess(response);
        JsonNode card = readJson(response.body());
        if (card.path("name").asString("").isBlank() || !card.path("skills").isArray()) {
            throw upstream("A2A Agent Card 缺少名称或技能数组");
        }
        return card;
    }

    public class A2aSession {
        private final Target target;
        private final String tenant;

        private A2aSession(Target target, String tenant) {
            this.target = target;
            this.tenant = tenant;
        }

        public A2aResult sendMessage(String text) {
            return sendMessage(text, UUID.randomUUID().toString());
        }

        public A2aResult sendMessage(String text, String messageId) {
            if (text == null || text.isBlank() || text.length() > 30_000) {
                throw new IllegalArgumentException("A2A 委派文本应为 1 至 30000 个字符");
            }
            String id = a2aId(messageId, "消息 ID");
            JsonNode result = rpc("SendMessage", Map.of(
                    "message", Map.of("messageId", id, "role", "ROLE_USER", "parts", List.of(Map.of("text", text))),
                    "configuration", Map.of("returnImmediately", true, "acceptedOutputModes", List.of("text/plain"))));
            if (result.path("task").isObject()) return readTask(result.path("task"), null);
            JsonNode message = result.path("message");
            if (!message.isObject() || !message.path("parts").isArray()) throw upstream("A2A 返回缺少消息或任务");
            return new A2aResult(null, remoteId(message.path("contextId")), "completed", collectText(message.path("parts")));
        }

        public A2aResult getTask(String taskId) {
            String id = a2aId(taskId, "任务 ID");
            return readTask(rpc("GetTask", Map.of("id", id, "historyLength", 0)), id);
        }

        public A2aResult cancelTask(String taskId) {
            String id = a2aId(taskId, "任务 ID");
            return readTask(rpc("CancelTask", Map.of("id", id)), id);
        }

        private JsonNode rpc(String method, Map<String, ?> input) {
            String id = UUID.randomUUID().toString();
            var params = new LinkedHashMap<String, Object>(input);
            if (!tenant.isEmpty()) params.put("tenant", tenant);
            String body = JSON.writeValueAsString(Map.of("jsonrpc", "2.0", "id", id, "method", method, "params", params));
            var response = request(builder(target, target.uri()).header("Content-Type", "application/json")
                    .header("Accept", "application/json, application/a2a+json").header("A2A-Version", "1.0")
                    .POST(HttpRequest.BodyPublishers.ofString(body)).build(), null);
            requireSuccess(response);
            JsonNode outcome = readJson(response.body());
            if (!"2.0".equals(outcome.path("jsonrpc").asString()) || !id.equals(outcome.path("id").asString())
                    || outcome.has("error") || !outcome.path("result").isObject()) {
                throw upstream("A2A 返回错误或结果与请求不对应");
            }
            return outcome.path("result");
        }

        private A2aResult readTask(JsonNode task, String expectedId) {
            String id = remoteId(task.path("id"));
            String state = task.path("status").path("state").asString("");
            if (id == null || expectedId != null && !expectedId.equals(id) || !state.startsWith("TASK_STATE_")) {
                throw upstream("A2A 返回无效的任务标识或状态");
            }
            state = state.substring("TASK_STATE_".length()).toLowerCase(Locale.ROOT).replace('_', '-');
            if (!Set.of("submitted", "working", "input-required", "auth-required", "completed", "canceled",
                    "failed", "rejected", "unknown", "unspecified").contains(state)) throw upstream("A2A 任务状态不受支持");
            var parts = new StringBuilder();
            addParts(parts, task.path("status").path("message").path("parts"));
            for (JsonNode artifact : task.path("artifacts")) addParts(parts, artifact.path("parts"));
            return new A2aResult(id, remoteId(task.path("contextId")), state, parts.toString());
        }

        private String collectText(JsonNode entries) {
            var text = new StringBuilder();
            addParts(text, entries);
            return text.toString();
        }

        private void addParts(StringBuilder text, JsonNode entries) {
            for (JsonNode part : entries) {
                String value = safeText(part.path("text"), target.token());
                if (value.isBlank()) continue;
                if (!text.isEmpty() && text.length() < 20_000) text.append('\n');
                text.append(value, 0, Math.min(20_000 - text.length(), value.length()));
                if (text.length() == 20_000) return;
            }
        }

        private String remoteId(JsonNode node) {
            String value = node.asString("");
            if (value.isEmpty()) return null;
            if (target.token() != null && value.contains(target.token())) throw upstream("A2A 任务标识无效");
            return a2aId(value, "远端标识");
        }
    }

    private static String a2aId(String value, String label) {
        if (value == null || value.isBlank() || value.length() > 256 || value.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("A2A " + label + " 无效");
        }
        return value;
    }

    private HttpRequest.Builder builder(Target target, URI address) {
        var builder = HttpRequest.newBuilder(address).timeout(REQUEST_TIMEOUT);
        if (target.token() != null) builder.header("Authorization", "Bearer " + target.token());
        return builder;
    }

    private HttpResponse<String> request(HttpRequest request, Integer responseId) {
        var pending = http.sendAsync(request, info -> new BoundedBody(responseId,
                info.headers().firstValue("Content-Type").orElse("").toLowerCase(Locale.ROOT).startsWith("text/event-stream")));
        try {
            return pending.get(REQUEST_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException failure) {
            pending.cancel(true);
            Thread.currentThread().interrupt();
            throw upstream("外部连接请求已中断");
        } catch (TimeoutException failure) {
            pending.cancel(true);
            throw upstream("外部连接未在限定时间内响应");
        } catch (ExecutionException failure) {
            throw upstream("外部连接请求或响应读取失败");
        }
    }

    private void requireSuccess(HttpResponse<?> response) {
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw upstream("外部连接返回 HTTP " + response.statusCode());
        }
    }

    private JsonNode readJson(String body) {
        try {
            return JSON.readTree(body);
        } catch (RuntimeException failure) {
            throw upstream("外部连接返回的 JSON 无效");
        }
    }

    private static String safeText(JsonNode node, String token) {
        String value = node.asString("");
        if (token != null) value = value.replace(token, "[凭据已隐藏]");
        return value.substring(0, Math.min(2_000, value.length()));
    }

    private static JsonNode redact(JsonNode node, String token) {
        if (token == null) return node;
        if (node.isObject()) {
            var result = JSON.createObjectNode();
            for (var field : node.properties()) result.set(field.getKey().replace(token, "[凭据已隐藏]"), redact(field.getValue(), token));
            return result;
        }
        if (node.isArray()) {
            var result = JSON.createArrayNode();
            node.forEach(item -> result.add(redact(item, token)));
            return result;
        }
        return node.isString() ? JSON.getNodeFactory().stringNode(node.asString().replace(token, "[凭据已隐藏]")) : node;
    }

    private static ResponseStatusException upstream(String message) { return failure(HttpStatus.BAD_GATEWAY, message); }

    private static ResponseStatusException failure(HttpStatus status, String message) {
        return new ResponseStatusException(status, message);
    }

    private class McpSession implements McpLink {
        private final Target target;
        private String protocol;
        private String session;
        private int nextId;

        McpSession(Target target) {
            this.target = target;
            String requested = target.profile() == null ? "2025-11-25" : target.profile();
            if (MODERN.equals(requested)) {
                protocol = MODERN;
                return;
            }
            try {
                JsonNode result = call("initialize", Map.of("protocolVersion", requested, "capabilities", Map.of(),
                        "clientInfo", CLIENT_INFO));
                protocol = result.path("protocolVersion").asString("");
                if (!LEGACY_VERSIONS.contains(protocol) || !result.path("capabilities").isObject()) {
                    throw upstream("MCP 服务未协商可用协议");
                }
                post("notifications/initialized", Map.of(), null);
            } catch (RuntimeException failure) {
                close();
                throw failure;
            }
        }

        @Override public String credential() { return target.token(); }

        @Override public JsonNode call(String method, Map<String, ?> params) {
            int id = ++nextId;
            JsonNode body = readJson(post(method, params, id).body());
            if (!"2.0".equals(body.path("jsonrpc").asString()) || !body.path("id").isIntegralNumber()
                    || body.path("id").asInt() != id || !body.path("result").isObject() || body.has("error")) {
                throw upstream("MCP 返回错误或无对应请求的结果");
            }
            return body.path("result");
        }

        private HttpResponse<String> post(String method, Map<String, ?> supplied, Integer id) {
            var params = new LinkedHashMap<String, Object>(supplied);
            var message = new LinkedHashMap<String, Object>();
            message.put("jsonrpc", "2.0");
            if (id != null) message.put("id", id);
            message.put("method", method);
            var builder = withSession(builder(target, target.uri()))
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json, text/event-stream");
            if (MODERN.equals(protocol)) {
                builder.header("Mcp-Method", method);
                if (params.get("name") instanceof String name) builder.header("Mcp-Name", name);
                params.put("_meta", Map.of("io.modelcontextprotocol/protocolVersion", MODERN,
                        "io.modelcontextprotocol/clientInfo", CLIENT_INFO, "io.modelcontextprotocol/clientCapabilities", Map.of()));
            }
            if (!params.isEmpty()) message.put("params", params);
            String payload = JSON.writeValueAsString(message);
            if (payload.getBytes(StandardCharsets.UTF_8).length > BODY_LIMIT) {
                throw new IllegalArgumentException("MCP 请求超过大小限制");
            }
            var response = request(builder.POST(HttpRequest.BodyPublishers.ofString(payload)).build(), id);
            requireSuccess(response);
            if (method.equals("initialize")) session = response.headers().firstValue("Mcp-Session-Id").orElse(null);
            return response;
        }

        private HttpRequest.Builder withSession(HttpRequest.Builder builder) {
            if (protocol != null) builder.header("MCP-Protocol-Version", protocol);
            if (session != null) builder.header("Mcp-Session-Id", session);
            return builder;
        }

        @Override public void close() {
            if (session == null) return;
            try {
                request(withSession(builder(target, target.uri())).DELETE().build(), null);
            } catch (RuntimeException ignored) {
                // Compatibility with servers that do not implement session deletion.
            }
        }
    }

    private static class BoundedBody implements HttpResponse.BodySubscriber<String> {
        private final CompletableFuture<String> body = new CompletableFuture<>();
        private final ByteArrayOutputStream received = new ByteArrayOutputStream();
        private final StringBuilder eventData = new StringBuilder();
        private final Integer responseId;
        private final boolean sse;
        private Flow.Subscription subscription;
        private int size;

        BoundedBody(Integer responseId, boolean sse) { this.responseId = responseId; this.sse = sse; }
        @Override public CompletionStage<String> getBody() { return body; }
        @Override public void onSubscribe(Flow.Subscription subscription) {
            this.subscription = subscription;
            subscription.request(1);
        }

        @Override public void onNext(List<ByteBuffer> buffers) {
            for (ByteBuffer buffer : buffers) {
                if (buffer.remaining() > BODY_LIMIT - size) {
                    subscription.cancel();
                    body.completeExceptionally(new IllegalStateException("响应过大"));
                    return;
                }
                size += buffer.remaining();
                if (sse && responseId != null) {
                    while (buffer.hasRemaining()) {
                        if (readEventByte(buffer.get())) { subscription.cancel(); return; }
                    }
                    continue;
                }
                byte[] bytes = new byte[buffer.remaining()];
                buffer.get(bytes);
                received.writeBytes(bytes);
            }
            subscription.request(1);
        }

        @Override public void onError(Throwable throwable) { body.completeExceptionally(throwable); }
        @Override public void onComplete() {
            if (!sse || responseId == null) body.complete(received.toString(StandardCharsets.UTF_8));
            else if (!body.isDone()) body.completeExceptionally(new IllegalStateException("流响应缺少对应结果"));
        }

        private boolean readEventByte(byte value) {
            if (value != '\n') {
                received.write(value);
                return false;
            }
            String line = received.toString(StandardCharsets.UTF_8);
            received.reset();
            if (line.endsWith("\r")) line = line.substring(0, line.length() - 1);
            if (line.startsWith("data:")) {
                if (!eventData.isEmpty()) eventData.append('\n');
                eventData.append(line.startsWith("data: ") ? line.substring(6) : line.substring(5));
            } else if (line.isEmpty() && !eventData.isEmpty()) {
                String data = eventData.toString();
                eventData.setLength(0);
                JsonNode frame;
                try { frame = JSON.readTree(data); } catch (RuntimeException malformed) { return false; }
                if (frame.path("id").isIntegralNumber() && frame.path("id").asInt() == responseId) {
                    body.complete(data);
                    return true;
                }
            }
            return false;
        }
    }

    private record Target(URI uri, String profile, String token) {}
    private record DiscoveryKey(String projectId, String id, int revision) {}
    private record Discovery(long expiresAt, List<RemoteTool> tools) {}
    public record Probe(String protocol, List<RemoteTool> tools, AgentCard agentCard, boolean live) {}
    public record RemoteTool(String name, String description, Map<String, Object> inputSchema) {}
    public record RemoteResource(String uri, String name, String description) {}
    public record AgentCard(String name, String description, String version, List<CardSkill> skills, boolean streaming) {}
    public record CardSkill(String id, String name, String description) {}
    public record A2aResult(String taskId, String contextId, String state, String text) {}
}
