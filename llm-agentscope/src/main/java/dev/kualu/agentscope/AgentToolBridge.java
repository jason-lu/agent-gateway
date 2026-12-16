package dev.kualu.agentscope;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.kualu.llm.ToolEvent;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.tool.AgentTool;
import io.agentscope.core.tool.ToolCallParam;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Exposes one of our {@link dev.kualu.llm.AgentTool}s to an AgentScope agent. The
 * tool runs on a bounded-elastic thread (our tools block), and failures come back as
 * result text in {@code ToolLoop}'s wording (spec B5), so the sub-agent sees the same
 * error vocabulary as the orchestrator.
 *
 * <p>Each call is reported to the {@link Observer} as START/END {@link ToolEvent}s
 * (orchestrator-shaped; the delegation adds {@code agentId}/{@code runId}).
 */
final class AgentToolBridge implements AgentTool {

    /** Where a sub-agent's tool calls are reported. */
    interface Observer {
        void onTool(ToolEvent event);
    }

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final TypeReference<Map<String, Object>> MAP = new TypeReference<>() {
    };

    private final dev.kualu.llm.AgentTool tool;
    private final Map<String, Object> parameters;
    private final Observer observer;

    AgentToolBridge(dev.kualu.llm.AgentTool tool) {
        this(tool, event -> { });
    }

    AgentToolBridge(dev.kualu.llm.AgentTool tool, Observer observer) {
        this.tool = Objects.requireNonNull(tool, "tool");
        this.observer = Objects.requireNonNull(observer, "observer");
        try {
            this.parameters = JSON.readValue(tool.parametersJson(), MAP);
        } catch (Exception ex) {
            throw new IllegalArgumentException("tool '" + tool.name() + "' has an invalid parameter schema", ex);
        }
    }

    @Override
    public String getName() {
        return tool.name();
    }

    @Override
    public String getDescription() {
        return tool.description();
    }

    @Override
    public Map<String, Object> getParameters() {
        return parameters;
    }

    @Override
    public Mono<ToolResultBlock> callAsync(ToolCallParam param) {
        return Mono.fromCallable(() -> ToolResultBlock.text(execute(param)))
                .subscribeOn(Schedulers.boundedElastic());
    }

    private String execute(ToolCallParam param) throws Exception {
        String arguments = JSON.writeValueAsString(param.getInput() == null ? Map.of() : param.getInput());
        String callId = param.getToolUseBlock() != null && param.getToolUseBlock().getId() != null
                ? param.getToolUseBlock().getId()
                : "call_" + UUID.randomUUID().toString().substring(0, 8);
        observer.onTool(new ToolEvent(callId, tool.name(), ToolEvent.Phase.START, arguments, null, false));
        String result;
        boolean error;
        try {
            String out = tool.execute(arguments);
            result = out == null ? "" : out;
            error = false;
        } catch (Exception ex) {
            String reason = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
            result = "error: tool '" + tool.name() + "' failed: " + reason;
            error = true;
        }
        observer.onTool(new ToolEvent(callId, tool.name(), ToolEvent.Phase.END, arguments, result, error));
        return result;
    }
}
