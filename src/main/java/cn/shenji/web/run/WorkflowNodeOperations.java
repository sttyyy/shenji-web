package cn.shenji.web.run;

import static cn.shenji.web.run.WorkflowLedger.JSON;

import cn.shenji.web.audit.AuditEngine;
import cn.shenji.web.audit.AuditVerdict;
import cn.shenji.web.audit.ReportRenderer;
import cn.shenji.web.capability.CapabilityConnectorClient;
import cn.shenji.web.capability.CapabilityService;
import cn.shenji.web.database.ProjectDatabaseService;
import cn.shenji.web.database.RemoteJdbcService;
import cn.shenji.web.knowledge.KnowledgeService;
import cn.shenji.web.model.ModelService;
import cn.shenji.web.toolbox.SpecialistCatalog;
import cn.shenji.web.toolbox.SpecialistToolbox;
import cn.shenji.web.workflow.WorkflowCatalog;
import cn.shenji.web.workflow.IsolatedWorkflowWorker;
import cn.shenji.web.workflow.WorkflowCompiler;
import cn.shenji.web.workflow.WorkflowCompiler.NodePlan;
import cn.shenji.web.workflow.WorkflowDefinition.Node;
import cn.shenji.web.workspace.WorkspaceService;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.stereotype.Component;

@Component
class WorkflowNodeOperations {
    private static final Pattern SLOT = Pattern.compile("\\{\\{\\s*([0-9A-Za-z_.-]+)\\s*}}");
    private final AuditEngine audit;
    private final WorkspaceService workspace;
    private final ReportRenderer renderer;
    private final ModelService models;
    private final WorkflowCompiler compiler;
    private final KnowledgeService knowledge;
    private final CapabilityConnectorClient connectors;
    private final ProjectDatabaseService databases;
    private final IsolatedWorkflowWorker workers;
    private final CapabilityService capabilities;
    private final SpecialistToolbox specialist;
    private final RemoteJdbcService jdbc;

    WorkflowNodeOperations(AuditEngine audit, WorkspaceService workspace, ReportRenderer renderer, ModelService models,
            WorkflowCompiler compiler, KnowledgeService knowledge, CapabilityConnectorClient connectors, ProjectDatabaseService databases,
            IsolatedWorkflowWorker workers, CapabilityService capabilities, SpecialistToolbox specialist, RemoteJdbcService jdbc) {
        this.audit = audit;
        this.workspace = workspace;
        this.renderer = renderer;
        this.models = models;
        this.compiler = compiler;
        this.knowledge = knowledge;
        this.connectors = connectors;
        this.databases = databases;
        this.workers = workers;
        this.capabilities = capabilities;
        this.specialist = specialist;
        this.jdbc = jdbc;
    }

