package cn.shenji.web.run;

import cn.shenji.web.model.ModelService.TokenUsage;
import java.util.List;
import java.util.Map;

public final class RunRecords {
    private RunRecords() {}

    public record CreateRun(String prompt, String modelId, String mode, String kind, List<String> fileIds,
            Map<String, Object> inputs, List<String> formats, String idempotencyKey, Boolean requireApproval,
            String parentRunId, String skillId, String reasoningMode, List<String> knowledgeIds,
            String agentId, String connectorId, Boolean webSearch) {}

    public record FileInput(String fileId, String versionId, String path, String name, String sha256) {}

    record RunInput(String prompt, String modelId, String mode, String kind, List<String> fileIds,
            Map<String, Object> inputs, List<String> formats, boolean requireApproval, String parentRunId,
            String skillId, String skillVersion, boolean automatic, AgentOptions options) {}

    record AgentOptions(String reasoningMode, List<String> knowledgeIds, String agentId, String agentVersion,
            String agentInstructions, String skillInstructions, List<String> toolIds, String connectorId,
            String connectorProtocol, Integer connectorRevision, String modelFingerprint, List<SkillBinding> skillBindings,
            String intent, Boolean webSearch, List<WorkflowToolBinding> workflowTools) {
        AgentOptions {
            reasoningMode = reasoningMode == null ? "medium" : reasoningMode;
            knowledgeIds = knowledgeIds == null ? List.of() : List.copyOf(knowledgeIds);
            toolIds = toolIds == null ? null : List.copyOf(toolIds);
            skillBindings = skillBindings == null ? List.of() : List.copyOf(skillBindings);
            workflowTools = workflowTools == null ? List.of() : List.copyOf(workflowTools);
        }
    }

    record SkillBinding(String id, String name, String description, String version, String instructions) {}
    record WorkflowToolBinding(String id, int version) {}

    public record RequiredInput(String key, String label) {}

    record StoredRun(String id, String projectId, String prompt, String status, String modelId, String mode,
            String kind, Map<String, Object> inputs, Map<String, FileInput> inputVersions, List<String> formats,
            boolean requireApproval, String requestHash, int attempt, Map<String, Object> result, String error,
            String createdAt, String updatedAt, String parentRunId, String skillId, String skillVersion,
            AgentOptions options) {
        String intent() {
            if (options.intent() != null) {
                return options.intent();
            }
            return "chat".equals(kind) ? "chat" : "audit";
        }

        RunView view(Approval approval, String threadId) {
            return new RunView(id, projectId, prompt, status, modelId, mode, kind, inputs, inputVersions, formats,
                    result, error, approval, attempt, createdAt, updatedAt, parentRunId, skillId, skillVersion,
                    options.reasoningMode(), options.knowledgeIds(), options.agentId(), options.connectorId(), threadId, intent(), options.webSearch());
        }
    }

    public record RunView(String id, String projectId, String prompt, String status, String modelId, String mode,
            String kind, Map<String, Object> inputs, Map<String, FileInput> inputVersions, List<String> formats,
            Map<String, Object> result, String error, Approval approval, int attempt, String createdAt,
            String updatedAt, String parentRunId, String skillId, String skillVersion, String reasoningMode,
            List<String> knowledgeIds, String agentId, String connectorId, String threadId, String intent, Boolean webSearch) {}

    static String typedPrompt(String text) {
        int quote = text.indexOf("\n\n工作区引用｜");
        return (quote < 0 ? text : text.substring(0, quote)).strip();
    }

    static Map<String, Object> usage(StoredRun run, TokenUsage amount, String requestId, String role, String stage) {
        return Map.of("input", amount.input(), "output", amount.output(), "total", amount.total(),
                "requestId", requestId, "role", role, "stage", stage, "attempt", run.attempt());
    }

    public record Event(long seq, String runId, String type, Map<String, Object> data, String createdAt) {}

    public record Approval(String runId, String status, String requestHash, String createdAt,
            String decidedAt, String reason, String nodeId, String expiresAt) {
        public Approval(String runId, String status, String requestHash, String createdAt, String decidedAt, String reason) {
            this(runId, status, requestHash, createdAt, decidedAt, reason, null, null);
        }
    }

    public record Decision(Boolean approve, String reason, String requestHash) {
        public Decision(Boolean approve, String reason) { this(approve, reason, null); }
    }
}
