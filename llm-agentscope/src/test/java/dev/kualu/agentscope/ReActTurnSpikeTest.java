package dev.kualu.agentscope;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.kualu.llm.AgentTool;
import dev.kualu.llm.ChatMessage;
import dev.kualu.llm.ToolCall;
import dev.kualu.llm.client.LlmConfig;
import dev.kualu.llm.memory.ConversationMemory;
import dev.kualu.llm.tools.LazyTools;
import dev.kualu.llm.tools.ToolLoop;
import io.agentscope.core.ReActAgent;
import io.agentscope.core.event.ConfirmResult;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.GenerateReason;
import io.agentscope.core.message.MessageMetadataKeys;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolCallState;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.ExecutionConfig;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.permission.PermissionContextState;
import io.agentscope.core.permission.PermissionDecision;
import io.agentscope.core.tool.ToolBase;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.core.tool.ToolkitConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Function;

import static dev.kualu.agentscope.ScriptedUpstream.call;
import static dev.kualu.agentscope.ScriptedUpstream.text;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * R1 spike of spec react-agent-turn-loop: can AgentScope's {@link ReActAgent} replace
 * {@code ToolLoop} for the main chat, with permission prompts? The nested types are a
 * throwaway sketch of the planned runner; the tests pin the framework behaviour it relies
 * on (S2.3 D1-D8, S2.4, S2.5), so an AgentScope upgrade that changes it fails here.
 */
class ReActTurnSpikeTest {

    private static final String ANY_OBJECT = "{\"type\":\"object\"}";
    private static final String COMMAND_SCHEMA =
            "{\"type\":\"object\",\"properties\":{\"command\":{\"type\":\"string\"}},\"required\":[\"command\"]}";

    private ScriptedUpstream upstream;

    @BeforeEach
    void setUp() throws IOException {
        upstream = new ScriptedUpstream();
    }

    @AfterEach
    void tearDown() {
        upstream.close();
    }

    // ---------------------------------------------------------------- the sketch

    /** Our tool, recording what it was asked to run. */
    private static final class FakeTool implements AgentTool {
        final String name;
        final String schema;
        final List<String> calls = new CopyOnWriteArrayList<>();
        Function<String, String> body = args -> "ran";

        FakeTool(String name) {
            this(name, ANY_OBJECT);
        }

        FakeTool(String name, String schema) {
            this.name = name;
            this.schema = schema;
        }

        @Override public String name() { return name; }
        @Override public String description() { return "runs " + name; }
        @Override public String parametersJson() { return schema; }
        @Override public String execute(String argumentsJson) {
            calls.add(argumentsJson);
            return body.apply(argumentsJson);
        }
    }

    private record Decision(boolean allow, String reason) {
        static final Decision YES = new Decision(true, null);
        static final Decision NO = new Decision(false, null);
    }

    /** One turn: prefix, callbacks, the first callback failure, and what was recorded. */
    private static final class Turn {
        List<Msg> prefix = List.of();
        Consumer<String> onDelta = d -> { };
        Consumer<String> onToolStart = name -> { };
        Set<String> asks = Set.of();
        Function<ToolUseBlock, Decision> prompter = call -> Decision.YES;
        int maxIters = 30;
        boolean concurrencySafe;
        ExecutionConfig toolConfig = AgentScopeChatClient.NO_RETRY_NO_CAP;
        ToolkitConfig toolkitConfig = ToolkitConfig.defaultConfig();

        volatile RuntimeException failure;
        final StringBuffer streamed = new StringBuffer();
        final List<List<String>> prompts = new ArrayList<>();
        ReActAgent agent;

        Msg run(ScriptedUpstream upstream, String user, AgentTool... tools) {
            Toolkit toolkit = new Toolkit(toolkitConfig);
            for (AgentTool tool : tools) {
                toolkit.registerAgentTool(new BridgedTool(tool, this));
            }
            agent = ReActAgent.builder()
                    .name("assistant")
                    .model(new TurnModel(client(upstream).model(), this))
                    .toolkit(toolkit)
                    .maxIters(maxIters)
                    .modelExecutionConfig(AgentScopeChatClient.NO_RETRY_NO_CAP)
                    .toolExecutionConfig(toolConfig)
                    .build();
            Msg reply = await(agent.call(List.of(textMsg(MsgRole.USER, user))));
            while (reply.getGenerateReason() == GenerateReason.PERMISSION_ASKING) {
                List<ToolUseBlock> asking = reply.getContentBlocks(ToolUseBlock.class).stream()
                        .filter(use -> use.getState() == ToolCallState.ASKING)
                        .toList();
                prompts.add(asking.stream().map(ToolUseBlock::getId).toList());
                List<ConfirmResult> answers = asking.stream()
                        .map(use -> {
                            Decision decision = prompter.apply(use);
                            return new ConfirmResult(decision.allow(), use, null, decision.reason());
                        })
                        .toList();
                reply = await(agent.call(List.of(UserMessage.builder()
                        .metadata(Map.of(Msg.METADATA_CONFIRM_RESULTS, answers))
                        .build())));
            }
            if (failure != null) {
                throw failure;
            }
            return reply;
        }

