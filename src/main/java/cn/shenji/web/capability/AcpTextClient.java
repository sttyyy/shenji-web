package cn.shenji.web.capability;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Bounded ACP exchange for executables explicitly configured by the host operator.
 * The process runs as the service account; the transport does not sandbox that process.
 */
@Component
public class AcpTextClient {
    private static final JsonMapper JSON = new JsonMapper();
    private static final int MAX_LINE_BYTES = 128 * 1024;
    private static final int MAX_TOTAL_BYTES = 1024 * 1024;
    private static final int MAX_OUTPUT_CHARS = 64_000;
    private static final Set<String> SHELLS = Set.of("cmd", "powershell", "pwsh", "wscript", "cscript", "sh",
            "bash", "zsh", "fish", "dash", "ksh");
    private static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(45);
    private final Map<String, Profile> profiles;
    private final Environment environment;
    private final Semaphore capacity = new Semaphore(4);

    public AcpTextClient(Environment environment) {
        this.environment = environment;
        this.profiles = readProfiles(environment.getProperty("SHENJI_ACP_PROFILES", ""));
    }

    public List<ProfileInfo> profiles() {
        return profiles.keySet().stream().sorted().map(ProfileInfo::new).toList();
    }

    public String prompt(String profileId, String text, Duration timeout, BooleanSupplier cancelled) throws IOException {
        Profile profile = profileId == null ? null : profiles.get(profileId);
        if (profile == null) {
            throw new IllegalArgumentException("ACP 配置未在本机服务中启用");
        }
        if (text == null || text.isBlank() || text.length() > 20_000) {
            throw new IllegalArgumentException("ACP 文本应为 1 到 20000 个字符");
        }
        Duration limit = timeout == null ? DEFAULT_TIMEOUT : timeout;
        if (limit.isZero() || limit.isNegative() || limit.compareTo(Duration.ofMinutes(5)) > 0) {
            throw new IllegalArgumentException("ACP 超时应大于零且不超过五分钟");
        }
        BooleanSupplier stop = cancelled == null ? () -> false : cancelled;
        if (stop.getAsBoolean() || Thread.currentThread().isInterrupted()) {
            throw cancelled();
        }
        if (!capacity.tryAcquire()) {
            throw new IOException("ACP 并行调用已达到上限");
        }
        try {
            return delegate(profile, text, limit, stop);
        } finally {
            capacity.release();
        }
    }

    private String delegate(Profile profile, String text, Duration limit, BooleanSupplier stop) throws IOException {
        long deadline = System.nanoTime() + limit.toNanos();
        Path workspace = Files.createTempDirectory("shenji-acp-").toRealPath();
        try (var transport = new Transport(start(profile, workspace))) {
            String session = null;
            try {
                var initialized = transport.request(1, "initialize", Map.of(
                        "protocolVersion", 1,
                        "clientCapabilities", Map.of(),
                        "clientInfo", Map.of("name", "shenji-web", "version", "1.0.0")
                ), deadline, stop, null, null);
                JsonNode protocol = initialized.path("protocolVersion");
                if (!protocol.isIntegralNumber() || protocol.intValue() != 1) {
                    throw new IOException("ACP 子智能体未协商协议 v1");
                }

                var created = transport.request(2, "session/new", Map.of("cwd", workspace.toString(),
                        "mcpServers", List.of()), deadline, stop, null, null);
                JsonNode id = created.path("sessionId");
                if (!id.isTextual() || id.textValue().isBlank() || id.textValue().length() > 512) {
                    throw new IOException("ACP 子智能体未返回有效会话");
                }
                session = id.textValue();

                var output = new StringBuilder();
                var response = transport.request(3, "session/prompt", Map.of(
                        "sessionId", session, "prompt", List.of(Map.of("type", "text", "text", text))
                ), deadline, stop, session, output);
                if (!"end_turn".equals(response.path("stopReason").stringValue()) || output.toString().isBlank()) {
                    throw new IOException("ACP 子智能体未完成文本回复");
                }
                return output.toString();
            } catch (IOException failure) {
                if (session != null) {
                    transport.cancel(session);
                }
                throw failure;
            }
        } finally {
            removeWorkspace(workspace);
        }
    }

    private Process start(Profile profile, Path workspace) throws IOException {
        var argv = new ArrayList<String>(profile.args().size() + 1);
        argv.add(profile.command().toString());
        argv.addAll(profile.args());
        var builder = new ProcessBuilder(argv).directory(workspace.toFile()).redirectError(ProcessBuilder.Redirect.DISCARD);
        var env = builder.environment();
        String systemRoot = env.get("SystemRoot");
        env.clear();
        if (systemRoot != null) {
            env.put("SystemRoot", systemRoot);
        }
        String cwd = workspace.toString();
        for (String name : List.of("HOME", "USERPROFILE", "APPDATA", "LOCALAPPDATA", "TEMP", "TMP", "TMPDIR")) {
            env.put(name, cwd);
        }
        for (String name : profile.envRefs()) {
            String value = environment.getProperty(name);
            if (value != null) {
                env.put(name, value);
            }
        }
        try {
            return builder.start();
        } catch (IOException failure) {
            throw new IOException("无法启动已配置的 ACP 子智能体");
        }
    }

