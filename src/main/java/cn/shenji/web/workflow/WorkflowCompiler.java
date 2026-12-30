package cn.shenji.web.workflow;

import static cn.shenji.web.workflow.WorkflowDefinition.*;

import cn.shenji.web.capability.CapabilityService;
import cn.shenji.web.database.RemoteJdbcService;
import cn.shenji.web.knowledge.KnowledgeService;
import cn.shenji.web.model.ModelService;
import cn.shenji.web.toolbox.SpecialistCatalog;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

@Component
public class WorkflowCompiler {
    private final WorkflowCatalog catalog;
    private final CapabilityService capabilities;
    private final ModelService models;
    private final KnowledgeService knowledge;
    private final IsolatedWorkflowWorker workers;
    private final RemoteJdbcService jdbc;

    WorkflowCompiler(WorkflowCatalog catalog, CapabilityService capabilities, ModelService models, KnowledgeService knowledge,
                     IsolatedWorkflowWorker workers, RemoteJdbcService jdbc) {
        this.catalog = catalog;
        this.capabilities = capabilities;
        this.models = models;
        this.knowledge = knowledge;
        this.workers = workers;
        this.jdbc = jdbc;
    }

    public Check compile(String projectId, WorkflowDefinition definition, VersionLookup lookup) {
        checkSize(definition);
        List<Diagnostic> issues = new ArrayList<>();
        Map<String, NodePlan> plans = new LinkedHashMap<>();
        Set<String> ids = new HashSet<>();
        for (Node node : definition.nodes()) {
            if (!identifier(node.id()) || !ids.add(node.id())) {
                issues.add(Diagnostic.node("node_id", node.id(), "节点标识无效或重复"));
                continue;
            }
            var type = catalog.type(node.type());
            if (type == null || !type.available()) {
                issues.add(Diagnostic.node(type == null ? "unknown_node" : "dependency", node.id(),
                        type == null ? "未识别的节点类型 " + node.type() : type.description()));
                continue;
            }
            if ("note".equals(node.type())) continue;
            try {
                plans.put(node.id(), bind(projectId, node, type, lookup));
            } catch (ResponseStatusException failure) {
                issues.add(Diagnostic.node("dependency", node.id(), failure.getReason()));
            } catch (IllegalArgumentException | tools.jackson.core.JacksonException failure) {
                issues.add(Diagnostic.node("node_config", node.id(), failure.getMessage()));
            }
        }

        String input = single(definition.nodes(), plans, "workflow_input", "输入", issues);
        String output = single(definition.nodes(), plans, "workflow_output", "输出", issues);
        Map<String, List<Edge>> inbound = new LinkedHashMap<>();
        Map<String, Set<String>> next = new LinkedHashMap<>();
        plans.keySet().forEach(id -> { inbound.put(id, new ArrayList<>()); next.put(id, new LinkedHashSet<>()); });
        Set<String> edgeIds = new HashSet<>();
        for (Edge edge : definition.edges()) {
            if (!identifier(edge.id()) || !edgeIds.add(edge.id())) {
                issues.add(Diagnostic.edge("edge_id", edge, "连线标识无效或重复"));
                continue;
            }
            var source = plans.get(edge.source());
            var target = plans.get(edge.target());
            var from = source == null ? null : field(source.outputs(), edge.sourcePort());
            var to = target == null ? null : field(target.inputs(), edge.targetPort());
            if (from == null || to == null) {
                issues.add(Diagnostic.edge("port", edge, "找不到源端口或目标端口"));
            } else if (!WorkflowCatalog.compatible(from.type(), to.type())) {
                issues.add(Diagnostic.edge("port_type", edge, "端口类型不匹配（" + from.type() + " → " + to.type() + "）"));
            } else if (inbound.get(edge.target()).stream().anyMatch(current -> current.targetPort().equals(edge.targetPort()))) {
                issues.add(Diagnostic.edge("port_capacity", edge, "目标端口只能接收一条连线"));
            } else {
                inbound.get(edge.target()).add(edge);
                next.get(edge.source()).add(edge.target());
            }
        }
        for (var item : plans.entrySet()) {
            var node = item.getValue();
            for (Field port : node.inputs()) {
                if (port.required() && port.defaultValue() == null && !node.constants().containsKey(port.name())
                        && inbound.get(item.getKey()).stream().noneMatch(edge -> port.name().equals(edge.targetPort()))) {
                    issues.add(Diagnostic.node("missing_input", item.getKey(), "请连接必填端口 " + port.name()));
                }
            }
        }
        List<List<String>> layers = layers(next, inbound);
        if (layers.stream().mapToInt(List::size).sum() != plans.size()) {
            Set<String> scheduled = new HashSet<>();
            layers.forEach(scheduled::addAll);
            plans.keySet().stream().filter(id -> !scheduled.contains(id)).forEach(id ->
                    issues.add(Diagnostic.node("cycle", id, "存在环路。可在循环节点绑定固定版本的子流程")));
        }
        if (output != null) {
            Set<String> useful = ancestors(output, inbound);
            for (String id : plans.keySet()) {
                if (!useful.contains(id) && !(id.equals(input) && plans.get(id).outputs().isEmpty())) {
                    issues.add(Diagnostic.node("unreachable", id, "此节点没有通往工作流输出的路径"));
                }
            }
        }
        Map<String, Object> schema = input == null ? Map.of() : WorkflowCatalog.schema(plans.get(input).outputs());
        return new Check(List.copyOf(issues), schema, plans, issues.isEmpty()
                ? new Compiled(definition, plans, inbound, layers, input, output) : null);
    }

