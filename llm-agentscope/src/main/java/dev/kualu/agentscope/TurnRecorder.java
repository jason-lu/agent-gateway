package dev.kualu.agentscope;

import dev.kualu.llm.AssistantTurn;
import dev.kualu.llm.ChatMessage;
import dev.kualu.llm.LlmException;
import dev.kualu.llm.ToolCall;
import dev.kualu.llm.ToolEvent;
import dev.kualu.llm.memory.ConversationMemory;
import dev.kualu.llm.metrics.TurnTimings;
import dev.kualu.llm.tools.ToolLoop;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * What happened in one turn, and the only way out to the caller's callbacks.
 *
 * <p>The agent works on Reactor and tool threads while the turn thread waits, so the methods
 * are synchronized, callbacks included.
 *
 * <p>The first failure ends the turn. It has to be kept here because the agent turns
 * exceptions from tools and from the wrap-up call into text.
 */
final class TurnRecorder {

    /** One model reply and the results of its calls, by call id: they may arrive out of order. */
    private record Round(ChatMessage assistant, List<ToolCall> calls, Map<String, String> results) {
    }

    private final Consumer<String> onDelta;
    private final Consumer<ToolEvent> onTool;
    private final boolean streamed;
    private final TurnTimings timings;

    TurnTimings timings() { return timings; }

    private final List<Round> rounds = new ArrayList<>();
    private final Set<String> callIds = new HashSet<>();
    private final StringBuilder reply = new StringBuilder();
    /** Text of the round being streamed; only kept if the round never completes. */
    private final StringBuilder partial = new StringBuilder();
    private boolean answered;
    private Throwable failure;
    private volatile boolean closed;

    /**
     * @param onDelta  may be {@code null}
     * @param onTool   may be {@code null}
     * @param streamed whether the caller asked for a streamed turn
     * @param timings  the turn's collector, which other threads can't look up; may be {@code null}
     */
    TurnRecorder(Consumer<String> onDelta, Consumer<ToolEvent> onTool, boolean streamed, TurnTimings timings) {
        this.onDelta = onDelta;
        this.onTool = onTool;
        this.streamed = streamed;
        this.timings = timings;
    }

    // ---- model rounds

    /**
     * Opens a model round. {@code resultOf} finds a call's result in the agent's context; it
     * supplies the results of calls the agent rejected without running our tool (unknown tool,
     * invalid arguments), which are reported here.
     *
     * @throws CancellationException if the turn is over
     */
    synchronized void startRound(Function<String, String> resultOf) {
        checkOpen();
        if (!rounds.isEmpty()) {
            Round last = rounds.getLast();
            for (ToolCall call : last.calls()) {
                String result = last.results().containsKey(call.id()) ? null : resultOf.apply(call.id());
                if (result != null) {
                    emit(ToolEvent.start(call));
                    finishCall(call, result, true, 0);
                    checkOpen();
                }
            }
        }
    }

    /** @throws CancellationException if the turn is over, or this delta's callback ended it */
    synchronized void delta(String text) {
        checkOpen();
        if (streamed) {
            partial.append(text);
            if (timings != null) {
                timings.markFirstDelta();
            }
        }
        if (onDelta != null) {
            guarded(() -> onDelta.accept(text));
            checkOpen();
        }
    }

    /**
     * The id to use for a call. Some providers restart their ids every round; the agent would
     * then take the new call for an answered one and never run it.
     */
    synchronized String uniqueCallId(String id) {
        String unique = id;
        for (int n = 2; !callIds.add(unique); n++) {
            unique = id + "_" + n;
        }
        return unique;
    }

    synchronized void finishRound(AssistantTurn turn, long ms) {
        checkOpen();
        partial.setLength(0);
        reply.append(turn.content());
        if (timings != null) {
            timings.addLlmRound(ms);
            timings.addTokenUsage(turn.usage());
        }
        answered = !turn.hasToolCalls() && !turn.content().isBlank();
        if (turn.hasToolCalls()) {
            rounds.add(new Round(ChatMessage.assistantToolCalls(turn.content(), turn.toolCalls(), turn.usage()),
                    turn.toolCalls(), new HashMap<>()));
        } else if (answered) {
            rounds.add(new Round(ChatMessage.assistant(turn.content(), turn.usage()), List.of(), Map.of()));
        }
        // A blank reply is dropped: the agent asks again, and a blank message can't be sent later.
    }

    // ---- tool calls

    /** Reports the start of a call. {@code false} means the turn is over and the tool must not run. */
    synchronized boolean startCall(ToolCall call) {
        if (!isOver()) {
            emit(ToolEvent.start(call));
        }
        return !isOver();
    }

    /** The result is stored before the event goes out, so it survives a client that is gone. */
    synchronized void finishCall(ToolCall call, String result, boolean error, long ms) {
        if (closed) {
            return;
        }
        rounds.getLast().results().put(call.id(), result);
        if (timings != null) {
            timings.addTool(call.name(), ms);
        }
        if (failure == null) {
            emit(ToolEvent.end(call, result, error));
        }
    }

    private void emit(ToolEvent event) {
        if (onTool != null) {
            guarded(() -> onTool.accept(event));
        }
    }

    // ---- end of the turn

    /** Ends the turn. Only the first failure counts: later ones are its consequences. */
    synchronized void fail(Throwable cause) {
        if (failure == null) {
            failure = cause;
        }
    }

    /** Lets nothing new happen, without waiting for a callback that is still running. */
    void stop() {
        closed = true;
    }

    /** Lets nothing new happen, and waits for a callback that is still running. */
    synchronized void close() {
        closed = true;
    }

    /** Same contract as {@link ToolLoop}: keeps what happened; a turn that produced nothing changes nothing. */
    synchronized void commitTo(ConversationMemory memory, ChatMessage userTurn) {
        List<ChatMessage> turns = new ArrayList<>();
        for (Round round : rounds) {
            turns.add(round.assistant());
            for (ToolCall call : round.calls()) {
                turns.add(ChatMessage.tool(
                        round.results().getOrDefault(call.id(), ToolLoop.CANCELLED_RESULT), call.id()));
            }
        }
        if (!partial.toString().isBlank()) {
            turns.add(ChatMessage.assistant(partial.toString()));
        }
        if (turns.isEmpty()) {
            return;
        }
        List<ChatMessage> next = new ArrayList<>(memory.messages());
        next.add(userTurn);
        next.addAll(turns);
        memory.replaceAll(next);
    }

    /** Everything the model said, or the failure that ended the turn, unchanged. */
    synchronized String replyOrThrow() {
        if (failure instanceof Error error) {
            throw error;
        }
        if (failure != null) {
            throw (RuntimeException) failure;
        }
        if (!answered) {
            throw new LlmException("LLM response had no content");
        }
        return reply.toString();
    }

    private void guarded(Runnable callback) {
        try {
            callback.run();
        } catch (RuntimeException | Error ex) {
            fail(ex);
        }
    }

    /** Whether something ended the turn already, so nothing more should happen in it. */
    synchronized boolean isOver() {
        return closed || failure != null;
    }

    private void checkOpen() {
        if (isOver()) {
            throw new CancellationException("the turn is over");
        }
    }
}