        private Msg await(Mono<Msg> call) {
            CompletableFuture<Msg> future = call.toFuture();
            try {
                return future.get(20, TimeUnit.SECONDS);
            } catch (ExecutionException ex) {
                if (failure != null) {
                    throw failure;
                }
                throw new IllegalStateException(ex.getCause());
            } catch (InterruptedException ex) {
                future.cancel(true);
                throw new IllegalStateException("interrupted", ex);
            } catch (Exception ex) {
                future.cancel(true);
                throw new IllegalStateException(ex);
            }
        }
    }

    /** Prepends the turn's prefix and forwards text deltas from inside the model stream. */
    private record TurnModel(Model delegate, Turn turn) implements Model {

        @Override
        public Flux<ChatResponse> stream(List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
            if (turn.failure != null) {
                return Flux.error(turn.failure);
            }
            List<Msg> full = new ArrayList<>(turn.prefix);
            messages.forEach(message -> full.add(withoutName(message)));
            return delegate.stream(full, tools, options).doOnNext(response -> {
                for (ContentBlock block : response.getContent()) {
                    if (block instanceof TextBlock t && t.getText() != null && !t.getText().isEmpty()) {
                        turn.streamed.append(t.getText());
                        try {
                            turn.onDelta.accept(t.getText());
                        } catch (RuntimeException ex) {
                            turn.failure = ex;
                            throw ex;
                        }
                    }
                }
            });
        }

        /** The agent signs its messages with its name, which would reach the wire as {@code "name"}. */
        private static Msg withoutName(Msg message) {
            return Msg.builder().role(message.getRole()).content(message.getContent()).build();
        }

        @Override
        public String getModelName() {
            return delegate.getModelName();
        }
    }

    /** Runs our tool; asks first when the turn says so. A failed callback stops the turn. */
    private static final class BridgedTool extends ToolBase {
        private static final ObjectMapper JSON = new ObjectMapper();
        private final AgentTool tool;
        private final Turn turn;

        BridgedTool(AgentTool tool, Turn turn) {
            super(ToolBase.builder().name(tool.name()).description(tool.description())
                    .inputSchema(schema(tool)).concurrencySafe(turn.concurrencySafe));
            this.tool = tool;
            this.turn = turn;
        }

        @SuppressWarnings("unchecked")
        private static Map<String, Object> schema(AgentTool tool) {
            try {
                return JSON.readValue(tool.parametersJson(), Map.class);
            } catch (IOException ex) {
                throw new IllegalArgumentException(ex);
            }
        }

        @Override
        public Mono<PermissionDecision> checkPermissions(Map<String, Object> input, PermissionContextState context) {
            return Mono.just(turn.asks.contains(tool.name())
                    ? PermissionDecision.ask(tool.name()) : PermissionDecision.allow(tool.name()));
        }

        @Override
        public Mono<ToolResultBlock> callAsync(ToolCallParam param) {
            return Mono.fromCallable(() -> {
                if (turn.failure == null) {
                    try {
                        turn.onToolStart.accept(tool.name());
                    } catch (RuntimeException ex) {
                        turn.failure = ex;
                    }
                }
                if (turn.failure != null) {
                    return ToolResultBlock.error("cancelled");
                }
                // The raw text the model sent, not a re-serialised map.
                return ToolResultBlock.text(tool.execute(param.getToolUseBlock().getContent()));
            });
        }
    }

    private static AgentScopeChatClient client(ScriptedUpstream upstream) {
        return new AgentScopeChatClient(
                new LlmConfig(upstream.baseUrl(), "test-key", "test-model", Duration.ofSeconds(10)));
    }

    private static Msg textMsg(MsgRole role, String text) {
        return Msg.builder().role(role).content(TextBlock.builder().text(text).build()).build();
    }

