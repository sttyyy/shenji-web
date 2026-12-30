package cn.shenji.web.database;

import cn.shenji.web.model.LocalModelSecrets;
import cn.shenji.web.project.ProjectService;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.postgresql.ds.PGSimpleDataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import tools.jackson.databind.json.JsonMapper;

@Service
public class RemoteJdbcService {
    private static final JsonMapper JSON = new JsonMapper();
    private final JdbcTemplate jdbc;
    private final ProjectService projects;
    private final LocalModelSecrets vault;

    RemoteJdbcService(JdbcTemplate jdbc, ProjectService projects, LocalModelSecrets vault) {
        this.jdbc = jdbc; this.projects = projects; this.vault = vault;
    }

    public List<View> list(String project) {
        projects.get(project);
        return jdbc.query("""
                SELECT id,name,configuration,revision,updated_at FROM project_jdbc_connections
                WHERE project_id=? ORDER BY updated_at DESC,id
                """, (row, index) -> entry(row).view(), project);
    }

    public View get(String project, String id) {
        return require(project, id).view();
    }

    public View save(String project, String id, Input input) {
        projects.get(project);
        Entry previous = id == null ? null : require(project, id);
        String name = required(input.name(), 100, "连接名称");
        String host = required(input.host(), 250, "数据库主机");
        if (!host.matches("[a-zA-Z0-9][a-zA-Z0-9.-]{0,249}"))
            throw new IllegalArgumentException("数据库主机请填写域名或 IPv4 地址");
        int port = input.port() == null ? 5432 : input.port();
        if (port < 1 || port > 65535) throw new IllegalArgumentException("端口应在 1 至 65535 之间");
        boolean local = "localhost".equalsIgnoreCase(host) || "127.0.0.1".equals(host);
        String tls = input.tls() == null || input.tls().isBlank() ? "verify-full" : input.tls();
        if (!"verify-full".equals(tls) && !(local && "disable".equals(tls)))
            throw new IllegalArgumentException("远端连接须启用证书与主机名校验，本机开发实例允许关闭 TLS");
        String database = identifier(input.database(), "数据库");
        String user = identifier(input.user(), "只读用户");
        String schema = identifier(input.schema(), "Schema");
        if ("information_schema".equalsIgnoreCase(schema) || schema.toLowerCase(java.util.Locale.ROOT).startsWith("pg_"))
            throw new IllegalArgumentException("请选择业务视图所在的 Schema");
        var views = input.views() == null ? List.<String>of() : input.views().stream().map(value -> identifier(value, "授权视图")).distinct().toList();
        if (views.isEmpty() || views.size() > 50) throw new IllegalArgumentException("请选择 1 至 50 个明确授权的视图");
        String key = id == null ? UUID.randomUUID().toString() : id;
        String password = input.password() == null ? "" : input.password();
        String sealed;
        if (!password.isEmpty()) sealed = vault.protect(secretId(project, key), required(password, 4096, "连接密码"));
        else if (previous != null && previous.configuration().host().equalsIgnoreCase(host)
                && previous.configuration().port() == port && previous.configuration().database().equals(database)
                && previous.configuration().user().equals(user) && previous.configuration().tls().equals(tls)) {
            sealed = previous.configuration().sealed();
        } else throw new IllegalArgumentException("请填写只读账号密码");
        var config = new Configuration(host, port, database, user, schema, tls, views, sealed);
        String now = Instant.now().toString();
        if (previous == null) {
            jdbc.update("INSERT INTO project_jdbc_connections(id,project_id,name,configuration,updated_at) VALUES(?,?,?,?,?)",
                    key, project, name, JSON.writeValueAsString(config), now);
        } else if (input.revision() == null || jdbc.update("""
                UPDATE project_jdbc_connections SET name=?,configuration=?,updated_at=?,revision=revision+1
                WHERE id=? AND project_id=? AND revision=?
                """, name, JSON.writeValueAsString(config), now, key, project, input.revision()) != 1) {
            throw new IllegalArgumentException("连接配置已修改，请刷新后重试");
        }
        return require(project, key).view();
    }

    public void remove(String project, String id) {
        if (jdbc.update("DELETE FROM project_jdbc_connections WHERE project_id=? AND id=?", project, id) != 1)
            throw new IllegalArgumentException("所选外部连接不存在");
    }

    public List<Relation> tables(String project, String id) {
        var entry = require(project, id);
        return connect(project, entry, connection -> {
            List<Relation> found = new ArrayList<>();
            for (String view : entry.configuration().views()) {
                if (isView(connection, entry.configuration().schema(), view)) found.add(new Relation(view, "view"));
            }
            return found;
        });
    }

    public List<Column> columns(String project, String id, String table) {
        var entry = require(project, id);
        return connect(project, entry, connection -> columns(connection, entry, table));
    }

