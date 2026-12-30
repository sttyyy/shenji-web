package cn.shenji.web.capability;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.env.MockEnvironment;
import tools.jackson.databind.json.JsonMapper;

class AcpTextClientTest {
    @TempDir Path home;

    @Test
    void delegatesOnlyTextAndRefusesAgentHostRequests() throws IOException {
        var client = fixture("delegate");
        assertThat(client.profiles()).containsExactly(new AcpTextClient.ProfileInfo("fixture"));
        assertThat(client.prompt("fixture", "Synthetic audit question", Duration.ofSeconds(15), () -> false))
                .isEqualTo("fixture reply");
    }

    @Test
    void enforcesDeadlineAndRejectsExcessiveOutput() throws IOException {
        var slow = fixture("slow");
        assertThatThrownBy(() -> slow.prompt("fixture", "Synthetic question", Duration.ofSeconds(1), () -> false))
                .isInstanceOf(IOException.class).hasMessageContaining("超时");

        var verbose = fixture("verbose");
        assertThatThrownBy(() -> verbose.prompt("fixture", "Synthetic question", Duration.ofSeconds(15), () -> false))
                .isInstanceOf(IOException.class).hasMessageContaining("传输上限");
    }

    @Test
    void doesNotLaunchUnavailableOrCancelledProfiles() throws IOException {
        var noProfiles = new AcpTextClient(new MockEnvironment());
        assertThat(noProfiles.profiles()).isEmpty();
        assertThatThrownBy(() -> noProfiles.prompt("fixture", "Synthetic audit", null, null))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("未在本机");
        var cancelled = fixture("delegate");
        assertThatThrownBy(() -> cancelled.prompt("fixture", "Synthetic audit", null, () -> true))
                .isInstanceOf(InterruptedIOException.class).hasMessageContaining("取消");
    }

    private AcpTextClient fixture(String mode) throws IOException {
        Path check = home.resolve("AgentFixture.java");
        Files.writeString(check, SOURCE);
        boolean windows = System.getProperty("os.name", "").startsWith("Windows");
        String java = Path.of(System.getProperty("java.home"), "bin", windows ? "java.exe" : "java").toString();
        String profiles = new JsonMapper().writeValueAsString(Map.of("fixture", Map.of(
                "command", java, "args", List.of(check.toString(), mode), "envRefs", List.of("SHENJI_FIXTURE_APPROVED"))));
        return new AcpTextClient(new MockEnvironment().withProperty("SHENJI_ACP_PROFILES", profiles)
                .withProperty("SHENJI_FIXTURE_APPROVED", "approved-test-value"));
    }

    private static final String SOURCE = """
            import java.io.*;
            import java.nio.charset.StandardCharsets;
            import java.nio.file.*;
            public class AgentFixture {
                public static void main(String[] args) throws Exception {
                    try (var reader = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
                            var writer = new PrintWriter(new OutputStreamWriter(System.out, StandardCharsets.UTF_8), true)) {
                        require("approved-test-value".equals(System.getenv("SHENJI_FIXTURE_APPROVED")));
                        require(System.getenv("CLASSPATH") == null);
                        require(Path.of("").toAbsolutePath().getFileName().toString().startsWith("shenji-acp-"));
                        if ("slow".equals(args[0])) {
                            Thread.sleep(30000);
                            return;
                        }
                        if ("verbose".equals(args[0])) {
                            writer.println("Z".repeat(140000));
                            return;
                        }
                        String initialize = reader.readLine();
                        require(initialize.contains("\\"method\\":\\"initialize\\"")
                                && initialize.contains("\\"protocolVersion\\":1")
                                && initialize.contains("\\"clientCapabilities\\":{}"));
                        writer.println("{\\"jsonrpc\\":\\"2.0\\",\\"id\\":1,\\"result\\":{\\"protocolVersion\\":1}}");
                        String session = reader.readLine();
                        require(session.contains("\\"method\\":\\"session/new\\"") && session.contains("\\"mcpServers\\":[]"));
                        writer.println("{\\"jsonrpc\\":\\"2.0\\",\\"id\\":2,\\"result\\":{\\"sessionId\\":\\"fixture\\"}}");
                        String prompt = reader.readLine();
                        require(prompt.contains("\\"method\\":\\"session/prompt\\"") && prompt.contains("Synthetic audit question"));
                        writer.println("{\\"jsonrpc\\":\\"2.0\\",\\"method\\":\\"session/request_permission\\",\\"id\\":\\"p\\",\\"params\\":{}}");
                        require(reader.readLine().contains("\\"outcome\\":{\\"outcome\\":\\"cancelled\\"}"));
                        writer.println("{\\"jsonrpc\\":\\"2.0\\",\\"method\\":\\"fs/read_text_file\\",\\"id\\":\\"f\\",\\"params\\":{}}");
                        require(reader.readLine().contains("-32601"));
                        writer.println("{\\"jsonrpc\\":\\"2.0\\",\\"method\\":\\"terminal/create\\",\\"id\\":\\"t\\",\\"params\\":{}}");
                        require(reader.readLine().contains("-32601"));
                        stream(writer, "fixture", "agent_thought_chunk", "internal thought");
                        stream(writer, "foreign", "agent_message_chunk", "foreign message");
                        stream(writer, "fixture", "agent_message_chunk", "fixture ");
                        stream(writer, "fixture", "agent_message_chunk", "reply");
                        writer.println("{\\"jsonrpc\\":\\"2.0\\",\\"id\\":3,\\"result\\":{\\"stopReason\\":\\"end_turn\\"}}");
                    }
                }

                static void stream(PrintWriter writer, String session, String kind, String value) {
                    writer.println("{\\"jsonrpc\\":\\"2.0\\",\\"method\\":\\"session/update\\",\\"params\\":{\\"sessionId\\":\\"" + session
                            + "\\",\\"update\\":{\\"sessionUpdate\\":\\"" + kind
                            + "\\",\\"content\\":{\\"type\\":\\"text\\",\\"text\\":\\"" + value + "\\"}}}}");
                }

                static void require(boolean condition) {
                    if (!condition) throw new IllegalStateException("Invalid fixture request");
                }
            }
            """;
}
