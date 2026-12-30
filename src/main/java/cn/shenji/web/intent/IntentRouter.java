package cn.shenji.web.intent;

import java.text.Normalizer;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

@Component
public class IntentRouter {
    private static final int INPUT_LIMIT = 2_000;
    private static final Set<String> COMMANDS = Set.of("/compact", "/clear");
    private static final Set<String> AUDIT_SCENARIOS = Set.of(
            "银行流水核对", "银行流水核对和分析", "工程造价审计", "数据疑点核查", "财务报表分析", "会议纪要分析");
    private static final Set<String> REVIEW_REQUESTS = Set.of("帮我看一下", "帮我看看", "请帮我看一下");
    private static final Pattern CONCEPT = Pattern.compile(
            "^(?:请\\s*|麻烦\\s*)?(?:什么是|何谓|解释|介绍一下|请教|如何|怎样|怎么|讲讲|"
            + "what (?:is|are|does)|how (?:do|does|can|to)|explain|define|describe|compare the concepts)"
            + "|(?:是什么|怎么做|有什么区别|有哪些步骤)[?？。]?$"
            + "|的(?:原理|定义|概念|含义|流程|方法)[?？。]?$");
    private static final Pattern AUDIT_DOMAIN = Pattern.compile(
            "审计|对账|银行流水|记账凭证|凭证|总账|辅助账|科目余额|财务报表|工程造价|工程量|量价|清单|"
            + "结算|合同|预算|发票|报销|疑点|会议纪要|上传的(?:文件|附件|资料|材料)"
            + "|\\b(?:audit|transactions?|bank statements?|vouchers?|ledger|financial statements?|invoices?|"
            + "bills?|project costs?|quantity takeoffs?|meeting minutes)\\b");
    private static final Pattern AUDIT_ACTION = Pattern.compile(
            "核对|核验|核查|复核|审查|审核|稽核|抽样|对账|匹配|查重|计算差额|查找异常|找出异常"
            + "|^(?:请(?:你|帮我)?|帮我)?\\s*分析|分析(?:一下|这|以下|上传的|我提供的)"
            + "|生成.{0,8}(?:审计报告|审计底稿)"
            + "|\\b(?:reconcile|verify|check|review|audit this|audit the|screen|analyse|analyze|deduplicate|"
            + "flag anomalies|find discrepancies)\\b");
    private static final Pattern NO_WEB = Pattern.compile(
            "不(?:要|用|必|得|需要)?联网|别联网|禁止联网|不要上网|不(?:要|必)搜索(?:网页|互联网)|仅(?:用|查|依据)(?:本地|知识库)"
            + "|\\b(?:do not|don't|never) (?:browse|go online|search the web)\\b|\\boffline only\\b");
    private static final Pattern WEB_REQUEST = Pattern.compile(
            "(?:联网|上网|网上|网络|互联网|官网).{0,8}(?:查|搜|找|检索|核实)"
            + "|(?:查|搜|找|检索|核实).{0,8}(?:网页|网站|官网|互联网|公开来源)"
            + "|\\b(?:browse|search|check|look up|find) (?:the web|online|the official website|on the web)\\b"
            + "|\\b(?:search online|web search|browse online|search the internet)\\b");
    private static final Pattern LOCAL_REFERENCE = Pattern.compile(
            "(?:根据|基于|参照|只看|仅查|引用|查找|检索).{0,10}(?:知识库|附件|本地文件|工作区|所给资料|上传|我提供)"
            + "|\\b(?:from|using|based on|according to) (?:the )?(?:uploaded|attached|provided|local) "
            + "(?:file|document|data|notes|policy)\\b");
    private static final Pattern WEATHER_TOPIC = Pattern.compile(
            "天气|气温|降温|下(?:不下)?雨|降雨|要下雪|降雪|台风|空气质量|需要带伞|要带伞"
            + "|\\b(?:weather|temperature|forecast|rain|snow|typhoon|air quality)\\b");
    private static final Pattern WEATHER_CONCEPT = Pattern.compile(
            "天气.{0,6}(?:原理|概念|定义)|天气预报.{0,8}(?:原理|准确率|训练|怎么做|如何做)"
            + "|(?:原理|解释|什么是|如何制作|如何预测|如何看).{0,10}(?:天气|气温|台风|空气质量)"
            + "|\\b(?:how (?:does|do|is) .{0,30}(?:weather|forecast)|how to (?:predict|forecast) weather|"
            + "why does it (?:rain|snow))\\b"
            + "|\\b(?:define|what is) (?:a )?(?:weather forecast|rain|temperature|snow|typhoon)[?. ]*$");
    private static final String ASK_PREFIX =
            "^(?:(?:请(?:你)?|帮我|麻烦(?:你)?|能否)\\s*)?(?:联网\\s*)?(?:(?:查询|查看|查一下|查查|查|搜索|看看|看一下)\\s*)?";
    private static final String WEATHER_TIME = "(?:今天|今日|明天|后天|今晚|明晚|现在|当前|本周)";
    private static final String PLACE = "([\\p{IsHan}]{2,7}?(?:市|区|县|省)|[\\p{IsHan}]{2,3}?)";
    private static final String WEATHER_REQUEST_TOPIC = "(?:的)?(?:天气|气温|降雨|下(?:不下)?雨|空气质量)";
    private static final Pattern PLACE_FIRST = Pattern.compile(
            ASK_PREFIX + PLACE + "\\s*(?:的)?" + WEATHER_TIME + "?\\s*" + WEATHER_REQUEST_TOPIC);
    private static final Pattern TIME_FIRST = Pattern.compile(
            ASK_PREFIX + WEATHER_TIME + "\\s*(?:的)?" + PLACE + "\\s*" + WEATHER_REQUEST_TOPIC);
    private static final Pattern AMBIGUOUS_PLACE = Pattern.compile(
            "^(?:今|明|后天|本周|未来|附近|当地|本地|这里|那里|各地|哪个|怎么|哪里|是否|我|你|查|看|请)"
            + "|.+(?:和|及|跟|与).+");
    private static final Pattern WEB_CONCEPT = Pattern.compile(
            "(?:网络搜索|联网检索|网页搜索).{0,14}(?:原理|概念|定义|是什么意思)"
            + "|^(?:如何|怎样|怎么)(?:使用.{0,6})?(?:联网|上网|网上)(?:查询|搜索|查资料)");
    private static final String RECENCY = "最新|今天|今日|明天|昨天|近日|最近|当前|目前|实时|现在|本周|"
            + "\\b(?:latest|current|today|tomorrow|yesterday|recent|live|right now|this week)\\b";
    private static final String PUBLIC_FACT = "新闻|股价|汇率|金价|油价|公开公告|官方公告|票价|比赛(?:比分|结果)|"
            + "政策(?:规定|变化|更新)?|(?:软件|系统|模型|deepseek|spring ai|python).{0,10}(?:版本|发布|更新)|央行利率"
            + "|\\b(?:news|stock price|exchange rate|public announcement|latest release|match score|interest rate|"
            + "software version|release date|regulations?)\\b";
    private static final Pattern CURRENT_PUBLIC = Pattern.compile(
            "(?:" + RECENCY + ").{0,18}(?:" + PUBLIC_FACT + ")|(?:" + PUBLIC_FACT + ").{0,18}(?:" + RECENCY + ")");
    private static final Pattern LOOKUP = Pattern.compile(
            "查一下|查找|搜一下|搜索|检索|核实.{0,10}(?:信息|消息|说法|出处)"
            + "|\\b(?:look up|find sources|search for|fact.check|verify (?:the )?(?:news|claim))\\b");
    private static final Pattern SMALL_TALK = Pattern.compile(
            "^(?:你好|您好|早上好|晚上好|谢谢(?:你)?|辛苦了|收到|你是谁|hi|hello|thanks|thank you)[?!。！ ]*$");
    private static final Pattern RERUN = Pattern.compile(
            "再(?:跑|核对|复核|核查|算|审查)(?:一|一遍|一次|一轮|一下|次)|重(?:新)?(?:跑|核对|复核|核查|算|审查)"
            + "|\\b(?:re-run|rerun|run (?:this|it|the audit) again|recalculate|recheck)\\b");
    private static final Pattern AUDIT_PARAMETERS = Pattern.compile(
            "日期窗口|日期容差|金额容差|对账容差|匹配容差|核查范围|抽样比例|抽样数量|误差阈值"
            + "|\\b(?:date window|date tolerance|amount tolerance|sampling rate|sample size|matching threshold)\\b");
    private static final Pattern UPDATE = Pattern.compile(
            "改为|改成|调整|调[为到至]|设[为成置]|修改|更新|收窄|扩大|缩小"
            + "|\\b(?:change|set|adjust|update|widen|narrow|replace)\\b");

