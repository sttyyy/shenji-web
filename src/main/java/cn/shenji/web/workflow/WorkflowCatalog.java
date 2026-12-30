package cn.shenji.web.workflow;

import static cn.shenji.web.workflow.WorkflowDefinition.*;

import cn.shenji.web.toolbox.SpecialistCatalog;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;
import tools.jackson.core.type.TypeReference;

@Component
public class WorkflowCatalog {
    private final IsolatedWorkflowWorker workers;

    WorkflowCatalog(IsolatedWorkflowWorker workers) { this.workers = workers; }
    private static final TypeReference<List<Field>> FIELDS = new TypeReference<>() {};
    private static final List<NodeType> TYPES = List.of(
            type("workflow_input", "工作流输入", "流程", "声明运行所需的文件和参数。", List.of(), List.of()),
            type("workflow_output", "工作流输出", "流程", "返回汇总、证据及交付物。", List.of(), List.of()),
            type("condition", "条件分支", "流程", "按输入值选择一个出口。", in("value", "any"), out("true", "any", "false", "any")),
            type("loop", "循环", "流程", "遍历数组，逐项调用固定版本的子流程。", in("items", "array"), out("results", "array")),
            type("workflow_call", "子工作流", "流程", "调用本项目已发布的固定版本。", List.of(), List.of()),
            type("variable_aggregator", "变量聚合", "流程", "将上游字段汇总为具名对象。", List.of(), out("dict", "object")),
            type("note", "注释", "流程", "记录口径或补证要求。", List.of(), List.of()),
            type("bank_validate", "字段校验", "审计规则", "校验两份源表和日期窗口。", in("input", "object"), out("result", "bank_data")),
            type("bank_candidates", "候选匹配", "审计规则", "按业务编号和日期窗口生成候选。", in("input", "bank_data"), out("result", "bank_candidates")),
            type("bank_classify", "对账归类", "审计规则", "输出已匹配、待人工复核和未匹配明细。", in("input", "bank_candidates"), out("result", "verdict")),
            type("audit_export", "生成审计底稿", "审计规则", "按规则结果生成 Excel 底稿。", in("input", "verdict"), out("result", "object")),
            type("tool", "工具调用", "审计规则", "绑定内置审计规则或审批过的 MCP 工具。", List.of(), List.of()),
            type("file_read", "文件读取", "资料", "读取本次运行冻结的资料。", in("file", "file"), out("text", "text")),
            type("file_write", "文件写入", "资料", "保存文本为项目交付物。", in("text", "text"), out("result", "object")),
            type("document_to_markdown", "文档转 Markdown", "资料", "提取项目文档正文及来源位置。", in("file", "file"), out("text", "text")),
            type("knowledge_search", "知识库检索", "资料", "在所选项目知识库检索依据。", in("query", "text"), out("text", "text", "hits", "array")),
            type("prompt_template", "提示词模板", "智能体", "使用具名变量生成任务指令。", List.of(), out("text", "text")),
            type("llm", "大语言模型", "智能体", "使用本机配置的模型处理指令。", in("prompt", "text"), out("text", "text")),
            type("subagent", "子智能体", "智能体", "委派给当前项目启用的发布智能体。", in("prompt", "text"), out("text", "text")),
            script("python_script", "Python 脚本"),
            script("node_script", "Node.js 脚本"),
            script("shell_script", "Shell 脚本"),
            type("http_request", "HTTP 请求", "扩展", "通过获准的 MCP 工具执行授权 HTTP 请求。",
                    in("arguments", "object"), out("result", "object")),
            type("database_query", "数据库查询", "扩展", "读取本次冻结的 SQLite 文件并运行单条只读查询。",
                    in("file", "file"), out("result", "object")),
            type("postgres_query", "PostgreSQL 视图查询", "扩展", "复核后读取指定授权视图并保存来源快照。",
                    List.of(new Field("filter_value", "text", false, "可选等值筛选值", null)), out("result", "object")));

    private static final List<Tool> TOOLS = List.of(
            new Tool("reconcile", "银行流水核对", "bank-reconciliation@1", "read", 60,
                    "按业务编号、自然日窗口和金额核对流水与凭证。",
                    List.of(new Field("bank_file", "file", true), new Field("voucher_file", "file", true),
                            new Field("date_window", "number", false, "日期窗口（自然日）", 2)), out("result", "verdict")),
            new Tool("cost", "工程量价差复核", "cost-delta@1", "read", 10,
                    "核算招标与结算合价、量差和价差。",
                    List.of(new Field("bidQuantity", "number", true), new Field("bidPrice", "number", true),
                            new Field("settlementQuantity", "number", true), new Field("settlementPrice", "number", true)),
                    out("result", "verdict")),
            new Tool("anomaly", "凭证重复疑点", "duplicate-voucher@1", "read", 60,
                    "定位重复凭证号和源工作表行。",
                    in("file", "file"), out("result", "verdict")),
            new Tool("mock_mcp", "本机模拟 MCP 回执", "mock-mcp@1", "none", 5,
                    "回显测试文本，验证 MCP 工具绑定和事件记录。",
                    in("text", "text"), out("result", "object")),
            new Tool("mcp", "项目 MCP 工具", "connection", "external", 40,
                    "调用项目批准的外部工具，需要逐节点复核。",
                    in("arguments", "object"), out("result", "object")));

