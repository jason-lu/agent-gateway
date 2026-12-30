package dev.kualu.agentscope;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.kualu.llm.AgentEvent;
import dev.kualu.llm.AgentTool;
import dev.kualu.llm.ToolEvent;
import dev.kualu.llm.agents.MultiAgentLimits;
import dev.kualu.llm.agents.SubAgentDefinition;
import dev.kualu.llm.agents.SubAgentRegistry;
import dev.kualu.llm.client.ChatModelClient;
import dev.kualu.llm.metrics.TurnTimings;
import io.agentscope.core.ReActAgent;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.model.Model;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.core.tool.ToolkitConfig;
import io.agentscope.core.tool.subagent.SubAgentConfig;
import io.agentscope.core.tool.subagent.SubAgentTool;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;

/**
 * Delegation from the orchestrator's {@code ToolLoop} to configured sub-agents
 * (spec agentscope-migration S2.11, P4.2/P4.3).
 *
 * <p>Each offered sub-agent becomes one orchestrator tool, {@code delegate_<id>},
 * taking a self-contained {@code task}. A call runs a fresh AgentScope
 * {@link ReActAgent} through AgentScope's {@link SubAgentTool}: the sub-agent's own
 * system prompt, the tools left after the permission intersection, its round cap,
 * and no state store, so it sees neither the session memory nor earlier delegations.
 * Only its final text returns, passed through the moderation gate and truncated.
 *
 * <p>Limits per orchestrator turn: at most {@code maxConcurrent} delegations at once
 * and one time budget shared by all of them, counted while a sub-agent runs. Sub-agents are never offered
 * delegate tools, so nesting stops at depth 1, within {@code maxDepth}. A delegation
 * ends early when the orchestrator thread is interrupted, the budget runs out, or an
 * event can't be delivered (the client went away): the subscription is cancelled,
 * which interrupts the agent and aborts its upstream call. Failures come back as
 * {@code error: ...} text, like any tool (spec B5).
 *
 * <p>Observability (P4.3): {@link AgentEvent}s at start and end, the sub-agent's tool
 * calls as {@link ToolEvent}s carrying {@code agentId}/{@code runId}, token usage
 * attributed by {@code agentId}, and a transcript in the log only: INFO for start and
 * end, DEBUG for the task, every tool call and the result. Nothing is persisted.
 *
 * <p>A sub-agent is offered only when its model resolves to an
 * {@link AgentScopeChatClient}.
 */
public final class SubAgentDelegation {

    /** Cap on the result text handed back to the orchestrator. */
    public static final int RESULT_LIMIT = 8000;
    /** Cap on the task / result text carried by {@link AgentEvent}s. */
    static final int EVENT_PREVIEW_LIMIT = 500;
    static final String TOOL_PREFIX = "delegate_";

    private static final Logger log = LoggerFactory.getLogger(SubAgentDelegation.class);
    /** {@link SubAgentTool} prefixes its result with a session id we never continue. */
    private static final Pattern SESSION_PREFIX = Pattern.compile("\\Asession_id: [^\\n]*\\n\\n");
    private static final String PARAMETERS = """
            {"type":"object","properties":{"task":{"type":"string",\
            "description":"The complete task. The agent cannot see this conversation, so include every file name, requirement and detail it needs."}},\
            "required":["task"]}""";

    /**
     * What one orchestrator turn hands to its delegations.
     *
     * @param owner      session owner (logging)
     * @param sessionId  session id (logging)
     * @param clients    the chat client for a sub-agent (blank provider/model resolve to the
     *                   session's); {@code null} or a non-AgentScope client skips that sub-agent
     * @param resultGate applied to a sub-agent's final text before the orchestrator sees it
     * @param onAgent    delegation start/end, or {@code null}
     * @param onTool     the sub-agents' tool calls, or {@code null}
     */
    public record TurnContext(String owner, String sessionId,
            Function<SubAgentDefinition, ChatModelClient> clients, UnaryOperator<String> resultGate,
            Consumer<AgentEvent> onAgent, Consumer<ToolEvent> onTool) {

        public TurnContext {
            Objects.requireNonNull(clients, "clients");
            resultGate = resultGate == null ? UnaryOperator.identity() : resultGate;
        }
    }

