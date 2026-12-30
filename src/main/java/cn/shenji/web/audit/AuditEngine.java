package cn.shenji.web.audit;

import org.apache.commons.csv.CSVException;
import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVParser;
import org.apache.commons.csv.CSVRecord;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.usermodel.DateUtil;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.ss.usermodel.WorkbookFactory;
import org.apache.poi.xssf.usermodel.XSSFCell;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.format.ResolverStyle;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

@Service
public class AuditEngine {
    public static final String BANK = "bank_reconciliation";
    public static final String COST = "cost_delta";
    public static final String DUPLICATE = "duplicate_voucher";
    public static final String MATCHED = "已匹配";
    public static final String REVIEW = "待人工复核";
    public static final String UNMATCHED = "未匹配";

    private static final String BANK_TITLE = "银行流水对账";
    private static final String DUPLICATE_TITLE = "数据疑点核查";
    private static final String BUSINESS_ID = "业务编号";
    private static final String AMOUNT = "金额";
    private static final String BANK_ID = "流水编号";
    private static final String VOUCHER_ID = "凭证编号";
    private static final List<DateTimeFormatter> DATE_FORMATS = List.of(
            DateTimeFormatter.ofPattern("uuuu-M-d").withResolverStyle(ResolverStyle.STRICT),
            DateTimeFormatter.ofPattern("uuuu/M/d").withResolverStyle(ResolverStyle.STRICT),
            DateTimeFormatter.ofPattern("uuuu.M.d").withResolverStyle(ResolverStyle.STRICT),
            DateTimeFormatter.ofPattern("uuuu年M月d日").withResolverStyle(ResolverStyle.STRICT));

    static final List<String> BANK_COLUMNS = List.of(
            BANK_ID, VOUCHER_ID, BUSINESS_ID,
            "流水源文件", "流水源工作表", "流水原始行号", "流水日期", "交易对手（流水）", "流水金额",
            "凭证源文件", "凭证源工作表", "凭证原始行号", "凭证日期", "往来单位（凭证）", "凭证金额",
            "差额（流水-凭证）", "日期差（天）", "判断原因");
    static final List<String> COST_COLUMNS = List.of(
            "招标数量", "招标单价", "招标合价", "结算数量", "结算单价", "结算合价",
            "量差影响", "价差影响", "总差额", "分解口径");
    static final List<String> DUPLICATE_COLUMNS = List.of(
            VOUCHER_ID, "源文件", "源工作表", "原始行号", "重复次数", "判断原因");

    public AuditVerdict reconcile(Path bank, Path voucher, int dateWindow) throws IOException {
        return reconcile(bank, voucher, dateWindow, bank.getFileName().toString(), voucher.getFileName().toString());
    }

    public AuditVerdict reconcile(Path bank, Path voucher, int dateWindow,
                                  String bankOriginalName, String voucherOriginalName) throws IOException {
        BankValidation result = validateBank(bank, voucher, dateWindow, bankOriginalName, voucherOriginalName);
        return result.diagnostic() == null ? classifyBank(bankCandidates(result.data())) : result.diagnostic();
    }

    public BankValidation validateBank(Path bank, Path voucher, int dateWindow,
                                       String bankOriginalName, String voucherOriginalName) throws IOException {
        if (dateWindow < 0) {
            return new BankValidation(null, invalid(BANK, BANK_TITLE, "日期窗口不能为负数。",
                    Map.of("date_window", dateWindow)));
        }
        try {
            List<Entry> bankEntries = read(bank, bankOriginalName, BANK_ID, "交易日期", "交易对手");
            List<Entry> voucherEntries = read(voucher, voucherOriginalName, VOUCHER_ID, "凭证日期", "往来单位");
            return new BankValidation(new BankData(dateWindow, bankEntries, voucherEntries), null);
        } catch (InvalidInput ex) {
            return new BankValidation(null, invalid(BANK, BANK_TITLE, ex.getMessage(), ex.details));
        }
    }

