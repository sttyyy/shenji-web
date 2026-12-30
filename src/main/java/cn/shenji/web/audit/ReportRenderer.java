package cn.shenji.web.audit;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDType0Font;
import org.apache.poi.common.usermodel.fonts.FontGroup;
import org.apache.poi.sl.usermodel.TextParagraph.TextAlign;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellStyle;
import org.apache.poi.ss.usermodel.FillPatternType;
import org.apache.poi.ss.usermodel.IndexedColors;
import org.apache.poi.ss.util.CellRangeAddress;
import org.apache.poi.ss.util.WorkbookUtil;
import org.apache.poi.xslf.usermodel.XMLSlideShow;
import org.apache.poi.xslf.usermodel.XSLFSlide;
import org.apache.poi.xslf.usermodel.XSLFTextBox;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFRun;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

import java.awt.Color;
import java.awt.Dimension;
import java.awt.geom.Rectangle2D;
import java.io.IOException;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;

@Service
public class ReportRenderer {
    public record RenderedReport(String format, String fileName, String contentType, Path path) {}

    private static final Map<String, String> CONTENT_TYPES = Map.of(
            "xlsx", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
            "docx", "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
            "pptx", "application/vnd.openxmlformats-officedocument.presentationml.presentation",
            "pdf", "application/pdf",
            "html", "text/html; charset=UTF-8",
            "md", "text/markdown; charset=UTF-8",
            "json", "application/json");
    private static final Map<String, String> SUMMARY_LABELS = Map.ofEntries(
            Map.entry("date_window", "日期窗口（自然日）"),
            Map.entry("matched_rows", "已匹配明细行"), Map.entry("review_rows", "待复核明细行"),
            Map.entry("unmatched_rows", "未匹配明细行"),
            Map.entry("bank_matched", "已匹配流水编号数"), Map.entry("bank_review", "待复核流水编号数"),
            Map.entry("bank_unmatched", "未匹配流水编号数"),
            Map.entry("vch_matched", "已匹配凭证编号数"), Map.entry("vch_review", "待复核凭证编号数"),
            Map.entry("vch_unmatched", "未匹配凭证编号数"),
            Map.entry("bid_total", "招标合价"), Map.entry("settlement_total", "结算合价"),
            Map.entry("quantity_delta", "量差影响"), Map.entry("price_delta", "价差影响"),
            Map.entry("total_delta", "总差额"),
            Map.entry("duplicate_groups", "重复编号组数"), Map.entry("flagged_rows", "涉及行数"));
    private static final Color INK = new Color(0x183042);
    private static final Color ACCENT = new Color(0x176B5B);
    private static final String OFFICE_FONT = "Microsoft YaHei";
    private static final List<String> DEFAULT_CJK_FONTS = List.of(
            "C:/Windows/Fonts/simhei.ttf", "C:/Windows/Fonts/Deng.ttf", "C:/Windows/Fonts/NotoSansSC-VF.ttf",
            "/usr/share/fonts/truetype/noto/NotoSansSC-Regular.ttf",
            "/usr/share/fonts/truetype/noto/NotoSansSC-VF.ttf",
            "/usr/share/fonts/truetype/wqy/wqy-zenhei.ttf");

    private final ObjectMapper mapper;

    @Value("${shenji.audit.pdf-font:}")
    private String pdfFont = "";

