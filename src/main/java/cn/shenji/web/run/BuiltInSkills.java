package cn.shenji.web.run;

import cn.shenji.web.project.ProjectService;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

@Component
class BuiltInSkills {
    private final JdbcTemplate jdbc;
    private final ProjectService projects;
    private final List<Skill> skills = List.of(
            load("bank-flow-reconciliation", "银行流水核对", "reconcile"),
            load("construction-cost-review", "工程量价差复核", "cost"),
            load("duplicate-voucher-review", "凭证重复疑点核查", "anomaly"));

    BuiltInSkills(JdbcTemplate jdbc, ProjectService projects) {
        this.jdbc = jdbc;
        this.projects = projects;
    }

    List<SkillInfo> list() {
        return skills.stream().map(Skill::info).toList();
    }

    Skill byKind(String kind) {
        return skills.stream().filter(skill -> skill.info().kind().equals(kind)).findFirst().orElse(null);
    }

    Skill byKind(String project, String kind) {
        Skill skill = byKind(kind);
        return skill != null && enabled(project, skill.info().id()) ? skill : null;
    }

    boolean enabled(String project, String id) {
        return jdbc.queryForList("SELECT enabled FROM project_builtin_skill_settings WHERE project_id=? AND skill_id=?",
                Integer.class, project, id).stream().findFirst().orElse(1) != 0;
    }

    List<ProjectSkill> projectSkills(String project) {
        projects.get(project);
        return skills.stream().map(skill -> projectSkill(project, skill)).toList();
    }

    ProjectSkill setEnabled(String project, String id, boolean enabled) {
        projects.get(project);
        var skill = require(id);
        jdbc.update("""
                INSERT INTO project_builtin_skill_settings(project_id,skill_id,enabled) VALUES (?,?,?)
                ON CONFLICT(project_id,skill_id) DO UPDATE SET enabled=excluded.enabled
                """, project, id, enabled ? 1 : 0);
        return projectSkill(project, skill);
    }

    private ProjectSkill projectSkill(String project, Skill skill) {
        var info = skill.info();
        return new ProjectSkill(info.id(), info.name(), info.description(), info.version(), info.kind(),
                enabled(project, info.id()), skill.source());
    }

    Skill require(String id) {
        return skills.stream().filter(skill -> skill.info().id().equals(id)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("未找到所选内置技能"));
    }

    private Skill load(String id, String name, String kind) {
        String path = "audit-skills/" + id + "/SKILL.md";
        try (var stream = new ClassPathResource(path).getInputStream()) {
            String source = new String(stream.readAllBytes(), StandardCharsets.UTF_8).replace("\r\n", "\n");
            if (!source.startsWith("---\nname: " + id + "\n")) {
                throw new IllegalStateException("技能名称与目录不一致：" + id);
            }
            int boundary = source.indexOf("\n---\n", 4);
            if (boundary < 0) {
                throw new IllegalStateException("技能缺少元数据结束标识：" + id);
            }
            String description = source.substring(0, boundary).lines().filter(line -> line.startsWith("description: "))
                    .map(line -> line.substring("description: ".length())).findFirst().orElseThrow();
            String instructions = source.substring(boundary + "\n---\n".length()).strip();
            String version = "1.0.0+" + RunJson.digest(source).substring(0, 12);
            return new Skill(new SkillInfo(id, name, description, version, kind), instructions, source);
        } catch (IOException failure) {
            throw new UncheckedIOException("无法读取内置技能：" + id, failure);
        }
    }

    public record SkillInfo(String id, String name, String description, String version, String kind) {}
    public record ProjectSkill(String id, String name, String description, String version, String kind, boolean enabled, String source) {}
    record Skill(SkillInfo info, String instructions, String source) {}
}
