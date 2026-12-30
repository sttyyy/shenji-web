package cn.shenji.web.workflow;

import static cn.shenji.web.workflow.WorkflowDefinition.JSON;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import tools.jackson.core.type.TypeReference;

/** Executes only with an operator-registered, locally cached Linux image. */
@Component
public class IsolatedWorkflowWorker {
    private static final int LIMIT = 1024 * 1024;
    private static final String PYTHON = """
            import base64, contextlib, json, sys
            request = json.loads(base64.b64decode("__WORKFLOW_PAYLOAD__"))
            scope = {"input": request["input"]}
            with contextlib.redirect_stdout(sys.stderr):
                exec(compile(request["code"], "<audit-workflow>", "exec"), scope)
            print(json.dumps(scope["result"], ensure_ascii=False, allow_nan=False))
            """;
    private static final String NODE = """
            const input = JSON.parse(Buffer.from("__WORKFLOW_PAYLOAD__", "base64").toString("utf8"));
            const Fn = Object.getPrototypeOf(async () => {}).constructor;
            console.log = console.error;
            new Fn("input", "require", input.code)(input.input, require).then(value => {
              process.stdout.write(JSON.stringify(value));
            }).catch(() => { process.exitCode = 1; });
            """;
    private static final String PYTHON_SNIPPET = """
            import base64, contextlib, json
            code = base64.b64decode("__WORKFLOW_PAYLOAD__").decode("utf-8")
            class Capture:
                text = ""
                def write(self, value):
                    self.text += value[:max(0, 8000 - len(self.text))]
                    return len(value)
                def flush(self):
                    pass
            out = Capture()
            scope = {"__name__": "__main__"}
            try:
                with contextlib.redirect_stdout(out), contextlib.redirect_stderr(out):
                    exec(compile(code, "<audit-sandbox>", "exec"), scope)
                print(json.dumps({"stdout": out.text, "result": scope.get("result")}, ensure_ascii=False, allow_nan=False))
            except BaseException as error:
                print(json.dumps({"stdout": out.text, "error": type(error).__name__ + ": " + str(error)[:2000]}, ensure_ascii=False))
            """;
    private static final String NODE_SNIPPET = """
            const { format } = require('node:util');
            const code = Buffer.from("__WORKFLOW_PAYLOAD__", 'base64').toString('utf8');
            const AsyncFunction = Object.getPrototypeOf(async () => {}).constructor;
            let stdout = '';
            const capture = (...values) => { stdout += (format(...values) + '\\n').slice(0, Math.max(0, 8000 - stdout.length)); };
            const console = {log: capture, error: capture, warn: capture, info: capture, table: capture};
            (async () => {
              try {
                const result = await new AsyncFunction('console', 'require', code)(console, require);
                process.stdout.write(JSON.stringify({stdout, result: result ?? null}));
              } catch (error) {
                process.stdout.write(JSON.stringify({stdout, error: String(error).slice(0, 2000)}));
              }
            })();
            """;
    private static final Map<String, List<String>> ENTRIES = Map.of(
            "python", List.of("python", "-I", "-"),
            "node", List.of("node", "-"),
            "shell", List.of("/bin/sh", "-s"),
            "specialist", List.of("python", "-I", "/opt/shenji/worker.py"));
    private final Map<String, String> images;
    private final String docker;
    private final String host;

    public IsolatedWorkflowWorker(Environment environment) {
        String configured = environment.getProperty("SHENJI_WORKFLOW_WORKER_IMAGES", "").strip();
        Map<String, String> registered = new LinkedHashMap<>();
        if (!configured.isEmpty()) registered.putAll(JSON.readValue(configured, new TypeReference<Map<String, String>>() {}));
        String specialist = environment.getProperty("SHENJI_SPECIALIST_WORKER_IMAGE", "").strip();
        if (!specialist.isEmpty()) registered.put("specialist", specialist);
        registered.forEach((runtime, image) -> {
            if (!ENTRIES.containsKey(runtime) || !image.matches("sha256:[a-f0-9]{64}")) {
                throw new IllegalArgumentException("Worker 须绑定已支持运行时的本地镜像 ID");
            }
        });
        images = Map.copyOf(registered);
        docker = environment.getProperty("SHENJI_WORKFLOW_DOCKER", "docker");
        String defaultHost = System.getProperty("os.name", "").startsWith("Windows")
                ? "npipe:////./pipe/dockerDesktopLinuxEngine" : "unix:///var/run/docker.sock";
        host = environment.getProperty("SHENJI_WORKFLOW_DOCKER_HOST", defaultHost);
        if (!host.matches("(npipe:////\\./pipe/[A-Za-z0-9_.-]+|unix:///[^\\r\\n]+)")) {
            throw new IllegalArgumentException("脚本 Worker 仅连接本机容器服务");
        }
    }

    public String image(String runtime) { return images.get(runtime); }

    public Object execute(String runtime, String image, String code, Object input, BooleanSupplier active) throws IOException, InterruptedException {
        if (!List.of("python", "node", "shell").contains(runtime) || image == null || !image.equals(images.get(runtime))) {
            throw new IllegalArgumentException("脚本运行镜像已变更，请重新发布");
        }
        return container(runtime, image, payload(runtime, code, input), LIMIT, Duration.ofSeconds(30), active);
    }

