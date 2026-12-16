package dev.kualu.llm;

import java.util.Objects;

/**
 * One tool-call lifecycle observation for live UIs. Fired before the call runs
 * ({@link Phase#START}) and again when it finishes ({@link Phase#END}); only
 * tool execution produces these — model text still travels as deltas.
 *
 * @param callId        correlation id of the {@link ToolCall}
 * @param name          tool name
 * @param phase         START or END
 * @param argumentsJson arguments JSON the model supplied (present on both phases)
 * @param result        result text placed in the {@code tool} message (END only)
 * @param error         true when the call failed (unknown tool or thrown fault)
 * @param agentId       sub-agent that made the call, or {@code null} for the orchestrator
 * @param runId         the sub-agent delegation it belongs to ({@link AgentEvent#runId()}), or {@code null}
 */
public record ToolEvent(String callId, String name, Phase phase, String argumentsJson, String result,
        boolean error, String agentId, String runId) {

    public enum Phase {
        START, END
    }

    public ToolEvent {
        Objects.requireNonNull(callId, "callId");
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(phase, "phase");
        Objects.requireNonNull(argumentsJson, "argumentsJson");
    }

    /** An orchestrator tool event. */
    public ToolEvent(String callId, String name, Phase phase, String argumentsJson, String result, boolean error) {
        this(callId, name, phase, argumentsJson, result, error, null, null);
    }

    public static ToolEvent start(ToolCall call) {
        return new ToolEvent(call.id(), call.name(), Phase.START, call.arguments(), null, false);
    }

    public static ToolEvent end(ToolCall call, String result, boolean error) {
        return new ToolEvent(call.id(), call.name(), Phase.END, call.arguments(), result, error);
    }

    /** The same event attributed to a sub-agent delegation. */
    public ToolEvent fromAgent(String agentId, String runId) {
        return new ToolEvent(callId, name, phase, argumentsJson, result, error, agentId, runId);
    }
}
