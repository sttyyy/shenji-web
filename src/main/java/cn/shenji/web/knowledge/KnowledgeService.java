package cn.shenji.web.knowledge;

import cn.shenji.web.context.ContextService;
import cn.shenji.web.project.ProjectService;
import cn.shenji.web.workspace.WorkspaceService;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;

@Service
public class KnowledgeService {
    private static final int MAX_DOCUMENT_CHARS = 120_000;
    private static final Set<String> PROVIDERS = Set.of("none", "mock", "http");
    private static final Settings DEFAULT_SETTINGS = new Settings("none", "", "", "", 5);
    private static final String LIBRARIES = """
            SELECT l.id, l.name, l.description, l.created_at, l.chunk_size, l.chunk_overlap,
                   (SELECT COUNT(*) FROM knowledge_documents d WHERE d.library_id = l.id) AS document_count,
                   (SELECT COUNT(*) FROM knowledge_chunks c JOIN knowledge_documents d ON d.id=c.document_id
                        WHERE d.library_id=l.id) AS chunk_count
            FROM knowledge_libraries l
            """;
    private static final String DOCUMENTS = """
            SELECT d.retrieval_k,d.retrieval_p,d.split_strategy,d.split_size,d.split_overlap,d.id, d.file_id, d.version_id, d.path, d.sha256, d.embedding_status, d.created_at, d.rag_enabled, d.wiki_enabled,
                   (SELECT COUNT(*) FROM knowledge_chunks c WHERE c.document_id = d.id) AS chunk_count
            FROM knowledge_documents d
            """;
    private static final Comparator<Hit> BEST_FIRST = Comparator.comparingDouble(Hit::score).reversed()
            .thenComparing(Hit::path).thenComparing(Hit::documentId).thenComparingInt(Hit::position);
    private final MilvusIndex milvus = new MilvusIndex();
    private final JdbcTemplate jdbc;
    private final ProjectService projects;
    private final WorkspaceService workspace;
    private final KnowledgeEmbeddings embeddings;
    private final TransactionTemplate transactions;
    private final JsonMapper json = new JsonMapper();

    KnowledgeService(JdbcTemplate jdbc, ProjectService projects, WorkspaceService workspace,
                     KnowledgeEmbeddings embeddings, PlatformTransactionManager transactionManager) {
        this.jdbc = jdbc;
        this.projects = projects;
        this.workspace = workspace;
        this.embeddings = embeddings;
        this.transactions = new TransactionTemplate(transactionManager);
    }

    public Settings settings() {
        return jdbc.queryForList("SELECT value FROM settings WHERE key = 'knowledge'", String.class).stream()
                .findFirst().map(value -> json.readValue(value, Settings.class)).orElse(System.getenv("SHENJI_EMBED_URL")==null ? DEFAULT_SETTINGS : new Settings("http","bge-m3","SHENJI_EMBED_URL","",5));
    }

    public Settings configure(Settings settings) {
        String provider = Objects.requireNonNullElse(settings.provider(), "none");
        if (!PROVIDERS.contains(provider) || settings.topK() < 1 || settings.topK() > 20) {
            throw new IllegalArgumentException("嵌入提供方应为 none、mock 或 http，返回上限为 1–20");
        }
        String model = bounded(settings.model(), 120, "嵌入模型", "http".equals(provider));
        String endpoint = Objects.requireNonNullElse(settings.endpointEnv(), "").strip();
        String apiKey = Objects.requireNonNullElse(settings.apiKeyEnv(), "").strip();
        if ("http".equals(provider)) {
            KnowledgeEmbeddings.validateRef(endpoint, true);
            KnowledgeEmbeddings.validateRef(apiKey, false);
        } else {
            endpoint = "";
            apiKey = "";
        }
        Settings normalized = new Settings(provider, model, endpoint, apiKey, settings.topK());
        jdbc.update("""
                INSERT INTO settings(key, value) VALUES ('knowledge', ?)
                ON CONFLICT(key) DO UPDATE SET value = excluded.value
                """, json.writeValueAsString(normalized));
        return normalized;
    }

    public List<Library> libraries(String projectId) {
        projects.get(projectId);
        return jdbc.query(LIBRARIES + " WHERE l.project_id = ? ORDER BY l.name, l.id", KnowledgeService::library, projectId);
    }

