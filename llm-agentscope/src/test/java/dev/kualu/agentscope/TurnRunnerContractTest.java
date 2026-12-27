package dev.kualu.agentscope;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import dev.kualu.llm.AgentTool;
import dev.kualu.llm.ChatMessage;
import dev.kualu.llm.LlmException;
import dev.kualu.llm.TokenUsage;
import dev.kualu.llm.ToolCall;
import dev.kualu.llm.ToolEvent;
import dev.kualu.llm.client.LlmConfig;
import dev.kualu.llm.memory.ConversationMemory;
import dev.kualu.llm.metrics.TurnTimings;
import dev.kualu.llm.tools.ToolPermissions;
import dev.kualu.llm.tools.ToolLoop;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;

import static dev.kualu.agentscope.ScriptedUpstream.call;
import static dev.kualu.agentscope.ScriptedUpstream.text;
import static dev.kualu.agentscope.ScriptedUpstream.usage;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What the chat relies on, whichever loop runs it (spec react-agent-turn-loop R2). The agreed
 * differences (S2.3) are in {@link AgentScopeTurnRunnerTest}.
 */
class TurnRunnerContractTest {

    private ScriptedUpstream upstream;
    private final ConversationMemory memory = new ConversationMemory();
    private final List<String> deltas = new ArrayList<>();
    private final List<String> events = new ArrayList<>();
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

    private static AgentScopeChatClient client(ScriptedUpstream upstream) {
        return new AgentScopeChatClient(
                new LlmConfig(upstream.baseUrl(), "test-key", "test-model", Duration.ofSeconds(10)));
    }

    private String run(TurnLoop loop, AgentTool... tools) {
        return loop.runner(client(upstream), () -> List.of(tools), List::of, ToolPermissions.ALLOW_ALL)
                .run(memory, "hi", List.of(), deltas::add, this::note);
    }

    private void note(ToolEvent event) {
        events.add(event.phase() + " " + event.callId() + " " + event.name()
                + (event.phase() == ToolEvent.Phase.END ? (event.error() ? " failed" : " ok") : ""));
    }

    private List<String> roles() {
        return memory.messages().stream().map(ChatMessage::role).toList();
    }

    /** B15: each stored call is followed by exactly its own results. */
    private void assertEveryCallAnswered() {
        List<ChatMessage> messages = memory.messages();
        for (int i = 0; i < messages.size(); i++) {
            List<ToolCall> calls = messages.get(i).toolCalls();
            for (int c = 0; calls != null && c < calls.size(); c++) {
                assertEquals(calls.get(c).id(), messages.get(i + 1 + c).toolCallId());
            }
        }
    }

    // ---------------------------------------------------------------- a normal turn

    @ParameterizedTest
    @EnumSource(TurnLoop.class)
    void streamsRunsToolsAndCommitsTheWholeTurn(TurnLoop loop) {
        upstream.reply(text("let me "), text("look. "), call(0, "c1", "search", "{\"q\":  \"x\"}"),
                call(1, "c2", "search", "{\"q\":\"y\"}"), usage(100, 10));
        upstream.reply(text("Found."), usage(120, 5));

        assertEquals("let me look. Found.", run(loop, search));

        assertEquals(List.of("let me ", "look. ", "Found."), deltas);
        assertEquals(List.of("START c1 search", "END c1 search ok", "START c2 search", "END c2 search ok"), events);
        assertEquals(List.of("{\"q\":  \"x\"}", "{\"q\":\"y\"}"), search.calls, "arguments arrive verbatim");
        assertEquals(List.of("user", "assistant", "tool", "tool", "assistant"), roles());
        assertEveryCallAnswered();
        ChatMessage first = memory.messages().get(1);
        assertEquals("let me look. ", first.content());
        assertEquals("{\"q\":  \"x\"}", first.toolCalls().getFirst().arguments());
        assertEquals(new TokenUsage(100, 10, 110, 0, 0), first.usage());
        assertEquals("found it", memory.messages().get(2).content());
        assertEquals(new TokenUsage(120, 5, 125, 0, 0), memory.messages().getLast().usage());
    }