    public BankCandidates bankCandidates(BankData data) {
        Map<String, List<Integer>> byBusiness = new HashMap<>();
        for (int i = 0; i < data.vouchers().size(); i++) {
            Entry voucher = data.vouchers().get(i);
            if (voucher.hasRequiredValues()) byBusiness.computeIfAbsent(voucher.businessId, key -> new ArrayList<>()).add(i);
        }
        List<List<Integer>> matches = new ArrayList<>();
        int[] occurrences = new int[data.vouchers().size()];
        for (Entry entry : data.bank()) {
            List<Integer> eligible = entry.hasRequiredValues()
                    ? byBusiness.getOrDefault(entry.businessId, List.of()).stream()
                            .filter(index -> dayDiff(entry, data.vouchers().get(index)) <= data.dateWindow()).toList()
                    : List.of();
            matches.add(eligible);
            eligible.forEach(index -> occurrences[index]++);
        }
        return new BankCandidates(data, matches, occurrences);
    }

    public AuditVerdict classifyBank(BankCandidates candidates) {
        List<Entry> bank = candidates.data().bank();
        List<Entry> vouchers = candidates.data().vouchers();
        int dateWindow = candidates.data().dateWindow();
        Map<String, List<Entry>> vouchersByBusiness = new HashMap<>();
        Map<String, List<Entry>> bankByBusiness = new HashMap<>();
        vouchers.stream().filter(Entry::hasRequiredValues).forEach(voucher ->
                vouchersByBusiness.computeIfAbsent(voucher.businessId, key -> new ArrayList<>()).add(voucher));
        bank.stream().filter(Entry::hasRequiredValues).forEach(entry ->
                bankByBusiness.computeIfAbsent(entry.businessId, key -> new ArrayList<>()).add(entry));

        List<Map<String, Object>> matched = new ArrayList<>();
        List<Map<String, Object>> review = new ArrayList<>();
        List<Map<String, Object>> unmatched = new ArrayList<>();
        Set<Entry> representedVouchers = new HashSet<>();

        for (int i = 0; i < bank.size(); i++) {
            Entry entry = bank.get(i);
            if (!entry.hasRequiredValues()) {
                append(unmatched, entry, null, "流水必填字段为空或格式无效", representedVouchers);
                continue;
            }
            List<Integer> matchedIndices = candidates.matches().get(i);
            List<Entry> eligible = matchedIndices.stream().map(vouchers::get).toList();
            if (eligible.isEmpty()) {
                List<Entry> businessVouchers = vouchersByBusiness.getOrDefault(entry.businessId, List.of());
                String reason = businessVouchers.isEmpty() ? "同业务编号下无有效凭证"
                        : "同业务编号下的凭证均超出 " + dateWindow + " 天日期窗口";
                append(unmatched, entry, null, reason, representedVouchers);
                continue;
            }
            if (matchedIndices.stream().anyMatch(index -> candidates.occurrences()[index] > 1)) {
                appendAll(review, entry, eligible, "有凭证同时落入多笔流水的日期窗口，需确认归属", representedVouchers);
                continue;
            }
            List<Entry> sameAmount = eligible.stream()
                    .filter(voucher -> voucher.amount.compareTo(entry.amount) == 0)
                    .toList();
            if (sameAmount.size() == 1) {
                append(matched, entry, sameAmount.get(0), "同业务编号，日期符合窗口，单笔金额一致", representedVouchers);
            } else if (!sameAmount.isEmpty()) {
                appendAll(review, entry, sameAmount, "存在 " + sameAmount.size() + " 条同金额候选，需人工确认",
                        representedVouchers);
            } else {
                classifyAmountDifference(entry, eligible, matched, review, representedVouchers);
            }
        }

        for (Entry voucher : vouchers) {
            if (representedVouchers.contains(voucher)) {
                continue;
            }
            String reason;
            if (!voucher.hasRequiredValues()) {
                reason = "凭证必填字段为空或格式无效";
            } else if (bankByBusiness.getOrDefault(voucher.businessId, List.of()).isEmpty()) {
                reason = "同业务编号下无有效流水";
            } else if (bankByBusiness.get(voucher.businessId).stream().noneMatch(entry -> dayDiff(entry, voucher) <= dateWindow)) {
                reason = "同业务编号下的流水均超出 " + dateWindow + " 天日期窗口";
            } else {
                reason = "日期符合窗口，未被选入匹配或复核";
            }
            append(unmatched, null, voucher, reason, representedVouchers);
        }

        Map<String, Object> summary = values(
                "date_window", dateWindow,
                "matched_rows", matched.size(), "review_rows", review.size(), "unmatched_rows", unmatched.size(),
                "bank_matched", distinct(matched, BANK_ID), "bank_review", distinct(review, BANK_ID),
                "bank_unmatched", distinct(unmatched, BANK_ID),
                "vch_matched", distinct(matched, VOUCHER_ID), "vch_review", distinct(review, VOUCHER_ID),
                "vch_unmatched", distinct(unmatched, VOUCHER_ID));
        Map<String, List<Map<String, Object>>> sections = new LinkedHashMap<>();
        sections.put(MATCHED, matched);
        sections.put(REVIEW, review);
        sections.put(UNMATCHED, unmatched);
        String message = "明细已匹配 %d 行，待人工复核 %d 行，未匹配 %d 行。"
                .formatted(matched.size(), review.size(), unmatched.size());
        return new AuditVerdict(BANK, true, BANK_TITLE, message, summary, sections);
    }

