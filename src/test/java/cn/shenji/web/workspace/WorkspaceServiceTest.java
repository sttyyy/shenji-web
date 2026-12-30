package cn.shenji.web.workspace;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.server.ResponseStatusException;
import org.sqlite.SQLiteConfig;
import org.sqlite.SQLiteDataSource;

class WorkspaceServiceTest {
    @TempDir
    Path home;

    private WorkspaceService workspace;

    @BeforeEach
    void setUp() {
        var config = new SQLiteConfig();
        config.enforceForeignKeys(true);
        config.setBusyTimeout(10_000);
        config.setTransactionMode(SQLiteConfig.TransactionMode.IMMEDIATE);
        var dataSource = new SQLiteDataSource(config);
        dataSource.setUrl("jdbc:sqlite:" + home.resolve("workspace-test.sqlite"));
        var jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("CREATE TABLE projects (id TEXT PRIMARY KEY)");
        jdbc.update("INSERT INTO projects(id) VALUES (?), (?)", "project-one", "project-two");
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V2__workspace.sql")).execute(dataSource);
        workspace = new WorkspaceService(jdbc, new JdbcTransactionManager(dataSource), new WorkspaceBlobStore(home.toString()));
    }

    @Test
    void preservesChineseHierarchyAndEnforcesPortablePaths() throws Exception {
        var first = workspace.upload("project-one", "银行资料/第一期/V001.txt", file("V001.txt", "测试原文"));
        var second = workspace.upload("project-one", "银行资料/第一期/来源.txt", file("来源.txt", "另一凭证"));

        assertThat(workspace.tree("project-one")).extracting(WorkspaceService.Entry::path).containsExactly(
                "银行资料", "银行资料/第一期", "银行资料/第一期/V001.txt", "银行资料/第一期/来源.txt");
        assertThat(first.version()).isEqualTo(1);
        assertThat(first.sha256()).matches("[a-f0-9]{64}");
        assertThat(Files.readString(workspace.stage("project-one", first.id(), null))).isEqualTo("测试原文");
        assertThat(second.id()).isNotEqualTo(first.id());
        assertThatThrownBy(() -> workspace.upload("project-one", "银行资料/第一期/v001.TXT", file("v001.TXT", "冲突")))
                .isInstanceOfSatisfying(ResponseStatusException.class, error -> assertThat(error.getStatusCode().value()).isEqualTo(409));
        for (String badPath : List.of("../目录.txt", "C:\\目录.txt", "/绝对地址.txt", "目录/CON.txt", "目录/结尾.", "目录//异常.txt")) {
            assertThatThrownBy(() -> workspace.upload("project-one", badPath, file("附件.txt", "无效")))
                    .isInstanceOfSatisfying(ResponseStatusException.class, error -> assertThat(error.getStatusCode().value()).isEqualTo(400));
        }
    }

    @Test
    void retainsVersionContentAndRejectsAStaleEdit() throws Exception {
        var original = workspace.upload("project-one", null, file("审计记录.md", "核对通过\n第一版\n"));
        var updated = workspace.edit("project-one", original.id(), original.versionId(), "核对通过\n第二版\n");
        assertThat(updated.id()).isEqualTo(original.id());
        assertThat(updated.version()).isEqualTo(2);
        assertThat(workspace.versions("project-one", original.id())).extracting(WorkspaceService.Version::id)
                .containsExactly(updated.versionId(), original.versionId());
        assertThat(workspace.preview("project-one", original.id(), original.versionId()).text()).isEqualTo("核对通过\n第一版\n");
        assertThat(workspace.diff("project-one", original.id(), original.versionId(), updated.versionId()).lines())
                .contains(new WorkspaceDiff.Line("remove", "第一版", 2, null), new WorkspaceDiff.Line("add", "第二版", null, 2));
        assertThat(workspace.edit("project-one", original.id(), updated.versionId(), "核对通过\n第二版\n").versionId())
                .isEqualTo(updated.versionId());
        assertThatThrownBy(() -> workspace.edit("project-one", original.id(), original.versionId(), "旧窗口修改"))
                .isInstanceOfSatisfying(ResponseStatusException.class, error -> assertThat(error.getStatusCode().value()).isEqualTo(412));
        assertThat(workspace.preview("project-one", original.id(), null).text()).isEqualTo("核对通过\n第二版\n");
    }

