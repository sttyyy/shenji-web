package cn.shenji.web.toolbox;

import static cn.shenji.web.toolbox.SpecialistToolbox.rows;

import java.io.IOException;
import java.io.StringWriter;
import java.math.BigDecimal;
import java.nio.charset.MalformedInputException;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.TreeSet;
import java.util.regex.Pattern;
import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVPrinter;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.usermodel.WorkbookFactory;

final class TabularTools {
    private static final int MAX_ROWS = 2_000;
    private static final int MAX_COLUMNS = 100;
    private static final Pattern VOUCHER = Pattern.compile("^(.*?)(\\d{1,9})$");

    private TabularTools() {}

    static SpecialistToolbox.Result merge(List<SpecialistToolbox.Source> sources, Map<String, Object> options) throws IOException {
        Map<String, String> mapping = pairs((String) options.get("mapping"), false);
        Map<String, String> filter = pairs((String) options.get("filter"), false);
        var merged = new ArrayList<Map<String, Object>>();
        var allColumns = new java.util.LinkedHashSet<String>();
        var counts = new ArrayList<Map<String, Object>>();
        for (var source : sources) {
            for (var table : tables(source, (String) options.get("sheet"), (Integer) options.get("headerRow"))) {
                var headings = new LinkedHashMap<String, String>();
                var mappedKeys = new java.util.HashSet<String>();
                for (String label : table.headings()) {
                    String target = mapping.getOrDefault(key(label), label);
                    if (!mappedKeys.add(key(target))) throw new IllegalArgumentException("字段映射在同一工作表产生重名列：" + target);
                    allColumns.add(key(target));
                    headings.put(key(label), target);
                }
                int taken = 0;
                for (var line : table.lines()) {
                    var item = new LinkedHashMap<>(line.location());
                    var matched = new HashMap<String, String>();
                    headings.forEach((from, to) -> {
                        String value = line.text(from);
                        matched.put(key(to), value);
                        item.put("数据 · " + to, value);
                    });
                    if (!filter.entrySet().stream().allMatch(term -> matched.getOrDefault(term.getKey(),
                            line.text(term.getKey())).contains(term.getValue()))) continue;
                    if (merged.size() >= MAX_ROWS || (long) (merged.size() + 1) * allColumns.size() > 60_000)
                        throw new IllegalArgumentException("合并结果超过 2000 行或 60000 个单元，请分批");
                    merged.add(item); taken++;
                }
                counts.add(rows("源文件", source.name(), "工作表", table.sheet(), "读取行数", table.lines().size(), "导出行数", taken));
            }
        }
        if ((long) merged.size() * allColumns.size() > 60_000) throw new IllegalArgumentException("工作表字段并集过大，请分批");
        return new SpecialistToolbox.Result(rows("合并行数", merged.size(), "字段数", allColumns.size()),
                Map.of("合并明细", merged, "源表统计", counts), List.of(csv("合并结果.csv", merged)));
    }

