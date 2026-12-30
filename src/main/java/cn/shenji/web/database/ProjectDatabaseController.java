package cn.shenji.web.database;

import cn.shenji.web.workspace.WorkspaceService;
import java.util.List;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/projects/{projectId}/databases")
class ProjectDatabaseController {
    private final ProjectDatabaseService databases;

    ProjectDatabaseController(ProjectDatabaseService databases) { this.databases = databases; }

    @GetMapping
    List<WorkspaceService.Entry> files(@PathVariable String projectId) { return databases.files(projectId); }

    @GetMapping("/{id}/tables")
    List<ProjectDatabaseService.Table> tables(@PathVariable String projectId, @PathVariable String id,
            @RequestParam(required = false) String versionId) {
        return databases.tables(projectId, id, versionId);
    }

    @GetMapping("/{id}/columns")
    List<ProjectDatabaseService.Column> columns(@PathVariable String projectId, @PathVariable String id,
            @RequestParam(required = false) String versionId, @RequestParam String table) {
        return databases.columns(projectId, id, versionId, table);
    }

    @PostMapping("/{id}/query")
    ProjectDatabaseService.QueryResult query(@PathVariable String projectId, @PathVariable String id, @RequestBody Query query) {
        return databases.query(projectId, id, query.versionId(), query.sql(), query.limit());
    }

    record Query(String versionId, String sql, Integer limit) {}
}
