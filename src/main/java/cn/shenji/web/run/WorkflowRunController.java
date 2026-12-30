package cn.shenji.web.run;

import static cn.shenji.web.run.RunRecords.*;

import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/projects/{projectId}")
class WorkflowRunController {
    private final WorkflowRunService workflows;
    private final RunStore runs;

    WorkflowRunController(WorkflowRunService workflows, RunStore runs) {
        this.workflows = workflows;
        this.runs = runs;
    }

    @PostMapping("/workflows/{id}/versions/{version}/runs")
    @ResponseStatus(HttpStatus.ACCEPTED)
    RunView start(@PathVariable String projectId, @PathVariable String id, @PathVariable int version,
            @RequestBody WorkflowRunService.Start body, @RequestHeader(name = "Idempotency-Key", required = false) String key) {
        return workflows.start(projectId, id, version, "canvas", body, key);
    }

    @GetMapping("/workflows/{id}/runs")
    List<RunView> history(@PathVariable String projectId, @PathVariable String id) {
        return workflows.history(projectId, id);
    }

    @GetMapping("/workflow-runs/{id}")
    RunView get(@PathVariable String projectId, @PathVariable String id) { return workflows.get(projectId, id); }

    @GetMapping("/workflow-runs/{id}/journal")
    List<Event> journal(@PathVariable String projectId, @PathVariable String id, @RequestParam(defaultValue = "0") long after) {
        workflows.require(projectId, id);
        return runs.events(id, Math.max(0, after), 200);
    }

    @PostMapping("/workflow-runs/{id}/retry")
    RunView retry(@PathVariable String projectId, @PathVariable String id) { return workflows.retry(projectId, id); }
}
