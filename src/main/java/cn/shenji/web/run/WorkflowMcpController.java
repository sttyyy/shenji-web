package cn.shenji.web.run;

import cn.shenji.web.workflow.WorkflowService;
import cn.shenji.web.workflow.WorkflowService.Published;
import cn.shenji.web.workspace.WorkspaceService;
import java.nio.charset.StandardCharsets;
import java.security.Principal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;

@RestController
@RequestMapping(WorkflowService.MCP_PATH)
class WorkflowMcpController {
    private static final String PROTOCOL = "2025-11-25";
    private static final Set<String> SUPPORTED = Set.of("2025-03-26", "2025-06-18", PROTOCOL);
    private static final Map<String, Object> RUN_SCHEMA = Map.of("type", "object", "properties",
            Map.of("runId", Map.of("type", "string", "description", "MCP 提交返回的运行标识")),
            "required", List.of("runId"), "additionalProperties", false);
    private final WorkflowService definitions;
    private final WorkflowRunService runs;
    private final WorkspaceService workspace;

    WorkflowMcpController(WorkflowService definitions, WorkflowRunService runs, WorkspaceService workspace) {
        this.definitions = definitions;
        this.runs = runs;
        this.workspace = workspace;
    }

    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<?> rpc(Principal caller,
            @RequestHeader(name = "MCP-Protocol-Version", required = false) String protocol, @RequestBody JsonNode request) {
        String project = caller.getName();
        if (protocol != null && !SUPPORTED.contains(protocol)) return ResponseEntity.badRequest().build();
        JsonNode id = request.path("id");
        String method = request.path("method").asString("");
        if (!request.isObject() || !"2.0".equals(request.path("jsonrpc").asString()) || method.isBlank()
                || !(id.isMissingNode() || id.isTextual() || id.isIntegralNumber())) {
            return response(null, "error", Map.of("code", -32600, "message", "JSON-RPC 请求无效"));
        }
        if (id.isMissingNode()) return ResponseEntity.accepted().build();
        JsonNode params = request.path("params");
        try {
            Object result = switch (method) {
                case "initialize" -> {
                    String wanted = params.path("protocolVersion").asString("");
                    yield Map.of("protocolVersion", SUPPORTED.contains(wanted) ? wanted : PROTOCOL,
                            "serverInfo", Map.of("name", "shenji-workflows", "version", "1.0.0"),
                            "capabilities", Map.of("tools", Map.of()),
                            "instructions", "以项目令牌运行已授权工作流，使用 runId 查询状态、结果或取消。");
                }
                case "ping" -> Map.of();
                case "tools/list" -> Map.of("tools", list(project));
                case "tools/call" -> call(project, params);
                default -> null;
            };
            if (result == null) return response(id, "error", Map.of("code", -32601, "message", "方法不存在"));
            return response(id, "result", result);
        } catch (IllegalArgumentException | ResponseStatusException failure) {
            String message = failure instanceof ResponseStatusException status ? status.getReason() : failure.getMessage();
            return response(id, "error", Map.of("code", -32602, "message", Objects.toString(message, "调用参数无效")));
        }
    }

    private List<Map<String, Object>> list(String project) {
        List<Map<String, Object>> tools = new ArrayList<>();
        for (Published version : definitions.exposed(project, "mcp")) {
            var definition = version.compiled().definition();
            tools.add(Map.of("name", version.identifier(), "title", definition.name() + " v" + version.version(),
                    "description", "启动工作流。 " + definition.description(), "inputSchema", startSchema(version)));
        }
        if (!tools.isEmpty()) {
            tools.add(control("workflow_status", "查看工作流状态及待复核节点"));
            tools.add(control("workflow_result", "读取工作流结果和获授权的交付文件引用"));
            tools.add(control("workflow_cancel", "取消工作流运行"));
        }
        return tools;
    }