    // ---------------------------------------------------------------- prefix and deltas (S2.2)

    @Test
    void sendsTheSameRequestsAsToolLoop() throws IOException {
        List<ChatMessage> history = List.of(
                ChatMessage.system("【历史对话摘要】 earlier talk"),
                ChatMessage.user("first question"),
                ChatMessage.assistantToolCalls("looking", List.of(new ToolCall("old_1", "search", "{\"q\": \"x\"}"))),
                ChatMessage.tool("old result", "old_1"),
                ChatMessage.assistant("first answer"));
        ChatMessage preamble = ChatMessage.system("【用户记忆】 likes tea");
        // Odd spacing, key order and a big number: the arguments must survive verbatim.
        String arguments = "{\"q\": \"b\",  \"a\": 12345678901234567890}";
        try (ScriptedUpstream old = new ScriptedUpstream()) {
            for (ScriptedUpstream target : List.of(old, upstream)) {
                target.reply(text("let me "), text("check"), call(0, "c1", "search", arguments));
                target.reply(text("all "), text("done"));
            }
            FakeTool oldTool = new FakeTool("search");
            FakeTool newTool = new FakeTool("search");
            List<String> oldDeltas = new CopyOnWriteArrayList<>();
            List<String> newDeltas = new CopyOnWriteArrayList<>();

            new ToolLoop(client(old), () -> List.of(oldTool), () -> List.of(preamble))
                    .run(new ConversationMemory().replaceAll(history), "second question", oldDeltas::add);

            Turn turn = new Turn();
            turn.onDelta = newDeltas::add;
            turn.prefix = prefix(preamble, history);
            Msg reply = turn.run(upstream, "second question", newTool);

            assertEquals("all done", reply.getTextContent());
            assertEquals(oldDeltas, newDeltas);
            assertEquals(oldTool.calls, newTool.calls);
            assertEquals(List.of(arguments), newTool.calls);
            assertEquals(2, upstream.requestCount());
            for (int i = 0; i < 2; i++) {
                assertEquals(old.messages(i), upstream.messages(i), "messages of request " + i);
                assertEquals(old.request(i).get("tools"), upstream.request(i).get("tools"), "tools of request " + i);
            }
        }
    }

    private static List<Msg> prefix(ChatMessage preamble, List<ChatMessage> history) {
        List<Msg> out = new ArrayList<>();
        out.add(textMsg(MsgRole.SYSTEM, ToolLoop.TOOL_POLICY));
        out.add(textMsg(MsgRole.SYSTEM, preamble.content()));
        for (ChatMessage message : history) {
            if ("tool".equals(message.role())) {
                out.add(Msg.builder().role(MsgRole.TOOL).content(ToolResultBlock.of(message.toolCallId(), "search",
                        TextBlock.builder().text(message.content()).build())).build());
            } else if (message.toolCalls() != null) {
                List<ContentBlock> blocks = new ArrayList<>();
                blocks.add(TextBlock.builder().text(message.content()).build());
                for (ToolCall c : message.toolCalls()) {
                    blocks.add(new ToolUseBlock(c.id(), c.name(), Map.of(), c.arguments(), null));
                }
                out.add(Msg.builder().role(MsgRole.ASSISTANT).content(blocks).build());
            } else {
                out.add(textMsg(MsgRole.valueOf(message.role().toUpperCase()), message.content()));
            }
        }
        return out;
    }

    @Test
    void throwingOnDeltaStopsTheRoundBeforeAnyToolRuns() {
        upstream.reply(text("bad"), text(" more"), call(0, "c1", "search", "{}"));
        FakeTool tool = new FakeTool("search");
        RuntimeException blocked = new IllegalStateException("blocked");
        AtomicInteger deltas = new AtomicInteger();
        Turn turn = new Turn();
        turn.onDelta = d -> {
            deltas.incrementAndGet();
            throw blocked;
        };

        assertSame(blocked, assertThrows(RuntimeException.class, () -> turn.run(upstream, "hi", tool)));
        assertEquals(1, deltas.get());
        assertTrue(tool.calls.isEmpty());
        assertEquals(1, upstream.requestCount());
    }

