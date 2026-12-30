package dev.kualu.llm.context;

import dev.kualu.llm.ChatMessage;
import dev.kualu.llm.ToolCall;
import dev.kualu.llm.context.ContextTriage.*;
import org.junit.jupiter.api.Test;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class ContextTriageTest {
    private static final Budget BUDGET = new Budget(320, 100, 400);
    private static final ChatMessage TASK = ChatMessage.user("fix the parser");
    private static final ToolCall CALL = new ToolCall("a", "read", "{}");

    @Test void fastPathIncludesSchemaAndHonorsExactHardBoundary() {
        var input = List.of(TASK);
        int cost = (int) ContextTriage.select(input, 0, Role.MAIN, BUDGET, 10).before();
        var limit = new Budget(cost, 1, cost);
        assertSame(TASK, ContextTriage.select(input, 0, Role.MAIN, limit, 10).messages().getFirst());
        assertEquals(Decision.BLOCKED, ContextTriage.select(input, 0, Role.MAIN, limit, 11).decision());
    }

    @Test void parallelResultsStayPairedAndOriginalsSurvive() {
        String raw = "start" + "数据😀".repeat(900) + "end";
        var input = List.of(ChatMessage.system("policy"), TASK,
                ChatMessage.assistantToolCalls("", List.of(CALL, new ToolCall("b", "test", "{}"))),
                ChatMessage.tool(raw, "b"), ChatMessage.tool(raw, "a"), ChatMessage.user("approved"));
        for (Role role : Role.values()) {
            var view = ContextTriage.select(input, 1, role, BUDGET, 18);
            assertEquals(Decision.SELECTED, view.decision());
            assertEquals(2, view.excerpts());
            assertEquals(6, view.messages().size());
            assertSame(TASK, view.messages().get(1));
            assertEquals("b", view.messages().get(3).toolCallId());
            assertEquals("a", view.messages().get(4).toolCallId());
            String excerpt = view.messages().get(3).content();
            assertTrue(excerpt.startsWith("start") && excerpt.contains("omitted") && excerpt.endsWith("end"));
            assertFalse(excerpt.contains("�"));
            assertTrue(view.after() <= 320);
            assertEquals(raw, input.get(3).content());
            assertEquals(view, ContextTriage.select(input, 1, role, BUDGET, 18));
        }
    }

    @Test void malformedBatchesBlockedEvenWhenSmall() {
        var request = ChatMessage.assistantToolCalls("", List.of(CALL));
        for (var input : List.of(List.of(TASK, request), List.of(TASK, ChatMessage.tool("x", "a")),
                List.of(TASK, request, ChatMessage.tool("x", "b")),
                List.of(TASK, ChatMessage.assistantToolCalls("", List.of(CALL, CALL))))) {
            assertEquals(Decision.BLOCKED, ContextTriage.select(input, 0, Role.MAIN, BUDGET, 0).decision());
        }
    }

    @Test void matchingTurnSurvivesWhenNewerHistoryDoesNotFit() {
        var input = List.of(ChatMessage.user("解析器报错"), ChatMessage.assistant("Parser.java"),
                ChatMessage.user("other"), ChatMessage.assistant("x".repeat(900)),
                ChatMessage.user("修改解析器 Parser.java please"));
        var view = ContextTriage.select(input, 4, Role.MAIN, BUDGET, 20);
        assertEquals(List.of(input.get(0), input.get(1), input.get(4)), view.messages());
        assertEquals(1, view.omittedGroups());
    }

    @Test void mandatoryMediaAndStructuredOverflowAreNeverClipped() {
        var input = List.of(TASK, ChatMessage.assistantToolCalls("", List.of(CALL)),
                ChatMessage.tool("[1" + ",2".repeat(1000) + "]", "a"));
        assertEquals("protected-overflow", ContextTriage.select(input, 0, Role.CODER, BUDGET, 0).reason());
        assertEquals("unpriced-media", ContextTriage.select(List.of(ChatMessage.user("image", List.of("url"))),
                0, Role.MAIN, BUDGET, 0).reason());
    }
}
