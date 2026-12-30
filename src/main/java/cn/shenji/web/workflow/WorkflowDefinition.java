package cn.shenji.web.workflow;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.json.JsonMapper;

public record WorkflowDefinition(String name, String description, List<Node> nodes, List<Edge> edges, Viewport viewport) {
    static final JsonMapper JSON = new JsonMapper();
    public static final List<String> INPUT_TYPES = List.of("text", "number", "boolean", "file", "object", "array", "any");

    public WorkflowDefinition {
        name = name == null ? "" : name.strip();
        description = description == null ? "" : description.strip();
        nodes = nodes == null ? List.of() : List.copyOf(nodes);
        edges = edges == null ? List.of() : List.copyOf(edges);
        viewport = viewport == null ? new Viewport(0, 0, 0.85) : viewport;
    }

    public record Node(String id, String type, String label, double x, double y, Map<String, Object> params,
                       boolean approval) {
        public Node {
            label = label == null ? "" : label.strip();
            params = params == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(params));
        }

        public String text(String key) {
            return params.get(key) instanceof String value ? value.strip() : "";
        }

        public String title() {
            return label.isEmpty() ? type : label;
        }
    }

    public record Edge(String id, String source, String sourcePort, String target, String targetPort) {}
    public record Viewport(double x, double y, double zoom) {}

    public record Field(String name, String type, boolean required, String description, Object defaultValue) {
        public Field(String name, String type, boolean required) {
            this(name, type, required, "", null);
        }

        public Field {
            description = description == null ? "" : description.strip();
        }

        public String label() {
            return description.isEmpty() ? name : description;
        }
    }
}