    @Test
    void failedToolCallbackStopsTheTurn() {
        upstream.reply(call(0, "c1", "search", "{}"), call(1, "c2", "search", "{}"));
        upstream.reply(text("never asked for"));
        FakeTool tool = new FakeTool("search");
        RuntimeException gone = new IllegalStateException("client gone");
        Turn turn = new Turn();
        turn.onToolStart = name -> {
            throw gone;
        };

        assertSame(gone, assertThrows(RuntimeException.class, () -> turn.run(upstream, "hi", tool)));
        assertTrue(tool.calls.isEmpty());
        assertEquals(1, upstream.requestCount(), "no further model call");
    }

    @Test
    void interruptingTheTurnAbortsTheUpstreamCall() throws Exception {
        upstream.replyThenHang(text("partial"));
        Turn turn = new Turn();
        Thread caller = new Thread(() -> assertThrows(IllegalStateException.class, () -> turn.run(upstream, "hi")));
        turn.onDelta = d -> caller.interrupt();
        caller.start();
        assertTrue(upstream.aborted.await(10, TimeUnit.SECONDS), "upstream call aborted");
        caller.join(5_000);
        assertFalse(caller.isAlive());
    }

    // ---------------------------------------------------------------- differences D1-D8 (S2.3)

    @Test
    void d1_unsafeToolsRunOneAfterAnother() {
        assertEquals(2, maxOverlap(true), "AgentScope's default overlaps");
        assertEquals(1, maxOverlap(false));
    }

    private int maxOverlap(boolean concurrencySafe) {
        upstream.reply(call(0, "c1", "slow", "{}"), call(1, "c2", "slow", "{}")).reply(text("ok"));
        AtomicInteger running = new AtomicInteger();
        AtomicInteger max = new AtomicInteger();
        FakeTool slow = new FakeTool("slow");
        slow.body = args -> {
            max.accumulateAndGet(running.incrementAndGet(), Math::max);
            sleep(300);
            running.decrementAndGet();
            return "ran";
        };
        Turn turn = new Turn();
        turn.concurrencySafe = concurrencySafe;
        turn.run(upstream, "hi", slow);
        assertEquals(2, slow.calls.size());
        return max.get();
    }

    @Test
    void d2_agentToolConfigReplacesTheToolkitTimeout() {
        assertEquals(Duration.ofMinutes(5), ExecutionConfig.TOOL_DEFAULTS.getTimeout());
        ToolkitConfig shortTimeout = ToolkitConfig.builder()
                .executionConfig(ExecutionConfig.builder().timeout(Duration.ofMillis(100)).maxAttempts(1).build())
                .build();
        FakeTool slow = new FakeTool("slow");
        slow.body = args -> {
            sleep(500);
            return "finished";
        };

        upstream.reply(call(0, "c1", "slow", "{}")).reply(text("ok"));
        Turn capped = new Turn();
        capped.toolkitConfig = shortTimeout;
        capped.toolConfig = null;
        capped.run(upstream, "hi", slow);
        assertTrue(upstream.toolResult(1, "c1").contains("timeout"), upstream.toolResult(1, "c1"));

        upstream.reply(call(0, "c2", "slow", "{}")).reply(text("ok"));
        Turn uncapped = new Turn();
        uncapped.toolkitConfig = shortTimeout;
        uncapped.run(upstream, "hi", slow);
        assertEquals("finished", upstream.toolResult(3, "c2"));
    }

    @Test
    void d3_roundLimitEndsWithAWrapUpAnswer() {
        upstream.reply(call(0, "c1", "search", "{}")).reply(call(0, "c2", "search", "{}")).reply(text("so far"));
        FakeTool tool = new FakeTool("search");
        Turn turn = new Turn();
        turn.maxIters = 2;
        turn.prefix = List.of(textMsg(MsgRole.SYSTEM, "policy"));
        Msg reply = turn.run(upstream, "hi", tool);

        assertEquals("so far", reply.getTextContent());
        assertEquals(GenerateReason.MAX_ITERATIONS, reply.getGenerateReason());
        assertEquals("so far", turn.streamed.toString(), "the wrap-up is streamed too");
        assertEquals(2, tool.calls.size());
        assertFalse(upstream.request(2).has("tools"));
        assertEquals("policy", content(upstream.messages(2), 0));
        assertTrue(content(upstream.messages(2), upstream.messages(2).size() - 1).contains("maximum iterations"));
    }

