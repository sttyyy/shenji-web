package cn.shenji.web.run;

import cn.shenji.web.workflow.IsolatedWorkflowWorker;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/v1/projects/{projectId}/runs/{runId}/sandbox")
class RunSandboxController {
    private final RunStore store;
    private final IsolatedWorkflowWorker worker;
    private final Semaphore slots = new Semaphore(2);
    private final Set<String> activeRuns = ConcurrentHashMap.newKeySet();

    RunSandboxController(RunStore store, IsolatedWorkflowWorker worker) {
        this.store = store;
        this.worker = worker;
    }

    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
    Map<String, Object> execute(@PathVariable String projectId, @PathVariable String runId, @RequestBody Snippet input) {
        var run = store.get(runId);
        if (!projectId.equals(run.projectId())) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "本项目中找不到任务");
        if (!"completed".equals(run.status())) throw new ResponseStatusException(HttpStatus.CONFLICT, "请从已完成的回复运行代码");
        if (input.runtime() == null || !Set.of("python", "node").contains(input.runtime())
                || input.code() == null || input.code().isBlank() || input.code().length() > 32_000) {
            throw new IllegalArgumentException("请提供不超过 32 KB 的 Python 或 JavaScript 代码块");
        }
        if (!slots.tryAcquire()) throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "沙箱正忙，请稍后重试");
        if (!activeRuns.add(runId)) {
            slots.release();
            throw new ResponseStatusException(HttpStatus.CONFLICT, "本轮回复已有代码正在运行");
        }
        String executionId = UUID.randomUUID().toString();
        var event = new LinkedHashMap<String, Object>(Map.of("executionId", executionId, "runtime", input.runtime(), "attempt", run.attempt()));
        try {
            store.append(runId, "sandbox.code_started", event);
            try {
                Object value = worker.executeSnippet(input.runtime(), input.code());
                if (!(value instanceof Map<?, ?> output)) throw new IOException("沙箱结果格式无效");
                for (String key : Set.of("stdout", "result", "error")) {
                    if (output.get(key) != null) event.put(key, output.get(key));
                }
            } catch (IOException | IllegalArgumentException failure) {
                event.put("error", failure.getMessage());
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                event.put("error", "沙箱执行已中断");
            }
            boolean ok = !event.containsKey("error");
            event.put("ok", ok);
            store.append(runId, ok ? "sandbox.code_completed" : "sandbox.code_failed", event);
            return event;
        } finally {
            activeRuns.remove(runId);
            slots.release();
        }
    }

    record Snippet(String runtime, String code) {}
}
