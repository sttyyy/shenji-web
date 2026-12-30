package cn.shenji.web.workflow;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

@RestController
@RequestMapping("/api/v1/projects/{projectId}/workflows")
class WorkflowController {
    private final WorkflowService workflows;
    private final WorkflowCatalog catalog;

    WorkflowController(WorkflowService workflows, WorkflowCatalog catalog) {
        this.workflows = workflows;
        this.catalog = catalog;
    }

    @GetMapping
    List<WorkflowService.Draft> list(@PathVariable String projectId) { return workflows.list(projectId); }

    @GetMapping("/catalog")
    Map<String, Object> catalog() { return Map.of("nodes", catalog.nodeTypes(), "tools", catalog.tools()); }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    WorkflowService.Draft create(@PathVariable String projectId, @RequestBody Create request) {
        return workflows.create(projectId, request.template(), request.name(), request.description());
    }

    @PostMapping("/suggest")
    @ResponseStatus(HttpStatus.CREATED)
    WorkflowService.Draft suggest(@PathVariable String projectId, @RequestBody Create request) {
        return workflows.suggest(projectId, request.description());
    }

    @GetMapping("/{id}")
    ResponseEntity<WorkflowService.Draft> get(@PathVariable String projectId, @PathVariable String id) {
        return draft(workflows.get(projectId, id));
    }

    @PutMapping("/{id}")
    ResponseEntity<WorkflowService.Draft> save(@PathVariable String projectId, @PathVariable String id,
            @RequestHeader("If-Match") String etag, @RequestBody WorkflowDefinition definition) {
        return draft(workflows.save(projectId, id, revision(etag), definition));
    }

    @PostMapping("/{id}/copy")
    @ResponseStatus(HttpStatus.CREATED)
    WorkflowService.Draft copy(@PathVariable String projectId, @PathVariable String id) {
        return workflows.copy(projectId, id);
    }

    @GetMapping("/{id}/export")
    Map<String, Object> export(@PathVariable String projectId, @PathVariable String id) {
        return Map.of("format", "shenji.workflow", "schemaVersion", 1, "definition", workflows.get(projectId, id).definition());
    }

    @PostMapping("/validate")
    WorkflowCompiler.Check validate(@PathVariable String projectId, @RequestBody WorkflowDefinition definition) {
        return workflows.validate(projectId, definition);
    }

    @PostMapping("/imports/preview")
    WorkflowService.ImportPreview preview(@PathVariable String projectId, @RequestParam MultipartFile file) throws IOException {
        return workflows.preview(projectId, checkedBytes(file));
    }

    @PostMapping("/imports")
    @ResponseStatus(HttpStatus.CREATED)
    WorkflowService.Draft importDraft(@PathVariable String projectId, @RequestParam MultipartFile file,
            @RequestParam String sha256) throws IOException {
        return workflows.importDraft(projectId, checkedBytes(file), sha256);
    }

    @GetMapping("/{id}/revisions")
    List<WorkflowService.Revision> revisions(@PathVariable String projectId, @PathVariable String id) {
        return workflows.revisions(projectId, id);
    }

    @PostMapping("/{id}/revisions/{savedRevision}/restore")
    ResponseEntity<WorkflowService.Draft> restore(@PathVariable String projectId, @PathVariable String id,
            @PathVariable int savedRevision, @RequestHeader("If-Match") String etag) {
        return draft(workflows.restore(projectId, id, revision(etag), savedRevision));
    }

    @PostMapping("/{id}/versions")
    WorkflowService.Published publish(@PathVariable String projectId, @PathVariable String id,
            @RequestHeader("If-Match") String etag) {
        return workflows.publish(projectId, id, revision(etag));
    }

    @GetMapping("/{id}/versions")
    List<WorkflowService.Version> versions(@PathVariable String projectId, @PathVariable String id) {
        return workflows.versions(projectId, id);
    }

    @GetMapping("/{id}/versions/{version}")
    WorkflowService.Published version(@PathVariable String projectId, @PathVariable String id, @PathVariable int version) {
        return workflows.published(projectId, id, version);
    }

    @PutMapping("/{id}/exposure")
    WorkflowService.Draft expose(@PathVariable String projectId, @PathVariable String id,
            @RequestBody WorkflowService.Exposure exposure) {
        return workflows.expose(projectId, id, exposure);
    }

    @GetMapping("/chat-tools")
    List<WorkflowService.Published> chatTools(@PathVariable String projectId) {
        return workflows.exposed(projectId, "chat");
    }

    @GetMapping("/settings")
    WorkflowService.Settings settings(@PathVariable String projectId) { return workflows.settings(projectId); }

    @PutMapping("/settings")
    WorkflowService.Settings configure(@PathVariable String projectId, @RequestBody WorkflowService.SettingsWrite request) {
        return workflows.configure(projectId, request);
    }

    @PostMapping("/settings/token")
    ResponseEntity<WorkflowService.Token> token(@PathVariable String projectId) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(workflows.rotate(projectId));
    }

    private static byte[] checkedBytes(MultipartFile file) throws IOException {
        if (file.getSize() > 1024 * 1024) throw new IllegalArgumentException("工作流文件上限为 1 MiB");
        return file.getBytes();
    }

    private static ResponseEntity<WorkflowService.Draft> draft(WorkflowService.Draft value) {
        return ResponseEntity.ok().eTag("\"" + value.revision() + "\"").body(value);
    }

    private static int revision(String etag) {
        try {
            return Integer.parseInt(etag.replace("\"", ""));
        } catch (NumberFormatException failure) {
            throw new IllegalArgumentException("If-Match 必须包含有效草稿修订号");
        }
    }

    record Create(String template, String name, String description) {}
}
