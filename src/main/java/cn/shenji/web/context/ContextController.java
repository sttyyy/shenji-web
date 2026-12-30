package cn.shenji.web.context;

import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1")
class ContextController {
    private final ContextService context;

    ContextController(ContextService context) {
        this.context = context;
    }

    @GetMapping("/context/settings")
    ContextService.Settings settings() {
        return context.settings();
    }

    @PutMapping("/context/settings")
    ContextService.Settings configure(@RequestBody ContextService.Settings settings) {
        return context.configure(settings);
    }

    @GetMapping("/projects/{projectId}/context")
    ContextService.Snapshot snapshot(@PathVariable String projectId, @RequestParam(required = false) String threadId,
                                     @RequestParam(required = false) String query) {
        return context.prepare(projectId, threadId, query);
    }

    @GetMapping("/projects/{projectId}/context/history")
    List<ContextService.Turn> history(@PathVariable String projectId, @RequestParam(required = false) String threadId,
                                      @RequestParam(defaultValue = "0") long after,
                                      @RequestParam(defaultValue = "100") int limit) {
        return context.history(projectId, threadId, after, limit);
    }

    @PostMapping("/projects/{projectId}/context/commands")
    ContextService.CommandResult command(@PathVariable String projectId, @RequestBody ContextCommand request) {
        return context.command(projectId, request.threadId(), request.command());
    }

    @GetMapping("/projects/{projectId}/context/facts")
    List<ContextService.Fact> facts(@PathVariable String projectId, @RequestParam(required = false) String scope) {
        return context.facts(projectId, scope);
    }

    @PostMapping("/projects/{projectId}/context/facts")
    @ResponseStatus(HttpStatus.CREATED)
    ContextService.Fact add(@PathVariable String projectId, @RequestBody FactInput request) {
        return context.createFact(projectId, request.scope(), request.text());
    }

    @PutMapping("/projects/{projectId}/context/facts/{factId}")
    ContextService.Fact update(@PathVariable String projectId, @PathVariable String factId,
                               @RequestBody FactInput request) {
        return context.updateFact(projectId, factId, request.text(), request.version());
    }

    @DeleteMapping("/projects/{projectId}/context/facts/{factId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void remove(@PathVariable String projectId, @PathVariable String factId,
                @RequestParam(required = false) Integer version) {
        context.deleteFact(projectId, factId, version);
    }

    record ContextCommand(String threadId, String command) {}
    record FactInput(String scope, String text, int version) {}
}
