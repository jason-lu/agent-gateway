package dev.kualu.agentscope;

import dev.kualu.llm.context.ContextTriage;
import io.agentscope.core.message.*;
import org.junit.jupiter.api.Test;
import java.util.List;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;

class AgentScopeTriageTest {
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
