package cn.shenji.web.run;

import static cn.shenji.web.run.RunRecords.*;

import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@RestController
@RequestMapping("/api/v1")
class RunController {
    private final RunService runs;
    private final RunEventStream streams;
    private final AuditToolRegistry tools;
    private final BuiltInSkills skills;

    RunController(RunService runs, RunEventStream streams, AuditToolRegistry tools, BuiltInSkills skills) {
        this.runs = runs;
        this.streams = streams;
        this.tools = tools;
        this.skills = skills;
    }

    @GetMapping("/tools")
    List<AuditToolRegistry.ToolInfo> tools() {
        return tools.list();
    }

    @GetMapping("/skills")
    List<BuiltInSkills.SkillInfo> skills() {
        return skills.list();
    }

    @GetMapping("/projects/{projectId}/builtin-skills")
    List<BuiltInSkills.ProjectSkill> builtinSkills(@PathVariable String projectId) { return skills.projectSkills(projectId); }

    @PutMapping("/projects/{projectId}/builtin-skills/{id}")
    BuiltInSkills.ProjectSkill builtinSkill(@PathVariable String projectId, @PathVariable String id, @RequestBody Enabled request) {
        if (request.enabled() == null) throw new IllegalArgumentException("缺少技能启停值");
        return skills.setEnabled(projectId, id, request.enabled());
    }

    record Enabled(Boolean enabled) {}

    @GetMapping("/projects/{projectId}/runs")
    List<RunView> list(@PathVariable String projectId) {
        return runs.list(projectId);
    }

    @PostMapping("/projects/{projectId}/runs")
    @ResponseStatus(HttpStatus.ACCEPTED)
    RunView create(@PathVariable String projectId, @RequestBody CreateRun request,
            @RequestHeader(name = "Idempotency-Key", required = false) String key) {
        return runs.create(projectId, request, key);
    }

    @GetMapping("/runs/{id}")
    RunView get(@PathVariable String id, @RequestParam(required = false) String projectId) {
        runs.checkAccess(id, projectId);
        return runs.get(id);
    }

    @GetMapping("/runs/{id}/journal")
    List<Event> journal(@PathVariable String id, @RequestParam(required = false) String projectId, @RequestParam(defaultValue = "0") long after,
            @RequestParam(defaultValue = "200") int limit) {
        runs.checkAccess(id, projectId);
        return runs.events(id, Math.max(0L, after), Math.max(1, Math.min(limit, 1_000)));
    }

    @GetMapping(value = "/runs/{id}/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    SseEmitter events(@PathVariable String id, @RequestParam(required = false) String projectId, @RequestParam(defaultValue = "0") long after,
            @RequestHeader(name = "Last-Event-ID", required = false) String lastEventId) {
        runs.checkAccess(id, projectId);
        if (lastEventId != null && !lastEventId.isBlank()) {
            try {
                after = Math.max(after, Long.parseLong(lastEventId));
            } catch (NumberFormatException failure) {
                throw new IllegalArgumentException("Last-Event-ID 必须为数字");
            }
        }
        return streams.open(id, Math.max(0L, after));
    }

    @PostMapping("/runs/{id}/cancel")
    RunView cancel(@PathVariable String id, @RequestParam(required = false) String projectId) {
        runs.checkAccess(id, projectId);
        return runs.cancel(id);
    }

    @PostMapping("/runs/{id}/decision")
    RunView decide(@PathVariable String id, @RequestParam(required = false) String projectId, @RequestBody Decision decision) {
        runs.checkAccess(id, projectId);
        return runs.decide(id, decision);
    }
}
