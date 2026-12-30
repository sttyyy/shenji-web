package cn.shenji.web.capability;

import cn.shenji.web.model.ModelService;
import cn.shenji.web.project.ProjectService;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.sqlite.SQLiteErrorCode;
import org.sqlite.SQLiteException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;

@Service
public class CapabilityService {
    private static final JsonMapper JSON = new JsonMapper();
    private static final Set<String> AGENT_RUNTIME_TOOLS = Set.of("knowledge_search", "load_skill", "mcp_tool", "specialist_toolbox");
    private static final Set<String> PROTOCOLS = Set.of("mcp", "a2a", "acp");
    private static final Set<String> LOCAL_SKILLS = Set.of(
            "bank-flow-reconciliation", "construction-cost-review", "duplicate-voucher-review");
    private final JdbcTemplate jdbc;
    private final ProjectService projects;
    private final ModelService models;
    private final Catalog catalog;

    CapabilityService(JdbcTemplate jdbc, ProjectService projects, ModelService models) {
        this.jdbc = jdbc;
        this.projects = projects;
        this.models = models;
        try (var stream = new ClassPathResource("capability/catalog.json").getInputStream()) {
            catalog = JSON.readValue(stream, Catalog.class);
        } catch (IOException failure) {
            throw new UncheckedIOException("无法加载能力目录", failure);
        }
    }

    public Catalog catalog(String projectId) {
        projects.get(projectId);
        return catalog;
    }

    public List<SkillView> skills(String projectId) {
        return assets(projectId, "skill").stream().map(this::skillView).toList();
    }

    public SkillView skill(String projectId, String id) {
        return skillView(asset(projectId, "skill", id));
    }

    @Transactional
    public SkillView createSkill(String projectId, String source) {
        var content = SkillSource.parse(source, List.of());
        return skillView(createAsset(projectId, "skill", content.name(), content, null));
    }

    @Transactional
    public SkillView importSkill(String projectId, String filename, byte[] bytes) {
        SkillSource.Content content = SkillSource.read(filename, bytes);
        byte[] archive = "SKILL.md".equalsIgnoreCase(filename) ? null : bytes;
        return skillView(createAsset(projectId, "skill", content.name(), content, archive));
    }

    @Transactional
    public SkillView updateSkill(String projectId, String id, String source, Integer revision) {
        Asset entry = asset(projectId, "skill", id);
        var old = JSON.readValue(entry.draft(), SkillSource.Content.class);
        var content = SkillSource.parse(source, old.attachments());
        return skillView(updateAsset(entry, content.name(), content, revision));
    }

    @Transactional
    public SkillView publishSkill(String projectId, String id, Integer revision) {
        return skillView(publish(asset(projectId, "skill", id), revision));
    }

    @Transactional
    public SkillView enableSkill(String projectId, String id, boolean enabled) {
        return skillView(setEnabled(asset(projectId, "skill", id), enabled));
    }

    public List<PublishedVersion> skillVersions(String projectId, String id) {
        return versions(asset(projectId, "skill", id));
    }

    public byte[] skillArchive(String projectId, String id, Integer version) {
        Asset entry = asset(projectId, "skill", id);
        byte[] data = version == null ? entry.archive() : version(entry, version).archive();
        if (data == null) throw missing("此技能版本没有原始归档");
        return data;
    }

    public SkillSnapshot resolveSkill(String projectId, String id) {
        Asset entry = activeAsset(projectId, "skill", id);
        var content = JSON.readValue(version(entry, entry.publishedVersion()).content(), SkillSource.Content.class);
        return new SkillSnapshot(entry.id(), content.name(), content.description(), content.instructions(),
                entry.publishedVersion().toString());
    }

