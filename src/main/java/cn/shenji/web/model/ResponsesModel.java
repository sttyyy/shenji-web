package cn.shenji.web.model;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.tool.ToolCallback;
import reactor.core.publisher.Flux;
import reactor.core.scheduler.Schedulers;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Adapts Responses messages and events to the existing Spring AI turn and tool loop. */
final class ResponsesModel implements ChatModel {
    private static final JsonMapper JSON = new JsonMapper();
    private static final int RESPONSE_LIMIT = 8 * 1024 * 1024;
    private final ModelCatalog.Configuration config;
    private final String key;
    private final ModelService.ModeSelection mode;
    private final List<ToolCallback> callbacks;
    private final Duration timeout;

    ResponsesModel(ModelCatalog.Configuration config, String key, ModelService.ModeSelection mode,
            List<ToolCallback> callbacks, Duration timeout) {
        this.config = config;
        this.key = key;
        this.mode = mode;
        this.callbacks = callbacks;
        this.timeout = timeout;
    }

    @Override
    public ChatResponse call(Prompt prompt) {
        try (var reply = open(prompt, false)) {
            byte[] payload = reply.connection.getInputStream().readNBytes(RESPONSE_LIMIT + 1);
            if (payload.length > RESPONSE_LIMIT) throw new IOException("Responses body too large");
            return completed(JSON.readTree(payload), false);
        } catch (IOException failure) {
            throw new IllegalStateException("Responses 请求失败", failure);
        }
    }

    @Override
    public Flux<ChatResponse> stream(Prompt prompt) {
        return Flux.<ChatResponse>create(sink -> {
            try (var reply = open(prompt, true)) {
                sink.onCancel(reply::close);
                try (var reader = new BufferedReader(new InputStreamReader(reply.connection.getInputStream(), StandardCharsets.UTF_8))) {
                    StringBuilder data = new StringBuilder();
                    boolean sentText = false;
                    int size = 0;
                    String line;
                    while (!sink.isCancelled() && (line = reader.readLine()) != null) {
                        size += line.length() + 1;
                        if (size > RESPONSE_LIMIT) throw new IOException("Responses stream too large");
                        if (line.startsWith("data:")) {
                            data.append(line.substring(5).stripLeading()).append('\n');
                        } else if (line.isEmpty() && !data.isEmpty()) {
                            String payload = data.toString().strip();
                            data.setLength(0);
                            if ("[DONE]".equals(payload)) break;
                            var event = JSON.readTree(payload);
                            switch (event.path("type").asText()) {
                                case "response.output_text.delta", "response.refusal.delta" -> {
                                    String delta = event.path("delta").asText();
                                    if (!delta.isEmpty()) {
                                        sentText = true;
                                        sink.next(response(delta, List.of(), null));
                                    }
                                }
                                case "response.completed" -> {
                                    sink.next(completed(event.path("response"), sentText));
                                    sink.complete();
                                    return;
                                }
                                case "response.failed", "response.incomplete", "error" ->
                                        throw new IOException("Responses returned a failed or incomplete event");
                                default -> { }
                            }
                        }
                    }
                    if (!sink.isCancelled()) throw new IOException("Responses stream ended before completion");
                }
            } catch (IOException | RuntimeException failure) {
                if (!sink.isCancelled()) sink.error(failure);
            }
        }).subscribeOn(Schedulers.boundedElastic());
    }