    static SpecialistToolbox.Result fuzzy(List<SpecialistToolbox.Source> sources, Map<String, Object> options) throws IOException {
        Table left = tables(sources.get(0), "", 1).get(0), right = tables(sources.get(1), "", 1).get(0);
        String leftKey = left.require((String) options.get("leftKey"));
        String rightKey = right.require((String) options.get("rightKey"));
        if (left.lines().size() > 120 || right.lines().size() > 120)
            throw new IllegalArgumentException("模糊匹配每张表最多 120 条，请分批或按范围筛选后导入");
        int n = left.lines().size(), m = right.lines().size();
        var weights = new int[n][m];
        var reasons = new String[n];
        var candidateRows = new ArrayList<Map<String, Object>>();
        String method = (String) options.get("method");
        int threshold = (Integer) options.get("threshold");
        for (int i = 0; i < n; i++) {
            String a = compare(left.lines().get(i).text(leftKey));
            if (a.isEmpty()) { reasons[i] = "匹配键为空"; continue; }
            var candidates = new ArrayList<Match>();
            for (int j = 0; j < m; j++) {
                String b = compare(right.lines().get(j).text(rightKey));
                int score = score(a, b, method);
                if (score >= threshold) { weights[i][j] = score; candidates.add(new Match(i, j, score)); }
            }
            candidates.sort(Comparator.comparingInt(Match::score).reversed().thenComparingInt(Match::right));
            if (candidates.isEmpty()) { reasons[i] = "无达到阈值的候选"; continue; }
            if (candidates.size() > 1 && candidates.get(0).score() == candidates.get(1).score()) {
                reasons[i] = "最高分并列，待人工复核";
                Arrays.fill(weights[i], 0);
            }
            for (var value : candidates.stream().limit(5).toList()) {
                candidateRows.add(pair(left.lines().get(i), leftKey, right.lines().get(value.right()), rightKey, value.score(),
                        reasons[i] == null ? "候选" : reasons[i]));
            }
        }
        int[] assigned = "global".equals(options.get("assignment")) ? optimal(weights, m) : greedy(weights, m);
        var matched = new ArrayList<Map<String, Object>>();
        var pending = new ArrayList<Map<String, Object>>();
        for (int i = 0; i < n; i++) {
            int j = assigned[i];
            if (j >= 0) matched.add(pair(left.lines().get(i), leftKey, right.lines().get(j), rightKey, weights[i][j], "匹配"));
            else pending.add(detail(left.lines().get(i), "左值", left.lines().get(i).text(leftKey),
                    "结果", reasons[i] == null ? "候选已分配给其他行" : reasons[i]));
        }
        for (int j = 0; j < m; j++) {
            int index = j;
            if (Arrays.stream(assigned).noneMatch(found -> found == index)) {
                pending.add(detail(right.lines().get(j), "右值", right.lines().get(j).text(rightKey), "结果", "右表未分配"));
            }
        }
        return SpecialistToolbox.result(rows("已匹配", matched.size(), "待复核或未匹配", pending.size(), "最低相似分", threshold,
                "分数口径", "规范化文本，模糊采用归一化 Indel，结果四舍五入至整数"),
                Map.of("匹配明细", matched, "待复核与未匹配", pending, "候选排序", candidateRows));
    }

    private static Map<String, Object> pair(Line left, String leftKey, Line right, String rightKey, int score, String status) {
        return detail(left, "左值", left.text(leftKey), "右值", right.text(rightKey),
                "右表来源", right.source().name() + " / " + right.sheet() + " / " + right.number() + " 行",
                "右表文件 ID", right.source().fileId(), "右表版本 ID", right.source().versionId(),
                "相似分", score, "结果", status);
    }

    private static int score(String a, String b, String mode) {
        if (b.isEmpty()) return 0;
        if (a.equals(b)) return 100;
        if ("exact".equals(mode)) return 0;
        if ("contains".equals(mode)) return a.contains(b) || b.contains(a) ? 90 : 0;
        int[] x = a.codePoints().limit(160).toArray(), y = b.codePoints().limit(160).toArray();
        int[] lengths = new int[y.length + 1];
        for (int token : x) {
            int previous = 0;
            for (int j = 1; j <= y.length; j++) {
                int old = lengths[j];
                lengths[j] = token == y[j - 1] ? previous + 1 : Math.max(lengths[j], lengths[j - 1]);
                previous = old;
            }
        }
        return (int) Math.round(200d * lengths[y.length] / (x.length + y.length));
    }

    private static int[] greedy(int[][] weights, int rightCount) {
        var matches = new ArrayList<Match>();
        for (int i = 0; i < weights.length; i++) for (int j = 0; j < rightCount; j++) {
            if (weights[i][j] > 0) matches.add(new Match(i, j, weights[i][j]));
        }
        matches.sort(Comparator.comparingInt(Match::score).reversed().thenComparingInt(Match::left).thenComparingInt(Match::right));
        int[] result = new int[weights.length];
        boolean[] taken = new boolean[rightCount];
        Arrays.fill(result, -1);
        for (var item : matches) if (result[item.left()] == -1 && !taken[item.right()]) {
            result[item.left()] = item.right(); taken[item.right()] = true;
        }
        return result;
    }

