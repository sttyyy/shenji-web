package cn.shenji.web.workflow;

import static cn.shenji.web.workflow.WorkflowDefinition.JSON;

import cn.shenji.web.project.ProjectService;
import cn.shenji.web.workflow.WorkflowCompiler.Check;
import cn.shenji.web.workflow.WorkflowCompiler.Compiled;
import cn.shenji.web.workflow.WorkflowCompiler.Diagnostic;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

@Service
public class WorkflowService {
    public static final String MCP_PATH = "/api/v1/mcp/workflows";
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final String SELECT = """
            SELECT w.*, r.definition_json,
                (SELECT MAX(v.version) FROM workflow_versions v WHERE v.workflow_id=w.id) AS latest_version
            FROM workflows w JOIN workflow_revisions r ON r.workflow_id=w.id AND r.revision=w.revision
            """;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate write;
    private final ProjectService projects;
    private final WorkflowCompiler compiler;
    private final WorkflowImport importer;

    WorkflowService(JdbcTemplate jdbc, TransactionTemplate write, ProjectService projects,
                    WorkflowCompiler compiler, WorkflowImport importer) {
        this.jdbc = jdbc;
        this.write = write;
        this.projects = projects;
        this.compiler = compiler;
        this.importer = importer;
    }

    public List<Draft> list(String projectId) {
        projects.get(projectId);
        return jdbc.query(SELECT + "WHERE w.project_id=? ORDER BY w.updated_at DESC, w.id", this::draft, projectId);
    }

    public Draft get(String projectId, String id) {
        return jdbc.query(SELECT + "WHERE w.project_id=? AND w.id=?", this::draft, projectId, id)
                .stream().findFirst().orElseThrow(WorkflowService::missing);
    }

    public Draft create(String projectId, String template, String name, String description) {
        return create(projectId, WorkflowTemplates.create(template, name, description), null, null);
    }

    public Draft suggest(String projectId, String description) {
        if (description == null || description.isBlank() || description.length() > 3_000) {
            throw new IllegalArgumentException("请填写不超过 3000 字的流程目标");
        }
        String text = description.toLowerCase(Locale.ROOT);
        String template = text.contains("流水") && (text.contains("凭证") || text.contains("对账")) ? "bank" : "topic";
        return create(projectId, template, null, description);
    }

    public Draft copy(String projectId, String id) {
        WorkflowDefinition base = get(projectId, id).definition();
        String name = base.name().length() > 94 ? base.name().substring(0, 94) : base.name();
        return create(projectId, new WorkflowDefinition(name + "（副本）", base.description(), base.nodes(), base.edges(),
                base.viewport()), null, null);
    }

    public ImportPreview preview(String projectId, byte[] bytes) {
        var imported = importer.parse(bytes);
        var check = validate(projectId, imported.definition());
        return new ImportPreview(imported.definition(), imported.sha256(), imported.format(), imported.mappings(),
                check.diagnostics());
    }

    public Draft importDraft(String projectId, byte[] bytes, String expectedHash) {
        var imported = importer.parse(bytes);
        if (!imported.sha256().equals(expectedHash)) {
            throw conflict("导入文件与预检不一致，请重新预检");
        }
        return create(projectId, imported.definition(), imported.sha256(), bytes);
    }

    private Draft create(String projectId, WorkflowDefinition definition, String sourceHash, byte[] source) {
        projects.get(projectId);
        WorkflowCompiler.checkSize(definition);
        String id = UUID.randomUUID().toString();
        return write.execute(status -> {
            String now = Instant.now().toString();
            jdbc.update("INSERT INTO workflows (id,project_id,revision,source_hash,source_json,updated_at) VALUES (?,?,1,?,?,?)",
                    id, projectId, sourceHash, source, now);
            addRevision(id, 1, definition, now);
            return get(projectId, id);
        });
    }

    public Draft save(String projectId, String id, int revision, WorkflowDefinition definition) {
        WorkflowCompiler.checkSize(definition);
        return write.execute(status -> {
            var draft = expect(projectId, id, revision);
            if (JSON.writeValueAsString(draft.definition()).equals(JSON.writeValueAsString(definition))) return draft;
            String now = Instant.now().toString();
            addRevision(id, revision + 1, definition, now);
            jdbc.update("UPDATE workflows SET revision=?, updated_at=? WHERE id=?", revision + 1, now, id);
            return get(projectId, id);
        });
    }

    public List<Revision> revisions(String projectId, String id) {
        get(projectId, id);
        return jdbc.query("SELECT revision,created_at FROM workflow_revisions WHERE workflow_id=? ORDER BY revision DESC",
                (row, index) -> new Revision(row.getInt(1), row.getString(2)), id);
    }

