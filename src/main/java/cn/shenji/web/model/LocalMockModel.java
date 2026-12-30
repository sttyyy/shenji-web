package cn.shenji.web.model;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import tools.jackson.databind.json.JsonMapper;

@Component
class LocalMockModel implements ChatModel {
    static final String ROUTING = "从以下审计工具中选择一项：reconcile、cost、anomaly。无法判定时请澄清。";
    private static final JsonMapper JSON = new JsonMapper();
    private static final Pattern RECONCILE = Pattern.compile("银行流水|交易流水|序时账|对账单|对账|银企核对|银行.*账.*核");
    private static final Pattern COST = Pattern.compile("造价|量价|清单.{0,16}结算|结算.{0,16}清单|工程.*价差");
    private static final Pattern ANOMALY = Pattern.compile("疑点|重复.{0,3}(凭证|报销|记账)|凭证查重");
    private static final Pattern FOLLOW_UP = Pattern.compile("继续|沿用|上一轮|上次|重新|再[跑核查算做出]|调整|改为|改成|补充|复跑|改用");
    private static final Pattern DATE_WINDOW = Pattern.compile("(?:日期窗口|窗口|日期容差)(?:\\s*(?:改|设)?(?:为|成|是|[:：]))?\\s*([+-]?\\d{1,10})(?!\\d)(?:\\s*[天日])?|(?:前后|相差)\\s*([+-]?\\d{1,10})\\s*[天日]");

    @Override
    public ChatResponse call(Prompt prompt) {
        String text = prompt.getUserMessage().getText();
        String context = prompt.getSystemMessages().stream().map(message -> message.getText())
                .filter(message -> message.startsWith(ROUTING)).findFirst().orElse(null);
        AssistantMessage answer = context == null ? new AssistantMessage(reply(text)) : plan(text, context);
        return new ChatResponse(List.of(new Generation(answer)));
    }

    @Override
    public Flux<ChatResponse> stream(Prompt prompt) {
        return Flux.just(call(prompt));
    }

    private String reply(String text) {
        if ("__health_check__".equals(text)) {
            return "本地模拟模型可用";
        }
        return "当前使用本地模拟模型。请选择银行流水核对、工程量价差复核或凭证疑点核查，并提交所需材料。"
                + "核查结论由规则和原始材料计算。";
    }

    private AssistantMessage plan(String text, String context) {
        String[] instructions = context.split("\n", 4);
        String prior = instructions[1];
        String applicableSkill = instructions[2];
        if (!applicableSkill.isBlank()) {
            return select(applicableSkill, text);
        }
        boolean bank = RECONCILE.matcher(text).find();
        boolean cost = COST.matcher(text).find();
        boolean anomaly = ANOMALY.matcher(text).find();
        int matched = (bank ? 1 : 0) + (cost ? 1 : 0) + (anomaly ? 1 : 0);
        if (matched > 1) {
            return new AssistantMessage("这条要求包含多种核查。请先指定本次要做的事项，其他事项可另开任务。");
        }
        String kind = bank ? "reconcile" : cost ? "cost" : anomaly ? "anomaly" : "";
        if (kind.isEmpty() && FOLLOW_UP.matcher(text).find()) {
            kind = prior;
        }
        return select(kind, text);
    }

    private AssistantMessage select(String kind, String text) {
        return switch (kind) {
            case "reconcile" -> tool(kind, "识别为银行流水核对，先确定流水、凭证和日期范围。", bankInputs(text));
            case "cost" -> tool(kind, "识别为工程量价差复核，按清单和结算四项数值计算。", costInputs(text));
            case "anomaly" -> tool(kind, "识别为凭证重复疑点核查，先确定凭证明细。", Map.of());
            default -> new AssistantMessage("请说明要核查什么，例如核对银行流水和记账凭证、复核工程量价差，或检查重复凭证。");
        };
    }

    private AssistantMessage tool(String name, String reason, Map<String, Object> arguments) {
        return AssistantMessage.builder().content(reason).toolCalls(List.of(new AssistantMessage.ToolCall(
                "select-" + name, "function", name, JSON.writeValueAsString(arguments)))).build();
    }

    private Map<String, Object> bankInputs(String text) {
        var matcher = DATE_WINDOW.matcher(text);
        if (matcher.find()) {
            return Map.of("dateWindow", matcher.group(1) == null ? matcher.group(2) : matcher.group(1));
        }
        return Map.of();
    }

    private Map<String, Object> costInputs(String text) {
        Map<String, Object> values = new LinkedHashMap<>();
        readDecimal(text, "清单工程量", "bidQuantity", values);
        readDecimal(text, "清单单价", "bidPrice", values);
        readDecimal(text, "结算工程量", "settlementQuantity", values);
        readDecimal(text, "结算单价", "settlementPrice", values);
        return values;
    }

    private void readDecimal(String text, String label, String key, Map<String, Object> values) {
        var matcher = Pattern.compile(label + "\\s*(?:[:：=]|为|是|改为)?\\s*"
                + "([+-]?(?:\\d{1,3}(?:[,，]\\d{3})+|\\d{1,16})(?:[.．]\\d{1,8})?)(?![\\d.．]|[,，]\\d)")
                .matcher(text);
        if (matcher.find()) {
            values.put(key, matcher.group(1).replace(",", "").replace("，", "").replace('．', '.'));
        }
    }
}
