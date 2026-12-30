package cn.shenji.web.model;

import static cn.shenji.web.model.ModelCatalog.DEEPSEEK;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.net.http.HttpClient;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.metadata.EmptyUsage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.MessageAggregator;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.deepseek.DeepSeekChatModel;
import org.springframework.ai.deepseek.DeepSeekChatOptions;
import org.springframework.ai.deepseek.api.DeepSeekApi;
import org.springframework.ai.deepseek.api.DeepSeekApi.ChatCompletionRequest.ReasoningEffort;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.http.HttpStatus;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

@Service
public class ModelService {
    public static final String LOCAL_ID = "local-mock";
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(90);
    private static final Duration STREAM_TIMEOUT = Duration.ofSeconds(60);
    private static final ModelInfo LOCAL = new ModelInfo(LOCAL_ID, "本地模拟模型", "local",
            "用于离线试跑和评测", LOCAL_ID, "", true, false, false, false,
            null, null, null, null, ModelCatalog.CHAT, false);
    private static final Map<String, ToolCallback> AUDIT_TOOLS = auditTools();
    private static final String AUDIT_TASK = """
            你负责分派一线审计任务。根据核查目标在已提供的工具中选择一个，按原意填写已明确的文件角色、金额口径和参数。
            银行流水与序时账勾稽归入流水核对，工程清单量价复算归入造价复核，凭证编号筛查归入重复核查。
            场景明确时先选工具，由应用检查资料。金额单位、日期窗口、两份材料职责存在决定性歧义时，请用中文询问一个可直接回答的问题。
            文件与版本标识只引用本轮资料清单。将疑点、口径和待补材料交给执行阶段处理。
            """;
    private final JdbcTemplate jdbc;
    private final ChatModel local;
    private final ModelCatalog catalog;
    private final JsonMapper json = new JsonMapper();

    ModelService(JdbcTemplate jdbc, LocalMockModel local, ModelCatalog catalog) {
        this.jdbc = jdbc;
        this.local = local;
        this.catalog = catalog;
    }

    public List<ModelInfo> list() {
        var models = new ArrayList<ModelInfo>();
        models.add(LOCAL);
        catalog.list().stream().map(this::info).forEach(models::add);
        return List.copyOf(models);
    }

    public ModelInfo save(String id, ModelInput input) {
        if (input == null) {
            throw new IllegalArgumentException("请填写模型配置");
        }
        return info(catalog.put(id, input));
    }

    void remove(String id) {
        if (!catalog.remove(id)) throw new IllegalArgumentException("请选择自配模型档案");
    }