    private void classifyAmountDifference(Entry entry, List<Entry> eligible, List<Map<String, Object>> matched,
                                          List<Map<String, Object>> review, Set<Entry> representedVouchers) {
        Map<BigDecimal, List<Entry>> byAmount = new HashMap<>();
        Set<Entry> pairMembers = new LinkedHashSet<>();
        boolean multiplePairs = false;
        for (Entry voucher : eligible) {
            List<Entry> complements = byAmount.get(entry.amount.subtract(voucher.amount));
            if (complements != null) {
                multiplePairs |= !pairMembers.isEmpty() || complements.size() > 1;
                pairMembers.addAll(complements);
                pairMembers.add(voucher);
            }
            byAmount.computeIfAbsent(voucher.amount, key -> new ArrayList<>()).add(voucher);
        }
        if (pairMembers.isEmpty()) {
            String reason = eligible.size() == 1 ? "仅一条候选，金额不一致"
                    : "候选金额均不符，且未找到和等于流水金额的两笔凭证";
            appendAll(review, entry, eligible, reason, representedVouchers);
        } else if (multiplePairs) {
            appendAll(review, entry, pairMembers, "存在多组两笔合计等于流水金额，需人工复核", representedVouchers);
        } else {
            String ids = String.join(" + ", pairMembers.stream().map(Entry::id).toList());
            appendAll(matched, entry, pairMembers, "一对二已匹配，两笔凭证 " + ids + " 金额合计与流水一致",
                    representedVouchers);
        }
    }

    private void appendAll(List<Map<String, Object>> rows, Entry bank, Iterable<Entry> vouchers,
                           String reason, Set<Entry> representedVouchers) {
        vouchers.forEach(voucher -> append(rows, bank, voucher, reason, representedVouchers));
    }

    private void append(List<Map<String, Object>> rows, Entry bank, Entry voucher,
                        String reason, Set<Entry> representedVouchers) {
        Map<String, Object> row = new LinkedHashMap<>();
        BANK_COLUMNS.forEach(column -> row.put(column, ""));
        if (bank != null) {
            row.putAll(values(BANK_ID, bank.id, BUSINESS_ID, bank.businessId,
                    "流水源文件", bank.source.fileName, "流水源工作表", bank.source.sheetName,
                    "流水原始行号", bank.source.row, "流水日期", dateText(bank.date),
                    "交易对手（流水）", bank.partner, "流水金额", blankIfNull(bank.amount)));
        }
        if (voucher != null) {
            representedVouchers.add(voucher);
            row.putAll(values(VOUCHER_ID, voucher.id, BUSINESS_ID, voucher.businessId,
                    "凭证源文件", voucher.source.fileName, "凭证源工作表", voucher.source.sheetName,
                    "凭证原始行号", voucher.source.row, "凭证日期", dateText(voucher.date),
                    "往来单位（凭证）", voucher.partner, "凭证金额", blankIfNull(voucher.amount)));
        }
        if (bank != null && voucher != null) {
            row.put("差额（流水-凭证）", bank.amount.subtract(voucher.amount));
            row.put("日期差（天）", dayDiff(bank, voucher));
        }
        row.put("判断原因", reason);
        rows.add(row);
    }

