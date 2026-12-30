package cn.shenji.web.run;

import static cn.shenji.web.run.WorkflowLedger.JSON;

import cn.shenji.web.graph.GraphOrchestrator;
import cn.shenji.web.workflow.WorkflowCatalog;
import cn.shenji.web.workflow.WorkflowCompiler.Compiled;
import cn.shenji.web.workflow.WorkflowCompiler.NodePlan;
import cn.shenji.web.workflow.WorkflowDefinition.Node;
import cn.shenji.web.workflow.WorkflowService;
import cn.shenji.web.workflow.WorkflowService.Published;
import jakarta.annotation.PreDestroy;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

@Component
class WorkflowExecutor {
    private final GraphOrchestrator graph;
    private final WorkflowNodeOperations operations;
    private final WorkflowService definitions;
    private final WorkflowLedger ledger;
    private final RunStore runs;
    private final TransactionTemplate write;
    private final ExecutorService workers = Executors.newFixedThreadPool(4, task -> {
        Thread thread = new Thread(task, "shenji-workflow-node");
        thread.setDaemon(true);
        return thread;
    });

    WorkflowExecutor(GraphOrchestrator graph, WorkflowNodeOperations operations, WorkflowService definitions,
            WorkflowLedger ledger, RunStore runs, TransactionTemplate write) {
        this.graph = graph;
        this.operations = operations;
        this.definitions = definitions;
        this.ledger = ledger;
        this.runs = runs;
        this.write = write;
    }

    Map<String, Object> execute(RunRecords.StoredRun run, Published published, Map<String, Object> inputs, Path stage) throws Exception {
        return new Execution(run, stage).execute(published, inputs, "", 0);
    }

    boolean active(RunRecords.StoredRun run) {
        var current = runs.get(run.id());
        return current.status().equals("running") && current.attempt() == run.attempt();
    }

    @PreDestroy void stop() { workers.shutdownNow(); }

    private final class Execution {
        private final RunRecords.StoredRun run;
        private final String id;
        private final Path stage;
        private final AtomicInteger budget;

        Execution(RunRecords.StoredRun run, Path stage) {
            this.run = run;
            this.id = run.id();
            this.stage = stage;
            this.budget = new AtomicInteger(384 - ledger.steps(id).size());
        }

        Map<String, Object> execute(Published published, Map<String, Object> inputs, String prefix, int depth) throws Exception {
            requireActive();
            if (depth > 5) throw new WorkflowNodeOperations.Blocked("子流程嵌套超过 5 层", Map.of());
            Compiled compiled = published.compiled();
            Map<String, Node> nodes = new LinkedHashMap<>();
            compiled.definition().nodes().forEach(node -> nodes.put(node.id(), node));
            String threadId = id + ":" + run.attempt() + ":" + prefix;
            graph.runWorkflow(threadId, compiled.layers(), layer -> {
                requireActive();
                List<Prepared> ready = new ArrayList<>();
                for (String nodeId : layer) {
                    String address = prefix + nodeId;
                    Node node = nodes.get(nodeId);
                    NodePlan plan = compiled.nodes().get(nodeId);
                    var step = ledger.step(id, address);
                    if (step != null && step.reusable()) continue;
                    if (step == null && budget.decrementAndGet() < 0) throw new WorkflowNodeOperations.Blocked("已达到本次运行的节点预算", Map.of());
                    Prepared item = prepare(node, address, plan, compiled, inputs, prefix);
                    if (item == null) continue;
                    approval(item, published.sha256(), prefix.isEmpty() && run.requireApproval() && nodeId.equals(compiled.inputId()));
                    ready.add(item);
                }
                executeReady(ready, depth);
            });
            var output = ledger.step(id, prefix + compiled.outputId());
            if (output == null || !output.status().equals("completed")) {
                throw new WorkflowNodeOperations.Blocked("本次条件分支没有到达可用的工作流输出", Map.of());
            }
            return output.outputs();
        }

