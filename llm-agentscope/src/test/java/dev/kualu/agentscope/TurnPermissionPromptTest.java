package dev.kualu.agentscope;

import dev.kualu.llm.AgentTool;
import dev.kualu.llm.ToolCall;
import dev.kualu.llm.ToolEvent;
import dev.kualu.llm.client.LlmConfig;
import dev.kualu.llm.memory.ConversationMemory;
import dev.kualu.llm.metrics.TurnTimings;
import dev.kualu.llm.tools.ToolPermissions;
import dev.kualu.llm.tools.ToolPermissions.Answer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;
import java.util.function.Predicate;

import static dev.kualu.agentscope.ScriptedUpstream.call;
import static dev.kualu.agentscope.ScriptedUpstream.text;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Nothing runs without the user's consent (spec react-agent-turn-loop S2.5). */
class TurnPermissionPromptTest {

    private ScriptedUpstream upstream;
    private final ConversationMemory memory = new ConversationMemory();
    private final List<String> events = new CopyOnWriteArrayList<>();
    private final FakeTool mail = new FakeTool("mail", args -> "sent");
    private final FakeTool search = new FakeTool("search", args -> "found");
    /** The calls of each prompt. */
    private final List<List<String>> prompts = new ArrayList<>();

    @BeforeEach
    void setUp() throws IOException {
        upstream = new ScriptedUpstream();
        TurnTimings.begin();
    }

    @AfterEach
    void tearDown() {
        TurnTimings.clear();
        upstream.close();
    }

    private String run(Predicate<String> asks, Function<List<ToolCall>, List<Answer>> user) {
        ToolPermissions permissions = new ToolPermissions() {
            @Override
            public boolean asks(String toolName) {
                return asks.test(toolName);
            }

            @Override
            public List<Answer> ask(List<ToolCall> calls) {
                prompts.add(calls.stream().map(c -> c.id() + ":" + c.name() + c.arguments()).toList());
                return user.apply(calls);
            }
        };
        List<AgentTool> tools = List.of(mail, search);
        return new AgentScopeTurnRunner(new AgentScopeChatClient(
                new LlmConfig(upstream.baseUrl(), "test-key", "test-model", Duration.ofSeconds(10))),
                () -> tools, List::of, permissions)
                .run(memory, "hi", null, d -> { }, e -> events.add(e.callId()
                        + (e.phase() == ToolEvent.Phase.START ? ":start" : e.error() ? ":error" : ":ok")));
    }

    private static Function<List<ToolCall>, List<Answer>> each(Answer answer) {
        return calls -> calls.stream().map(c -> answer).toList();
    }

    private List<String> stored() {
        return memory.messages().stream().map(m -> m.role() + ":" + m.content()).toList();
    }

    @Test
    void anApprovedCallRunsOnceAfterTheAnswer() {
        upstream.reply(call(0, "c1", "mail", "{\"to\": \"bob\"}")).reply(text("done"));

        assertEquals("done", run("mail"::equals, calls -> {
            assertTrue(mail.calls.isEmpty(), "nothing runs before the answer");
            assertTrue(events.isEmpty());
            return List.of(Answer.ALLOW);
        }));

        assertEquals(List.of(List.of("c1:mail{\"to\": \"bob\"}")), prompts);
        assertEquals(List.of("{\"to\": \"bob\"}"), mail.calls);
        assertEquals(List.of("c1:start", "c1:ok"), events);
        assertEquals(List.of("user:hi", "assistant:", "tool:sent", "assistant:done"), stored());
        assertEquals(1, TurnTimings.current().permissionPrompts());
    }

    @Test
    void aDeniedCallNeverRunsAndTheModelLearnsWhy() {
        upstream.reply(call(0, "c1", "mail", "{}"), call(1, "c2", "mail", "{}")).reply(text("ok, not sending"));

        assertEquals("ok, not sending",
                run("mail"::equals, calls -> List.of(Answer.DENY, Answer.deny("no answer in time"))));

        assertTrue(mail.calls.isEmpty());
        assertEquals("Permission denied by user", upstream.toolResult(1, "c1"));
        assertEquals("no answer in time", upstream.toolResult(1, "c2"));
        assertEquals(List.of("c1:start", "c1:error", "c2:start", "c2:error"), events);
        assertEquals(List.of("user:hi", "assistant:", "tool:Permission denied by user", "tool:no answer in time",
                "assistant:ok, not sending"), stored());
    }

    @Test
    void aRoundIsAskedAboutOnceAndWaitsAsAWhole() {
        upstream.reply(call(0, "free", "search", "{}"), call(1, "yes", "mail", "{\"n\":1}"),
                call(2, "no", "mail", "{\"n\":2}")).reply(text("ok"));

        run("mail"::equals, calls -> {
            assertTrue(search.calls.isEmpty(), "calls that don't ask wait too");
            return List.of(Answer.ALLOW, Answer.DENY);
        });

        assertEquals(List.of(List.of("yes:mail{\"n\":1}", "no:mail{\"n\":2}")), prompts);
        assertEquals(List.of("{\"n\":1}"), mail.calls);
        assertEquals("found", upstream.toolResult(1, "free"));
        assertEquals("sent", upstream.toolResult(1, "yes"));
        assertEquals("Permission denied by user", upstream.toolResult(1, "no"));
    }

    @Test
    void toolsThatDoNotAskRunWithoutAPrompt() {
        upstream.reply(call(0, "c1", "search", "{}")).reply(text("ok"));
        run("mail"::equals, each(Answer.DENY));
        assertTrue(prompts.isEmpty());
        assertEquals(1, search.calls.size());
    }

    /** "Always allow" in one round has to count in the next. */
    @Test
    void theCheckIsRepeatedForEveryRound() {
        upstream.reply(call(0, "c1", "mail", "{}")).reply(call(0, "c2", "mail", "{}")).reply(text("ok"));
        boolean[] always = {false};

        run(name -> !always[0], calls -> {
            always[0] = true;
            return List.of(Answer.ALLOW);
        });

        assertEquals(1, prompts.size());
        assertEquals(2, mail.calls.size());
    }

    @Test
    void aFailingCheckAsks() {
        upstream.reply(call(0, "c1", "search", "{}")).reply(text("ok"));
        run(name -> {
            throw new IllegalStateException("database is down");
        }, each(Answer.DENY));
        assertEquals(1, prompts.size());
        assertTrue(search.calls.isEmpty());
    }

    @Test
    void aClientThatLeavesEndsTheTurnAndNothingRuns() {
        upstream.reply(text("let me "), call(0, "c1", "mail", "{}"), call(1, "c2", "search", "{}"));
        IllegalStateException gone = new IllegalStateException("SSE send failed");

        assertSame(gone, assertThrows(IllegalStateException.class, () -> run("mail"::equals, calls -> {
            throw gone;
        })));

        assertTrue(mail.calls.isEmpty());
        assertTrue(search.calls.isEmpty());
        assertEquals(1, upstream.requestCount());
        // Every stored call has a result (B15).
        assertEquals(List.of("user:hi", "assistant:let me ", "tool:error: tool call was cancelled",
                "tool:error: tool call was cancelled"), stored());
    }

    @Test
    void answersThatDoNotMatchTheCallsApproveNothing() {
        upstream.reply(call(0, "c1", "mail", "{}"), call(1, "c2", "mail", "{}"));
        assertThrows(IllegalStateException.class, () -> run("mail"::equals, calls -> List.of(Answer.ALLOW)));
        assertTrue(mail.calls.isEmpty());
    }
}