    public AuditVerdict costDelta(BigDecimal bidQuantity, BigDecimal bidPrice,
                                  BigDecimal settlementQuantity, BigDecimal settlementPrice) {
        String title = "工程造价偏差分析";
        if (bidQuantity == null || bidPrice == null || settlementQuantity == null || settlementPrice == null) {
            return invalid(COST, title, "需要完整的招标数量、招标单价、结算数量和结算单价。", Map.of());
        }
        BigDecimal bidTotal = bidQuantity.multiply(bidPrice);
        BigDecimal settlementTotal = settlementQuantity.multiply(settlementPrice);
        BigDecimal quantityDelta = settlementQuantity.subtract(bidQuantity).multiply(bidPrice);
        BigDecimal priceDelta = settlementPrice.subtract(bidPrice).multiply(settlementQuantity);
        BigDecimal totalDelta = settlementTotal.subtract(bidTotal);
        Map<String, Object> summary = values("bid_total", bidTotal, "settlement_total", settlementTotal,
                "quantity_delta", quantityDelta, "price_delta", priceDelta, "total_delta", totalDelta);
        Map<String, Object> detail = values(
                "招标数量", bidQuantity, "招标单价", bidPrice, "招标合价", bidTotal,
                "结算数量", settlementQuantity, "结算单价", settlementPrice, "结算合价", settlementTotal,
                "量差影响", quantityDelta, "价差影响", priceDelta, "总差额", totalDelta,
                "分解口径", "量差按招标单价计算，价差按结算数量计算");
        return new AuditVerdict(COST, true, title,
                "本清单项结算合价减招标合价为 " + totalDelta.toPlainString() + " 元。",
                summary, Map.of("量价差异", List.of(detail)));
    }

    public AuditVerdict findDuplicateVouchers(Path file) throws IOException {
        return findDuplicateVouchers(file, file.getFileName().toString());
    }

    public AuditVerdict findDuplicateVouchers(Path file, String originalName) throws IOException {
        try {
            Map<String, List<Source>> found = originalName.toLowerCase(Locale.ROOT).endsWith(".csv")
                    ? csvVoucherRows(file, originalName) : workbookVoucherRows(file, originalName);
            List<Map<String, Object>> flags = new ArrayList<>();
            int duplicateGroups = 0;
            for (var entry : found.entrySet()) {
                int count = entry.getValue().size();
                if (count < 2) {
                    continue;
                }
                duplicateGroups++;
                for (Source source : entry.getValue()) {
                    flags.add(values(VOUCHER_ID, entry.getKey(), "源文件", source.fileName, "源工作表", source.sheetName,
                            "原始行号", source.row, "重复次数", count,
                            "判断原因", "凭证编号在输入资料中出现多次，需核对分录和凭证编号范围"));
                }
            }
            Map<String, Object> summary = values("duplicate_groups", duplicateGroups, "flagged_rows", flags.size());
            return new AuditVerdict(DUPLICATE, true, DUPLICATE_TITLE,
                    "发现 %d 组凭证编号重复线索，涉及 %d 行。".formatted(duplicateGroups, flags.size()),
                    summary, Map.of("重复凭证线索", flags));
        } catch (InvalidInput ex) {
            return invalid(DUPLICATE, DUPLICATE_TITLE, ex.getMessage(), ex.details);
        } catch (CSVException | CharacterCodingException ex) {
            return invalid(DUPLICATE, DUPLICATE_TITLE, originalName + " 无法读取，请检查 CSV 格式和编码。",
                    Map.of("file", originalName));
        }
    }

    private Map<String, List<Source>> workbookVoucherRows(Path file, String originalName) throws IOException, InvalidInput {
        try (var input = Files.newInputStream(file); Workbook workbook = WorkbookFactory.create(input)) {
            if (workbook.getNumberOfSheets() == 0) {
                throw new InvalidInput(originalName + " 无工作表。", Map.of("file", originalName));
            }
            DataFormatter formatter = formatter();
            boolean hasIdColumn = false;
            Map<String, List<Source>> found = new LinkedHashMap<>();
            for (var sheet : workbook) {
                Map<String, Integer> header = header(sheet.getRow(sheet.getFirstRowNum()), formatter);
                Integer column = header.get(VOUCHER_ID);
                if (column == null) {
                    continue;
                }
                hasIdColumn = true;
                for (int i = sheet.getFirstRowNum() + 1; i <= sheet.getLastRowNum(); i++) {
                    Row row = sheet.getRow(i);
                    if (row == null) {
                        continue;
                    }
                    String id = cellText(row.getCell(column), formatter);
                    if (!id.isBlank()) {
                        found.computeIfAbsent(id, key -> new ArrayList<>())
                                .add(new Source(originalName, sheet.getSheetName(), i + 1));
                    }
                }
            }
            if (!hasIdColumn) {
                throw missingVoucherColumn(originalName);
            }
            return found;
        }
    }

