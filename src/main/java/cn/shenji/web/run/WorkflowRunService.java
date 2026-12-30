package cn.shenji.web.run;

import static cn.shenji.web.run.RunRecords.*;
import static cn.shenji.web.run.WorkflowLedger.JSON;

import cn.shenji.web.context.ContextService;
import cn.shenji.web.model.ModelService;
import cn.shenji.web.workflow.WorkflowCatalog;
import cn.shenji.web.workflow.WorkflowCompiler.Compiled;
import cn.shenji.web.workflow.WorkflowDefinition.Field;
import cn.shenji.web.workflow.WorkflowService;
import cn.shenji.web.workflow.WorkflowService.Published;
import cn.shenji.web.workspace.WorkspaceService;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

@Service
class WorkflowRunService {
    static final String KIND = "workflow";
    private static final Logger LOG = LoggerFactory.getLogger(WorkflowRunService.class);
    private final WorkflowService definitions;
    private final WorkflowExecutor executor;
    private final RunStore runs;
    private final WorkflowLedger ledger;
    private final WorkspaceService workspace;
    private final ContextService context;
    private final TransactionTemplate write;
    private final Path stage;

    WorkflowRunService(WorkflowService definitions, WorkflowExecutor executor, RunStore runs, WorkflowLedger ledger,
                       WorkspaceService workspace, ContextService context, TransactionTemplate write,
                       @Value("${shenji.home}") String home) {
        this.definitions = definitions;
        this.executor = executor;
        this.runs = runs;
        this.ledger = ledger;
        this.workspace = workspace;
        this.context = context;
        this.write = write;
        this.stage = Path.of(home).toAbsolutePath().normalize().resolve("workflow-staging");
    }

    RunView start(String projectId, String flowId, int version, String entrypoint, Start start, String headerKey) {
        String key = headerKey == null || headerKey.isBlank() ? start.idempotencyKey() : headerKey.strip();
        if (key != null && (key.isBlank() || key.length() > 160 || key.chars().anyMatch(Character::isISOControl))) {
            throw new IllegalArgumentException("幂等键需为 1 至 160 个字符");
        }
        Map<String, Object> args = start.inputs() == null ? Map.of() : start.inputs();
        if (JSON.writeValueAsBytes(args).length > 128 * 1024) throw new IllegalArgumentException("运行输入上限为 128 KiB");
        return write.execute(tx -> {
            definitions.checkEntry(projectId, flowId, version, entrypoint);
            var published = definitions.published(projectId, flowId, version);
            String title = published.compiled().definition().name();
            String prompt = start.prompt() == null || start.prompt().isBlank() ? "运行工作流「" + title + "」" : start.prompt().strip();
            if (prompt.length() > 16_000) throw new IllegalArgumentException("任务说明不能超过 16000 字");
            String parent = start.parentRunId() == null || start.parentRunId().isBlank() ? null : start.parentRunId();
            if (parent != null && (!entrypoint.equals("chat") || !projectId.equals(runs.get(parent).projectId()))) {
                throw missing();
            }
            boolean needsApproval = Boolean.TRUE.equals(start.requireApproval());
            String hash = RunJson.digest(List.of(flowId, version, entrypoint, args, prompt, needsApproval, Objects.toString(parent, "")));
            var existing = runs.byKey(projectId, key);
            if (existing.isPresent()) {
                if (!existing.get().requestHash().equals(hash)) throw conflict("同一提交标识已用于不同工作流或参数");
                return view(existing.get());
            }
            var frozen = freeze(projectId, published.compiled().inputFields(), args);
            Map<String, Object> values = new LinkedHashMap<>(stamp(published, entrypoint));
            values.put("arguments", frozen.values());
            var options = new AgentOptions("medium", List.of(), null, null, null, null, null, null,
                    null, null, null, List.of(), "workflow", false, List.of());
            var request = new RunInput(prompt, ModelService.LOCAL_ID, "work", KIND, List.of(), values, List.of(),
                    needsApproval, parent, null, null, false, options);
            String id = UUID.randomUUID().toString();
            runs.insert(id, projectId, key, hash, request, frozen.files());
            ledger.insert(id, flowId, version, entrypoint);
            runs.append(id, "run.queued", Map.of("status", "queued", "kind", KIND));
            runs.append(id, "workflow.bound", stamp(published, entrypoint));
            return view(runs.get(id));
        });
    }