    public List<SkillCandidate> applicableSkills(String projectId, String context) {
        projects.get(projectId);
        if (context == null || context.isBlank()) return List.of();
        String text = context.substring(0, Math.min(context.length(), 12_000)).toLowerCase(Locale.ROOT);
        return jdbc.query("""
                SELECT a.id,a.published_version,v.content_json
                FROM capability_assets a JOIN capability_versions v ON v.asset_id=a.id AND v.version=a.published_version
                WHERE a.project_id=? AND a.kind='skill' AND a.enabled=1
                """, (row, index) -> {
            var data = JSON.readValue(row.getString("content_json"), SkillSource.Content.class);
            int score = text.contains(data.name()) ? 10 : 0;
            for (String keyword : data.keywords()) if (text.contains(keyword.toLowerCase(Locale.ROOT))) score += 3;
            for (String term : data.description().split("[\\s,，。；、:：]+")) {
                if (term.length() > 1 && text.contains(term.toLowerCase(Locale.ROOT))) score++;
            }
            return new SkillCandidate(row.getString("id"), data.name(), data.description(),
                    row.getString("published_version"), score);
        }, projectId).stream().filter(candidate -> candidate.score() > 0)
                .sorted(Comparator.comparingInt(SkillCandidate::score).reversed().thenComparing(SkillCandidate::name))
                .limit(12).toList();
    }

    public List<AgentView> agents(String projectId) {
        return assets(projectId, "agent").stream().map(this::agentView).toList();
    }

    public AgentView agent(String projectId, String id) {
        return agentView(asset(projectId, "agent", id));
    }

    @Transactional
    public AgentView createAgent(String projectId, AgentWrite request) {
        AgentDefinition definition = definition(request);
        return agentView(createAsset(projectId, "agent", definition.name(), definition, null));
    }

    @Transactional
    public AgentView updateAgent(String projectId, String id, AgentWrite request) {
        AgentDefinition definition = definition(request);
        return agentView(updateAsset(asset(projectId, "agent", id), definition.name(), definition, request.revision()));
    }

    @Transactional
    public AgentView publishAgent(String projectId, String id, Integer revision) {
        Asset entry = asset(projectId, "agent", id);
        requireRevision(revision, entry.revision());
        AgentDefinition data = JSON.readValue(entry.draft(), AgentDefinition.class);
        if (data.modelId() != null) models.effectiveId(data.modelId());
        data.skillIds().forEach(skill -> {
            if (!LOCAL_SKILLS.contains(skill)) resolveSkill(projectId, skill);
        });
        for (String toolId : data.toolIds()) {
            if (!AGENT_RUNTIME_TOOLS.contains(toolId) && catalog.tools().stream().noneMatch(tool -> tool.state().equals("LOCAL_CALLABLE")
                    && (tool.id().equals(toolId) || tool.name().equals(toolId)))) {
                throw new IllegalArgumentException("代理工具尚无可调用实现：" + toolId);
            }
        }
        return agentView(publish(entry, revision));
    }

    @Transactional
    public AgentView enableAgent(String projectId, String id, boolean enabled) {
        return agentView(setEnabled(asset(projectId, "agent", id), enabled));
    }

    public List<PublishedVersion> agentVersions(String projectId, String id) {
        return versions(asset(projectId, "agent", id));
    }

    public AgentSnapshot resolveAgent(String projectId, String id) {
        Asset entry = activeAsset(projectId, "agent", id);
        AgentDefinition data = JSON.readValue(version(entry, entry.publishedVersion()).content(), AgentDefinition.class);
        return new AgentSnapshot(entry.id(), data.name(), data.description(), data.instructions(), data.modelId(),
                data.skillIds(), data.toolIds(), entry.publishedVersion().toString());
    }

    private AgentDefinition definition(AgentWrite request) {
        return new AgentDefinition(required(request.name(), 120, "智能体名称"),
                optional(request.description(), 1_024, "智能体说明"),
                required(request.instructions(), 30_000, "系统提示词"),
                optional(request.modelId(), 120, "模型标识"), ids(request.skillIds()), ids(request.toolIds()));
    }