    /** A delegate tool as the permission check sees it: approving it approves what is inside. */
    public interface Delegate extends AgentTool {

        /** The tools the sub-agent may use; it runs them without asking. */
        List<AgentTool> innerTools();
    }

    private final SubAgentRegistry registry;
    private final MultiAgentLimits limits;

    public SubAgentDelegation(SubAgentRegistry registry, MultiAgentLimits limits) {
        this.registry = Objects.requireNonNull(registry, "registry");
        this.limits = Objects.requireNonNull(limits, "limits");
    }

    public boolean enabled() {
        return !registry.isEmpty();
    }

    /** {@link #toolsFor(List, TurnContext)} without logging context or event sinks. */
    public List<AgentTool> toolsFor(List<AgentTool> sessionTools,
            Function<SubAgentDefinition, ChatModelClient> clients, UnaryOperator<String> resultGate) {
        return toolsFor(sessionTools, new TurnContext(null, null, clients, resultGate, null, null));
    }

    /**
     * The delegate tools for one orchestrator turn. Call once per turn (the tool
     * snapshot): the concurrency limit and the time budget belong to the turn.
     *
     * @param sessionTools the owner's tools this turn, without delegate tools
     */
    public List<AgentTool> toolsFor(List<AgentTool> sessionTools, TurnContext context) {
        if (registry.isEmpty()) {
            return List.of();
        }
        Turn turn = new Turn(limits, TurnTimings.current(), context);
        List<AgentTool> tools = new ArrayList<>();
        for (SubAgentRegistry.Offered offered : registry.offeredFor(sessionTools)) {
            ChatModelClient client = context.clients().apply(offered.definition());
            if (!(client instanceof AgentScopeChatClient agentScope)) {
                log.debug("sub-agent {} not offered: no configured model",
                        offered.definition().id());
                continue;
            }
            tools.add(new DelegateTool(offered, agentScope.model(), turn));
        }
        return List.copyOf(tools);
    }

    /** Per-turn shared state: limits, deadline, usage collector, sinks. */
    private static final class Turn {
        final Semaphore slots;
        final long budgetNanos;
        /** Time used up by finished stretches of delegation, and the start of the current one. */
        private long usedNanos;
        private long runningSince;
        private int running;
        final TurnTimings collector;
        final TurnContext context;

        Turn(MultiAgentLimits limits, TurnTimings collector, TurnContext context) {
            this.slots = new Semaphore(limits.maxConcurrent());
            this.budgetNanos = limits.turnBudget().toNanos();
            this.collector = collector;
            this.context = context;
        }

        /** The clock runs only while a sub-agent does, so waiting for the user costs nothing. */
        synchronized long remainingNanos() {
            return budgetNanos - usedNanos - (running > 0 ? System.nanoTime() - runningSince : 0);
        }

        synchronized void started() {
            if (running++ == 0) {
                runningSince = System.nanoTime();
            }
        }

        synchronized void finished() {
            if (--running == 0) {
                usedNanos += System.nanoTime() - runningSince;
            }
        }
    }

    /** One delegation: ids, the cancel handle, and whether the client went away. */
    private static final class Run {
        final String runId = UUID.randomUUID().toString().substring(0, 8);
        volatile CompletableFuture<?> future;
        volatile boolean clientGone;

        void cancel() {
            clientGone = true;
            CompletableFuture<?> f = future;
            if (f != null) {
                f.cancel(true);
            }
        }
    }

    private static final class DelegateTool implements Delegate {

        private final SubAgentDefinition definition;
        private final List<AgentTool> tools;
        private final Model model;
        private final Turn turn;

