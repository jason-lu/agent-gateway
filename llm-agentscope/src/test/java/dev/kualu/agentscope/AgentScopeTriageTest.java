package dev.kualu.agentscope;

import dev.kualu.llm.context.ContextTriage;
import io.agentscope.core.message.*;
import org.junit.jupiter.api.Test;
import java.util.List;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;

class AgentScopeTriageTest {
    @Test void mixedResultsAreClassifiedInsteadOfSilentlyDropped() {
        var text = TextBlock.builder().text("private-marker").build();
        var mixed = Msg.builder().role(MsgRole.TOOL)
                .content(List.of(text, ToolResultBlock.of("id", "test", text))).build();
        assertThrows(dev.kualu.llm.context.ShadowTriage.ProjectionFailure.class,
                () -> AgentScopeTriage.project(List.of(mixed), 0, null));
    }

    @Test void repeatedCoderRoundsIgnoreThinkingAndKeepToolPairs() {
        var messages = new java.util.ArrayList<Msg>();
        messages.add(Msg.builder().role(MsgRole.USER).content(TextBlock.builder().text("task").build()).build());
        for (int round = 1; round <= 21; round++) {
            var projected = AgentScopeTriage.project(messages, 0, null);
            var result = ContextTriage.select(projected.messages(), projected.taskStart(), ContextTriage.Role.CODER,
                    new ContextTriage.Budget(49152, 32768, 65536), 0);
            assertEquals(ContextTriage.Decision.UNCHANGED, result.decision());
            assertEquals(2 * round - 1, result.messages().size());
            assertFalse(result.messages().toString().contains("private-marker"));
            String id = "call-" + round;
            var blocks = new java.util.ArrayList<ContentBlock>();
            if (round >= 2) blocks.add(ThinkingBlock.builder().thinking("private-marker").build());
            blocks.add(new ToolUseBlock(id, "test", Map.of(), "{}", null));
            messages.add(Msg.builder().role(MsgRole.ASSISTANT).content(blocks).build());
            messages.add(Msg.builder().role(MsgRole.TOOL).content(ToolResultBlock.of(id, "test",
                    TextBlock.builder().text("ok").build())).build());
        }
    }

    @Test void projectsParallelResultsWithoutChangingSdkHistoryOrTaskBoundary() {
        var a = new ToolUseBlock("a", "test", Map.of(), "{}", null);
        var b = new ToolUseBlock("b", "read", Map.of(), "{}", null);
        var output = TextBlock.builder().text("x".repeat(5000)).build();
        var messages = List.of(
                Msg.builder().role(MsgRole.USER).content(TextBlock.builder().text("old").build()).build(),
                Msg.builder().role(MsgRole.USER).content(TextBlock.builder().text("actual task").build()).build(),
                Msg.builder().role(MsgRole.ASSISTANT).content(List.of(a, b)).build(),
                Msg.builder().role(MsgRole.TOOL).content(List.of(
                        ToolResultBlock.of("b", "read", output),
                        ToolResultBlock.of("a", "test", output))).build(),
                Msg.builder().role(MsgRole.USER).content(TextBlock.builder().text("continue").build()).build());
        var input = AgentScopeTriage.project(messages, 1, null);
        assertEquals(1, input.taskStart());
        assertEquals(0, input.schemaTokens());
        var view = ContextTriage.select(input.messages(), input.taskStart(), ContextTriage.Role.MAIN,
                new ContextTriage.Budget(512, 128, 1024), 0);
        assertEquals(2, view.excerpts());
        assertEquals("actual task", view.messages().get(1).content());
        assertEquals("b", view.messages().get(3).toolCallId());
        assertEquals(5000, output.getText().length());
    }
}
