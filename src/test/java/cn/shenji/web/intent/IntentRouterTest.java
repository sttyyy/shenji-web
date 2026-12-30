package cn.shenji.web.intent;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class IntentRouterTest {
    private final IntentRouter router = new IntentRouter();

    @Test
    void distinguishesIntentFromTopicWords() {
        assertThat(router.classify("什么是财务审计？", true, false, false).intent()).isEqualTo("chat");
        assertThat(router.classify("审计数据分析有哪些步骤？", false, false, false).intent()).isEqualTo("chat");
        assertThat(router.classify("How do I reconcile bank statements?", false, false, false).intent()).isEqualTo("chat");
        assertThat(router.classify("请核对银行流水和记账凭证", false, false, true).intent()).isEqualTo("audit");
        assertThat(router.classify("Reconcile these bank statements.", false, false, false).intent()).isEqualTo("audit");
        assertThat(router.classify("帮我看一下", false, false, false).intent()).isEqualTo("audit");
        assertThat(router.classify("看一下", false, true, false).intent()).isEqualTo("audit");
        assertThat(router.classify("查找工作区里的支出依据", true, false, true).intent()).isEqualTo("knowledge");
        assertThat(router.classify("/compact", true, true, true).intent()).isEqualTo("command");
        assertThat(router.classify("如何使用 /clear？", false, false, false).intent()).isEqualTo("chat");
    }

    @Test
    void recognizesRecentPublicInformationAndHonorsOfflineRequests() {
        assertThat(router.classify("广州明天的天气", false, false, false).intent()).isEqualTo("web");
        assertThat(router.classify("武汉现在下不下雨？", false, false, false).intent()).isEqualTo("web");
        assertThat(router.classify("What is the current exchange rate?", false, false, false).intent()).isEqualTo("web");
        assertThat(router.classify("现在 DeepSeek 的最新版本是什么", false, false, false).intent()).isEqualTo("web");
        assertThat(router.classify("联网帮我查公开资料", false, false, true).intent()).isEqualTo("web");
        assertThat(router.classify("查一下有关介绍", false, false, false).intent()).isEqualTo("chat");
        assertThat(router.classify("查一下有关介绍", true, false, false).intent()).isEqualTo("web");
        assertThat(router.classify("不要联网，聊一下杭州今天的天气", true, false, false).intent()).isEqualTo("chat");
        assertThat(router.classify("如何看天气预报？", true, false, false).intent()).isEqualTo("chat");
        assertThat(router.classify("What is rain?", false, false, false).intent()).isEqualTo("chat");
        assertThat(router.classify("网络搜索的原理是什么？", true, false, false).intent()).isEqualTo("chat");
    }

    @Test
    void auditContinuationAndFollowUpsStayWithinTheirIntent() {
        assertThat(router.revisesAudit("把日期窗口改为0天再跑一次")).isTrue();
        assertThat(router.revisesAudit("调整抽样数量为5")).isTrue();
        assertThat(router.revisesAudit("请继续解释")).isFalse();
        assertThat(router.revisesAudit("怎么重跑审计任务？")).isFalse();
        assertThat(router.followUps("明天天气", "web", false)).hasSize(3).allSatisfy(item ->
                assertThat(item).containsAnyOf("天气", "地区", "预报"));
        assertThat(router.followUps("请查询北京今天的天气", "web", false).get(0)).startsWith("北京");
        assertThat(router.followUps("广州明天的天气", "web", false).get(0)).startsWith("广州");
        assertThat(router.followUps("明天上海天气如何", "web", false).get(0)).startsWith("上海");
        assertThat(router.followUps("北京和上海明天的天气", "web", false).get(0)).startsWith("接下来");
        assertThat(router.followUps("本地明天天气", "web", false).get(0)).startsWith("接下来");
        assertThat(router.followUps("对账", "audit", true)).contains("哪些字段是必填的？");
        assertThat(router.followUps("知识库", "knowledge", false)).contains("能列出对应的原文出处吗？");
        assertThat(router.followUps("/clear", "command", false)).isEmpty();
    }
}
