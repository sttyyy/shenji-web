package cn.shenji.web.knowledge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import cn.shenji.web.project.ProjectService;
import cn.shenji.web.workspace.WorkspaceService;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest
@DirtiesContext
class KnowledgeServiceTest {
    @TempDir
    static Path home;

    @Autowired
    private ProjectService projects;
    @Autowired
    private WorkspaceService workspace;
    @Autowired
    private KnowledgeService knowledge;
    @Autowired
    private ConfigurableEnvironment environment;

    @Test
    void documentPolicyChangesRankingAndSplitting() throws Exception {
        String project=projects.create("切分演示","").id();
        var library=knowledge.createLibrary(project,"制度","").id();
        knowledge.configure(new KnowledgeService.Settings("mock","fixture","","",5));
        var source=Files.writeString(home.resolve("policy.md"),"# 第一章\n审批资料\n# 第二章\n审批资料\n# 第三章\n审批资料");
        var file=workspace.publish(project,"说明.md",source,null);
        var doc=knowledge.ingest(project,library,file.id(),file.versionId());
        var updated=knowledge.configureDocument(project,library,doc.id(),new KnowledgeService.Policy(3,1,"auto",300,20));
        assertThat(updated.chunkCount()).isEqualTo(3);
        assertThat(knowledge.retrieve(project,List.of(library),"审批资料",5).hits()).hasSize(3);
        knowledge.configureDocument(project,library,doc.id(),new KnowledgeService.Policy(2,1,"auto",300,20));
        assertThat(knowledge.retrieve(project,List.of(library),"审批资料",5).hits()).hasSize(2);
        knowledge.configureDocument(project,library,doc.id(),new KnowledgeService.Policy(2,.2,"auto",300,20));
        assertThat(knowledge.retrieve(project,List.of(library),"审批资料",5).hits()).hasSize(1);
        assertThat(knowledge.reindex(project,library,doc.id()).policy().topP()).isEqualTo(.2);
        assertThat(knowledge.configureDocument(project,library,doc.id(),new KnowledgeService.Policy(5,1,"paragraph",300,0)).chunkCount()).isEqualTo(6);
        assertThat(knowledge.configureDocument(project,library,doc.id(),new KnowledgeService.Policy(5,1,"fixed",300,0)).chunkCount()).isOne();
        var api=MockMvcBuilders.standaloneSetup(new KnowledgeController(knowledge)).build();
        api.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put(
                "/api/v1/projects/{p}/knowledge/libraries/{l}/documents/{d}/policy",project,library,doc.id())
                .contentType("application/json").content("""
                    {"topK":4,"topP":0.85,"strategy":"heading","size":300,"overlap":20}
                    """)).andExpect(status().isOk()).andExpect(jsonPath("$.policy.topP").value(.85))
                .andExpect(jsonPath("$.chunkCount").value(3));
        var rows=Files.writeString(home.resolve("rows.csv"),"审批,1234567890\n".repeat(50));
        var csv=workspace.publish(project,"审批.csv",rows,null);
        var table=knowledge.ingest(project,library,csv.id(),csv.versionId());
        var byRow=knowledge.configureDocument(project,library,table.id(),new KnowledgeService.Policy(4,1,"auto",200,0));
        assertThat(byRow.chunkCount()).isGreaterThan(1);
        assertThat(knowledge.retrieve(project,List.of(library),"审批",20).hits()).filteredOn(h->h.documentId().equals(table.id()))
                .isNotEmpty().allMatch(h->h.excerpt().startsWith("审批,"));
        assertThatThrownBy(()->new KnowledgeService.Policy(0,1,"auto",300,10)).isInstanceOf(IllegalArgumentException.class);
    }

    @DynamicPropertySource
    static void useTestWorkspace(DynamicPropertyRegistry properties) {
        properties.add("shenji.home", () -> home.toString());
    }

    @Test
    void retrievesPinnedAndSelectedEvidenceWithOfflineFallback() throws Exception {
        String project = projects.create("虚构知识库", "").id();
        String other = projects.create("不同项目", "").id();
        Path source = Files.writeString(home.resolve("knowledge-fixture.md"),
                "虚构测试资料。差旅报销需要两张发票。", StandardCharsets.UTF_8);
        var file = workspace.publish(project, "制度.md", source, null);
        var library = knowledge.createLibrary(project, "制度", "虚构的测试规则");
        knowledge.configure(new KnowledgeService.Settings("mock", "fixture", "", "", 5));
        assertThatThrownBy(() -> knowledge.ingest(project, library.id(), file.id(), ""))
                .isInstanceOf(IllegalArgumentException.class);
        var document = knowledge.ingest(project, library.id(), file.id(), file.versionId());
        assertThat(document.embeddingStatus()).isEqualTo("indexed");
        assertThat(document.chunkCount()).isOne();
        assertThat(knowledge.ingest(project, library.id(), file.id(), file.versionId()).id()).isEqualTo(document.id());
        var revised = workspace.edit(project, file.id(), file.versionId(), "新版已改为三张发票。");
        assertThat(revised.versionId()).isNotEqualTo(file.versionId());
        assertThat(knowledge.retrieve(project, List.of(), "差旅报销", 5).hits()).isEmpty();
        knowledge.select(project, "sample", List.of(library.id()));
        assertThat(knowledge.selection(project, "sample").libraryIds()).containsExactly(library.id());
        var found = knowledge.retrieve(project, List.of(library.id()), "差旅报销", 5);
        assertThat(found.mode()).isEqualTo("hybrid");
        assertThat(found.hits()).singleElement().satisfies(hit -> {
            assertThat(hit.excerpt()).contains("两张发票").doesNotContain("三张发票");
            assertThat(hit.path()).isEqualTo("制度.md");
            assertThat(hit.sha256()).isEqualTo(file.sha256());
            assertThat(hit.locator()).startsWith("预览字符");
            assertThat(hit.versionId()).isEqualTo(file.versionId());
        });
        assertThatThrownBy(() -> knowledge.retrieve(other, List.of(library.id()), "差旅报销", 5))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        error -> assertThat(error.getStatusCode().value()).isEqualTo(404));
        knowledge.configure(new KnowledgeService.Settings("http", "unavailable", "SHENJI_TEST_MISSING_EMBEDDING", "", 5));
        var fallback = knowledge.retrieve(project, List.of(library.id()), "差旅报销", 5);
        assertThat(fallback.mode()).isEqualTo("lexical");
        assertThat(fallback.notice()).contains("不可用");
        assertThat(fallback.hits()).hasSize(1);
        knowledge.deleteLibrary(project, library.id());
        assertThat(knowledge.selection(project, "sample").libraryIds()).isEmpty();
        assertThat(workspace.resolveVersion(project, file.id(), file.versionId()).sha256()).isEqualTo(file.sha256());
    }

    @Test
    void reindexesPinnedEvidenceThroughConfiguredHttpContract() throws Exception {
        List<CapturedEmbedding> calls = Collections.synchronizedList(new ArrayList<>());
        AtomicBoolean online = new AtomicBoolean(true);
        JsonMapper json = new JsonMapper();
        HttpServer fixture = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        fixture.createContext("/v1/embeddings", exchange -> {
            try (exchange) {
                if (!online.get()) {
                    exchange.sendResponseHeaders(503, -1);
                    return;
                }
                var data = json.readTree(exchange.getRequestBody().readAllBytes());
                if (!"POST".equals(exchange.getRequestMethod()) || !data.path("input").isArray()) {
                    exchange.sendResponseHeaders(400, -1);
                    return;
                }
                List<String> inputs = new ArrayList<>();
                data.path("input").forEach(item -> inputs.add(item.asText()));
                calls.add(new CapturedEmbedding(data.path("model").asText(),
                        exchange.getRequestHeaders().getFirst("Authorization"), List.copyOf(inputs)));
                List<Object> rows = new ArrayList<>();
                for (int index = inputs.size() - 1; index >= 0; index--) {
                    rows.add(Map.of("index", index, "embedding", List.of(index + 1.0, .5)));
                }
                byte[] response = json.writeValueAsBytes(Map.of("data", rows));
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
            }
        });
        fixture.start();
        String endpointRef = "SHENJI_TEST_HTTP_EMBEDDING_ENDPOINT";
        String credentialRef = "SHENJI_TEST_HTTP_EMBEDDING_CREDENTIAL";
        String propertiesName = "synthetic-embedding-fixture";
        KnowledgeService.Settings prior = knowledge.settings();
        environment.getPropertySources().addFirst(new MapPropertySource(propertiesName, Map.of(
                endpointRef, "http://127.0.0.1:" + fixture.getAddress().getPort() + "/v1/embeddings",
                credentialRef, "fixture-only")));
        try {
            var project = projects.create("HTTP 合成知识库", "");
            var library = knowledge.createLibrary(project.id(), "资料", "");
            Path source = Files.writeString(home.resolve("embedding-fixture.md"),
                    "合成关键词 " + "虚构证据段落。".repeat(130));
            var file = workspace.publish(project.id(), "嵌入测试.md", source, null);
            knowledge.configure(new KnowledgeService.Settings("http", "fixture", endpointRef, credentialRef, 4));
            var document = knowledge.ingest(project.id(), library.id(), file.id(), file.versionId());
            assertThat(document.embeddingStatus()).isEqualTo("indexed");
            assertThat(document.chunkCount()).isEqualTo(2);
            assertThat(calls.get(0).model()).isEqualTo("fixture");
            assertThat(calls.get(0).authorization()).isEqualTo("Bearer fixture-only");
            assertThat(calls.get(0).inputs()).hasSize(2);
            assertThat(calls.get(0).inputs().get(0)).startsWith("合成关键词");

            var changed = knowledge.configure(new KnowledgeService.Settings("http", "fixture-updated", endpointRef, null, 4));
            assertThat(changed.apiKeyEnv()).isEmpty();
            var before = knowledge.retrieve(project.id(), List.of(library.id()), "合成关键词", 1);
            assertThat(before.mode()).isEqualTo("lexical");
            assertThat(before.notice()).contains("当前模型");
            workspace.edit(project.id(), file.id(), file.versionId(), "未纳入知识库的新版本");
            var api = MockMvcBuilders.standaloneSetup(new KnowledgeController(knowledge)).build();
            api.perform(post("/api/v1/projects/{projectId}/knowledge/libraries/{libraryId}/documents/{documentId}/reindex",
                            project.id(), library.id(), document.id()))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.id").value(document.id()))
                    .andExpect(jsonPath("$.versionId").value(file.versionId()))
                    .andExpect(jsonPath("$.embeddingStatus").value("indexed"));
            var after = knowledge.retrieve(project.id(), List.of(library.id()), "合成关键词", 1);
            assertThat(after.mode()).isEqualTo("hybrid");
            assertThat(after.hits()).singleElement().satisfies(hit -> {
                assertThat(hit.documentId()).isEqualTo(document.id());
                assertThat(hit.versionId()).isEqualTo(file.versionId());
                assertThat(hit.sha256()).isEqualTo(file.sha256());
                assertThat(hit.excerpt()).startsWith("合成关键词").doesNotContain("新版本");
            });
            assertThat(calls.get(1)).isEqualTo(new CapturedEmbedding("fixture-updated", null, List.of("合成关键词")));
            assertThat(calls.get(2).inputs()).isEqualTo(calls.get(0).inputs());
            assertThat(calls.get(3)).isEqualTo(calls.get(1));

            online.set(false);
            assertThatThrownBy(() -> knowledge.reindex(project.id(), library.id(), document.id()))
                    .isInstanceOfSatisfying(ResponseStatusException.class,
                            error -> assertThat(error.getStatusCode().value()).isEqualTo(503));
            online.set(true);
            assertThat(knowledge.retrieve(project.id(), List.of(library.id()), "合成关键词", 1).mode()).isEqualTo("hybrid");
        } finally {
            knowledge.configure(prior);
            environment.getPropertySources().remove(propertiesName);
            fixture.stop(0);
        }
    }

    private record CapturedEmbedding(String model, String authorization, List<String> inputs) {}
}
