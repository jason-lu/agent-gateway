package dev.kualu.agentscope;

import dev.kualu.llm.AgentTool;
import dev.kualu.llm.ChatMessage;
import dev.kualu.llm.LlmException;
import dev.kualu.llm.ToolEvent;
import dev.kualu.llm.ToolSpec;
import dev.kualu.llm.memory.ConversationMemory;
import dev.kualu.llm.metrics.TurnTimings;
import dev.kualu.llm.tools.ToolLoop;
import dev.kualu.llm.tools.ToolPermissions;
import dev.kualu.llm.tools.TurnRunner;
import io.agentscope.core.ReActAgent;
import io.agentscope.core.event.ConfirmResult;
import io.agentscope.core.message.GenerateReason;
import io.agentscope.core.message.MessageMetadataKeys;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.ToolCallState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.core.tool.ToolkitConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Runs a chat turn on AgentScope's {@link ReActAgent} (spec react-agent-turn-loop).
 *
 * <p>Each turn gets a fresh agent whose context holds only that turn's messages. The policy,
 * preamble and history are prepended by {@link TurnModel}, so {@link ConversationMemory} stays
 * the only source of history. {@link TurnRecorder} collects what happened, and the turn is
 * committed once at the end, under the same memory contract as {@link ToolLoop}.
 *
 * <p>When calls need the user's consent, the agent stops before running any call of that round.
 * The turn thread then asks through {@link ToolPermissions} and calls the agent again with the
 * answers.
 *
 * <p>Differences from {@code ToolLoop} (spec S2.3): the round limit ends with a wrap-up answer
 * instead of an error, a blank answer is asked again, and tool arguments are checked against
 * their schema before the tool runs.
 */
public final class AgentScopeTurnRunner implements TurnRunner {

    private static final Logger log = LoggerFactory.getLogger(AgentScopeTurnRunner.class);

