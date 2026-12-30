package cn.shenji.web.workspace;

import cn.shenji.web.workspace.WorkspaceBlobStore.StoredBlob;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

@Service
public class WorkspaceService {
    private static final int MAX_PREVIEW_BYTES = 1024 * 1024;
    private static final String ENTRY_SELECT = """
            SELECT e.id, e.path, e.directory, e.updated_at, v.id AS version_id,
                   v.version_number, v.sha256, v.size_bytes, v.mime_type, v.source_run_id
            FROM workspace_entries e LEFT JOIN workspace_versions v ON v.id = e.current_version_id
            """;
    private static final String VERSION_SELECT = """
            SELECT v.id, v.file_id, v.version_number, v.path, v.sha256, v.size_bytes,
                   v.mime_type, v.created_at, v.source_run_id
            FROM workspace_versions v JOIN workspace_entries e ON e.id = v.file_id
            """;
    private static final Map<String, String> MIME_TYPES = Map.ofEntries(
            Map.entry("txt", "text/plain"), Map.entry("md", "text/markdown"), Map.entry("log", "text/plain"),
            Map.entry("csv", "text/csv"), Map.entry("tsv", "text/tab-separated-values"),
            Map.entry("json", "application/json"), Map.entry("xml", "application/xml"),
            Map.entry("yaml", "text/yaml"), Map.entry("yml", "text/yaml"),
            Map.entry("html", "text/html"), Map.entry("htm", "text/html"), Map.entry("css", "text/css"),
            Map.entry("sql", "text/plain"), Map.entry("py", "text/plain"),
            Map.entry("js", "text/javascript"), Map.entry("ts", "text/plain"),
            Map.entry("pdf", WorkspaceOffice.PDF), Map.entry("xlsx", WorkspaceOffice.XLSX),
            Map.entry("xls", WorkspaceOffice.XLS), Map.entry("docx", WorkspaceOffice.DOCX),
            Map.entry("pptx", "application/vnd.openxmlformats-officedocument.presentationml.presentation"),
            Map.entry("wav", "audio/wav"), Map.entry("mp3", "audio/mpeg"), Map.entry("png", "image/png"), Map.entry("jpg", "image/jpeg"), Map.entry("jpeg", "image/jpeg"));

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final WorkspaceBlobStore blobs;

    WorkspaceService(JdbcTemplate jdbc, PlatformTransactionManager manager, WorkspaceBlobStore blobs) {
        this.jdbc = jdbc;
        this.transactions = new TransactionTemplate(manager);
        this.blobs = blobs;
    }

    public List<Entry> tree(String projectId) {
        requireProject(projectId);
        return jdbc.query(ENTRY_SELECT + "WHERE e.project_id = ? AND e.trash_id IS NULL ORDER BY e.path_key",
                WorkspaceService::entry, projectId);
    }

    public List<Entry> trash(String projectId) {
        requireProject(projectId);
        return jdbc.query(ENTRY_SELECT + "WHERE e.project_id = ? AND e.trash_id = e.id ORDER BY e.path_key",
                WorkspaceService::entry, projectId);
    }

    Entry upload(String projectId, String relativePath, MultipartFile file) throws IOException {
        String originalName = file.getOriginalFilename();
        String proposed = relativePath == null && originalName != null
                ? WorkspacePaths.name(originalName.replace('\\', '/')) : relativePath;
        String path = WorkspacePaths.normalize(proposed);
        requireProject(projectId);
        if (findActivePath(projectId, path) != null) {
            throw pathConflict(path);
        }
        try (var source = file.getInputStream()) {
            return createFile(projectId, path, blobs.save(source), null);
        }
    }

    public Entry publish(String projectId, String relativePath, Path sourcePath, String sourceRunId) {
        String path = WorkspacePaths.normalize(relativePath);
        requireProject(projectId);
        try (var source = Files.newInputStream(sourcePath)) {
            return createFile(projectId, path, blobs.save(source), sourceRunId);
        } catch (IOException exception) {
            throw new UncheckedIOException("未能读取待发布的交付物", exception);
        }
    }

