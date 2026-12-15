package dev.kualu.agentscope;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.tool.AgentTool;
import io.agentscope.core.tool.ToolCallParam;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.util.Map;
import java.util.Objects;

/**
 * Exposes one of our {@link dev.kualu.llm.AgentTool}s to an AgentScope agent. The
 * tool runs on a bounded-elastic thread (our tools block), and failures come back as
 * result text in {@code ToolLoop}'s wording (spec B5), so the sub-agent sees the same
 * error vocabulary as the orchestrator.
 */
final class AgentToolBridge implements AgentTool {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final TypeReference<Map<String, Object>> MAP = new TypeReference<>() {
    };

    private final dev.kualu.llm.AgentTool tool;
    private final Map<String, Object> parameters;

    AgentToolBridge(dev.kualu.llm.AgentTool tool) {
        this.tool = Objects.requireNonNull(tool, "tool");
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
        return Mono.fromCallable(() -> ToolResultBlock.text(execute(param.getInput())))
                .subscribeOn(Schedulers.boundedElastic());
    }

    private String execute(Map<String, Object> input) {
        try {
            String result = tool.execute(JSON.writeValueAsString(input == null ? Map.of() : input));
            return result == null ? "" : result;
        } catch (Exception ex) {
            String reason = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
            return "error: tool '" + tool.name() + "' failed: " + reason;
        }
    }
}