    Output execute(RunRecords.StoredRun run, Node node, NodePlan plan, Map<String, Object> inputs, Path runDirectory,
                   String address, BooleanSupplier active, java.util.function.Consumer<String> visible) throws Exception {
        Object value = inputs.get("input");
        return switch (node.type()) {
            case "workflow_input", "workflow_output" -> Output.of(inputs, "已绑定 " + inputs.size() + " 项");
            case "variable_aggregator" -> Output.of(Map.of("dict", inputs), "已归集 " + inputs.size() + " 个变量");
            case "bank_validate" -> validate(run, object(value, "流水核对输入"));
            case "bank_candidates" -> {
                var data = JSON.convertValue(value, AuditEngine.BankData.class);
                var found = audit.bankCandidates(data);
                yield Output.of("result", found, "候选匹配完成，日期窗口 " + data.dateWindow() + " 天");
            }
            case "bank_classify" -> verdict(audit.classifyBank(JSON.convertValue(value, AuditEngine.BankCandidates.class)));
            case "audit_export" -> export(value, runDirectory, address);
            case "tool", "http_request" -> tool(run, plan, inputs, runDirectory, address, active);
            case "condition" -> condition(node, inputs.get("value"));
            case "prompt_template" -> Output.of("text", interpolate(node.text("template"), inputs), "提示词已组装");
            case "file_read", "document_to_markdown" -> read(run, node, inputs.get("file"));
            case "file_write" -> write(runDirectory, address, node.text("fileName"), String.valueOf(inputs.get("text")));
            case "knowledge_search" -> retrieve(run, plan, String.valueOf(inputs.get("query")));
            case "llm" -> model(plan, String.valueOf(inputs.get("prompt")), "", active, visible);
            case "subagent" -> {
                var agent = capabilities.resolveAgent(run.projectId(), String.valueOf(plan.binding().get("agentId")));
                if (!agent.version().equals(plan.binding().get("agentVersion"))) {
                    throw new Blocked("子智能体的发布版本已变更，请重新选择并发布", Map.of());
                }
                yield model(plan, String.valueOf(inputs.get("prompt")), agent.instructions(), active, visible);
            }
            case "python_script", "node_script", "shell_script" -> Output.of("result",
                    workers.execute(String.valueOf(plan.binding().get("runtime")), String.valueOf(plan.binding().get("image")),
                            node.text("code"), inputs.get("input"), active), "隔离 Worker 已返回结果");
            case "database_query" -> {
                var database = file(run, inputs.get("file"));
                var result = databases.query(run.projectId(), database.fileId(), database.versionId(), node.text("sql"),
                        (Integer) plan.binding().get("limit"));
                yield Output.of("result", result, "数据库返回 " + result.rows().size() + " 行");
            }
            case "postgres_query" -> {
                var result = jdbc.query(run.projectId(), String.valueOf(plan.binding().get("connectionId")), new RemoteJdbcService.Query(
                        node.text("table"), List.of(), node.text("filterColumn"),
                        Objects.toString(inputs.get("filter_value"), node.text("filterValue")), node.text("orderColumn"),
                        (Integer) plan.binding().get("limit"), (Integer) plan.binding().get("revision")));
                Path target = Files.createDirectories(folder(runDirectory, address)).resolve("外部数据库查询快照.json");
                Files.writeString(target, JSON.writeValueAsString(result), StandardCharsets.UTF_8);
                var report = new WorkflowLedger.Report(runDirectory.relativize(target).toString().replace('\\', '/'),
                        target.getFileName().toString(), "json", "application/json");
                yield new Output(Map.of("result", result), List.of(report), "已保存 " + result.rows().size() + " 行授权查询证据");
            }
            default -> throw new IllegalStateException("未绑定节点执行能力");
        };
    }

    private Output validate(RunRecords.StoredRun run, Map<String, Object> inputs) throws IOException {
        var bank = file(run, inputs.get("bank_file"));
        var voucher = file(run, inputs.get("voucher_file"));
        if (bank.fileId().equals(voucher.fileId())) throw new Blocked("流水与凭证须使用不同文件", Map.of());
        int days = WorkflowCatalog.boundedInt(inputs.get("date_window"), 2, 0, 365, "日期窗口");
        var validated = audit.validateBank(stage(run, bank), stage(run, voucher), days, bank.name(), voucher.name());
        if (validated.diagnostic() != null) throw new Blocked(validated.diagnostic().message(), validated.diagnostic().summary());
        var data = validated.data();
        return Output.of("result", data, "字段校验通过，流水 " + data.bank().size() + " 行，凭证 " + data.vouchers().size() + " 行");
    }

    private Output tool(RunRecords.StoredRun run, NodePlan plan, Map<String, Object> inputs, Path root, String address,
            BooleanSupplier active) throws IOException {
        String id = String.valueOf(plan.binding().get("toolId"));
        var special = SpecialistCatalog.find(id);
        if (special != null) {
            if (special.engine().equals("worker") && !Objects.equals(workers.image("specialist"), plan.binding().get("workerImage"))) {
                throw new Blocked("专项 Worker 镜像版本已变更，请复核并发布", Map.of());
            }
            var sources = new ArrayList<SpecialistToolbox.Reference>();
            for (int i = 1; i <= special.maxFiles(); i++) {
                Object supplied = inputs.get("file_" + i);
                if (supplied != null) {
                    var frozen = file(run, supplied);
                    sources.add(new SpecialistToolbox.Reference(frozen.fileId(), frozen.versionId()));
                }
            }
            var parameters = new LinkedHashMap<>(AuditToolRegistry.options(inputs));
            if (id.equals("text-extract")) {
                Object selected = plan.binding().get("modelId");
                Object incoming = parameters.getOrDefault("modelId", "");
                if (!"".equals(incoming) && !Objects.equals(incoming, selected))
                    throw new Blocked("语义模型需要在节点上锁定并重新发布", Map.of());
                if (selected != null) {
                    verifyModel(plan);
                    parameters.put("modelId", selected);
                }
            }
            var result = specialist.execute(run.projectId(), id, sources, parameters,
                    "external".equals(plan.binding().get("effect")), active);
            var files = SpecialistToolbox.derivatives(result, Files.createDirectories(folder(root, address))).stream()
                    .map(report -> new WorkflowLedger.Report(root.relativize(report.path()).toString().replace('\\', '/'),
                            report.fileName(), report.format(), report.contentType())).toList();
            return new Output(Map.of("result", SpecialistToolbox.verdict(id, result)), files, "专项核查完成");
        }
        return switch (id) {
            case "reconcile" -> {
                var validated = validate(run, inputs);
                yield verdict(audit.classifyBank(audit.bankCandidates((AuditEngine.BankData) validated.values().get("result"))));
            }
            case "cost" -> verdict(audit.costDelta(decimal(inputs, "bidQuantity"), decimal(inputs, "bidPrice"),
                    decimal(inputs, "settlementQuantity"), decimal(inputs, "settlementPrice")));
            case "anomaly" -> {
                var source = file(run, inputs.get("file"));
                yield verdict(audit.findDuplicateVouchers(stage(run, source), source.name()));
            }
            case "mock_mcp" -> Output.of("result", Map.of("ok", true, "echo", inputs.get("text")), "本机模拟 MCP 已返回");
            case "mcp" -> {
                var result = connectors.invokeMcpTool(run.projectId(), String.valueOf(plan.binding().get("connectorId")),
                        (Integer) plan.binding().get("revision"), String.valueOf(plan.binding().get("toolName")),
                        object(inputs.get("arguments"), "MCP 输入"));
                if (result.path("isError").asBoolean(false)) throw new Blocked("MCP 工具返回业务错误，请核对外部执行结果", Map.of());
                yield Output.of("result", JSON.convertValue(result, WorkflowLedger.OBJECT), "MCP 工具已返回");
            }
            default -> throw new IllegalStateException("未找到工具绑定");
        };
    }

