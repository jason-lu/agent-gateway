package dev.kualu;

import com.google.gson.JsonObject;
import dev.kualu.llm.ToolCall;
import dev.kualu.llm.tools.ToolPermissions.Answer;
import dev.kualu.mcp.McpRemoteTool;
import dev.kualu.mcp.McpToolAdapter;
import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ConsolePermissionsTest {

    private final ByteArrayOutputStream screen = new ByteArrayOutputStream();

    private ConsolePermissions console(String typed) {
        return new ConsolePermissions(new BufferedReader(new StringReader(typed)),
                new PrintStream(screen, true, StandardCharsets.UTF_8));
    }

    private static McpToolAdapter mcp(String server) {
        return new McpToolAdapter(server, new McpRemoteTool("run", "", new JsonObject()),
                (name, arguments, timeout) -> null, Duration.ofSeconds(1), 100);
    }

    @Test
    void onlyMcpToolsOnUntrustedServersAsk() {
        ConsolePermissions console = console("");
        console.offer(List.of(mcp("office"), mcp("shell")), Set.of("office"));
        assertFalse(console.asks("mcp_office_run"));
        assertTrue(console.asks("mcp_shell_run"));
        assertFalse(console.asks("web_search"));
    }

    @Test
    void readsOneAnswerPerCallAndRemembersAlways() {
        ConsolePermissions console = console("y\nwhat?\nn\nalways\n");
        ToolCall a = new ToolCall("1", "mcp_a_run", "{}");
        ToolCall b = new ToolCall("2", "mcp_b_run", "{}");
        ToolCall c = new ToolCall("3", "mcp_c_run", "{}");
        assertEquals(List.of(Answer.ALLOW, Answer.DENY, Answer.ALLOW, Answer.ALLOW), console.ask(List.of(a, b, c, c)));
        assertTrue(console.asks("mcp_a_run"));
        assertFalse(console.asks("mcp_c_run"));
    }

    @Test
    void endOfInputDeniesAndControlCharactersAreShown() {
        assertEquals(List.of(Answer.DENY),
                console("").ask(List.of(new ToolCall("1", "mcp_a_run", "{\"x\":\"rm -rf\u001b[2K\r\u202e\"}"))));
        String shown = screen.toString(StandardCharsets.UTF_8);
        assertTrue(shown.contains("rm -rf\\u001b[2K\\u000d\\u202e"), shown);
    }
}