    private static List<String> ids(List<String> values) {
        if (values == null) return List.of();
        if (values.size() > 50) throw new IllegalArgumentException("声明的依赖不能超过 50 项");
        return values.stream().map(value -> required(value, 160, "依赖标识")).distinct().toList();
    }

    public List<Connector> connectors(String projectId) {
        projects.get(projectId);
        return jdbc.query("SELECT * FROM capability_connectors WHERE project_id=? ORDER BY name,id", this::connectorRow,
                projectId);
    }

    public Connector connector(String projectId, String id) {
        return jdbc.query("SELECT * FROM capability_connectors WHERE project_id=? AND id=?", this::connectorRow,
                projectId, id).stream().findFirst().orElseThrow(() -> missing("外部连接不存在"));
    }

    public Connector createConnector(String projectId, ConnectorWrite request) {
        projects.get(projectId);
        Connector value = validateConnector(UUID.randomUUID().toString(), request, false, 1, null);
        try {
            jdbc.update("""
                    INSERT INTO capability_connectors(id,project_id,name,protocol,endpoint,profile,credential_env,
                    approved,revision,updated_at,tool_mask) VALUES (?,?,?,?,?,?,?,?,?,?,?)
                    """, value.id(), projectId, value.name(), value.protocol(), value.endpoint(), value.profile(),
                    value.credentialEnv(), false, value.revision(), value.updatedAt(), value.toolMask());
        } catch (DataAccessException failure) {
            if (!duplicate(failure)) {
                throw failure;
            }
            throw conflict("该项目已存在同名外部连接");
        }
        return value;
    }

    public Connector updateConnector(String projectId, String id, ConnectorWrite request) {
        Connector current = connector(projectId, id);
        requireRevision(request.revision(), current.revision());
        Connector value = validateConnector(id, request, Boolean.TRUE.equals(request.approved()), current.revision() + 1,
                current.toolMask());
        try {
            int changed = jdbc.update("""
                    UPDATE capability_connectors SET name=?,protocol=?,endpoint=?,profile=?,credential_env=?,approved=?,
                    revision=?,updated_at=?,tool_mask=? WHERE project_id=? AND id=? AND revision=?
                    """, value.name(), value.protocol(), value.endpoint(), value.profile(), value.credentialEnv(),
                    value.approved(), value.revision(), value.updatedAt(), value.toolMask(), projectId, id, current.revision());
            if (changed != 1) throw conflict("配置已更新，请刷新后重试");
        } catch (DataAccessException failure) {
            if (!duplicate(failure)) {
                throw failure;
            }
            throw conflict("该项目已存在同名外部连接");
        }
        return value;
    }

    private Connector validateConnector(String id, ConnectorWrite request, boolean approved, int revision, String priorMask) {
        String name = required(request.name(), 120, "连接名称");
        String protocol = required(request.protocol(), 12, "连接协议").toLowerCase(Locale.ROOT);
        if (!PROTOCOLS.contains(protocol)) throw new IllegalArgumentException("连接协议应为 mcp、a2a 或 acp");
        String profile = optional(request.profile(), 120, "适配器配置");
        String endpoint = optional(request.endpoint(), 1_024, "连接地址");
        String credential = optional(request.credentialEnv(), 96, "凭据环境变量名");
        if (protocol.equals("acp")) {
            if (profile == null || !profile.matches("[A-Za-z0-9._-]+") || endpoint != null || credential != null) {
                throw new IllegalArgumentException("ACP 只接受本地适配器配置标识");
            }
        } else if (protocol.equals("mcp") && profile != null && profile.startsWith("stdio:")) {
            if (!profile.matches("stdio:[a-z][a-z0-9._-]{0,63}") || endpoint != null || credential != null) {
                throw new IllegalArgumentException("STDIO 使用服务端注册的 MCP 配置标识");
            }
        } else {
            endpoint = connectorUri(required(endpoint, 1_024, "连接地址")).toString();
            if (protocol.equals("mcp") && profile != null && !Set.of("2025-11-25", "2025-06-18", "2026-07-28").contains(profile)) {
                throw new IllegalArgumentException("MCP 协议版本不受支持");
            }
            if (credential != null && !credential.matches("SHENJI_CONNECTOR_[A-Z0-9_]{1,72}")) {
                throw new IllegalArgumentException("凭据采用 SHENJI_CONNECTOR_ 开头的环境变量引用");
            }
        }
        String mask = protocol.equals("mcp") ? request.toolMask() == null ? priorMask
                : optional(request.toolMask(), 4096, "工具掩码") : null;
        if (mask != null && (!mask.matches("[A-Za-z0-9_./*?, -]+") || mask.split(",").length > 50)) {
            throw new IllegalArgumentException("工具掩码须使用逗号分隔，支持 * 与 ?，最多 50 项");
        }
        return new Connector(id, name, protocol, endpoint, profile, credential, approved, revision, now(), mask);
    }

