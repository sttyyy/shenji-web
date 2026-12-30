package cn.shenji.web.context;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import cn.shenji.web.project.ProjectService;
import java.nio.file.Path;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.web.server.ResponseStatusException;
import org.sqlite.SQLiteConfig;
import org.sqlite.SQLiteDataSource;

class ContextServiceTest {
    @TempDir
    Path home;
    private JdbcTemplate jdbc;
    private JdbcTransactionManager transactions;
    private ProjectService projects;
    private ContextService context;
    private String project;
    private String otherProject;

    @BeforeEach
    void setUp() {
        SQLiteConfig config = new SQLiteConfig();
        config.enforceForeignKeys(true);
        config.setTransactionMode(SQLiteConfig.TransactionMode.IMMEDIATE);
        SQLiteDataSource source = new SQLiteDataSource(config);
        source.setUrl("jdbc:sqlite:" + home.resolve("context.sqlite"));
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V1__core.sql"),
                new ClassPathResource("db/migration/V2__workspace.sql"),
                new ClassPathResource("db/migration/V4__memory_knowledge.sql")).execute(source);
        jdbc = new JdbcTemplate(source);
        transactions = new JdbcTransactionManager(source);
        projects = new ProjectService(jdbc);
        context = new ContextService(jdbc, projects, transactions);
        project = projects.create("项目一", "").id();
        otherProject = projects.create("项目二", "").id();
    }

    @Test
    void recordsOnlyExplicitPreferencesAndControlsInjectionSeparately() {
        context.configure(new ContextService.Settings(true, false, true, false, 3_000, 2));
        context.appendTurn(project, "lineage", "a", "请记住项目偏好：使用虚构代号甲", "已处理");
        context.appendTurn(project, "lineage", "b", "请记住我的偏好：以 CNY 为默认币种", "已处理");
        context.appendTurn(project, "lineage", "c", "真实凭证内容不能成为记忆", "无");
        assertThat(context.prepare(project, "next", "").facts()).isEmpty();
        assertThat(context.facts(project, null)).extracting(ContextService.Fact::text)
                .containsExactlyInAnyOrder("使用虚构代号甲", "以 CNY 为默认币种");
        context.configure(new ContextService.Settings(false, true, true, false, 3_000, 2));
        context.appendTurn(project, "next", "d", "请记住项目偏好：此内容应未保存", "已处理");
        ContextService reopened = new ContextService(jdbc, projects, transactions);
        assertThat(reopened.prepare(otherProject, "next", "").modelContext())
                .contains("以 CNY 为默认币种").doesNotContain("虚构代号甲", "此内容应未保存");
        var fact = reopened.facts(project, "project").get(0);
        assertThat(fact.sourceRunId()).isEqualTo("a");
        assertThat(reopened.updateFact(project, fact.id(), "仅保留两位小数", 1).version()).isEqualTo(2);
        assertThatThrownBy(() -> reopened.updateFact(project, fact.id(), "过期更新", 1))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        error -> assertThat(error.getStatusCode().value()).isEqualTo(409));
        assertThatThrownBy(() -> reopened.deleteFact(otherProject, fact.id(), null))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        error -> assertThat(error.getStatusCode().value()).isEqualTo(404));
        reopened.deleteFact(project, fact.id(), 2);
        assertThat(reopened.facts(project, "project")).isEmpty();
    }

    @Test
    void compactsCompleteTurnsKeepsHistoryAndClearsOnlyTheActiveView() {
        context.configure(new ContextService.Settings(true, true, true, false, 2_000, 1));
        context.createFact(project, "project", "固定两位小数");
        context.appendTurn(project, "lineage", "one", "第一轮", "结论一");
        context.appendTurn(otherProject, "lineage", "one", "另一项目的内容", "独立结果");
        context.appendTurn(project, "lineage", "two", "第二轮", "结论二");
        context.appendTurn(project, "lineage", "two", "重复提交", "重复结果");
        var compact = context.command(project, "lineage", "/compact");
        assertThat(compact.status()).isEqualTo("ok");
        assertThat(compact.snapshot().summary().version()).isEqualTo(1);
        assertThat(compact.snapshot().modelContext())
                .contains("第一轮", "结论一", "第二轮", "结论二", "固定两位小数").doesNotContain("另一项目");
        assertThat(compact.snapshot().turns()).extracting(ContextService.Turn::runId).containsExactly("two");
        assertThat(context.command(project, "lineage", "/compact").status()).isEqualTo("nothing");
        var clear = context.command(project, "lineage", "/clear");
        assertThat(clear.status()).isEqualTo("cleared");
        assertThat(clear.snapshot().summary()).isNull();
        assertThat(clear.snapshot().turns()).isEmpty();
        assertThat(clear.snapshot().modelContext()).contains("固定两位小数").doesNotContain("第一轮", "第二轮");
        assertThat(context.history(project, "lineage", 0, 20)).extracting(ContextService.Turn::runId)
                .containsExactly("one", "two");
        context.appendTurn(project, "lineage", "three", "新会话", "无旧上下文");
        assertThat(context.prepare(project, "lineage", "").turns()).extracting(ContextService.Turn::runId)
                .containsExactly("three");
    }

    @Test
    void compactsAfterCharacterBudgetAndHonorsDisabledSetting() {
        context.configure(new ContextService.Settings(false, true, true, true, 2_000, 1));
        String longInput = "财务审计".repeat(500);
        context.appendTurn(project, "lineage", "one", longInput, "结论一");
        context.appendTurn(project, "lineage", "two", longInput, "结论二");
        var snapshot = context.prepare(project, "lineage", "");
        assertThat(snapshot.summary().throughSeq()).isEqualTo(context.history(project, "lineage", 0, 1).get(0).seq());
        assertThat(snapshot.modelContext().length()).isLessThanOrEqualTo(2_000);
        assertThat(context.history(project, "lineage", 0, 20).get(0).user()).isEqualTo(longInput);
        context.configure(new ContextService.Settings(false, true, false, true, 2_000, 1));
        assertThat(context.command(project, "lineage", "/compact").status()).isEqualTo("disabled");
    }
}