    public ReportRenderer(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    public List<RenderedReport> render(AuditVerdict verdict, Collection<String> requestedFormats, Path outputDir)
            throws IOException {
        if (!verdict.ok()) {
            return List.of();
        }
        LinkedHashSet<String> formats = new LinkedHashSet<>();
        for (String requested : requestedFormats) {
            String format = requested.strip().toLowerCase(Locale.ROOT);
            if (!CONTENT_TYPES.containsKey(format)) {
                throw new IllegalArgumentException("不支持的交付格式：" + requested);
            }
            formats.add(format);
        }
        Files.createDirectories(outputDir);
        String baseName = switch (verdict.kind()) {
            case AuditEngine.BANK -> "银行流水对账结果";
            case AuditEngine.COST -> "工程造价偏差底稿";
            case AuditEngine.DUPLICATE -> "数据疑点核查结果";
            default -> {
                var specialist = cn.shenji.web.toolbox.SpecialistCatalog.find(verdict.kind());
                yield specialist == null ? "审计结果" : specialist.name().replaceAll("[\\\\/:*?\"<>|]", " ") + "底稿";
            }
        };
        List<RenderedReport> reports = new ArrayList<>();
        for (String format : formats) {
            String filename = baseName + "." + format;
            Path destination = outputDir.resolve(filename);
            Path temporary = Files.createTempFile(outputDir, ".report-", ".tmp");
            try {
                try (OutputStream out = Files.newOutputStream(temporary)) {
                    write(verdict, format, out);
                }
                try {
                    Files.move(temporary, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } catch (AtomicMoveNotSupportedException ex) {
                    Files.move(temporary, destination, StandardCopyOption.REPLACE_EXISTING);
                }
                reports.add(new RenderedReport(format, filename, CONTENT_TYPES.get(format), destination));
            } finally {
                Files.deleteIfExists(temporary);
            }
        }
        return List.copyOf(reports);
    }

    private void write(AuditVerdict verdict, String format, OutputStream out) throws IOException {
        switch (format) {
            case "xlsx" -> xlsx(verdict, out);
            case "docx" -> docx(verdict, out);
            case "pptx" -> pptx(verdict, out);
            case "pdf" -> pdf(verdict, out);
            case "html" -> out.write(html(verdict).getBytes(StandardCharsets.UTF_8));
            case "md" -> out.write(markdown(verdict).getBytes(StandardCharsets.UTF_8));
            case "json" -> mapper.writerWithDefaultPrettyPrinter().writeValue(out, verdict);
            default -> throw new IllegalArgumentException("不支持的交付格式：" + format);
        }
    }

    private List<String> columns(AuditVerdict verdict, List<Map<String, Object>> rows) {
        return switch (verdict.kind()) {
            case AuditEngine.BANK -> AuditEngine.BANK_COLUMNS;
            case AuditEngine.COST -> AuditEngine.COST_COLUMNS;
            case AuditEngine.DUPLICATE -> AuditEngine.DUPLICATE_COLUMNS;
            default -> rows.stream().flatMap(row -> row.keySet().stream()).distinct().toList();
        };
    }

    private void xlsx(AuditVerdict verdict, OutputStream out) throws IOException {
        try (var workbook = new XSSFWorkbook()) {
            CellStyle heading = workbook.createCellStyle();
            heading.setFillForegroundColor(IndexedColors.DARK_TEAL.getIndex());
            heading.setFillPattern(FillPatternType.SOLID_FOREGROUND);
            var headingFont = workbook.createFont();
            headingFont.setColor(IndexedColors.WHITE.getIndex());
            headingFont.setBold(true);
            heading.setFont(headingFont);

            CellStyle amount = workbook.createCellStyle();
            amount.setDataFormat(workbook.createDataFormat().getFormat("#,##0.00########"));
            for (var section : verdict.sections().entrySet()) {
                var sheet = workbook.createSheet(WorkbookUtil.createSafeSheetName(section.getKey()));
                var titleRow = sheet.createRow(0);
                List<String> columns = columns(verdict, section.getValue());
                for (int i = 0; i < columns.size(); i++) {
                    String column = columns.get(i);
                    Cell cell = titleRow.createCell(i);
                    cell.setCellValue(column);
                    cell.setCellStyle(heading);
                    int width = column.endsWith("原因") || column.endsWith("口径") ? 60 : 18;
                    sheet.setColumnWidth(i, width * 256);
                }
                int rowIndex = 1;
                for (Map<String, Object> item : section.getValue()) {
                    var dataRow = sheet.createRow(rowIndex++);
                    for (int i = 0; i < columns.size(); i++) {
                        Cell cell = dataRow.createCell(i);
                        Object value = item.get(columns.get(i));
                        if (value instanceof BigDecimal number && number.stripTrailingZeros().precision() <= 15
                                && Double.isFinite(number.doubleValue())) {
                            cell.setCellValue(number.doubleValue());
                            cell.setCellStyle(amount);
                        } else if (value instanceof Integer number) {
                            cell.setCellValue(number.doubleValue());
                        } else if (value instanceof Long number) {
                            cell.setCellValue(number.doubleValue());
                        } else {
                            cell.setCellValue(display(value));
                        }
                    }
                }
                sheet.createFreezePane(0, 1);
                if (!columns.isEmpty()) {
                    sheet.setAutoFilter(new CellRangeAddress(0, rowIndex - 1, 0, columns.size() - 1));
                }
            }
            workbook.write(out);
        }
    }

    private void docx(AuditVerdict verdict, OutputStream out) throws IOException {
        try (var document = new XWPFDocument()) {
            paragraph(document, verdict.title(), 24, true, ACCENT);
            paragraph(document, verdict.message(), 12, false, INK);
            paragraph(document, "运行摘要", 15, true, ACCENT);
            summaryLines(verdict).forEach(line -> paragraph(document, line, 11, false, INK));
            verdict.sections().forEach((section, records) -> {
                paragraph(document, section + "（" + records.size() + " 行）", 15, true, ACCENT);
                int index = 0;
                for (Map<String, Object> row : records) {
                    paragraph(document, "明细 " + ++index, 12, true, INK);
                    rowLines(row).forEach(line -> paragraph(document, line, 10, false, INK));
                }
            });
            document.write(out);
        }
    }

    private void paragraph(XWPFDocument document, String text, int size, boolean bold, Color color) {
        var paragraph = document.createParagraph();
        paragraph.setSpacingAfter(bold ? 105 : 25);
        if (bold) {
            paragraph.setKeepNext(true);
        }
        XWPFRun run = paragraph.createRun();
        run.setFontFamily(OFFICE_FONT);
        run.setFontFamily(OFFICE_FONT, XWPFRun.FontCharRange.eastAsia);
        run.setFontSize(size);
        run.setBold(bold);
        run.setColor("%02X%02X%02X".formatted(color.getRed(), color.getGreen(), color.getBlue()));
        run.setText(text);
    }

    private void pptx(AuditVerdict verdict, OutputStream out) throws IOException {
        try (var slides = new XMLSlideShow()) {
            slides.setPageSize(new Dimension(960, 540));
            List<String> intro = new ArrayList<>();
            intro.add(verdict.message());
            intro.addAll(summaryLines(verdict));
            slideGroup(slides, verdict.title(), intro);
            for (var section : verdict.sections().entrySet()) {
                if (section.getValue().isEmpty()) {
                    slideGroup(slides, section.getKey(), List.of("共 0 行"));
                    continue;
                }
                int rowNumber = 0;
                for (Map<String, Object> row : section.getValue()) {
                    slideGroup(slides, section.getKey() + " · 明细 " + ++rowNumber, rowLines(row));
                }
            }
            slides.write(out);
        }
    }

    private void slideGroup(XMLSlideShow show, String title, List<String> contents) {
        List<String> lines = contents.stream().flatMap(line -> wrapCharacters(line, 56).stream()).toList();
        for (int from = 0; from < Math.max(lines.size(), 1); from += 16) {
            XSLFSlide slide = show.createSlide();
            slide.getBackground().setFillColor(Color.WHITE);
            String heading = from == 0 ? title : title + "（续）";
            XSLFTextBox label = slide.createTextBox();
            label.setAnchor(new Rectangle2D.Double(48, 34, 864, 48));
            slideLine(label, heading, 29, true, ACCENT);
            XSLFTextBox body = slide.createTextBox();
            body.setAnchor(new Rectangle2D.Double(48, 102, 864, 390));
            for (int i = from; i < Math.min(from + 16, lines.size()); i++) {
                slideLine(body, lines.get(i), 15, false, INK);
            }
        }
    }

    private void slideLine(XSLFTextBox box, String text, double size, boolean bold, Color color) {
        var paragraph = box.addNewTextParagraph();
        paragraph.setTextAlign(TextAlign.LEFT);
        paragraph.setSpaceAfter(5.0);
        var run = paragraph.addNewTextRun();
        run.setFontFamily(OFFICE_FONT);
        run.setFontFamily(OFFICE_FONT, FontGroup.EAST_ASIAN);
        run.setFontSize(size);
        run.setBold(bold);
        run.setFontColor(color);
        run.setText(text);
    }

    private void pdf(AuditVerdict verdict, OutputStream out) throws IOException {
        try (PDDocument document = new PDDocument()) {
            PDType0Font font = loadPdfFont(document);
            List<PdfLine> lines = new ArrayList<>();
            lines.add(new PdfLine(verdict.title(), 23, ACCENT));
            lines.add(new PdfLine(verdict.message(), 11, INK));
            lines.add(new PdfLine("运行摘要", 15, ACCENT));
            summaryLines(verdict).forEach(line -> lines.add(new PdfLine(line, 11, INK)));
            verdict.sections().forEach((section, records) -> {
                lines.add(new PdfLine(section + "（" + records.size() + " 行）", 15, ACCENT));
                int number = 0;
                for (Map<String, Object> row : records) {
                    lines.add(new PdfLine("明细 " + ++number, 12, ACCENT));
                    rowLines(row).forEach(line -> lines.add(new PdfLine(line, 10, INK)));
                }
            });
            putPdfPages(document, font, lines);
            document.save(out);
        }
    }

    private PDType0Font loadPdfFont(PDDocument document) throws IOException {
        String environmentFont = System.getenv("SHENJI_PDF_FONT");
        String configured = pdfFont == null || pdfFont.isBlank() ? environmentFont : pdfFont;
        List<String> choices = configured == null || configured.isBlank() ? DEFAULT_CJK_FONTS : List.of(configured);
        IOException lastError = null;
        for (String candidate : choices) {
            Path path = Path.of(candidate);
            if (!Files.isRegularFile(path)) {
                continue;
            }
            try (var in = Files.newInputStream(path)) {
                PDType0Font font = PDType0Font.load(document, in, true);
                font.getStringWidth("审计");
                return font;
            } catch (IOException | IllegalArgumentException ex) {
                lastError = new IOException("字体不可用于简体中文 PDF：" + path, ex);
            }
        }
        throw new IOException("未找到可嵌入的简体中文 TrueType 字体，请配置 SHENJI_PDF_FONT。", lastError);
    }

    private void putPdfPages(PDDocument document, PDType0Font font, List<PdfLine> lines) throws IOException {
        final int margin = 45;
        final float contentWidth = PDRectangle.A4.getWidth() - margin * 2;
        List<PdfLine> page = new ArrayList<>();
        float height = 0;
        for (PdfLine line : lines) {
            for (String wrapped : wrapPdfLine(font, line.text, line.size, contentWidth)) {
                float lineHeight = line.size + 8;
                if (height + lineHeight > PDRectangle.A4.getHeight() - margin * 2) {
                    writePdfPage(document, font, page, margin);
                    page = new ArrayList<>();
                    height = 0;
                }
                page.add(new PdfLine(wrapped, line.size, line.color));
                height += lineHeight;
            }
        }
        if (!page.isEmpty()) {
            writePdfPage(document, font, page, margin);
        }
    }

    private void writePdfPage(PDDocument document, PDType0Font font, List<PdfLine> lines, int margin)
            throws IOException {
        PDPage page = new PDPage(PDRectangle.A4);
        document.addPage(page);
        float y = PDRectangle.A4.getHeight() - margin;
        try (var stream = new PDPageContentStream(document, page)) {
            for (PdfLine line : lines) {
                y -= line.size + 8;
                stream.beginText();
                stream.setFont(font, line.size);
                stream.setNonStrokingColor(line.color);
                stream.newLineAtOffset(margin, y);
                stream.showText(line.text);
                stream.endText();
            }
            stream.beginText();
            stream.setFont(font, 9);
            stream.setNonStrokingColor(INK);
            stream.newLineAtOffset(margin, 25);
            stream.showText(Integer.toString(document.getNumberOfPages()));
            stream.endText();
        }
    }

    private List<String> wrapPdfLine(PDType0Font font, String text, int size, float lineWidth) throws IOException {
        List<String> lines = new ArrayList<>();
        StringBuilder line = new StringBuilder();
        float used = 0;
        for (int offset = 0; offset < text.length();) {
            int codepoint = text.codePointAt(offset);
            offset += Character.charCount(codepoint);
            String glyph = Character.isISOControl(codepoint) ? " " : Character.toString(codepoint);
            float width;
            try {
                width = font.getStringWidth(glyph) * size / 1000;
            } catch (IllegalArgumentException unsupported) {
                glyph = "?";
                width = font.getStringWidth(glyph) * size / 1000;
            }
            if (!line.isEmpty() && used + width > lineWidth) {
                lines.add(line.toString());
                line.setLength(0);
                used = 0;
            }
            line.append(glyph);
            used += width;
        }
        lines.add(line.toString());
        return lines;
    }

    private List<String> wrapCharacters(String text, int limit) {
        List<String> lines = new ArrayList<>();
        StringBuilder line = new StringBuilder();
        int width = 0;
        for (int offset = 0; offset < text.length();) {
            int cp = text.codePointAt(offset);
            offset += Character.charCount(cp);
            if (cp == '\r') {
                continue;
            }
            int charWidth = cp < 128 ? 1 : 2;
            if (cp == '\n' || width + charWidth > limit) {
                lines.add(line.toString());
                line.setLength(0);
                width = 0;
            }
            if (cp != '\n') {
                line.appendCodePoint(cp);
                width += charWidth;
            }
        }
        lines.add(line.toString());
        return lines;
    }

    private String html(AuditVerdict verdict) {
        StringBuilder document = new StringBuilder("""
                <!doctype html>
                <html lang="zh-CN"><head><meta charset="UTF-8">
                <meta name="viewport" content="width=device-width, initial-scale=1">
                <style>
                *{box-sizing:border-box}
                body{max-width:1400px;margin:0 auto;padding:32px;color:#183042;background:#f8fafb;font:15px/1.65 system-ui,sans-serif}
                h1,h2{color:#176b5b;line-height:1.25}h1{margin:0}section{margin-top:28px}
                .metrics{display:flex;gap:8px 24px;flex-wrap:wrap;padding:0;list-style:none}
                .scroll{overflow:auto;border:1px solid #d9e3e8;border-radius:6px;background:white}
                table{border-collapse:collapse;width:100%}th,td{padding:9px 12px;text-align:left;border-bottom:1px solid #e4edf0;white-space:nowrap}
                th{color:white;background:#176b5b}.count{font-size:.8em;font-weight:normal}
                </style>
                """);
        document.append("<title>").append(escapeHtml(verdict.title())).append("</title></head><body><main>");
        document.append("<h1>").append(escapeHtml(verdict.title())).append("</h1><p>")
                .append(escapeHtml(verdict.message())).append("</p><section><h2>运行摘要</h2><ul class=\"metrics\">");
        summaryLines(verdict).forEach(summary -> document.append("<li>").append(escapeHtml(summary)).append("</li>"));
        document.append("</ul></section>");
        verdict.sections().forEach((section, records) -> {
            document.append("<section><h2>").append(escapeHtml(section)).append(" <span class=\"count\">")
                    .append(records.size()).append(" 行</span></h2><div class=\"scroll\"><table><thead><tr>");
            List<String> headers = columns(verdict, records);
            headers.forEach(column -> document.append("<th scope=\"col\">").append(escapeHtml(column)).append("</th>"));
            document.append("</tr></thead><tbody>");
            for (Map<String, Object> record : records) {
                document.append("<tr>");
                headers.forEach(column -> document.append("<td>").append(escapeHtml(display(record.get(column)))).append("</td>"));
                document.append("</tr>");
            }
            document.append("</tbody></table></div></section>");
        });
        return document.append("</main></body></html>").toString();
    }

    private String markdown(AuditVerdict verdict) {
        StringBuilder document = new StringBuilder("# ").append(markdownText(verdict.title())).append("\n\n")
                .append(markdownText(verdict.message())).append("\n\n## 运行摘要\n\n");
        summaryLines(verdict).forEach(line -> document.append("- ").append(markdownText(line)).append('\n'));
        verdict.sections().forEach((section, records) -> {
            document.append("\n## ").append(markdownText(section)).append("（").append(records.size()).append(" 行）\n\n");
            List<String> headers = columns(verdict, records);
            markdownRow(document, headers);
            markdownRow(document, headers.stream().map(column -> "---").toList());
            records.forEach(record -> markdownRow(document, headers.stream().map(column -> display(record.get(column))).toList()));
        });
        return document.toString();
    }

    private void markdownRow(StringBuilder document, List<String> values) {
        document.append('|');
        values.forEach(value -> document.append(' ').append(markdownText(value)).append(" |"));
        document.append('\n');
    }

    private List<String> summaryLines(AuditVerdict verdict) {
        return verdict.summary().entrySet().stream()
                .map(entry -> SUMMARY_LABELS.getOrDefault(entry.getKey(), entry.getKey()) + "：" + display(entry.getValue()))
                .toList();
    }

    private List<String> rowLines(Map<String, Object> row) {
        List<String> lines = new ArrayList<>();
        row.forEach((field, value) -> {
            if (!display(value).isBlank()) {
                lines.add(field + "：" + display(value));
            }
        });
        return lines;
    }

    private static String escapeHtml(String value) {
        return value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
                .replace("'", "&#39;");
    }

    private static String markdownText(String value) {
        return escapeHtml(value).replace("\\", "\\\\").replace("|", "\\|").replace("\r\n", " ")
                .replace("\n", " ").replace("\r", " ");
    }

    private static String display(Object value) {
        if (value instanceof BigDecimal number) {
            return number.toPlainString();
        }
        return value == null ? "" : value.toString();
    }

    private record PdfLine(String text, int size, Color color) {}
}