    private Reply open(Prompt prompt, boolean stream) throws IOException {
        var body = new LinkedHashMap<String, Object>();
        body.put("model", config.model());
        body.put("input", prompt.getInstructions().stream().flatMap(message -> items(message).stream()).toList());
        body.put("stream", stream);
        body.put("store", false);
        if (config.maxOutputTokens() != null) body.put("max_output_tokens", config.maxOutputTokens());
        if (config.temperature() != null) body.put("temperature", config.temperature());
        if (config.supportsReasoningEffort() && mode.thinking() && !"default".equals(mode.reasoningEffort())) {
            body.put("reasoning", Map.of("effort", mode.reasoningEffort()));
        }
        if (!callbacks.isEmpty()) {
            body.put("tools", callbacks.stream().map(ToolCallback::getToolDefinition).map(tool -> Map.of(
                    "type", "function", "name", tool.name(), "description", tool.description(),
                    "parameters", JSON.readTree(tool.inputSchema()), "strict", false)).toList());
        }
        byte[] payload = JSON.writeValueAsBytes(body);
        var connection = (HttpURLConnection) URI.create(config.baseUrl() + "/responses").toURL().openConnection();
        var reply = new Reply(connection);
        try {
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(10_000);
            connection.setReadTimeout(Math.toIntExact(timeout.toMillis()));
            connection.setRequestMethod("POST");
            connection.setRequestProperty("Content-Type", "application/json");
            connection.setRequestProperty("Accept", stream ? "text/event-stream" : "application/json");
            connection.setRequestProperty("Authorization", "Bearer " + key);
            connection.setDoOutput(true);
            connection.setFixedLengthStreamingMode(payload.length);
            try (var output = connection.getOutputStream()) { output.write(payload); }
            if (connection.getResponseCode() != 200) throw new IOException("Responses HTTP request failed");
            return reply;
        } catch (IOException | RuntimeException failure) {
            reply.close();
            throw failure;
        }
    }

    private static List<Map<String, Object>> items(Message message) {
        if (message instanceof ToolResponseMessage returned) {
            return returned.getResponses().stream().<Map<String, Object>>map(result -> Map.of(
                    "type", "function_call_output", "call_id", result.id(), "output", result.responseData())).toList();
        }
        var result = new ArrayList<Map<String, Object>>();
        String text = message.getText();
        if (text != null && !text.isEmpty()) {
            result.add(Map.of("role", message.getMessageType().getValue(), "content", text));
        }
        if (message instanceof AssistantMessage answer) {
            for (var call : answer.getToolCalls()) {
                result.add(Map.of("type", "function_call", "call_id", call.id(), "name", call.name(), "arguments", call.arguments()));
            }
        }
        return result;
    }

    private static ChatResponse completed(JsonNode value, boolean omitText) throws IOException {
        var output = value.path("output");
        if (!"completed".equals(value.path("status").asText()) || !output.isArray()) {
            throw new IOException("Responses completion is missing output");
        }
        var text = new StringBuilder();
        var calls = new ArrayList<AssistantMessage.ToolCall>();
        for (var item : output) {
            switch (item.path("type").asText()) {
                case "message" -> {
                    if (!omitText) for (var segment : item.path("content")) {
                        text.append(segment.path("text").asText(segment.path("refusal").asText("")));
                    }
                }
                case "function_call" -> calls.add(new AssistantMessage.ToolCall(item.path("call_id").asText(),
                        "function", item.path("name").asText(), item.path("arguments").asText("{}")));
                default -> { }
            }
        }
        return response(text.toString(), calls, value.path("usage"));
    }

    private static ChatResponse response(String text, List<AssistantMessage.ToolCall> calls, JsonNode usage) {
        var generation = new Generation(AssistantMessage.builder().content(text).toolCalls(calls).build());
        if (usage != null && usage.path("input_tokens").isIntegralNumber() && usage.path("output_tokens").isIntegralNumber()
                && usage.path("total_tokens").isIntegralNumber()) {
            var measured = new DefaultUsage(usage.path("input_tokens").intValue(), usage.path("output_tokens").intValue(),
                    usage.path("total_tokens").intValue());
            return new ChatResponse(List.of(generation), ChatResponseMetadata.builder().usage(measured).build());
        }
        return new ChatResponse(List.of(generation));
    }

    private record Reply(HttpURLConnection connection) implements AutoCloseable {
        @Override public void close() { connection.disconnect(); }
    }
}