    public List<NodeType> nodeTypes() { return TYPES.stream().map(this::availability).toList(); }
    public List<Tool> tools() {
        return java.util.stream.Stream.concat(TOOLS.stream(), SpecialistCatalog.tools().stream()
                .filter(tool -> !tool.engine().equals("worker") || workers.image("specialist") != null)
                .map(WorkflowCatalog::specialistTool)).toList();
    }
    public NodeType type(String id) { return TYPES.stream().filter(t -> t.id().equals(id)).map(this::availability).findFirst().orElse(null); }
    public Tool tool(String id) { return tools().stream().filter(t -> t.id().equals(id)).findFirst().orElse(null); }

    private static Tool specialistTool(SpecialistCatalog.Tool tool) {
        var fields = new ArrayList<Field>();
        for (int i = 1; i <= tool.maxFiles(); i++) {
            fields.add(new Field("file_" + i, "file", i <= tool.minFiles(), "资料 " + i, null));
        }
        fields.add(new Field("parameters", "object", false, "工具选项", Map.of()));
        boolean approved = tool.engine().equals("network") || List.of("redact", "text-extract").contains(tool.id());
        return new Tool(tool.id(), tool.name(), tool.version(), approved ? "external" : "read", 165, tool.description(),
                fields, out("result", "verdict"));
    }

    public static List<Field> fields(Node node) {
        Object value = node.params().get("fields");
        return value == null ? List.of() : JSON.convertValue(value, FIELDS);
    }

    public static boolean compatible(String source, String target) {
        return target.equals(source) || "any".equals(source) || "any".equals(target);
    }

    public static boolean accepts(String type, Object value) {
        if (value == null) return false;
        return switch (type) {
            case "any" -> true;
            case "file" -> value instanceof String || value instanceof Map<?, ?>;
            case "text" -> value instanceof String;
            case "number" -> value instanceof Number;
            case "boolean" -> value instanceof Boolean;
            case "array" -> value instanceof List<?>;
            default -> value instanceof Map<?, ?>;
        };
    }

    public static int boundedInt(Object value, int fallback, int min, int max, String label) {
        if (value == null) return fallback;
        try {
            int result = new BigDecimal(value.toString()).intValueExact();
            if (result >= min && result <= max) return result;
        } catch (ArithmeticException | NumberFormatException ignored) {
            // Use the same diagnostic for format and range errors.
        }
        throw new IllegalArgumentException(label + "须为 " + min + " 至 " + max + " 的整数");
    }

    public static Map<String, Object> schema(List<Field> fields) {
        Map<String, Object> properties = new LinkedHashMap<>();
        for (Field field : fields) {
            Map<String, Object> shape = new LinkedHashMap<>();
            if ("file".equals(field.type())) {
                shape.put("oneOf", List.of(Map.of("type", "string"), Map.of("type", "object",
                        "properties", Map.of("fileId", Map.of("type", "string"), "versionId", Map.of("type", "string")),
                        "required", List.of("fileId"), "additionalProperties", false)));
            } else if (!"any".equals(field.type())) {
                shape.put("type", "text".equals(field.type()) ? "string" : field.type());
            }
            if (!field.description().isBlank()) shape.put("description", field.description());
            if (field.defaultValue() != null) shape.put("default", field.defaultValue());
            properties.put(field.name(), shape);
        }
        return Map.of("type", "object", "properties", properties, "additionalProperties", false, "required",
                fields.stream().filter(Field::required).filter(field -> field.defaultValue() == null).map(Field::name).toList());
    }

    private static NodeType type(String id, String name, String group, String description, List<Field> inputs, List<Field> outputs) {
        return new NodeType(id, name, group, description, true, inputs, outputs);
    }

    private static NodeType script(String id, String name) {
        return new NodeType(id, name, "扩展", "使用本机预装的隔离 Worker，审批后执行。", false,
                List.of(new Field("input", "any", false)), out("result", "any"));
    }

    private NodeType availability(NodeType spec) {
        if (spec.available()) return spec;
        String runtime = spec.id().substring(0, spec.id().indexOf('_'));
        boolean ready = workers.image(runtime) != null;
        return new NodeType(spec.id(), spec.name(), spec.group(), ready ? spec.description() : "需要注册本机缓存的隔离 Worker 镜像。",
                ready, spec.inputs(), spec.outputs());
    }

    private static List<Field> in(String name, String type) { return List.of(new Field(name, type, true)); }
    private static List<Field> out(String name, String type) { return List.of(new Field(name, type, false)); }
    private static List<Field> out(String first, String firstType, String second, String secondType) {
        return List.of(new Field(first, firstType, false), new Field(second, secondType, false));
    }

    public record NodeType(String id, String name, String group, String description, boolean available,
                           List<Field> inputs, List<Field> outputs) {}
    public record Tool(String id, String name, String version, String effect, int timeoutSeconds, String description,
                       List<Field> inputs, List<Field> outputs) {}
}
