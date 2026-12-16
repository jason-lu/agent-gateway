package dev.kualu.llm;

import java.util.Objects;

/**
 * One sub-agent delegation starting or finishing, for live UIs (spec
 * agentscope-migration S2.11). Only the orchestrator's text reaches the client as
 * deltas; a sub-agent shows up as these events plus its own {@link ToolEvent}s,
 * which carry the same {@code agentId} and {@code runId}.
 *
 * @param runId         id of this delegation (one sub-agent can run several times a turn)
 * @param agentId       configured sub-agent id, e.g. {@code coder}
 * @param phase         START or END
 * @param task          the task the orchestrator passed, display-bounded
 * @param resultPreview start of the result handed back (END, success only)
 * @param error         failure text (END only), {@code null} on success
 */
public record AgentEvent(String runId, String agentId, Phase phase, String task, String resultPreview,
        String error) {

    public enum Phase {
        START, END
    }

    public AgentEvent {
        Objects.requireNonNull(runId, "runId");
        Objects.requireNonNull(agentId, "agentId");
        Objects.requireNonNull(phase, "phase");
        Objects.requireNonNull(task, "task");
    }

    public static AgentEvent start(String runId, String agentId, String task) {
        return new AgentEvent(runId, agentId, Phase.START, task, null, null);
    }

    public static AgentEvent end(String runId, String agentId, String task, String resultPreview, String error) {
        return new AgentEvent(runId, agentId, Phase.END, task, error == null ? resultPreview : null, error);
    }
}
