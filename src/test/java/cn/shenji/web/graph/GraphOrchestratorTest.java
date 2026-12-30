package cn.shenji.web.graph;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;

class GraphOrchestratorTest {
    private final GraphOrchestrator graph = new GraphOrchestrator();

    @Test
    void routesToAuditOnlyAndPreservesDomainException() {
        var nodes = new ArrayList<String>();
        var domain = new IllegalArgumentException("invalid audit");
        assertThatThrownBy(() -> graph.run("audit", new GraphOrchestrator.RunSteps() {
            public GraphOrchestrator.Route route() {
                return GraphOrchestrator.Route.AUDIT;
            }

            public void chat() {
                throw new AssertionError("chat must not run");
            }

            public void audit() {
                throw domain;
            }

            public void onNode(String name) {
                nodes.add(name);
            }
        })).isSameAs(domain);
        assertThat(nodes).containsExactly("route", "audit");
    }

    @Test
    void graphLoopsFromToolResultsBackToModel() throws Exception {
        var nodes = new ArrayList<String>();
        var first = callingTool();
        var done = new AssistantMessage("done");
        AssistantMessage result = graph.runAgent("agent", List.of(new UserMessage("go")), new GraphOrchestrator.AgentSteps() {
            public AssistantMessage model(List<Message> transcript) {
                if (transcript.size() == 1) {
                    return first;
                }
                assertThat(transcript.get(1)).isSameAs(first);
                assertThat(transcript.get(2)).isInstanceOf(ToolResponseMessage.class);
                return done;
            }

            public ToolResponseMessage execute(List<AssistantMessage.ToolCall> tools) {
                var call = tools.get(0);
                return ToolResponseMessage.builder().responses(List.of(
                        new ToolResponseMessage.ToolResponse(call.id(), call.name(), "{}"))).build();
            }

            public void onNode(String name) {
                nodes.add(name);
            }
        }, 2);
        assertThat(result).isSameAs(done);
        assertThat(nodes).containsExactly("model", "tools", "model");
    }

    @Test
    void doesNotExecuteBeyondConfiguredRoundLimit() {
        var executions = new AtomicInteger();
        assertThatThrownBy(() -> graph.runAgent("limit", List.of(new UserMessage("go")), new GraphOrchestrator.AgentSteps() {
            public AssistantMessage model(List<Message> transcript) {
                return callingTool();
            }

            public ToolResponseMessage execute(List<AssistantMessage.ToolCall> tools) {
                executions.incrementAndGet();
                var call = tools.get(0);
                return ToolResponseMessage.builder().responses(List.of(
                        new ToolResponseMessage.ToolResponse(call.id(), call.name(), "{}"))).build();
            }
        }, 1)).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("轮次上限");
        assertThat(executions).hasValue(1);
    }

    private AssistantMessage callingTool() {
        return AssistantMessage.builder().content("").toolCalls(List.of(
                new AssistantMessage.ToolCall("call-1", "function", "check", "{}"))).build();
    }
}
