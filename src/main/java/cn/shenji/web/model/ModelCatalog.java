package cn.shenji.web.model;

import java.net.URI;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import tools.jackson.databind.json.JsonMapper;

@Component
class ModelCatalog {
    static final String DEEPSEEK = "deepseek";
    static final String OPENAI = "openai";
    static final String COMPATIBLE = "openai-compatible";
    static final String ENV_ID = "deepseek";
    static final String CHAT = "chat-completions";
    static final String RESPONSES = "responses/v1";
    private static final String KEY_PREFIX = "model.provider.";
    private final JdbcTemplate jdbc;
    private final Environment environment;
    private final LocalModelSecrets secrets;
    private final JsonMapper json = new JsonMapper();

    ModelCatalog(JdbcTemplate jdbc, Environment environment, LocalModelSecrets secrets) {
        this.jdbc = jdbc;
        this.environment = environment;
        this.secrets = secrets;
    }

    List<Entry> list() {
        Map<String, Entry> profiles = new LinkedHashMap<>();
        profiles.put(ENV_ID, environmentEntry());
        ollama().ifPresent(entry -> profiles.put(entry.id(), entry));
        jdbc.query("SELECT key, value FROM settings WHERE key LIKE ? ORDER BY key", rs -> {
            String id = rs.getString(1).substring(KEY_PREFIX.length());
            profiles.put(id, new Entry(id, json.readValue(rs.getString(2), Configuration.class), false));
        }, KEY_PREFIX + "%");
        return List.copyOf(profiles.values());
    }

    Optional<Entry> get(String id) {
        if (id == null) {
            return Optional.empty();
        }
        if ("ollama".equals(id) && ollama().isPresent()) return ollama();
        var rows = jdbc.queryForList("SELECT value FROM settings WHERE key = ?", String.class, KEY_PREFIX + id);
        if (!rows.isEmpty()) {
            return Optional.of(new Entry(id, json.readValue(rows.get(0), Configuration.class), false));
        }
        return ENV_ID.equals(id) ? Optional.of(environmentEntry()) : Optional.empty();
    }

    synchronized Entry put(String id, ModelService.ModelInput input) {
        var entry = draft(id, input, false);
        jdbc.update("""
                INSERT INTO settings (key, value) VALUES (?,?)
                ON CONFLICT(key) DO UPDATE SET value = excluded.value
                """, KEY_PREFIX + id, json.writeValueAsString(entry.config()));
        return entry;
    }

    Entry draft(String id, ModelService.ModelInput input, boolean discovery) {
        if (id == null || !id.matches("[a-z][a-z0-9._-]{0,63}") || ModelService.LOCAL_ID.equals(id)) {
            throw new IllegalArgumentException("模型标识需为 1 至 64 个小写字母、数字、点、横线或下划线，且以字母开头");
        }
        if ("ollama".equals(id) && ollama().isPresent()) throw new IllegalArgumentException("本机模型由环境配置");
        var previous = get(id).map(Entry::config);
        String provider = input.provider() == null ? DEEPSEEK : input.provider().strip().toLowerCase(Locale.ROOT);
        if (!DEEPSEEK.equals(provider) && !OPENAI.equals(provider) && !COMPATIBLE.equals(provider)) {
            throw new IllegalArgumentException("请选择 DeepSeek、OpenAI 或 OpenAI 兼容供应商");
        }
        String model = discovery && !StringUtils.hasText(input.model()) ? "discovery" : required(input.model(), "模型 ID", 200);
        String name = StringUtils.hasText(input.name()) ? required(input.name(), "显示名称", 100) : model;
        String base = url(StringUtils.hasText(input.baseUrl()) ? input.baseUrl() : switch (provider) {
            case DEEPSEEK -> "https://api.deepseek.com";
            case OPENAI -> "https://api.openai.com/v1";
            default -> null;
        });
        String ciphertext = null;
        if (StringUtils.hasText(input.apiKey())) {
            String key = required(input.apiKey(), "API 密钥", 4096);
            ciphertext = secrets.protect(id, key);
        } else if (input.apiKey() == null && previous.isPresent()) {
            var old = previous.get();
            if (old.provider().equals(provider) && old.baseUrl().equals(base)) {
                ciphertext = old.ciphertext();
            }
        }
        boolean thinking = input.supportsThinking() == null ? DEEPSEEK.equals(provider) : input.supportsThinking();
        boolean effort = input.supportsReasoningEffort() == null
                ? DEEPSEEK.equals(provider) && thinking : thinking && input.supportsReasoningEffort();
        String protocol = StringUtils.hasText(input.protocol()) ? input.protocol().strip() : CHAT;
        if (!CHAT.equals(protocol) && !RESPONSES.equals(protocol)) throw new IllegalArgumentException("请选择支持的接口协议");
        Integer output = bounds(input.maxOutputTokens(), 1, 1_000_000, "最大输出 Token");
        Integer context = bounds(input.contextWindow(), 1, 10_000_000, "最大输入 Token");
        Integer timeout = bounds(input.streamTimeoutSeconds(), 5, 600, "流式超时");
        Double temperature = input.temperature();
        if (temperature != null && (!Double.isFinite(temperature) || temperature < 0 || temperature > 2)) {
            throw new IllegalArgumentException("模型温度应在 0 至 2 之间");
        }
        String description = input.description() == null ? "" : input.description().strip();
        if (description.length() > 1500) throw new IllegalArgumentException("模型描述最多 1500 字");
        var config = new Configuration(name, provider, model, base, ciphertext, thinking, effort, output, temperature,
                timeout, context, CHAT.equals(protocol) ? null : protocol, description);
        return new Entry(id, config, false);
    }

