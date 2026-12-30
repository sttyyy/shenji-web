package cn.shenji.web.run;

import static cn.shenji.web.run.RunRecords.*;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.core.type.TypeReference;

@Repository
class RunStore {
    static final Set<String> TERMINAL = Set.of("completed", "blocked", "failed", "cancelled");
    private static final TypeReference<Map<String, Object>> OBJECT = new TypeReference<>() {};
    private static final TypeReference<Map<String, FileInput>> FILES = new TypeReference<>() {};
    private static final TypeReference<List<String>> STRINGS = new TypeReference<>() {};
    private static final TypeReference<AgentOptions> OPTIONS = new TypeReference<>() {};
    private final JdbcTemplate jdbc;

    RunStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    StoredRun get(String runId) {
        return one("SELECT * FROM runs WHERE id = ?", runId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "任务不存在"));
    }

    String status(String runId) {
        return jdbc.queryForList("SELECT status FROM runs WHERE id = ?", String.class, runId).stream().findFirst()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "任务不存在"));
    }

    List<StoredRun> list(String projectId) {
        return jdbc.query("SELECT * FROM runs WHERE project_id = ? ORDER BY created_at DESC, id",
                this::read, projectId);
    }

    List<StoredRun> workflowChildren(String projectId, String parent) {
        return jdbc.query("""
                SELECT * FROM runs WHERE project_id=? AND parent_run_id=? AND kind='workflow'
                AND status IN ('queued','running','waiting_approval')
                """, this::read, projectId, parent);
    }

    Optional<StoredRun> byKey(String projectId, String idempotencyKey) {
        if (idempotencyKey == null) {
            return Optional.empty();
        }
        return one("SELECT * FROM runs WHERE project_id = ? AND idempotency_key = ?", projectId, idempotencyKey);
    }

    void insert(String id, String projectId, String key, String requestHash, RunInput input,
            Map<String, FileInput> versions) {
        String now = now();
        jdbc.update("""
                INSERT INTO runs(id, project_id, prompt, status, model_id, mode, kind, input_json,
                    input_versions_json, format_json, needs_approval, idempotency_key, request_hash,
                    created_at, updated_at, parent_run_id, skill_id, skill_version, agent_options_json)
                VALUES (?, ?, ?, 'queued', ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, id, projectId, input.prompt(), input.modelId(), input.mode(), input.kind(),
                RunJson.write(input.inputs()), RunJson.write(versions), RunJson.write(input.formats()),
                input.requireApproval() ? 1 : 0, key, requestHash, now, now, input.parentRunId(), input.skillId(), input.skillVersion(), RunJson.write(input.options()));
    }

    String rootThread(String runId, String projectId) {
        List<String> roots = jdbc.queryForList("""
                WITH RECURSIVE chain(id, parent_run_id) AS (
                    SELECT id, parent_run_id FROM runs WHERE id = ? AND project_id = ?
                    UNION
                    SELECT p.id, p.parent_run_id FROM runs p JOIN chain c ON p.id = c.parent_run_id
                        WHERE p.project_id = ?
                )
                SELECT id FROM chain WHERE parent_run_id IS NULL
                """, String.class, runId, projectId, projectId);
        if (roots.size() != 1) {
            throw new IllegalStateException("无法确定对话起点");
        }
        return roots.get(0);
    }

    Optional<StoredRun> firstQueued() {
        return one("SELECT * FROM runs WHERE status = 'queued' ORDER BY created_at, id LIMIT 1");
    }

    boolean claim(String id) {
        return jdbc.update("""
                UPDATE runs SET status = 'running', attempt = attempt + 1, updated_at = ?
                WHERE id = ? AND status = 'queued'
                """, now(), id) == 1;
    }

    boolean dispatchedExternalTool(String runId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM run_events WHERE run_id = ? AND type = 'tool.external_dispatched')
                """, Boolean.class, runId));
    }

    List<String> runningIds() {
        return jdbc.queryForList("SELECT id FROM runs WHERE status = 'running'", String.class);
    }

    boolean transition(String id, String from, String to, Map<String, Object> result, String error) {
        return jdbc.update("""
                UPDATE runs SET status = ?, result_json = ?, error = ?, updated_at = ?
                WHERE id = ? AND status = ?
                """, to, result == null ? null : RunJson.write(result), error, now(), id, from) == 1;
    }

    Approval approval(String runId) {
        return jdbc.query("SELECT * FROM run_approvals WHERE run_id = ?", (row, index) -> new Approval(
                row.getString("run_id"), row.getString("status"), row.getString("request_hash"),
                row.getString("created_at"), row.getString("decided_at"), row.getString("reason")), runId)
                .stream().findFirst().orElse(null);
    }

    void openApproval(String runId, String hash) {
        jdbc.update("INSERT INTO run_approvals (run_id, status, request_hash, created_at) VALUES (?,'pending',?,?)",
                runId, hash, now());
    }

    void closeApproval(String runId, String status, String reason) {
        jdbc.update("""
                UPDATE run_approvals SET status = ?, reason = ?, decided_at = ?
                WHERE run_id = ? AND status = 'pending'
                """, status, reason, now(), runId);
    }

    void append(String runId, String type, Map<String, Object> data) {
        jdbc.update("""
                INSERT INTO run_events (run_id, seq, type, data_json, created_at)
                SELECT ?, COALESCE(MAX(seq), 0) + 1, ?, ?, ? FROM run_events WHERE run_id = ?
                """, runId, type, RunJson.write(data), now(), runId);
    }

    List<Event> events(String runId, long after, int limit) {
        return jdbc.query("""
                SELECT * FROM run_events WHERE run_id = ? AND seq > ? ORDER BY seq LIMIT ?
                """, (row, index) -> new Event(row.getLong("seq"), row.getString("run_id"),
                        row.getString("type"), RunJson.read(row.getString("data_json"), OBJECT),
                        row.getString("created_at")), runId, after, limit);
    }

    private Optional<StoredRun> one(String sql, Object... args) {
        return jdbc.query(sql, this::read, args).stream().findFirst();
    }

    private StoredRun read(ResultSet row, int index) throws SQLException {
        String result = row.getString("result_json");
        return new StoredRun(row.getString("id"), row.getString("project_id"), row.getString("prompt"),
                row.getString("status"), row.getString("model_id"), row.getString("mode"), row.getString("kind"),
                RunJson.read(row.getString("input_json"), OBJECT), RunJson.read(row.getString("input_versions_json"), FILES),
                RunJson.read(row.getString("format_json"), STRINGS), row.getBoolean("needs_approval"),
                row.getString("request_hash"), row.getInt("attempt"), result == null ? null : RunJson.read(result, OBJECT),
                row.getString("error"), row.getString("created_at"), row.getString("updated_at"),
                row.getString("parent_run_id"), row.getString("skill_id"), row.getString("skill_version"),
                RunJson.read(row.getString("agent_options_json"), OPTIONS));
    }

    private String now() {
        return Instant.now().toString();
    }
}