    Map<String, Object> submitFromTool(StoredRun parent, Published published, Map<String, Object> supplied) {
        Map<String, Object> args = new LinkedHashMap<>(supplied);
        for (Field field : published.compiled().inputFields()) {
            if (!"file".equals(field.type()) || !args.containsKey(field.name())) continue;
            Object input = args.get(field.name());
            Object id = input instanceof Map<?, ?> value ? value.get("fileId") : input;
            Object expected = input instanceof Map<?, ?> value ? value.get("versionId") : null;
            var actual = parent.inputVersions().values().stream().filter(file -> file.fileId().equals(id)
                    && (expected == null || file.versionId().equals(expected))).findFirst()
                    .orElseThrow(() -> new IllegalArgumentException("工作流文件必须来自本轮冻结附件"));
            args.put(field.name(), Map.of("fileId", actual.fileId(), "versionId", actual.versionId()));
        }
        String key = "agent-workflow:" + RunJson.digest(List.of(parent.id(), published.identifier(), args));
        return write.execute(tx -> {
            if (!executor.active(parent)) throw new IllegalArgumentException("对话已结束");
            var result = start(parent.projectId(), published.workflowId(), published.version(), "chat",
                    new Start(args, key, parent.requireApproval(), null, parent.id()), null);
            Map<String, Object> receipt = Map.of("ok", true, "runId", result.id(), "status", result.status(),
                    "name", published.compiled().definition().name(), "version", published.version(),
                    "message", "工作流已提交，打开运行记录查看节点进度和底稿");
            boolean linked = runs.events(parent.id(), 0, 1_000).stream().anyMatch(event -> event.type().equals("workflow.linked")
                    && result.id().equals(event.data().get("runId")));
            if (!linked) runs.append(parent.id(), "workflow.linked", receipt);
            return receipt;
        });
    }

    private Frozen freeze(String projectId, List<Field> fields, Map<String, Object> args) {
        for (String key : args.keySet()) {
            if (fields.stream().noneMatch(field -> field.name().equals(key))) throw new IllegalArgumentException("未声明的输入参数 " + key);
        }
        Map<String, Object> values = new LinkedHashMap<>();
        Map<String, FileInput> files = new LinkedHashMap<>();
        for (Field field : fields) {
            Object value = args.getOrDefault(field.name(), field.defaultValue());
            if (value == null && !field.required()) continue;
            if (!WorkflowCatalog.accepts(field.type(), value) || field.required() && value instanceof String text && text.isBlank()) {
                throw new IllegalArgumentException("请填写有效的「" + field.label() + "」");
            }
            if ("file".equals(field.type())) {
                var reference = reference(projectId, value);
                files.put(field.name(), reference);
                value = reference;
            } else if ("date_window".equals(field.name()) && "number".equals(field.type())) {
                value = WorkflowCatalog.boundedInt(value, 2, 0, 365, "日期窗口");
            }
            values.put(field.name(), value);
        }
        return new Frozen(values, files);
    }

    private FileInput reference(String projectId, Object source) {
        String id;
        String versionId = null;
        if (source instanceof String value) {
            id = value;
        } else if (source instanceof Map<?, ?> value && value.keySet().stream().allMatch(Set.of("fileId", "versionId")::contains)
                && value.get("fileId") instanceof String fileId
                && (value.get("versionId") == null || value.get("versionId") instanceof String)) {
            id = fileId;
            versionId = (String) value.get("versionId");
        } else {
            throw new IllegalArgumentException("文件输入须指定项目文件或文件版本标识");
        }
        var version = workspace.resolveVersion(projectId, id, versionId);
        return new FileInput(id, version.id(), version.path(), version.name(), version.sha256());
    }

    List<RunView> history(String project, String workflowId) {
        definitions.get(project, workflowId);
        return ledger.history(project, workflowId).stream().map(id -> view(runs.get(id))).toList();
    }

    RunView get(String project, String id) { return view(require(project, id)); }

