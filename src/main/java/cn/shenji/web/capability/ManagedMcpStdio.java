package cn.shenji.web.capability;

import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.ServerParameters;
import io.modelcontextprotocol.client.transport.StdioClientTransport;
import io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapper;
import io.modelcontextprotocol.spec.McpSchema;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Semaphore;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@Component
class ManagedMcpStdio {
    private static final JsonMapper JSON = new JsonMapper();
    private static final int MAX = 1024 * 1024;
    private final Map<String, Profile> profiles;
    private final Semaphore workers = new Semaphore(4);

    ManagedMcpStdio(Environment environment) {
        String value = environment.getProperty("SHENJI_MCP_STDIO_PROFILES", "").strip();
        if (value.isEmpty()) {
            profiles = Map.of();
        } else {
            profiles = Map.copyOf(JSON.readValue(value, new TypeReference<Map<String, Profile>>() {}));
            if (profiles.size() > 20) throw new IllegalArgumentException("最多注册 20 项 MCP STDIO 配置");
            profiles.forEach((key, profile) -> {
                if (!key.matches("[a-z][a-z0-9._-]{0,63}") || profile.command() == null || !Path.of(profile.command()).isAbsolute()
                        || profile.args() != null && profile.args().size() > 32) {
                    throw new IllegalArgumentException("MCP STDIO 配置需使用绝对可执行文件路径");
                }
            });
        }
    }

    List<String> profiles() { return profiles.keySet().stream().sorted().toList(); }

    McpLink open(String id) {
        Profile profile = profiles.get(id);
        if (profile == null) throw new ResponseStatusException(HttpStatus.CONFLICT, "MCP STDIO 配置未在本机注册");
        if (!workers.tryAcquire()) throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "MCP STDIO 运行数已达上限");
        Path work = null;
        McpSyncClient client = null;
        try {
            Path executable = Path.of(profile.command()).toRealPath();
            if (!Files.isRegularFile(executable) || !Files.isExecutable(executable)) throw new IOException();
            work = Files.createTempDirectory("shenji-mcp-stdio-");
            Path directory = work;
            var arguments = ServerParameters.builder(executable.toString()).args(profile.args() == null ? List.of() : profile.args()).build();
            var transport = new StdioClientTransport(arguments, new JacksonMcpJsonMapper(JSON), MAX) {
                @Override protected ProcessBuilder getProcessBuilder() {
                    var builder = new ProcessBuilder().directory(directory.toFile());
                    var env = builder.environment();
                    String windows = env.get("SystemRoot");
                    env.clear();
                    if (windows != null) env.put("SystemRoot", windows);
                    for (String name : List.of("HOME", "USERPROFILE", "TEMP", "TMP", "TMPDIR")) env.put(name, directory.toString());
                    return builder;
                }
            };
            transport.setStdErrorHandler(ignored -> {});
            client = McpClient.sync(transport).requestTimeout(Duration.ofSeconds(8))
                    .initializationTimeout(Duration.ofSeconds(8)).clientInfo(new McpSchema.Implementation("shenji-web", "1.0.0")).build();
            client.initialize();
            return new Session(client, directory);
        } catch (IOException | RuntimeException failure) {
            release(client, work);
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "无法初始化本机 MCP STDIO 服务");
        }
    }

    private void release(McpSyncClient client, Path directory) {
        try {
            if (client != null) client.close();
        } finally {
            workers.release();
            if (directory != null) {
                try (var paths = Files.walk(directory)) {
                    for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
                } catch (IOException ignored) {
                    // The temporary directory belongs only to the worker.
                }
            }
        }
    }

    private final class Session implements McpLink {
        private final McpSyncClient client;
        private final Path path;

        Session(McpSyncClient client, Path path) { this.client = client; this.path = path; }

        @Override public JsonNode call(String method, Map<String, ?> parameters) {
            try {
                String cursor = (String) parameters.get("cursor");
                Object result = switch (method) {
                    case "tools/list" -> cursor == null ? client.listTools() : client.listTools(cursor);
                    case "tools/call" -> client.callTool(new McpSchema.CallToolRequest((String) parameters.get("name"),
                            JSON.convertValue(parameters.get("arguments"), new TypeReference<Map<String, Object>>() {})));
                    case "resources/list" -> cursor == null ? client.listResources() : client.listResources(cursor);
                    case "resources/read" -> client.readResource(new McpSchema.ReadResourceRequest((String) parameters.get("uri")));
                    default -> throw new IllegalArgumentException("未知 MCP 请求");
                };
                byte[] encoded = JSON.writeValueAsBytes(result);
                if (encoded.length > MAX) throw new IllegalArgumentException("MCP 返回超过容量");
                return JSON.readTree(encoded);
            } catch (RuntimeException failure) {
                throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "MCP STDIO 请求失败或返回无效");
            }
        }

        @Override public void close() { release(client, path); }
    }

    record Profile(String command, List<String> args) {}
}