    public Library createLibrary(String projectId, String name, String description) {
        projects.get(projectId);
        String label = bounded(name, 100, "知识库名称", true);
        String details = bounded(description, 1_000, "知识库说明", false);
        String id = UUID.randomUUID().toString();
        int inserted = jdbc.update("""
                INSERT INTO knowledge_libraries(id, project_id, name, description, created_at)
                VALUES (?, ?, ?, ?, ?) ON CONFLICT(project_id, name) DO NOTHING
                """, id, projectId, label, details, now());
        if (inserted == 0) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "同一项目已有同名知识库");
        }
        return requireLibrary(projectId, id);
    }

    public Library updateLibrary(String projectId, String id, String name, String description) {
        String label = bounded(name, 100, "知识库名称", true);
        String details = bounded(description, 1_000, "知识库说明", false);
        return transactions.execute(transaction -> {
            requireLibrary(projectId, id);
            boolean exists = !jdbc.queryForList("""
                    SELECT id FROM knowledge_libraries WHERE project_id = ? AND name = ? AND id <> ?
                    """, String.class, projectId, label, id).isEmpty();
            if (exists) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "同一项目已有同名知识库");
            }
            jdbc.update("UPDATE knowledge_libraries SET name = ?, description = ? WHERE id = ?", label, details, id);
            return requireLibrary(projectId, id);
        });
    }

    public void deleteLibrary(String projectId, String id) {
        if (jdbc.update("DELETE FROM knowledge_libraries WHERE project_id = ? AND id = ?", projectId, id) == 0) {
            throw missingLibrary();
        }
        milvus.remove("lib",id);
    }

    public List<Document> documents(String projectId, String libraryId) {
        requireLibrary(projectId, libraryId);
        return jdbc.query(DOCUMENTS + " WHERE d.library_id = ? ORDER BY d.created_at DESC, d.id",
                KnowledgeService::document, libraryId);
    }

    public Library slicing(String projectId, String libraryId, int size, int overlap) {
        if (size < 200 || size > 2000 || overlap < 0 || overlap >= size / 2 - 2) {
            throw new IllegalArgumentException("分块长度为 200 至 2000 字，重叠须小于分块长度的一半");
        }
        if (jdbc.update("UPDATE knowledge_libraries SET chunk_size=?, chunk_overlap=? WHERE id=? AND project_id=?",
                size, overlap, libraryId, projectId) != 1) throw missingLibrary();
        return requireLibrary(projectId, libraryId);
    }

    public Document placement(String projectId, String libraryId, String documentId, Boolean rag, Boolean wiki) {
        return transactions.execute(tx -> {
            requireLibrary(projectId, libraryId);
            var document = requireDocument(libraryId, documentId);
            jdbc.update("UPDATE knowledge_documents SET rag_enabled=?,wiki_enabled=? WHERE id=? AND library_id=?",
                    rag == null ? document.rag() : rag, wiki == null ? document.wiki() : wiki, documentId, libraryId);
            return requireDocument(libraryId, documentId);
        });
    }

    public Document ingest(String projectId, String libraryId, String fileId, String versionId) {
        var library = requireLibrary(projectId, libraryId);
        if (fileId == null || fileId.isBlank() || versionId == null || versionId.isBlank()) {
            throw new IllegalArgumentException("请选择工作区文件及其固定版本");
        }
        WorkspaceService.Version version = workspace.resolveVersion(projectId, fileId, versionId);
        Document existing = findDocument(libraryId, versionId);
        if (existing != null) {
            return existing;
        }
        List<Chunk> chunks = sourceChunks(projectId, fileId, versionId, library, "library", null);
        KnowledgeEmbeddings.Batch batch = embeddings.embed(settings(), chunks.stream().map(Chunk::text).toList());
        String status = embeddingStatus(batch);
        return transactions.execute(transaction -> {
            checkSlicing(projectId, library);
            String id = UUID.randomUUID().toString();
            int inserted = jdbc.update("""
                    INSERT INTO knowledge_documents(id, library_id, file_id, version_id, path, sha256,
                                                    embedding_status, created_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT(library_id, version_id) DO NOTHING
                    """, id, libraryId, fileId, versionId, version.path(), version.sha256(), status, now());
            if (inserted != 0) {
                insertChunks(id, chunks, batch);
                syncIndex(libraryId,id,batch);
            }
            return findDocument(libraryId, versionId);
        });
    }

    public Document reindex(String projectId, String libraryId, String documentId) {
        return updateDocument(projectId,libraryId,documentId,null);
    }

    public record Policy(int topK, double topP, String strategy, Integer size, Integer overlap) {
        public Policy {
            if (topK<1 || topK>20 || !(topP>0 && topP<=1) || strategy==null ||
                    !Set.of("library","auto","fixed","paragraph","heading","rows").contains(strategy))
                throw new IllegalArgumentException("请检查 Top K、Top P 和分割策略");
            if (strategy.equals("library")) { size=null; overlap=null; }
            else if (size==null || size<200 || size>2000 || overlap==null || overlap<0 || overlap>=size/2-2)
                throw new IllegalArgumentException("分块长度需为 200–2000，重叠需小于长度的一半减 2");
        }
        boolean sameSplit(Policy other) {
            return strategy.equals(other.strategy) && Objects.equals(size,other.size) && Objects.equals(overlap,other.overlap);
        }
    }

    public Document configureDocument(String projectId,String libraryId,String documentId,Policy policy) {
        if (policy==null) throw new IllegalArgumentException("缺少文档配置");
        return updateDocument(projectId,libraryId,documentId,policy);
    }

    private Document updateDocument(String projectId,String libraryId,String documentId,Policy requested) {
        var library = requireLibrary(projectId, libraryId);
        var document = requireDocument(libraryId, documentId);
        Policy policy = requested==null ? document.policy() : requested;
        if (requested!=null && policy.sameSplit(document.policy())) {
            return transactions.execute(tx -> {
                jdbc.update("UPDATE knowledge_documents SET retrieval_k=?,retrieval_p=? WHERE id=? AND library_id=?",
                    policy.topK(),policy.topP(),documentId,libraryId);
                return requireDocument(libraryId,documentId);
            });
        }
        List<Chunk> chunks = sourceChunks(projectId, document.fileId(), document.versionId(), library,policy.strategy(),policy);
        Settings source = settings();
        KnowledgeEmbeddings.Batch batch = embeddings.embed(source, chunks.stream().map(Chunk::text).toList());
        if (batch.failed()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "嵌入服务不可用，请稍后重建");
        }
        return transactions.execute(transaction -> {
            checkSlicing(projectId, library);
            if (!document.policy().equals(requireDocument(libraryId,documentId).policy()))
                throw new ResponseStatusException(HttpStatus.CONFLICT,"文档设置已更新，请刷新后重试");
            if (!source.equals(settings())) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "嵌入配置已有更新，请重新重建");
            }
            jdbc.update("DELETE FROM knowledge_chunks WHERE document_id=?", documentId);
            insertChunks(documentId, chunks, batch);
            syncIndex(libraryId,documentId,batch);
            jdbc.update("UPDATE knowledge_documents SET embedding_status=?,retrieval_k=?,retrieval_p=?,split_strategy=?,split_size=?,split_overlap=? WHERE id=?",
                    embeddingStatus(batch),policy.topK(),policy.topP(),policy.strategy(),policy.size(),policy.overlap(),documentId);
            return requireDocument(libraryId, documentId);
        });
    }

    private List<Chunk> sourceChunks(String projectId, String fileId, String versionId, Library library, String strategy, Policy policy) {
        var preview = workspace.preview(projectId, fileId, versionId);
        String text = preview.text();
        if (text == null || text.isBlank() || preview.truncated() || text.length() > MAX_DOCUMENT_CHARS) {
            throw new IllegalArgumentException("请导入具有完整可读文本且不超过 120000 字符的工作区文件版本");
        }
        if (strategy.equals("library")) return chunks(text,library.chunkSize(),library.chunkOverlap(),strategy);
        if (strategy.equals("auto")) {
            String path=preview.path().toLowerCase(java.util.Locale.ROOT);
            strategy=path.endsWith(".csv") ? "rows" : path.endsWith(".md") || path.endsWith(".markdown") ?
                "heading" : path.endsWith(".json") ? "fixed" : "paragraph";
        }
        return chunks(text,policy.size(),policy.overlap(),strategy);
    }

    private void checkSlicing(String project, Library before) {
        var after = requireLibrary(project, before.id());
        if (after.chunkSize() != before.chunkSize() || after.chunkOverlap() != before.chunkOverlap()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "分块设置已更新，请重新索引");
        }
    }

    private void syncIndex(String library, String doc, KnowledgeEmbeddings.Batch batch) {
        org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                new org.springframework.transaction.support.TransactionSynchronization() {
                    public void afterCommit() { milvus.replace(library,doc,batch); }
                });
    }

    private void insertChunks(String id, List<Chunk> chunks, KnowledgeEmbeddings.Batch batch) {
        jdbc.batchUpdate("""
                INSERT INTO knowledge_chunks(document_id, position, locator, text, embedding_key, embedding_json)
                VALUES (?, ?, ?, ?, ?, ?)
                """, chunks, 32, (statement, chunk) -> {
                    statement.setString(1, id);
                    statement.setInt(2, chunk.position());
                    statement.setString(3, chunk.locator());
                    statement.setString(4, chunk.text());
                    statement.setString(5, batch.key());
                    statement.setString(6, vector(batch, chunk.position()));
                });
    }

    public void deleteDocument(String projectId, String libraryId, String documentId) {
        requireLibrary(projectId, libraryId);
        if (jdbc.update("DELETE FROM knowledge_documents WHERE library_id = ? AND id = ?", libraryId, documentId) == 0) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "知识库文档不存在");
        }
        milvus.remove("doc",documentId);
    }

    public Selection selection(String projectId, String threadId) {
        projects.get(projectId);
        String thread = ContextService.normalizeThreadId(threadId);
        return new Selection(thread, jdbc.queryForList("""
                SELECT library_id FROM knowledge_selections WHERE project_id = ? AND thread_id = ? ORDER BY library_id
                """, String.class, projectId, thread));
    }

    public Selection select(String projectId, String threadId, List<String> libraryIds) {
        projects.get(projectId);
        String thread = ContextService.normalizeThreadId(threadId);
        return transactions.execute(transaction -> {
            List<String> ids = validatedLibraries(projectId, libraryIds);
            jdbc.update("DELETE FROM knowledge_selections WHERE project_id = ? AND thread_id = ?", projectId, thread);
            jdbc.batchUpdate("""
                    INSERT INTO knowledge_selections(project_id, thread_id, library_id) VALUES (?, ?, ?)
                    """, ids.stream().map(id -> new Object[] {projectId, thread, id}).toList());
            return new Selection(thread, ids);
        });
    }

    public SearchResult retrieve(String projectId, List<String> libraryIds, String query, int limit) {
        return retrieve(projectId, libraryIds, query, limit, false);
    }

    SearchResult retrieve(String projectId, List<String> libraryIds, String query, int limit, boolean includeWiki) {
        projects.get(projectId);
        List<String> selected = validatedLibraries(projectId, libraryIds);
        if (selected.isEmpty()) {
            return new SearchResult("none", List.of(), null);
        }
        String question = bounded(query, 4_000, "检索内容", true);
        Settings settings = settings();
        int count = limit <= 0 ? settings.topK() : Math.min(limit, 20);
        KnowledgeEmbeddings.Batch batch = embeddings.embed(settings, List.of(question));
        double[] queryVector = batch.key() == null ? null : batch.vectors().get(0);
        Set<String> terms = KnowledgeEmbeddings.terms(question);
        var groups = new java.util.HashMap<String,Candidates>();
        var remote = milvus.search(selected,batch,count);
        boolean[] compatible = {false};
        String placeholders = String.join(",", Collections.nCopies(selected.size(), "?"));
        List<String> args = new ArrayList<>(selected.size() + 1);
        args.add(projectId);
        args.addAll(selected);
        String scope = includeWiki ? "(d.rag_enabled=1 OR d.wiki_enabled=1)" : "d.rag_enabled=1";
        jdbc.query("""
                SELECT d.retrieval_k, d.retrieval_p, c.position, c.locator, c.text, c.embedding_key, c.embedding_json,
                       d.id AS document_id, d.file_id, d.version_id, d.path, d.sha256, l.id AS library_id,
                       l.name AS library_name
                FROM knowledge_chunks c JOIN knowledge_documents d ON d.id = c.document_id
                JOIN knowledge_libraries l ON l.id = d.library_id
                WHERE l.project_id = ? AND l.id IN (
                """ + placeholders + ") AND " + scope, row -> {
            String text = row.getString("text");
            double lexical = lexical(terms, text);
            String embeddingKey = row.getString("embedding_key");
            double vector = 0;
            if (queryVector != null && batch.key().equals(embeddingKey)) {
                Double score = remote.get(row.getString("document_id")+":"+row.getInt("position"));
                if (score != null) {
                    compatible[0] = true;
                    vector = score;
                } else {
                double[] stored = json.readValue(row.getString("embedding_json"), double[].class);
                if (queryVector.length == stored.length) {
                    compatible[0] = true;
                    vector = KnowledgeEmbeddings.similarity(queryVector, stored);
                }
                }
            }
            if (lexical > 0 || vector >= .20) {
                double score = Math.min(1, lexical + .25 * vector + (text.contains(question) ? .10 : 0));
                Hit hit = new Hit(row.getString("library_id"), row.getString("library_name"),
                        row.getString("document_id"), row.getString("file_id"), row.getString("version_id"),
                        row.getString("path"), row.getString("sha256"), row.getInt("position"),
                        row.getString("locator"), text, score);
                int k = row.getInt("retrieval_k");
                double p = row.getDouble("retrieval_p");
                groups.computeIfAbsent(hit.documentId(),id -> new Candidates(k,p)).add(hit);
            }
        }, args.toArray());
        String notice = batch.failed() ? "嵌入服务不可用，已使用关键词检索"
                : queryVector != null && !compatible[0] ? "已选知识库没有当前模型的向量，已使用关键词检索" : null;
        return new SearchResult(compatible[0] ? "hybrid" : "lexical", groups.values().stream().flatMap(g -> g.selected().stream()).sorted(BEST_FIRST).limit(count).toList(), notice);
    }

    private record Candidates(int k,double p,PriorityQueue<Hit> hits) {
        Candidates(int k,double p) { this(k,p,new PriorityQueue<>(BEST_FIRST.reversed())); }
        void add(Hit hit) {
            hits.add(hit);
            if (hits.size()>k) hits.remove();
        }
        List<Hit> selected() {
            var ranked=hits.stream().sorted(BEST_FIRST).toList();
            if (p>=1) return ranked;
            double target=p*ranked.stream().mapToDouble(h -> Math.max(0,h.score())).sum();
            double sum=0;
            for(int i=0;i<ranked.size();i++) {
                sum+=Math.max(0,ranked.get(i).score());
                if(sum+1e-12>=target) return ranked.subList(0,i+1);
            }
            return ranked;
        }
    }

    private List<String> validatedLibraries(String projectId, List<String> ids) {
        if (ids == null || ids.isEmpty()) {
            return List.of();
        }
        if (ids.size() > 20 || ids.stream().anyMatch(id -> id == null || id.isBlank())) {
            throw new IllegalArgumentException("每次最多选择 20 个有效知识库");
        }
        List<String> resolved = List.copyOf(new LinkedHashSet<>(ids));
        resolved.forEach(id -> requireLibrary(projectId, id));
        return resolved;
    }

    private Library requireLibrary(String projectId, String id) {
        return jdbc.query(LIBRARIES + " WHERE l.id = ? AND l.project_id = ?", KnowledgeService::library, id, projectId)
                .stream().findFirst().orElseThrow(KnowledgeService::missingLibrary);
    }

    private Document findDocument(String libraryId, String versionId) {
        return jdbc.query(DOCUMENTS + " WHERE d.library_id = ? AND d.version_id = ?",
                KnowledgeService::document, libraryId, versionId).stream().findFirst().orElse(null);
    }

    private Document requireDocument(String libraryId, String documentId) {
        return jdbc.query(DOCUMENTS + " WHERE d.library_id = ? AND d.id = ?",
                KnowledgeService::document, libraryId, documentId).stream().findFirst().orElseThrow(
                        () -> new ResponseStatusException(HttpStatus.NOT_FOUND, "知识库文档不存在"));
    }

    private static String embeddingStatus(KnowledgeEmbeddings.Batch batch) {
        if (batch.failed()) {
            return "embedding_failed";
        }
        return batch.key() == null ? "lexical_only" : "indexed";
    }

    private String vector(KnowledgeEmbeddings.Batch batch, int position) {
        return batch.key() == null ? null : json.writeValueAsString(batch.vectors().get(position - 1));
    }

    private static Library library(java.sql.ResultSet row, int index) throws java.sql.SQLException {
        return new Library(row.getString("id"), row.getString("name"), row.getString("description"),
                row.getInt("document_count"), row.getString("created_at"), row.getInt("chunk_count"),
                row.getInt("chunk_size"), row.getInt("chunk_overlap"));
    }

    private static Document document(java.sql.ResultSet row, int index) throws java.sql.SQLException {
        return new Document(row.getString("id"), row.getString("file_id"), row.getString("version_id"),
                row.getString("path"), row.getString("sha256"), row.getInt("chunk_count"),
                row.getString("embedding_status"), row.getString("created_at"),
                row.getBoolean("rag_enabled"), row.getBoolean("wiki_enabled"),
                new Policy(row.getInt("retrieval_k"),row.getDouble("retrieval_p"),row.getString("split_strategy"),
                        (Integer)row.getObject("split_size"),(Integer)row.getObject("split_overlap")));
    }

    private static double lexical(Set<String> query, String text) {
        if (query.isEmpty()) {
            return 0;
        }
        Set<String> words = KnowledgeEmbeddings.terms(text);
        return (double) query.stream().filter(words::contains).count() / query.size();
    }

    private static List<Chunk> chunks(String text, int size, int overlap,String strategy) {
        String boundary = switch(strategy) {
            case "heading" -> "(?m)^(?=#{1,6}\\h|第[一二三四五六七八九十百千0-9]+[章节条])";
            case "paragraph" -> "\\R+";
            default -> null;
        };
        List<Integer> stops=new ArrayList<>();
        if (boundary!=null) {
            var matcher=java.util.regex.Pattern.compile(boundary).matcher(text);
            while(matcher.find()) if(matcher.end()>0) stops.add(matcher.end());
        }
        stops.add(text.length());
        int stopIndex=0;
        List<Chunk> result = new ArrayList<>();
        int start = 0;
        while (start < text.length()) {
            while(stops.get(stopIndex)<=start) stopIndex++;
            int stop=stops.get(stopIndex);
            int end = Math.min(stop, start + size);
            if (end < stop && strategy.equals("library")) {
                int separator = text.lastIndexOf('\n', end);
                if (separator > start + size / 2) {
                    end = separator + 1;
                }
                if (Character.isHighSurrogate(text.charAt(end - 1))) {
                    end--;
                }
            }
            if (strategy.equals("rows") && end<stop) {
                int next=text.lastIndexOf('\n',end-1)+1;
                if(next>start) end=next;
            }
            if(end<text.length() && Character.isHighSurrogate(text.charAt(end-1))) end--;
            String content = text.substring(start, end);
            if (!content.isBlank()) {
                result.add(new Chunk(result.size() + 1, "预览字符 " + (start + 1) + "–" + end, content));
            }
            if(result.size()>1500) throw new IllegalArgumentException("超过 1500 个分块，请改用定长分割或拆分文件");
            if(end==text.length()) break;
            int previous=start;
            start=end==stop ? end : end-overlap;
            if(strategy.equals("rows")) {
                start=end;
                if(overlap>0) {
                    int line=text.indexOf('\n',Math.max(previous,end-overlap-1));
                    if(line>=0 && line+1<end && line+1>previous) start=line+1;
                }
            }
            if (Character.isLowSurrogate(text.charAt(start))) {
                start--;
            }
        }
        return result;
    }

    private static String bounded(String value, int max, String field, boolean required) {
        String text = Objects.requireNonNullElse(value, "").strip();
        if ((required && text.isEmpty()) || text.length() > max) {
            throw new IllegalArgumentException(field + "无效，长度上限为 " + max);
        }
        return text;
    }

    private static ResponseStatusException missingLibrary() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "知识库不存在");
    }

    private static String now() {
        return Instant.now().toString();
    }

    public record Settings(String provider, String model, String endpointEnv, String apiKeyEnv, int topK) {}
    public record Library(String id, String name, String description, int documentCount, String createdAt,
                          int chunkCount, int chunkSize, int chunkOverlap) {}
    public record Selection(String threadId, List<String> libraryIds) {}
    public record Document(String id, String fileId, String versionId, String path, String sha256, int chunkCount,
                           String embeddingStatus, String createdAt, boolean rag, boolean wiki, Policy policy) {}
    public record Hit(String libraryId, String libraryName, String documentId, String fileId, String versionId,
                      String path, String sha256, int position, String locator, String excerpt, double score) {}
    public record SearchResult(String mode, List<Hit> hits, String notice) {}
    private record Chunk(int position, String locator, String text) {}
}