    static URI connectorUri(String value) {
        URI uri;
        try { uri = URI.create(value); }
        catch (IllegalArgumentException failure) { throw new IllegalArgumentException("连接地址格式无效"); }
        String host = uri.getHost();
        boolean loopback = host != null && Set.of("127.0.0.1", "[::1]", "localhost").contains(host.toLowerCase(Locale.ROOT));
        if (host == null || uri.getUserInfo() != null || uri.getFragment() != null || uri.getQuery() != null
                || uri.getPort() == 0 || uri.getPort() > 65535
                || !("https".equals(uri.getScheme()) || loopback && "http".equals(uri.getScheme()))) {
            throw new IllegalArgumentException("连接需为 HTTPS 或本机 HTTP，地址中不得包含账号、查询参数或片段");
        }
        return uri;
    }

    private Connector connectorRow(java.sql.ResultSet row, int index) throws java.sql.SQLException {
        return new Connector(row.getString("id"), row.getString("name"), row.getString("protocol"),
                row.getString("endpoint"), row.getString("profile"), row.getString("credential_env"),
                row.getBoolean("approved"), row.getInt("revision"), row.getString("updated_at"), row.getString("tool_mask"));
    }

    void recordMcp(Connector connection, String operation, String subject, boolean ok) {
        jdbc.update("""
                INSERT INTO mcp_connection_events(connector_id,revision,operation,subject,ok,created_at) VALUES (?,?,?,?,?,?)
                """, connection.id(), connection.revision(), operation, subject, ok, now());
    }

    List<ConnectorEvent> mcpEvents(String projectId, String id) {
        connector(projectId, id);
        return jdbc.query("""
                SELECT * FROM mcp_connection_events WHERE connector_id=? ORDER BY seq DESC LIMIT 100
                """, (row, index) -> new ConnectorEvent(row.getInt("revision"), row.getString("operation"),
                        row.getString("subject"), row.getBoolean("ok"), row.getString("created_at")), id);
    }

    private static boolean duplicate(DataAccessException failure) {
        if (failure instanceof DuplicateKeyException) {
            return true;
        }
        return failure.getMostSpecificCause() instanceof SQLiteException sqlite
                && sqlite.getResultCode() == SQLiteErrorCode.SQLITE_CONSTRAINT_UNIQUE;
    }

    private Asset createAsset(String projectId, String kind, String key, Object data, byte[] archive) {
        projects.get(projectId);
        Asset entry = new Asset(UUID.randomUUID().toString(), projectId, kind, JSON.writeValueAsString(data), archive,
                1, null, false, now());
        try {
            jdbc.update("""
                    INSERT INTO capability_assets(id,project_id,kind,asset_key,draft_json,draft_archive,updated_at)
                    VALUES (?,?,?,?,?,?,?)
                    """, entry.id(), projectId, kind, key, entry.draft(), archive, entry.updatedAt());
        } catch (DataAccessException failure) {
            if (!duplicate(failure)) {
                throw failure;
            }
            throw conflict("该项目已存在同名配置资产");
        }
        return entry;
    }