    public Draft restore(String projectId, String id, int currentRevision, int restoreRevision) {
        return write.execute(status -> {
            expect(projectId, id, currentRevision);
            var definition = jdbc.queryForList("SELECT definition_json FROM workflow_revisions WHERE workflow_id=? AND revision=?",
                    String.class, id, restoreRevision).stream().findFirst().orElseThrow(WorkflowService::missing);
            return save(projectId, id, currentRevision, JSON.readValue(definition, WorkflowDefinition.class));
        });
    }

    private void addRevision(String id, int revision, WorkflowDefinition definition, String now) {
        jdbc.update("INSERT INTO workflow_revisions (workflow_id,revision,definition_json,created_at) VALUES (?,?,?,?)",
                id, revision, JSON.writeValueAsString(definition), now);
    }

    public Check validate(String projectId, WorkflowDefinition definition) {
        projects.get(projectId);
        return compiler.compile(projectId, definition, (id, version) -> published(projectId, id, version).compiled());
    }

    public Published publish(String projectId, String id, int revision) {
        return write.execute(status -> {
            var draft = expect(projectId, id, revision);
            var existing = versions(projectId, id).stream().filter(version -> version.revision() == revision).findFirst();
            if (existing.isPresent()) return published(projectId, id, existing.get().version());
            var checked = validate(projectId, draft.definition());
            if (!checked.valid()) {
                throw new IllegalArgumentException("工作流预检未通过：" + checked.diagnostics().get(0).message());
            }
            int version = draft.latestVersion() == null ? 1 : draft.latestVersion() + 1;
            byte[] snapshot = JSON.writeValueAsBytes(checked.compiled());
            jdbc.update("""
                    INSERT INTO workflow_versions(workflow_id,version,revision,compiled_json,content_hash,created_at)
                    VALUES (?,?,?,?,?,?)
                    """, id, version, revision, new String(snapshot, StandardCharsets.UTF_8),
                    WorkflowImport.digest(snapshot), Instant.now().toString());
            return published(projectId, id, version);
        });
    }

    public List<Version> versions(String projectId, String id) {
        get(projectId, id);
        return jdbc.query("""
                SELECT version,revision,content_hash,created_at FROM workflow_versions
                WHERE workflow_id=? ORDER BY version DESC
                """, (row, index) -> new Version(row.getInt(1), row.getInt(2), row.getString(3), row.getString(4)), id);
    }

    public Published published(String projectId, String id, int version) {
        return jdbc.query("""
                SELECT v.* FROM workflow_versions v JOIN workflows w ON w.id=v.workflow_id
                WHERE w.project_id=? AND w.id=? AND v.version=?
                """, (row, index) -> {
            var compiled = JSON.readValue(row.getString("compiled_json"), Compiled.class);
            return new Published(id, version, row.getInt("revision"), row.getString("content_hash"), row.getString("created_at"),
                    WorkflowCatalog.schema(compiled.inputFields()), compiled);
        }, projectId, id, version).stream().findFirst().orElseThrow(WorkflowService::missing);
    }

    public Draft expose(String projectId, String id, Exposure exposure) {
        return write.execute(status -> {
            get(projectId, id);
            if (exposure.chatVersion() != null) published(projectId, id, exposure.chatVersion());
            if (exposure.mcpVersion() != null) published(projectId, id, exposure.mcpVersion());
            jdbc.update("UPDATE workflows SET chat_version=?, mcp_version=?, updated_at=? WHERE id=?",
                    exposure.chatVersion(), exposure.mcpVersion(), Instant.now().toString(), id);
            return get(projectId, id);
        });
    }

