package cn.shenji.web.context;

import cn.shenji.web.project.ProjectService;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;

@Service
public class ContextService {
    private static final String SETTINGS_SQL = "SELECT value FROM settings WHERE key = 'context'";
    private static final Settings DEFAULT_SETTINGS = new Settings(true, true, true, true, 16_000, 4);
    private static final State EMPTY = new State(0, 0, 0, null);
    private static final Pattern REMEMBER = Pattern.compile("^(?:请)?记住(我的|项目)偏好\\s*[：:]\\s*([^\\r\\n]{1,500})$");
    private static final String FACT_COLUMNS = "id, project_id, text, version, source_run_id, updated_at";
    private final JdbcTemplate jdbc;
    private final ProjectService projects;
    private final TransactionTemplate transactions;
    private final JsonMapper json = new JsonMapper();

    public ContextService(JdbcTemplate jdbc, ProjectService projects, PlatformTransactionManager transactionManager) {
        this.jdbc = jdbc;
        this.projects = projects;
        this.transactions = new TransactionTemplate(transactionManager);
    }

    public Settings settings() {
        return jdbc.queryForList(SETTINGS_SQL, String.class).stream().findFirst()
                .map(value -> json.readValue(value, Settings.class)).orElse(DEFAULT_SETTINGS);
    }

    public Settings configure(Settings value) {
        if (value.maxContextChars() < 2_000 || value.maxContextChars() > 120_000
                || value.retainTurns() < 1 || value.retainTurns() > 30) {
            throw new IllegalArgumentException("上下文预算为 2000–120000 字符，保留轮次为 1–30");
        }
        jdbc.update("""
                INSERT INTO settings(key, value) VALUES ('context', ?)
                ON CONFLICT(key) DO UPDATE SET value = excluded.value
                """, json.writeValueAsString(value));
        return value;
    }

    public Snapshot prepare(String projectId, String threadId, String query) {
        projects.get(projectId);
        String thread = normalizeThreadId(threadId);
        State state = state(projectId, thread);
        Settings settings = settings();
        Summary summary = summary(projectId, thread, state);
        List<Turn> turns = recentTurns(projectId, thread, activeAfter(state, summary));
        List<Fact> facts = settings.injectEnabled() ? selectFacts(projectId, query, settings.maxContextChars() / 3)
                : List.of();
        return new Snapshot(thread, state.revision(), state.clearedThrough(), summary, turns, facts,
                render(summary, turns, facts, settings.maxContextChars()));
    }

    public List<Turn> history(String projectId, String threadId, long after, int limit) {
        projects.get(projectId);
        return jdbc.query("""
                SELECT seq, run_id, user_text, assistant_text, created_at FROM context_turns
                WHERE project_id = ? AND thread_id = ? AND seq > ? ORDER BY seq LIMIT ?
                """, (row, index) -> new Turn(row.getLong("seq"), row.getString("run_id"),
                row.getString("user_text"), row.getString("assistant_text"), row.getString("created_at")),
                projectId, normalizeThreadId(threadId), Math.max(0, after), Math.max(1, Math.min(200, limit)));
    }

    public void appendTurn(String projectId, String threadId, String runId, String user, String assistant) {
        projects.get(projectId);
        String thread = normalizeThreadId(threadId);
        String originalUser = Objects.requireNonNullElse(user, "");
        String originalAssistant = Objects.requireNonNullElse(assistant, "");
        transactions.executeWithoutResult(transaction -> {
            ensureThread(projectId, thread);
            int inserted = jdbc.update("""
                    INSERT INTO context_turns(project_id, thread_id, run_id, user_text, assistant_text, created_at)
                    VALUES (?, ?, ?, ?, ?, ?)
                    ON CONFLICT(project_id, thread_id, run_id) DO NOTHING
                    """, projectId, thread, runId, originalUser, originalAssistant, now());
            if (inserted == 0) {
                return;
            }
            jdbc.update("""
                    UPDATE context_threads SET revision = revision + 1 WHERE project_id = ? AND thread_id = ?
                    """, projectId, thread);
            Settings settings = settings();
            if (settings.recordEnabled()) {
                var preference = REMEMBER.matcher(originalUser.strip());
                if (preference.matches() && !preference.group(2).isBlank()) {
                    String factProject = preference.group(1).equals("项目") ? projectId : null;
                    insertFact(factProject, preference.group(2).strip(), runId);
                }
            }
            if (settings.compactionEnabled() && settings.autoCompact()) {
                compact(projectId, thread, settings, false);
            }
        });
    }