    private Asset updateAsset(Asset entry, String key, Object data, Integer revision) {
        requireRevision(revision, entry.revision());
        try {
            int changed = jdbc.update("""
                    UPDATE capability_assets SET asset_key=?,draft_json=?,revision=revision+1,updated_at=?
                    WHERE id=? AND revision=?
                    """, key, JSON.writeValueAsString(data), now(), entry.id(), revision);
            if (changed != 1) throw conflict("配置已更新，请刷新后重试");
        } catch (DataAccessException failure) {
            if (!duplicate(failure)) {
                throw failure;
            }
            throw conflict("该项目已存在同名配置资产");
        }
        return asset(entry.projectId(), entry.kind(), entry.id());
    }

    private Asset publish(Asset entry, Integer revision) {
        requireRevision(revision, entry.revision());
        if (entry.publishedVersion() != null && version(entry, entry.publishedVersion()).content().equals(entry.draft())) {
            return entry;
        }
        int next = entry.publishedVersion() == null ? 1 : entry.publishedVersion() + 1;
        jdbc.update("""
                INSERT INTO capability_versions(asset_id,version,content_json,archive,created_at) VALUES (?,?,?,?,?)
                """, entry.id(), next, entry.draft(), entry.archive(), now());
        int changed = jdbc.update("""
                UPDATE capability_assets SET enabled=CASE WHEN published_version IS NULL THEN 1 ELSE enabled END,
                published_version=?,updated_at=? WHERE id=? AND revision=?
                """, next, now(), entry.id(), revision);
        if (changed != 1) throw conflict("配置已更新，请刷新后重试");
        return asset(entry.projectId(), entry.kind(), entry.id());
    }

    private Asset setEnabled(Asset entry, boolean enabled) {
        if (enabled && entry.publishedVersion() == null) throw conflict("请先发布配置资产");
        jdbc.update("UPDATE capability_assets SET enabled=?, updated_at=? WHERE id=?", enabled, now(), entry.id());
        return asset(entry.projectId(), entry.kind(), entry.id());
    }

    private List<PublishedVersion> versions(Asset entry) {
        return jdbc.query("SELECT version,created_at FROM capability_versions WHERE asset_id=? ORDER BY version DESC",
                (row, index) -> new PublishedVersion(row.getInt("version"), row.getString("created_at")), entry.id());
    }

    private Version version(Asset entry, int version) {
        return jdbc.query("SELECT content_json,archive FROM capability_versions WHERE asset_id=? AND version=?",
                (row, index) -> new Version(row.getString("content_json"), row.getBytes("archive")), entry.id(), version)
                .stream().findFirst().orElseThrow(() -> missing("已发布版本不存在"));
    }

    private List<Asset> assets(String projectId, String kind) {
        projects.get(projectId);
        return jdbc.query("""
                SELECT id,project_id,kind,draft_json,NULL AS draft_archive,revision,published_version,enabled,updated_at
                FROM capability_assets WHERE project_id=? AND kind=? ORDER BY asset_key,id
                """, this::assetRow, projectId, kind);
    }

    private Asset activeAsset(String projectId, String kind, String id) {
        Asset entry = asset(projectId, kind, id);
        if (!entry.enabled() || entry.publishedVersion() == null) throw conflict("配置资产尚未发布或未启用");
        return entry;
    }

    private Asset asset(String projectId, String kind, String id) {
        return jdbc.query("SELECT * FROM capability_assets WHERE project_id=? AND kind=? AND id=?",
                this::assetRow, projectId, kind, id).stream().findFirst().orElseThrow(() -> missing("配置资产不存在"));
    }

    private Asset assetRow(java.sql.ResultSet row, int index) throws java.sql.SQLException {
        int published = row.getInt("published_version");
        Integer version = row.wasNull() ? null : published;
        return new Asset(row.getString("id"), row.getString("project_id"), row.getString("kind"),
                row.getString("draft_json"), row.getBytes("draft_archive"), row.getInt("revision"), version,
                row.getBoolean("enabled"), row.getString("updated_at"));
    }

