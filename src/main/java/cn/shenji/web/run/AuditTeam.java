package cn.shenji.web.run;

import cn.shenji.web.model.ModelService;
import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.stereotype.Component;

@Component
class AuditTeam {
    private static final Duration TIME_LIMIT = Duration.ofSeconds(30);
    private static final List<Role> ROLES = List.of(
            new Role("materials", "资料核验员", "核对材料范围与来源，列出缺少的文件或字段，不做数值结论。"),
            new Role("review", "独立复核员", "提出本任务应先复核的规则和风险。仅根据已提供资料，明确未核实项。"));
    private final ModelService models;
    private final ThreadPoolExecutor workers = new ThreadPoolExecutor(4, 4, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(16), task -> {
                Thread thread = new Thread(task, "shenji-team");
                thread.setDaemon(true);
                return thread;
            });

    AuditTeam(ModelService models) {
        this.models = models;
    }

    List<String> execute(RunRecords.StoredRun run, BooleanSupplier active,
            BiConsumer<String, Map<String, Object>> event) throws InterruptedException {
        record Assignment(Role role, Future<String> outcome) {}
        List<Assignment> work = new ArrayList<>();
        List<String> results = new ArrayList<>();
        long deadline = System.nanoTime() + TIME_LIMIT.toNanos();
        try {
            for (Role role : ROLES) {
                if (!active.getAsBoolean()) {
                    return List.of();
                }
                try {
                    event.accept("subagent.started", Map.of("taskId", taskId(run, role), "role", role.label()));
                    work.add(new Assignment(role, workers.submit(() -> review(run, role, event))));
                } catch (RejectedExecutionException busy) {
                    event.accept("subagent.failed", Map.of("taskId", taskId(run, role), "role", role.label(),
                            "message", "团队执行队列暂不可用"));
                }
            }
            for (Assignment assignment : work) {
                Role role = assignment.role();
                if (!active.getAsBoolean()) {
                    return List.of();
                }
                Map<String, Object> identity = Map.of("taskId", taskId(run, role), "role", role.label());
                try {
                    String result = assignment.outcome().get(Math.max(1L, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
                    if (active.getAsBoolean()) {
                        results.add(role.label() + "：" + result);
                        event.accept("subagent.completed", Map.of("taskId", identity.get("taskId"),
                                "role", role.label(), "message", result));
                    }
                } catch (TimeoutException slow) {
                    assignment.outcome().cancel(true);
                    event.accept("subagent.timed_out", Map.of("taskId", identity.get("taskId"),
                            "role", role.label(), "message", "子任务超时"));
                } catch (ExecutionException failed) {
                    event.accept("subagent.failed", Map.of("taskId", identity.get("taskId"),
                            "role", role.label(), "message", "子任务未返回可用结果"));
                }
            }
            return List.copyOf(results);
        } finally {
            work.stream().filter(item -> !item.outcome().isDone()).forEach(item -> item.outcome().cancel(true));
        }
    }

    private String review(RunRecords.StoredRun run, Role role, BiConsumer<String, Map<String, Object>> event) {
        List<String> files = run.inputVersions().values().stream().map(RunRecords.FileInput::name).distinct().toList();
        if (ModelService.LOCAL_ID.equals(run.modelId())) {
            if ("materials".equals(role.id())) {
                return files.isEmpty() ? "尚未附加材料，请核实是否需要上传原表。"
                        : "已冻结 " + files.size() + " 份材料：" + String.join("、", files);
            }
            return "已检查任务类型与材料数量。"
                    + ("reconcile".equals(run.kind()) && files.size() < 2 ? "流水核对需分别提供流水和记账凭证。"
                    : "金额和匹配结论以本次规则执行及来源定位为准。");
        }
        String response = models.agentTurn(run.modelId(), List.of(
                new SystemMessage("你是审计团队的" + role.label() + "。" + role.instruction() + " 输出简短核验意见。"),
                new UserMessage("任务：" + run.prompt() + "\n冻结的附件名称：" + String.join("、", files))),
                List.of(), "medium", delta -> { },
                amount -> event.accept("model.usage", RunRecords.usage(run, amount, taskId(run, role), role.label(), "team"))).getText();
        return response == null ? "无可用意见" : response.substring(0, Math.min(4_000, response.length()));
    }

    private String taskId(RunRecords.StoredRun run, Role role) {
        return run.id() + ":" + run.attempt() + ":" + role.id();
    }

    @PreDestroy
    void close() {
        workers.shutdownNow();
    }

    private record Role(String id, String label, String instruction) {}
}