    private static Output verdict(AuditVerdict verdict) {
        if (!verdict.ok()) throw new Blocked(verdict.message(), verdict.summary());
        return Output.of("result", verdict, verdict.message());
    }

    private Output export(Object value, Path root, String address) throws IOException {
        var verdict = JSON.convertValue(value, AuditVerdict.class);
        if (!verdict.ok()) throw new Blocked(verdict.message(), verdict.summary());
        var rendered = renderer.render(verdict, List.of("xlsx"), folder(root, address));
        var reports = rendered.stream().map(report -> new WorkflowLedger.Report(root.relativize(report.path()).toString().replace('\\', '/'),
                report.fileName(), report.format(), report.contentType())).toList();
        return new Output(Map.of("result", Map.of("summary", verdict.summary(), "message", verdict.message())),
                reports, "对账底稿已生成");
    }

    private Output read(RunRecords.StoredRun run, Node node, Object value) {
        var input = file(run, value);
        var preview = workspace.preview(run.projectId(), input.fileId(), input.versionId());
        if (preview.text() == null) {
            throw new Blocked("当前文件没有可读文本。请提供可提取文本的资料：" + input.name(),
                    Map.of("fileId", input.fileId(), "versionId", input.versionId()));
        }
        String text = preview.text();
        if (text.length() > 80_000 || preview.truncated()) {
            text = text.substring(0, Math.min(text.length(), 80_000)) + "\n\n（工作区文本预览已截断）";
        }
        if ("document_to_markdown".equals(node.type())) text = "## " + input.name().replaceAll("[\\r\\n]", " ") + "\n\n" + text;
        return Output.of("text", text, "已读取 " + input.name());
    }

    private static Output write(Path root, String address, String name, String text) throws IOException {
        if (text.length() > 1_000_000) throw new Blocked("文本交付物超出节点容量", Map.of());
        Path target = Files.createDirectories(folder(root, address)).resolve(name);
        Files.writeString(target, text, StandardCharsets.UTF_8);
        String format = name.substring(name.lastIndexOf('.') + 1);
        String contentType = switch (format) {
            case "md" -> "text/markdown";
            case "json" -> "application/json";
            default -> "text/plain";
        };
        return new Output(Map.of("result", Map.of("fileName", name)), List.of(new WorkflowLedger.Report(
                root.relativize(target).toString().replace('\\', '/'), name, format, contentType)), "已生成 " + name);
    }

    private Output retrieve(RunRecords.StoredRun run, NodePlan plan, String query) {
        var result = knowledge.retrieve(run.projectId(), List.of(String.valueOf(plan.binding().get("libraryId"))),
                query, (Integer) plan.binding().get("limit"));
        List<String> snippets = new ArrayList<>();
        for (var hit : result.hits()) snippets.add(JSON.writeValueAsString(hit));
        return Output.of(Map.of("text", String.join("\n", snippets), "hits", result.hits()),
                "知识库命中 " + result.hits().size() + " 条");
    }