    private static Map<String, Profile> readProfiles(String raw) {
        if (raw.isBlank()) {
            return Map.of();
        }
        try {
            if (raw.length() > 100_000) {
                throw new IllegalArgumentException();
            }
            Map<String, ProfileInput> values = JSON.readValue(raw, new TypeReference<>() {});
            if (values == null || values.size() > 20) {
                throw new IllegalArgumentException();
            }
            Map<String, Profile> profiles = new LinkedHashMap<>();
            for (var row : values.entrySet()) {
                var input = row.getValue();
                if (!row.getKey().matches("[a-z][a-z0-9._-]{0,63}") || input == null
                        || input.command() == null || input.command().contains("\0")) {
                    throw new IllegalArgumentException();
                }
                Path path = Path.of(input.command());
                if (!path.isAbsolute()) {
                    throw new IllegalArgumentException();
                }
                Path command = path.toRealPath();
                String name = command.getFileName().toString().toLowerCase(Locale.ROOT);
                boolean windows = System.getProperty("os.name", "").startsWith("Windows");
                String executableName = name.endsWith(".exe") ? name.substring(0, name.length() - 4) : name;
                if (!Files.isRegularFile(command) || !Files.isExecutable(command) || SHELLS.contains(executableName)
                        || windows && !name.endsWith(".exe")) {
                    throw new IllegalArgumentException();
                }
                var args = input.args() == null ? List.<String>of() : List.copyOf(input.args());
                var refs = input.envRefs() == null ? List.<String>of() : List.copyOf(input.envRefs());
                if (args.size() > 64 || args.stream().anyMatch(arg -> arg.length() > 4096 || arg.indexOf(0) >= 0)
                        || args.stream().mapToInt(String::length).sum() > 20_000
                        || refs.size() > 16 || refs.stream().anyMatch(ref -> !ref.matches("[A-Za-z_][A-Za-z0-9_]{0,127}"))) {
                    throw new IllegalArgumentException();
                }
                profiles.put(row.getKey(), new Profile(command, args, refs));
            }
            return Map.copyOf(profiles);
        } catch (IOException | RuntimeException failure) {
            throw new IllegalArgumentException("SHENJI_ACP_PROFILES 含无效的已批准程序、参数或环境变量引用");
        }
    }

    private static InterruptedIOException cancelled() {
        return new InterruptedIOException("ACP 子智能体请求已取消");
    }