    @Test
    void d3_failuresInTheWrapUpAreSwallowedAndMustBeRemembered() {
        upstream.reply(call(0, "c1", "search", "{}")).reply(text("bad"), text(" more"));
        RuntimeException blocked = new IllegalStateException("blocked");
        Turn turn = new Turn();
        turn.maxIters = 1;
        turn.onDelta = d -> {
            throw blocked;
        };
        assertSame(blocked, assertThrows(RuntimeException.class,
                () -> turn.run(upstream, "hi", new FakeTool("search"))));
        assertEquals("bad", turn.streamed.toString());

        // An upstream error (empty script: HTTP 500) comes back as reply text, marked.
        upstream.reply(call(0, "c2", "search", "{}"));
        Turn failed = new Turn();
        failed.maxIters = 1;
        Msg reply = failed.run(upstream, "hi", new FakeTool("search"));
        assertEquals(true, reply.getMetadata().get(MessageMetadataKeys.SUMMARY_FAILED));
    }

    @Test
    void d4_blankReplyIsAskedAgain() {
        upstream.reply(text(" ")).reply(text("real answer"));
        Turn turn = new Turn();
        assertEquals("real answer", turn.run(upstream, "hi", new FakeTool("search")).getTextContent());
        assertEquals(2, upstream.requestCount());
    }

    @Test
    void d5_unknownToolIsReportedToTheModel() {
        upstream.reply(call(0, "c1", "nope", "{}")).reply(text("ok"));
        new Turn().run(upstream, "hi", new FakeTool("search"));
        assertTrue(upstream.toolResult(1, "c1").contains("Tool not found: nope"), upstream.toolResult(1, "c1"));
    }

    @Test
    void d6_argumentsAreValidatedBeforeTheToolRuns() {
        FakeTool run = new FakeTool("run", COMMAND_SCHEMA);
        upstream.reply(call(0, "missing", "run", "{}"), call(1, "broken", "run", "{\"command\": \"l"),
                call(2, "good", "run", "{\"command\":\"ls\"}")).reply(text("ok"));
        new Turn().run(upstream, "hi", run);
        assertEquals(List.of("{\"command\":\"ls\"}"), run.calls);
        assertTrue(upstream.toolResult(1, "missing").contains("Parameter validation failed"));
        assertNotNull(upstream.toolResult(1, "broken"));
        assertEquals("ran", upstream.toolResult(1, "good"));
    }

    @Test
    void d6_lazyToolStubsAndEmptyArgumentsPass() {
        FakeTool mcp = new FakeTool("mcp_demo_big", COMMAND_SCHEMA + " ".repeat(600));
        AgentTool stub = LazyTools.wrap(List.of(mcp)).getFirst();
        assertEquals(ANY_OBJECT, stub.parametersJson());
        FakeTool noArgs = new FakeTool("now");
        upstream.reply(call(0, "c1", "mcp_demo_big", "{\"command\":\"ls\",\"extra\":[1,2]}"), call(1, "c2", "now", ""))
                .reply(text("ok"));
        new Turn().run(upstream, "hi", stub, noArgs);
        assertEquals(List.of("{\"command\":\"ls\",\"extra\":[1,2]}"), mcp.calls);
        assertEquals(1, noArgs.calls.size(), "empty arguments run the tool");
    }

    @Test
    void d7_partialTextSurvivesOnlyInTheTurnModel() {
        upstream.replyThenCut(text("half an "), text("answer"));
        Turn turn = new Turn();
        assertThrows(IllegalStateException.class, () -> turn.run(upstream, "hi", new FakeTool("search")));
        assertEquals("half an answer", turn.streamed.toString());
        assertEquals(1, upstream.requestCount(), "no retry");
    }

    @Test
    void d8_lastDuplicateToolWins() {
        upstream.reply(call(0, "c1", "search", "{}")).reply(text("ok"));
        FakeTool first = new FakeTool("search");
        FakeTool second = new FakeTool("search");
        new Turn().run(upstream, "hi", first, second);
        assertTrue(first.calls.isEmpty());
        assertEquals(1, second.calls.size());
        assertEquals(1, upstream.request(0).getAsJsonArray("tools").size());
    }

    // ---------------------------------------------------------------- permission prompts (S2.5)

