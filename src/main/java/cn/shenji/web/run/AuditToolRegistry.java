package cn.shenji.web.run;

import static cn.shenji.web.run.RunRecords.*;

import cn.shenji.web.audit.AuditEngine;
import cn.shenji.web.audit.AuditVerdict;
import cn.shenji.web.toolbox.SpecialistCatalog;
import cn.shenji.web.toolbox.SpecialistToolbox;
import cn.shenji.web.workspace.WorkspaceService;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.stereotype.Component;

@Component
class AuditToolRegistry {
    private static final List<ToolInfo> TOOLS = List.of(
            new ToolInfo("reconcile", "银行流水核对", "规则计算", "核对银行流水和记账凭证，保留匹配依据和源行。",
                    List.of("bankFileId", "voucherFileId", "dateWindow")),
            new ToolInfo("cost", "工程量价差复核", "规则计算", "按清单量价和结算量价拆分工程金额差异。",
                    List.of("bidQuantity", "bidPrice", "settlementQuantity", "settlementPrice")),
            new ToolInfo("anomaly", "凭证重复疑点", "规则计算", "筛查可能重复的凭证并列明来源。",
                    List.of("fileId")));

    private final AuditEngine audits;
    private final WorkspaceService workspace;
    private final SpecialistToolbox specialist;

    AuditToolRegistry(AuditEngine audits, WorkspaceService workspace, SpecialistToolbox specialist) {
        this.audits = audits;
        this.workspace = workspace;
        this.specialist = specialist;
    }

    List<ToolInfo> list() {
        return java.util.stream.Stream.concat(TOOLS.stream(), SpecialistCatalog.tools().stream().map(tool ->
                new ToolInfo(tool.id(), tool.name(), tool.group(), tool.description(), List.of("sources", "parameters")))).toList();
    }

    String requireTool(String requested) {
        String kind = requested.strip().toLowerCase(Locale.ROOT);
        if (kind.equals("chat") || SpecialistCatalog.find(kind) != null || TOOLS.stream().anyMatch(tool -> tool.id().equals(kind))) {
            return kind;
        }
        throw new IllegalArgumentException("未知审计场景：" + requested);
    }

    Map<String, FileInput> freeze(String projectId, RunInput input, Map<String, FileInput> inherited) {
        Map<String, FileInput> references = new LinkedHashMap<>();
        if (SpecialistCatalog.find(input.kind()) != null) {
            var request = specialist.references(input.inputs().get("sources"));
            if (request.isEmpty() && !input.fileIds().isEmpty()) {
                request = input.fileIds().stream().map(id -> new SpecialistToolbox.Reference(id, null)).toList();
            }
            var checked = specialist.preflight(projectId, input.kind(), request, options(input.inputs()));
            for (int i = 0; i < checked.files().size(); i++) {
                var item = checked.files().get(i);
                references.put("source:" + (i + 1), new FileInput(item.fileId(), item.versionId(),
                        item.projectPath(), item.name(), item.sha256()));
            }
            return references;
        }
        Map<String, FileInput> attachments = new LinkedHashMap<>();
        inherited.values().forEach(file -> attachments.putIfAbsent(file.fileId(), file));
        for (String fileId : input.fileIds()) {
            attachments.computeIfAbsent(fileId, id -> freezeFile(projectId, id, null));
        }
        switch (input.kind()) {
            case "reconcile" -> {
                FileInput bank = input.automatic() ? matchingAttachment(attachments, input.prompt(), "银行流水|交易流水|对账单|流水")
                        : attachments.get(at(input.fileIds(), 0));
                FileInput voucher = input.automatic() ? matchingAttachment(attachments, input.prompt(), "记账凭证|凭证|序时账|明细账|总账")
                        : attachments.get(at(input.fileIds(), 1));
                freezeOne(projectId, input, references, "bankFileId", "bankVersionId", bank);
                freezeOne(projectId, input, references, "voucherFileId", "voucherVersionId", voucher);
            }
            case "anomaly" -> {
                FileInput candidate = attachments.size() == 1 ? attachments.values().iterator().next()
                        : input.automatic() ? matchingAttachment(attachments, input.prompt(), "凭证|分录|序时账|明细账")
                        : attachments.get(at(input.fileIds(), 0));
                freezeOne(projectId, input, references, "fileId", "versionId", candidate);
            }
            default -> { }
        }
        for (FileInput attachment : attachments.values()) {
            if (references.values().stream().noneMatch(file -> file.fileId().equals(attachment.fileId()))) {
                references.put("attachment:" + attachment.fileId(), attachment);
            }
        }
        return references;
    }

    private FileInput matchingAttachment(Map<String, FileInput> attachments, String prompt, String role) {
        var containsRole = java.util.regex.Pattern.compile(role);
        List<FileInput> named = attachments.values().stream().filter(file -> {
            String name = java.util.regex.Pattern.quote(file.name());
            String explicit = name + "[”\"」』]?\\s*(?:是|为|作为)\\s*(?:" + role + ")"
                    + "|(?:" + role + ")(?:文件)?\\s*(?:是|为|用|[:：])\\s*[“\"「『]?" + name;
            return java.util.regex.Pattern.compile(explicit).matcher(prompt).find();
        }).toList();
        if (!named.isEmpty()) {
            return named.size() == 1 ? named.get(0) : null;
        }
        List<FileInput> matches = attachments.values().stream()
                .filter(file -> containsRole.matcher(file.name()).find()).toList();
        return matches.size() == 1 ? matches.get(0) : null;
    }

    private String at(List<String> items, int index) {
        return items.size() > index ? items.get(index) : null;
    }

