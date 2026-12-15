package dev.kualu.agentscope;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.kualu.llm.AgentTool;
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
import java.util.function.Function;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;

/**
 * Delegation from the orchestrator's {@code ToolLoop} to configured sub-agents
 * (spec agentscope-migration S2.11, P4.2).
 *
 * <p>Each offered sub-agent becomes one orchestrator tool, {@code delegate_<id>},
 * taking a self-contained {@code task}. A call runs a fresh AgentScope
 * {@link ReActAgent} through AgentScope's {@link SubAgentTool}: the sub-agent's own
 * system prompt, the tools left after the permission intersection, its round cap,
 * and no state store, so it sees neither the session memory nor earlier delegations.
 * Only its final text returns, passed through the moderation gate and truncated.
 *
 * <p>Limits per orchestrator turn: at most {@code maxConcurrent} delegations at once
 * and one wall-clock budget shared by all of them. Sub-agents are never offered
 * delegate tools, so nesting stops at depth 1, within {@code maxDepth}. A delegation
 * ends early when the orchestrator thread is interrupted or the budget runs out:
 * the subscription is cancelled, which interrupts the agent and aborts its upstream
 * call. Failures come back as {@code error: ...} text, like any tool (spec B5).
 *
 * <p>Delegation needs the AgentScope runtime: under {@code legacy} no delegate
 * tools are offered.
 */
public final class SubAgentDelegation {

    /** Cap on the result text handed back to the orchestrator. */
    public static final int RESULT_LIMIT = 8000;
    static final String TOOL_PREFIX = "delegate_";

    private static final Logger log = LoggerFactory.getLogger(SubAgentDelegation.class);
    /** {@link SubAgentTool} prefixes its result with a session id we never continue. */
    private static final Pattern SESSION_PREFIX = Pattern.compile("\\Asession_id: [^\\n]*\\n\\n");
    private static final String PARAMETERS = """
            {"type":"object","properties":{"task":{"type":"string",\
            "description":"The complete task. The agent cannot see this conversation, so include every file name, requirement and detail it needs."}},\
            "required":["task"]}""";

    private final SubAgentRegistry registry;
    private final MultiAgentLimits limits;

    public SubAgentDelegation(SubAgentRegistry registry, MultiAgentLimits limits) {
        this.registry = Objects.requireNonNull(registry, "registry");
        this.limits = Objects.requireNonNull(limits, "limits");
    }

    public boolean enabled() {
        return !registry.isEmpty();
    }

    /**
     * The delegate tools for one orchestrator turn. Call once per turn (the tool
     * snapshot): the concurrency limit and the time budget start here.
     *
     * @param sessionTools the owner's tools this turn, without delegate tools
     * @param clients      the chat client for a sub-agent (blank provider/model resolve
     *                     to the session's); {@code null} skips that sub-agent
     * @param resultGate   applied to a sub-agent's final text before the orchestrator
     *                     sees it (output moderation)
     */
    public List<AgentTool> toolsFor(List<AgentTool> sessionTools,
            Function<SubAgentDefinition, ChatModelClient> clients, UnaryOperator<String> resultGate) {
        if (registry.isEmpty()) {
            return List.of();
        }
        Turn turn = new Turn(limits, TurnTimings.current());
        List<AgentTool> tools = new ArrayList<>();
        for (SubAgentRegistry.Offered offered : registry.offeredFor(sessionTools)) {
            ChatModelClient client = clients.apply(offered.definition());
            if (!(client instanceof AgentScopeChatClient agentScope)) {
                log.debug("sub-agent {} not offered: needs the agentscope runtime and a configured model",
                        offered.definition().id());
                continue;
            }
            tools.add(new DelegateTool(offered, agentScope.model(), turn, resultGate));
        }
        return List.copyOf(tools);
    }

    /** Per-turn shared limits: concurrent delegations and the wall-clock deadline. */
    private static final class Turn {
        final Semaphore slots;
        final long deadlineNanos;
        final TurnTimings collector;

        Turn(MultiAgentLimits limits, TurnTimings collector) {
            this.slots = new Semaphore(limits.maxConcurrent());
            this.deadlineNanos = System.nanoTime() + limits.turnBudget().toNanos();
            this.collector = collector;
        }

        long remainingNanos() {
            return deadlineNanos - System.nanoTime();
        }
    }

    private static final class DelegateTool implements AgentTool {

        private final SubAgentDefinition definition;
        private final List<AgentTool> tools;
        private final Model model;
        private final Turn turn;
        private final UnaryOperator<String> resultGate;

        DelegateTool(SubAgentRegistry.Offered offered, Model model, Turn turn, UnaryOperator<String> resultGate) {
            this.definition = offered.definition();
            this.tools = offered.tools();
            this.model = new UsageRecordingModel(model, turn.collector);
            this.turn = turn;
            this.resultGate = resultGate == null ? UnaryOperator.identity() : resultGate;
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
            String runId = UUID.randomUUID().toString().substring(0, 8);
            long started = System.nanoTime();
            log.info("sub-agent start: agentId={} runId={} taskChars={}", definition.id(), runId, task.length());
            String outcome = "error";
            try {
                String result = run(task);
                outcome = result.startsWith("error:") ? "error" : "ok";
                return result;
            } finally {
                turn.slots.release();
                log.info("sub-agent end: agentId={} runId={} outcome={} ms={}", definition.id(), runId, outcome,
                        (System.nanoTime() - started) / 1_000_000);
            }
        }

        private String run(String task) {
            SubAgentTool subAgent = new SubAgentTool(this::newAgent,
                    SubAgentConfig.builder().toolName(name()).forwardEvents(false).build());
            CompletableFuture<ToolResultBlock> future = subAgent
                    .callAsync(ToolCallParam.builder().input(Map.of("message", task)).build())
                    .toFuture();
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
            } catch (ExecutionException ex) {
                Throwable cause = ex.getCause() == null ? ex : ex.getCause();
                log.warn("sub-agent {} failed", definition.id(), cause);
                return "error: sub-agent '" + definition.id() + "' failed: " + reason(cause);
            }
        }

        private ReActAgent newAgent() {
            Toolkit toolkit = new Toolkit();
            for (AgentTool tool : tools) {
                toolkit.registerAgentTool(new AgentToolBridge(tool));
            }
            return ReActAgent.builder()
                    .name(definition.id())
                    .description(definition.description())
                    .sysPrompt(definition.systemPrompt())
                    .model(model)
                    .toolkit(toolkit)
                    .maxIters(definition.maxRounds())
                    .modelExecutionConfig(AgentScopeChatClient.NO_RETRY_NO_CAP)
                    .build();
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
            return truncate(resultGate.apply(text));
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