        private Prepared prepare(Node node, String address, NodePlan plan, Compiled compiled,
                                 Map<String, Object> arguments, String prefix) {
            if (node.type().equals("workflow_input")) return new Prepared(address, node, plan, arguments);
            Map<String, Object> inputs = new LinkedHashMap<>(plan.constants());
            for (var port : plan.inputs()) {
                if (port.defaultValue() != null) inputs.putIfAbsent(port.name(), port.defaultValue());
            }
            var edges = compiled.inbound().get(node.id());
            int arrivals = 0;
            for (var edge : edges) {
                var source = ledger.step(id, prefix + edge.source());
                if (source != null && source.outputs().containsKey(edge.sourcePort())) {
                    Object value = source.outputs().get(edge.sourcePort());
                    String type = compiled.nodes().get(node.id()).inputs().stream()
                            .filter(port -> port.name().equals(edge.targetPort())).findFirst().orElseThrow().type();
                    if (!WorkflowCatalog.accepts(type, value)) {
                        throw new NodeFailure(new Prepared(address, node, plan, inputs),
                                new WorkflowNodeOperations.Blocked("输入端口 " + edge.targetPort() + " 的运行值不符合 " + type,
                                        Map.of("edgeId", edge.id())));
                    }
                    arrivals++;
                    inputs.put(edge.targetPort(), value);
                }
            }
            boolean checksAbsence = node.type().equals("condition") && node.text("operator").equals("exists");
            if ((!checksAbsence && !edges.isEmpty() && arrivals == 0 && inputs.isEmpty())
                    || plan.inputs().stream().anyMatch(port -> port.required() && !inputs.containsKey(port.name()))) {
                save(new Prepared(address, node, plan, Map.of()), "skipped", Map.of(), List.of(), "上游分支未提供输入");
                return null;
            }
            return new Prepared(address, node, plan, inputs);
        }

        private void approval(Prepared step, String versionHash, boolean requireInputApproval) {
            if (!(step.node().approval() || step.external() || requireInputApproval
                    || Boolean.TRUE.equals(step.plan().binding().get("approvalRequired")))) return;
            String hash = RunJson.digest(List.of(versionHash, step.address(), step.inputs(), run.inputVersions()));
            boolean allowed = Boolean.TRUE.equals(write.execute(tx -> {
                requireActive();
                var approval = ledger.approval(id, step.address());
                if (approval != null && approval.status().equals("approved") && approval.requestHash().equals(hash)
                        && Instant.parse(approval.expiresAt()).isAfter(Instant.now())) return true;
                if (approval != null) {
                    throw new NodeFailure(step, new WorkflowNodeOperations.Blocked("节点审批已失效，请重新提交并复核输入", Map.of()));
                }
                Instant now = Instant.now();
                ledger.openApproval(id, step.address(), hash, now);
                runs.transition(id, "running", "waiting_approval", null, null);
                var event = event(step, "waiting_approval", "请复核本节点及冻结的执行资料");
                event.put("requestHash", hash);
                event.put("expiresAt", now.plusSeconds(86_400).toString());
                event.put("inputVersions", run.inputVersions());
                event.put("binding", step.plan().binding());
                runs.append(id, "approval.requested", event);
                return false;
            }));
            if (!allowed) throw new Paused();
        }

        private void executeReady(List<Prepared> ready, int depth) throws Exception {
            List<Prepared> local = ready.stream().filter(step -> !step.child()).toList();
            for (int offset = 0; offset < local.size(); offset += 4) {
                List<Prepared> batch = local.subList(offset, Math.min(offset + 4, local.size()));
                List<Future<Void>> pending = new ArrayList<>();
                long started = System.nanoTime();
                for (Prepared step : batch) {
                    pending.add(workers.submit(() -> { executeOne(step, depth); return null; }));
                }
                Throwable failure = null;
                for (int index = 0; index < pending.size(); index++) {
                    var task = pending.get(index);
                    var step = batch.get(index);
                    long elapsed = System.nanoTime() - started;
                    try {
                        task.get(Math.max(1, TimeUnit.SECONDS.toNanos(step.limit()) - elapsed), TimeUnit.NANOSECONDS);
                    } catch (TimeoutException timeout) {
                        task.cancel(true);
                        if (failure == null) failure = new NodeFailure(step, new TimeoutException("节点超过 " + step.limit() + " 秒运行时限"));
                    } catch (ExecutionException error) {
                        if (failure == null) failure = error.getCause();
                    } catch (InterruptedException interrupted) {
                        pending.forEach(item -> item.cancel(true));
                        throw interrupted;
                    }
                }
                if (failure instanceof Exception exception) throw exception;
                if (failure != null) throw new IllegalStateException("节点工作线程异常", failure);
            }
            for (Prepared step : ready) {
                if (step.child()) executeOne(step, depth);
            }
        }

        private void executeOne(Prepared step, int depth) throws Exception {
            try {
                write.executeWithoutResult(transaction -> {
                    requireActive();
                    var previous = ledger.step(id, step.address());
                    if (previous != null && previous.dispatched()) {
                        throw new WorkflowNodeOperations.Blocked("外部步骤已派发，请先核对结果", Map.of("needsVerification", true));
                    }
                    ledger.started(id, step.address(), step.inputs(), step.external());
                    var data = event(step, "running", "节点开始");
                    data.put("attempt", run.attempt());
                    data.put("ports", List.copyOf(step.inputs().keySet()));
                    runs.append(id, "workflow.node_started", data);
                });
                var output = step.child() ? child(step, depth)
                        : operations.execute(run, step.node(), step.plan(), step.inputs(), stage, step.address(),
                                () -> active(run) && !Thread.currentThread().isInterrupted(), delta ->
                                    write.executeWithoutResult(tx -> {
                                        requireActive();
                                        runs.append(id, "workflow.model_delta", Map.of("address", step.address(),
                                                "label", step.node().title(), "attempt", run.attempt(), "text", delta));
                                    }));
                if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
                save(step, "completed", output.values(), output.reports(), output.message());
            } catch (Paused | Stopped | NodeFailure control) {
                throw control;
            } catch (Exception failure) {
                throw new NodeFailure(step, failure);
            }
        }