    static void checkSize(WorkflowDefinition definition) {
        if (definition == null || definition.name().isBlank() || definition.name().length() > 100
                || definition.description().length() > 4_000) {
            throw new IllegalArgumentException("请填写工作流名称（最多 100 字）和说明（最多 4000 字）");
        }
        if (definition.nodes().size() > 64 || definition.edges().size() > 256
                || JSON.writeValueAsBytes(definition).length > 384 * 1024) {
            throw new IllegalArgumentException("工作流最多 64 个节点、256 条连线，定义上限为 384 KiB");
        }
        var viewport = definition.viewport();
        if (!coordinate(viewport.x()) || !coordinate(viewport.y()) || !Double.isFinite(viewport.zoom())
                || viewport.zoom() < 0.05 || viewport.zoom() > 4) {
            throw new IllegalArgumentException("画布视口坐标无效");
        }
        for (Node node : definition.nodes()) {
            if (!coordinate(node.x()) || !coordinate(node.y()) || node.label().length() > 120
                    || node.type() == null || node.type().isBlank() || node.type().length() > 100) {
                throw new IllegalArgumentException("节点类型、标题或坐标无效");
            }
        }
    }

    private static boolean coordinate(double value) { return Double.isFinite(value) && Math.abs(value) <= 1_000_000; }