    private void freezeOne(String projectId, RunInput input, Map<String, FileInput> references,
            String inputKey, String versionKey, FileInput fallback) {
        String fileId = optionalId(input.inputs().get(inputKey), inputKey);
        if (fileId != null) {
            references.put(inputKey, freezeFile(projectId, fileId, optionalId(input.inputs().get(versionKey), versionKey)));
        } else if (fallback != null) {
            references.put(inputKey, fallback);
        }
    }

    private FileInput freezeFile(String projectId, String fileId, String versionId) {
        var version = workspace.resolveVersion(projectId, fileId, versionId);
        return new FileInput(fileId, version.id(), version.path(), version.name(), version.sha256());
    }

    List<RequiredInput> missingInputs(RunInput input, Map<String, FileInput> versions) {
        if (SpecialistCatalog.find(input.kind()) != null) return List.of();
        return switch (input.kind()) {
            case "reconcile" -> {
                var bank = versions.get("bankFileId");
                var voucher = versions.get("voucherFileId");
                if (bank != null && voucher != null && bank.fileId().equals(voucher.fileId())) {
                    yield List.of(new RequiredInput("voucherFileId", "与银行流水不同的记账凭证文件"));
                }
                yield List.of(new RequiredInput("bankFileId", "银行流水文件"),
                                new RequiredInput("voucherFileId", "记账凭证或序时账文件")).stream()
                        .filter(field -> !versions.containsKey(field.key())).toList();
            }
            case "anomaly" -> versions.containsKey("fileId") ? List.of()
                    : List.of(new RequiredInput("fileId", "凭证明细文件"));
            case "cost" -> List.of(new RequiredInput("bidQuantity", "清单工程量"),
                            new RequiredInput("bidPrice", "清单单价"),
                            new RequiredInput("settlementQuantity", "结算工程量"),
                            new RequiredInput("settlementPrice", "结算单价")).stream()
                    .filter(field -> missingValue(input.inputs().get(field.key()))).toList();
            default -> List.of(new RequiredInput("auditGoal", "审计目标"));
        };
    }

    private boolean missingValue(Object value) {
        return value == null || value instanceof String text && text.isBlank();
    }

    AuditVerdict execute(StoredRun run) throws IOException {
        return switch (run.kind()) {
            case "reconcile" -> {
                FileInput bank = requireFile(run, "bankFileId", "银行流水");
                FileInput voucher = requireFile(run, "voucherFileId", "记账凭证");
                if (bank.fileId().equals(voucher.fileId()) && bank.versionId().equals(voucher.versionId())) {
                    throw new IllegalArgumentException("银行流水和记账凭证需要分别指定");
                }
                int days = integer(run.inputs().get("dateWindow"), 2);
                yield audits.reconcile(stage(run, bank), stage(run, voucher), days, bank.name(), voucher.name());
            }
            case "cost" -> audits.costDelta(decimal(run, "bidQuantity", "清单工程量"),
                    decimal(run, "bidPrice", "清单单价"), decimal(run, "settlementQuantity", "结算工程量"),
                    decimal(run, "settlementPrice", "结算单价"));
            case "anomaly" -> {
                FileInput file = requireFile(run, "fileId", "凭证明细");
                yield audits.findDuplicateVouchers(stage(run, file), file.name());
            }
            default -> throw new IllegalArgumentException("未知审计工具");
        };
    }

    SpecialistToolbox.Result specialist(StoredRun run, java.util.function.BooleanSupplier active) throws IOException {
        var sources = run.inputVersions().entrySet().stream().filter(item -> item.getKey().startsWith("source:"))
                .sorted(Map.Entry.comparingByKey())
                .map(item -> new SpecialistToolbox.Reference(item.getValue().fileId(), item.getValue().versionId())).toList();
        return specialist.execute(run.projectId(), run.kind(), sources, options(run.inputs()), run.requireApproval(), active);
    }

    static Map<String, Object> options(Map<String, Object> inputs) {
        Object raw = inputs == null ? null : inputs.get("parameters");
        return raw == null ? Map.of() : WorkflowNodeOperations.object(raw, "工具参数");
    }

    private String optionalId(Object value, String field) {
        if (value == null) {
            return null;
        }
        if (!(value instanceof String id) || id.isBlank() || id.length() > 120) {
            throw new IllegalArgumentException(field + " 必须为有效标识");
        }
        return id.strip();
    }

    private FileInput requireFile(StoredRun run, String key, String description) {
        FileInput file = run.inputVersions().get(key);
        if (file == null) {
            throw new IllegalArgumentException("请为任务选择" + description + "文件");
        }
        return file;
    }

    private Path stage(StoredRun run, FileInput file) throws IOException {
        return workspace.stage(run.projectId(), file.fileId(), file.versionId());
    }

    private BigDecimal decimal(StoredRun run, String key, String label) {
        Object value = run.inputs().get(key);
        if (!(value instanceof String) && !(value instanceof Number)) {
            throw new IllegalArgumentException("请输入" + label);
        }
        try {
            String number = value.toString().strip();
            if (!number.matches("[+-]?\\d{1,16}(?:\\.\\d{1,8})?")) {
                throw new NumberFormatException("超出小数格式");
            }
            return new BigDecimal(number);
        } catch (NumberFormatException failure) {
            throw new IllegalArgumentException(label + "应为数字，整数部分最多 16 位，小数部分最多 8 位");
        }
    }

    private int integer(Object value, int fallback) {
        if (value == null) {
            return fallback;
        }
        try {
            int window = new BigDecimal(value.toString()).intValueExact();
            if (window >= 0 && window <= 365) {
                return window;
            }
        } catch (ArithmeticException | NumberFormatException ignored) {
            // The caller gets the same bound and format message.
        }
        throw new IllegalArgumentException("日期窗口必须为 0 至 365 的整数");
    }

    public record ToolInfo(String id, String name, String category, String description, List<String> inputs) {}
}
