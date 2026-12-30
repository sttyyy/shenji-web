package cn.shenji.web.workspace;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.usermodel.WorkbookFactory;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.apache.poi.xwpf.usermodel.XWPFRun;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import org.w3c.dom.Node;

final class WorkspaceOffice {
    static final String DOCX = "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
    static final String XLSX = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
    static final String XLS = "application/vnd.ms-excel";
    static final String PDF = "application/pdf";
    static final long MAX_BYTES = 8L * 1024 * 1024;

    private static final int MAX_PARAGRAPHS = 80;
    private static final int MAX_PARAGRAPH_CHARS = 4000;
    private static final int MAX_SHEETS = 4;
    private static final int MAX_ROWS = 20;
    private static final int MAX_COLUMNS = 12;
    private static final int MAX_CELL_CHARS = 240;
    private static final int MAX_PDF_PAGES = 8;
    private static final int MAX_PDF_CHARS = 32_000;
    private static final String WORD_NAMESPACE = "http://schemas.openxmlformats.org/wordprocessingml/2006/main";
    private static final Set<String> PLAIN_PARAGRAPH = Set.of("pPr", "r");
    private static final Set<String> PLAIN_RUN = Set.of("rPr", "t");

    private WorkspaceOffice() {}

    static boolean supported(String mimeType) {
        return DOCX.equals(mimeType) || XLSX.equals(mimeType) || XLS.equals(mimeType) || PDF.equals(mimeType);
    }

    static OfficePreview preview(String mimeType, Path source, long size) {
        if (size > MAX_BYTES) {
            return OfficePreview.unavailable("文件超过 8 MiB 预览范围，请下载查看");
        }
        try {
            return switch (mimeType) {
                case DOCX -> previewDocument(source);
                case XLSX, XLS -> previewWorkbook(source);
                case PDF -> previewPdf(source);
                default -> OfficePreview.unavailable("此文件格式可下载查看");
            };
        } catch (IOException | RuntimeException failure) {
            return OfficePreview.unavailable("无法生成此文件的预览，请下载后查看");
        }
    }

    static OfficePreview previewDocument(Path source) throws IOException {
        try (var input = Files.newInputStream(source); var document = new XWPFDocument(input)) {
            List<XWPFParagraph> paragraphs = document.getParagraphs();
            List<Paragraph> result = new ArrayList<>();
            boolean truncated = paragraphs.size() > MAX_PARAGRAPHS;
            for (int index = 0; index < Math.min(paragraphs.size(), MAX_PARAGRAPHS); index++) {
                XWPFParagraph paragraph = paragraphs.get(index);
                String text = paragraph.getText();
                boolean fullText = text.length() <= MAX_PARAGRAPH_CHARS;
                truncated |= !fullText;
                result.add(new Paragraph(index, shorten(text, MAX_PARAGRAPH_CHARS), fullText && canEdit(paragraph)));
            }
            return new OfficePreview(null, List.copyOf(result), List.of(), truncated,
                    "预览文档正文段落。表格、图片和特殊内容可下载查看");
        }
    }

    private static OfficePreview previewWorkbook(Path source) throws IOException {
        try (var workbook = WorkbookFactory.create(source.toFile(), null, true)) {
            DataFormatter formatter = new DataFormatter(Locale.SIMPLIFIED_CHINESE);
            formatter.setUseCachedValuesForFormulaCells(true);
            List<Sheet> result = new ArrayList<>();
            boolean truncated = workbook.getNumberOfSheets() > MAX_SHEETS;
            for (int index = 0; index < Math.min(workbook.getNumberOfSheets(), MAX_SHEETS); index++) {
                if (workbook.isSheetHidden(index) || workbook.isSheetVeryHidden(index)) {
                    truncated = true;
                    continue;
                }
                var sheet = workbook.getSheetAt(index);
                List<List<String>> rows = new ArrayList<>();
                boolean sheetTruncated = sheet.getLastRowNum() >= MAX_ROWS;
                for (int rowIndex = 0; rowIndex <= Math.min(sheet.getLastRowNum(), MAX_ROWS - 1); rowIndex++) {
                    var row = sheet.getRow(rowIndex);
                    if (row == null) {
                        rows.add(List.of());
                        continue;
                    }
                    List<String> cells = new ArrayList<>();
                    sheetTruncated |= row.getLastCellNum() > MAX_COLUMNS;
                    for (int column = 0; column < Math.min(row.getLastCellNum(), MAX_COLUMNS); column++) {
                        String cell = formatter.formatCellValue(row.getCell(column));
                        sheetTruncated |= cell.length() > MAX_CELL_CHARS;
                        cells.add(shorten(cell, MAX_CELL_CHARS));
                    }
                    rows.add(List.copyOf(cells));
                }
                truncated |= sheetTruncated;
                result.add(new Sheet(sheet.getSheetName(), List.copyOf(rows), sheetTruncated));
            }
            return new OfficePreview(null, List.of(), List.copyOf(result), truncated,
                    "预览前 4 张工作表、每表至多 20 行及 12 列，公式显示保存时的缓存值");
        }
    }

