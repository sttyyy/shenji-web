package cn.shenji.web.run;

import static cn.shenji.web.run.RunRecords.*;

import cn.shenji.web.audit.AuditVerdict;
import cn.shenji.web.audit.ReportRenderer;
import cn.shenji.web.audit.ReportRenderer.RenderedReport;
import cn.shenji.web.capability.CapabilityService;
import cn.shenji.web.context.ContextService;
import cn.shenji.web.graph.GraphOrchestrator;
import cn.shenji.web.intent.IntentRouter;
import cn.shenji.web.model.ModelService;
import cn.shenji.web.toolbox.SpecialistCatalog;
import cn.shenji.web.toolbox.SpecialistToolbox;
import cn.shenji.web.project.ProjectService;
import cn.shenji.web.workspace.WorkspaceService;
import cn.shenji.web.workflow.WorkflowService;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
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
class RunService {
    private static final Logger LOG = LoggerFactory.getLogger(RunService.class);
    private static final Set<String> FORMATS = Set.of("xlsx", "docx", "pptx", "pdf", "html", "md", "json");
    private static final Set<String> MODES = Set.of("task", "work");
    private final RunStore store;
    private final ProjectService projects;
    private final ModelService models;
    private final AuditToolRegistry tools;
    private final BuiltInSkills skills;
    private final ReportRenderer renderer;
    private final WorkspaceService workspace;
    private final TransactionTemplate write;
    private final Path stagingRoot;
    private final GraphOrchestrator graphs;
    private final AgentExecution agent;
    private final AuditTeam team;
    private final ContextService context;
    private final CapabilityService capabilities;
    private final IntentRouter intents;
    private final WorkflowRunService workflowRuns;
    private final WorkflowService workflowDefinitions;

    RunService(RunStore store, ProjectService projects, ModelService models, AuditToolRegistry tools, BuiltInSkills skills,
            ReportRenderer renderer, WorkspaceService workspace, TransactionTemplate write, GraphOrchestrator graphs,
            AgentExecution agent, AuditTeam team, ContextService context, CapabilityService capabilities,
            IntentRouter intents, WorkflowRunService workflowRuns, WorkflowService workflowDefinitions,
            @Value("${shenji.home}") String home) {
        this.store = store;
        this.projects = projects;
        this.models = models;
        this.tools = tools;
        this.skills = skills;
        this.renderer = renderer;
        this.workspace = workspace;
        this.write = write;
        this.graphs = graphs;
        this.agent = agent;
        this.team = team;
        this.context = context;
        this.capabilities = capabilities;
        this.intents = intents;
        this.workflowRuns = workflowRuns;
        this.workflowDefinitions = workflowDefinitions;
        this.stagingRoot = Path.of(home).toAbsolutePath().normalize().resolve("run-staging");
    }

    void checkCreation(String projectId, String parentId) {
        projects.get(projectId);
        parent(projectId, parentId);
    }

    RunView saveCreation(String projectId, String parentId, String prompt, String kind,
                         String message, Path asset, String extension, String fallback) {
        return write.execute(tx -> {
            checkCreation(projectId, parentId);
            String id = UUID.randomUUID().toString();
            var options = new AgentOptions("medium", List.of(), null, null, null, null, List.of(),
                    null, null, null, null, List.of(), "chat", false, List.of());
            var input = new RunInput(prompt, "dashscope-" + kind, "task", "chat", List.of(), Map.of(),
                    List.of(), false, parentId, null, null, false, options);
            store.insert(id, projectId, id, RunJson.digest(input), input, Map.of());
            if (!store.claim(id)) throw conflict("无法保存创作记录");
            Map<String,Object> result = new LinkedHashMap<>();
            result.put("kind", "chat");
            result.put("ok", true);
            result.put("message", message);
            result.put("creation", kind);
            if (asset != null) {
                var file = workspace.publish(projectId, "AI创作/" + id + "." + extension, asset, id);
                result.put("mediaFile", Map.of("id", file.id(), "versionId", file.versionId()));
            } else if (fallback != null) {
                result.put("temporaryUrl", fallback);
            }
            complete(store.get(id), "completed", result, null);
            return view(store.get(id));
        });
    }

