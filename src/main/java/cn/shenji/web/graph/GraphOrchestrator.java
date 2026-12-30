package cn.shenji.web.graph;

import static com.alibaba.cloud.ai.graph.StateGraph.END;
import static com.alibaba.cloud.ai.graph.StateGraph.START;
import static com.alibaba.cloud.ai.graph.action.AsyncEdgeAction.edge_async;
import static com.alibaba.cloud.ai.graph.action.AsyncNodeAction.node_async;

import com.alibaba.cloud.ai.graph.CompileConfig;
import com.alibaba.cloud.ai.graph.CompiledGraph;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.StateGraph;
import com.alibaba.cloud.ai.graph.state.strategy.ReplaceStrategy;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.stereotype.Component;

@Component
public class GraphOrchestrator {
    private static final String ROUTE = "route";
    private static final String CHAT = "chat";
    private static final String AUDIT = "audit";
    private static final String WEB = "web";
    private static final String MODEL = "model";
    private static final String TOOLS = "tools";
    private static final String LIMIT = "toolLimit";
    private static final String TOOL_ROUNDS = "toolRounds";
    private static final String HAS_TOOLS = "hasTools";

    public enum Route { CHAT, AUDIT, WEB, STOP }

    public interface RunSteps {
        Route route() throws Exception;
        void chat() throws Exception;
        void audit() throws Exception;

        default void web() throws Exception { chat(); }

        default void onNode(String name) {}
    }

    public interface AgentSteps {
        AssistantMessage model(List<Message> transcript) throws Exception;
        ToolResponseMessage execute(List<AssistantMessage.ToolCall> calls) throws Exception;

        default void onNode(String name) {}
    }

    @FunctionalInterface
    public interface WorkflowLayer { void execute(List<String> nodeIds) throws Exception; }

    public void runWorkflow(String runId, List<List<String>> layers, WorkflowLayer executor) throws Exception {
        var failure = new AtomicReference<Exception>();
        var graph = new StateGraph("shenji-published-workflow", Map::of);
        String previous = START;
        for (int i = 0; i < layers.size(); i++) {
            String name = "layer-" + i;
            List<String> ready = layers.get(i);
            graph.addNode(name, node_async(state -> capture(failure, () -> {
                executor.execute(ready);
                return Map.of();
            })));
            graph.addEdge(previous, name);
            previous = name;
        }
        graph.addEdge(previous, END);
        execute(graph.compile(CompileConfig.builder().recursionLimit(layers.size() + 3).build()), runId, Map.of(), failure);
    }

    public void run(String runId, RunSteps steps) throws Exception {
        var failure = new AtomicReference<Exception>();
        var graph = new StateGraph("shenji-audit-run", () -> Map.of(ROUTE, new ReplaceStrategy()))
                .addNode(ROUTE, node_async(state -> capture(failure, () -> {
                    steps.onNode(ROUTE);
                    return Map.of(ROUTE, Objects.requireNonNull(steps.route()).name());
                })))
                .addNode(CHAT, node_async(state -> capture(failure, () -> {
                    steps.onNode(CHAT);
                    steps.chat();
                    return Map.of();
                })))
                .addNode(AUDIT, node_async(state -> capture(failure, () -> {
                    steps.onNode(AUDIT);
                    steps.audit();
                    return Map.of();
                })))
                .addNode(WEB, node_async(state -> capture(failure, () -> {
                    steps.onNode(WEB);
                    steps.web();
                    return Map.of();
                })))
                .addEdge(START, ROUTE)
                .addConditionalEdges(ROUTE, edge_async(state -> state.<String>value(ROUTE).orElseThrow()),
                        Map.of(Route.CHAT.name(), CHAT, Route.AUDIT.name(), AUDIT, Route.WEB.name(), WEB,
                                Route.STOP.name(), END))
                .addEdge(CHAT, END)
                .addEdge(AUDIT, END)
                .addEdge(WEB, END)
                .compile();
        execute(graph, runId, Map.of(), failure);
    }