    private NodePlan bind(String projectId, Node node, WorkflowCatalog.NodeType type, VersionLookup lookup) {
        List<Field> inputs = type.inputs();
        List<Field> outputs = type.outputs();
        Map<String, Object> binding = new LinkedHashMap<>();
        switch (node.type()) {
            case "workflow_input" -> outputs = declared(node, true);
            case "workflow_output", "variable_aggregator", "prompt_template" -> {
                inputs = declared(node, false);
                if ("workflow_output".equals(node.type())) outputs = inputs;
                if ("prompt_template".equals(node.type()) && node.text("template").isEmpty()) {
                    throw new IllegalArgumentException("请填写提示词模板");
                }
            }
            case "bank_validate", "bank_candidates", "bank_classify" -> binding.put("version", "bank-reconciliation@1");
            case "audit_export" -> binding.put("version", "audit-xlsx@1");
            case "condition" -> {
                if (!Set.of("", "truthy", "equals", "exists").contains(node.text("operator"))) {
                    throw new IllegalArgumentException("请选择有效的条件运算");
                }
                if ("equals".equals(node.text("operator")) && !node.params().containsKey("compareTo")) {
                    throw new IllegalArgumentException("请填写比较值");
                }
                if ("exists".equals(node.text("operator"))) inputs = List.of(new Field("value", "any", false));
            }
            case "file_write" -> {
                if (!node.text("fileName").matches("[^/\\\\:*?\"<>|\\p{Cntrl}]{1,100}\\.(md|txt|json)")) {
                    throw new IllegalArgumentException("请填写 .md、.txt 或 .json 文件名");
                }
            }
            case "database_query" -> {
                if (node.text("sql").isEmpty()) throw new IllegalArgumentException("请填写单条 SQLite 查询");
                binding.put("version", "sqlite-readonly@1");
                binding.put("limit", WorkflowCatalog.boundedInt(node.params().get("limit"), 100, 1, 500, "查询行数"));
            }
            case "postgres_query" -> {
                var profile = jdbc.get(projectId, node.text("connectionId"));
                String view = node.text("table");
                if (!profile.views().contains(view)) throw new IllegalArgumentException("请选择已登记的 PostgreSQL 授权视图");
                binding.put("connectionId", profile.id());
                binding.put("revision", profile.revision());
                binding.put("version", "postgres-view@1");
                binding.put("effect", "external");
                binding.put("limit", WorkflowCatalog.boundedInt(node.params().get("limit"), 100, 1, 500, "查询行数"));
            }
            case "tool" -> {
                var tool = catalog.tool(node.text("toolId"));
                if (tool == null) throw new IllegalArgumentException("请选择工具绑定");
                inputs = tool.inputs();
                outputs = tool.outputs();
                binding.put("toolId", tool.id());
                binding.put("version", tool.version());
                binding.put("effect", tool.effect());
                binding.put("timeoutSeconds", tool.timeoutSeconds());
                if ("mcp".equals(tool.id())) {
                    bindMcp(projectId, node, binding);
                }
                var specialist = SpecialistCatalog.find(tool.id());
                if (specialist != null && specialist.engine().equals("worker")) {
                    binding.put("workerImage", workers.image("specialist"));
                }
                if ("text-extract".equals(tool.id()) && !node.text("specialistModelId").isBlank()) {
                    var selected = model(node.text("specialistModelId"));
                    if (ModelService.LOCAL_ID.equals(selected.id())) throw new IllegalArgumentException("请选择远端语义抽取模型");
                    bindModel(selected, binding);
                }
            }
            case "http_request" -> bindMcp(projectId, node, binding);
            case "llm" -> bindModel(model(node.text("modelId")), binding);
            case "subagent" -> {
                var agent = capabilities.resolveAgent(projectId, node.text("agentId"));
                bindModel(model(models.effectiveId(agent.modelId())), binding);
                binding.put("agentId", agent.id());
                binding.put("agentVersion", agent.version());
            }
            case "python_script", "node_script", "shell_script" -> {
                String runtime = node.type().substring(0, node.type().indexOf('_'));
                if (node.text("code").isBlank() || node.text("code").length() > 64_000) {
                    throw new IllegalArgumentException("请配置已审阅的脚本，最多 64000 字");
                }
                binding.put("runtime", runtime);
                binding.put("image", workers.image(runtime));
                binding.put("approvalRequired", true);
                binding.put("timeoutSeconds", 38);
            }
            case "knowledge_search" -> {
                String library = node.text("libraryId");
                if (knowledge.libraries(projectId).stream().noneMatch(item -> item.id().equals(library))) {
                    throw new IllegalArgumentException("请选择当前项目的知识库");
                }
                binding.put("libraryId", library);
                binding.put("limit", WorkflowCatalog.boundedInt(node.params().get("limit"), 5, 1, 12, "检索条数"));
            }
            case "workflow_call", "loop" -> {
                int version = WorkflowCatalog.boundedInt(node.params().get("version"), 0, 1, Integer.MAX_VALUE, "子流程版本");
                if (version == 0 || node.text("workflowId").isBlank()) throw new IllegalArgumentException("请选择已发布的子流程版本");
                var child = lookup.version(node.text("workflowId"), version);
                binding.put("workflowId", node.text("workflowId"));
                binding.put("version", version);
                if ("workflow_call".equals(node.type())) {
                    inputs = child.inputFields();
                    outputs = child.outputFields();
                } else {
                    if (child.inputFields().stream().noneMatch(field -> "item".equals(field.name()) && "any".equals(field.type()))
                            || child.inputFields().stream().anyMatch(field -> !"item".equals(field.name())
                            && !("index".equals(field.name()) && "number".equals(field.type())))) {
                        throw new IllegalArgumentException("循环子流程须声明 any 类型 item，可选 number 类型 index");
                    }
                    binding.put("limit", WorkflowCatalog.boundedInt(node.params().get("limit"), 10, 1, 30, "循环上限"));
                }
            }
            default -> { }
        }
        Map<String, Object> constants = new LinkedHashMap<>();
        if (node.params().get("constants") instanceof Map<?, ?> supplied) {
            for (var item : supplied.entrySet()) {
                var port = field(inputs, String.valueOf(item.getKey()));
                if (port == null || "file".equals(port.type()) || !INPUT_TYPES.contains(port.type())
                        || !WorkflowCatalog.accepts(port.type(), item.getValue())) {
                    throw new IllegalArgumentException("无效的常量绑定 " + item.getKey());
                }
                constants.put(port.name(), item.getValue());
            }
        }
        return new NodePlan(inputs, outputs, constants, binding);
    }

    private void bindMcp(String projectId, Node node, Map<String, Object> binding) {
        var connector = capabilities.connector(projectId, node.text("connectorId"));
        if (!connector.approved() || !"mcp".equals(connector.protocol())
                || !node.text("toolName").matches("[a-zA-Z0-9._/-]{1,128}")) {
            throw new IllegalArgumentException("请选择已启用 MCP 连接和服务提供的工具名");
        }
        binding.put("toolId", "mcp");
        binding.put("connectorId", connector.id());
        binding.put("revision", connector.revision());
        binding.put("toolName", node.text("toolName"));
        binding.put("effect", "external");
        binding.put("timeoutSeconds", 40);
    }

