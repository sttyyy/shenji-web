package cn.shenji.web.project;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
public class ProjectService {
    private final JdbcTemplate jdbc;

    public ProjectService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public List<Project> list() {
        return jdbc.query("SELECT * FROM projects ORDER BY updated_at DESC, id", this::read);
    }

    public Project get(String id) {
        return jdbc.query("SELECT * FROM projects WHERE id = ?", this::read, id).stream().findFirst()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "项目不存在"));
    }

    public Project create(String name, String description) {
        if (name == null || name.isBlank() || name.length() > 120) {
            throw new IllegalArgumentException("项目名称应为 1 至 120 个字符");
        }
        if (description != null && description.length() > 2_000) {
            throw new IllegalArgumentException("项目说明不能超过 2000 个字符");
        }
        String now = Instant.now().toString();
        Project project = new Project(UUID.randomUUID().toString(), name.strip(),
                description == null ? "" : description.strip(), now, now);
        jdbc.update("INSERT INTO projects (id, name, description, created_at, updated_at) VALUES (?,?,?,?,?)",
                project.id(), project.name(), project.description(), now, now);
        return project;
    }

    private Project read(ResultSet row, int index) throws SQLException {
        return new Project(row.getString("id"), row.getString("name"), row.getString("description"),
                row.getString("created_at"), row.getString("updated_at"));
    }

    public record Project(String id, String name, String description, String createdAt, String updatedAt) {}
}
