package dev.kualu.agentscope;

import dev.kualu.llm.AgentTool;
import dev.kualu.llm.ToolCall;
import dev.kualu.llm.tools.ToolLoop;
import dev.kualu.llm.tools.ToolPermissions;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.permission.PermissionContextState;
import io.agentscope.core.permission.PermissionDecision;
import io.agentscope.core.tool.ToolBase;
import io.agentscope.core.tool.ToolCallParam;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Mono;

import java.util.Map;

/**
 * One of our tools in the main chat's agent. (Sub-agents use {@link AgentToolBridge}.) Calls of
 * one round run one after another, and failures come back as result text in
 * {@link ToolLoop}'s wording.
 */
final class TurnTool extends ToolBase {

    private static final Logger log = LoggerFactory.getLogger(TurnTool.class);

    private final AgentTool tool;
    private final TurnRecorder recorder;
    private final ToolPermissions permissions;

    TurnTool(AgentTool tool, ToolSchema schema, TurnRecorder recorder, ToolPermissions permissions) {
        super(ToolBase.builder()
                .name(schema.getName())
                .description(schema.getDescription())
                .inputSchema(schema.getParameters())
                .concurrencySafe(false));
        this.tool = tool;
        this.recorder = recorder;
        this.permissions = permissions;
    }

    @Override
    public Mono<PermissionDecision> checkPermissions(Map<String, Object> input, PermissionContextState context) {
        return Mono.fromCallable(() ->
                asks() ? PermissionDecision.ask(getName()) : PermissionDecision.allow(getName()));
    }

    /** When in doubt, ask. */
    private boolean asks() {
        try {
            return permissions.asks(getName());
        } catch (RuntimeException ex) {
            log.warn("permission check for tool '{}' failed; asking the user", getName(), ex);
            return true;
        }
    }

    @Override
    public Mono<ToolResultBlock> callAsync(ToolCallParam param) {
        // The raw argument text from the model; param.getInput() is a re-parsed map.
        ToolCall call = AgentScopeChatClient.toToolCall(param.getToolUseBlock());
        return Mono.fromCallable(() -> ToolResultBlock.text(execute(call)));
    }

    private String execute(ToolCall call) {
        if (!recorder.startCall(call)) {
            return ToolLoop.CANCELLED_RESULT;
        }
        long started = System.nanoTime();
        String result;
        boolean error = false;
        try {
            String output = tool.execute(call.arguments());
            result = output == null ? "" : output;
        } catch (Exception | Error ex) {
            // Errors too: Reactor doesn't deliver a LinkageError, so the turn would wait forever.
            if (ex instanceof Error) {
                log.error("tool '{}' failed", call.name(), ex);
            }
            String reason = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
            result = "error: tool '" + call.name() + "' failed: " + reason;
            error = true;
        }
        recorder.finishCall(call, result, error, (System.nanoTime() - started) / 1_000_000);
        return result;
    }
}