    private void bindModel(ModelService.ModelInfo model, Map<String, Object> binding) {
        binding.put("modelId", model.id());
        binding.put("model", model.model());
        binding.put("provider", model.provider());
        binding.put("baseUrl", model.baseUrl());
        if (!model.executionOptions().isEmpty()) binding.put("modelOptions", model.executionOptions());
    }

    public ModelService.ModelInfo model(String modelId) {
        return models.list().stream().filter(item -> item.id().equals(modelId) && item.available())
                .findFirst().orElseThrow(() -> new IllegalArgumentException("请选择可用的模型配置"));
    }

    private static List<Field> declared(Node node, boolean publicInput) {
        List<Field> fields = WorkflowCatalog.fields(node);
        Set<String> names = new HashSet<>();
        if (fields.size() > 24) throw new IllegalArgumentException("节点最多支持 24 个端口");
        for (Field field : fields) {
            if (!identifier(field.name()) || field.type() == null || !names.add(field.name())
                    || !INPUT_TYPES.contains(field.type()) || field.description().length() > 320
                    || field.defaultValue() != null && ("file".equals(field.type())
                    || !WorkflowCatalog.accepts(field.type(), field.defaultValue()))) {
                throw new IllegalArgumentException("端口名称、类型或默认值无效，端口名不能重复");
            }
            if (publicInput && field.name().equals("date_window") && "number".equals(field.type())) {
                WorkflowCatalog.boundedInt(field.defaultValue(), 2, 0, 365, "日期窗口");
            }
        }
        return fields;
    }

    private static String single(List<Node> nodes, Map<String, NodePlan> plans, String type, String label, List<Diagnostic> issues) {
        var matches = nodes.stream().filter(node -> type.equals(node.type()) && plans.containsKey(node.id())).toList();
        if (matches.size() != 1) {
            issues.add(Diagnostic.node(type, matches.size() > 1 ? matches.get(1).id() : null,
                    "工作流须有且仅有一个" + label + "节点"));
        }
        return matches.isEmpty() ? null : matches.get(0).id();
    }

    private static List<List<String>> layers(Map<String, Set<String>> next, Map<String, List<Edge>> inbound) {
        Map<String, Integer> degrees = new LinkedHashMap<>();
        inbound.forEach((id, edges) -> degrees.put(id, (int) edges.stream().map(Edge::source).distinct().count()));
        List<String> ready = degrees.keySet().stream().filter(id -> degrees.get(id) == 0).toList();
        List<List<String>> result = new ArrayList<>();
        while (!ready.isEmpty()) {
            result.add(ready);
            List<String> following = new ArrayList<>();
            for (String id : ready) {
                for (String target : next.get(id)) {
                    if (degrees.computeIfPresent(target, (key, value) -> value - 1) == 0) following.add(target);
                }
            }
            ready = following;
        }
        return result;
    }

    private static Set<String> ancestors(String output, Map<String, List<Edge>> inbound) {
        Set<String> seen = new HashSet<>();
        var queue = new ArrayDeque<String>();
        queue.add(output);
        while (!queue.isEmpty()) {
            String candidate = queue.removeFirst();
            if (seen.add(candidate)) inbound.get(candidate).forEach(edge -> queue.add(edge.source()));
        }
        return seen;
    }

    public static Field field(List<Field> fields, String name) {
        return fields.stream().filter(port -> port.name().equals(name)).findFirst().orElse(null);
    }

    static boolean identifier(String value) {
        return value != null && value.matches("[0-9A-Za-z_][0-9A-Za-z_.-]{0,79}");
    }

    @FunctionalInterface
    public interface VersionLookup { Compiled version(String id, int version); }

    public record Diagnostic(String code, String nodeId, String edgeId, String message) {
        static Diagnostic node(String code, String id, String message) { return new Diagnostic(code, id, null, message); }
        static Diagnostic edge(String code, Edge edge, String message) { return new Diagnostic(code, edge.target(), edge.id(), message); }
    }

    public record NodePlan(List<Field> inputs, List<Field> outputs, Map<String, Object> constants, Map<String, Object> binding) {}
    public record Check(List<Diagnostic> diagnostics, Map<String, Object> inputSchema, Map<String, NodePlan> ports, Compiled compiled) {
        public boolean valid() { return compiled != null; }
    }

    public record Compiled(WorkflowDefinition definition, Map<String, NodePlan> nodes, Map<String, List<Edge>> inbound,
                           List<List<String>> layers, String inputId, String outputId) {
        public List<Field> inputFields() { return nodes.get(inputId).outputs(); }
        public List<Field> outputFields() { return nodes.get(outputId).outputs(); }
    }
}