    private Map<String, List<Source>> csvVoucherRows(Path file, String originalName) throws IOException, InvalidInput {
        try {
            return readCsvVoucherRows(file, originalName, StandardCharsets.UTF_8);
        } catch (CharacterCodingException ex) {
            return readCsvVoucherRows(file, originalName, Charset.forName("GB18030"));
        }
    }

    private Map<String, List<Source>> readCsvVoucherRows(Path file, String originalName, Charset charset)
            throws IOException, InvalidInput {
        try (var reader = Files.newBufferedReader(file, charset)) {
            reader.mark(1);
            if (reader.read() != '\uFEFF') {
                reader.reset();
            }
            try (CSVParser parser = CSVFormat.RFC4180.parse(reader)) {
                var rows = parser.iterator();
                if (!rows.hasNext()) {
                    throw missingVoucherColumn(originalName);
                }
                CSVRecord header = rows.next();
                int column = header.toList().stream().map(String::strip).toList().indexOf(VOUCHER_ID);
                if (column < 0) {
                    throw missingVoucherColumn(originalName);
                }
                Map<String, List<Source>> found = new LinkedHashMap<>();
                int line = Math.toIntExact(parser.getCurrentLineNumber() + 1);
                while (rows.hasNext()) {
                    CSVRecord row = rows.next();
                    String id = column < row.size() ? row.get(column).strip() : "";
                    if (!id.isBlank()) {
                        found.computeIfAbsent(id, key -> new ArrayList<>()).add(new Source(originalName, "CSV", line));
                    }
                    line = Math.toIntExact(parser.getCurrentLineNumber() + 1);
                }
                return found;
            } catch (UncheckedIOException ex) {
                throw ex.getCause();
            }
        }
    }

    private InvalidInput missingVoucherColumn(String originalName) {
        return new InvalidInput(originalName + " 缺少必填列：" + VOUCHER_ID,
                Map.of("file", originalName, "missing_columns", List.of(VOUCHER_ID)));
    }

    private List<Entry> read(Path file, String originalName, String idColumn, String dateColumn, String partnerColumn)
            throws IOException, InvalidInput {
        try (var input = Files.newInputStream(file); Workbook workbook = WorkbookFactory.create(input)) {
            if (workbook.getNumberOfSheets() == 0) {
                throw new InvalidInput(originalName + " 无工作表。", Map.of("file", originalName));
            }
            var sheet = workbook.getSheetAt(0);
            DataFormatter formatter = formatter();
            Map<String, Integer> columns = header(sheet.getRow(sheet.getFirstRowNum()), formatter);
            List<String> required = List.of(idColumn, dateColumn, BUSINESS_ID, AMOUNT);
            List<String> missing = required.stream().filter(column -> !columns.containsKey(column)).toList();
            if (!missing.isEmpty()) {
                throw new InvalidInput(originalName + " 缺少必填列：" + String.join("、", missing),
                        values("file", originalName, "sheet", sheet.getSheetName(), "missing_columns", missing));
            }
            List<Entry> entries = new ArrayList<>();
            for (int index = sheet.getFirstRowNum() + 1; index <= sheet.getLastRowNum(); index++) {
                Row row = sheet.getRow(index);
                if (row == null || isEmpty(row, formatter)) {
                    continue;
                }
                Integer partnerIndex = columns.get(partnerColumn);
                String partner = partnerIndex == null ? "" : cellText(row.getCell(partnerIndex), formatter);
                entries.add(new Entry(cellText(row.getCell(columns.get(idColumn)), formatter),
                        cellText(row.getCell(columns.get(BUSINESS_ID)), formatter),
                        date(row.getCell(columns.get(dateColumn)), formatter),
                        amount(row.getCell(columns.get(AMOUNT)), formatter),
                        partner, new Source(originalName, sheet.getSheetName(), index + 1)));
            }
            return entries;
        }
    }