    private static void removeWorkspace(Path workspace) {
        try {
            if (!workspace.getFileName().toString().startsWith("shenji-acp-")
                    || !workspace.toRealPath().equals(workspace)) {
                return;
            }
            Files.walkFileTree(workspace, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attributes) throws IOException {
                    if (!dir.toRealPath().startsWith(workspace)) {
                        throw new IOException("ACP 临时目录包含外部链接");
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                    Files.deleteIfExists(file);
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult postVisitDirectory(Path dir, IOException failure) throws IOException {
                    if (failure != null) {
                        throw failure;
                    }
                    Files.deleteIfExists(dir);
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException ignored) {
            // Cleanup leaves any directory outside the owned launch path untouched.
        }
    }

    public record ProfileInfo(String id) {}
    private record Profile(Path command, List<String> args, List<String> envRefs) {}
    private record ProfileInput(String command, List<String> args, List<String> envRefs) {}
    private record Inbound(byte[] bytes, IOException failure) {}

    private static final class Transport implements AutoCloseable {
        private final Process process;
        private final ArrayBlockingQueue<Inbound> fromAgent = new ArrayBlockingQueue<>(32);
        private final ArrayBlockingQueue<byte[]> toAgent = new ArrayBlockingQueue<>(32);
        private final AtomicReference<IOException> writeFailure = new AtomicReference<>();
        private final Set<ProcessHandle> descendants = new LinkedHashSet<>();
        private final Thread reader;
        private final Thread writer;

        Transport(Process process) {
            this.process = process;
            this.reader = worker("shenji-acp-reader", this::read);
            this.writer = worker("shenji-acp-writer", this::write);
        }

        JsonNode request(int id, String method, Map<String, ?> params, long deadline, BooleanSupplier stop,
                String session, StringBuilder output) throws IOException {
            timeRemaining(deadline, stop);
            submit(Map.of("jsonrpc", "2.0", "id", id, "method", method, "params", params));
            try {
                while (true) {
                    long remaining = timeRemaining(deadline, stop);
                    process.descendants().forEach(descendants::add);
                    Inbound frame = fromAgent.poll(Math.min(remaining, TimeUnit.MILLISECONDS.toNanos(100)),
                            TimeUnit.NANOSECONDS);
                    if (frame == null) {
                        if (writeFailure.get() != null) {
                            throw writeFailure.get();
                        }
                        continue;
                    }
                    if (frame.failure() != null) {
                        throw frame.failure();
                    }
                    JsonNode value = decode(frame.bytes());
                    JsonNode rpcId = value.path("id");
                    if (value.path("method").isTextual()) {
                        handleMethod(value, rpcId, session, output);
                    } else if (!rpcId.isIntegralNumber() || !rpcId.canConvertToInt() || rpcId.intValue() != id) {
                        throw new IOException("ACP 子智能体响应标识与当前请求不匹配");
                    } else if (value.has("error") || !value.path("result").isObject()) {
                        throw new IOException("ACP 子智能体拒绝了请求或返回无效结果");
                    } else {
                        return value.path("result");
                    }
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw cancelled();
            }
        }

        private static long timeRemaining(long deadline, BooleanSupplier stop) throws IOException {
            if (stop.getAsBoolean() || Thread.currentThread().isInterrupted()) {
                throw cancelled();
            }
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) {
                throw new IOException("ACP 子智能体请求超时");
            }
            return remaining;
        }

        private void handleMethod(JsonNode message, JsonNode id, String session, StringBuilder output) throws IOException {
            String method = message.path("method").textValue();
            if (id.isTextual() || id.isIntegralNumber()) {
                if ("session/request_permission".equals(method)) {
                    submit(Map.of("jsonrpc", "2.0", "id", id, "result",
                            Map.of("outcome", Map.of("outcome", "cancelled"))));
                } else {
                    submit(Map.of("jsonrpc", "2.0", "id", id,
                            "error", Map.of("code", -32601, "message", "Client capability not available")));
                }
            } else if (output != null && "session/update".equals(method)) {
                JsonNode params = message.path("params");
                JsonNode update = params.path("update");
                JsonNode content = update.path("content");
                if (session.equals(params.path("sessionId").stringValue())
                        && "agent_message_chunk".equals(update.path("sessionUpdate").stringValue())
                        && "text".equals(content.path("type").stringValue()) && content.path("text").isTextual()) {
                    String chunk = content.path("text").textValue();
                    if (output.length() + chunk.length() > MAX_OUTPUT_CHARS) {
                        throw new IOException("ACP 文本超过最大输出长度");
                    }
                    output.append(chunk);
                }
            }
        }

        void cancel(String session) {
            try {
                submit(Map.of("jsonrpc", "2.0", "method", "session/cancel", "params", Map.of("sessionId", session)));
                process.waitFor(150, TimeUnit.MILLISECONDS);
            } catch (IOException ignored) {
                // Termination follows even when the transport is unavailable.
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }

        private static JsonNode decode(byte[] bytes) throws IOException {
            try {
                JsonNode message = JSON.readTree(bytes);
                if (message == null || !message.isObject() || !"2.0".equals(message.path("jsonrpc").stringValue())) {
                    throw new IOException("ACP 子智能体输出无效 JSON-RPC 消息");
                }
                return message;
            } catch (RuntimeException invalid) {
                throw new IOException("ACP 子智能体输出无效 JSON-RPC 消息");
            }
        }

        private void submit(Map<String, ?> message) throws IOException {
            byte[] bytes = JSON.writeValueAsBytes(message);
            if (bytes.length > MAX_LINE_BYTES || !toAgent.offer(bytes)) {
                throw new IOException("ACP 请求超过传输上限或子智能体未消费输入");
            }
        }

        private void read() {
            try (var input = new BufferedInputStream(process.getInputStream())) {
                var line = new ByteArrayOutputStream();
                int total = 0;
                int next;
                while ((next = input.read()) >= 0) {
                    if (++total > MAX_TOTAL_BYTES || line.size() >= MAX_LINE_BYTES) {
                        throw new IOException("ACP 标准输出超过传输上限");
                    }
                    if (next == '\n') {
                        if (line.size() > 0) {
                            fromAgent.put(new Inbound(line.toByteArray(), null));
                            line.reset();
                        }
                    } else {
                        line.write(next);
                    }
                }
                fromAgent.put(new Inbound(null, new IOException("ACP 子智能体已退出")));
            } catch (IOException failure) {
                try {
                    fromAgent.put(new Inbound(null, new IOException("ACP 标准输出不可用或超过传输上限")));
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }

        private void write() {
            try (var output = process.getOutputStream()) {
                while (!Thread.currentThread().isInterrupted()) {
                    output.write(toAgent.take());
                    output.write('\n');
                    output.flush();
                }
            } catch (IOException failure) {
                writeFailure.set(new IOException("ACP 子智能体输入流已关闭"));
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }

        private static Thread worker(String name, Runnable action) {
            var thread = new Thread(action, name);
            thread.setDaemon(true);
            thread.start();
            return thread;
        }

        @Override
        public void close() {
            process.descendants().forEach(descendants::add);
            descendants.forEach(child -> {
                if (child.isAlive()) {
                    child.destroyForcibly();
                }
            });
            process.destroyForcibly();
            reader.interrupt();
            writer.interrupt();
            try {
                process.waitFor(300, TimeUnit.MILLISECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