    StoredRun require(String project, String id) {
        var run = runs.get(id);
        if (!KIND.equals(run.kind()) || !run.projectId().equals(project)) throw missing();
        return run;
    }

    RunView view(StoredRun run) {
        return run.view(ledger.latestApproval(run.id()), run.parentRunId() == null ? run.id() : runs.rootThread(run.id(), run.projectId()));
    }

    RunView decide(StoredRun run, Decision decision) {
        if (decision.approve() == null || decision.requestHash() == null
                || decision.reason() != null && decision.reason().length() > 2_000) {
            throw new IllegalArgumentException("请提交节点复核决定及其请求摘要，理由最多 2000 字");
        }
        return write.execute(tx -> {
            var current = runs.get(run.id());
            var approval = ledger.latestApproval(run.id());
            String outcome = decision.approve() ? "approved" : "denied";
            if (approval == null || !approval.requestHash().equals(decision.requestHash())) throw conflict("审批已经变化，请刷新执行记录");
            if (approval.status().equals(outcome)) return view(current);
            if (!"waiting_approval".equals(current.status()) || !"pending".equals(approval.status())) {
                throw conflict("当前任务没有有效的待复核节点");
            }
            String reason = Objects.toString(decision.reason(), "").strip();
            boolean expired = !Instant.parse(approval.expiresAt()).isAfter(Instant.now());
            if (expired) { outcome = "expired"; reason = "节点复核已过期，请重新提交"; }
            ledger.decide(run.id(), outcome, reason);
            runs.append(run.id(), "approval.decided", Map.of("address", approval.nodeId(), "approved",
                    !expired && decision.approve(), "status", outcome, "reason", reason));
            if (!expired && decision.approve()) {
                runs.transition(run.id(), "waiting_approval", "queued", null, null);
                runs.append(run.id(), "run.queued", Map.of("status", "queued", "message", "复核通过，继续执行该节点"));
            } else {
                String message = reason.isBlank() ? "节点复核未通过" : reason;
                stop(run, "waiting_approval", "blocked", failure(run, message, Map.of()), message);
            }
            return view(runs.get(run.id()));
        });
    }

    RunView cancel(StoredRun candidate) {
        return write.execute(tx -> {
            var run = require(candidate.projectId(), candidate.id());
            if (RunStore.TERMINAL.contains(run.status())) return view(run);
            ledger.decide(run.id(), "cancelled", "任务已取消");
            for (var step : ledger.steps(run.id())) {
                if (step.status().equals("running")) runs.append(run.id(), "workflow.node_cancelled",
                        Map.of("address", step.address(), "nodeId", step.address().substring(step.address().lastIndexOf('/') + 1),
                                "status", "cancelled", "message", "已取消，停止登记节点输出"));
            }
            ledger.closeRunning(run.id(), "cancelled");
            String message = ledger.uncertain(run.id()) ? "已取消本地运行，已派发的外部结果需另行核对" : "工作流已取消";
            stop(run, run.status(), "cancelled", failure(run, message, Map.of()), message);
            return view(runs.get(run.id()));
        });
    }

    RunView retry(String project, String id) {
        return write.execute(tx -> {
            var run = require(project, id);
            if (!run.status().equals("failed") || ledger.uncertain(id)) throw conflict("仅可重试无未核实外部派发的技术失败");
            ledger.clearFailures(id);
            runs.transition(id, "failed", "queued", null, null);
            runs.append(id, "run.queued", Map.of("status", "queued", "message", "重试未完成节点，保留已完成检查点"));
            return view(runs.get(id));
        });
    }

    boolean recover(StoredRun run) {
        if (!ledger.uncertain(run.id())) return false;
        String message = "外部节点已派发，重启后须核对远端结果";
        ledger.closeRunning(run.id(), "blocked");
        stop(run, "running", "blocked", failure(run, message, Map.of("needsVerification", true)), message);
        return true;
    }