    List<RemoteModel> discover(String id, ModelInput input) {
        var entry = input == null ? requireAvailable(id) : catalog.draft(id, input, true);
        if (!catalog.configured(entry)) throw new IllegalArgumentException("请先填写 API Key");
        try {
            var client = (HttpURLConnection) URI.create(entry.config().modelsUrl()).toURL().openConnection();
            client.setConnectTimeout(6_000);
            client.setReadTimeout(10_000);
            client.setInstanceFollowRedirects(false);
            client.setRequestProperty("Accept", "application/json");
            client.setRequestProperty("Authorization", "Bearer " + catalog.key(entry));
            try {
                int status = client.getResponseCode();
                if (status == 401 || status == 403) {
                    throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "供应商拒绝访问模型列表，请核对 API Key 和权限");
                }
                if (status != 200) throw new java.io.IOException();
                byte[] data;
                try (var body = client.getInputStream()) { data = body.readNBytes(1_000_001); }
                if (data.length > 1_000_000) throw new java.io.IOException();
                var items = json.readTree(data).path("data");
                if (!items.isArray()) throw new java.io.IOException();
                var found = new LinkedHashMap<String, RemoteModel>();
                for (var item : items) {
                    String model = item.path("id").asText("");
                    if (!model.isBlank() && model.length() <= 200) {
                        found.putIfAbsent(model, new RemoteModel(model, item.path("name").asText(model)));
                        if (found.size() == 500) break;
                    }
                }
                return List.copyOf(found.values());
            } finally { client.disconnect(); }
        } catch (java.io.IOException | tools.jackson.core.JacksonException failure) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "供应商未返回有效的模型列表，可手动填写模型 ID");
        }
    }

    public String defaultId() {
        return defaultId(false);
    }

    String interactiveDefaultId() {
        return defaultId(true);
    }

    private String defaultId(boolean preferDeepSeekWhenUnset) {
        List<String> ids = jdbc.queryForList("SELECT value FROM settings WHERE key = 'model_id'", String.class);
        if (ids.isEmpty() && preferDeepSeekWhenUnset
                && catalog.get(DEEPSEEK).filter(catalog::configured).isPresent()) {
            return DEEPSEEK;
        }
        if (ids.isEmpty() || LOCAL_ID.equals(ids.get(0))) {
            return LOCAL_ID;
        }
        return catalog.get(ids.get(0)).filter(catalog::configured).map(ModelCatalog.Entry::id).orElse(LOCAL_ID);
    }

    public String configure(String id) {
        if (!LOCAL_ID.equals(id)) {
            requireAvailable(id);
        }
        jdbc.update("""
                INSERT INTO settings (key,value) VALUES ('model_id',?)
                ON CONFLICT(key) DO UPDATE SET value = excluded.value
                """, id);
        return id;
    }

    public String effectiveId(String requestedId) {
        String id = requestedId == null || requestedId.isBlank() ? defaultId() : requestedId.strip();
        if (!LOCAL_ID.equals(id)) {
            requireAvailable(id);
        }
        return id;
    }

    public ModeSelection resolveMode(String id, String requestedMode) {
        var config = LOCAL_ID.equals(id) ? null : requireAvailable(id).config();
        return selectMode(config, requestedMode);
    }

    private ModeSelection selectMode(ModelCatalog.Configuration config, String requestedMode) {
        String requested = normalizeMode(requestedMode);
        boolean subagents = "super".equals(requested);
        if (config == null) {
            return new ModeSelection(requested, subagents ? "super" : "low", false, "none", subagents);
        }
        boolean thinking = config.supportsThinking() && !"low".equals(requested);
        String effort = effort(config, requested, thinking);
        String effective = thinking || subagents ? requested : "low";
        return new ModeSelection(requested, effective, thinking, effort, subagents);
    }

    public String answer(String id, String text) {
        return answer(id, text, "low");
    }

    public String answer(String id, String text, String mode) {
        return call(id, List.of(new UserMessage(text)), List.of(), mode).getText();
    }

    public AgentPlan selectAuditTool(String id, String text, String priorKind, String skillKind, String instructions) {
        return selectAuditTool(id, text, priorKind, skillKind, instructions, "low");
    }

    public AgentPlan selectAuditTool(String id, String text, String priorKind, String skillKind, String instructions,
            String mode) {
        String previous = priorKind == null ? "" : priorKind;
        String skill = skillKind == null ? "" : skillKind;
        String guide = instructions == null ? "" : instructions;
        AssistantMessage reply;
        if (LOCAL_ID.equals(id)) {
            String routing = LocalMockModel.ROUTING + "\n" + previous + "\n" + skill + "\n" + guide;
            reply = call(id, List.of(new SystemMessage(routing), new UserMessage(text)), List.of(), mode);
        } else {
            var allowed = AUDIT_TOOLS.get(skill);
            List<ToolCallback> requestTools = allowed == null ? List.copyOf(AUDIT_TOOLS.values()) : List.of(allowed);
            String routing = AUDIT_TASK + "\n上一轮场景：" + previous + "\n当前技能：" + skill + "\n" + guide;
            reply = call(id, List.of(new SystemMessage(routing), new UserMessage(text)), requestTools, mode);
        }
        if (!reply.hasToolCalls()) {
            return new AgentPlan("chat", reply.getText(), Map.of());
        }
        var calls = reply.getToolCalls();
        if (calls.size() != 1 || !AUDIT_TOOLS.containsKey(calls.get(0).name())
                || !skill.isBlank() && !skill.equals(calls.get(0).name())) {
            throw new IllegalArgumentException("模型选择的审计工具不可用");
        }
        var call = calls.get(0);
        try {
            Map<String, Object> arguments = json.readValue(call.arguments(), new TypeReference<>() {});
            if (arguments == null) {
                throw new IllegalArgumentException("模型工具参数应为 JSON 对象");
            }
            return new AgentPlan(call.name(), reply.getText(), arguments);
        } catch (tools.jackson.core.JacksonException failure) {
            throw new IllegalArgumentException("模型返回了无效的审计工具参数");
        }
    }

    public Flux<ChatResponse> stream(String id, List<Message> messages, List<ToolCallback> tools, String mode) {
        return Flux.defer(() -> {
            var turn = prepare(id, messages, tools, mode);
            if (LOCAL_ID.equals(id)) {
                return turn.model().stream(turn.prompt());
            }
            return Flux.defer(() -> turn.model().stream(turn.prompt()))
                    .timeout(turn.streamTimeout()).onErrorMap(this::providerFailure);
        });
    }

    public AssistantMessage agentTurn(String id, List<Message> messages, List<ToolCallback> tools, String mode,
            Consumer<String> visibleDelta) {
        return agentTurn(id, messages, tools, mode, visibleDelta, null);
    }

    /**
     * Delivers one provider usage snapshot after this completed model call, when available.
     */
    public AssistantMessage agentTurn(String id, List<Message> messages, List<ToolCallback> tools, String mode,
            Consumer<String> visibleDelta, Consumer<TokenUsage> usage) {
        var complete = new AtomicReference<ChatResponse>();
        var latestUsage = new AtomicReference<TokenUsage>();
        var raw = stream(id, messages, tools, mode).doOnNext(response -> {
            if (usage != null && !LOCAL_ID.equals(id)) {
                // Providers may send request totals on a chunk with no text or tool information.
                TokenUsage reported = reportedUsage(response);
                if (reported != null) {
                    latestUsage.set(reported);
                }
            }
            if (visibleDelta != null && response.getResult() != null) {
                String text = response.getResult().getOutput().getText();
                if (text != null && !text.isEmpty()) {
                    visibleDelta.accept(text);
                }
            }
        });
        new MessageAggregator().aggregate(raw, complete::set).blockLast(Duration.ofSeconds(610));
        AssistantMessage result = output(complete.get());
        if (usage != null && latestUsage.get() != null) {
            usage.accept(latestUsage.get());
        }
        return result;
    }

    private static TokenUsage reportedUsage(ChatResponse response) {
        var metadata = response.getMetadata();
        var reported = metadata == null ? null : metadata.getUsage();
        if (reported == null || reported instanceof EmptyUsage) {
            return null;
        }
        if (reported.getNativeUsage() instanceof DeepSeekApi.Usage nativeUsage) {
            // The adapter normalizes absent native fields to zero. Keep absent measurements distinct.
            return tokenUsage(nativeUsage.promptTokens(), nativeUsage.completionTokens(), nativeUsage.totalTokens());
        }
        return tokenUsage(reported.getPromptTokens(), reported.getCompletionTokens(), reported.getTotalTokens());
    }

    private static TokenUsage tokenUsage(Integer input, Integer output, Integer total) {
        if (input == null || output == null || total == null || input < 0 || output < 0 || total < 0) {
            return null;
        }
        return new TokenUsage(input, output, total);
    }

    private AssistantMessage call(String id, List<Message> messages, List<ToolCallback> tools, String mode) {
        var turn = prepare(id, messages, tools, mode);
        try {
            if (tools.isEmpty()) return output(org.springframework.ai.chat.client.ChatClient.create(turn.model())
                    .prompt(turn.prompt()).call().chatResponse());
            return output(turn.model().call(turn.prompt()));
        } catch (RuntimeException failure) {
            if (LOCAL_ID.equals(id)) {
                throw failure;
            }
            throw providerFailure(failure);
        }
    }

    private ModelTurn prepare(String id, List<Message> messages, List<ToolCallback> tools, String requestedMode) {
        if (LOCAL_ID.equals(id)) {
            normalizeMode(requestedMode);
            return new ModelTurn(local, new Prompt(messages), STREAM_TIMEOUT);
        }
        var entry = requireAvailable(id);
        var config = entry.config();
        if (config.contextWindow() != null) {
            // UTF-8 bytes provide a conservative early guard for endpoints with unknown tokenizers.
            long estimate = messages.stream().mapToLong(message -> java.util.Objects.toString(message.getText(), "")
                    .getBytes(StandardCharsets.UTF_8).length + 8L).sum();
            if (estimate > config.contextWindow()) {
                throw new IllegalArgumentException("输入超出该模型的保守上下文预算，请缩小资料范围或调整模型窗口");
            }
        }
        ModeSelection mode = selectMode(config, requestedMode);
        String key = catalog.key(entry);
        List<ToolCallback> callbacks = tools == null ? List.of() : List.copyOf(tools);
        Duration timeout = config.streamTimeoutSeconds() == null ? STREAM_TIMEOUT : Duration.ofSeconds(config.streamTimeoutSeconds());
        Duration requestTimeout = config.streamTimeoutSeconds() == null ? REQUEST_TIMEOUT : timeout;
        if (ModelCatalog.RESPONSES.equals(config.protocol())) {
            return new ModelTurn(new ResponsesModel(config, key, mode, callbacks, requestTimeout), new Prompt(messages), timeout);
        }
        if (DEEPSEEK.equals(config.provider())) {
            return deepSeek(config, key, mode, callbacks, messages, timeout, requestTimeout);
        }
        var options = OpenAiChatOptions.builder().baseUrl(config.baseUrl()).apiKey(key).model(config.model())
                .timeout(requestTimeout).maxRetries(0).toolCallbacks(callbacks);
        if (config.maxOutputTokens() != null) {
            if (ModelCatalog.OPENAI.equals(config.provider())) options.maxCompletionTokens(config.maxOutputTokens());
            else options.maxTokens(config.maxOutputTokens());
        }
        if (config.temperature() != null) options.temperature(config.temperature());
        if (config.supportsThinking() && ModelCatalog.COMPATIBLE.equals(config.provider())) {
            options.extraBody(Map.of("enable_thinking", mode.thinking())).replayReasoningContent(mode.thinking());
        }
        if (mode.thinking() && !"default".equals(mode.reasoningEffort())) {
            options.reasoningEffort(mode.reasoningEffort());
        }
        var defaults = OpenAiChatOptions.builder().baseUrl(config.baseUrl()).apiKey(key).model(config.model())
                .timeout(requestTimeout).maxRetries(0).build();
        return new ModelTurn(OpenAiChatModel.builder().options(defaults).build(), new Prompt(messages, options.build()), timeout);
    }

    private ModelTurn deepSeek(ModelCatalog.Configuration config, String key, ModeSelection mode,
            List<ToolCallback> tools, List<Message> messages, Duration timeout, Duration requestTimeout) {
        var factory = new JdkClientHttpRequestFactory(HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10)).build());
        factory.setReadTimeout(requestTimeout);
        var api = DeepSeekApi.builder().apiKey(key).baseUrl(config.baseUrl())
                .restClientBuilder(RestClient.builder().requestFactory(factory)).build();
        var request = DeepSeekChatOptions.builder().model(config.model()).toolCallbacks(tools);
        if (config.maxOutputTokens() != null) request.maxTokens(config.maxOutputTokens());
        if (config.temperature() != null) request.temperature(config.temperature());
        if (mode.thinking()) {
            request.enableThinking();
            if ("max".equals(mode.reasoningEffort())) {
                request.reasoningEffort(ReasoningEffort.MAX);
            } else if ("high".equals(mode.reasoningEffort())) {
                request.reasoningEffort(ReasoningEffort.HIGH);
            }
        } else if (config.supportsThinking()) {
            request.disableThinking();
        }
        var model = DeepSeekChatModel.builder().deepSeekApi(api)
                .options(DeepSeekChatOptions.builder().model(config.model()).build()).build();
        return new ModelTurn(model, new Prompt(messages, request.build()), timeout);
    }

    private ResponseStatusException providerFailure(Throwable failure) {
        if (failure instanceof ResponseStatusException status) {
            return status;
        }
        return new ResponseStatusException(HttpStatus.BAD_GATEWAY, "模型服务未返回有效响应，请检查模型配置与服务状态");
    }

    private AssistantMessage output(ChatResponse response) {
        if (response == null || response.getResult() == null) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "模型服务未返回回应");
        }
        return response.getResult().getOutput();
    }

    private ModelInfo info(ModelCatalog.Entry entry) {
        var config = entry.config();
        boolean available = catalog.configured(entry);
        return new ModelInfo(entry.id(), config.name(), config.provider(), java.util.Objects.toString(config.description(), ""),
                config.model(), config.baseUrl(), available, available, config.supportsThinking(), config.supportsReasoningEffort(),
                config.maxOutputTokens(), config.temperature(), config.streamTimeoutSeconds(), config.contextWindow(),
                java.util.Objects.toString(config.protocol(), ModelCatalog.CHAT), !entry.environment());
    }

    private ModelCatalog.Entry requireAvailable(String id) {
        return catalog.get(id).filter(catalog::configured)
                .orElseThrow(() -> new IllegalArgumentException("选择的模型尚未配置 API 密钥或不可用"));
    }

    private static String effort(ModelCatalog.Configuration config, String requested, boolean thinking) {
        if (!thinking) {
            return "none";
        }
        if (!config.supportsReasoningEffort()) {
            return "default";
        }
        if (DEEPSEEK.equals(config.provider())) {
            return "medium".equals(requested) ? "high" : "max";
        }
        return "medium".equals(requested) ? "medium" : "high";
    }

    private static String normalizeMode(String mode) {
        if (mode == null || mode.isBlank()) {
            return "low";
        }
        return switch (mode.strip().toLowerCase(Locale.ROOT)) {
            case "low", "低", "flash" -> "low";
            case "medium", "中", "thinking" -> "medium";
            case "high", "高", "pro" -> "high";
            case "super", "超级", "ultra" -> "super";
            default -> throw new IllegalArgumentException("推理模式应为 low、medium、high 或 super");
        };
    }

    private static Map<String, ToolCallback> auditTools() {
        Map<String, ToolCallback> tools = new LinkedHashMap<>();
        tools.put("reconcile", tool("reconcile", "核对银行流水和记账凭证",
                """
                {"type":"object","properties":{"dateWindow":{"type":"integer","minimum":0}}}
                """));
        tools.put("cost", tool("cost", "按用户明确提供的清单与结算数量和单价复核工程量价差",
                """
                {"type":"object","properties":{"bidQuantity":{"type":"number"},"bidPrice":{"type":"number"},
                "settlementQuantity":{"type":"number"},"settlementPrice":{"type":"number"}}}
                """));
        tools.put("anomaly", tool("anomaly", "检查记账凭证中的重复和其他疑点",
                """
                {"type":"object","properties":{}}
                """));
        return java.util.Collections.unmodifiableMap(tools);
    }

    private static ToolCallback tool(String name, String description, String schema) {
        var definition = ToolDefinition.builder().name(name).description(description).inputSchema(schema).build();
        return new ToolCallback() {
            @Override
            public ToolDefinition getToolDefinition() {
                return definition;
            }

            @Override
            public String call(String input) {
                throw new IllegalStateException("任务路由只生成工具调用，由运行器执行");
            }
        };
    }

    public record ModelInfo(String id, String name, String provider, String description, String model, String baseUrl,
                            boolean available, boolean apiKeyConfigured, boolean supportsThinking,
                            boolean supportsReasoningEffort, Integer maxOutputTokens, Double temperature,
                            Integer streamTimeoutSeconds, Integer contextWindow, String protocol, boolean editable) {
        public List<Object> executionOptions() {
            if (maxOutputTokens == null && temperature == null && streamTimeoutSeconds == null
                    && contextWindow == null && ModelCatalog.CHAT.equals(protocol)) return List.of();
            return java.util.Arrays.asList(maxOutputTokens, temperature, streamTimeoutSeconds, contextWindow, protocol,
                    supportsThinking, supportsReasoningEffort);
        }
    }
    public record RemoteModel(String id, String name) {}
    public record ModelInput(String name, String provider, String model, String baseUrl,
                             @JsonProperty(access = JsonProperty.Access.WRITE_ONLY) String apiKey,
                             Boolean supportsThinking, Boolean supportsReasoningEffort, Integer maxOutputTokens,
                             Double temperature, Integer streamTimeoutSeconds, Integer contextWindow, String protocol,
                             String description) {
        public ModelInput(String name, String provider, String model, String baseUrl, String apiKey,
                Boolean supportsThinking, Boolean supportsReasoningEffort) {
            this(name, provider, model, baseUrl, apiKey, supportsThinking, supportsReasoningEffort, null, null, null, null, null, null);
        }
        @Override
        public String toString() {
            return "ModelInput[provider=" + provider + ", model=" + model + "]";
        }
    }
    public record ModeSelection(String requestedMode, String effectiveMode, boolean thinking, String reasoningEffort,
                                boolean subagents) {}
    public record TokenUsage(long input, long output, long total) {}
    public record AgentPlan(String kind, String message, Map<String, Object> inputs) {}
    private record ModelTurn(ChatModel model, Prompt prompt, Duration streamTimeout) {}
}