        DelegateTool(SubAgentRegistry.Offered offered, Model model, Turn turn) {
            this.definition = offered.definition();
            this.tools = offered.tools();
            this.model = model;
            this.turn = turn;
        }

        @Override
        public String name() {
            return TOOL_PREFIX + definition.id();
        }

        @Override
        public String description() {
            return definition.description()
                    + ". Runs as a separate agent that cannot see this conversation; pass a complete,"
                    + " self-contained task and relay its result to the user.";
        }

        @Override
        public String parametersJson() {
            return PARAMETERS;
        }

        @Override
        public List<AgentTool> innerTools() {
            return tools;
        }

        @Override
        public String execute(String argumentsJson) {
            String task = task(argumentsJson);
            if (task == null) {
                return "error: '" + name() + "' needs a non-empty \"task\" string";
            }
            if (turn.remainingNanos() <= 0) {
                return "error: the time budget for sub-agents in this turn is used up; finish without delegating";
            }
            if (!turn.slots.tryAcquire()) {
                return "error: too many sub-agents running at once; wait for one to finish";
            }
            turn.started();
            Run run = new Run();
            long started = System.nanoTime();
            log.info("sub-agent start: sessionId={} owner={} agentId={} runId={} taskChars={}",
                    turn.context.sessionId(), turn.context.owner(), definition.id(), run.runId, task.length());
            log.debug("sub-agent task: agentId={} runId={} task={}", definition.id(), run.runId, task);
            emit(run, AgentEvent.start(run.runId, definition.id(), preview(task)));
            String result = null;
            try {
                result = run(task, run);
                return result;
            } finally {
                turn.finished();
                turn.slots.release();
                boolean failed = result == null || result.startsWith("error:");
                log.info("sub-agent end: sessionId={} owner={} agentId={} runId={} outcome={} ms={} resultChars={}",
                        turn.context.sessionId(), turn.context.owner(), definition.id(), run.runId,
                        failed ? "error" : "ok", (System.nanoTime() - started) / 1_000_000,
                        result == null ? 0 : result.length());
                log.debug("sub-agent result: agentId={} runId={} result={}", definition.id(), run.runId, result);
                emit(run, AgentEvent.end(run.runId, definition.id(), preview(task),
                        failed ? null : preview(result),
                        failed ? (result == null ? "failed" : result) : null));
            }
        }

        private String run(String task, Run run) {
            SubAgentTool subAgent = new SubAgentTool(() -> newAgent(run),
                    SubAgentConfig.builder().toolName(name()).forwardEvents(false).build());
            CompletableFuture<ToolResultBlock> future = subAgent
                    .callAsync(ToolCallParam.builder().input(Map.of("message", task)).build())
                    .toFuture();
            run.future = future;
            if (run.clientGone) {
                future.cancel(true);
            }
            try {
                ToolResultBlock block = future.get(Math.max(1, turn.remainingNanos()), TimeUnit.NANOSECONDS);
                return finish(block);
            } catch (TimeoutException ex) {
                future.cancel(true);
                return "error: sub-agent '" + definition.id() + "' ran out of the turn's time budget";
            } catch (InterruptedException ex) {
                future.cancel(true);
                Thread.currentThread().interrupt();
                return "error: sub-agent '" + definition.id() + "' was cancelled";
            } catch (java.util.concurrent.CancellationException ex) {
                return "error: sub-agent '" + definition.id() + "' was cancelled (client disconnected)";
            } catch (ExecutionException ex) {
                Throwable cause = ex.getCause() == null ? ex : ex.getCause();
                log.warn("sub-agent {} failed (runId={})", definition.id(), run.runId, cause);
                return "error: sub-agent '" + definition.id() + "' failed: " + reason(cause);
            }
        }

