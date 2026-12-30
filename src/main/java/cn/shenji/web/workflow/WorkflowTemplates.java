package cn.shenji.web.workflow;

import static cn.shenji.web.workflow.WorkflowDefinition.*;

import java.util.List;
import java.util.Map;

final class WorkflowTemplates {
    static final String BANK_NAME = "银行流水对账";
    static final String BANK_DESCRIPTION = "核对银行流水与记账凭证。按业务编号和自然日窗口筛选候选，生成三类 Excel 底稿，保留双侧源表和原始行号。";
    static final List<Field> BANK_FIELDS = List.of(
            new Field("bank_file", "file", true, "银行流水文件", null),
            new Field("voucher_file", "file", true, "记账凭证或序时账", null),
            new Field("date_window", "number", false, "日期窗口（自然日，含边界）", 2));

    private WorkflowTemplates() {}

    static WorkflowDefinition create(String template, String name, String description) {
        return switch (template == null ? "" : template) {
            case "bank" -> bank(use(name, BANK_NAME), use(description, BANK_DESCRIPTION));
            case "drawing", "gis" -> specialist(template, name, description);
            case "question", "topic" -> question(use(name, template.equals("question") ? "审计问答" : "主题分析"),
                    description == null ? "" : description, template.equals("topic"));
            case "", "blank" -> new WorkflowDefinition(use(name, "新建工作流"), description, List.of(
                    node("input", "workflow_input", "工作流输入", 40, 150, Map.of("fields", List.of())),
                    node("output", "workflow_output", "工作流输出", 405, 150, Map.of("fields", List.of()))),
                    List.of(), null);
            default -> throw new IllegalArgumentException("未知工作流模板");
        };
    }

    private static WorkflowDefinition bank(String name, String description) {
        return new WorkflowDefinition(name, description, List.of(
                node("input", "workflow_input", "工作流输入", 25, 188, Map.of("fields", BANK_FIELDS)),
                node("aggregate", "variable_aggregator", "变量聚合", 298, 188, Map.of("fields", BANK_FIELDS)),
                node("validate", "bank_validate", "字段校验", 571, 188, Map.of()),
                node("candidates", "bank_candidates", "候选匹配", 844, 188, Map.of()),
                node("branch", "bank_classify", "对账归类", 1117, 188, Map.of()),
                node("export", "audit_export", "生成对账底稿", 1390, 188, Map.of()),
                node("output", "workflow_output", "工作流输出", 1663, 188,
                        Map.of("fields", List.of(new Field("value", "object", true))))), List.of(
                edge("e1", "input", "bank_file", "aggregate", "bank_file"),
                edge("e2", "input", "voucher_file", "aggregate", "voucher_file"),
                edge("e3", "input", "date_window", "aggregate", "date_window"),
                edge("e4", "aggregate", "dict", "validate", "input"),
                edge("e5", "validate", "result", "candidates", "input"),
                edge("e6", "candidates", "result", "branch", "input"),
                edge("e7", "branch", "result", "export", "input"),
                edge("e8", "export", "result", "output", "value")), new Viewport(24, 38, 0.48));
    }

    private static WorkflowDefinition question(String name, String description, boolean topic) {
        Field question = new Field("question", "text", true, topic ? "审计主题或复核事项" : "需要核查的问题", null);
        String instructions = topic
                ? "围绕下列事项拟定审计核查方案。列出目标、范围、需调取材料、核验步骤、证据位置和补证安排。"
                : "梳理下列审计问题。先明确适用期间与口径，再列核验程序、需要的资料和待确认项。";
        if (!description.isBlank()) instructions += "\n项目背景：" + description;
        return new WorkflowDefinition(name, description, List.of(
                node("input", "workflow_input", "工作流输入", 32, 120, Map.of("fields", List.of(question))),
                node("prompt", "prompt_template", "编排核查要求", 301, 120, Map.of("fields", List.of(question),
                        "template", instructions + "\n核查事项：{{question}}")),
                node("llm", "llm", "审计辅助分析", 570, 120, Map.of("modelId", "local-mock")),
                node("output", "workflow_output", "工作流输出", 839, 120,
                        Map.of("fields", List.of(new Field("answer", "text", true))))), List.of(
                edge("e1", "input", "question", "prompt", "question"),
                edge("e2", "prompt", "text", "llm", "prompt"),
                edge("e3", "llm", "text", "output", "answer")), null);
    }

    private static WorkflowDefinition specialist(String tool, String name, String description) {
        boolean gis = tool.equals("gis");
        String title = gis ? "GIS 地块核查" : "DXF 图纸量核查";
        var fields = new java.util.ArrayList<Field>();
        var edges = new java.util.ArrayList<Edge>();
        fields.add(new Field("primary_file", "file", true, gis ? "主图层 GeoJSON" : "DXF 源图纸", null));
        edges.add(edge("source", "input", "primary_file", "specialist", "file_1"));
        if (gis) {
            fields.add(new Field("overlay_file", "file", false, "可选叠加层 GeoJSON", null));
            edges.add(edge("overlay", "input", "overlay_file", "specialist", "file_2"));
        }
        fields.add(new Field("options", "object", false, gis ? "坐标系和缓冲参数 JSON" : "图层、单位和标注参数 JSON",
                gis ? Map.of("crs", "EPSG:4326", "bufferMeters", 0) : Map.of("drawingUnit", "auto")));
        edges.add(edge("options", "input", "options", "specialist", "parameters"));
        edges.add(edge("report", "specialist", "result", "export", "input"));
        edges.add(edge("output", "export", "result", "output", "result"));
        return new WorkflowDefinition(use(name, title), use(description, gis ? "复算面积与授权范围的边界关系，并保留要素定位。"
                : "复核图层、块缩放与实体算量，交付含证据索引的 Excel 底稿。"), List.of(
                node("input", "workflow_input", "冻结资料及核查参数", 25, 160, Map.of("fields", fields)),
                node("specialist", "tool", title, 315, 160, Map.of("toolId", tool)),
                node("export", "audit_export", "生成核查底稿", 605, 160, Map.of()),
                node("output", "workflow_output", "工作流输出", 895, 160,
                        Map.of("fields", List.of(new Field("result", "object", true))))), edges, null);
    }

    private static Node node(String id, String type, String title, int x, int y, Map<String, Object> params) {
        return new Node(id, type, title, x, y, params, false);
    }

    private static Edge edge(String id, String source, String from, String target, String to) {
        return new Edge(id, source, from, target, to);
    }

    private static String use(String value, String fallback) { return value == null || value.isBlank() ? fallback : value; }
}
