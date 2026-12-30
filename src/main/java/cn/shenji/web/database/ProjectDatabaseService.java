package cn.shenji.web.database;

import cn.shenji.web.workspace.WorkspaceService;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.sqlite.ProgressHandler;
import org.sqlite.SQLiteConfig;
import org.sqlite.SQLiteConnection;
import org.sqlite.SQLiteDataSource;
import org.sqlite.SQLiteLimits;
import org.springframework.stereotype.Service;

@Service
public class ProjectDatabaseService {
    private static final byte[] SQLITE_HEADER = "SQLite format 3\0".getBytes(StandardCharsets.US_ASCII);
    private final WorkspaceService workspace;

    ProjectDatabaseService(WorkspaceService workspace) { this.workspace = workspace; }

    public List<WorkspaceService.Entry> files(String project) {
        return workspace.tree(project).stream().filter(file -> !file.directory()
                && file.name().matches("(?i).+\\.(sqlite|sqlite3|db)")).toList();
    }

    public List<Table> tables(String project, String fileId, String version) {
        return read(project, fileId, version, connection -> {
            List<Table> tables = new ArrayList<>();
            try (var statement = connection.prepareStatement("""
                    SELECT name,type FROM sqlite_schema WHERE type IN ('table','view') AND name NOT GLOB 'sqlite_*'
                    ORDER BY name LIMIT 200
                    """); var rows = statement.executeQuery()) {
                while (rows.next()) tables.add(new Table(rows.getString(1), rows.getString(2)));
            }
            return tables;
        });
    }

    public List<Column> columns(String project, String fileId, String version, String table) {
        if (table == null || table.isBlank() || table.length() > 512) throw new IllegalArgumentException("请选择有效的表名");
        return read(project, fileId, version, connection -> {
            List<Column> fields = new ArrayList<>();
            try (var statement = connection.prepareStatement("""
                    SELECT name,type,"notnull",pk FROM pragma_table_xinfo(?) ORDER BY cid LIMIT 200
                    """)) {
                statement.setString(1, table);
                try (var columns = statement.executeQuery()) {
                    while (columns.next()) fields.add(new Column(columns.getString(1), columns.getString(2),
                            columns.getBoolean(3), columns.getInt(4)));
                }
            }
            return fields;
        });
    }

    public QueryResult query(String project, String fileId, String versionId, String submitted, Integer requestedRows) {
        String sql = submitted == null ? "" : submitted.strip();
        if (sql.endsWith(";")) sql = sql.substring(0, sql.length() - 1);
        if (sql.length() > 16_000 || sql.indexOf(';') >= 0 || !sql.matches("(?is)^(SELECT|WITH)\\b.*")) {
            throw new IllegalArgumentException("请输入单条 SELECT 或 WITH 查询（最多 16000 字）");
        }
        int limit = requestedRows == null ? 100 : requestedRows;
        if (limit < 1 || limit > 500) throw new IllegalArgumentException("结果行数须为 1 至 500");
        var version = workspace.resolveVersion(project, fileId, versionId);
        String statementText = sql;
        return read(project, fileId, version.id(), connection -> {
            try (var statement = connection.prepareStatement(statementText); var rows = statement.executeQuery()) {
                var metadata = rows.getMetaData();
                int count = metadata.getColumnCount();
                List<String> headers = new ArrayList<>();
                for (int i = 1; i <= count; i++) headers.add(metadata.getColumnLabel(i));
                List<List<Object>> values = new ArrayList<>();
                int textBudget = 512_000;
                boolean truncated = false;
                while (rows.next()) {
                    if (values.size() == limit || textBudget <= 0) { truncated = true; break; }
                    List<Object> row = new ArrayList<>();
                    for (int i = 1; i <= count; i++) {
                        Object value = value(rows, i);
                        textBudget -= String.valueOf(value).length();
                        row.add(value);
                    }
                    values.add(row);
                }
                return new QueryResult(version.id(), version.path(), version.sha256(), headers, values, truncated);
            }
        });
    }

    private static Object value(ResultSet rows, int index) throws SQLException {
        Object value = rows.getObject(index);
        if (value instanceof byte[] blob) return "BLOB（" + blob.length + " 字节）";
        if (value instanceof String text && text.length() > 2_000) return text.substring(0, 2_000) + "…";
        return value;
    }

    private <T> T read(String project, String fileId, String version, Operation<T> operation) {
        Path source = workspace.stage(project, fileId, version);
        try (var stream = Files.newInputStream(source)) {
            if (!Arrays.equals(stream.readNBytes(SQLITE_HEADER.length), SQLITE_HEADER)) {
                throw new IllegalArgumentException("所选文件不是可读取的 SQLite 数据库");
            }
        } catch (IOException failure) {
            throw new IllegalArgumentException("无法读取项目数据库文件");
        }
        SQLiteConfig config = new SQLiteConfig();
        config.setReadOnly(true);
        config.enableLoadExtension(false);
        config.setBusyTimeout(1_000);
        var data = new SQLiteDataSource(config);
        data.setUrl("jdbc:sqlite:" + source.toUri().toASCIIString() + "?mode=ro&immutable=1");
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        try (Connection connection = data.getConnection()) {
            ProgressHandler.setHandler(connection, 1_000, new ProgressHandler() {
                @Override protected int progress() { return System.nanoTime() >= deadline || Thread.currentThread().isInterrupted() ? 1 : 0; }
            });
            if (connection instanceof SQLiteConnection sqlite) {
                sqlite.setLimit(SQLiteLimits.SQLITE_LIMIT_ATTACHED, 0);
                sqlite.setLimit(SQLiteLimits.SQLITE_LIMIT_COLUMN, 200);
                sqlite.setLimit(SQLiteLimits.SQLITE_LIMIT_LENGTH, 4 * 1024 * 1024);
            }
            try (var settings = connection.createStatement()) {
                settings.execute("PRAGMA query_only=ON");
                settings.execute("PRAGMA trusted_schema=OFF");
            }
            return operation.run(connection);
        } catch (SQLException failure) {
            String detail = switch (failure.getErrorCode()) {
                case 8 -> "数据库仅开放只读查询";
                case 9 -> "查询超过执行时限，请缩小数据范围";
                default -> "查询或数据库内容无效，请检查表名、字段和 SQL";
            };
            throw new IllegalArgumentException(detail);
        }
    }

    @FunctionalInterface
    private interface Operation<T> { T run(Connection connection) throws SQLException; }
    public record Table(String name, String type) {}
    public record Column(String name, String type, boolean notNull, int primaryKey) {}
    public record QueryResult(String versionId, String path, String sha256, List<String> columns, List<List<Object>> rows,
                              boolean truncated) {}
}
