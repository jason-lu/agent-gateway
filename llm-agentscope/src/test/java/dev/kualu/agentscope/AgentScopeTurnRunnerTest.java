package dev.kualu.agentscope;

import dev.kualu.llm.AgentTool;
import dev.kualu.llm.ChatMessage;
import dev.kualu.llm.LlmException;
import dev.kualu.llm.ToolEvent;
import dev.kualu.llm.client.LlmConfig;
import dev.kualu.llm.memory.ConversationMemory;
import dev.kualu.llm.metrics.TurnTimings;
import dev.kualu.llm.tools.ToolPermissions;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static dev.kualu.agentscope.ScriptedUpstream.call;
import static dev.kualu.agentscope.ScriptedUpstream.text;
import static dev.kualu.agentscope.ScriptedUpstream.thinking;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Where the ReActAgent runner deliberately differs from ToolLoop, or has its own risks (spec S2.3, S2.8). */
class AgentScopeTurnRunnerTest {

    private ScriptedUpstream upstream;
    private final ConversationMemory memory = new ConversationMemory();
    private final List<ToolEvent> events = new CopyOnWriteArrayList<>();
    private final FakeTool search = new FakeTool("search", args -> "found it");

    @BeforeEach
    void setUp() throws IOException {
        upstream = new ScriptedUpstream();
    }

    @AfterEach
    void tearDown() {
        TurnTimings.clear();
        upstream.close();
    }

    private AgentScopeTurnRunner runner(int maxRounds, AgentTool... tools) {
        return new AgentScopeTurnRunner(new AgentScopeChatClient(
                new LlmConfig(upstream.baseUrl(), "test-key", "test-model", Duration.ofSeconds(10))),
                () -> List.of(tools), List::of, ToolPermissions.ALLOW_ALL, maxRounds);
    }

    private List<String> stored() {
        return memory.messages().stream().map(m -> m.role() + ":" + m.content()).toList();
    }

    // ---------------------------------------------------------------- round limit (D3, S2.4)

    @Test
    void roundLimitEndsWithAWrapUpAnswer() {
        upstream.reply(call(0, "c1", "search", "{}"));
        // The wrap-up offers no tools, so a call in it is dropped.
        upstream.reply(text("so far: found it"), call(0, "c2", "search", "{}"));
        List<String> deltas = new ArrayList<>();

        assertEquals("so far: found it", runner(1, search).run(memory, "hi", null, deltas::add, events::add));

        assertEquals(List.of("so far: found it"), deltas);
        assertFalse(upstream.request(1).has("tools"));
        assertEquals(List.of("user:hi", "assistant:", "tool:found it", "assistant:so far: found it"), stored());
    }

    @Test
    void failuresInTheWrapUpReachTheCaller() {
        upstream.reply(call(0, "c1", "search", "{}"));
        upstream.reply(text("bad"));
        IllegalStateException blocked = new IllegalStateException("blocked");
        assertSame(blocked, assertThrows(IllegalStateException.class,
                () -> runner(1, search).run(memory, "hi", null, d -> {
                    throw blocked;
                }, null)));
        assertEquals("assistant:bad", stored().getLast());

        memory.clear();
        upstream.reply(call(0, "c1", "search", "{}"));   // then the empty script answers 500
        LlmException ex = assertThrows(LlmException.class,
                () -> runner(1, search).run(memory, "hi", null, null, null));
        assertEquals(500, ex.statusCode());
        assertEquals(List.of("user:hi", "assistant:", "tool:found it"), stored());
    }

    // ---------------------------------------------------------------- blank answers (D4)

    @Test
    void blankAnswerIsAskedAgainAndNotStored() {
        upstream.reply(thinking("hmm"), text("\n"));
        upstream.reply(text("hello"));

        assertEquals("\nhello", runner(30).run(memory, "hi", null, d -> { }, null));

        assertEquals(List.of("user:hi", "assistant:hello"), stored());
        for (var message : upstream.messages(1)) {
            assertFalse(message.getAsJsonObject().get("content").getAsString().isBlank());
        }
    }

    @Test
    void answerWithNothingInItIsAnError() {
        upstream.reply(call(0, "c1", "search", "{}"));
        upstream.reply();

        LlmException ex = assertThrows(LlmException.class,
                () -> runner(30, search).run(memory, "hi", null, null, null));

        assertEquals("LLM response had no content", ex.getMessage());
        assertEquals(List.of("user:hi", "assistant:", "tool:found it"), stored());
    }

    // ---------------------------------------------------------------- requests