    boolean remove(String id) {
        return jdbc.update("DELETE FROM settings WHERE key = ?", KEY_PREFIX + id) > 0;
    }

    private static Integer bounds(Integer value, int min, int max, String label) {
        if (value != null && (value < min || value > max)) {
            throw new IllegalArgumentException(label + "须在 " + min + " 至 " + max + " 之间");
        }
        return value;
    }

    private Optional<Entry> ollama() {
        String model = environment.getProperty("SHENJI_OLLAMA_MODEL", "").strip();
        if (model.isEmpty()) return Optional.empty();
        return Optional.of(new Entry("ollama", new Configuration("Ollama", COMPATIBLE, model,
                "http://127.0.0.1:11434/v1", null, false, false, null, null, 180, null, null, "本机推理"), true));
    }

    boolean configured(Entry entry) {
        if (entry.environment() && entry.id().equals("ollama")) return true;
        return entry.environment() ? StringUtils.hasText(environment.getProperty("DEEPSEEK_API_KEY"))
                : StringUtils.hasText(entry.config().ciphertext());
    }

    String key(Entry entry) {
        if (entry.environment() && entry.id().equals("ollama")) return "ollama";
        return entry.environment() ? environment.getProperty("DEEPSEEK_API_KEY", "").strip()
                : secrets.unprotect(entry.id(), entry.config().ciphertext());
    }

    private Entry environmentEntry() {
        String model = environment.getProperty("SHENJI_DEEPSEEK_MODEL", "deepseek-flash");
        String base = environment.getProperty("SHENJI_DEEPSEEK_BASE_URL", "https://api.deepseek.com");
        return new Entry(ENV_ID, new Configuration("DeepSeek", DEEPSEEK, required(model, "模型名称", 200), url(base),
                null, true, true, null, null, null, null, null, null), true);
    }

    private static String required(String value, String label, int length) {
        if (!StringUtils.hasText(value) || value.strip().length() > length
                || value.strip().codePoints().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException(label + "无效");
        }
        return value.strip();
    }

    private static String url(String value) {
        URI uri;
        try {
            uri = URI.create(required(value, "模型 API 地址", 1000));
        } catch (IllegalArgumentException failure) {
            throw new IllegalArgumentException("请填写有效的模型 API 地址");
        }
        String host = uri.getHost();
        String scheme = uri.getScheme();
        boolean loopback = "localhost".equalsIgnoreCase(host) || "127.0.0.1".equals(host) || "[::1]".equals(host);
        boolean allowed = "https".equalsIgnoreCase(scheme) || ("http".equalsIgnoreCase(scheme) && loopback);
        if (!allowed || host == null || uri.getRawUserInfo() != null || uri.getRawQuery() != null
                || uri.getRawFragment() != null || uri.getPort() == 0 || uri.getPort() > 65535) {
            throw new IllegalArgumentException("模型 API 地址应使用 HTTPS 或本机 HTTP，并且不含账户信息及查询参数");
        }
        return uri.toASCIIString().replaceFirst("/+$", "");
    }

    record Configuration(String name, String provider, String model, String baseUrl, String ciphertext,
                         boolean supportsThinking, boolean supportsReasoningEffort, Integer maxOutputTokens,
                         Double temperature, Integer streamTimeoutSeconds, Integer contextWindow, String protocol,
                         String description) {
        String modelsUrl() { return baseUrl + "/models"; }
    }
    record Entry(String id, Configuration config, boolean environment) {}
}