    /**
     * Tools block, so they get threads of their own: on Reactor's shared pool, many
     * delegations at once would hold the threads their sub-agents' model streams need.
     */
    private static final ExecutorService TOOL_THREADS =
            Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("turn-tool-", 0).factory());

    private final AgentScopeChatClient client;
    private final Supplier<List<AgentTool>> tools;
    private final Supplier<List<ChatMessage>> requestPreamble;
    private final ToolPermissions permissions;
    private final int maxRounds;

    /**
     * @param tools           supplies the tool list; evaluated once per {@code run}
     * @param requestPreamble request-only system messages placed after the tool policy and
     *                        before the conversation; evaluated once per {@code run}
     * @param permissions     asked before tool calls run
     */
    public AgentScopeTurnRunner(AgentScopeChatClient client, Supplier<List<AgentTool>> tools,
            Supplier<List<ChatMessage>> requestPreamble, ToolPermissions permissions) {
        this(client, tools, requestPreamble, permissions, ToolLoop.DEFAULT_MAX_ROUNDS);
    }

    /** @param maxRounds model calls before the wrap-up answer; each answered prompt starts a new count */
    AgentScopeTurnRunner(AgentScopeChatClient client, Supplier<List<AgentTool>> tools,
            Supplier<List<ChatMessage>> requestPreamble, ToolPermissions permissions, int maxRounds) {
        this.client = Objects.requireNonNull(client, "client");
        this.tools = Objects.requireNonNull(tools, "tools");
        this.requestPreamble = Objects.requireNonNull(requestPreamble, "requestPreamble");
        this.permissions = Objects.requireNonNull(permissions, "permissions");
        this.maxRounds = maxRounds;
    }

    /** The upstream call streams anyway, so the idle timeout bounds silence, not the whole answer. */
    @Override
    public String run(ConversationMemory memory, String userContent, List<String> images) {
        return runTurn(memory, ChatMessage.user(userContent, images), new TurnRecorder(
                null, null, false, TurnTimings.current()));
    }

    @Override
    public String run(ConversationMemory memory, String userContent, List<String> images, Consumer<String> onDelta,
            Consumer<ToolEvent> onTool) {
        return runTurn(memory, ChatMessage.user(userContent, images), new TurnRecorder(
                onDelta, onTool, true, TurnTimings.current()));
    }

    private String runTurn(ConversationMemory memory, ChatMessage userTurn, TurnRecorder recorder) {
        Objects.requireNonNull(memory, "memory");
        Map<String, AgentTool> toolSet = snapshot();
        List<ToolSchema> schemas =
                AgentScopeChatClient.toSchemas(toolSet.values().stream().map(ToolSpec::of).toList());
        List<Msg> request = client.toMsgs(request(memory, userTurn, !toolSet.isEmpty()));
        List<Msg> prefix = List.copyOf(request.subList(0, request.size() - 1));

        Toolkit toolkit = new Toolkit(ToolkitConfig.builder().executorService(TOOL_THREADS).build());
        for (ToolSchema schema : schemas) {
            toolkit.registerAgentTool(new TurnTool(toolSet.get(schema.getName()), schema, recorder, permissions));
        }
        ReActAgent agent = ReActAgent.builder()
                .name("assistant")
                .model(new TurnModel(client.model(), prefix, schemas, recorder))
                .toolkit(toolkit)
                .maxIters(maxRounds)
                .modelExecutionConfig(AgentScopeChatClient.NO_RETRY_NO_CAP)
                .toolExecutionConfig(AgentScopeChatClient.NO_RETRY_NO_CAP)
                .build();

        Msg input = request.getLast();
        while (input != null) {
            Msg reply = await(agent, input, recorder);
            input = reply != null && reply.getGenerateReason() == GenerateReason.PERMISSION_ASKING
                    ? askUser(reply, recorder) : null;
        }
        recorder.close();
        recorder.commitTo(memory, userTurn);
        return recorder.replyOrThrow();
    }

    /**
     * Gets the user's answers for the calls the agent stopped at.
     *
     * @return the message that lets the agent go on, or {@code null} if the turn is over
     */
    private Msg askUser(Msg stopped, TurnRecorder recorder) {
        if (recorder.isOver()) {
            return null;
        }
        long started = System.nanoTime();
        try {
            List<ToolUseBlock> asking = stopped.getContentBlocks(ToolUseBlock.class).stream()
                    .filter(use -> use.getState() == ToolCallState.ASKING)
                    .toList();
            List<ToolPermissions.Answer> answers =
                    permissions.ask(asking.stream().map(AgentScopeChatClient::toToolCall).toList());
            if (asking.isEmpty() || answers.size() != asking.size()) {
                throw new IllegalStateException(
                        answers.size() + " permission answers for " + asking.size() + " calls");
            }
            List<ConfirmResult> results = new ArrayList<>();
            for (int i = 0; i < asking.size(); i++) {
                ToolPermissions.Answer answer = answers.get(i);
                results.add(new ConfirmResult(answer.allowed(), asking.get(i), null, answer.reason()));
            }
            return UserMessage.builder().metadata(Map.of(Msg.METADATA_CONFIRM_RESULTS, results)).build();
        } catch (RuntimeException | Error ex) {
            recorder.fail(ex);
            return null;
        } finally {
            TurnTimings.recordPermissionWait((System.nanoTime() - started) / 1_000_000);
        }
    }

    /**
     * Waits for the agent. Every way it can fail ends up in the recorder.
     *
     * @return the agent's reply, or {@code null} if it failed
     */
    private static Msg await(ReActAgent agent, Msg input, TurnRecorder recorder) {
        CompletableFuture<Msg> future = null;
        try {
            future = agent.call(List.of(input)).toFuture();
            Msg reply = future.get();
            if (reply != null && reply.getMetadata() != null
                    && reply.getMetadata().containsKey(MessageMetadataKeys.SUMMARY_FAILED)) {
                // The agent turns a failed wrap-up into reply text; it is not an answer.
                recorder.fail(new LlmException("LLM request failed: " + reply.getTextContent()));
            }
            return reply;
        } catch (InterruptedException ex) {
            // Stopped first, so a tool woken by the cancellation can't report a result any more.
            recorder.stop();
            future.cancel(true);
            recorder.fail(new LlmException("LLM request failed: the turn was interrupted", ex));
            Thread.currentThread().interrupt();
        } catch (ExecutionException ex) {
            recorder.fail(AgentScopeChatClient.translate(ex.getCause()));
        } catch (RuntimeException ex) {
            recorder.fail(AgentScopeChatClient.translate(ex));
        }
        return null;
    }

    /** {@code [tool policy][preamble][conversation][user turn]}, as {@link ToolLoop} sends it. */
    private List<ChatMessage> request(ConversationMemory memory, ChatMessage userTurn, boolean withTools) {
        List<ChatMessage> request = new ArrayList<>();
        if (withTools) {
            request.add(ChatMessage.system(ToolLoop.TOOL_POLICY));
        }
        List<ChatMessage> preamble = requestPreamble.get();
        if (preamble != null) {
            request.addAll(preamble);
        }
        request.addAll(memory.context());
        request.add(userTurn);
        return request;
    }

    /** This turn's tools by name, in order. The first of two tools with one name wins. */
    private Map<String, AgentTool> snapshot() {
        Map<String, AgentTool> byName = new LinkedHashMap<>();
        List<AgentTool> supplied = tools.get();
        if (supplied == null) {
            return byName;
        }
        for (AgentTool tool : supplied) {
            if (tool != null && byName.putIfAbsent(tool.name(), tool) != null) {
                log.warn("duplicate tool name in dynamic tool list: {}; first entry wins", tool.name());
            }
        }
        return byName;
    }
}