    /** Hungarian assignment with zero-weight dummy rows/columns for unmatched records. */
    private static int[] optimal(int[][] weights, int rightCount) {
        int n = Math.max(weights.length, rightCount);
        int[] u = new int[n + 1], v = new int[n + 1], p = new int[n + 1], back = new int[n + 1];
        for (int i = 1; i <= n; i++) {
            p[0] = i;
            int column = 0;
            int[] min = new int[n + 1];
            Arrays.fill(min, Integer.MAX_VALUE / 2);
            boolean[] used = new boolean[n + 1];
            do {
                used[column] = true;
                int row = p[column], delta = Integer.MAX_VALUE / 2, next = 0;
                for (int j = 1; j <= n; j++) if (!used[j]) {
                    int weight = row <= weights.length && j <= rightCount ? weights[row - 1][j - 1] : 0;
                    int adjusted = -weight - u[row] - v[j];
                    if (adjusted < min[j]) { min[j] = adjusted; back[j] = column; }
                    if (min[j] < delta) { delta = min[j]; next = j; }
                }
                for (int j = 0; j <= n; j++) {
                    if (used[j]) { u[p[j]] += delta; v[j] -= delta; }
                    else min[j] -= delta;
                }
                column = next;
            } while (p[column] != 0);
            do {
                int next = back[column];
                p[column] = p[next];
                column = next;
            } while (column != 0);
        }
        int[] result = new int[weights.length];
        Arrays.fill(result, -1);
        for (int j = 1; j <= rightCount; j++) {
            if (p[j] <= weights.length && weights[p[j] - 1][j - 1] > 0) result[p[j] - 1] = j - 1;
        }
        return result;
    }

    static SpecialistToolbox.Result ledger(List<SpecialistToolbox.Source> sources, Map<String, Object> options) throws IOException {
        String periodFilter = (String) options.get("period");
        if (!periodFilter.isBlank() && !periodFilter.matches("\\d{4}-(0[1-9]|1[0-2])"))
            throw new IllegalArgumentException("期间请使用 YYYY-MM");
        String accountFilter = (String) options.get("account");
        Map<String, BigDecimal[]> perAccount = new LinkedHashMap<>();
        Map<String, TreeSet<Long>> serials = new LinkedHashMap<>();
        Map<String, Line> serialSources = new LinkedHashMap<>();
        var entries = new ArrayList<LedgerRow>();
        var findings = new ArrayList<Map<String, Object>>();
        BigDecimal debitTotal = BigDecimal.ZERO, creditTotal = BigDecimal.ZERO;
        for (var source : sources) for (var table : tables(source, "", 1)) {
            String account = table.require("科目", "会计科目", "科目名称", "科目编码");
            String voucher = table.require("凭证号", "凭证编号", "凭证字号");
            String date = table.require("日期", "记账日期", "凭证日期");
            String debit = table.require("借方", "借方金额");
            String credit = table.require("贷方", "贷方金额");
            String budget = table.optional("预算金额", "预算");
            String actual = table.optional("执行金额", "实际执行");
            for (var line : table.lines()) {
                String name = line.text(account);
                String day = line.text(date);
                String number = line.text(voucher);
                String period = period(day);
                if (!periodFilter.isBlank() && !periodFilter.equals(period)) continue;
                var match = VOUCHER.matcher(number);
                if (!period.isBlank() && match.matches()) {
                    String group = source.fileId() + " / " + table.sheet() + " / " + period + " / " + match.group(1);
                    serials.computeIfAbsent(group, ignored -> new TreeSet<>()).add(Long.parseLong(match.group(2)));
                    serialSources.putIfAbsent(group, line);
                }
                if (!name.contains(accountFilter)) continue;
                if (entries.size() >= MAX_ROWS) throw new IllegalArgumentException("账套超过 2000 行，请提供分期导出");
                if (name.isBlank() || number.isBlank() || period.isBlank()) {
                    findings.add(detail(line, "疑点", "科目、凭证号或日期缺失或无效"));
                }
                BigDecimal dr = amount(line, debit), cr = amount(line, credit);
                var totals = perAccount.computeIfAbsent(name, ignored -> new BigDecimal[]{BigDecimal.ZERO,
                        BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO});
                totals[0] = totals[0].add(dr); totals[1] = totals[1].add(cr);
                totals[2] = totals[2].add(amount(line, budget)); totals[3] = totals[3].add(amount(line, actual));
                debitTotal = debitTotal.add(dr); creditTotal = creditTotal.add(cr);
                if (dr.signum() != 0 && cr.signum() != 0) findings.add(detail(line, "疑点", "同一分录同时有借贷发生额"));
                entries.add(new LedgerRow(name, dr.abs().max(cr.abs()), detail(line, "会计期间", period,
                        "科目", name, "凭证号", number, "借方金额", dr, "贷方金额", cr)));
            }
        }
        serials.forEach((group, numbers) -> {
            Long previous = null;
            for (Long current : numbers) {
                if (previous != null && current - previous > 1) {
                    findings.add(detail(serialSources.get(group), "疑点", "编号区间断号，请核对是否为不完整导出",
                            "起始缺号", previous + 1, "末尾缺号", current - 1, "缺号数", current - previous - 1));
                }
                previous = current;
            }
        });
        var balances = perAccount.entrySet().stream().map(item -> {
            var a = item.getValue();
            return rows("科目", item.getKey(), "借方发生额", a[0], "贷方发生额", a[1], "借贷净发生额", a[0].subtract(a[1]),
                    "预算金额", a[2], "执行金额", a[3], "预算余额", a[2].subtract(a[3]));
        }).toList();
        int seed = (Integer) options.get("seed");
        String method = (String) options.get("sampling");
        var details = entries.stream().map(LedgerRow::details).toList();
        return new SpecialistToolbox.Result(rows("分录数", entries.size(), "借方合计", debitTotal, "贷方合计", creditTotal,
                "借贷差", debitTotal.subtract(creditTotal), "抽样种子", seed, "抽样方式", method,
                "余额口径", "发生额与净发生额。期初余额及期末余额需另取原始余额表"),
                Map.of("科目余额与预算", balances, "凭证明细", details,
                        "断号与疑点", findings, "抽样底稿", sample(entries, method, (Integer) options.get("sampleSize"), seed)),
                List.of(csv("凭证明细.csv", details), sqliteLedger(details)));
    }