    @ParameterizedTest
    @EnumSource(TurnLoop.class)
    void recordsTimingsOfTheTurnThatStartedIt(TurnLoop loop) {
        upstream.reply(call(0, "c1", "search", "{}"), usage(100, 10));
        upstream.reply(text("done"), usage(120, 5));
        TurnTimings timings = TurnTimings.begin();

        run(loop, search);

        assertEquals(2, timings.llmRounds());
        assertTrue(timings.llmTtftMs() >= 0);
        assertEquals(new TokenUsage(220, 15, 235, 0, 0), timings.tokenUsage());
        assertEquals(120, timings.lastPromptTokens());
        assertEquals(1, timings.toolBreakdown().get("search")[0]);
    }

    @ParameterizedTest
    @EnumSource(TurnLoop.class)
    void worksWithoutCallbacks(TurnLoop loop) {
        upstream.reply(call(0, "c1", "search", "{}"));
        upstream.reply(text("done"));

        assertEquals("done", loop.runner(client(upstream), () -> List.of(search), List::of, ToolPermissions.ALLOW_ALL)
                .run(memory, "hi", null, null, null));
        assertEquals(List.of("user", "assistant", "tool", "assistant"), roles());
    }

    @ParameterizedTest
    @EnumSource(TurnLoop.class)
    void sendsAndStoresImages(TurnLoop loop) {
        String image = "data:image/png;base64,AAAA";
        upstream.reply(text("a cat"));

        loop.runner(client(upstream), List::of, List::of, ToolPermissions.ALLOW_ALL).run(memory, "what is this", List.of(image), null, null);

        assertTrue(upstream.request(0).toString().contains(image));
        assertEquals(List.of(image), memory.messages().getFirst().images());
    }

    /** Policy, preamble, history, tool list and order: byte for byte what ToolLoop sends. */
    @Test
    void bothLoopsSendTheSameRequests() throws IOException {
        List<ChatMessage> history = List.of(
                ChatMessage.system("【历史对话摘要】 earlier talk"),
                ChatMessage.user("first question"),
                ChatMessage.assistantToolCalls("looking", List.of(new ToolCall("old_1", "search", "{\"q\": \"x\"}"))),
                ChatMessage.tool("old result", "old_1"),
                ChatMessage.assistant("first answer"));
        List<AgentTool> tools = IntStream.range(0, 12)
                .<AgentTool>mapToObj(i -> new FakeTool("tool_" + (char) ('z' - i), args -> "ran")).toList();
        List<JsonElement> sent = new ArrayList<>();
        for (TurnLoop loop : TurnLoop.values()) {
            try (ScriptedUpstream target = new ScriptedUpstream()) {
                target.reply(text("checking"), call(0, "c1", "tool_z", "{\"b\": 1,  \"a\": 12345678901234567890}"));
                target.reply(text("done"));
                ConversationMemory own = new ConversationMemory();
                own.replaceAll(history);
                loop.runner(client(target), () -> tools, () -> List.of(ChatMessage.system("【用户记忆】 likes tea")),
                        ToolPermissions.ALLOW_ALL)
                        .run(own, "second question", null, d -> { }, null);
                JsonArray both = new JsonArray();
                both.add(messagesAndTools(target.request(0)));
                both.add(messagesAndTools(target.request(1)));
                sent.add(both);
            }
        }
        assertEquals(sent.get(0), sent.get(1));
        JsonArray messages = sent.getFirst().getAsJsonArray().get(0).getAsJsonObject().getAsJsonArray("messages");
        assertEquals(ToolLoop.TOOL_POLICY, messages.get(0).getAsJsonObject().get("content").getAsString());
        assertTrue(messages.get(1).toString().contains("likes tea"));
    }

    private static JsonObject messagesAndTools(JsonObject request) {
        JsonObject out = new JsonObject();
        out.add("messages", request.get("messages"));
        out.add("tools", request.get("tools"));
        return out;
    }

    @ParameterizedTest
    @EnumSource(TurnLoop.class)
    void withoutToolsNothingAboutThemIsSentOrStored(TurnLoop loop) {
        upstream.reply(text("hello"), call(0, "c1", "search", "{}"));

        assertEquals("hello", run(loop));

        assertFalse(upstream.request(0).has("tools"));
        assertEquals(1, upstream.messages(0).size(), "no policy");
        assertEquals(List.of("user", "assistant"), roles());
        assertTrue(events.isEmpty());
    }