    @Test
    void thinkingTextIsNotSentBack() {
        upstream.reply(thinking("the user wants a search"), call(0, "c1", "search", "{}"));
        upstream.reply(text("done"));

        runner(30, search).run(memory, "hi", null, null, null);

        assertFalse(upstream.request(1).toString().contains("the user wants a search"));
    }

    // ---------------------------------------------------------------- rejected calls (D6)

    @Test
    void rejectedArgumentsAreReportedLikeAnyOtherFailure() {
        FakeTool strict = new FakeTool("strict",
                "{\"type\":\"object\",\"properties\":{\"n\":{\"type\":\"integer\"}},\"required\":[\"n\"]}",
                args -> "ran");
        upstream.reply(call(0, "c1", "strict", "{}"), call(1, "c2", "strict", "{\"n\": 1"),
                call(2, "c3", "strict", "{\"n\":1}"));
        upstream.reply(text("done"));

        assertEquals("done", runner(30, strict).run(memory, "hi", null, null, events::add));

        assertEquals(List.of("{\"n\":1}"), strict.calls);
        assertEquals(List.of("c3 START false", "c3 END false", "c1 START false", "c1 END true",
                "c2 START false", "c2 END true"),
                events.stream().map(e -> e.callId() + " " + e.phase() + " " + e.error()).toList());
        // Stored in call order, each with the result the model saw.
        List<ChatMessage> results = memory.messages().subList(2, 5);
        assertEquals(List.of("c1", "c2", "c3"), results.stream().map(ChatMessage::toolCallId).toList());
        results.forEach(r -> assertEquals(r.content(), upstream.toolResult(1, r.toolCallId())));
        assertEquals("ran", results.getLast().content());
    }

    // ---------------------------------------------------------------- threads (S2.8)

    @Test
    void unstreamedTurnHasNoFirstDeltaTimeAndKeepsNoPartialText() {
        TurnTimings timings = TurnTimings.begin();
        upstream.reply(text("hello"));
        assertEquals("hello", runner(30).run(memory, "hi", null));
        assertEquals(-1, timings.llmTtftMs());
        assertEquals(1, timings.llmRounds());

        memory.clear();
        upstream.replyThenCut(text("hel"));
        assertThrows(LlmException.class, () -> runner(30).run(memory, "hi", null));
        assertTrue(memory.messages().isEmpty());
    }

    @Test
    void anErrorInAToolDoesNotHangTheTurn() {
        FakeTool broken = new FakeTool("broken", args -> {
            throw new NoClassDefFoundError("missing/Library");
        });
        upstream.reply(call(0, "c1", "broken", "{}"));
        upstream.reply(text("sorry"));

        assertEquals("sorry", runner(30, broken).run(memory, "hi", null, null, null));
        assertEquals("error: tool 'broken' failed: missing/Library", upstream.toolResult(1, "c1"));
    }

    @Test
    void interruptedTurnStopsTheToolAndReportsNothingLater() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch finished = new CountDownLatch(1);
        AtomicBoolean interrupted = new AtomicBoolean();
        AtomicBoolean virtual = new AtomicBoolean();
        FakeTool slow = new FakeTool("slow", args -> {
            virtual.set(Thread.currentThread().isVirtual());
            started.countDown();
            try {
                Thread.sleep(10_000);
            } catch (InterruptedException ex) {
                interrupted.set(true);
            }
            finished.countDown();
            return "late";
        });
        upstream.reply(call(0, "c1", "slow", "{}"));
        Thread turn = new Thread(() -> assertThrows(LlmException.class,
                () -> runner(30, slow).run(memory, "hi", null, null, events::add)));
        turn.start();
        assertTrue(started.await(5, TimeUnit.SECONDS));
        turn.interrupt();
        turn.join(5000);

        assertFalse(turn.isAlive());
        assertTrue(finished.await(5, TimeUnit.SECONDS));
        Thread.sleep(200);
        assertTrue(interrupted.get());
        assertTrue(virtual.get(), "tools stay off Reactor's shared pool");
        assertEquals(List.of(ToolEvent.Phase.START), events.stream().map(ToolEvent::phase).toList());
        assertEquals(List.of("user:hi", "assistant:", "tool:error: tool call was cancelled"), stored());
    }

    // ---------------------------------------------------------------- the switch

    @Test
    void switchParsesItsTwoValues() {
        assertSame(TurnLoop.TOOL_LOOP, TurnLoop.of("tool-loop"));
        assertSame(TurnLoop.REACT_AGENT, TurnLoop.of(" React-Agent "));
        assertThrows(IllegalArgumentException.class, () -> TurnLoop.of("reactagent"));
    }
}