        private WorkflowNodeOperations.Output child(Prepared step, int depth) throws Exception {
            Published pinned = definitions.published(run.projectId(), String.valueOf(step.plan().binding().get("workflowId")),
                    (Integer) step.plan().binding().get("version"));
            if (step.node().type().equals("workflow_call")) {
                return WorkflowNodeOperations.Output.of(execute(pinned, step.inputs(), step.address() + "/", depth + 1),
                        "已运行子流程 v" + pinned.version());
            }
            var values = (List<?>) step.inputs().get("items");
            int limit = (Integer) step.plan().binding().get("limit");
            if (values.size() > limit) throw new WorkflowNodeOperations.Blocked("循环输入 " + values.size() + " 项，超过上限 " + limit, Map.of());
            List<Map<String, Object>> results = new ArrayList<>();
            boolean withIndex = pinned.compiled().inputFields().stream().anyMatch(field -> field.name().equals("index"));
            for (int index = 0; index < values.size(); index++) {
                requireActive();
                Object item = values.get(index);
                if (item == null) throw new WorkflowNodeOperations.Blocked("循环输入第 " + (index + 1) + " 项为空", Map.of());
                String prefix = step.address() + "/" + index + "/";
                if (ledger.step(id, prefix + pinned.compiled().inputId()) == null) {
                    int iteration = index + 1;
                    write.executeWithoutResult(transaction -> {
                        requireActive();
                        runs.append(id, "workflow.loop_iteration", Map.of("address", step.address(),
                                "nodeId", step.node().id(), "iteration", iteration, "total", values.size()));
                    });
                }
                results.add(execute(pinned, withIndex ? Map.of("item", item, "index", index) : Map.of("item", item),
                        prefix, depth + 1));
            }
            return WorkflowNodeOperations.Output.of("results", List.copyOf(results), "已完成 " + results.size() + " 次迭代");
        }

        private void save(Prepared step, String status, Map<String, Object> output, List<WorkflowLedger.Report> reports, String message) {
            if (JSON.writeValueAsBytes(output).length > 24 * 1024 * 1024) {
                throw new WorkflowNodeOperations.Blocked("节点输出超过 24 MiB，请缩小核查资料范围", Map.of());
            }
            write.executeWithoutResult(tx -> {
                requireActive();
                ledger.finished(id, step.address(), status, output, reports);
                var result = event(step, status, message);
                result.put("binding", step.plan().binding());
                result.put("outputs", List.copyOf(output.keySet()));
                if (step.node().type().equals("workflow_input") || step.node().type().equals("bank_validate")
                        || step.node().type().equals("file_read") || step.node().type().equals("document_to_markdown")) {
                    result.put("inputVersions", run.inputVersions());
                }
                runs.append(id, "workflow.node_" + status, result);
            });
        }

        private void requireActive() {
            if (!active(run)) throw new Stopped();
        }
    }

    static LinkedHashMap<String, Object> event(Prepared step, String status, String message) {
        var data = new LinkedHashMap<String, Object>();
        data.put("address", step.address());
        data.put("nodeId", step.node().id());
        data.put("label", step.node().title());
        data.put("nodeType", step.node().type());
        data.put("status", status);
        data.put("message", message);
        return data;
    }

    record Prepared(String address, Node node, NodePlan plan, Map<String, Object> inputs) {
        boolean child() { return node.type().equals("workflow_call") || node.type().equals("loop"); }
        boolean external() { return "external".equals(plan.binding().get("effect")); }
        int limit() { return ((Number) plan.binding().getOrDefault("timeoutSeconds", 90)).intValue(); }
    }
    static final class Paused extends RuntimeException {}
    static final class Stopped extends RuntimeException {}
    static final class NodeFailure extends RuntimeException {
        final Prepared step;
        NodeFailure(Prepared step, Throwable cause) { super(cause); this.step = step; }

        String detail() {
            Throwable failure = getCause();
            if (failure instanceof ResponseStatusException response) return Objects.toString(response.getReason(), "节点依赖失败");
            if (failure instanceof WorkflowNodeOperations.Blocked || failure instanceof TimeoutException
                    || failure instanceof IllegalArgumentException) return Objects.toString(failure.getMessage(), "节点输入无效");
            return "节点执行失败，请查看本机运行日志";
        }
    }
}
