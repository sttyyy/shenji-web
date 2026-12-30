package cn.shenji.web.toolbox;

import java.util.List;
import java.util.Map;

public final class SpecialistCatalog {
    private static final List<String> TABLE = List.of(".xlsx", ".xls", ".csv");
    private static final List<String> TEXT = List.of(".docx", ".txt", ".md", ".pdf", ".csv");
    private static final Map<String, String> LANGUAGE = Map.of("zh", "中文", "en", "英文");
    private static final List<Tool> TOOLS = List.of(
            tool("ledger-view", "财务账套查看", "表格与财务", "汇总借贷发生额、验证断号并按可复算口径抽样。",
                    TABLE, 1, 4, "java", List.of("ledger.csv"), List.of(
                            text("account", "科目筛选", "", 100), text("period", "期间（YYYY-MM）", "", 7),
                            choice("sampling", "抽样方式", "random", Map.of("random", "随机", "stratified", "分层", "pps", "按金额规模")),
                            number("sampleSize", "样本量", 5, 1, 100), number("seed", "抽样种子", 2026, 0, 2147483647))),
            tool("expense-review", "财务报销审核", "表格与财务", "核对报销明细、发票附件、金额与重复报销线索。",
                    List.of(".xlsx", ".xls", ".csv", ".pdf", ".png", ".jpg", ".jpeg"), 1, 6, "java", List.of("expense.csv"),
                    List.of(text("amountLimit", "单笔复核金额（元，选填）", "", 25))),
            tool("table-merge", "智能表格合并", "表格与财务", "按字段映射合并工作表，保留来源列和原始行。",
                    TABLE, 1, 6, "java", List.of("merge-a.csv", "merge-b.csv"), List.of(
                            text("sheet", "工作表名称（留空读取所有）", "", 120), number("headerRow", "表头所在行", 1, 1, 50),
                            area("mapping", "字段映射（每行 原列名=目标列名）", "收款单位=单位", 2000),
                            text("filter", "筛选（原列名或目标列名=包含文字）", "", 500))),
            tool("fuzzy-match", "表格模糊匹配", "表格与财务", "比较两个表的键值，保留同分候选与未匹配原因。",
                    TABLE, 2, 2, "java", List.of("merge-a.csv", "match.csv"), List.of(
                            text("leftKey", "左表匹配列", "单位", 120), text("rightKey", "右表匹配列", "客户名称", 120),
                            choice("method", "匹配规则", "fuzzy", Map.of("exact", "精确", "fuzzy", "模糊", "contains", "包含")),
                            choice("assignment", "匹配分配", "global", Map.of("greedy", "按最高分依次分配", "global", "全局总分最大")),
                            number("threshold", "最低相似分", 75, 1, 100))),
            tool("ocr", "OCR 文档识别", "文档与音频", "识别扫描件，保留页码、文字框和置信度。",
                    List.of(".pdf", ".png", ".jpg", ".jpeg", ".bmp", ".tif", ".tiff"), 1, 6, "worker",
                    List.of("ocr.png"), List.of(choice("language", "识别语言", "zh", LANGUAGE))),
            tool("transcribe", "批量语音转写", "文档与音频", "离线转写中英文音频，按时间段标注复核位置。",
                    List.of(".wav", ".mp3", ".m4a", ".ogg", ".flac", ".aac"), 1, 4, "worker",
                    List.of("speech.wav"), List.of(choice("language", "转写语言", "en", LANGUAGE))),
            tool("doc-convert", "DOC/WPS 转 DOCX", "文档与音频", "转换可读取的旧文档格式，交付同批次 DOCX。",
                    List.of(".doc", ".wps"), 1, 4, "worker", List.of("legacy.doc"), List.of()),
            tool("text-extract", "文本智能抽取", "文档与音频", "按模板定位字段及原文，供人工检查缺项。",
                    TEXT, 1, 6, "java", List.of("minutes.txt"), List.of(
                            area("fields", "字段模板（每行 字段名=源文标签）", "会议名称=会议名称\n金额=金额\n责任单位=责任单位", 1800),
                            text("modelId", "语义抽取模型（选填）", "", 64))),
            tool("redact", "文档脱敏与还原", "文档与音频", "输出去除隐藏内容的纯文本和项目内加密还原映射。",
                    List.of(".docx", ".txt", ".md", ".pdf", ".csv", ".json"), 1, 2, "java",
                    List.of("redact.txt"), List.of(
                            choice("action", "操作", "mask", Map.of("mask", "脱敏", "restore", "还原（双资料审批）")),
                            area("words", "项目专用敏感词（每行一个）", "虚构项目甲", 1800))),
            tool("image-match", "图像相似度", "图像核查", "按感知差异筛出相似图片，供逐张核对。",
                    List.of(".png", ".jpg", ".jpeg", ".bmp", ".gif"), 2, 8, "java",
                    List.of("image-a.png", "image-b.jpg", "image-c.png"), List.of(number("threshold", "最低相似分", 85, 1, 100))),
            tool("photo-review", "照片篡改辅助检测", "图像核查", "提取压缩、元数据与局部差异提示，定位可复核区域。",
                    List.of(".png", ".jpg", ".jpeg", ".bmp"), 1, 3, "java", List.of("image-b.jpg"),
                    List.of(number("minResidual", "最低亮度残差", 2, 1, 50))),
            tool("drawing", "DXF 图纸审计", "图纸与空间", "按图层核对长度、面积、块缩放与图面标注。",
                    List.of(".dxf"), 1, 1, "worker", List.of("drawing.dxf"), List.of(
                            choice("drawingUnit", "换算单位", "auto", Map.of("auto", "读取图纸", "mm", "毫米", "cm", "厘米", "m", "米")),
                            text("layer", "图层（留空全部）", "", 150), text("keyword", "标注关键词", "", 150))),
            tool("gis", "GIS 空间分析", "图纸与空间", "对 GeoJSON 计算面积、交叠和缓冲，列出无效要素。",
                    List.of(".geojson", ".json"), 1, 2, "worker", List.of("parcels.geojson", "boundary.geojson"), List.of(
                            text("crs", "主图层坐标系", "EPSG:4326", 16), text("overlayCrs", "叠加层坐标系（留空同主图层）", "", 16),
                            number("bufferMeters", "缓冲距离（m）", 0, 0, 10000))),
            tool("web-read", "网页正文取证", "补充取证", "从已配置的公开站点取正文、来源 URL 和页面摘要指纹。",
                    List.of(), 0, 0, "network", List.of(),
                    List.of(text("url", "公开网页 URL", "https://www.audit.gov.cn/", 2000))));
    private static final java.util.regex.Pattern TOOL_IDS = java.util.regex.Pattern.compile("(?<![a-z0-9_-])(?:"
            + java.util.stream.Stream.concat(java.util.stream.Stream.of("specialist_toolbox"), TOOLS.stream().map(Tool::id))
                    .map(java.util.regex.Pattern::quote).collect(java.util.stream.Collectors.joining("|"))
            + ")(?![a-z0-9_-])");

