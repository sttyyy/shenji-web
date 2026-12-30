package cn.shenji.web.run;

import cn.shenji.web.model.ModelService;
import cn.shenji.web.toolbox.SpecialistCatalog;
import cn.shenji.web.toolbox.SpecialistToolbox;
import cn.shenji.web.workflow.IsolatedWorkflowWorker;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1")
class SpecialistController {
    private final SpecialistToolbox tools;
    private final RunService runs;
    private final IsolatedWorkflowWorker workers;
    SpecialistController(SpecialistToolbox tools, RunService runs, IsolatedWorkflowWorker workers) {
        this.tools = tools; this.runs = runs; this.workers = workers;
    }

    @GetMapping("/projects/{project}/toolbox")
    List<SpecialistToolbox.Availability> catalog(@PathVariable String project) { return tools.catalog(project); }

    @PutMapping("/projects/{project}/toolbox/{id}/enabled")
    SpecialistToolbox.Availability enable(@PathVariable String project, @PathVariable String id, @RequestBody Toggle toggle) {
        if (toggle.enabled() == null) throw new IllegalArgumentException("请指定工具启用状态");
        return tools.enable(project, id, toggle.enabled());
    }

    @PostMapping("/projects/{project}/toolbox/{id}/preflight")
    SpecialistToolbox.Check preflight(@PathVariable String project, @PathVariable String id, @RequestBody Input input) {
        return tools.preflight(project, id, input.sources(), input.parameters());
    }

    @PostMapping("/projects/{project}/toolbox/table-merge/suggest-mapping")
    Map<String, Object> suggest(@PathVariable String project, @RequestBody MappingRequest input) throws IOException {
        return tools.suggestMappings(project, input.sources(), input.parameters(), input.modelId());
    }

    @PostMapping("/projects/{project}/toolbox/{id}/runs")
    @ResponseStatus(HttpStatus.ACCEPTED)
    RunRecords.RunView run(@PathVariable String project, @PathVariable String id, @RequestBody Input input,
            @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        return submit(runs, project, id, input, key, null);
    }

    static RunRecords.RunView submit(RunService runs, String project, String id, Input input, String key, String parent) {
        var tool = SpecialistCatalog.find(id);
        if (tool == null) throw new IllegalArgumentException("未知专项工具");
        var files = input.sources() == null ? List.<SpecialistToolbox.Reference>of() : input.sources();
        var options = input.parameters() == null ? Map.<String, Object>of() : input.parameters();
        var body = new RunRecords.CreateRun("专项核查 · " + tool.name(), ModelService.LOCAL_ID, "task", id,
                List.of(), Map.of("sources", files, "parameters", options), List.of("xlsx"), null,
                input.requireApproval(), parent, null, "low", List.of(), "", "", false);
        return runs.create(project, body, key);
    }

    @GetMapping("/settings/runtime")
    Map<String, Object> runtime() {
        return Map.of("java", Runtime.version().feature(), "workers", List.of("python", "node", "shell", "specialist")
                .stream().map(id -> Map.of("id", id, "image", java.util.Objects.toString(workers.image(id), ""))).toList(),
                "webHosts", tools.webHosts());
    }

    @PostMapping("/settings/runtime/test")
    Object test() throws InterruptedException {
        try { return workers.specialist(Map.of("operation", "health"), () -> true); }
        catch (IOException failure) { throw new IllegalArgumentException("专项 Worker 未返回健康状态，请检查本机容器与镜像"); }
    }

    record Input(List<SpecialistToolbox.Reference> sources, Map<String, Object> parameters, Boolean requireApproval) {}
    record MappingRequest(List<SpecialistToolbox.Reference> sources, Map<String, Object> parameters, String modelId) {}
    record Toggle(Boolean enabled) {}
}