    public Result query(String project, String id, Query query) {
        var entry = require(project, id);
        if (query.revision() != null && query.revision() != entry.revision())
            throw new IllegalArgumentException("数据库连接版本已变更，请刷新后重试");
        int limit = query.limit() == null ? 100 : query.limit();
        if (limit < 1 || limit > 500) throw new IllegalArgumentException("结果行数须为 1 至 500");
        String table = query.table();
        return connect(project, entry, connection -> {
            var metadata = columns(connection, entry, table);
            var available = metadata.stream().map(Column::name).toList();
            List<String> columns = query.columns() == null || query.columns().isEmpty()
                    ? available : query.columns().stream().distinct().toList();
            if (columns.isEmpty() || !available.containsAll(columns))
                throw new IllegalArgumentException("请选择该视图中已授权的字段");
            String filter = query.filterColumn();
            boolean filtering = filter != null && !filter.isBlank();
            if (filtering && (!available.contains(filter) || query.equalsValue() == null || query.equalsValue().length() > 2000))
                throw new IllegalArgumentException("请设置有效的等值筛选");
            String order = query.orderColumn();
            boolean ordering = order != null && !order.isBlank();
            if (ordering && !available.contains(order)) throw new IllegalArgumentException("请选择可用的排序字段");
            String projection = columns.stream().map(RemoteJdbcService::quote).collect(java.util.stream.Collectors.joining(","));
            String sql = "SELECT " + projection + " FROM " + quote(entry.configuration().schema()) + "." + quote(table)
                    + (filtering ? " WHERE CAST(" + quote(filter) + " AS text) = ?" : "")
                    + (ordering ? " ORDER BY " + quote(order) : "") + " LIMIT ?";
            var values = new ArrayList<List<Object>>();
            boolean truncated = false;
            int budget = 512_000;
            try (var statement = connection.prepareStatement(sql)) {
                statement.setQueryTimeout(5);
                statement.setFetchSize(100);
                if (filtering) statement.setString(1, query.equalsValue());
                statement.setInt(filtering ? 2 : 1, limit + 1);
                try (var rows = statement.executeQuery()) {
                    while (rows.next()) {
                        if (values.size() == limit || budget <= 0) { truncated = true; break; }
                        var row = new ArrayList<Object>();
                        for (int i = 1; i <= columns.size(); i++) {
                            Object value = rows.getObject(i);
                            if (value instanceof byte[] blob) value = "BYTEA（" + blob.length + " 字节）";
                            else if (value != null && !(value instanceof Number) && !(value instanceof Boolean)) {
                                String text = value.toString();
                                value = text.length() > 2_000 ? text.substring(0, 2_000) + "…" : text;
                            }
                            budget -= String.valueOf(value).length();
                            row.add(value);
                        }
                        values.add(row);
                    }
                }
            }
            String timestamp = Instant.now().toString();
            String location = entry.configuration().database() + " / " + entry.configuration().schema() + "." + table;
            return new Result(entry.id(), entry.revision(), location, timestamp, hash(JSON.writeValueAsString(List.of(columns, values))),
                    columns, values, truncated);
        });
    }

    private static List<Column> columns(Connection connection, Entry entry, String table) throws SQLException {
        String schema = entry.configuration().schema();
        if (!entry.configuration().views().contains(table) || !isView(connection, schema, table))
            throw new IllegalArgumentException("所选视图未获授权或当前账号无法读取");
        var result = new ArrayList<Column>();
        try (var statement = connection.prepareStatement("""
                SELECT column_name,data_type,is_nullable FROM information_schema.columns
                WHERE table_schema=? AND table_name=? ORDER BY ordinal_position LIMIT 100
                """)) {
            statement.setString(1, schema); statement.setString(2, table);
            try (var rows = statement.executeQuery()) {
                while (rows.next()) result.add(new Column(rows.getString(1), rows.getString(2), "NO".equals(rows.getString(3))));
            }
        }
        return result;
    }

    private static boolean isView(Connection connection, String schema, String name) throws SQLException {
        try (var statement = connection.prepareStatement("""
                SELECT c.relkind='v' AND has_table_privilege(c.oid, 'SELECT')
                FROM pg_catalog.pg_class c JOIN pg_catalog.pg_namespace n ON n.oid=c.relnamespace
                WHERE n.nspname=? AND c.relname=?
                """)) {
            statement.setString(1, schema); statement.setString(2, name);
            try (var rows = statement.executeQuery()) { return rows.next() && rows.getBoolean(1); }
        }
    }