    public CommandResult command(String projectId, String threadId, String command) {
        projects.get(projectId);
        String thread = normalizeThreadId(threadId);
        if (!"/compact".equals(command) && !"/clear".equals(command)) {
            throw new IllegalArgumentException("支持 /compact 和 /clear");
        }
        return transactions.execute(transaction -> {
            ensureThread(projectId, thread);
            String status = "/clear".equals(command) ? clear(projectId, thread)
                    : compact(projectId, thread, settings(), true);
            return new CommandResult(status, prepare(projectId, thread, ""));
        });
    }

    public List<Fact> facts(String projectId, String scope) {
        projects.get(projectId);
        if (scope == null || scope.isBlank()) {
            return matchingFacts(projectId);
        }
        return jdbc.query("SELECT " + FACT_COLUMNS
                        + " FROM memory_facts WHERE project_id IS ? ORDER BY updated_at DESC, id LIMIT 200",
                ContextService::fact, scopeProject(projectId, scope));
    }

    public Fact createFact(String projectId, String scope, String text) {
        projects.get(projectId);
        return transactions.execute(transaction -> insertFact(scopeProject(projectId, scope), factText(text), null));
    }

    public Fact updateFact(String projectId, String factId, String text, int version) {
        String updated = factText(text);
        return transactions.execute(transaction -> {
            Fact current = requireFact(projectId, factId);
            if (current.version() != version) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "记忆事实已有更新");
            }
            String scopeProject = scopeProject(projectId, current.scope());
            boolean exists = !jdbc.queryForList("""
                    SELECT id FROM memory_facts WHERE project_id IS ? AND text = ? AND id <> ?
                    """, String.class, scopeProject, updated, factId).isEmpty();
            if (exists) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "同一作用域已有该事实");
            }
            jdbc.update("UPDATE memory_facts SET text = ?, version = version + 1, updated_at = ? WHERE id = ?",
                    updated, now(), factId);
            return requireFact(projectId, factId);
        });
    }

    public void deleteFact(String projectId, String factId, Integer version) {
        transactions.executeWithoutResult(transaction -> {
            Fact current = requireFact(projectId, factId);
            if (version != null && current.version() != version) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "记忆事实已有更新");
            }
            jdbc.update("DELETE FROM memory_facts WHERE id = ?", factId);
        });
    }

    public static String normalizeThreadId(String threadId) {
        if (threadId == null || threadId.isBlank()) {
            return "default";
        }
        if (!threadId.matches("[A-Za-z0-9_.-]{1,120}")) {
            throw new IllegalArgumentException("线程 ID 无效");
        }
        return threadId;
    }

    private String compact(String projectId, String thread, Settings settings, boolean manual) {
        if (!settings.compactionEnabled()) {
            return "disabled";
        }
        State state = state(projectId, thread);
        Summary summary = summary(projectId, thread, state);
        long after = activeAfter(state, summary);
        TurnStats stats = jdbc.queryForObject("""
                SELECT COUNT(*) AS total, COALESCE(SUM(LENGTH(user_text) + LENGTH(assistant_text)), 0) AS chars,
                       COALESCE(MIN(seq), 0) AS first_seq
                FROM context_turns WHERE project_id = ? AND thread_id = ? AND seq > ?
                """, (row, index) -> new TurnStats(row.getInt("total"), row.getLong("chars"),
                        row.getLong("first_seq")), projectId, thread, after);
        if (stats.count() <= settings.retainTurns()
                || (!manual && stats.chars() + (summary == null ? 0 : summary.text().length()) <= settings.maxContextChars())) {
            return "nothing";
        }
        long through = jdbc.queryForObject("""
                SELECT seq FROM context_turns WHERE project_id = ? AND thread_id = ? AND seq > ?
                ORDER BY seq DESC LIMIT 1 OFFSET ?
                """, Long.class, projectId, thread, after, settings.retainTurns());
        List<Turn> older = jdbc.query("""
                SELECT seq, run_id, user_text, assistant_text, created_at FROM context_turns
                WHERE project_id = ? AND thread_id = ? AND seq > ? AND seq <= ? ORDER BY seq DESC LIMIT 12
                """, (row, index) -> new Turn(row.getLong("seq"), row.getString("run_id"),
                row.getString("user_text"), row.getString("assistant_text"), row.getString("created_at")),
                projectId, thread, after, through);
        int budget = Math.min(4_000, settings.maxContextChars() / 3);
        StringBuilder content = new StringBuilder();
        if (summary != null) {
            content.append(clip(summary.text(), budget / 3)).append('\n');
        }
        for (int index = older.size() - 1; index >= 0; index--) {
            Turn turn = older.get(index);
            content.append('#').append(turn.seq()).append(" 用户 ").append(clip(turn.user(), 120))
                    .append("，助手 ").append(clip(turn.assistant(), 120)).append('\n');
        }
        int version = state.summaryVersion() + 1;
        long from = summary == null ? stats.firstSeq() : summary.fromSeq();
        jdbc.update("""
                INSERT INTO context_summaries(project_id, thread_id, version, from_seq, through_seq, text, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """, projectId, thread, version, from, through, clip(content.toString().stripTrailing(), budget), now());
        jdbc.update("""
                UPDATE context_threads SET revision = revision + 1, summary_version = ?, active_summary_version = ?
                WHERE project_id = ? AND thread_id = ?
                """, version, version, projectId, thread);
        return "ok";
    }

    private String clear(String projectId, String thread) {
        Long last = jdbc.queryForObject("""
                SELECT COALESCE(MAX(seq), 0) FROM context_turns WHERE project_id = ? AND thread_id = ?
                """, Long.class, projectId, thread);
        jdbc.update("""
                UPDATE context_threads SET revision = revision + 1, cleared_through = ?, active_summary_version = NULL
                WHERE project_id = ? AND thread_id = ?
                """, last, projectId, thread);
        return "cleared";
    }

    private void ensureThread(String projectId, String thread) {
        jdbc.update("""
                INSERT INTO context_threads(project_id, thread_id) VALUES (?, ?)
                ON CONFLICT(project_id, thread_id) DO NOTHING
                """, projectId, thread);
    }

    private State state(String projectId, String thread) {
        return jdbc.query("""
                SELECT revision, cleared_through, summary_version, active_summary_version FROM context_threads
                WHERE project_id = ? AND thread_id = ?
                """, (row, index) -> {
                    int active = row.getInt("active_summary_version");
                    Integer activeVersion = row.wasNull() ? null : active;
                    return new State(row.getLong("revision"), row.getLong("cleared_through"),
                            row.getInt("summary_version"), activeVersion);
                }, projectId, thread).stream().findFirst().orElse(EMPTY);
    }

    private Summary summary(String projectId, String thread, State state) {
        if (state.activeSummaryVersion() == null) {
            return null;
        }
        return jdbc.queryForObject("""
                SELECT version, from_seq, through_seq, text, created_at FROM context_summaries
                WHERE project_id = ? AND thread_id = ? AND version = ?
                """, (row, index) -> new Summary(row.getInt("version"), row.getLong("from_seq"),
                row.getLong("through_seq"), row.getString("text"), row.getString("created_at")),
                projectId, thread, state.activeSummaryVersion());
    }

    private long activeAfter(State state, Summary summary) {
        return summary == null ? state.clearedThrough() : summary.throughSeq();
    }

    private List<Turn> recentTurns(String projectId, String thread, long after) {
        return jdbc.query("""
                SELECT seq, run_id, user_text, assistant_text, created_at FROM (
                    SELECT seq, run_id, user_text, assistant_text, created_at FROM context_turns
                    WHERE project_id = ? AND thread_id = ? AND seq > ? ORDER BY seq DESC LIMIT 40
                ) ORDER BY seq
                """, (row, index) -> new Turn(row.getLong("seq"), row.getString("run_id"),
                row.getString("user_text"), row.getString("assistant_text"), row.getString("created_at")),
                projectId, thread, after);
    }

    private Fact insertFact(String factProject, String text, String sourceRunId) {
        jdbc.update("""
                INSERT INTO memory_facts(id, project_id, text, source_run_id, updated_at)
                VALUES (?, ?, ?, ?, ?) ON CONFLICT DO NOTHING
                """, UUID.randomUUID().toString(), factProject, text, sourceRunId, now());
        return jdbc.queryForObject("SELECT " + FACT_COLUMNS + " FROM memory_facts WHERE project_id IS ? AND text = ?",
                ContextService::fact, factProject, text);
    }

    private List<Fact> matchingFacts(String projectId) {
        return jdbc.query("SELECT " + FACT_COLUMNS + " " + """
                FROM memory_facts WHERE project_id IS NULL OR project_id = ?
                ORDER BY updated_at DESC, id LIMIT 200
                """, ContextService::fact, projectId);
    }

    private List<Fact> selectFacts(String projectId, String query, int budget) {
        String match = Objects.requireNonNullElse(query, "").toLowerCase(Locale.ROOT).strip();
        List<Fact> ordered = matchingFacts(projectId).stream().sorted((left, right) -> Boolean.compare(
                relevant(right, match), relevant(left, match))).limit(8).toList();
        List<Fact> selected = new ArrayList<>();
        int remaining = budget - "已选记忆事实\n".length();
        for (Fact fact : ordered) {
            int size = factEntry(fact).length();
            if (size <= remaining) {
                selected.add(fact);
                remaining -= size;
            }
        }
        return List.copyOf(selected);
    }

    private static boolean relevant(Fact fact, String query) {
        return !query.isEmpty() && fact.text().toLowerCase(Locale.ROOT).contains(query);
    }

    private Fact requireFact(String projectId, String id) {
        projects.get(projectId);
        return jdbc.query("SELECT " + FACT_COLUMNS
                        + " FROM memory_facts WHERE id = ? AND (project_id IS NULL OR project_id = ?)",
                ContextService::fact, id, projectId).stream().findFirst().orElseThrow(() ->
                        new ResponseStatusException(HttpStatus.NOT_FOUND, "记忆事实不存在"));
    }

    private static Fact fact(java.sql.ResultSet row, int index) throws java.sql.SQLException {
        return new Fact(row.getString("id"), row.getString("project_id") == null ? "user" : "project",
                row.getString("text"), row.getInt("version"), row.getString("source_run_id"), row.getString("updated_at"));
    }

    private static String scopeProject(String projectId, String scope) {
        if ("project".equals(scope)) {
            return projectId;
        }
        if ("user".equals(scope)) {
            return null;
        }
        throw new IllegalArgumentException("记忆事实作用域应为 project 或 user");
    }

    private static String factText(String text) {
        if (text == null || text.isBlank() || text.strip().length() > 500) {
            throw new IllegalArgumentException("记忆事实应为 1–500 字符");
        }
        return text.strip();
    }

    private static String render(Summary summary, List<Turn> turns, List<Fact> facts, int budget) {
        StringBuilder prefix = new StringBuilder();
        if (!facts.isEmpty()) {
            prefix.append("已选记忆事实\n");
            for (Fact fact : facts) {
                prefix.append(factEntry(fact));
            }
        }
        if (summary != null) {
            prefix.append("会话摘要 v").append(summary.version()).append('\n')
                    .append(clip(summary.text(), budget / 3)).append('\n');
        }
        List<String> recent = new ArrayList<>();
        int remaining = budget - prefix.length();
        for (int index = turns.size() - 1; index >= 0 && remaining >= 50; index--) {
            Turn turn = turns.get(index);
            int limit = (remaining - 24) / 2;
            String entry = "用户 " + clip(turn.user(), limit) + "\n助手 " + clip(turn.assistant(), limit) + "\n";
            recent.add(entry);
            remaining -= entry.length();
        }
        for (int index = recent.size() - 1; index >= 0; index--) {
            prefix.append(recent.get(index));
        }
        return prefix.toString();
    }

    private static String factEntry(Fact fact) {
        return "[" + fact.scope() + " " + fact.id() + " v" + fact.version() + "] " + fact.text() + "\n";
    }

    private static String clip(String value, int limit) {
        if (value.length() <= limit) {
            return value;
        }
        int end = limit - 1;
        if (end > 0 && Character.isHighSurrogate(value.charAt(end - 1))) {
            end--;
        }
        return value.substring(0, end) + "…";
    }

    private static String now() {
        return Instant.now().toString();
    }

    public record Settings(boolean recordEnabled, boolean injectEnabled, boolean compactionEnabled,
                           boolean autoCompact, int maxContextChars, int retainTurns) {}
    public record Fact(String id, String scope, String text, int version, String sourceRunId, String updatedAt) {}
    public record Turn(long seq, String runId, String user, String assistant, String createdAt) {}
    public record Summary(int version, long fromSeq, long throughSeq, String text, String createdAt) {}
    public record Snapshot(String threadId, long revision, long clearedThrough, Summary summary,
                           List<Turn> turns, List<Fact> facts, String modelContext) {}
    public record CommandResult(String status, Snapshot snapshot) {}

    private record State(long revision, long clearedThrough, int summaryVersion, Integer activeSummaryVersion) {}
    private record TurnStats(int count, long chars, long firstSeq) {}
}