    public Object executeSnippet(String runtime, String code) throws IOException, InterruptedException {
        if (!List.of("python", "node").contains(runtime)) throw new IllegalArgumentException("请选择 Python 或 JavaScript");
        String image = images.get(runtime);
        if (image == null) throw new IllegalArgumentException("此沙箱运行时未配置，请查看设置中的运行时状态");
        byte[] bytes = code.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > 32_000) throw new IllegalArgumentException("代码块超过 32 KB");
        String wrapper = "python".equals(runtime) ? PYTHON_SNIPPET : NODE_SNIPPET;
        byte[] source = wrapper.replace("__WORKFLOW_PAYLOAD__", Base64.getEncoder().encodeToString(bytes)).getBytes(StandardCharsets.UTF_8);
        return container(runtime, image, source, 128 * 1024, Duration.ofSeconds(30), () -> !Thread.currentThread().isInterrupted());
    }

    public Object specialist(Object input, BooleanSupplier active) throws IOException, InterruptedException {
        String image = images.get("specialist");
        if (image == null) throw new IllegalArgumentException("专项 Worker 未配置，请在设置的运行时分区检查状态");
        return container("specialist", image, JSON.writeValueAsBytes(input), 17 * LIMIT, Duration.ofSeconds(150), active);
    }

    private Object container(String runtime, String image, byte[] payload, int limit, Duration timeout,
            BooleanSupplier active) throws IOException, InterruptedException {
        boolean specialist = "specialist".equals(runtime);
        String name = "shenji-workflow-" + UUID.randomUUID();
        List<String> entry = ENTRIES.get(runtime);
        List<String> args = new ArrayList<>(List.of(docker, "--host", host, "run", "--rm", "--pull=never",
                "--name", name, "--network=none", "--read-only", "--user", "65534:65534", "--cap-drop=ALL",
                "--security-opt=no-new-privileges", "--pids-limit=48", "--cpus=1",
                specialist ? "--memory=768m" : "--memory=192m",
                "--tmpfs", specialist ? "/tmp:rw,noexec,nosuid,size=96m" : "/tmp:rw,noexec,nosuid,size=16m",
                "--workdir", "/tmp", "-i", "--entrypoint", entry.get(0), image));
        args.addAll(entry.subList(1, entry.size()));
        if (payload.length > limit) throw new IllegalArgumentException("Worker 输入超过允许容量");
        Process process;
        try {
            process = builder(args).start();
        } catch (IOException failure) {
            throw new IllegalArgumentException("脚本 Worker 容器命令无法启动");
        }
        var writing = task(() -> {
            try (var stream = process.getOutputStream()) { stream.write(payload); }
            return null;
        });
        var reading = task(() -> {
            try (var stream = process.getInputStream()) { return stream.readNBytes(limit + 1); }
        });
        long end = System.nanoTime() + timeout.toNanos();
        try {
            while (!process.waitFor(200, TimeUnit.MILLISECONDS)) {
                if (!active.getAsBoolean()) throw new InterruptedException("节点运行已取消");
                if (System.nanoTime() >= end) throw new IOException("Worker 运行超时");
                if (reading.isDone() && reading.get().length > limit) throw new IllegalArgumentException("Worker 输出超过允许容量");
            }
            if (process.exitValue() == 125) throw new IllegalArgumentException("容器服务、已缓存镜像或隔离参数不可用");
            if (process.exitValue() != 0) throw new IOException("脚本运行异常");
            writing.get(1, TimeUnit.SECONDS);
            byte[] output = reading.get(1, TimeUnit.SECONDS);
            if (output.length > limit) throw new IllegalArgumentException("Worker 输出超过允许容量");
            var value = JSON.readTree(output);
            if (value == null || value.isNull() || value.isMissingNode()) throw new IOException("脚本须返回非空 JSON");
            return JSON.convertValue(value, Object.class);
        } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException | tools.jackson.core.JacksonException failure) {
            throw new IOException("脚本 Worker 返回格式或输出流无效", failure);
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
                remove(name);
            }
            writing.cancel(true);
            reading.cancel(true);
        }
    }

    private static byte[] payload(String runtime, String code, Object input) {
        if (runtime.equals("shell")) {
            String preamble = "IFS= read -r SHENJI_WORKFLOW_INPUT <<'SHENJI_WORKFLOW_DATA'\n"
                    + JSON.writeValueAsString(input) + "\nSHENJI_WORKFLOW_DATA\nexport SHENJI_WORKFLOW_INPUT\n";
            return (preamble + code + "\n").getBytes(StandardCharsets.UTF_8);
        }
        var request = new LinkedHashMap<String, Object>();
        request.put("code", code);
        request.put("input", input);
        String payload = Base64.getEncoder().encodeToString(JSON.writeValueAsBytes(request));
        return (runtime.equals("python") ? PYTHON : NODE).replace("__WORKFLOW_PAYLOAD__", payload).getBytes(StandardCharsets.UTF_8);
    }

    private ProcessBuilder builder(List<String> command) {
        var builder = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD);
        builder.environment().remove("DOCKER_CONTEXT");
        return builder;
    }

    private void remove(String name) {
        try {
            var cleanup = builder(List.of(docker, "--host", host, "rm", "--force", name))
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
            if (!cleanup.waitFor(2, TimeUnit.SECONDS)) cleanup.destroyForcibly();
        } catch (IOException ignored) {
            // The process was already stopped locally.
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private static <T> FutureTask<T> task(java.util.concurrent.Callable<T> callable) {
        var task = new FutureTask<>(callable);
        var thread = new Thread(task, "shenji-workflow-worker-io");
        thread.setDaemon(true);
        thread.start();
        return task;
    }
}