    public Decision classify(String prompt, boolean webEnabled, boolean explicitAudit, boolean hasKnowledge) {
        String text = normalized(prompt);
        if (COMMANDS.contains(text)) {
            return new Decision("command", "识别到会话命令");
        }
        if (explicitAudit) {
            return new Decision("audit", "已选择审计能力");
        }
        boolean allowWebIntent = !has(NO_WEB, text);
        if (allowWebIntent && has(WEB_REQUEST, text) && !has(WEB_CONCEPT, text)) {
            return new Decision("web", "明确要求查询公开来源");
        }
        boolean local = has(LOCAL_REFERENCE, text);
        if (allowWebIntent && !local && (weatherQuery(text) || has(CURRENT_PUBLIC, text))) {
            return new Decision("web", "问题需要近期公开信息");
        }
        String plain = text.replaceFirst("[?!。！ ]+$", "");
        boolean actionable = has(AUDIT_DOMAIN, text) && has(AUDIT_ACTION, text) && !has(CONCEPT, text);
        if (AUDIT_SCENARIOS.contains(plain) || REVIEW_REQUESTS.contains(plain) || actionable) {
            return new Decision("audit", "识别到需要执行的审计任务");
        }
        if (hasKnowledge && !text.isBlank() && !has(SMALL_TALK, text)) {
            return new Decision("knowledge", "使用本轮选择的知识库");
        }
        if (webEnabled && allowWebIntent && !local && !has(WEB_CONCEPT, text) && has(LOOKUP, text)) {
            return new Decision("web", "已开启联网且问题要求查找信息");
        }
        return new Decision("chat", "一般问答");
    }