    public AssistantMessage runAgent(String runId, List<Message> messages, AgentSteps steps, int maxToolRounds)
            throws Exception {
        if (maxToolRounds < 0 || maxToolRounds > 50) {
            throw new IllegalArgumentException("工具轮次必须介于 0 和 50 之间");
        }
        var failure = new AtomicReference<Exception>();
        var transcript = new ArrayList<>(messages);
        var latest = new AtomicReference<AssistantMessage>();
        var graph = new StateGraph("shenji-agent-loop",
                () -> Map.of(TOOL_ROUNDS, new ReplaceStrategy(), HAS_TOOLS, new ReplaceStrategy()))
                .addNode(MODEL, node_async(state -> capture(failure, () -> {
                    steps.onNode(MODEL);
                    AssistantMessage response = Objects.requireNonNull(steps.model(List.copyOf(transcript)));
                    latest.set(response);
                    transcript.add(response);
                    return Map.of(HAS_TOOLS, response.hasToolCalls());
                })))
                .addNode(TOOLS, node_async(state -> capture(failure, () -> {
                    steps.onNode(TOOLS);
                    var calls = List.copyOf(latest.get().getToolCalls());
                    Map<String, String> accepted = toolCalls(calls);
                    ToolResponseMessage result = Objects.requireNonNull(steps.execute(calls));
                    verifyToolResults(accepted, result);
                    transcript.add(result);
                    return Map.of(TOOL_ROUNDS, state.value(TOOL_ROUNDS, 0) + 1);
                })))
                .addNode(LIMIT, node_async(state -> capture(failure, () -> {
                    throw new IllegalArgumentException("智能体已达到本次工具调用轮次上限");
                })))
                .addEdge(START, MODEL)
                .addConditionalEdges(MODEL, edge_async(state -> {
                    if (!state.value(HAS_TOOLS, false)) {
                        return "finish";
                    }
                    return state.value(TOOL_ROUNDS, 0) < maxToolRounds ? TOOLS : LIMIT;
                }), Map.of("finish", END, TOOLS, TOOLS, LIMIT, LIMIT))
                .addEdge(TOOLS, MODEL)
                .addEdge(LIMIT, END)
                .compile(CompileConfig.builder().recursionLimit(maxToolRounds * 2 + 4).build());
        execute(graph, runId, Map.of(TOOL_ROUNDS, 0), failure);
        return Objects.requireNonNull(latest.get());
    }

    private static void execute(CompiledGraph graph, String runId, Map<String, Object> input,
            AtomicReference<Exception> failure) throws Exception {
        try {
            var config = RunnableConfig.builder().threadId(runId).build();
            if (graph.invoke(input, config).isEmpty()) {
                throw new IllegalStateException("工作流没有返回最终状态");
            }
        } catch (RuntimeException graphFailure) {
            if (failure.get() == null) {
                throw graphFailure;
            }
        }
        if (failure.get() != null) {
            throw failure.get();
        }
    }

    private static Map<String, String> toolCalls(List<AssistantMessage.ToolCall> calls) {
        Map<String, String> expected = new HashMap<>();
        for (var call : calls) {
            if (call.id() == null || call.id().isBlank() || call.name() == null || call.name().isBlank()
                    || expected.putIfAbsent(call.id(), call.name()) != null) {
                throw new IllegalArgumentException("模型返回了无法关联的工具调用");
            }
        }
        return expected;
    }

    private static void verifyToolResults(Map<String, String> expected, ToolResponseMessage result) {
        for (var response : result.getResponses()) {
            String name = expected.remove(response.id());
            if (name == null || !name.equals(response.name())) {
                throw new IllegalArgumentException("工具结果与模型请求不匹配");
            }
        }
        if (!expected.isEmpty()) {
            throw new IllegalArgumentException("部分工具未返回可关联的结果");
        }
    }

    private static Map<String, Object> capture(AtomicReference<Exception> failure, Node node) throws Exception {
        try {
            return node.call();
        } catch (Exception callbackFailure) {
            failure.compareAndSet(null, callbackFailure);
            throw callbackFailure;
        }
    }

    @FunctionalInterface
    private interface Node {
        Map<String, Object> call() throws Exception;
    }
}