    private SpecialistCatalog() {}
    public static List<Tool> tools() { return TOOLS; }
    public static Tool find(String id) { return TOOLS.stream().filter(t -> t.id().equals(id)).findFirst().orElse(null); }
    public static boolean mentionedIn(String prompt) {
        String text = prompt.toLowerCase(java.util.Locale.ROOT);
        return TOOL_IDS.matcher(text).find() || TOOLS.stream()
                .anyMatch(tool -> text.contains(tool.name().toLowerCase(java.util.Locale.ROOT)));
    }

    private static Tool tool(String id, String name, String group, String description, List<String> extensions,
            int minFiles, int maxFiles, String engine, List<String> samples, List<Parameter> parameters) {
        return new Tool(id, name, group, description, extensions, minFiles, maxFiles, engine, samples, parameters);
    }

    private static Parameter text(String id, String label, String fallback, int max) {
        return new Parameter(id, label, "text", fallback, null, max, Map.of());
    }
    private static Parameter area(String id, String label, String fallback, int max) {
        return new Parameter(id, label, "textarea", fallback, null, max, Map.of());
    }
    private static Parameter number(String id, String label, int fallback, int min, int max) {
        return new Parameter(id, label, "number", fallback, min, max, Map.of());
    }
    private static Parameter choice(String id, String label, String fallback, Map<String, String> options) {
        return new Parameter(id, label, "choice", fallback, null, null, options);
    }

    public record Tool(String id, String name, String group, String description, List<String> extensions,
                       int minFiles, int maxFiles, String engine, List<String> samples, List<Parameter> parameters) {
        public String version() { return id + "@1"; }
        public boolean needsApproval(Map<String, Object> options) {
            return "network".equals(engine) || id.equals("redact") && "restore".equals(options.get("action"))
                    || id.equals("text-extract") && options.get("modelId") instanceof String model && !model.isBlank();
        }
    }

    public record Parameter(String id, String label, String type, Object defaultValue, Integer min, Integer max,
                            Map<String, String> choices) {}
}