    /** Older versions stored empty answers; such a chat must still work. */
    @ParameterizedTest
    @EnumSource(TurnLoop.class)
    void storedBlankAnswerDoesNotBreakTheChat(TurnLoop loop) {
        memory.replaceAll(List.of(ChatMessage.user("first"), ChatMessage.assistant("")));
        upstream.reply(text("hello"));

        assertEquals("hello", run(loop));

        assertEquals(2, upstream.messages(0).size(), "the blank answer is not sent");
    }

    /** ToolLoop returns the empty answer, the agent reports an error; neither may break the chat. */
    @ParameterizedTest
    @EnumSource(TurnLoop.class)
    void emptyAnswerIsNotStored(TurnLoop loop) {
        upstream.reply(call(0, "c1", "search", "{}"));
        upstream.reply();
        upstream.reply(text("hello"));
        try {
            run(loop, search);
        } catch (LlmException ex) {
            assertEquals(TurnLoop.REACT_AGENT, loop, ex.getMessage());
        }
        assertEquals(List.of("user", "assistant", "tool"), roles());

        assertEquals("hello", run(loop, search));
    }

    // ---------------------------------------------------------------- tools that go wrong

    @ParameterizedTest
    @EnumSource(TurnLoop.class)
    void failingToolIsReportedToTheModel(TurnLoop loop) {
        FakeTool broken = new FakeTool("broken", args -> {
            throw new IllegalStateException("disk full");
        });
        upstream.reply(call(0, "c1", "broken", "{}"));
        upstream.reply(text("sorry"));

        assertEquals("sorry", run(loop, broken));

        assertEquals("error: tool 'broken' failed: disk full", upstream.toolResult(1, "c1"));
        assertEquals("error: tool 'broken' failed: disk full", memory.messages().get(2).content());
        assertEquals(List.of("START c1 broken", "END c1 broken failed"), events);
    }

    @ParameterizedTest
    @EnumSource(TurnLoop.class)
    void unknownToolIsReportedToTheModelAndTheCaller(TurnLoop loop) {
        upstream.reply(call(0, "c1", "nope", "{}"));
        upstream.reply(text("sorry"));

        assertEquals("sorry", run(loop, search));

        assertEquals(List.of("START c1 nope", "END c1 nope failed"), events);
        assertTrue(memory.messages().get(2).content().contains("nope"));
        assertEquals(memory.messages().get(2).content(), upstream.toolResult(1, "c1"));
        assertEveryCallAnswered();
    }

    @ParameterizedTest
    @EnumSource(TurnLoop.class)
    void firstOfTwoToolsWithOneNameWins(TurnLoop loop) {
        FakeTool second = new FakeTool("search", args -> "wrong one");
        upstream.reply(call(0, "c1", "search", "{}"));
        upstream.reply(text("done"));

        run(loop, search, second);

        assertEquals(1, search.calls.size());
        assertTrue(second.calls.isEmpty());
    }

    /** Some providers number their calls from zero in every round. */
    @ParameterizedTest
    @EnumSource(TurnLoop.class)
    void repeatedCallIdsStillRunEveryCall(TurnLoop loop) {
        upstream.reply(call(0, "call_0", "search", "{\"q\":\"a\"}"));
        upstream.reply(call(0, "call_0", "search", "{\"q\":\"b\"}"));
        upstream.reply(text("done"));

        assertEquals("done", run(loop, search));

        assertEquals(List.of("{\"q\":\"a\"}", "{\"q\":\"b\"}"), search.calls);
        assertEquals(List.of("user", "assistant", "tool", "assistant", "tool", "assistant"), roles());
        assertEveryCallAnswered();
    }

    // ---------------------------------------------------------------- failed turns

    @ParameterizedTest
    @EnumSource(TurnLoop.class)
    void upstreamErrorLeavesTheMemoryUntouched(TurnLoop loop) {
        LlmException ex = assertThrows(LlmException.class, () -> run(loop, search));

        assertEquals(500, ex.statusCode());
        assertEquals(1, upstream.requestCount(), "no retry");
        assertTrue(memory.messages().isEmpty());
    }

    @ParameterizedTest
    @EnumSource(TurnLoop.class)
    void upstreamErrorAfterAToolRoundKeepsTheRound(TurnLoop loop) {
        upstream.reply(call(0, "c1", "search", "{}"));

        assertThrows(LlmException.class, () -> run(loop, search));

        assertEquals(List.of("user", "assistant", "tool"), roles());
        assertEquals("found it", memory.messages().getLast().content());
    }