    RunView create(String projectId, CreateRun request, String headerKey) {
        if (WorkflowRunService.KIND.equals(request.kind())) {
            Map<String, Object> inputs = request.inputs() == null ? Map.of() : request.inputs();
            if (!(inputs.get("workflowId") instanceof String workflowId) || !(inputs.get("workflowVersion") instanceof Integer version)) {
                throw new IllegalArgumentException("请选择已发布为聊天工具的工作流和版本");
            }
            Map<String, Object> args = WorkflowNodeOperations.object(inputs.getOrDefault("arguments", Map.of()), "工作流输入");
            return workflowRuns.start(projectId, workflowId, version, "chat", new WorkflowRunService.Start(args,
                    request.idempotencyKey(), request.requireApproval(), request.prompt(), request.parentRunId()), headerKey);
        }
        String key = key(headerKey, request.idempotencyKey());
        return write.execute(status -> {
            projects.get(projectId);
            StoredRun parent = parent(projectId, request.parentRunId());
            PreparedRun prepared = normalize(projectId, request, parent);
            RunInput input = prepared.input();
            String hash = RunJson.digest(input);
            var existing = store.byKey(projectId, key);
            if (existing.isPresent()) {
                StoredRun previous = existing.get();
                if (!previous.requestHash().equals(hash)) {
                    throw conflict("同一提交标识已用于不同任务参数");
                }
                return view(previous);
            }
            String id = UUID.randomUUID().toString();
            Map<String, FileInput> inherited = parent != null && (parent.kind().equals(input.kind()) || parent.kind().equals("chat") || input.kind().equals("agent"))
                    && input.fileIds().isEmpty()
                    ? parent.inputVersions() : Map.of();
            Map<String, FileInput> versions = tools.freeze(projectId, input, inherited);
            store.insert(id, projectId, key, hash, input, versions);
            store.append(id, "run.queued", Map.of("status", "queued", "kind", input.kind(), "modelId", input.modelId(),
                    "reasoningMode", input.options().reasoningMode()));
            store.append(id, "intent.recognized", Map.of("intent", prepared.decision().intent(),
                    "reason", prepared.decision().reason()));
            if (input.automatic() && prepared.plan() != null) {
                store.append(id, "agent.planned", Map.of("requestedKind", "auto", "kind", input.kind(),
                        "tool", input.kind().equals("chat") ? "" : input.kind(), "message", prepared.plan().message()));
            }
            if (prepared.skill() != null) {
                var skill = prepared.skill().info();
                store.append(id, "skill.loaded", Map.of("skillId", skill.id(), "skillVersion", skill.version(),
                        "name", skill.name(), "kind", skill.kind(), "message", "已加载「" + skill.name() + "」技能"));
            }
            if (prepared.customSkill() != null) {
                var skill = prepared.customSkill();
                store.append(id, "skill.loaded", Map.of("skillId", skill.id(), "skillVersion", skill.version(),
                        "name", skill.name(), "message", "已加载「" + skill.name() + "」技能"));
            }
            if (input.automatic() && prepared.plan() != null) {
                clarifyIfNeeded(id, prepared, versions);
            }
            return view(store.get(id));
        });
    }