    private static Map<String, Integer> header(Row row, DataFormatter formatter) {
        Map<String, Integer> columns = new LinkedHashMap<>();
        if (row != null) {
            row.forEach(cell -> columns.putIfAbsent(cellText(cell, formatter), cell.getColumnIndex()));
        }
        return columns;
    }

    private static boolean isEmpty(Row row, DataFormatter formatter) {
        for (Cell cell : row) {
            if (!cellText(cell, formatter).isEmpty()) {
                return false;
            }
        }
        return true;
    }

    private static DataFormatter formatter() {
        DataFormatter formatter = new DataFormatter(Locale.SIMPLIFIED_CHINESE);
        formatter.setUseCachedValuesForFormulaCells(true);
        return formatter;
    }

    private static String cellText(Cell cell, DataFormatter formatter) {
        return cell == null ? "" : formatter.formatCellValue(cell).strip();
    }

    private static CellType effectiveType(Cell cell) {
        return cell.getCellType() == CellType.FORMULA ? cell.getCachedFormulaResultType() : cell.getCellType();
    }

    private static LocalDate date(Cell cell, DataFormatter formatter) {
        if (cell == null) {
            return null;
        }
        if (effectiveType(cell) == CellType.NUMERIC && DateUtil.isCellDateFormatted(cell)) {
            var timestamp = cell.getLocalDateTimeCellValue();
            return timestamp == null ? null : timestamp.toLocalDate();
        }
        String date = cellText(cell, formatter).split("[T ]", 2)[0];
        for (DateTimeFormatter parser : DATE_FORMATS) {
            try {
                return LocalDate.parse(date, parser);
            } catch (DateTimeParseException ignored) {
                // Try the next recognized input date format.
            }
        }
        return null;
    }

    private static BigDecimal amount(Cell cell, DataFormatter formatter) {
        if (cell == null) {
            return null;
        }
        try {
            BigDecimal amount;
            if (effectiveType(cell) == CellType.NUMERIC) {
                amount = cell instanceof XSSFCell xssf && xssf.getRawValue() != null
                        ? new BigDecimal(xssf.getRawValue()) : BigDecimal.valueOf(cell.getNumericCellValue());
            } else {
                amount = new BigDecimal(cellText(cell, formatter).replace(",", "").replace(" ", ""));
            }
            return amount.setScale(2, RoundingMode.HALF_UP);
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private static long dayDiff(Entry bank, Entry voucher) {
        return Math.abs(ChronoUnit.DAYS.between(bank.date, voucher.date));
    }

    private static String dateText(LocalDate date) {
        return date == null ? "" : date.toString();
    }

    private static Object blankIfNull(Object value) {
        return value == null ? "" : value;
    }

    private static int distinct(List<Map<String, Object>> rows, String field) {
        return Math.toIntExact(rows.stream().map(row -> row.get(field)).filter(value -> !"".equals(value))
                .distinct().count());
    }

    private static AuditVerdict invalid(String kind, String title, String message, Map<String, Object> summary) {
        return new AuditVerdict(kind, false, title, message, summary, Map.of());
    }

    private static Map<String, Object> values(Object... elements) {
        Map<String, Object> values = new LinkedHashMap<>();
        for (int i = 0; i < elements.length; i += 2) {
            values.put((String) elements[i], elements[i + 1]);
        }
        return values;
    }

    public record BankValidation(BankData data, AuditVerdict diagnostic) {}
    public record BankData(int dateWindow, List<Entry> bank, List<Entry> vouchers) {}
    public record BankCandidates(BankData data, List<List<Integer>> matches, int[] occurrences) {}
    public record Source(String fileName, String sheetName, int row) {}

    public record Entry(String id, String businessId, LocalDate date, BigDecimal amount, String partner, Source source) {
        private boolean hasRequiredValues() {
            return !id.isBlank() && !businessId.isBlank() && date != null && amount != null;
        }
    }

    private static final class InvalidInput extends Exception {
        private final Map<String, Object> details;

        private InvalidInput(String message, Map<String, Object> details) {
            super(message);
            this.details = details;
        }
    }
}