    private static SpecialistToolbox.Artifact csv(String filename, List<Map<String, Object>> data) throws IOException {
        var writer = new StringWriter();
        writer.append('\uFEFF');
        var columns = data.stream().flatMap(row -> row.keySet().stream()).distinct().toList();
        try (var csv = new CSVPrinter(writer, CSVFormat.DEFAULT)) {
            csv.printRecord(columns);
            for (var row : data) csv.printRecord(columns.stream().map(key -> csvValue(row.get(key))).toList());
        }
        return new SpecialistToolbox.Artifact(filename, writer.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    private static Object csvValue(Object value) {
        if (value instanceof String text && text.stripLeading().matches("(?s)^[=+@\\-].*")) return "'" + text;
        return value;
    }

    private static SpecialistToolbox.Artifact sqliteLedger(List<Map<String, Object>> details) throws IOException {
        var target = Files.createTempFile("shenji-ledger-", ".sqlite");
        try {
            try (var connection = java.sql.DriverManager.getConnection("jdbc:sqlite:" + target.toAbsolutePath())) {
                connection.setAutoCommit(false);
                try (var schema = connection.createStatement()) {
                    schema.execute("""
                            CREATE TABLE voucher_origin (
                                period TEXT, account TEXT, voucher TEXT, debit_decimal TEXT, credit_decimal TEXT,
                                project_path TEXT, file_id TEXT, version_id TEXT, sheet TEXT, source_row INTEGER
                            )
                            """);
                }
                try (var insert = connection.prepareStatement("INSERT INTO voucher_origin VALUES(?,?,?,?,?,?,?,?,?,?)")) {
                    for (var row : details) {
                        int i = 1;
                        for (String key : List.of("会计期间", "科目", "凭证号", "借方金额", "贷方金额",
                                "项目路径", "源文件ID", "源版本ID", "工作表")) insert.setString(i++, String.valueOf(row.get(key)));
                        insert.setInt(i, (Integer) row.get("原始行号"));
                        insert.addBatch();
                    }
                    insert.executeBatch();
                }
                connection.commit();
            }
            return new SpecialistToolbox.Artifact("凭证明细.sqlite", Files.readAllBytes(target));
        } catch (java.sql.SQLException failure) {
            throw new IOException("无法输出只读核查用账套快照", failure);
        } finally {
            Files.deleteIfExists(target);
        }
    }

    private static List<Map<String, Object>> sample(List<LedgerRow> source, String method, int count, int seed) {
        var candidates = new ArrayList<>(source);
        var random = new Random(seed);
        var picked = new ArrayList<Map<String, Object>>();
        count = Math.min(candidates.size(), count);
        if ("stratified".equals(method)) {
            Map<String, List<LedgerRow>> groups = new java.util.TreeMap<>();
            for (var item : candidates) groups.computeIfAbsent(item.account(), ignored -> new ArrayList<>()).add(item);
            for (var group : groups.values()) java.util.Collections.shuffle(group, random);
            var strata = new ArrayList<>(groups.values());
            java.util.Collections.shuffle(strata, random);
            for (int row = 0; picked.size() < count; row++) {
                for (var group : strata) {
                    if (picked.size() == count) break;
                    if (row < group.size()) picked.add(group.get(row).details());
                }
            }
        } else while (picked.size() < count) {
            int index = random.nextInt(candidates.size());
            if ("pps".equals(method)) {
                BigDecimal total = candidates.stream().map(LedgerRow::weight).reduce(BigDecimal.ZERO, BigDecimal::add);
                if (total.signum() > 0) {
                    var draw = total.multiply(BigDecimal.valueOf(random.nextDouble()));
                    index = 0;
                    while (index < candidates.size() - 1 && draw.compareTo(candidates.get(index).weight()) >= 0) {
                        draw = draw.subtract(candidates.get(index).weight()); index++;
                    }
                }
            }
            picked.add(candidates.remove(index).details());
        }
        return picked;
    }

    static List<Table> tables(SpecialistToolbox.Source source, String selectedSheet, int header) throws IOException {
        if (source.name().toLowerCase(Locale.ROOT).endsWith(".csv")) {
            var values = new ArrayList<RawLine>();
            String content;
            try { content = Files.readString(source.path()); }
            catch (MalformedInputException ignored) { content = Files.readString(source.path(), Charset.forName("GB18030")); }
            int[] breaks = java.util.regex.Pattern.compile("\\R").matcher(content).results()
                    .mapToInt(java.util.regex.MatchResult::end).toArray();
            try (var parser = CSVFormat.DEFAULT.builder().setIgnoreEmptyLines(false).get().parse(new java.io.StringReader(content))) {
                for (var row : parser) {
                    if (row.size() > MAX_COLUMNS || values.size() > MAX_ROWS + header)
                        throw new IllegalArgumentException("单表超过 2000 行或 100 列，请分批");
                    int position = Arrays.binarySearch(breaks, Math.toIntExact(row.getCharacterPosition()));
                    values.add(new RawLine(position >= 0 ? position + 2 : -position, row.toList()));
                }
            }
            if (!selectedSheet.isBlank() && !selectedSheet.equals("CSV")) throw new IllegalArgumentException("CSV 工作表名为 CSV");
            return List.of(toTable(source, "CSV", values, header));
        }
        var tables = new ArrayList<Table>();
        try (var workbook = WorkbookFactory.create(source.path().toFile(), null, true)) {
            var format = new DataFormatter(Locale.ROOT);
            format.setUseCachedValuesForFormulaCells(true);
            for (var sheet : workbook) {
                if (!selectedSheet.isBlank() && !selectedSheet.equals(sheet.getSheetName())) continue;
                if (sheet.getLastRowNum() + 1 > MAX_ROWS + header || tables.size() >= 20)
                    throw new IllegalArgumentException("单表超过 2000 行或每文件超过 20 个工作表，请缩小范围");
                var values = new ArrayList<RawLine>();
                for (var row : sheet) {
                    if (row.getLastCellNum() > MAX_COLUMNS) throw new IllegalArgumentException("工作表超过 100 列");
                    var cells = new ArrayList<String>();
                    for (int c = 0; c < row.getLastCellNum(); c++) cells.add(format.formatCellValue(row.getCell(c)));
                    values.add(new RawLine(row.getRowNum() + 1, cells));
                }
                if (!values.isEmpty()) tables.add(toTable(source, sheet.getSheetName(), values, header));
            }
        }
        if (tables.isEmpty()) throw new IllegalArgumentException("未找到可读取的工作表：" + source.name());
        return tables;
    }

    private static Table toTable(SpecialistToolbox.Source source, String sheet, List<RawLine> raw, int header) {
        var headerLine = raw.stream().filter(row -> row.number() == header).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("未找到第 " + header + " 行表头：" + source.name()));
        var headings = headerLine.values().stream().map(cell -> cell.replace("\uFEFF", "").strip()).toList();
        var seen = new java.util.HashSet<String>();
        if (headings.isEmpty() || headings.stream().anyMatch(label -> label.isEmpty() || !seen.add(key(label))))
            throw new IllegalArgumentException("表头存在空列名或重复列名：" + source.name() + " / " + sheet);
        var lines = new ArrayList<Line>();
        for (var row : raw) {
            if (row.number() <= header || row.values().stream().allMatch(String::isBlank)) continue;
            var values = new LinkedHashMap<String, String>();
            for (int i = 0; i < row.values().size(); i++) {
                String value = row.values().get(i).strip();
                if (value.length() > 1600) throw new IllegalArgumentException("单元格超过 1600 字：" + source.name() + " / " + sheet + " / " + row.number());
                if (i < headings.size()) values.put(key(headings.get(i)), value);
                else if (!value.isBlank()) throw new IllegalArgumentException("存在表头覆盖范围外的数据：" + sheet + " / " + row.number());
            }
            lines.add(new Line(source, sheet, row.number(), values));
        }
        return new Table(sheet, headings, lines);
    }

    static Map<String, String> pairs(String text, boolean self) {
        var pairs = new LinkedHashMap<String, String>();
        for (String line : text.lines().filter(value -> !value.isBlank()).toList()) {
            String[] p = line.split("=", 2);
            String name = p[0].strip();
            String value = p.length == 2 ? p[1].strip() : self ? name : "";
            if (name.isBlank() || value.isBlank() || name.length() > 120 || value.length() > 250)
                throw new IllegalArgumentException("参数请按每行「名称=值」填写");
            if (pairs.putIfAbsent(self ? name : key(name), value) != null)
                throw new IllegalArgumentException("参数名称重复：" + name);
        }
        return pairs;
    }

    private static String period(String date) {
        var parsed = Pattern.compile("^(\\d{4})[-/.年](\\d{1,2})(?:[-/.月].*)?$").matcher(date);
        if (parsed.matches()) {
            int month = Integer.parseInt(parsed.group(2));
            if (month >= 1 && month <= 12) return parsed.group(1) + "-" + "%02d".formatted(month);
        }
        return "";
    }

    static BigDecimal amount(Line line, String column) {
        String raw = line.text(column).replaceAll("[,，￥¥\\s]", "");
        if (raw.startsWith("(") && raw.endsWith(")")) raw = "-" + raw.substring(1, raw.length() - 1);
        if (raw.isEmpty()) return BigDecimal.ZERO;
        if (!raw.matches("[+-]?\\d{1,16}(?:\\.\\d{1,8})?"))
            throw new IllegalArgumentException("金额格式有误：" + line.source().name() + " / " + line.sheet() + " / " + line.number() + " 行");
        return new BigDecimal(raw);
    }

    static Map<String, Object> detail(Line line, Object... fields) {
        var values = line.location();
        values.putAll(rows(fields));
        return values;
    }

    static String key(String value) { return Normalizer.normalize(value.strip(), Normalizer.Form.NFKC).toLowerCase(Locale.ROOT); }
    private static String compare(String value) { return key(value).replaceAll("[\\p{Z}\\p{P}\\s]", ""); }

    private record RawLine(int number, List<String> values) {}
    private record Match(int left, int right, int score) {}
    private record LedgerRow(String account, BigDecimal weight, Map<String, Object> details) {}
    record Line(SpecialistToolbox.Source source, String sheet, int number, Map<String, String> values) {
        String text(String label) { return label == null ? "" : values.getOrDefault(label, ""); }
        Map<String, Object> location() { return source.location("工作表", sheet, "原始行号", number); }
    }
    record Table(String sheet, List<String> headings, List<Line> lines) {
        String optional(String... labels) {
            var actual = headings.stream().map(TabularTools::key).toList();
            return Arrays.stream(labels).map(TabularTools::key).filter(actual::contains).findFirst().orElse(null);
        }
        String require(String... labels) {
            String actual = optional(labels);
            if (actual == null) throw new IllegalArgumentException("工作表「" + sheet + "」缺少列：" + String.join(" / ", labels));
            return actual;
        }
    }
}
