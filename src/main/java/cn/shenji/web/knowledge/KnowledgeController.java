package cn.shenji.web.knowledge;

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
class KnowledgeController {
    private static final String BASE = "/projects/{projectId}/knowledge";
    private final KnowledgeService knowledge;

    KnowledgeController(KnowledgeService knowledge) {
        this.knowledge = knowledge;
    }

    @GetMapping("/knowledge/settings")
    KnowledgeService.Settings settings() {
        return knowledge.settings();
    }

    @PutMapping("/knowledge/settings")
    KnowledgeService.Settings configure(@RequestBody KnowledgeService.Settings settings) {
        return knowledge.configure(settings);
    }

    @GetMapping(BASE + "/libraries")
    List<KnowledgeService.Library> libraries(@PathVariable String projectId) {
        return knowledge.libraries(projectId);
    }

    @PostMapping(BASE + "/libraries")
    @ResponseStatus(HttpStatus.CREATED)
    KnowledgeService.Library create(@PathVariable String projectId, @RequestBody LibraryInput request) {
        return knowledge.createLibrary(projectId, request.name(), request.description());
    }

    @PutMapping(BASE + "/libraries/{libraryId}")
    KnowledgeService.Library update(@PathVariable String projectId, @PathVariable String libraryId,
                                    @RequestBody LibraryInput request) {
        return knowledge.updateLibrary(projectId, libraryId, request.name(), request.description());
    }

    @DeleteMapping(BASE + "/libraries/{libraryId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void remove(@PathVariable String projectId, @PathVariable String libraryId) {
        knowledge.deleteLibrary(projectId, libraryId);
    }

    @PutMapping(BASE + "/libraries/{libraryId}/slicing")
    KnowledgeService.Library slicing(@PathVariable String projectId, @PathVariable String libraryId, @RequestBody Slicing request) {
        return knowledge.slicing(projectId, libraryId, request.size(), request.overlap());
    }

    @GetMapping(BASE + "/libraries/{libraryId}/documents")
    List<KnowledgeService.Document> documents(@PathVariable String projectId, @PathVariable String libraryId) {
        return knowledge.documents(projectId, libraryId);
    }

    @PostMapping(BASE + "/libraries/{libraryId}/documents")
    @ResponseStatus(HttpStatus.CREATED)
    KnowledgeService.Document ingest(@PathVariable String projectId, @PathVariable String libraryId,
                                     @RequestBody DocumentInput request) {
        return knowledge.ingest(projectId, libraryId, request.fileId(), request.versionId());
    }

    @PostMapping(BASE + "/libraries/{libraryId}/documents/{documentId}/reindex")
    KnowledgeService.Document reindex(@PathVariable String projectId, @PathVariable String libraryId,
                                      @PathVariable String documentId) {
        return knowledge.reindex(projectId, libraryId, documentId);
    }

    @PutMapping(BASE + "/libraries/{libraryId}/documents/{documentId}/policy")
    KnowledgeService.Document policy(@PathVariable String projectId, @PathVariable String libraryId,
            @PathVariable String documentId, @RequestBody KnowledgeService.Policy policy) {
        return knowledge.configureDocument(projectId, libraryId, documentId, policy);
    }

    @DeleteMapping(BASE + "/libraries/{libraryId}/documents/{documentId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void removeDocument(@PathVariable String projectId, @PathVariable String libraryId, @PathVariable String documentId) {
        knowledge.deleteDocument(projectId, libraryId, documentId);
    }

    @PutMapping(BASE + "/libraries/{libraryId}/documents/{documentId}/placement")
    KnowledgeService.Document placement(@PathVariable String projectId, @PathVariable String libraryId,
            @PathVariable String documentId, @RequestBody Placement request) {
        return knowledge.placement(projectId, libraryId, documentId, request.rag(), request.wiki());
    }

    @GetMapping(BASE + "/selection")
    KnowledgeService.Selection selection(@PathVariable String projectId, @RequestParam(required = false) String threadId) {
        return knowledge.selection(projectId, threadId);
    }

    @PutMapping(BASE + "/selection")
    KnowledgeService.Selection select(@PathVariable String projectId, @RequestBody SelectionInput request) {
        return knowledge.select(projectId, request.threadId(), request.libraryIds());
    }

    @PostMapping(BASE + "/search")
    KnowledgeService.SearchResult search(@PathVariable String projectId, @RequestBody SearchInput request) {
        List<String> libraries = request.libraryIds() == null
                ? knowledge.selection(projectId, request.threadId()).libraryIds() : request.libraryIds();
        return knowledge.retrieve(projectId, libraries, request.query(), request.limit() == null ? 0 : request.limit(),
                Boolean.TRUE.equals(request.includeWiki()));
    }

    record LibraryInput(String name, String description) {}
    record DocumentInput(String fileId, String versionId) {}
    record SelectionInput(String threadId, List<String> libraryIds) {}
    record SearchInput(String threadId, List<String> libraryIds, String query, Integer limit, Boolean includeWiki) {}
    record Slicing(int size, int overlap) {}
    record Placement(Boolean rag, Boolean wiki) {}
}
