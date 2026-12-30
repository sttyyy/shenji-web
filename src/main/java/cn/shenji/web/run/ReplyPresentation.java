package cn.shenji.web.run;

import java.util.List;
import java.util.Map;

final class ReplyPresentation {
    private static final Map<String, String> FORMATS = Map.of(
            "text", "文字使用精简标题和段落，说明结论、依据和所缺资料。",
            "table", "表格使用独立的 GFM Markdown 表格，使用表头和有效分隔行。",
            "json", "JSON 使用标记为 json 的独立围栏代码块，块内只包含有效的 JSON 对象或数组。",
            "html", "HTML 使用标记为 html 的独立围栏代码块，使用语义化标题、段落、列表、表格。纯静态 HTML，不嵌入资源、脚本、事件或样式。",
            "checklist", "复选框使用独立的 GFM 任务清单，每个可复核动作一行，以 '- [ ] ' 开头。只有证据已经确认的项可以使用 '- [x] '。",
            "code", "代码用独立的 python 或 javascript 围栏，须在无网络、无项目文件的沙箱可执行；用 print 或 console.log 输出核算结果。必要的演示输入须明确标注为示例。");

    static List<String> normalize(Object value) {
        if (!(value instanceof List<?> items) || items.size() > FORMATS.size()
                || items.stream().anyMatch(item -> !(item instanceof String label) || !FORMATS.containsKey(label))) {
            throw new IllegalArgumentException("回复形式需要由支持的选项组成");
        }
        return items.stream().map(String.class::cast).distinct().toList();
    }

    static void instruct(Object value, StringBuilder instructions) {
        if (!(value instanceof List<?> items) || items.isEmpty()) {
            instructions.append("\n按任务选择最简洁的呈现形式。普通问答直接回答，数据对比可用表格，需要逐项执行时用清单。仅在确有必要时组合，避免重复。用户明确指定格式时优先遵循。");
            return;
        }
        List<String> formats = items.stream().filter(item -> item instanceof String label && FORMATS.containsKey(label))
                .map(String.class::cast).distinct().toList();
        if (formats.isEmpty()) return;
        instructions.append("\n\n本轮用户选择了回复形式。将所选形式按任务需要组合，不重复结论，不编造证据或核查结果。")
                .append("各区块之间留空行，不要用总围栏包住整篇回复。\n");
        formats.forEach(format -> instructions.append("- ").append(FORMATS.get(format)).append('\n'));
    }
}
