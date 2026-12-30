package cn.shenji.web.capability;

import java.util.Map;
import tools.jackson.databind.JsonNode;

interface McpLink extends AutoCloseable {
    JsonNode call(String method, Map<String, ?> parameters);
    default String credential() { return null; }
    @Override void close();
}