    private <T> T connect(String project, Entry entry, Reader<T> reader) {
        var config = entry.configuration();
        var source = new PGSimpleDataSource();
        source.setServerNames(new String[]{config.host()}); source.setPortNumbers(new int[]{config.port()});
        source.setDatabaseName(config.database());
        source.setUser(config.user());
        try {
            source.setPassword(vault.unprotect(secretId(project, entry.id()), config.sealed()));
        } catch (RuntimeException failure) { throw new IllegalArgumentException("无法读取所存连接密码，请重新配置"); }
        source.setSslMode(config.tls());
        source.setConnectTimeout(5); source.setSocketTimeout(8);
        try (var connection = source.getConnection()) {
            connection.setReadOnly(true);
            connection.setAutoCommit(false);
            try (var statement = connection.createStatement()) {
                statement.execute("SET LOCAL statement_timeout='4500ms'");
                statement.execute("SET LOCAL lock_timeout='2000ms'");
                statement.execute("SET LOCAL search_path TO pg_catalog");
                try (var role = statement.executeQuery("""
                        SELECT current_setting('transaction_read_only') = 'on' AND NOT
                            (rolsuper OR rolcreatedb OR rolcreaterole OR rolreplication OR rolbypassrls
                             OR pg_has_role(current_user, 'pg_write_all_data','MEMBER')
                             OR pg_has_role(current_user, 'pg_execute_server_program','MEMBER')
                             OR pg_has_role(current_user, 'pg_write_server_files','MEMBER'))
                        FROM pg_roles WHERE rolname=current_user
                        """)) {
                    if (!role.next() || !role.getBoolean(1)) throw new IllegalArgumentException("请使用无管理权限的专用只读账号");
                }
            }
            T value = reader.read(connection);
            connection.rollback();
            return value;
        } catch (SQLException failure) {
            String code = Objects.toString(failure.getSQLState(), "");
            if ("57014".equals(code) || "55P03".equals(code)) throw new IllegalArgumentException("只读查询超过时限，请缩小查询范围");
            if (code.startsWith("28")) throw new IllegalArgumentException("PostgreSQL 拒绝认证，请核对只读账号与密码");
            throw new IllegalArgumentException("无法读取 PostgreSQL 连接，请核对地址、证书、权限及视图");
        }
    }

    private Entry require(String project, String id) {
        return jdbc.query("""
                SELECT id,name,configuration,revision,updated_at FROM project_jdbc_connections WHERE project_id=? AND id=?
                """, (row, index) -> entry(row), project, id).stream().findFirst()
                .orElseThrow(() -> new IllegalArgumentException("所选外部连接不存在"));
    }
    private static Entry entry(ResultSet row) throws SQLException {
        return new Entry(row.getString(1), row.getString(2), JSON.readValue(row.getString(3), Configuration.class), row.getInt(4), row.getString(5));
    }
    private static String secretId(String project, String id) { return "jdbc." + project + "." + id; }
    private static String quote(String id) { return "\"" + id.replace("\"", "\"\"") + "\""; }
    private static String identifier(String value, String label) {
        String id = required(value, 63, label);
        if (id.getBytes(StandardCharsets.UTF_8).length > 63 || !id.matches("[\\p{L}_][\\p{L}\\p{N}_$-]*"))
            throw new IllegalArgumentException(label + "包含不支持的标识字符");
        return id;
    }
    private static String required(String value, int max, String label) {
        if (value == null || value.isBlank() || value.length() > max || value.codePoints().anyMatch(Character::isISOControl))
            throw new IllegalArgumentException(label + "无效");
        return value.strip();
    }
    private static String hash(String text) {
        try { return java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8))); }
        catch (NoSuchAlgorithmException failure) { throw new IllegalStateException(failure); }
    }

    @FunctionalInterface private interface Reader<T> { T read(Connection connection) throws SQLException; }
    private record Configuration(String host, int port, String database, String user, String schema,
                                 String tls, List<String> views, String sealed) {}
    private record Entry(String id, String name, Configuration configuration, int revision, String updatedAt) {
        View view() {
            return new View(id, name, configuration.host(), configuration.port(), configuration.database(),
                    configuration.user(), configuration.schema(), configuration.tls(), configuration.views(), revision, updatedAt);
        }
    }
    public record View(String id, String name, String host, int port, String database, String user, String schema,
                       String tls, List<String> views, int revision, String updatedAt) {}
    public record Input(String name, String host, Integer port, String database, String user, String schema, String tls,
                        List<String> views, @JsonProperty(access = JsonProperty.Access.WRITE_ONLY) String password, Integer revision) {}
    public record Relation(String name, String type) {}
    public record Column(String name, String type, boolean notNull) {}
    public record Query(String table, List<String> columns, String filterColumn, String equalsValue, String orderColumn, Integer limit, Integer revision) {}
    public record Result(String connectionId, int revision, String path, String capturedAt, String sha256, List<String> columns,
                         List<List<Object>> rows, boolean truncated) {}
}
