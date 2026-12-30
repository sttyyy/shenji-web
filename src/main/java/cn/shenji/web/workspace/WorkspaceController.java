package cn.shenji.web.workspace;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/v1/projects/{projectId}/workspace")
public class WorkspaceController {
    private final WorkspaceService workspace;

    WorkspaceController(WorkspaceService workspace) {
        this.workspace = workspace;
    }

    @GetMapping("/tree")
    List<WorkspaceService.Entry> tree(@PathVariable String projectId) {
        return workspace.tree(projectId);
    }

    @GetMapping("/trash")
    List<WorkspaceService.Entry> trash(@PathVariable String projectId) {
        return workspace.trash(projectId);
    }

    @PostMapping(value = "/files", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    WorkspaceService.Entry upload(@PathVariable String projectId, @RequestParam MultipartFile file,
                                  @RequestParam(required = false) String path) throws IOException {
        return workspace.upload(projectId, path, file);
    }

    @PostMapping("/folders")
    @ResponseStatus(HttpStatus.CREATED)
    WorkspaceService.Entry folder(@PathVariable String projectId, @RequestBody PathRequest request) {
        return workspace.createFolder(projectId, request.path());
    }

    @GetMapping("/files/{id}/versions")
    List<WorkspaceService.Version> versions(@PathVariable String projectId, @PathVariable String id) {
        return workspace.versions(projectId, id);
    }

    @GetMapping("/files/{id}/preview")
    ResponseEntity<WorkspaceService.Preview> preview(@PathVariable String projectId, @PathVariable String id,
                                                     @RequestParam(required = false) String versionId) {
        WorkspaceService.Preview preview = workspace.preview(projectId, id, versionId);
        return ResponseEntity.ok().eTag(preview.versionId()).cacheControl(CacheControl.noStore()).body(preview);
    }

    @GetMapping("/files/{id}/download")
    ResponseEntity<Resource> download(@PathVariable String projectId, @PathVariable String id,
                                      @RequestParam(required = false) String versionId,
                                      @RequestParam(defaultValue = "false") boolean inline) {
        WorkspaceService.Entry current = versionId == null || versionId.isBlank()
                ? workspace.requireActiveFile(projectId, id) : null;
        WorkspaceService.Version version = workspace.resolveVersion(projectId, id,
                current == null ? versionId : current.versionId());
        String name = current == null ? version.name() : current.name();
        boolean previewable = inline && java.util.Set.of("application/pdf", "image/png", "image/jpeg", "image/gif",
                "image/webp", "audio/wav", "audio/x-wav", "audio/mpeg", "audio/mp4", "audio/ogg").contains(version.mimeType());
        Resource source = new FileSystemResource(workspace.stage(projectId, id, version.id()));
        return ResponseEntity.ok().contentType(MediaType.parseMediaType(version.mimeType()))
                .contentLength(version.size()).eTag(version.id()).cacheControl(CacheControl.noStore())
                .header("X-Content-Type-Options", "nosniff")
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        (previewable ? ContentDisposition.inline() : ContentDisposition.attachment())
                                .filename(name, StandardCharsets.UTF_8).build().toString())
                .body(source);
    }

    @PutMapping("/files/{id}/content")
    ResponseEntity<WorkspaceService.Entry> edit(@PathVariable String projectId, @PathVariable String id,
                                                @RequestHeader(name = HttpHeaders.IF_MATCH, required = false) String ifMatch,
                                                @RequestBody EditRequest request) {
        WorkspaceService.Entry result = workspace.edit(projectId, id, baseVersion(ifMatch, request.baseVersionId()), request.text());
        return ResponseEntity.ok().eTag(result.versionId()).body(result);
    }

    @PutMapping("/files/{id}/paragraph")
    ResponseEntity<WorkspaceService.Entry> editParagraph(@PathVariable String projectId, @PathVariable String id,
                                                         @RequestHeader(name = HttpHeaders.IF_MATCH, required = false) String ifMatch,
                                                         @RequestBody ParagraphEditRequest request) {
        WorkspaceService.Entry result = workspace.editParagraph(projectId, id, baseVersion(ifMatch, request.baseVersionId()),
                request.index(), request.text());
        return ResponseEntity.ok().eTag(result.versionId()).body(result);
    }

    private static String baseVersion(String ifMatch, String expected) {
        if (ifMatch != null) {
            String headerVersion = ifMatch.strip();
            if (headerVersion.length() < 3 || !headerVersion.startsWith("\"") || !headerVersion.endsWith("\"")
                    || headerVersion.substring(1, headerVersion.length() - 1).contains("\"")) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "If-Match 必须包含一个带引号的文件版本");
            }
            headerVersion = headerVersion.substring(1, headerVersion.length() - 1);
            if (expected != null && !expected.equals(headerVersion)) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "If-Match 与请求中的基准版本不一致");
            }
            expected = headerVersion;
        }
        return expected;
    }

    @GetMapping("/files/{id}/diff")
    WorkspaceDiff.Result diff(@PathVariable String projectId, @PathVariable String id,
                              @RequestParam String fromVersionId, @RequestParam(required = false) String toVersionId) {
        return workspace.diff(projectId, id, fromVersionId, toVersionId);
    }

    @PatchMapping("/entries/{id}")
    WorkspaceService.Entry move(@PathVariable String projectId, @PathVariable String id, @RequestBody PathRequest request) {
        return workspace.move(projectId, id, request.path());
    }

    @DeleteMapping("/entries/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void remove(@PathVariable String projectId, @PathVariable String id) {
        workspace.remove(projectId, id);
    }

    @PostMapping("/entries/{id}/restore")
    WorkspaceService.Entry restore(@PathVariable String projectId, @PathVariable String id) {
        return workspace.restore(projectId, id);
    }

    record PathRequest(String path) {}

    record EditRequest(String text, String baseVersionId) {}

    record ParagraphEditRequest(String baseVersionId, Integer index, String text) {}
}