    @Test
    void approvedCallRunsOnceWithItsArguments() {
        upstream.reply(text("checking"), call(0, "c1", "mail", "{\"to\": \"bob\"}")).reply(text("sent"));
        FakeTool mail = new FakeTool("mail");
        Turn turn = new Turn();
        turn.asks = Set.of("mail");
        turn.prefix = List.of(textMsg(MsgRole.SYSTEM, "policy"));
        turn.prompter = use -> {
            assertTrue(mail.calls.isEmpty(), "nothing runs before the answer");
            assertEquals("{\"to\": \"bob\"}", use.getContent());
            return Decision.YES;
        };
        assertEquals("sent", turn.run(upstream, "hi", mail).getTextContent());
        assertEquals(List.of("{\"to\": \"bob\"}"), mail.calls);
        assertEquals(List.of(List.of("c1")), turn.prompts);
        assertEquals(2, upstream.requestCount());
        assertEquals("policy", content(upstream.messages(1), 0), "the prefix survives the resume");
        assertEquals(List.of("system", "user", "assistant", "tool"), roles(upstream.messages(1)));
        assertEquals("ran", upstream.toolResult(1, "c1"));
    }

    @Test
    void deniedCallReturnsToTheModelWithTheReason() {
        upstream.reply(call(0, "c1", "mail", "{}"), call(1, "c2", "mail", "{}")).reply(text("fine, not sending"));
        FakeTool mail = new FakeTool("mail");
        Turn turn = new Turn();
        turn.asks = Set.of("mail");
        turn.prompter = use -> use.getId().equals("c1") ? Decision.NO : new Decision(false, "wrong address");
        assertEquals("fine, not sending", turn.run(upstream, "hi", mail).getTextContent());
        assertTrue(mail.calls.isEmpty());
        assertEquals("Permission denied by user", upstream.toolResult(1, "c1"));
        assertEquals("wrong address", upstream.toolResult(1, "c2"));
    }

    @Test
    void mixedRoundWaitsThenRunsOnlyWhatIsAllowed() {
        upstream.reply(call(0, "free", "search", "{}"), call(1, "yes", "mail", "{\"n\":1}"),
                call(2, "no", "mail", "{\"n\":2}")).reply(text("ok"));
        FakeTool search = new FakeTool("search");
        FakeTool mail = new FakeTool("mail");
        Turn turn = new Turn();
        turn.asks = Set.of("mail");
        turn.prompter = use -> {
            assertTrue(search.calls.isEmpty(), "calls that don't ask wait for the answer too");
            return use.getId().equals("yes") ? Decision.YES : Decision.NO;
        };
        turn.run(upstream, "hi", search, mail);

        assertEquals(List.of(List.of("yes", "no")), turn.prompts, "one prompt for the round");
        assertEquals(1, search.calls.size());
        assertEquals(List.of("{\"n\":1}"), mail.calls);
        assertEquals("ran", upstream.toolResult(1, "free"));
        assertEquals("ran", upstream.toolResult(1, "yes"));
        assertEquals("Permission denied by user", upstream.toolResult(1, "no"));
    }

    @Test
    void laterRoundsAskAgainAndTheRoundCountRestarts() {
        upstream.reply(call(0, "c1", "mail", "{}")).reply(call(0, "c2", "mail", "{}"))
                .reply(call(0, "c3", "mail", "{}")).reply(text("done"));
        FakeTool mail = new FakeTool("mail");
        Turn turn = new Turn();
        turn.asks = Set.of("mail");
        turn.maxIters = 2;
        assertEquals("done", turn.run(upstream, "hi", mail).getTextContent());
        assertEquals(List.of(List.of("c1"), List.of("c2"), List.of("c3")), turn.prompts);
        assertEquals(3, mail.calls.size());
    }

    @Test
    void invalidArgumentsAreAskedAboutBeforeTheyAreRejected() {
        upstream.reply(call(0, "c1", "mail", "{}")).reply(text("ok"));
        FakeTool mail = new FakeTool("mail", COMMAND_SCHEMA);
        Turn turn = new Turn();
        turn.asks = Set.of("mail");
        turn.run(upstream, "hi", mail);
        assertEquals(List.of(List.of("c1")), turn.prompts, "the user is asked although the call can't run");
        assertTrue(mail.calls.isEmpty());
        assertTrue(upstream.toolResult(1, "c1").contains("Parameter validation failed"));
    }

    // ---------------------------------------------------------------- helpers

    private static String content(JsonArray messages, int index) {
        JsonObject message = messages.get(index).getAsJsonObject();
        return message.get("content").isJsonNull() ? null : message.get("content").getAsString();
    }

    private static List<String> roles(JsonArray messages) {
        List<String> roles = new ArrayList<>();
        messages.forEach(m -> roles.add(m.getAsJsonObject().get("role").getAsString()));
        return roles;
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }
}