    private Output model(NodePlan plan, String prompt, String instructions, BooleanSupplier active,
            java.util.function.Consumer<String> visible) {
        if (prompt.length() > 30_000) throw new Blocked("模型输入超过 30000 字，请缩小资料范围", Map.of());
        var model = verifyModel(plan);
        if (ModelService.LOCAL_ID.equals(model.id())) {
            return Output.of("text", "本地模拟已接收核查要求。现可审阅流程和提示词。配置实际模型后可生成审计辅助意见。",
                    "本机模型试跑完成");
        }
        String system = instructions.isBlank() ? AuditPrompts.SYSTEM : AuditPrompts.SYSTEM + "\n\n本项目子智能体定义\n" + instructions;
        var buffer = new StringBuilder();
        long[] lastWrite = {System.nanoTime()};
        var answer = models.agentTurn(model.id(), List.of(new SystemMessage(system), new UserMessage(prompt)),
                List.of(), "medium", delta -> {
                    if (!active.getAsBoolean()) throw new WorkflowExecutor.Stopped();
                    buffer.append(delta);
                    long now = System.nanoTime();
                    if (buffer.length() >= 600 || now - lastWrite[0] >= 180_000_000L) {
                        visible.accept(buffer.toString());
                        buffer.setLength(0);
                        lastWrite[0] = now;
                    }
                });
        if (!buffer.isEmpty() && active.getAsBoolean()) visible.accept(buffer.toString());
        return Output.of("text", Objects.toString(answer.getText(), ""), "模型回答已保存");
    }

    private ModelService.ModelInfo verifyModel(NodePlan plan) {
        var model = compiler.model(String.valueOf(plan.binding().get("modelId")));
        if (!Objects.equals(model.model(), plan.binding().get("model")) || !Objects.equals(model.provider(), plan.binding().get("provider"))
                || !Objects.equals(model.baseUrl(), plan.binding().get("baseUrl"))
                || !Objects.equals(model.executionOptions(), plan.binding().getOrDefault("modelOptions", List.of()))) {
            throw new Blocked("模型配置已变更，请复核并发布新版本", Map.of());
        }
        return model;
    }

    private static Output condition(Node node, Object value) {
        boolean passed = switch (node.text("operator")) {
            case "exists" -> value != null;
            case "equals" -> Objects.equals(value, node.params().get("compareTo"));
            default -> value != null && !Boolean.FALSE.equals(value) && !"".equals(value)
                    && (!(value instanceof Number number) || number.doubleValue() != 0);
        };
        return Output.of(Map.of(passed ? "true" : "false", value == null ? false : value), passed ? "走满足分支" : "走不满足分支");
    }

    private static String interpolate(String template, Map<String, Object> inputs) {
        return SLOT.matcher(template).replaceAll(found -> {
            Object value = inputs.get(found.group(1));
            return Matcher.quoteReplacement(value == null ? "" : value instanceof String text ? text : JSON.writeValueAsString(value));
        });
    }

    private static Path folder(Path root, String address) { return root.resolve(RunJson.digest(address).substring(0, 20)); }
    private static BigDecimal decimal(Map<String, Object> in, String key) { return new BigDecimal(in.get(key).toString()); }
    private Path stage(RunRecords.StoredRun run, RunRecords.FileInput file) { return workspace.stage(run.projectId(), file.fileId(), file.versionId()); }

    private static RunRecords.FileInput file(RunRecords.StoredRun run, Object value) {
        if (value == null) throw new Blocked("缺少已冻结的源文件", Map.of());
        var file = JSON.convertValue(value, RunRecords.FileInput.class);
        if (!run.inputVersions().containsValue(file)) throw new Blocked("文件没有列入本次运行的冻结资料", Map.of());
        return file;
    }

    static Map<String, Object> object(Object value, String label) {
        if (!(value instanceof Map<?, ?>)) throw new IllegalArgumentException(label + "需要对象类型");
        return JSON.convertValue(value, WorkflowLedger.OBJECT);
    }

    record Output(Map<String, Object> values, List<WorkflowLedger.Report> reports, String message) {
        static Output of(String key, Object value, String message) { return of(Map.of(key, value), message); }
        static Output of(Map<String, Object> values, String message) { return new Output(values, List.of(), message); }
    }

    static final class Blocked extends RuntimeException {
        final Map<String, Object> details;
        Blocked(String message, Map<String, Object> details) { super(message); this.details = details; }
    }
}