    private SkillView skillView(Asset entry) {
        var data = JSON.readValue(entry.draft(), SkillSource.Content.class);
        return new SkillView(entry.id(), data.name(), data.description(), data.source(), data.keywords(),
                data.attachments(), entry.revision(), entry.publishedVersion(), entry.enabled(), entry.updatedAt());
    }

    private AgentView agentView(Asset entry) {
        var data = JSON.readValue(entry.draft(), AgentDefinition.class);
        return new AgentView(entry.id(), data.name(), data.description(), data.instructions(), data.modelId(),
                data.skillIds(), data.toolIds(), entry.revision(), entry.publishedVersion(), entry.enabled(), entry.updatedAt());
    }

    private static String required(String value, int limit, String label) {
        String result = optional(value, limit, label);
        if (result == null) throw new IllegalArgumentException("请输入" + label);
        return result;
    }

    private static String optional(String value, int limit, String label) {
        if (value == null || value.isBlank()) return null;
        if (value.length() > limit) throw new IllegalArgumentException(label + "不能超过 " + limit + " 个字符");
        return value.strip();
    }

    private static void requireRevision(Integer supplied, int actual) {
        if (supplied == null) throw new IllegalArgumentException("缺少配置修订号");
        if (supplied != actual) throw conflict("配置已更新，请刷新后重试");
    }

    private static ResponseStatusException conflict(String message) {
        return new ResponseStatusException(HttpStatus.CONFLICT, message);
    }

    private static ResponseStatusException missing(String message) {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, message);
    }

    private static String now() { return Instant.now().toString(); }

    private record Asset(String id, String projectId, String kind, String draft, byte[] archive, int revision,
            Integer publishedVersion, boolean enabled, String updatedAt) {}
    private record Version(String content, byte[] archive) {}
    private record AgentDefinition(String name, String description, String instructions, String modelId,
            List<String> skillIds, List<String> toolIds) {}
    public record Tool(String id, String name, String category, String description, String state,
            String implementation, String source, String additionalEvidence) {}
    public record Catalog(String originalRelease, int claimedToolCount, boolean claimVerified, int verifiedRegistryCount,
            int templateEntries, int bundledGisCount, int bundledSuperDocCount, String note, List<Tool> tools) {
        public Catalog { tools = List.copyOf(tools); }
    }
    public record SkillView(String id, String name, String description, String source, List<String> keywords,
            List<SkillSource.Attachment> attachments, int revision, Integer publishedVersion, boolean enabled, String updatedAt) {}
    public record SkillSnapshot(String id, String name, String description, String instructions, String version) {}
    public record SkillCandidate(String id, String name, String description, String version, int score) {}
    public record PublishedVersion(int version, String createdAt) {}
    public record AgentWrite(String name, String description, String instructions, String modelId,
            List<String> skillIds, List<String> toolIds, Integer revision) {}
    public record AgentView(String id, String name, String description, String instructions, String modelId,
            List<String> skillIds, List<String> toolIds, int revision, Integer publishedVersion, boolean enabled, String updatedAt) {}
    public record AgentSnapshot(String id, String name, String description, String instructions, String modelId,
            List<String> skillIds, List<String> toolIds, String version) {}
    public record ConnectorWrite(String name, String protocol, String endpoint, String profile, String credentialEnv,
            Boolean approved, Integer revision, String toolMask) {
        public ConnectorWrite(String name, String protocol, String endpoint, String profile, String credentialEnv,
                Boolean approved, Integer revision) {
            this(name, protocol, endpoint, profile, credentialEnv, approved, revision, null);
        }
    }
    public record Connector(String id, String name, String protocol, String endpoint, String profile, String credentialEnv,
            boolean approved, int revision, String updatedAt, String toolMask) {}
    public record ConnectorEvent(int revision, String operation, String subject, boolean ok, String createdAt) {}
}
