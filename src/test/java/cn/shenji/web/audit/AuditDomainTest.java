package cn.shenji.web.audit;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.poi.ss.usermodel.WorkbookFactory;
import org.apache.poi.xslf.usermodel.XMLSlideShow;
import org.apache.poi.xslf.usermodel.XSLFTextShape;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.Normalizer;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class AuditDomainTest {
    private static final Path FIXTURES = Path.of("src", "test", "resources", "fixtures",
            "bank-reconciliation");
    private static final List<String> FORMATS = List.of("xlsx", "docx", "pptx", "pdf", "html", "md", "json");

    @TempDir
    Path temporary;

    private final AuditEngine engine = new AuditEngine();
    private final JsonMapper mapper = JsonMapper.builder().build();
    private final ReportRenderer renderer = new ReportRenderer(mapper);

    @Test
    void reconcilesGoldenFixtureAndKeepsPhysicalSourceRows() throws IOException {
        AuditVerdict verdict = sample();
        assertTrue(verdict.ok());
        assertEquals(5, verdict.summary().get("matched_rows"));
        assertEquals(3, verdict.summary().get("review_rows"));
        assertEquals(4, verdict.summary().get("unmatched_rows"));
        assertEquals(4, verdict.summary().get("bank_matched"));
        assertEquals(2, verdict.summary().get("bank_review"));
        assertEquals(2, verdict.summary().get("bank_unmatched"));
        assertEquals(5, verdict.summary().get("vch_matched"));
        assertEquals(3, verdict.summary().get("vch_review"));
        assertEquals(2, verdict.summary().get("vch_unmatched"));

        List<Map<String, Object>> matched = verdict.sections().get(AuditEngine.MATCHED);
        List<Map<String, Object>> split = matched.stream().filter(row -> "B003".equals(row.get("流水编号"))).toList();
        assertEquals(List.of("V003", "V004"), split.stream().map(row -> row.get("凭证编号")).toList());
        assertEquals(List.of(4, 5), split.stream().map(row -> row.get("凭证原始行号")).toList());
        assertEquals("01-银行流水.xlsx", split.get(0).get("流水源文件"));
        assertEquals("02-记账凭证.xlsx", split.get(0).get("凭证源文件"));
        assertEquals(4, split.get(0).get("流水原始行号"));
        assertFalse(split.get(0).get("凭证源工作表").toString().isBlank());
        assertTrue(matched.stream().anyMatch(row -> "B007".equals(row.get("流水编号"))
                && Long.valueOf(2).equals(row.get("日期差（天）"))));
        assertTrue(verdict.sections().get(AuditEngine.REVIEW).stream().anyMatch(row -> "B005".equals(row.get("流水编号"))
                && new BigDecimal("0.50").equals(row.get("差额（流水-凭证）"))));
    }

    @Test
    void reportsActualMissingColumnAndDoesNotCreateReports() throws IOException {
        Path hashed = temporary.resolve("staged-upload-sha256");
        Files.copy(FIXTURES.resolve("03-记账凭证-缺金额列.xlsx"), hashed);
        AuditVerdict invalid = engine.reconcile(FIXTURES.resolve("01-银行流水.xlsx"), hashed, 2,
                "银行导出.xlsx", "实际上传-缺金额.xlsx");
        assertFalse(invalid.ok());
        assertTrue(invalid.message().contains("实际上传-缺金额.xlsx"));
        assertEquals(List.of("金额"), invalid.summary().get("missing_columns"));
        Path output = temporary.resolve("reports");
        assertTrue(renderer.render(invalid, FORMATS, output).isEmpty());
        assertFalse(Files.exists(output));
    }

    @Test
    void zeroDayWindowOnlyMatchesSameDay() throws IOException {
        AuditVerdict verdict = engine.reconcile(FIXTURES.resolve("01-银行流水.xlsx"),
                FIXTURES.resolve("02-记账凭证.xlsx"), 0);
        assertTrue(verdict.ok());
        assertTrue(verdict.sections().get(AuditEngine.UNMATCHED).stream()
                .anyMatch(row -> "B007".equals(row.get("流水编号"))));
    }

    @Test
    void computesDeterministicCostDecomposition() {
        AuditVerdict verdict = engine.costDelta(new BigDecimal("100"), new BigDecimal("50"),
                new BigDecimal("120"), new BigDecimal("55"));
        assertTrue(verdict.ok());
        assertEquals(new BigDecimal("1600"), verdict.summary().get("total_delta"));
        assertEquals(new BigDecimal("1000"), verdict.summary().get("quantity_delta"));
        assertEquals(new BigDecimal("600"), verdict.summary().get("price_delta"));
    }

    @Test
    void flagsDuplicateVoucherRowsAsReviewableEvidence() throws IOException {
        Path file = temporary.resolve("synthetic-workbook");
        try (var workbook = new XSSFWorkbook(); var out = Files.newOutputStream(file)) {
            var sheet = workbook.createSheet("测试凭证");
            sheet.createRow(0).createCell(0).setCellValue("凭证编号");
            sheet.createRow(1).createCell(0).setCellValue("F001");
            sheet.createRow(2).createCell(0).setCellValue("F002");
            sheet.createRow(4).createCell(0).setCellValue("F001");
            workbook.write(out);
        }
        AuditVerdict verdict = engine.findDuplicateVouchers(file, "虚构凭证.xlsx");
        assertTrue(verdict.ok());
        assertEquals(1, verdict.summary().get("duplicate_groups"));
        assertEquals(2, verdict.summary().get("flagged_rows"));
        var lines = verdict.sections().get("重复凭证线索");
        assertEquals(List.of(2, 5), lines.stream().map(line -> line.get("原始行号")).toList());
        assertTrue(lines.stream().allMatch(line -> "虚构凭证.xlsx".equals(line.get("源文件"))));
    }

    @Test
    void readsCsvFromBlobsAndKeepsPhysicalSourceLines() throws IOException {
        Path file = temporary.resolve("content-addressed-blob");
        String csv = "凭证编号,摘要\r\nV001,\"跨两行,说明\r\n第二行\"\r\n\r\nV001,另一条分录\r\nV002,正常分录\r\n";
        Files.writeString(file, "\uFEFF" + csv);
        AuditVerdict verdict = engine.findDuplicateVouchers(file, "重复凭证.csv");
        assertTrue(verdict.ok());
        assertEquals(1, verdict.summary().get("duplicate_groups"));
        assertEquals(List.of(2, 5), verdict.sections().get("重复凭证线索").stream()
                .map(line -> line.get("原始行号")).toList());

        Files.writeString(file, csv, java.nio.charset.Charset.forName("GB18030"));
        assertEquals(verdict, engine.findDuplicateVouchers(file, "重复凭证.csv"));
    }

    @Test
    void reportsMalformedCsvAsBusinessInputProblem() throws IOException {
        Path file = temporary.resolve("malformed.csv");
        Files.writeString(file, "凭证编号,摘要\nV001,\"未闭合的内容");
        AuditVerdict verdict = engine.findDuplicateVouchers(file);
        assertFalse(verdict.ok());
        assertTrue(verdict.message().contains("检查 CSV 格式"));
    }

    @Test
    void generatesAndReopensNativeOfficeTextAndJsonFormats() throws IOException {
        var reports = renderer.render(sample(), List.of("xlsx", "docx", "pptx", "html", "md", "json"), temporary);
        assertEquals(6, reports.size());
        for (ReportRenderer.RenderedReport report : reports) {
            assertTrue(Files.size(report.path()) > 100);
            switch (report.format()) {
                case "xlsx" -> {
                    try (var input = Files.newInputStream(report.path()); var workbook = WorkbookFactory.create(input)) {
                        assertEquals(3, workbook.getNumberOfSheets());
                        assertEquals(5, workbook.getSheet(AuditEngine.MATCHED).getLastRowNum());
                        assertEquals(3, workbook.getSheet(AuditEngine.REVIEW).getLastRowNum());
                        assertEquals(4, workbook.getSheet(AuditEngine.UNMATCHED).getLastRowNum());
                    }
                }
                case "docx" -> {
                    try (var input = Files.newInputStream(report.path()); var document = new XWPFDocument(input)) {
                        assertEquals("银行流水对账", document.getParagraphs().get(0).getText());
                        assertTrue(document.getParagraphs().stream().anyMatch(p -> p.getText().contains("V004")));
                    }
                }
                case "pptx" -> {
                    try (var input = Files.newInputStream(report.path()); var presentation = new XMLSlideShow(input)) {
                        assertTrue(presentation.getSlides().size() > 4);
                        assertTrue(presentation.getSlides().get(0).getShapes().stream()
                                .filter(XSLFTextShape.class::isInstance).map(XSLFTextShape.class::cast)
                                .anyMatch(shape -> shape.getText().contains("银行流水对账")));
                    }
                }
                case "html" -> assertTrue(Files.readString(report.path()).contains("<!doctype html>"));
                case "md" -> assertTrue(Files.readString(report.path()).contains("## 已匹配（5 行）"));
                case "json" -> assertEquals(5, mapper.readTree(report.path().toFile()).path("summary").path("matched_rows").asInt());
                default -> throw new AssertionError("Unrecognized report format " + report.format());
            }
        }
    }

    @Test
    void embedsReadableChineseFontInPdf() throws IOException {
        assumeTrue(System.getenv("SHENJI_PDF_FONT") != null
                || Files.isRegularFile(Path.of("C:/Windows/Fonts/simhei.ttf"))
                || Files.isRegularFile(Path.of("C:/Windows/Fonts/Deng.ttf"))
                || Files.isRegularFile(Path.of("/usr/share/fonts/truetype/noto/NotoSansSC-Regular.ttf")),
                "requires a local Chinese TrueType font");
        var report = renderer.render(sample(), List.of("pdf"), temporary).get(0);
        try (var pdf = Loader.loadPDF(report.path().toFile())) {
            String text = new PDFTextStripper().getText(pdf);
            String searchable = Normalizer.normalize(text, Normalizer.Form.NFKC).replaceAll("\\s+", "");
            assertTrue(searchable.contains("银行流水对账"), () -> text.substring(0, Math.min(240, text.length())));
            assertTrue(searchable.contains("流水源文件"));
            assertTrue(text.contains("V004"));
            assertTrue(pdf.getNumberOfPages() > 1);
            var resources = pdf.getPage(0).getResources();
            assertTrue(resources.getFont(resources.getFontNames().iterator().next()).isEmbedded());
            assertNotNull(new PDFRenderer(pdf).renderImageWithDPI(0, 72));
        }
    }

    private AuditVerdict sample() throws IOException {
        return engine.reconcile(FIXTURES.resolve("01-银行流水.xlsx"), FIXTURES.resolve("02-记账凭证.xlsx"), 2);
    }
}