    private Map<String, Object> call(String project, JsonNode params) {
        String name = params.path("name").asString("");
        JsonNode arguments = params.path("arguments");
        if (!arguments.isMissingNode() && !arguments.isObject()) throw new IllegalArgumentException("工具参数须为对象");
        var values = arguments.isMissingNode() ? Map.<String, Object>of()
                : WorkflowLedger.JSON.convertValue(arguments, WorkflowLedger.OBJECT);
        if (Set.of("workflow_status", "workflow_result", "workflow_cancel").contains(name)) {
            if (!(values.get("runId") instanceof String id) || values.size() != 1) throw new IllegalArgumentException("请提供 runId");
            var stored = owned(project, id);
            var view = name.equals("workflow_cancel") ? runs.cancel(stored) : runs.view(stored);
            Map<String, Object> status = result(view, name.equals("workflow_result"));
            return content(status);
        }
        var version = definitions.exposed(project, "mcp").stream().filter(item -> item.identifier().equals(name)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("工作流工具未启用或已换版"));
        if (!values.keySet().stream().allMatch(Set.of("inputs", "idempotencyKey", "requireApproval")::contains)) {
            throw new IllegalArgumentException("请将工作流参数放入 inputs 对象");
        }
        var inputs = WorkflowNodeOperations.object(values.getOrDefault("inputs", Map.of()), "工作流参数");
        if (values.containsKey("idempotencyKey") && !(values.get("idempotencyKey") instanceof String)
                || values.containsKey("requireApproval") && !(values.get("requireApproval") instanceof Boolean)) {
            throw new IllegalArgumentException("提交标识与复核参数的类型无效");
        }
        var start = new WorkflowRunService.Start(inputs, (String) values.get("idempotencyKey"),
                (Boolean) values.get("requireApproval"), null, null);
        return content(result(runs.start(project, version.workflowId(), version.version(), "mcp", start, null), false));
    }

    private static Map<String, Object> result(RunRecords.RunView run, boolean complete) {
        var response = new LinkedHashMap<String, Object>();
        response.put("runId", run.id());
        response.put("status", run.status());
        response.put("workflowVersion", run.inputs().get("workflowVersion"));
        if (run.error() != null) response.put("message", run.error());
        if (run.approval() != null && run.approval().status().equals("pending")) response.put("approval", run.approval());
        if (complete && run.result() != null) {
            Map<String, Object> full = new LinkedHashMap<>(run.result());
            if (full.get("artifacts") instanceof List<?> artifacts) {
                full.put("artifacts", artifacts.stream().map(value -> {
                    Map<String, Object> artifact = new LinkedHashMap<>(WorkflowNodeOperations.object(value, "交付文件"));
                    artifact.put("downloadUrl", WorkflowService.MCP_PATH + "/artifacts/" + run.id() + "/" + artifact.get("fileId")
                            + "?versionId=" + artifact.get("versionId"));
                    return artifact;
                }).toList());
            }
            response.put("result", full);
        }
        return response;
    }

    @GetMapping("/artifacts/{runId}/{fileId}")
    ResponseEntity<Resource> artifact(Principal caller,
            @PathVariable String runId, @PathVariable String fileId, @RequestParam String versionId) {
        String project = caller.getName();
        var run = owned(project, runId);
        if (run.result() == null || !(run.result().get("artifacts") instanceof List<?> artifacts)
                || artifacts.stream().noneMatch(value -> value instanceof Map<?, ?> artifact
                        && fileId.equals(artifact.get("fileId")) && versionId.equals(artifact.get("versionId")))) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "运行没有此交付文件版本");
        }
        var version = workspace.resolveVersion(project, fileId, versionId);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).contentLength(version.size())
                .contentType(MediaType.parseMediaType(version.mimeType()))
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment()
                        .filename(version.name(), StandardCharsets.UTF_8).build().toString())
                .body(new FileSystemResource(workspace.stage(project, fileId, versionId)));
    }

    private RunRecords.StoredRun owned(String project, String id) {
        var run = runs.require(project, id);
        if (!"mcp".equals(run.inputs().get("entrypoint"))) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "本项目 MCP 无此运行");
        }
        return run;
    }

    private static Map<String, Object> startSchema(Published version) {
        return Map.of("type", "object", "properties", Map.of("inputs", version.inputSchema(),
                "idempotencyKey", Map.of("type", "string", "maxLength", 160),
                "requireApproval", Map.of("type", "boolean", "default", false)),
                "required", List.of("inputs"), "additionalProperties", false);
    }

    private static Map<String, Object> control(String name, String description) {
        return Map.of("name", name, "description", description, "inputSchema", RUN_SCHEMA);
    }

    private static Map<String, Object> content(Map<String, Object> data) {
        return Map.of("structuredContent", data, "content", List.of(Map.of("type", "text",
                "text", WorkflowLedger.JSON.writeValueAsString(data))));
    }

    private static ResponseEntity<Map<String, Object>> response(JsonNode id, String field, Object value) {
        var envelope = new LinkedHashMap<String, Object>();
        envelope.put("jsonrpc", "2.0");
        envelope.put("id", id);
        envelope.put(field, value);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(envelope);
    }
}
