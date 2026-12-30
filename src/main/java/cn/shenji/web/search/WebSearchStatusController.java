package cn.shenji.web.search;

import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
class WebSearchStatusController {
    private final WebSearchService search;

    WebSearchStatusController(WebSearchService search) {
        this.search = search;
    }

    @GetMapping("/api/v1/web-search/status")
    Map<String, Object> status() {
        return Map.of("available", search.available(), "provider", search.provider());
    }
}