    void execute(StoredRun run) {
        Path root = stage.resolve(run.id()).normalize();
        if (!root.startsWith(stage)) throw new IllegalStateException("工作流运行标识无效");
        try {
            var version = definitions.published(run.projectId(), String.valueOf(run.inputs().get("workflowId")),
                    (Integer) run.inputs().get("workflowVersion"));
            Map<String, Object> args = JSON.convertValue(run.inputs().get("arguments"), WorkflowLedger.OBJECT);
            Map<String, Object> output = executor.execute(run, version, args, root);
            finish(run, version, output, root);
        } catch (WorkflowExecutor.Paused | WorkflowExecutor.Stopped ignored) {
            // Approval and cancellation have already been committed.
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (WorkflowExecutor.NodeFailure nodeFailure) {
            Throwable cause = nodeFailure.getCause();
            var detail = cause instanceof WorkflowNodeOperations.Blocked block ? block.details : Map.<String, Object>of();
            if (!(cause instanceof WorkflowNodeOperations.Blocked)) LOG.warn("Workflow {} node {} failed", run.id(),
                    nodeFailure.step.address(), cause);
            failRun(run, nodeFailure.step, cause instanceof WorkflowNodeOperations.Blocked, nodeFailure.detail(), detail);
        } catch (WorkflowNodeOperations.Blocked blocked) {
            failRun(run, null, true, blocked.getMessage(), blocked.details);
        } catch (Exception failure) {
            LOG.error("Workflow {} failed", run.id(), failure);
            failRun(run, null, false, "工作流未能完成，详情见本机服务日志", Map.of());
        } finally {
            if (Set.of("completed", "cancelled", "blocked").contains(runs.status(run.id()))) cleanup(root);
        }
    }

    private void finish(StoredRun run, Published version, Map<String, Object> output, Path root) {
        write.executeWithoutResult(tx -> {
            if (!executor.active(run)) return;
            List<WorkflowLedger.Step> steps = ledger.steps(run.id());
            List<Map<String, Object>> artifacts = new ArrayList<>();
            long reportCount = steps.stream().mapToLong(step -> step.reports().size()).sum();
            for (var step : steps) {
                for (var report : step.reports()) {
                    Path source = root.resolve(report.relativePath()).normalize();
                    if (!source.startsWith(root) || !Files.isRegularFile(source)) throw new IllegalStateException("交付文件暂存内容缺失");
                    String folder = "交付物/" + run.id() + "/";
                    if (reportCount > 1) folder += source.getParent().getFileName() + "/";
                    var file = workspace.publish(run.projectId(), folder + report.fileName(), source, run.id());
                    Map<String, Object> artifact = Map.of("fileId", file.id(), "versionId", file.versionId(), "path", file.path(),
                            "sha256", file.sha256(), "fileName", report.fileName(), "format", report.format(),
                            "contentType", report.contentType(), "nodeId", step.address());
                    artifacts.add(artifact);
                    runs.append(run.id(), "artifact.ready", artifact);
                }
            }
            var result = new LinkedHashMap<String, Object>(stamp(version, String.valueOf(run.inputs().get("entrypoint"))));
            result.put("ok", true);
            result.put("kind", KIND);
            result.put("output", output);
            result.put("sourceVersions", run.inputVersions());
            result.put("ruleVersions", versions(version.compiled()));
            result.put("artifacts", artifacts);
            result.put("evidence", steps.stream().filter(step -> step.outputs().get("hits") instanceof List<?>)
                    .flatMap(step -> ((List<?>) step.outputs().get("hits")).stream()).distinct().toList());
            List<Map<String, Object>> verdicts = steps.stream().map(step -> step.outputs().get("result"))
                    .filter(value -> value instanceof Map<?, ?> map && map.containsKey("sections") && map.containsKey("summary")
                            && map.containsKey("message") && Boolean.TRUE.equals(map.get("ok")))
                    .map(value -> JSON.convertValue(value, WorkflowLedger.OBJECT)).distinct().toList();
            String message = output.get("answer") instanceof String answer ? answer : "工作流已完成。";
            if (verdicts.size() == 1) {
                var audit = verdicts.get(0);
                result.put("sections", audit.get("sections"));
                result.put("summary", audit.get("summary"));
                message = String.valueOf(audit.get("message"));
            } else if (!verdicts.isEmpty()) result.put("audits", verdicts);
            result.put("message", message);
            runs.append(run.id(), "run.message", Map.of("role", "assistant", "text", message));
            stop(run, "running", "completed", result, null);
        });
    }

    private void failRun(StoredRun run, WorkflowExecutor.Prepared step, boolean blocked, String message, Map<String, Object> detail) {
        write.executeWithoutResult(tx -> {
            if (!executor.active(run)) return;
            boolean uncertain = !blocked && ledger.uncertain(run.id());
            String terminal = blocked || uncertain ? "blocked" : "failed";
            String explanation = uncertain ? "外部执行结果待核对。 " + message : message;
            Map<String, Object> details = new LinkedHashMap<>(detail);
            if (uncertain) details.put("needsVerification", true);
            if (step != null) {
                String nodeStatus = blocked ? "blocked" : "failed";
                ledger.finished(run.id(), step.address(), nodeStatus, Map.of("diagnostic", details), List.of());
                var data = WorkflowExecutor.event(step, nodeStatus, explanation);
                data.put("diagnostic", details);
                data.put("inputVersions", run.inputVersions());
                runs.append(run.id(), blocked ? "workflow.node_blocked" : "workflow.node_error", data);
            }
            ledger.closeRunning(run.id(), terminal);
            if (blocked && step != null) skipUnreached(run);
            stop(run, "running", terminal, failure(run, explanation, details), explanation);
        });
    }

    private void skipUnreached(StoredRun run) {
        var version = definitions.published(run.projectId(), String.valueOf(run.inputs().get("workflowId")),
                (Integer) run.inputs().get("workflowVersion"));
        for (var node : version.compiled().definition().nodes()) {
            if (!version.compiled().nodes().containsKey(node.id()) || ledger.step(run.id(), node.id()) != null) continue;
            ledger.finished(run.id(), node.id(), "skipped", Map.of(), List.of());
            runs.append(run.id(), "workflow.node_skipped", Map.of("nodeId", node.id(), "address", node.id(),
                    "label", node.title(), "status", "skipped", "message", "上游校验未通过，未执行"));
        }
    }

    private void stop(StoredRun run, String previous, String status, Map<String, Object> result, String error) {
        if (runs.transition(run.id(), previous, status, result, error)) {
            if ("chat".equals(run.inputs().get("entrypoint")) && result.get("message") instanceof String message) {
                String thread = run.parentRunId() == null ? run.id() : runs.rootThread(run.id(), run.projectId());
                context.appendTurn(run.projectId(), thread, run.id(), run.prompt(), message.substring(0, Math.min(message.length(), 14_000)));
            }
            runs.append(run.id(), "run." + status, Map.of("status", status, "message", result.get("message")));
        }
    }

    private Map<String, Object> failure(StoredRun run, String message, Map<String, Object> details) {
        return Map.of("kind", KIND, "ok", false, "artifacts", List.of(), "message", message, "diagnostic", details,
                "sourceVersions", run.inputVersions(), "workflowId", run.inputs().get("workflowId"),
                "workflowVersion", run.inputs().get("workflowVersion"), "workflowSha256", run.inputs().get("workflowSha256"));
    }

    private Map<String, Object> versions(Compiled compiled) {
        var results = new LinkedHashMap<String, Object>();
        compiled.nodes().forEach((id, plan) -> { if (!plan.binding().isEmpty()) results.put(id, plan.binding()); });
        return results;
    }

    private static Map<String, Object> stamp(Published version, String entrypoint) {
        return Map.of("workflowId", version.workflowId(), "workflowVersion", version.version(),
                "workflowSha256", version.sha256(), "workflowName", version.compiled().definition().name(), "entrypoint", entrypoint);
    }

    private void cleanup(Path root) {
        if (!Files.isDirectory(root)) return;
        try (var paths = Files.walk(root)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
        } catch (IOException failure) {
            LOG.debug("Could not remove workflow staging directory", failure);
        }
    }

    private static ResponseStatusException missing() { return new ResponseStatusException(HttpStatus.NOT_FOUND, "本项目中找不到工作流运行"); }
    private static ResponseStatusException conflict(String message) { return new ResponseStatusException(HttpStatus.CONFLICT, message); }

    record Start(Map<String, Object> inputs, String idempotencyKey, Boolean requireApproval, String prompt, String parentRunId) {}
    private record Frozen(Map<String, Object> values, Map<String, FileInput> files) {}
}
