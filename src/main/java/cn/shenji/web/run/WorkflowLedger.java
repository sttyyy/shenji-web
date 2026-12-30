package cn.shenji.web.run;

import static cn.shenji.web.run.RunRecords.*;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

@Repository
class WorkflowLedger {
    static final JsonMapper JSON = JsonMapper.builder().enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).build();
    static final TypeReference<Map<String, Object>> OBJECT = new TypeReference<>() {};
    private static final TypeReference<List<Report>> REPORTS = new TypeReference<>() {};
    private final JdbcTemplate jdbc;

    WorkflowLedger(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    void insert(String runId, String workflowId, int version, String entrypoint) {
        jdbc.update("INSERT INTO workflow_runs(run_id,workflow_id,version,entrypoint) VALUES (?,?,?,?)",
                runId, workflowId, version, entrypoint);
    }

    List<String> history(String projectId, String workflowId) {
        return jdbc.queryForList("""
                SELECT r.id FROM workflow_runs w JOIN runs r ON r.id=w.run_id
                WHERE r.project_id=? AND w.workflow_id=? ORDER BY r.created_at DESC, r.id LIMIT 200
                """, String.class, projectId, workflowId);
    }

    Step step(String runId, String address) {
        return jdbc.query("SELECT * FROM workflow_steps WHERE run_id=? AND address=?", this::stepRow, runId, address)
                .stream().findFirst().orElse(null);
    }

    List<Step> steps(String runId) {
        return jdbc.query("SELECT * FROM workflow_steps WHERE run_id=? ORDER BY rowid", this::stepRow, runId);
    }

    void started(String runId, String address, Map<String, Object> inputs, boolean external) {
        String encoded = JSON.writeValueAsString(inputs);
        jdbc.update("""
                INSERT INTO workflow_steps(run_id,address,status,input_json,dispatched) VALUES (?,?,'running',?,?)
                ON CONFLICT(run_id,address) DO UPDATE SET status='running',input_json=excluded.input_json,
                output_json=NULL,reports_json=NULL,dispatched=excluded.dispatched
                """, runId, address, encoded, external ? 1 : 0);
    }

    void finished(String runId, String address, String status, Map<String, Object> outputs, List<Report> reports) {
        jdbc.update("""
                INSERT INTO workflow_steps(run_id,address,status,input_json,output_json,reports_json) VALUES (?,?,?,'{}',?,?)
                ON CONFLICT(run_id,address) DO UPDATE SET status=excluded.status,output_json=excluded.output_json,
                reports_json=excluded.reports_json
                """, runId, address, status, JSON.writeValueAsString(outputs), JSON.writeValueAsString(reports));
    }

    boolean uncertain(String runId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM workflow_steps WHERE run_id=? AND dispatched=1 AND status<>'completed')
                """, Boolean.class, runId));
    }

    void closeRunning(String runId, String status) {
        jdbc.update("UPDATE workflow_steps SET status=? WHERE run_id=? AND status='running'", status, runId);
    }

    void clearFailures(String runId) {
        jdbc.update("DELETE FROM workflow_steps WHERE run_id=? AND status IN ('failed','running') AND dispatched=0", runId);
    }

    Approval approval(String runId, String address) {
        return approvals("WHERE run_id=? AND address=?", runId, address);
    }

    Approval latestApproval(String runId) {
        return approvals("WHERE run_id=? ORDER BY status='pending' DESC, rowid DESC LIMIT 1", runId);
    }

    private Approval approvals(String where, Object... args) {
        return jdbc.query("SELECT * FROM workflow_approvals " + where,
                (row, index) -> new Approval(row.getString("run_id"), row.getString("status"), row.getString("request_hash"),
                        row.getString("created_at"), row.getString("decided_at"), row.getString("reason"),
                        row.getString("address"), row.getString("expires_at")), args).stream().findFirst().orElse(null);
    }

    void openApproval(String runId, String address, String hash, Instant now) {
        jdbc.update("""
                INSERT INTO workflow_approvals(run_id,address,status,request_hash,created_at,expires_at)
                VALUES (?,?,'pending',?,?,?)
                """, runId, address, hash, now.toString(), now.plusSeconds(86_400).toString());
    }

    void decide(String runId, String status, String reason) {
        jdbc.update("""
                UPDATE workflow_approvals SET status=?,reason=?,decided_at=? WHERE run_id=? AND status='pending'
                """, status, reason, Instant.now().toString(), runId);
    }

    private Step stepRow(java.sql.ResultSet row, int index) throws java.sql.SQLException {
        String output = row.getString("output_json");
        String reports = row.getString("reports_json");
        return new Step(row.getString("address"), row.getString("status"), row.getBoolean("dispatched"),
                output == null ? Map.of() : JSON.readValue(output, OBJECT),
                reports == null ? List.of() : JSON.readValue(reports, REPORTS));
    }

    record Step(String address, String status, boolean dispatched, Map<String, Object> outputs, List<Report> reports) {
        boolean reusable() { return "completed".equals(status) || "skipped".equals(status); }
    }
    record Report(String relativePath, String fileName, String format, String contentType) {}
}