    public boolean revisesAudit(String prompt) {
        String text = normalized(prompt);
        return !has(CONCEPT, text)
                && (has(RERUN, text) || has(AUDIT_PARAMETERS, text) && has(UPDATE, text));
    }

    public List<String> followUps(String prompt, String intent, boolean needsInput) {
        String text = normalized(prompt);
        if ("command".equals(intent)) {
            return List.of();
        }
        if ("web".equals(intent) && weatherQuery(text)) {
            String place = inferredWeatherPlace(text);
            String trend = place == null ? "接下来三天天气有什么变化？" : place + "接下来三天天气如何？";
            return needsInput ? List.of("查天气时需要提供哪些信息？", "可以按区县查天气吗？")
                    : List.of(trend, "不同地区的预报有何差别？", "预报来源和更新时间是什么？");
        }
        if ("audit".equals(intent)) {
            return needsInput ? List.of("需要准备哪些材料？", "哪些字段是必填的？", "如何确定核查范围？")
                    : List.of("列出需要复核的异常", "每项发现对应哪些凭证？", "改变核查范围会影响哪些结果？");
        }
        if ("knowledge".equals(intent)) {
            return List.of("能列出对应的原文出处吗？", "资料支持哪些结论？", "还有哪些问题需要补证？");
        }
        if ("web".equals(intent)) {
            return List.of("消息最初发布于哪一天？", "能联网核对其他来源吗？", "还有哪些说法没有得到证实？");
        }
        return List.of("能举个具体例子吗？", "有哪些常见误区？", "能把关键点整理成清单吗？");
    }

    private static boolean weatherQuery(String text) {
        return has(WEATHER_TOPIC, text) && !has(WEATHER_CONCEPT, text);
    }

    private static String inferredWeatherPlace(String text) {
        for (Pattern pattern : List.of(PLACE_FIRST, TIME_FIRST)) {
            var match = pattern.matcher(text);
            if (match.find() && !has(AMBIGUOUS_PLACE, match.group(1))) {
                return match.group(1);
            }
        }
        return null;
    }

    private static boolean has(Pattern pattern, String text) {
        return pattern.matcher(text).find();
    }

    private static String normalized(String prompt) {
        if (prompt == null) {
            return "";
        }
        int end = Math.min(INPUT_LIMIT, prompt.length());
        if (end > 0 && end < prompt.length() && Character.isHighSurrogate(prompt.charAt(end - 1))) {
            end--;
        }
        return Normalizer.normalize(prompt.substring(0, end), Normalizer.Form.NFKC)
                .toLowerCase(Locale.ROOT).strip();
    }

    public record Decision(String intent, String reason) {}
}
