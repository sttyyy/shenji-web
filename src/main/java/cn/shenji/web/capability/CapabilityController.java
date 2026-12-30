package cn.shenji.web.capability;

import cn.shenji.web.project.ProjectService;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;

@RestController
@RequestMapping("/api/v1/projects/{projectId}/capabilities")
class CapabilityController {
    private final CapabilityService service;
    private final CapabilityConnectorClient clients;
    private final AcpTextClient acp;
    private final ProjectService projects;

    CapabilityController(CapabilityService service, CapabilityConnectorClient clients, AcpTextClient acp, ProjectService projects) {
        this.service = service;
        this.clients = clients;
        this.acp = acp;
        this.projects = projects;
    }

    @GetMapping("/catalog")
    CapabilityService.Catalog catalog(@PathVariable String projectId) { return service.catalog(projectId); }

    @GetMapping("/skills")
    List<CapabilityService.SkillView> skills(@PathVariable String projectId) { return service.skills(projectId); }

    @GetMapping("/skills/applicable")
    List<CapabilityService.SkillCandidate> applicable(@PathVariable String projectId,
            @RequestParam(defaultValue = "") String context) { return service.applicableSkills(projectId, context); }

    @GetMapping("/skills/{id}")
    CapabilityService.SkillView skill(@PathVariable String projectId, @PathVariable String id) {
        return service.skill(projectId, id);
    }

    @PostMapping("/skills")
    @ResponseStatus(HttpStatus.CREATED)
    CapabilityService.SkillView createSkill(@PathVariable String projectId, @RequestBody SkillWrite request) {
        return service.createSkill(projectId, request.source());
    }

    @PostMapping(value = "/skills/import", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    CapabilityService.SkillView importSkill(@PathVariable String projectId, @RequestParam MultipartFile file) throws IOException {
        if (file.getSize() > SkillSource.MAX_ARCHIVE) throw new IllegalArgumentException("技能文件不能超过 8 MiB");
        return service.importSkill(projectId, file.getOriginalFilename(), file.getBytes());
    }

    @PutMapping("/skills/{id}")
    CapabilityService.SkillView updateSkill(@PathVariable String projectId, @PathVariable String id,
            @RequestBody SkillWrite request) { return service.updateSkill(projectId, id, request.source(), request.revision()); }

    @PostMapping("/skills/{id}/publish")
    CapabilityService.SkillView publishSkill(@PathVariable String projectId, @PathVariable String id,
            @RequestBody Publish request) { return service.publishSkill(projectId, id, request.revision()); }

    @PutMapping("/skills/{id}/enabled")
    CapabilityService.SkillView enableSkill(@PathVariable String projectId, @PathVariable String id,
            @RequestBody Enabled request) { return service.enableSkill(projectId, id, request.value()); }

    @GetMapping("/skills/{id}/versions")
    List<CapabilityService.PublishedVersion> skillVersions(@PathVariable String projectId, @PathVariable String id) {
        return service.skillVersions(projectId, id);
    }

    @GetMapping("/skills/{id}/source-archive")
    ResponseEntity<byte[]> skillArchive(@PathVariable String projectId, @PathVariable String id,
            @RequestParam(required = false) Integer version) {
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_OCTET_STREAM)
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=skill-source.zip")
                .body(service.skillArchive(projectId, id, version));
    }

    @GetMapping("/agents")
    List<CapabilityService.AgentView> agents(@PathVariable String projectId) { return service.agents(projectId); }

    @GetMapping("/agents/{id}")
    CapabilityService.AgentView agent(@PathVariable String projectId, @PathVariable String id) { return service.agent(projectId, id); }

    @PostMapping("/agents")
    @ResponseStatus(HttpStatus.CREATED)
    CapabilityService.AgentView createAgent(@PathVariable String projectId, @RequestBody CapabilityService.AgentWrite request) {
        return service.createAgent(projectId, request);
    }

