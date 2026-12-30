package cn.shenji.web.workflow;

import static cn.shenji.web.workflow.WorkflowDefinition.*;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

@Component
class WorkflowImport {
    private static final Map<String, String> SCRIPT_DIGESTS = Map.of(
            "764cdcb8d0b7e30ca4a04599d65ef1277a55aae14b1df77d226a182ec01c2162", "bank_validate",
            "235e1c86ddcb77e425c6ed4091550bc418facea0d5940fb1d40ef466de9616dd", "bank_candidates",
            "58dfab24faf0e38dcb22e875b50e8782ff3dd1a7bd68e3fae01b773edafc8b73", "bank_classify",
            "349974a8e64f6023baa71b3f288a0e758eb41a3fe7610304457146e927c7ddbc", "audit_export");
    private final WorkflowCatalog catalog;

    WorkflowImport(WorkflowCatalog catalog) { this.catalog = catalog; }

    Converted parse(byte[] bytes) {
        if (bytes == null || bytes.length == 0 || bytes.length > 1024 * 1024) {
            throw new IllegalArgumentException("工作流 JSON 文件大小应在 1 MiB 以内");
        }
        try {
            JsonNode root = JSON.readTree(bytes);
            if ("shenji.workflow".equals(root.path("format").asString()) && root.path("schemaVersion").asInt() == 1) {
                return new Converted(JSON.treeToValue(root.required("definition"), WorkflowDefinition.class),
                        digest(bytes), List.of(), "shenji-v1");
            }
            JsonNode data = root.path("data");
            if (data.path("schema_version").asInt() != 1 || !data.path("nodes").isArray() || !data.path("edges").isArray()) {
                throw new IllegalArgumentException("请选择 schema_version 为 1 的工作流文件");
            }
            return legacy(root, data, digest(bytes));
        } catch (tools.jackson.core.JacksonException failure) {
            throw new IllegalArgumentException("工作流文件格式无效，请检查 JSON 或节点参数");
        }
    }

    private Converted legacy(JsonNode root, JsonNode data, String hash) {
        List<Node> nodes = new ArrayList<>();
        List<Edge> edges = new ArrayList<>();
        List<Mapping> changes = new ArrayList<>();
        for (JsonNode node : data.path("nodes")) {
            JsonNode body = node.path("data");
            JsonNode params = body.path("params");
            String id = node.path("id").asString("");
            String original = body.path("node_type").asString(node.path("type").asString("unknown"));
            String type = original;
            Map<String, Object> settings = Map.of();
            if ("python_script".equals(original)) {
                String code = params.path("code").asString("").replace("\r\n", "\n");
                String binding = SCRIPT_DIGESTS.get(digest(code.getBytes(StandardCharsets.UTF_8)));
                if (binding == null) {
                    changes.add(new Mapping(id, original, original, "脚本正文已封存，需绑定隔离执行能力"));
                } else {
                    type = binding;
                    changes.add(new Mapping(id, original, type, "已核验脚本摘要并绑定 Java 规则"));
                }
            }
            settings = switch (type) {
                case "workflow_input" -> Map.of("fields", inputFields(params.path("parameters")));
                case "workflow_output" -> Map.of("fields", List.of(new Field("value", "any", true)));
                case "variable_aggregator" -> Map.of("fields", variableFields(params.path("variables"), true));
                case "prompt_template" -> Map.of("fields", variableFields(params.path("variables"), true),
                        "template", params.path("template").asString(""));
                case "condition" -> Map.of("operator", "truthy");
                case "note" -> Map.of("text", body.path("note").asString(params.path("text").asString("")));
                default -> settings;
            };
            if (params.isObject() && settings.isEmpty() && params.size() > 0 && !original.equals("python_script")) {
                changes.add(new Mapping(id, original, type, "原设置已封存，连接及凭据字段需在草稿重新绑定"));
            }
            var spec = catalog.type(type);
            String fallback = spec != null ? spec.name() : type;
            JsonNode position = node.path("position");
            nodes.add(new Node(id, type, body.path("display_name").asString(fallback),
                    position.path("x").asDouble(0), position.path("y").asDouble(0), settings, false));
        }
        for (JsonNode edge : data.path("edges")) {
            edges.add(new Edge(edge.path("id").asString(""), edge.path("source").asString(""),
                    port(edge, "source"), edge.path("target").asString(""), port(edge, "target")));
        }
        JsonNode view = data.path("viewport");
        var definition = new WorkflowDefinition(root.path("name").asString("导入的工作流"),
                root.path("description").asString(""), nodes, edges,
                new Viewport(view.path("x").asDouble(0), view.path("y").asDouble(0), view.path("zoom").asDouble(0.8)));
        return new Converted(definition, hash, List.copyOf(changes), "legacy-v1");
    }

    private static String port(JsonNode edge, String side) {
        JsonNode port = edge.path(side + "_handle");
        return port.isObject() ? port.path("name").asString("") : port.asString("");
    }

    private static List<Field> inputFields(JsonNode encoded) {
        List<Field> fields = new ArrayList<>();
        for (JsonNode field : array(encoded)) {
            JsonNode value = field.path("default");
            fields.add(new Field(field.path("name").asString(""), type(field.path("type").asString("any")),
                    field.path("required").asBoolean(false), field.path("description").asString(""),
                    value.isNull() || value.isMissingNode() ? null : JSON.convertValue(value, Object.class)));
        }
        return fields;
    }

    private static List<Field> variableFields(JsonNode encoded, boolean required) {
        List<Field> fields = new ArrayList<>();
        for (JsonNode field : array(encoded)) {
            fields.add(new Field(field.isTextual() ? field.asString() : field.path("name").asString(""),
                    field.isTextual() ? "any" : type(field.path("type").asString("any")), required));
        }
        return fields;
    }

    private static JsonNode array(JsonNode node) { return node.isTextual() ? JSON.readTree(node.asString()) : node; }

    private static String type(String type) {
        return switch (type) {
            case "str", "string" -> "text";
            case "int", "float" -> "number";
            case "bool" -> "boolean";
            case "dict" -> "object";
            case "list" -> "array";
            default -> type;
        };
    }

    static String digest(byte[] value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value));
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException(failure);
        }
    }

    record Mapping(String nodeId, String originalType, String type, String message) {}
    record Converted(WorkflowDefinition definition, String sha256, List<Mapping> mappings, String format) {}
}
