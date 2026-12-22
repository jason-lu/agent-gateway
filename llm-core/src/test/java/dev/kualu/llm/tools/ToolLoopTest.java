package dev.kualu.llm.tools;

import dev.kualu.llm.AgentTool;
import dev.kualu.llm.AssistantTurn;
import dev.kualu.llm.ChatMessage;
import dev.kualu.llm.LlmException;
import dev.kualu.llm.TokenUsage;
import dev.kualu.llm.ToolCall;
import dev.kualu.llm.ToolEvent;
import dev.kualu.llm.ToolSpec;
import dev.kualu.llm.client.ChatModelClient;
import dev.kualu.llm.StubChatModel;
import dev.kualu.llm.client.LlmConfig;
import dev.kualu.llm.memory.ConversationMemory;
import dev.kualu.llm.metrics.TurnTimings;
import org.junit.jupiter.api.Test;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ToolLoopTest {

    /** Records calls and returns canned output. */
    static class RecordingTool implements AgentTool {
        final List<String> executions = new ArrayList<>();
        String output = "tool-output";

        @Override
        public String name() {
            return "exec";
        }

        @Override
        public String description() {
            return "test tool";
        }

        @Override
        public String parametersJson() {
            return "{\"type\":\"object\",\"properties\":{\"command\":{\"type\":\"string\"}},\"required\":[\"command\"]}";
        }

        @Override
        public String execute(String argumentsJson) {
            executions.add(argumentsJson);
            return output;
        }
    }

    /** Scripted model: each request consumes the next canned turn. */
    static class ScriptedLlm extends StubChatModel {
        final Deque<AssistantTurn> script = new ArrayDeque<>();
        final List<List<ChatMessage>> requests = new ArrayList<>();

        ScriptedLlm() {
            super(new LlmConfig("http://localhost", "key", "model"));
        }

        void replyWith(String content, ToolCall... calls) {
            script.add(new AssistantTurn(content, List.of(calls)));
        }

        void replyWith(TokenUsage usage, String content, ToolCall... calls) {
            script.add(new AssistantTurn(content, List.of(calls), usage));
        }

        void failWith(RuntimeException failure) {
            failures.add(failure);
        }

        final Deque<RuntimeException> failures = new ArrayDeque<>();

        @Override
        public AssistantTurn complete(List<ChatMessage> messages, List<ToolSpec> tools) {
            return next(messages);
        }

        @Override
        public AssistantTurn completeStream(List<ChatMessage> messages, List<ToolSpec> tools, Consumer<String> onDelta) {
            AssistantTurn turn = next(messages);
            if (!turn.content().isEmpty()) {
                onDelta.accept(turn.content());
            }
            return turn;
        }

        private AssistantTurn next(List<ChatMessage> messages) {
            requests.add(List.copyOf(messages));
            RuntimeException failure = failures.poll();
            if (failure != null) {
                throw failure;
            }
            AssistantTurn turn = script.poll();
            if (turn == null) {
                throw new IllegalStateException("script exhausted");
            }
            return turn;
        }
    }

    @Test
    void toolCallsAreExecutedAndFedBackToTheModel() {
        RecordingTool tool = new RecordingTool();
        ScriptedLlm llm = new ScriptedLlm();
        llm.replyWith("我先看看。", new ToolCall("call_1", "exec", "{\"command\":\"ls\"}"));
        llm.replyWith("done");
        ConversationMemory memory = new ConversationMemory();

        String reply = new ToolLoop(llm, List.of(tool)).run(memory, "run ls");

        assertEquals("我先看看。done", reply);
        assertEquals(List.of("{\"command\":\"ls\"}"), tool.executions);

        List<ChatMessage> messages = memory.messages();
        assertEquals(4, messages.size());
        assertEquals("user", messages.get(0).role());
        assertEquals("run ls", messages.get(0).content());
        assertEquals("assistant", messages.get(1).role());
        assertEquals("我先看看。", messages.get(1).content());
        assertEquals(1, messages.get(1).toolCalls().size());
        assertEquals("call_1", messages.get(1).toolCalls().get(0).id());
        assertEquals("tool", messages.get(2).role());
        assertEquals("call_1", messages.get(2).toolCallId());
        assertEquals("tool-output", messages.get(2).content());
        assertEquals("assistant", messages.get(3).role());
        assertEquals("done", messages.get(3).content());

        // Second request carried the tool round for the model to see (the
        // tool policy leads the request when tools are on offer).
        List<ChatMessage> secondRequest = llm.requests.get(1);
        assertEquals("assistant", secondRequest.get(2).role());
        assertEquals("tool", secondRequest.get(3).role());
    }

    @Test
    void toolEventsReportStartEndAndErrorFlags() {
        RecordingTool ok = new RecordingTool();
        RecordingTool boom = new RecordingTool() {
            @Override
            public String name() {
                return "boom";
            }

            @Override
            public String execute(String argumentsJson) {
                throw new IllegalStateException("kaput");
            }
        };
        ScriptedLlm llm = new ScriptedLlm();
        llm.replyWith("",
                new ToolCall("call_ok", "exec", "{\"command\":\"ls\"}"),
                new ToolCall("call_boom", "boom", "{}"),
                new ToolCall("call_missing", "nope", "{}"));
        llm.replyWith("done");
        List<ToolEvent> events = new ArrayList<>();

        String reply = new ToolLoop(llm, List.of(ok, boom))
                .run(new ConversationMemory(), "go", List.of(), delta -> { }, events::add);

        assertEquals("done", reply);
        assertEquals(6, events.size());
        assertEquals(ToolEvent.Phase.START, events.get(0).phase());
        assertEquals("call_ok", events.get(0).callId());
        assertEquals("exec", events.get(0).name());
        assertEquals("{\"command\":\"ls\"}", events.get(0).argumentsJson());
        assertNull(events.get(0).result());
        assertEquals(ToolEvent.Phase.END, events.get(1).phase());
        assertEquals("tool-output", events.get(1).result());
        assertFalse(events.get(1).error());

        assertEquals("call_boom", events.get(2).callId());
        assertEquals(ToolEvent.Phase.END, events.get(3).phase());
        assertTrue(events.get(3).error());
        assertTrue(events.get(3).result().contains("kaput"));

        assertEquals("call_missing", events.get(4).callId());
        assertEquals(ToolEvent.Phase.END, events.get(5).phase());
        assertTrue(events.get(5).error());
        assertTrue(events.get(5).result().contains("unknown tool"));
    }

    @Test
    void toolPolicyLeadsTheRequestOnlyWhenToolsAreOnOffer() {
        ScriptedLlm withTools = new ScriptedLlm();
        withTools.replyWith("ok");
        new ToolLoop(withTools, List.of(new RecordingTool())).run(new ConversationMemory(), "go");

        List<ChatMessage> request = withTools.requests.get(0);
        assertEquals("system", request.get(0).role());
        assertEquals(ToolLoop.TOOL_POLICY, request.get(0).content());
        assertEquals("user", request.get(1).role());

        // No tools: the request omits the tools field and carries the payload unchanged.
        List<ChatMessage> plain = new ArrayList<>();
        ChatModelClient bare = new StubChatModel(new LlmConfig("http://localhost", "key", "model")) {
            @Override
            public AssistantTurn complete(List<ChatMessage> messages, List<ToolSpec> tools) {
                plain.addAll(messages);
                return new AssistantTurn("plain", List.of());
            }
        };
        new ToolLoop(bare, List.of()).run(new ConversationMemory(), "go");

        assertEquals("user", plain.get(0).role());
    }

    @Test
    void turnTimingsRecordRoundsAndLlmTime() {
        RecordingTool tool = new RecordingTool();
        ScriptedLlm llm = new ScriptedLlm();
        llm.replyWith("", new ToolCall("call_1", "exec", "{\"command\":\"ls\"}"));
        llm.replyWith("done");
        ConversationMemory memory = new ConversationMemory();

        TurnTimings timings = TurnTimings.begin();
        try {
            new ToolLoop(llm, List.of(tool)).run(memory, "run ls");
            assertEquals(2, timings.llmRounds());
            assertTrue(timings.llmMs() >= 0);
            assertEquals(-1, timings.llmTtftMs(), "non-streamed turns carry no ttft");
            assertEquals(1, timings.toolCalls());
            assertTrue(timings.toolMs() >= 0);
            assertEquals(1, timings.toolBreakdown().get("exec")[0]);
        } finally {
            TurnTimings.clear();
        }
    }

    @Test
    void tokenUsageIsStampedOnAssistantTurnsAndRolledUpInTimings() {
        RecordingTool tool = new RecordingTool();
        ScriptedLlm llm = new ScriptedLlm();
        llm.replyWith(new TokenUsage(100, 4, 104, 0, 0), "", new ToolCall("call_1", "exec", "{}"));
        llm.replyWith(new TokenUsage(120, 6, 126, 2, 10), "done");
        ConversationMemory memory = new ConversationMemory();

        TurnTimings timings = TurnTimings.begin();
        try {
            new ToolLoop(llm, List.of(tool)).run(memory, "run ls");

            List<ChatMessage> messages = memory.messages();
            assertEquals(100, messages.get(1).usage().promptTokens());
            assertEquals(4, messages.get(1).usage().completionTokens());
            assertEquals(120, messages.get(3).usage().promptTokens());
            assertEquals(6, messages.get(3).usage().completionTokens());
            assertEquals(2, messages.get(3).usage().reasoningTokens());
            assertEquals(10, messages.get(3).usage().cachedTokens());

            // Rounds roll up: summed prompt repeats the context per round, while the
            // last round's prompt is the context size at end of turn.
            assertEquals(220, timings.tokenUsage().promptTokens());
            assertEquals(10, timings.tokenUsage().completionTokens());
            assertEquals(230, timings.tokenUsage().totalTokens());
            assertEquals(120, timings.lastPromptTokens());
        } finally {
            TurnTimings.clear();
        }
    }

    @Test
    void missingUsageLeavesTheStampNull() {
        ScriptedLlm llm = new ScriptedLlm();
        llm.replyWith("done");
        ConversationMemory memory = new ConversationMemory();

        new ToolLoop(llm, List.of()).run(memory, "hi");

        assertNull(memory.messages().get(1).usage());
    }

    @Test
    void multipleToolCallsInOneTurnAreAllExecutedInOrder() {
        RecordingTool tool = new RecordingTool();
        ScriptedLlm llm = new ScriptedLlm();
        llm.replyWith("",
                new ToolCall("call_a", "exec", "{\"command\":\"one\"}"),
                new ToolCall("call_b", "exec", "{\"command\":\"two\"}"));
        llm.replyWith("ok");

        String reply = new ToolLoop(llm, List.of(tool)).run(new ConversationMemory(), "go");

        assertEquals("ok", reply);
        assertEquals(List.of("{\"command\":\"one\"}", "{\"command\":\"two\"}"), tool.executions);
    }

    @Test
    void streamingForwardsTextFromEveryRound() {
        RecordingTool tool = new RecordingTool();
        ScriptedLlm llm = new ScriptedLlm();
        llm.replyWith("first", new ToolCall("call_1", "exec", "{}"));
        llm.replyWith("second");

        List<String> deltas = new ArrayList<>();
        String reply = new ToolLoop(llm, List.of(tool))
                .run(new ConversationMemory(), "go", deltas::add);

        assertEquals(List.of("first", "second"), deltas);
        assertEquals("firstsecond", reply);
    }

    @Test
    void unknownToolBecomesAnErrorResultAndTheLoopContinues() {
        ScriptedLlm llm = new ScriptedLlm();
        llm.replyWith("", new ToolCall("call_1", "nope", "{}"));
        llm.replyWith("fine");

        ConversationMemory memory = new ConversationMemory();
        String reply = new ToolLoop(llm, List.of(new RecordingTool())).run(memory, "go");

        assertEquals("fine", reply);
        assertEquals("error: unknown tool 'nope'", memory.messages().get(2).content());
    }

    @Test
    void toolFailureIsReturnedAsResultText() {
        RecordingTool tool = new RecordingTool() {
            @Override
            public String execute(String argumentsJson) {
                throw new IllegalStateException("boom");
            }
        };
        ScriptedLlm llm = new ScriptedLlm();
        llm.replyWith("", new ToolCall("call_1", "exec", "{}"));
        llm.replyWith("fine");

        ConversationMemory memory = new ConversationMemory();
        new ToolLoop(llm, List.of(tool)).run(memory, "go");

        assertEquals("error: tool 'exec' failed: boom", memory.messages().get(2).content());
    }

    @Test
    void exceedingTheRoundLimitThrowsAndKeepsTheToolRounds() {
        RecordingTool tool = new RecordingTool();
        ScriptedLlm llm = new ScriptedLlm();
        llm.replyWith("", new ToolCall("call_1", "exec", "{}"));
        llm.replyWith("", new ToolCall("call_2", "exec", "{}"));
        ConversationMemory memory = new ConversationMemory();

        assertThrows(LlmException.class,
                () -> new ToolLoop(llm, List.of(tool), 2).run(memory, "go"));

        List<ChatMessage> messages = memory.messages();
        assertEquals(5, messages.size());
        assertEquals("user", messages.get(0).role());
        assertEquals("tool", messages.get(2).role());
        assertEquals("tool", messages.get(4).role());
    }

    @Test
    void aRunThatProducedNothingLeavesMemoryUntouched() {
        ScriptedLlm llm = new ScriptedLlm();
        llm.failWith(new LlmException("upstream down"));
        ConversationMemory memory = new ConversationMemory();

        assertThrows(LlmException.class,
                () -> new ToolLoop(llm, List.of(new RecordingTool())).run(memory, "go"));

        assertEquals(0, memory.size());
    }

    @Test
    void failingStartEventLeavesNoToolCallUnanswered() {
        // The SSE client is gone when the second call's start event is sent.
        RecordingTool tool = new RecordingTool();
        ScriptedLlm llm = new ScriptedLlm();
        llm.replyWith("我先看看。",
                new ToolCall("call_1", "exec", "{}"),
                new ToolCall("call_2", "exec", "{}"),
                new ToolCall("call_3", "exec", "{}"));
        ConversationMemory memory = new ConversationMemory();

        RuntimeException thrown = assertThrows(IllegalStateException.class,
                () -> new ToolLoop(llm, List.of(tool)).run(memory, "go", List.of(), delta -> { }, event -> {
                    if (event.phase() == ToolEvent.Phase.START && "call_2".equals(event.callId())) {
                        throw new IllegalStateException("SSE send failed");
                    }
                }));

        assertEquals("SSE send failed", thrown.getMessage());
        assertEquals(1, tool.executions.size());
        List<ChatMessage> messages = memory.messages();
        assertEquals(List.of("user", "assistant", "tool", "tool", "tool"),
                messages.stream().map(ChatMessage::role).toList());
        assertEquals(List.of("call_1", "call_2", "call_3"),
                messages.subList(2, 5).stream().map(ChatMessage::toolCallId).toList());
        assertEquals("tool-output", messages.get(2).content());
        assertEquals(ToolLoop.CANCELLED_RESULT, messages.get(3).content());
        assertEquals(ToolLoop.CANCELLED_RESULT, messages.get(4).content());
    }

    @Test
    void failingEndEventKeepsTheResultOfTheToolThatRan() {
        RecordingTool tool = new RecordingTool();
        ScriptedLlm llm = new ScriptedLlm();
        llm.replyWith("",
                new ToolCall("call_1", "exec", "{}"),
                new ToolCall("call_2", "exec", "{}"));
        ConversationMemory memory = new ConversationMemory();

        assertThrows(IllegalStateException.class,
                () -> new ToolLoop(llm, List.of(tool)).run(memory, "go", List.of(), delta -> { }, event -> {
                    if (event.phase() == ToolEvent.Phase.END) {
                        throw new IllegalStateException("SSE send failed");
                    }
                }));

        List<ChatMessage> messages = memory.messages();
        assertEquals(List.of("user", "assistant", "tool", "tool"),
                messages.stream().map(ChatMessage::role).toList());
        assertEquals("call_1", messages.get(2).toolCallId());
        assertEquals("tool-output", messages.get(2).content());
        assertEquals("call_2", messages.get(3).toolCallId());
        assertEquals(ToolLoop.CANCELLED_RESULT, messages.get(3).content());
    }

    @Test
    void partialStreamTextIsKeptWhenTheCallFailsMidStream() {
        ScriptedLlm llm = new ScriptedLlm() {
            @Override
            public AssistantTurn completeStream(List<ChatMessage> messages, List<ToolSpec> tools,
                                                Consumer<String> onDelta) {
                requests.add(List.copyOf(messages));
                onDelta.accept("partial");
                throw new LlmException("stream cut");
            }
        };
        ConversationMemory memory = new ConversationMemory();

        assertThrows(LlmException.class,
                () -> new ToolLoop(llm, List.of(new RecordingTool())).run(memory, "go", delta -> {}));

        List<ChatMessage> messages = memory.messages();
        assertEquals(2, messages.size());
        assertEquals("user", messages.get(0).role());
        assertEquals("assistant", messages.get(1).role());
        assertEquals("partial", messages.get(1).content());
    }

    @Test
    void withoutToolsThePlainTextPathIsUsedAndMemoryGetsTheTurn() {
        // No tools configured: the loop still calls complete(), with an empty tool set.
        ChatModelClient llm = new StubChatModel(new LlmConfig("http://localhost", "key", "model")) {
            @Override
            public AssistantTurn complete(List<ChatMessage> messages, List<ToolSpec> tools) {
                return new AssistantTurn("plain", List.of());
            }
        };
        ConversationMemory memory = new ConversationMemory();

        String reply = new ToolLoop(llm, List.of()).run(memory, "hi");

        assertEquals("plain", reply);
        assertEquals(2, memory.size());
        assertNull(memory.messages().get(0).toolCalls());
    }

    @Test
    void userTurnImagesAreSentToTheModelAndCommitted() {
        List<List<ChatMessage>> requests = new ArrayList<>();
        ChatModelClient llm = new StubChatModel(new LlmConfig("http://localhost", "key", "model")) {
            @Override
            public AssistantTurn complete(List<ChatMessage> messages, List<ToolSpec> tools) {
                requests.add(List.copyOf(messages));
                return new AssistantTurn("一只猫", List.of());
            }
        };
        ConversationMemory memory = new ConversationMemory();
        List<String> images = List.of("data:image/png;base64,AAAA");

        String reply = new ToolLoop(llm, List.of()).run(memory, "这是什么？", images);

        assertEquals("一只猫", reply);
        ChatMessage sent = requests.get(0).get(requests.get(0).size() - 1);
        assertEquals("user", sent.role());
        assertEquals("这是什么？", sent.content());
        assertEquals(images, sent.images());
        ChatMessage committed = memory.messages().get(0);
        assertEquals("这是什么？", committed.content());
        assertEquals(images, committed.images());
    }

    @Test
    void duplicateToolNamesAreRejected() {
        assertThrows(IllegalArgumentException.class,
                () -> new ToolLoop(new ScriptedLlm(), List.of(new RecordingTool(), new RecordingTool())));
    }
}