    @ParameterizedTest
    @EnumSource(TurnLoop.class)
    void brokenStreamKeepsThePartialText(TurnLoop loop) {
        upstream.replyThenCut(text("half an "), text("ans"));

        assertThrows(LlmException.class, () -> run(loop, search));

        assertEquals(List.of("user", "assistant"), roles());
        assertEquals(String.join("", deltas), memory.messages().getLast().content());
    }

    @ParameterizedTest
    @EnumSource(TurnLoop.class)
    void callWithoutAnIdIsAnUpstreamError(TurnLoop loop) {
        upstream.reply(call(0, null, "search", "{}"));

        LlmException ex = assertThrows(LlmException.class, () -> run(loop, search));

        assertTrue(ex.getMessage().contains("without an id"), ex.getMessage());
        assertTrue(search.calls.isEmpty());
    }

    @ParameterizedTest
    @EnumSource(TurnLoop.class)
    void throwingOnDeltaEndsTheTurnBeforeItsToolsRun(TurnLoop loop) {
        IllegalStateException blocked = new IllegalStateException("blocked");
        upstream.reply(text("fine "), text("bad"), call(0, "c1", "search", "{}"));

        Exception thrown = assertThrows(IllegalStateException.class, () -> loop
                .runner(client(upstream), () -> List.of(search), List::of, ToolPermissions.ALLOW_ALL)
                .run(memory, "hi", null, delta -> {
                    if (delta.equals("bad")) {
                        throw blocked;
                    }
                }, null));

        assertSame(blocked, thrown);
        assertTrue(search.calls.isEmpty());
        assertEquals(1, upstream.requestCount());
        assertEquals("fine bad", memory.messages().getLast().content());
    }

    @ParameterizedTest
    @EnumSource(TurnLoop.class)
    void throwingOnToolEndsTheTurnWithEveryCallAnswered(TurnLoop loop) {
        for (ToolEvent.Phase phase : ToolEvent.Phase.values()) {
            memory.clear();
            search.calls.clear();
            int requests = upstream.requestCount();
            IllegalStateException gone = new IllegalStateException("client gone");
            upstream.reply(text("looking"), call(0, "c1", "search", "{}"), call(1, "c2", "search", "{}"));

            Exception thrown = assertThrows(IllegalStateException.class, () -> loop
                    .runner(client(upstream), () -> List.of(search), List::of, ToolPermissions.ALLOW_ALL)
                    .run(memory, "hi", null, null, event -> {
                        if (event.phase() == phase) {
                            throw gone;
                        }
                    }));

            assertSame(gone, thrown);
            boolean ran = phase == ToolEvent.Phase.END;
            assertEquals(ran ? 1 : 0, search.calls.size());
            assertEquals(requests + 1, upstream.requestCount());
            assertEquals(List.of("user", "assistant", "tool", "tool"), roles());
            assertEveryCallAnswered();
            assertEquals(ran ? "found it" : ToolLoop.CANCELLED_RESULT, memory.messages().get(2).content());
            assertEquals(ToolLoop.CANCELLED_RESULT, memory.messages().get(3).content());
        }
    }

    @ParameterizedTest
    @EnumSource(TurnLoop.class)
    void interruptingTheTurnAbortsTheUpstreamCall(TurnLoop loop) throws Exception {
        upstream.replyThenHang(text("thinking"));
        AtomicReference<Throwable> thrown = new AtomicReference<>();
        Thread turn = new Thread(() -> {
            try {
                loop.runner(client(upstream), () -> List.of(search), List::of, ToolPermissions.ALLOW_ALL)
                        .run(memory, "hi", null, d -> { }, null);
            } catch (RuntimeException ex) {
                thrown.set(ex);
            }
        });
        turn.start();
        while (upstream.requestCount() == 0) {
            Thread.sleep(10);
        }
        Thread.sleep(300);
        turn.interrupt();
        turn.join(5000);

        assertFalse(turn.isAlive());
        assertInstanceOf(LlmException.class, thrown.get());
        assertTrue(upstream.aborted.await(5, TimeUnit.SECONDS));
        assertEquals("thinking", memory.messages().getLast().content());
    }
}