        private ReActAgent newAgent(Run run) {
            // One call at a time, like the orchestrator's ToolLoop: the calls of a round
            // share the user's workspace, and AgentScope runs them in parallel by default.
            Toolkit toolkit = new Toolkit(ToolkitConfig.builder().parallel(false).build());
            AgentToolBridge.Observer observer = event -> {
                if (event.phase() == ToolEvent.Phase.END) {
                    log.debug("sub-agent tool call: agentId={} runId={} name={} error={} arguments={} result={}",
                            definition.id(), run.runId, event.name(), event.error(), event.argumentsJson(),
                            event.result());
                }
                emitTool(run, event.fromAgent(definition.id(), run.runId));
            };
            for (AgentTool tool : tools) {
                toolkit.registerAgentTool(new AgentToolBridge(tool, observer));
            }
            return ReActAgent.builder()
                    .name(definition.id())
                    .description(definition.description())
                    .sysPrompt(definition.systemPrompt())
                    .model(new UsageRecordingModel(model, turn.collector, definition.id(), run.runId))
                    .toolkit(toolkit)
                    .maxIters(definition.maxRounds())
                    .modelExecutionConfig(AgentScopeChatClient.NO_RETRY_NO_CAP)
                    .build();
        }

        /** Event delivery failing means the client is gone: stop the delegation. */
        private void emit(Run run, AgentEvent event) {
            Consumer<AgentEvent> sink = turn.context.onAgent();
            if (sink == null || run.clientGone) {
                return;
            }
            try {
                sink.accept(event);
            } catch (RuntimeException ex) {
                log.debug("sub-agent event not delivered, cancelling runId={}: {}", run.runId, ex.toString());
                run.cancel();
            }
        }

        private void emitTool(Run run, ToolEvent event) {
            Consumer<ToolEvent> sink = turn.context.onTool();
            if (sink == null || run.clientGone) {
                return;
            }
            try {
                sink.accept(event);
            } catch (RuntimeException ex) {
                log.debug("sub-agent tool event not delivered, cancelling runId={}: {}", run.runId, ex.toString());
                run.cancel();
            }
        }

        private String finish(ToolResultBlock block) {
            String text = text(block);
            if (block.getState() == ToolResultState.ERROR) {
                return "error: sub-agent '" + definition.id() + "' failed: " + text;
            }
            text = SESSION_PREFIX.matcher(text).replaceFirst("").strip();
            if (text.isEmpty() || text.equals("(No response)")) {
                return "error: sub-agent '" + definition.id() + "' returned no result";
            }
            return truncate(turn.context.resultGate().apply(text));
        }

        private static String text(ToolResultBlock block) {
            StringBuilder out = new StringBuilder();
            if (block.getOutput() != null) {
                for (ContentBlock content : block.getOutput()) {
                    if (content instanceof TextBlock t && t.getText() != null) {
                        out.append(t.getText());
                    }
                }
            }
            return out.toString();
        }

        private static String reason(Throwable ex) {
            return ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
        }
    }

    static String truncate(String text) {
        if (text.length() <= RESULT_LIMIT) {
            return text;
        }
        return text.substring(0, RESULT_LIMIT) + "\n[truncated: " + (text.length() - RESULT_LIMIT) + " more chars]";
    }

    static String preview(String text) {
        if (text == null || text.length() <= EVENT_PREVIEW_LIMIT) {
            return text;
        }
        return text.substring(0, EVENT_PREVIEW_LIMIT) + "…";
    }

    private static String task(String argumentsJson) {
        try {
            JsonElement parsed = JsonParser.parseString(argumentsJson == null ? "" : argumentsJson);
            if (!parsed.isJsonObject()) {
                return null;
            }
            JsonObject args = parsed.getAsJsonObject();
            JsonElement task = args.get("task");
            if (task == null || !task.isJsonPrimitive() || !task.getAsJsonPrimitive().isString()) {
                return null;
            }
            String value = task.getAsString().strip();
            return value.isEmpty() ? null : value;
        } catch (RuntimeException ex) {
            return null;
        }
    }
}