    public void checkEntry(String projectId, String id, int version, String entrypoint) {
        Settings settings = settings(projectId);
        Draft draft = get(projectId, id);
        if (!settings.enabled() || !switch (entrypoint) {
            case "canvas" -> true;
            case "chat" -> settings.chatEnabled() && Objects.equals(draft.chatVersion(), version);
            case "mcp" -> settings.mcpEnabled() && Objects.equals(draft.mcpVersion(), version);
            default -> false;
        }) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "此项目入口未启用该工作流版本");
        }
    }

    public List<Published> exposed(String projectId, String entrypoint) {
        Settings settings = settings(projectId);
        boolean chat = entrypoint.equals("chat");
        if (!settings.enabled() || (chat ? !settings.chatEnabled() : !settings.mcpEnabled())) return List.of();
        return list(projectId).stream().filter(draft -> (chat ? draft.chatVersion() : draft.mcpVersion()) != null)
                .map(draft -> published(projectId, draft.id(), chat ? draft.chatVersion() : draft.mcpVersion())).toList();
    }

    public Settings settings(String projectId) {
        projects.get(projectId);
        return jdbc.query("SELECT * FROM workflow_settings WHERE project_id=?", (row, index) ->
                new Settings(row.getBoolean("enabled"), row.getBoolean("chat_enabled"), row.getBoolean("mcp_enabled"),
                        row.getString("token_hash") != null, row.getString("token_rotated_at"), MCP_PATH), projectId)
                .stream().findFirst().orElse(new Settings(true, true, false, false, null, MCP_PATH));
    }

    public Settings configure(String projectId, SettingsWrite settings) {
        projects.get(projectId);
        return write.execute(status -> {
            jdbc.update("""
                    INSERT INTO workflow_settings(project_id,enabled,chat_enabled,mcp_enabled) VALUES (?,?,?,?)
                    ON CONFLICT(project_id) DO UPDATE SET enabled=excluded.enabled,
                    chat_enabled=excluded.chat_enabled,mcp_enabled=excluded.mcp_enabled
                    """, projectId, settings.enabled() ? 1 : 0, settings.chatEnabled() ? 1 : 0, settings.mcpEnabled() ? 1 : 0);
            return settings(projectId);
        });
    }

    public Token rotate(String projectId) {
        projects.get(projectId);
        byte[] random = new byte[32];
        RANDOM.nextBytes(random);
        String token = "sjw_" + Base64.getUrlEncoder().withoutPadding().encodeToString(random);
        String now = Instant.now().toString();
        jdbc.update("""
                INSERT INTO workflow_settings(project_id,token_hash,token_rotated_at) VALUES (?,?,?)
                ON CONFLICT(project_id) DO UPDATE SET token_hash=excluded.token_hash,token_rotated_at=excluded.token_rotated_at
                """, projectId, hashToken(token), now);
        return new Token(token, now, MCP_PATH);
    }

    public String authorize(String authorization) {
        if (authorization == null || !authorization.matches("Bearer sjw_[A-Za-z0-9_-]{43}")) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "请提供项目 MCP 令牌");
        }
        var project = jdbc.queryForList("""
                SELECT project_id FROM workflow_settings WHERE token_hash=? AND enabled=1 AND mcp_enabled=1
                """, String.class, hashToken(authorization.substring(7)));
        return project.stream().findFirst().orElseThrow(() ->
                new ResponseStatusException(HttpStatus.UNAUTHORIZED, "MCP 令牌无效、已轮换或服务已停用"));
    }

    private static String hashToken(String token) { return WorkflowImport.digest(token.getBytes(StandardCharsets.US_ASCII)); }

    private Draft expect(String projectId, String id, int revision) {
        Draft draft = get(projectId, id);
        if (draft.revision() != revision) throw conflict("草稿已在另一处修改，请重新打开后再保存");
        return draft;
    }

    private Draft draft(java.sql.ResultSet row, int index) throws java.sql.SQLException {
        return new Draft(row.getString("id"), row.getInt("revision"), nullableInt(row, "latest_version"),
                nullableInt(row, "chat_version"), nullableInt(row, "mcp_version"),
                JSON.readValue(row.getString("definition_json"), WorkflowDefinition.class),
                row.getString("source_hash"), row.getString("updated_at"));
    }

    private static Integer nullableInt(java.sql.ResultSet row, String label) throws java.sql.SQLException {
        int value = row.getInt(label);
        return row.wasNull() ? null : value;
    }

    private static ResponseStatusException missing() { return new ResponseStatusException(HttpStatus.NOT_FOUND, "本项目中找不到工作流或版本"); }
    private static ResponseStatusException conflict(String message) { return new ResponseStatusException(HttpStatus.CONFLICT, message); }

    public record Draft(String id, int revision, Integer latestVersion, Integer chatVersion, Integer mcpVersion,
                        WorkflowDefinition definition, String sourceHash, String updatedAt) {}
    public record Revision(int revision, String createdAt) {}
    public record Version(int version, int revision, String sha256, String createdAt) {}
    public record Published(String workflowId, int version, int revision, String sha256, String createdAt,
                            Map<String, Object> inputSchema, Compiled compiled) {
        public String identifier() { return "workflow_" + workflowId.replace("-", "") + "_v" + version; }
    }
    public record Exposure(Integer chatVersion, Integer mcpVersion) {}
    public record Settings(boolean enabled, boolean chatEnabled, boolean mcpEnabled, boolean tokenConfigured,
                           String tokenRotatedAt, String endpoint) {}
    public record SettingsWrite(boolean enabled, boolean chatEnabled, boolean mcpEnabled) {}
    public record Token(String token, String rotatedAt, String endpoint) {}
    public record ImportPreview(WorkflowDefinition definition, String sha256, String format,
                                List<WorkflowImport.Mapping> mappings, List<Diagnostic> diagnostics) {}
}