    private static OfficePreview previewPdf(Path source) throws IOException {
        try (var document = Loader.loadPDF(source.toFile())) {
            var reader = new PDFTextStripper();
            reader.setEndPage(MAX_PDF_PAGES);
            String text = reader.getText(document);
            boolean truncated = document.getNumberOfPages() > MAX_PDF_PAGES || text.length() > MAX_PDF_CHARS;
            String notice = text.isBlank() ? "前 8 页无可提取文本，请下载查看原件" : "只读文本预览，范围为前 8 页";
            return new OfficePreview(shorten(text, MAX_PDF_CHARS), List.of(), List.of(), truncated, notice);
        }
    }

    static byte[] editDocument(Path source, Integer index, String replacement) {
        if (index == null || index < 0 || index >= MAX_PARAGRAPHS || replacement == null
                || replacement.length() > MAX_PARAGRAPH_CHARS || replacement.codePoints().anyMatch(WorkspaceOffice::invalidXmlText)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请输入有效段落索引及不含换行的文本，最多 4,000 字符");
        }
        try (var input = Files.newInputStream(source); var document = new XWPFDocument(input)) {
            List<XWPFParagraph> paragraphs = document.getParagraphs();
            if (index >= paragraphs.size()) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, "DOCX 段落不存在");
            }
            XWPFParagraph paragraph = paragraphs.get(index);
            String existing = paragraph.getText();
            if (existing.length() > MAX_PARAGRAPH_CHARS || !canEdit(paragraph)) {
                throw new ResponseStatusException(HttpStatus.UNSUPPORTED_MEDIA_TYPE,
                        "该段落含特殊内容或超出长度范围，请下载后在 Word 中编辑");
            }
            if (existing.equals(replacement)) {
                return null;
            }
            replaceText(paragraph, existing, replacement);
            var output = new ByteArrayOutputStream();
            document.write(output);
            return output.toByteArray();
        } catch (ResponseStatusException failure) {
            throw failure;
        } catch (IOException | RuntimeException failure) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT, "无法读取或保存该 DOCX 文件", failure);
        }
    }

    private static boolean canEdit(XWPFParagraph paragraph) {
        return onlyElements(paragraph.getCTP().getDomNode(), PLAIN_PARAGRAPH)
                && paragraph.getRuns().stream().allMatch(run -> onlyElements(run.getCTR().getDomNode(), PLAIN_RUN));
    }

    private static boolean onlyElements(Node parent, Set<String> allowed) {
        for (Node node = parent.getFirstChild(); node != null; node = node.getNextSibling()) {
            if (node.getNodeType() == Node.ELEMENT_NODE
                    && !(WORD_NAMESPACE.equals(node.getNamespaceURI()) && allowed.contains(node.getLocalName()))) {
                return false;
            }
        }
        return true;
    }

    private static void replaceText(XWPFParagraph paragraph, String before, String after) {
        var slots = new ArrayList<TextSlot>();
        for (XWPFRun run : paragraph.getRuns()) {
            for (int position = 0; position < run.getCTR().sizeOfTArray(); position++) {
                slots.add(new TextSlot(run, position, run.getText(position).codePoints().toArray()));
            }
        }
        if (slots.isEmpty()) {
            paragraph.createRun().setText(after);
            return;
        }

        int[] previous = before.codePoints().toArray();
        int[] updated = after.codePoints().toArray();
        int prefix = Arrays.mismatch(previous, updated);
        int suffix = 0;
        while (previous.length - suffix > prefix && updated.length - suffix > prefix
                && previous[previous.length - suffix - 1] == updated[updated.length - suffix - 1]) {
            suffix++;
        }
        int editedUntil = previous.length - suffix;
        String inserted = new String(updated, prefix, updated.length - prefix - suffix);
        boolean pendingInsertion = true;
        int start = 0;
        for (int slotIndex = 0; slotIndex < slots.size(); slotIndex++) {
            TextSlot slot = slots.get(slotIndex);
            int length = slot.content().length;
            int end = start + length;
            int left = Math.max(0, Math.min(length, prefix - start));
            int right = Math.max(0, Math.min(length, end - editedUntil));
            var text = new StringBuilder(new String(slot.content(), 0, left));
            if (pendingInsertion && (prefix < end || slotIndex == slots.size() - 1)) {
                text.append(inserted);
                pendingInsertion = false;
            }
            text.append(new String(slot.content(), length - right, right));
            String value = text.toString();
            if (!value.equals(slot.run().getText(slot.position()))) {
                slot.run().setText(value, slot.position());
            }
            start = end;
        }
    }

    private static boolean invalidXmlText(int codePoint) {
        return codePoint < 0x20 || codePoint >= 0xd800 && codePoint <= 0xdfff
                || codePoint == 0xfffe || codePoint == 0xffff;
    }

    private static String shorten(String value, int max) {
        if (value.length() <= max) {
            return value;
        }
        int end = Character.isHighSurrogate(value.charAt(max - 1)) ? max - 1 : max;
        return value.substring(0, end) + "…";
    }

    record OfficePreview(String text, List<Paragraph> paragraphs, List<Sheet> sheets, boolean truncated, String notice) {
        static OfficePreview unavailable(String notice) {
            return new OfficePreview(null, List.of(), List.of(), false, notice);
        }
    }

    public record Paragraph(int index, String text, boolean editable) {}

    public record Sheet(String name, List<List<String>> rows, boolean truncated) {}

    private record TextSlot(XWPFRun run, int position, int[] content) {}
}