    private StoredRun parent(String projectId, String id) {
        if (id == null || id.isBlank()) {
            return null;
        }
        StoredRun parent = store.get(id);
        if (!projectId.equals(parent.projectId())) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "当前项目找不到关联任务");
        }
        return parent;
    }

    private void clarifyIfNeeded(String id, PreparedRun prepared, Map<String, FileInput> versions) {
        RunInput input = prepared.input();
        List<RequiredInput> missing = tools.missingInputs(input, versions);
        if (missing.isEmpty()) {
            return;
        }
        String message = input.kind().equals("chat") ? prepared.plan().message()
                : "请补充" + String.join("、", missing.stream().map(RequiredInput::label).toList()) + "后继续核查。";
        Map<String, Object> result = Map.of("kind", input.kind(), "ok", false, "needsInput", true,
                "requiredInputs", missing, "message", message, "artifacts", List.of(),
                "followUps", intents.followUps(input.prompt(), "audit", true));
        store.transition(id, "queued", "blocked", result, message);
        store.append(id, "agent.clarification", Map.of("requiredInputs", missing, "message", message));
        store.append(id, "run.message", Map.of("role", "assistant", "text", message));
        store.append(id, "run.blocked", Map.of("status", "blocked", "message", message));
        recordTurn(store.get(id), message);
    }

    List<RunView> list(String projectId) {
        projects.get(projectId);
        return store.list(projectId).stream().map(this::view).toList();
    }

    RunView get(String id) {
        return view(store.get(id));
    }

    void checkAccess(String id, String projectId) {
        var run = store.get(id);
        if ((projectId != null || WorkflowRunService.KIND.equals(run.kind())) && !run.projectId().equals(projectId)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "本项目中找不到任务");
        }
    }

    boolean terminal(String id) {
        return RunStore.TERMINAL.contains(store.status(id));
    }

    List<Event> events(String id, long after, int limit) {
        return store.events(id, after, limit);
    }

    RunView cancel(String id) {
        var candidate = store.get(id);
        if (WorkflowRunService.KIND.equals(candidate.kind())) return workflowRuns.cancel(candidate);
        return write.execute(status -> {
            StoredRun run = store.get(id);
            if (RunStore.TERMINAL.contains(run.status())) {
                return view(run);
            }
            store.transition(id, run.status(), "cancelled", null, null);
            store.closeApproval(id, "cancelled", "任务已取消");
            store.append(id, "run.cancelled", Map.of("status", "cancelled", "message", "任务已取消"));
            for (StoredRun child : store.workflowChildren(run.projectId(), id)) workflowRuns.cancel(child);
            return view(store.get(id));
        });
    }

    RunView decide(String id, Decision decision) {
        var candidate = store.get(id);
        if (WorkflowRunService.KIND.equals(candidate.kind())) return workflowRuns.decide(candidate, decision);
        if (decision.approve() == null || decision.reason() != null && decision.reason().length() > 2_000) {
            throw new IllegalArgumentException("请提交审批决定，理由最多 2000 个字符");
        }
        String reason = decision.reason() == null ? "" : decision.reason().strip();
        return write.execute(status -> {
            StoredRun run = store.get(id);
            Approval approval = store.approval(id);
            String outcome = decision.approve() ? "approved" : "denied";
            if (approval != null && outcome.equals(approval.status())) {
                return run.view(approval, thread(run));
            }
            if (!"waiting_approval".equals(run.status()) || approval == null || !"pending".equals(approval.status())
                    || !approval.requestHash().equals(approvalHash(run))) {
                throw conflict("任务没有有效的待审批操作");
            }
            store.closeApproval(id, outcome, reason);
            store.append(id, "approval.decided", Map.of("approved", decision.approve(), "reason", reason));
            if (decision.approve()) {
                store.transition(id, "waiting_approval", "queued", null, null);
                store.append(id, "run.queued", Map.of("status", "queued", "message", "审批通过，等待运行"));
            } else {
                String message = reason.isBlank() ? "审批未通过" : reason;
                store.transition(id, "waiting_approval", "blocked", null, message);
                store.append(id, "run.blocked", Map.of("status", "blocked", "message", message));
            }
            return view(store.get(id));
        });
    }

    void recover() {
        write.executeWithoutResult(status -> {
            for (String id : store.runningIds()) {
                var run = store.get(id);
                if (WorkflowRunService.KIND.equals(run.kind()) && workflowRuns.recover(run)) continue;
                if (store.dispatchedExternalTool(id)) {
                    String message = "外部工具已派发，重启后须核对远端结果";
                    store.transition(id, "running", "blocked", null, message);
                    store.append(id, "run.blocked", Map.of("status", "blocked", "message", message));
                } else {
                    store.transition(id, "running", "queued", null, null);
                    store.append(id, "run.recovered", Map.of("status", "queued", "message", "已恢复上次未完成的任务"));
                }
            }
        });
    }

    void executeNext() {
        StoredRun run = write.execute(status -> store.firstQueued().map(candidate -> {
            if (!store.claim(candidate.id())) {
                return null;
            }
            StoredRun claimed = store.get(candidate.id());
            store.append(claimed.id(), "run.started", Map.of("status", "running", "attempt", claimed.attempt()));
            return claimed;
        }).orElse(null));
        if (run == null) {
            return;
        }
        if (WorkflowRunService.KIND.equals(run.kind())) {
            workflowRuns.execute(run);
            return;
        }
        try {
            graphs.run(run.id() + ":" + run.attempt(), new GraphOrchestrator.RunSteps() {
                private List<String> teamNotes = List.of();

                @Override public GraphOrchestrator.Route route() throws InterruptedException {
                    if (!allowedToExecute(run)) {
                        return GraphOrchestrator.Route.STOP;
                    }
                    if (!isContextCommand(run.prompt()) && run.options().modelFingerprint() != null
                            && !run.options().modelFingerprint().equals(modelFingerprint(run.modelId()))) {
                        throw conflict("模型配置已变更，请重新提交任务");
                    }
                    var mode = models.resolveMode(run.modelId(), run.options().reasoningMode());
                    boolean delegateOnly = "a2a".equals(run.options().connectorProtocol())
                            || "acp".equals(run.options().connectorProtocol());
                    if (!isContextCommand(run.prompt()) && !delegateOnly) {
                        emitWhileRunning(run, "agent.mode", Map.of("requested", mode.requestedMode(),
                                "effective", mode.effectiveMode(), "thinking", mode.thinking(),
                                "effort", mode.reasoningEffort(), "team", mode.subagents()));
                    }
                    if (mode.subagents() && !isContextCommand(run.prompt()) && !delegateOnly) {
                        teamNotes = team.execute(run, () -> running(run),
                                (type, data) -> emitWhileRunning(run, type, data));
                    }
                    if (!running(run)) {
                        return GraphOrchestrator.Route.STOP;
                    }
                    if ("web".equals(run.intent())) {
                        return GraphOrchestrator.Route.WEB;
                    }
                    return "chat".equals(run.kind()) || "agent".equals(run.kind())
                            ? GraphOrchestrator.Route.CHAT : GraphOrchestrator.Route.AUDIT;
                }

                @Override public void chat() throws Exception {
                    executeAgent(run, teamNotes);
                }

                @Override public void audit() throws IOException {
                    executeAudit(run);
                }

                @Override public void onNode(String node) {
                    emitWhileRunning(run, "graph.node", Map.of("engine", "spring-ai-alibaba-graph", "node", node));
                }
            });
        } catch (IllegalArgumentException failure) {
            finishFailure(run, "blocked", failure.getMessage());
        } catch (ResponseStatusException failure) {
            finishFailure(run, "blocked", failure.getReason());
        } catch (Exception failure) {
            LOG.error("Run {} failed", run.id(), failure);
            finishFailure(run, "failed", "任务执行失败，详情见本机服务日志");
        }
    }

    private boolean allowedToExecute(StoredRun run) {
        return Boolean.TRUE.equals(write.execute(status -> {
            if (!running(run)) {
                return false;
            }
            if (!run.requireApproval()) {
                return true;
            }
            Approval approval = store.approval(run.id());
            String hash = approvalHash(run);
            if (approval != null && "approved".equals(approval.status()) && hash.equals(approval.requestHash())) {
                return true;
            }
            if (approval != null) {
                throw conflict("审批记录与本次任务不一致");
            }
            store.openApproval(run.id(), hash);
            store.transition(run.id(), "running", "waiting_approval", null, null);
            store.append(run.id(), "approval.requested", Map.of("status", "waiting_approval", "kind", run.kind(),
                    "requestHash", hash, "inputVersions", run.inputVersions(), "formats", run.formats(),
                    "message", "请确认本次任务和交付文件"));
            return false;
        }));
    }

    private void executeAgent(StoredRun run, List<String> teamNotes) throws Exception {
        if (isContextCommand(run.prompt())) {
            write.executeWithoutResult(status -> {
                if (running(run)) {
                    String commandText = commandText(run.prompt());
                    var command = context.command(run.projectId(), thread(run), commandText);
                    String message = "/clear".equals(commandText) ? "已清理当前对话上下文，历史和长期记忆仍可管理。"
                            : "已处理上下文压缩：" + command.status();
                    store.append(run.id(), "context.command", Map.of("command", commandText,
                            "status", command.status(), "revision", command.snapshot().revision()));
                    store.append(run.id(), "run.message", Map.of("role", "assistant", "text", message));
                    complete(run, "completed", Map.of("kind", "chat", "ok", true,
                            "message", message, "artifacts", List.of()), null);
                }
            });
            return;
        }

        var outcome = agent.run(run, thread(run), teamNotes, () -> running(run),
                (type, data) -> emitWhileRunning(run, type, data));
        List<AuditVerdict> completed = outcome.verdicts().stream().filter(AuditVerdict::ok).toList();
        boolean blocked = !outcome.accepted() || completed.isEmpty() && !outcome.verdicts().isEmpty();
        if (completed.isEmpty()) {
            Map<String, Object> info = new LinkedHashMap<>();
            info.put("kind", "chat");
            info.put("ok", !blocked);
            info.put("message", outcome.message());
            info.put("artifacts", List.of());
            info.put("evidence", outcome.evidence());
            info.put("webSources", outcome.webSources());
            if (blocked) {
                info.put("toolMessages", outcome.verdicts().stream().map(AuditVerdict::message).toList());
            }
            write.executeWithoutResult(status -> {
                if (running(run)) {
                    store.append(run.id(), "run.message", Map.of("role", "assistant", "text", outcome.message()));
                    complete(run, blocked ? "blocked" : "completed", info, blocked ? outcome.message() : null);
                }
            });
            return;
        }
        AuditVerdict result = aggregate(completed, outcome.message());
        Path temporary = Files.createTempDirectory(Files.createDirectories(stagingRoot), "render-");
        try {
            List<RenderedReport> reports = renderer.render(result, run.formats(), temporary);
            publish(run, result, reports, outcome.evidence());
        } finally {
            discardTemporary(temporary);
        }
    }

    private AuditVerdict aggregate(List<AuditVerdict> verdicts, String message) {
        if (verdicts.size() == 1) {
            AuditVerdict value = verdicts.get(0);
            return new AuditVerdict(value.kind(), true, value.title(), message, value.summary(), value.sections());
        }
        Map<String, List<Map<String, Object>>> sections = new LinkedHashMap<>();
        for (int index = 0; index < verdicts.size(); index++) {
            AuditVerdict verdict = verdicts.get(index);
            String prefix = (index + 1) + " · " + verdict.title() + " · ";
            verdict.sections().forEach((name, rows) -> sections.put(prefix + name, rows));
        }
        return new AuditVerdict("agent", true, "审计综合底稿", message, Map.of("toolCount", verdicts.size()), sections);
    }

    private void executeAudit(StoredRun run) throws IOException {
        if (!emitWhileRunning(run, "tool.started", Map.of("tool", run.kind(), "toolCallId", toolCallId(run),
                "attempt", run.attempt()))) {
            return;
        }
        var specialized = SpecialistCatalog.find(run.kind()) == null ? null : tools.specialist(run, () -> running(run));
        AuditVerdict verdict = specialized == null ? tools.execute(run) : SpecialistToolbox.verdict(run.kind(), specialized);
        if (!emitWhileRunning(run, "tool.completed", Map.of("tool", run.kind(), "toolCallId", toolCallId(run),
                "ok", verdict.ok(), "summary", verdict.summary(), "message", verdict.message(), "attempt", run.attempt()))) {
            return;
        }
        if (!verdict.ok()) {
            write.executeWithoutResult(status -> complete(run, "blocked", result(verdict, List.of()), verdict.message()));
            return;
        }

        Path temporary = Files.createTempDirectory(Files.createDirectories(stagingRoot), "render-");
        try {
            List<RenderedReport> reports = new ArrayList<>(renderer.render(verdict, run.formats(), temporary));
            if (specialized != null) reports.addAll(SpecialistToolbox.derivatives(specialized, temporary));
            publish(run, verdict, reports, List.of());
        } finally {
            discardTemporary(temporary);
        }
    }

    private boolean emitWhileRunning(StoredRun run, String type, Map<String, Object> data) {
        return Boolean.TRUE.equals(write.execute(status -> {
            if (!running(run)) {
                return false;
            }
            store.append(run.id(), type, data);
            return true;
        }));
    }

    private void publish(StoredRun run, AuditVerdict verdict, List<RenderedReport> reports, List<?> evidence) {
        write.executeWithoutResult(status -> {
            if (!running(run)) {
                return;
            }
            List<Map<String, Object>> artifacts = new ArrayList<>();
            for (RenderedReport report : reports) {
                String path = "交付物/" + run.id() + "/" + report.fileName();
                var file = workspace.publish(run.projectId(), path, report.path(), run.id());
                Map<String, Object> artifact = Map.of("id", file.id(), "fileId", file.id(), "path", file.path(),
                        "versionId", file.versionId(), "sha256", file.sha256(), "format", report.format(),
                        "fileName", report.fileName(), "contentType", report.contentType());
                artifacts.add(artifact);
                store.append(run.id(), "artifact.ready", artifact);
            }
            store.append(run.id(), "run.message", Map.of("role", "assistant", "text", verdict.message()));
            Map<String, Object> details = new LinkedHashMap<>(result(verdict, artifacts));
            details.put("evidence", evidence);
            complete(run, "completed", details, null);
        });
    }

    private Map<String, Object> result(AuditVerdict verdict, List<Map<String, Object>> artifacts) {
        return Map.of("kind", verdict.kind(), "ok", verdict.ok(), "title", verdict.title(), "message", verdict.message(),
                "summary", verdict.summary(), "sections", verdict.sections(), "artifacts", artifacts);
    }

    private void finishFailure(StoredRun run, String status, String message) {
        write.executeWithoutResult(transaction -> {
            String detail = message == null ? "任务无法继续" : message;
            if (running(run) && tools.list().stream().anyMatch(tool -> tool.id().equals(run.kind()))) {
                store.append(run.id(), "tool.failed", Map.of("tool", run.kind(), "toolCallId", toolCallId(run),
                        "attempt", run.attempt(), "message", detail));
            }
            complete(run, status, null, detail);
        });
    }

    private void complete(StoredRun run, String status, Map<String, Object> result, String error) {
        if (result != null && !isContextCommand(run.prompt())) {
            result = new LinkedHashMap<>(result);
            result.put("followUps", intents.followUps(run.prompt(), run.intent(), Boolean.TRUE.equals(result.get("needsInput"))));
        }
        if (store.transition(run.id(), "running", status, result, error)) {
            if (result != null && result.get("message") instanceof String message && !isContextCommand(run.prompt())) {
                recordTurn(run, message);
            }
            store.append(run.id(), "run." + status, error == null ? Map.of("status", status)
                    : Map.of("status", status, "message", error));
        }
    }

    private void recordTurn(StoredRun run, String message) {
        String assistant = message.length() > 14_000 ? message.substring(0, 14_000) : message;
        context.appendTurn(run.projectId(), thread(run), run.id(), run.prompt(), assistant);
    }

    private boolean isContextCommand(String text) {
        return Set.of("/compact", "/clear").contains(commandText(text));
    }

    private String commandText(String text) {
        return Normalizer.normalize(typedPrompt(text), Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
    }

    private String thread(StoredRun run) {
        return run.parentRunId() == null ? run.id() : store.rootThread(run.id(), run.projectId());
    }

    private boolean running(StoredRun run) {
        StoredRun current = store.get(run.id());
        return "running".equals(current.status()) && current.attempt() == run.attempt();
    }

    private String toolCallId(StoredRun run) {
        return run.id() + ":" + run.attempt() + ":" + run.kind();
    }

    private String approvalHash(StoredRun run) {
        return RunJson.digest(Map.of("request", run.requestHash(), "inputVersions", run.inputVersions()));
    }

    private RunView view(StoredRun run) {
        if (WorkflowRunService.KIND.equals(run.kind())) return workflowRuns.view(run);
        return run.view(store.approval(run.id()), thread(run));
    }

    private PreparedRun normalize(String projectId, CreateRun request, StoredRun parent) {
        if (request.prompt() == null || request.prompt().isBlank() || request.prompt().length() > 12_000) {
            throw new IllegalArgumentException("任务说明应为 1 至 12000 个字符");
        }
        String mode = request.mode() == null ? "task" : request.mode();
        if (!MODES.contains(mode)) {
            throw new IllegalArgumentException("任务模式应为 task 或 work");
        }
        boolean automatic = request.kind() == null || request.kind().isBlank() || request.kind().strip().equalsIgnoreCase("auto");
        String priorKind = parent == null ? null : parent.kind();
        String agentId = request.agentId() != null ? optionalChoice(request.agentId()) : parent == null ? null : parent.options().agentId();
        var selectedAgent = agentId == null ? null : capabilities.resolveAgent(projectId, agentId);
        String preferredModel = optionalChoice(request.modelId());
        if ("text-extract".equalsIgnoreCase(java.util.Objects.toString(request.kind(), "").strip())) {
            var parameters = AuditToolRegistry.options(request.inputs());
            if (parameters.get("modelId") instanceof String model && !model.isBlank()) preferredModel = optionalChoice(model);
        }
        if (preferredModel == null && selectedAgent != null) {
            preferredModel = optionalChoice(selectedAgent.modelId());
        }
        if ("audit-auto".equals(preferredModel)) {
            boolean local = request.prompt().contains("工作区引用") || request.skillId()!=null && !request.skillId().isBlank() || parent != null || selectedAgent != null || request.connectorId() != null && !request.connectorId().isBlank()
                    || request.fileIds() != null && !request.fileIds().isEmpty()
                    || request.knowledgeIds() != null && !request.knowledgeIds().isEmpty()
                    || request.prompt().matches("(?s).*(敏感|保密|身份证|银行|账号|凭证|流水|工资|本地|[0-9]{8,}).*");
            boolean complex = request.prompt().length() > 800 || request.prompt().matches("(?s).*(深度分析|综合分析|推理|撰写报告|审计报告).*");
            preferredModel = !local && complex && models.list().stream().anyMatch(m -> m.id().equals("deepseek") && m.available())
                    ? "deepseek" : "ollama";
        }
        String model = models.effectiveId(preferredModel);
        String reasoning = request.reasoningMode() == null && parent != null
                ? parent.options().reasoningMode() : request.reasoningMode();
        var modeSelection = models.resolveMode(model, reasoning);
        String requestedSkill = optionalChoice(request.skillId());
        boolean isBuiltIn = requestedSkill != null && skills.list().stream().anyMatch(item -> requestedSkill.equals(item.id()));
        if (isBuiltIn && !skills.enabled(projectId, requestedSkill)) throw conflict("该审计技能在当前项目已停用");
        BuiltInSkills.Skill skill = isBuiltIn ? skills.require(requestedSkill) : null;
        var customSkill = requestedSkill != null && !isBuiltIn ? capabilities.resolveSkill(projectId, requestedSkill) : null;
        List<String> knowledgeIds = request.knowledgeIds() == null && parent != null
                ? parent.options().knowledgeIds() : normalizeKnowledgeIds(request.knowledgeIds());
        String connectorId = optionalChoice(request.connectorId());
        var connector = connectorId == null || isContextCommand(request.prompt()) ? null
                : capabilities.connector(projectId, connectorId);
        if (connector != null && !connector.approved()) {
            throw conflict("外部连接尚未批准");
        }
        if (connector != null && connector.protocol().equals("mcp") && ModelService.LOCAL_ID.equals(model)) {
            throw new IllegalArgumentException("MCP 工具需选择可调用工具的对话模型");
        }
        if (connector != null && !automatic) {
            throw new IllegalArgumentException("外部连接请从智能体对话提交");
        }
        boolean delegates = connector != null && Set.of("a2a", "acp").contains(connector.protocol());
        String userText = typedPrompt(request.prompt());
        boolean inheritedAudit = parent != null && "audit".equals(parent.intent()) && intents.revisesAudit(userText);
        boolean explicitAudit = skill != null || customSkill != null || inheritedAudit
                || automatic && SpecialistCatalog.mentionedIn(userText)
                || (!automatic && !"chat".equalsIgnoreCase(request.kind().strip()));
        boolean hasKnowledge = !knowledgeIds.isEmpty();
        var decision = intents.classify(userText, Boolean.TRUE.equals(request.webSearch()), explicitAudit, hasKnowledge);
        if (!"command".equals(decision.intent())) {
            if (delegates) {
                decision = new IntentRouter.Decision("delegate", "本轮选择了已批准的外部智能体");
            } else if (!automatic && !explicitAudit) {
                decision = new IntentRouter.Decision("chat", "本轮指定通用问答");
            }
        }
        ModelService.AgentPlan plan = null;
        String kind;
        if ("command".equals(decision.intent())) {
            kind = "chat";
            automatic = false;
        } else if (automatic && !"audit".equals(decision.intent())) {
            kind = "chat".equals(decision.intent()) ? "chat" : "agent";
        } else if (automatic && (!ModelService.LOCAL_ID.equals(model) || connector != null
                || hasKnowledge || selectedAgent != null || customSkill != null)) {
            kind = "agent";
        } else if (automatic) {
            if (skill == null) {
                plan = models.selectAuditTool(model, request.prompt(), priorKind, null, null);
                skill = skills.byKind(projectId, plan.kind());
            }
            if (skill != null) {
                plan = models.selectAuditTool(model, request.prompt(), priorKind, skill.info().kind(), skill.instructions());
            }
            kind = plan.kind();
        } else {
            kind = tools.requireTool(request.kind());
            if (skill != null && !skill.info().kind().equals(kind)) {
                throw new IllegalArgumentException("技能与审计场景不一致");
            }
            skill = skills.byKind(projectId, kind);
            if (skill != null && ModelService.LOCAL_ID.equals(model)) {
                plan = models.selectAuditTool(model, request.prompt(), priorKind, kind, skill.instructions());
            }
        }
        List<String> fileIds = normalizeFileIds(request.fileIds());
        boolean reuse = parent != null && (priorKind.equals(kind) || kind.equals("agent"));
        Map<String, Object> inputs = prepareInputs(reuse ? parent : null, fileIds, plan, request.inputs());
        if (RunJson.write(inputs).length() > 20_000) {
            throw new IllegalArgumentException("任务参数超过 20000 个字符");
        }
        List<String> formats = request.formats() == null && reuse ? parent.formats() : normalizeFormats(request.formats(), kind);
        boolean approval = !isContextCommand(request.prompt()) && (connectorId != null
                || (request.requireApproval() == null ? reuse && parent.requireApproval() : request.requireApproval()));
        var specialist = SpecialistCatalog.find(kind);
        if (specialist != null) approval |= specialist.needsApproval(AuditToolRegistry.options(inputs));
        AgentOptions options = new AgentOptions(modeSelection.requestedMode(), knowledgeIds, agentId,
                selectedAgent == null ? null : selectedAgent.version(), selectedAgent == null ? null : selectedAgent.instructions(),
                customSkill != null ? customSkill.instructions() : skill == null ? null : skill.instructions(),
                selectedAgent == null ? null : selectedAgent.toolIds(), connector == null ? null : connectorId,
                connector == null ? null : connector.protocol(), connector == null ? null : connector.revision(),
                modelFingerprint(model), bindSkills(projectId, request.prompt(), selectedAgent, requestedSkill),
                decision.intent(), request.webSearch(), ModelService.LOCAL_ID.equals(model) || delegates
                        || "command".equals(decision.intent()) ? List.of() : workflowDefinitions.exposed(projectId, "chat").stream()
                                .limit(12).map(item -> new WorkflowToolBinding(item.workflowId(), item.version())).toList());
        RunInput input = new RunInput(request.prompt().strip(), model, mode, kind, fileIds, inputs, formats, approval,
                parent == null ? null : parent.id(), customSkill != null ? customSkill.id() : skill == null ? null : skill.info().id(),
                customSkill != null ? customSkill.version() : skill == null ? null : skill.info().version(), automatic, options);
        return new PreparedRun(input, plan, skill, customSkill, decision);
    }

    private List<SkillBinding> bindSkills(String projectId, String prompt, CapabilityService.AgentSnapshot agent,
            String selectedId) {
        if (isContextCommand(prompt)) {
            return List.of();
        }
        List<String> eligible = agent == null
                ? capabilities.applicableSkills(projectId, prompt).stream().map(CapabilityService.SkillCandidate::id).toList()
                : agent.skillIds();
        return eligible.stream().filter(id -> !Objects.equals(id, selectedId))
                .filter(id -> skills.list().stream().noneMatch(item -> item.id().equals(id)) || skills.enabled(projectId, id))
                .limit(12).map(id -> {
            if (skills.list().stream().anyMatch(item -> item.id().equals(id))) {
                var skill = skills.require(id);
                return new SkillBinding(id, skill.info().name(), skill.info().description(), skill.info().version(),
                        skill.instructions());
            }
            var skill = capabilities.resolveSkill(projectId, id);
            return new SkillBinding(id, skill.name(), skill.description(), skill.version(), skill.instructions());
        }).toList();
    }

    private Map<String, Object> prepareInputs(StoredRun parent, List<String> files, ModelService.AgentPlan plan,
            Map<String, Object> submitted) {
        Map<String, Object> inputs = new LinkedHashMap<>();
        if (parent != null) {
            inputs.putAll(parent.inputs());
            inheritFile(parent, files, submitted, inputs, "bankFileId", "bankVersionId");
            inheritFile(parent, files, submitted, inputs, "voucherFileId", "voucherVersionId");
            inheritFile(parent, files, submitted, inputs, "fileId", "versionId");
        }
        if (plan != null) {
            inputs.putAll(plan.inputs());
        }
        if (submitted != null) {
            inputs.putAll(submitted);
            if (submitted.containsKey("replyFormats")) {
                inputs.put("replyFormats", ReplyPresentation.normalize(submitted.get("replyFormats")));
            }
        }
        return Collections.unmodifiableMap(inputs);
    }

    private void inheritFile(StoredRun parent, List<String> files, Map<String, Object> submitted,
            Map<String, Object> inputs, String fileKey, String versionKey) {
        FileInput prior = parent.inputVersions().get(fileKey);
        if (!files.isEmpty() || submitted != null && submitted.containsKey(fileKey)) {
            inputs.remove(fileKey);
            inputs.remove(versionKey);
        } else if (prior != null) {
            inputs.put(fileKey, prior.fileId());
            inputs.put(versionKey, prior.versionId());
        }
    }

    private String modelFingerprint(String modelId) {
        ModelService.ModelInfo profile = models.list().stream().filter(item -> item.id().equals(modelId)).findFirst()
                .orElseThrow(() -> conflict("任务所选模型已不可用"));
        var effective = new ArrayList<>(java.util.Arrays.<Object>asList(profile.id(), profile.provider(),
                profile.model(), profile.baseUrl(), profile.supportsThinking(), profile.supportsReasoningEffort()));
        effective.addAll(profile.executionOptions());
        return RunJson.digest(effective);
    }

    private String optionalChoice(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        if (value.length() > 150) {
            throw new IllegalArgumentException("能力标识超过长度限制");
        }
        return value.strip();
    }

    private List<String> normalizeKnowledgeIds(List<String> ids) {
        if (ids == null) {
            return List.of();
        }
        if (ids.size() > 12 || ids.stream().anyMatch(id -> optionalChoice(id) == null)) {
            throw new IllegalArgumentException("每轮最多选择 12 个有效知识库");
        }
        return ids.stream().map(String::strip).distinct().toList();
    }

    private record PreparedRun(RunInput input, ModelService.AgentPlan plan, BuiltInSkills.Skill skill,
            CapabilityService.SkillSnapshot customSkill, IntentRouter.Decision decision) {}

    private List<String> normalizeFileIds(List<String> input) {
        if (input == null) {
            return List.of();
        }
        if (input.size() > 30 || input.stream().anyMatch(id -> id == null || id.isBlank() || id.length() > 120)) {
            throw new IllegalArgumentException("每项任务最多关联 30 个有效的工作区文件标识");
        }
        return input.stream().map(String::strip).toList();
    }

    private List<String> normalizeFormats(List<String> input, String kind) {
        if (input == null) {
            return kind.equals("chat") ? List.of() : List.of("xlsx");
        }
        if (input.size() > 7) {
            throw new IllegalArgumentException("最多选择七种交付格式");
        }
        Set<String> formats = new LinkedHashSet<>();
        for (String item : input) {
            String format = item == null ? "" : item.strip().toLowerCase(Locale.ROOT);
            if (!FORMATS.contains(format)) {
                throw new IllegalArgumentException("不支持的交付格式：" + format);
            }
            formats.add(format);
        }
        return List.copyOf(formats);
    }

    private String key(String header, String body) {
        if (header != null && body != null && !header.equals(body)) {
            throw new IllegalArgumentException("提交标识不一致");
        }
        String value = header == null ? body : header;
        if (value != null && (value.isBlank() || value.length() > 160)) {
            throw new IllegalArgumentException("提交标识应为 1 至 160 个字符");
        }
        return value;
    }

    private ResponseStatusException conflict(String reason) {
        return new ResponseStatusException(HttpStatus.CONFLICT, reason);
    }

    private void discardTemporary(Path path) {
        if (!stagingRoot.equals(path.toAbsolutePath().normalize().getParent())) {
            throw new IllegalArgumentException("临时目录超出运行范围");
        }
        try (var walk = Files.walk(path)) {
            for (Path entry : walk.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(entry);
            }
        } catch (IOException failure) {
            LOG.warn("Failed to remove a run staging directory", failure);
        }
    }
}