    @PutMapping("/agents/{id}")
    CapabilityService.AgentView updateAgent(@PathVariable String projectId, @PathVariable String id,
            @RequestBody CapabilityService.AgentWrite request) { return service.updateAgent(projectId, id, request); }

    @PostMapping("/agents/{id}/publish")
    CapabilityService.AgentView publishAgent(@PathVariable String projectId, @PathVariable String id,
            @RequestBody Publish request) { return service.publishAgent(projectId, id, request.revision()); }

    @PutMapping("/agents/{id}/enabled")
    CapabilityService.AgentView enableAgent(@PathVariable String projectId, @PathVariable String id,
            @RequestBody Enabled request) { return service.enableAgent(projectId, id, request.value()); }

    @GetMapping("/agents/{id}/versions")
    List<CapabilityService.PublishedVersion> agentVersions(@PathVariable String projectId, @PathVariable String id) {
        return service.agentVersions(projectId, id);
    }

    @GetMapping("/connectors")
    List<CapabilityService.Connector> connectors(@PathVariable String projectId) { return service.connectors(projectId); }

    @GetMapping("/connectors/acp-profiles")
    List<AcpTextClient.ProfileInfo> acpProfiles(@PathVariable String projectId) {
        projects.get(projectId);
        return acp.profiles();
    }

    @GetMapping("/connectors/mcp-stdio-profiles")
    List<String> stdioProfiles(@PathVariable String projectId) {
        projects.get(projectId);
        return clients.stdioProfiles();
    }

    @GetMapping("/connectors/{id}/resources")
    List<CapabilityConnectorClient.RemoteResource> resources(@PathVariable String projectId, @PathVariable String id) {
        return clients.resources(projectId, id);
    }

    @PostMapping("/connectors/{id}/resources/read")
    JsonNode readResource(@PathVariable String projectId, @PathVariable String id, @RequestBody ResourceRead request) {
        return clients.readResource(projectId, id, request.uri());
    }

    @GetMapping("/connectors/{id}/events")
    List<CapabilityService.ConnectorEvent> connectorEvents(@PathVariable String projectId, @PathVariable String id) {
        return service.mcpEvents(projectId, id);
    }

    @PostMapping("/connectors")
    @ResponseStatus(HttpStatus.CREATED)
    CapabilityService.Connector createConnector(@PathVariable String projectId,
            @RequestBody CapabilityService.ConnectorWrite request) { return service.createConnector(projectId, request); }

    @PutMapping("/connectors/{id}")
    CapabilityService.Connector updateConnector(@PathVariable String projectId, @PathVariable String id,
            @RequestBody CapabilityService.ConnectorWrite request) { return service.updateConnector(projectId, id, request); }

    @PostMapping("/connectors/{id}/probe")
    CapabilityConnectorClient.Probe probe(@PathVariable String projectId, @PathVariable String id) {
        var connector = service.connector(projectId, id);
        if ("acp".equals(connector.protocol()) && connector.approved()
                && acp.profiles().stream().noneMatch(profile -> profile.id().equals(connector.profile()))) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "所选 ACP 适配器未在本机注册");
        }
        return clients.probe(projectId, id);
    }

    @PostMapping("/connectors/{id}/call")
    JsonNode call(@PathVariable String projectId, @PathVariable String id, @RequestBody ToolCall request) {
        return clients.invokeMcpTool(projectId, id, request.toolName(), request.arguments());
    }

    @GetMapping("/connectors/{id}/tasks/{taskId}")
    CapabilityConnectorClient.A2aResult getTask(@PathVariable String projectId, @PathVariable String id,
            @PathVariable String taskId, @RequestParam(required = false) Integer revision) {
        return clients.openA2a(projectId, id, revision).getTask(taskId);
    }

    private record SkillWrite(String source, Integer revision) {}
    private record Publish(Integer revision) {}
    private record Enabled(Boolean enabled) {
        boolean value() {
            if (enabled == null) throw new IllegalArgumentException("缺少启停状态");
            return enabled;
        }
    }
    private record ToolCall(String toolName, Map<String, Object> arguments) {}
    private record ResourceRead(String uri) {}
}