    @Test
    void serializesTwoEditsFromTheSameBaseVersion() throws Exception {
        var original = workspace.upload("project-one", null, file("测试.txt", "基准版本"));
        var start = new CountDownLatch(1);
        var executor = Executors.newFixedThreadPool(2);
        try {
            Callable<Integer> edit = () -> {
                start.await();
                try {
                    workspace.edit("project-one", original.id(), original.versionId(), "并发编辑");
                    return 200;
                } catch (ResponseStatusException error) {
                    return error.getStatusCode().value();
                }
            };
            var first = executor.submit(edit);
            var second = executor.submit(edit);
            start.countDown();
            assertThat(List.of(first.get(5, TimeUnit.SECONDS), second.get(5, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(200, 412);
            assertThat(workspace.versions("project-one", original.id())).hasSize(2);
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void movesAndRestoresDirectoryWithoutLosingFileIdentity() throws Exception {
        var note = workspace.upload("project-one", "源资料/清单.txt", file("清单.txt", "凭证汇总"));
        var sibling = workspace.createFolder("project-one", "源资料0");
        var originalFolder = workspace.tree("project-one").get(0);

        var moved = workspace.move("project-one", originalFolder.id(), "审计/归档");
        assertThat(moved.id()).isEqualTo(originalFolder.id());
        assertThat(workspace.preview("project-one", note.id(), null).path()).isEqualTo("审计/归档/清单.txt");
        assertThat(workspace.resolveVersion("project-one", note.id(), note.versionId()).path()).isEqualTo("源资料/清单.txt");
        assertThat(workspace.tree("project-one")).contains(sibling);

        workspace.remove("project-one", originalFolder.id());
        assertThat(workspace.trash("project-one")).extracting(WorkspaceService.Entry::id).containsExactly(originalFolder.id());
        assertThat(workspace.tree("project-one")).extracting(WorkspaceService.Entry::id).doesNotContain(note.id());
        assertThat(workspace.preview("project-one", note.id(), note.versionId()).text()).isEqualTo("凭证汇总");
        assertThat(workspace.restore("project-one", originalFolder.id()).id()).isEqualTo(originalFolder.id());
        assertThat(workspace.preview("project-one", note.id(), null).text()).isEqualTo("凭证汇总");
    }

    @Test
    void publishesIdempotentlyAndKeepsProjectScope() throws Exception {
        Path source = home.resolve("底稿.md");
        Files.writeString(source, "审计底稿");
        var first = workspace.publish("project-one", "本轮产物/底稿.md", source, "run-1");
        var second = workspace.publish("project-one", "本轮产物/底稿.md", source, "run-1");
        assertThat(second.id()).isEqualTo(first.id());
        assertThat(second.versionId()).isEqualTo(first.versionId());
        assertThat(workspace.resolveVersion("project-one", first.id(), first.versionId()).sourceRunId()).isEqualTo("run-1");
        assertThat(workspace.tree("project-two")).isEmpty();
        assertThatThrownBy(() -> workspace.stage("project-two", first.id(), first.versionId()))
                .isInstanceOfSatisfying(ResponseStatusException.class, error -> assertThat(error.getStatusCode().value()).isEqualTo(404));
    }

    @Test
    void acceptsMultipartAndQuotedVersionPreconditionsThroughMvc() throws Exception {
        var mvc = MockMvcBuilders.standaloneSetup(new WorkspaceController(workspace)).build();
        String base = "/api/v1/projects/project-one/workspace";
        mvc.perform(multipart(base + "/files").file(file("记录.md", "初始内容")).param("path", "底稿/记录.md"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.path").value("底稿/记录.md"));

        var entry = workspace.tree("project-one").get(1);
        String filePath = base + "/files/" + entry.id();
        String versionTag = '"' + entry.versionId() + '"';
        mvc.perform(get(filePath + "/preview"))
                .andExpect(header().string(HttpHeaders.ETAG, versionTag))
                .andExpect(jsonPath("$.text").value("初始内容"));
        mvc.perform(put(filePath + "/content").contentType(MediaType.APPLICATION_JSON)
                        .header(HttpHeaders.IF_MATCH, versionTag).content("{\"text\":\"更新\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.version").value(2));
        mvc.perform(put(filePath + "/content").contentType(MediaType.APPLICATION_JSON)
                        .header(HttpHeaders.IF_MATCH, versionTag).content("{\"text\":\"过期\"}"))
                .andExpect(status().isPreconditionFailed());
        mvc.perform(get(filePath + "/download").param("versionId", entry.versionId()))
                .andExpect(status().isOk())
                .andExpect(header().exists(HttpHeaders.CONTENT_DISPOSITION));
    }

    @Test
    void editsAnExactWordParagraphAsANewDocxVersion() throws Exception {
        byte[] original;
        try (var document = new XWPFDocument(); var output = new ByteArrayOutputStream()) {
            var target = document.createParagraph();
            var label = target.createRun();
            label.setBold(true);
            label.setText("业务");
            var detail = target.createRun();
            detail.setItalic(true);
            detail.setText("原文");
            document.createParagraph().createRun().setText("其他段落");
            document.createTable().getRow(0).getCell(0).setText("保留表格");
            var complex = document.createParagraph().createRun();
            complex.setText("不可直接编辑");
            complex.addBreak();
            document.write(output);
            original = output.toByteArray();
        }
        var item = workspace.upload("project-one", null, new MockMultipartFile("file", "原文.docx", WorkspaceOffice.DOCX, original));
        var mvc = MockMvcBuilders.standaloneSetup(new WorkspaceController(workspace)).build();
        String endpoint = "/api/v1/projects/project-one/workspace/files/" + item.id();
        mvc.perform(get(endpoint + "/preview")).andExpect(status().isOk())
                .andExpect(jsonPath("$.paragraphs[0].text").value("业务原文"))
                .andExpect(jsonPath("$.paragraphs[0].editable").value(true))
                .andExpect(jsonPath("$.paragraphs[2].editable").value(false));
        mvc.perform(put(endpoint + "/paragraph").contentType(MediaType.APPLICATION_JSON)
                        .header(HttpHeaders.IF_MATCH, '"' + item.versionId() + '"')
                        .content("{\"index\":0,\"text\":\"业务修订📝\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.version").value(2));

        var revision = workspace.preview("project-one", item.id(), null);
        assertThat(revision.paragraphs().get(0).text()).isEqualTo("业务修订📝");
        mvc.perform(get(endpoint + "/diff").param("fromVersionId", item.versionId()).param("toVersionId", revision.versionId()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.changed").value(true))
                .andExpect(jsonPath("$.limited").value(false))
                .andExpect(jsonPath("$.lines[0].type").value("remove"))
                .andExpect(jsonPath("$.lines[0].line").value("业务原文"))
                .andExpect(jsonPath("$.lines[1].type").value("add"))
                .andExpect(jsonPath("$.lines[1].line").value("业务修订📝"));
        assertThat(Files.readAllBytes(workspace.stage("project-one", item.id(), item.versionId()))).isEqualTo(original);
        try (var input = Files.newInputStream(workspace.stage("project-one", item.id(), null));
             var edited = new XWPFDocument(input)) {
            var target = edited.getParagraphs().get(0);
            assertThat(target.getRuns().get(0).isBold()).isTrue();
            assertThat(target.getRuns().get(0).getText(0)).isEqualTo("业务");
            assertThat(target.getRuns().get(1).isItalic()).isTrue();
            assertThat(target.getRuns().get(1).getText(0)).isEqualTo("修订📝");
            assertThat(edited.getParagraphs().get(1).getText()).isEqualTo("其他段落");
            assertThat(edited.getTables().get(0).getRow(0).getCell(0).getText()).isEqualTo("保留表格");
        }
        assertThatThrownBy(() -> workspace.editParagraph("project-one", item.id(), item.versionId(), 1, "过期修改"))
                .isInstanceOfSatisfying(ResponseStatusException.class, error -> assertThat(error.getStatusCode().value()).isEqualTo(412));
        assertThat(workspace.versions("project-one", item.id())).hasSize(2);
    }

    @Test
    void previewsWorkbookRowsAndCachedFormulaValuesWithoutEditing() throws Exception {
        byte[] bytes;
        try (var workbook = new XSSFWorkbook(); var output = new ByteArrayOutputStream()) {
            var sheet = workbook.createSheet("流水明细");
            var row = sheet.createRow(0);
            row.createCell(0).setCellValue("金额");
            row.createCell(1).setCellFormula("1+2");
            row.createCell(13).setCellValue("预览外的列");
            sheet.createRow(20).createCell(0).setCellValue("预览外的行");
            workbook.getCreationHelper().createFormulaEvaluator().evaluateAll();
            workbook.write(output);
            bytes = output.toByteArray();
        }
        var item = workspace.upload("project-one", null, new MockMultipartFile("file", "流水.xlsx", WorkspaceOffice.XLSX, bytes));
        var preview = workspace.preview("project-one", item.id(), null);
        assertThat(preview.editable()).isFalse();
        assertThat(preview.truncated()).isTrue();
        assertThat(preview.sheets()).hasSize(1);
        var sheet = preview.sheets().get(0);
        assertThat(sheet.name()).isEqualTo("流水明细");
        assertThat(sheet.rows()).hasSize(20);
        assertThat(sheet.rows().get(0)).hasSize(12).startsWith("金额", "3");
    }

    @Test
    void extractsReadOnlyPdfText() throws Exception {
        byte[] bytes;
        try (var document = new PDDocument(); var output = new ByteArrayOutputStream()) {
            var page = new PDPage();
            document.addPage(page);
            try (var content = new PDPageContentStream(document, page)) {
                content.beginText();
                content.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 12);
                content.newLineAtOffset(32, 612);
                content.showText("Audit evidence");
                content.endText();
            }
            document.save(output);
            bytes = output.toByteArray();
        }
        var item = workspace.upload("project-one", null, new MockMultipartFile("file", "证据.pdf", WorkspaceOffice.PDF, bytes));
        var preview = workspace.preview("project-one", item.id(), null);
        assertThat(preview.text()).contains("Audit evidence");
        assertThat(preview.editable()).isFalse();
    }

    private static MockMultipartFile file(String name, String content) {
        return new MockMultipartFile("file", name, "text/plain", content.getBytes(StandardCharsets.UTF_8));
    }
}
