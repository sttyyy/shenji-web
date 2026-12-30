package cn.shenji.web.database;

import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/projects/{project}/database-connections")
class RemoteJdbcController {
    private final RemoteJdbcService jdbc;
    RemoteJdbcController(RemoteJdbcService jdbc) { this.jdbc = jdbc; }

    @GetMapping
    List<RemoteJdbcService.View> list(@PathVariable String project) { return jdbc.list(project); }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    RemoteJdbcService.View create(@PathVariable String project, @RequestBody RemoteJdbcService.Input form) {
        return jdbc.save(project, null, form);
    }

    @PutMapping("/{id}")
    RemoteJdbcService.View edit(@PathVariable String project, @PathVariable String id, @RequestBody RemoteJdbcService.Input form) {
        return jdbc.save(project, id, form);
    }

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void remove(@PathVariable String project, @PathVariable String id) { jdbc.remove(project, id); }

    @PostMapping("/{id}/test")
    Map<String, Object> test(@PathVariable String project, @PathVariable String id) {
        var tables = jdbc.tables(project, id);
        if (tables.isEmpty()) throw new IllegalArgumentException("连接已建立，账号无法读取清单中的授权视图");
        return Map.of("ok", true, "views", tables.size());
    }

    @GetMapping("/{id}/tables")
    List<RemoteJdbcService.Relation> tables(@PathVariable String project, @PathVariable String id) { return jdbc.tables(project, id); }

    @GetMapping("/{id}/columns")
    List<RemoteJdbcService.Column> columns(@PathVariable String project, @PathVariable String id, @RequestParam String table) {
        return jdbc.columns(project, id, table);
    }

    @PostMapping("/{id}/query")
    RemoteJdbcService.Result query(@PathVariable String project, @PathVariable String id, @RequestBody RemoteJdbcService.Query query) {
        return jdbc.query(project, id, query);
    }
}