    private Entry createFile(String projectId, String path, StoredBlob blob, String runId) {
        return writeTransaction(() -> {
            Entry existing = findActivePath(projectId, path);
            if (existing != null) {
                if (runId != null && runId.equals(existing.sourceRunId()) && blob.hash().equals(existing.sha256())) {
                    return existing;
                }
                throw pathConflict(path);
            }
            String canonicalPath = ensureParents(projectId, path);
            String id = insertEntry(projectId, canonicalPath, false);
            appendVersion(id, canonicalPath, 1, blob, runId);
            return requireActiveEntry(projectId, id);
        });
    }

    public Entry createFolder(String projectId, String relativePath) {
        String path = WorkspacePaths.normalize(relativePath);
        return writeTransaction(() -> {
            requireProject(projectId);
            Entry existing = findActivePath(projectId, path);
            if (existing != null) {
                if (existing.directory()) {
                    return existing;
                }
                throw pathConflict(path);
            }
            String id = insertEntry(projectId, ensureParents(projectId, path), true);
            return requireActiveEntry(projectId, id);
        });
    }

    public List<Version> versions(String projectId, String id) {
        requireActiveFile(projectId, id);
        return jdbc.query(VERSION_SELECT + "WHERE e.project_id = ? AND e.id = ? ORDER BY v.version_number DESC",
                WorkspaceService::version, projectId, id);
    }

    public Version resolveVersion(String projectId, String id, String versionId) {
        boolean useHead = versionId == null || versionId.isBlank();
        String filter = useHead ? "AND e.trash_id IS NULL AND v.id = e.current_version_id" : "AND v.id = ?";
        Object[] arguments = useHead ? new Object[] {projectId, id} : new Object[] {projectId, id, versionId};
        Version result = jdbc.query(VERSION_SELECT + "WHERE e.project_id = ? AND e.id = ? " + filter,
                WorkspaceService::version, arguments).stream().findFirst().orElse(null);
        if (result == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "工作区文件版本不存在");
        }
        return result;
    }

    /** Returns the immutable, read-only source version. Callers must keep this path intact. */
    public Path stage(String projectId, String id, String versionId) {
        return blobs.open(resolveVersion(projectId, id, versionId).sha256());
    }

    public Preview preview(String projectId, String id, String versionId) {
        Entry current = versionId == null || versionId.isBlank() ? requireActiveFile(projectId, id) : null;
        Version version = resolveVersion(projectId, id, current == null ? versionId : current.versionId());
        String path = current == null ? version.path() : current.path();
        if (WorkspaceOffice.supported(version.mimeType())) {
            var office = WorkspaceOffice.preview(version.mimeType(), blobs.open(version.sha256()), version.size());
            var paragraphs = office.paragraphs().stream()
                    .map(paragraph -> new WorkspaceOffice.Paragraph(paragraph.index(), paragraph.text(),
                            paragraph.editable() && WorkspaceOffice.DOCX.equals(mime(path))))
                    .toList();
            return new Preview(id, path, version.id(), version.mimeType(), false, office.text(),
                    paragraphs, office.sheets(), office.truncated(), office.notice());
        }
        String text = readPreview(version);
        return new Preview(id, path, version.id(), version.mimeType(), text != null && isText(mime(path)), text,
                List.of(), List.of(), false, text == null ? "此文件可下载查看，文本预览上限为 1 MiB" : null);
    }

    public Entry edit(String projectId, String id, String expectedVersion, String text) {
        if (text == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "保存的文本必填");
        }
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_PREVIEW_BYTES) {
            throw new ResponseStatusException(HttpStatus.CONTENT_TOO_LARGE, "可编辑文本不可超过 1 MiB");
        }
        return writeTransaction(() -> {
            Entry current = requireBaseVersion(projectId, id, expectedVersion);
            Version previous = resolveVersion(projectId, id, current.versionId());
            if (!isText(mime(current.path())) || readPreview(previous) == null) {
                throw new ResponseStatusException(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "此版本不支持 UTF-8 文本编辑");
            }
            StoredBlob blob = blobs.save(new ByteArrayInputStream(bytes));
            if (!blob.hash().equals(current.sha256())) {
                appendVersion(id, current.path(), current.version() + 1, blob, null);
            }
            return requireActiveEntry(projectId, id);
        });
    }

    public Entry editParagraph(String projectId, String id, String expectedVersion, Integer index, String text) {
        Entry current = requireBaseVersion(projectId, id, expectedVersion);
        requireDocx(current);
        byte[] result = WorkspaceOffice.editDocument(blobs.open(current.sha256()), index, text);
        StoredBlob blob = result == null ? null : blobs.save(new ByteArrayInputStream(result));
        return writeTransaction(() -> {
            Entry head = requireBaseVersion(projectId, id, expectedVersion);
            requireDocx(head);
            if (blob != null) {
                appendVersion(id, head.path(), head.version() + 1, blob, null);
            }
            return requireActiveEntry(projectId, id);
        });
    }

    public WorkspaceDiff.Result diff(String projectId, String id, String fromVersionId, String toVersionId) {
        Version from = resolveVersion(projectId, id, fromVersionId);
        Version to = resolveVersion(projectId, id, toVersionId);
        if (WorkspaceOffice.DOCX.equals(from.mimeType()) && WorkspaceOffice.DOCX.equals(to.mimeType())) {
            return diffDocument(from, to);
        }
        String before = readPreview(from);
        String after = readPreview(to);
        if (before == null || after == null) {
            throw new ResponseStatusException(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "文件版本超出文本差异范围");
        }
        return WorkspaceDiff.compare(from.id(), to.id(), before, after);
    }

    private WorkspaceDiff.Result diffDocument(Version from, Version to) {
        if (from.size() > WorkspaceOffice.MAX_BYTES || to.size() > WorkspaceOffice.MAX_BYTES) {
            throw new ResponseStatusException(HttpStatus.CONTENT_TOO_LARGE, "Word 文件超过 8 MiB 的比对范围");
        }
        WorkspaceOffice.OfficePreview before;
        WorkspaceOffice.OfficePreview after;
        try {
            before = WorkspaceOffice.previewDocument(blobs.open(from.sha256()));
            after = WorkspaceOffice.previewDocument(blobs.open(to.sha256()));
        } catch (IOException | IllegalArgumentException failure) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT, "无法读取两个 Word 版本的正文", failure);
        }
        var diff = WorkspaceDiff.compare(from.id(), to.id(), documentBody(before), documentBody(after));
        return new WorkspaceDiff.Result(diff.fromVersionId(), diff.toVersionId(), diff.changed(),
                diff.limited() || before.truncated() || after.truncated(), diff.lines());
    }

    private String documentBody(WorkspaceOffice.OfficePreview preview) {
        return preview.paragraphs().stream().map(WorkspaceOffice.Paragraph::text).collect(Collectors.joining("\n"));
    }

    public Entry move(String projectId, String id, String relativePath) {
        String path = WorkspacePaths.normalize(relativePath);
        return writeTransaction(() -> {
            Entry current = requireActiveEntry(projectId, id);
            String oldKey = WorkspacePaths.key(current.path());
            if (WorkspacePaths.key(path).startsWith(oldKey + "/")) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "工作区条目不能移入自身目录");
            }
            String newPath = ensureParents(projectId, path);
            List<Entry> moving = subtree(projectId, current.path());
            Set<String> movingIds = new HashSet<>();
            moving.forEach(item -> movingIds.add(item.id()));
            Map<String, String> newPaths = new LinkedHashMap<>();
            for (Entry item : moving) {
                String candidate = WorkspacePaths.normalize(newPath + item.path().substring(current.path().length()));
                Entry existing = findActivePath(projectId, candidate);
                if (existing != null && !movingIds.contains(existing.id())) {
                    throw pathConflict(candidate);
                }
                newPaths.put(item.id(), candidate);
            }
            String now = Instant.now().toString();
            newPaths.forEach((entryId, candidate) -> jdbc.update("""
                    UPDATE workspace_entries SET path = ?, path_key = ?, updated_at = ? WHERE id = ?
                    """, candidate, WorkspacePaths.key(candidate), now, entryId));
            return requireActiveEntry(projectId, id);
        });
    }

    public void remove(String projectId, String id) {
        writeTransaction(() -> {
            Entry current = requireActiveEntry(projectId, id);
            String now = Instant.now().toString();
            for (Entry item : subtree(projectId, current.path())) {
                jdbc.update("UPDATE workspace_entries SET trash_id = ?, updated_at = ? WHERE id = ?", id, now, item.id());
            }
            return null;
        });
    }

    public Entry restore(String projectId, String id) {
        return writeTransaction(() -> {
            List<Entry> items = jdbc.query(ENTRY_SELECT + "WHERE e.project_id = ? AND e.trash_id = ? ORDER BY e.path_key",
                    WorkspaceService::entry, projectId, id);
            Entry root = items.stream().filter(item -> id.equals(item.id())).findFirst()
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "回收区条目不存在"));
            String newPath = ensureParents(projectId, root.path());
            String now = Instant.now().toString();
            for (Entry item : items) {
                String path = newPath + item.path().substring(root.path().length());
                if (findActivePath(projectId, path) != null) {
                    throw pathConflict(path);
                }
                jdbc.update("UPDATE workspace_entries SET path = ?, path_key = ?, updated_at = ?, trash_id = NULL WHERE id = ?",
                        path, WorkspacePaths.key(path), now, item.id());
            }
            return requireActiveEntry(projectId, id);
        });
    }

    private List<Entry> subtree(String projectId, String path) {
        String key = WorkspacePaths.key(path);
        String prefix = key + "/";
        return jdbc.query(ENTRY_SELECT + """
                WHERE e.project_id = ? AND e.trash_id IS NULL
                  AND (e.path_key = ? OR (e.path_key >= ? AND e.path_key < ?)) ORDER BY e.path_key
                """, WorkspaceService::entry, projectId, key, prefix, key + "0");
    }

    private String ensureParents(String projectId, String path) {
        String[] parts = path.split("/");
        String parent = "";
        for (int index = 0; index < parts.length - 1; index++) {
            String qualified = parent + parts[index];
            Entry existing = findActivePath(projectId, qualified);
            if (existing == null) {
                insertEntry(projectId, qualified, true);
                parent = qualified + "/";
            } else {
                if (!existing.directory()) {
                    throw pathConflict(qualified);
                }
                parent = existing.path() + "/";
            }
        }
        return parent + parts[parts.length - 1];
    }

    private String insertEntry(String projectId, String path, boolean directory) {
        String id = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO workspace_entries(id, project_id, path, path_key, directory, updated_at) VALUES (?, ?, ?, ?, ?, ?)",
                id, projectId, path, WorkspacePaths.key(path), directory ? 1 : 0, Instant.now().toString());
        return id;
    }

    private void appendVersion(String id, String path, int number, StoredBlob blob, String runId) {
        String versionId = UUID.randomUUID().toString();
        String now = Instant.now().toString();
        jdbc.update("""
                INSERT INTO workspace_versions(id, file_id, version_number, path, sha256, size_bytes, mime_type, created_at, source_run_id)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, versionId, id, number, path, blob.hash(), blob.size(), mime(path), now, runId);
        jdbc.update("UPDATE workspace_entries SET current_version_id = ?, updated_at = ? WHERE id = ?", versionId, now, id);
    }

    private <T> T writeTransaction(Supplier<T> operation) {
        return transactions.execute(status -> operation.get());
    }

    private String readPreview(Version version) {
        if (!isText(version.mimeType()) || version.size() > MAX_PREVIEW_BYTES) {
            return null;
        }
        try {
            byte[] bytes = Files.readAllBytes(blobs.open(version.sha256()));
            String text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
            return text.indexOf('\0') >= 0 ? null : text;
        } catch (CharacterCodingException exception) {
            return null;
        } catch (IOException exception) {
            throw new UncheckedIOException("未能读取工作区预览", exception);
        }
    }

    private Entry findActivePath(String projectId, String path) {
        return jdbc.query(ENTRY_SELECT + "WHERE e.project_id = ? AND e.path_key = ? AND e.trash_id IS NULL",
                WorkspaceService::entry, projectId, WorkspacePaths.key(path)).stream().findFirst().orElse(null);
    }

    private Entry requireActiveEntry(String projectId, String id) {
        return jdbc.query(ENTRY_SELECT + "WHERE e.project_id = ? AND e.id = ? AND e.trash_id IS NULL",
                WorkspaceService::entry, projectId, id).stream().findFirst()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "工作区条目不存在"));
    }

    Entry requireActiveFile(String projectId, String id) {
        Entry item = requireActiveEntry(projectId, id);
        if (item.directory()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "该工作区条目是目录");
        }
        return item;
    }

    private Entry requireBaseVersion(String projectId, String id, String expectedVersion) {
        if (expectedVersion == null || expectedVersion.isBlank()) {
            throw new ResponseStatusException(HttpStatus.PRECONDITION_REQUIRED, "保存修改前必须提供文件的基准版本");
        }
        Entry current = requireActiveFile(projectId, id);
        if (!expectedVersion.equals(current.versionId())) {
            throw new ResponseStatusException(HttpStatus.PRECONDITION_FAILED, "文件已经更新，请先查看最新版再提交修改");
        }
        return current;
    }

    private static void requireDocx(Entry item) {
        if (!WorkspaceOffice.DOCX.equals(item.mimeType()) || !WorkspaceOffice.DOCX.equals(mime(item.path()))) {
            throw new ResponseStatusException(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "该文件不是可编辑的 DOCX");
        }
        if (item.size() > WorkspaceOffice.MAX_BYTES) {
            throw new ResponseStatusException(HttpStatus.CONTENT_TOO_LARGE, "DOCX 段落编辑限 8 MiB 以内文件");
        }
    }

    private void requireProject(String projectId) {
        if (jdbc.queryForObject("SELECT COUNT(*) FROM projects WHERE id = ?", Integer.class, projectId) == 0) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "项目不存在");
        }
    }

    private static ResponseStatusException pathConflict(String path) {
        return new ResponseStatusException(HttpStatus.CONFLICT, "工作区路径已存在：" + path);
    }

    private static boolean isText(String mimeType) {
        return mimeType.startsWith("text/") || mimeType.equals("application/json") || mimeType.equals("application/xml");
    }

    private static String mime(String path) {
        String name = WorkspacePaths.name(path);
        int dot = name.lastIndexOf('.');
        String extension = dot < 0 ? "" : name.substring(dot + 1).toLowerCase(Locale.ROOT);
        return MIME_TYPES.getOrDefault(extension, "application/octet-stream");
    }

    private static Entry entry(ResultSet row, int number) throws SQLException {
        String path = row.getString("path");
        String versionId = row.getString("version_id");
        return new Entry(row.getString("id"), path, WorkspacePaths.name(path), row.getBoolean("directory"), versionId,
                versionId == null ? null : row.getInt("version_number"), row.getString("sha256"),
                versionId == null ? null : row.getLong("size_bytes"), row.getString("mime_type"),
                row.getString("updated_at"), row.getString("source_run_id"));
    }

    private static Version version(ResultSet row, int number) throws SQLException {
        String path = row.getString("path");
        return new Version(row.getString("id"), row.getString("file_id"), row.getInt("version_number"), path,
                WorkspacePaths.name(path), row.getString("sha256"), row.getLong("size_bytes"),
                row.getString("mime_type"), row.getString("created_at"), row.getString("source_run_id"));
    }

    public record Entry(String id, String path, String name, boolean directory, String versionId, Integer version,
                        String sha256, Long size, String mimeType, String updatedAt, String sourceRunId) {}

    public record Version(String id, String fileId, int version, String path, String name, String sha256, long size,
                          String mimeType, String createdAt, String sourceRunId) {}

    public record Preview(String id, String path, String versionId, String mimeType, boolean editable, String text,
                          List<WorkspaceOffice.Paragraph> paragraphs, List<WorkspaceOffice.Sheet> sheets,
                          boolean truncated, String previewNotice) {}
}
