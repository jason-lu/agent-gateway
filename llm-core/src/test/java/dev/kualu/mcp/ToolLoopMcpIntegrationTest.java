package dev.kualu.mcp;

import dev.kualu.llm.AssistantTurn;
import dev.kualu.llm.ChatMessage;
import dev.kualu.llm.ToolCall;
import dev.kualu.llm.ToolSpec;
import dev.kualu.llm.client.ChatModelClient;
import dev.kualu.llm.StubChatModel;
import dev.kualu.llm.client.LlmConfig;
import dev.kualu.llm.memory.ConversationMemory;
import dev.kualu.llm.tools.ToolLoop;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** End-to-end: model requests an MCP tool, the loop feeds the remote result back. */
class ToolLoopMcpIntegrationTest {

    @Test
    void modelCallsMcpToolAndReceivesTheRemoteResult() {
        FakeMcpConnection connection = new FakeMcpConnection("e2e-server", () -> List.of("echo"));
        connection.onCall = (name, arguments) ->
                FakeMcpConnection.text("remote says: " + arguments.get("text").getAsString());

        try (McpConnectionManager manager = new McpConnectionManager(
                List.of(McpServerConfig.stdio("demo", List.of("cmd"), null)),
                Duration.ofSeconds(2), Duration.ofSeconds(2), 1000, Duration.ZERO,
                new dev.kualu.mcp.auth.InMemoryTokenStore(), (server, auth, timeout) -> connection)) {
            manager.start();
            assertEquals(List.of("mcp_demo_echo"), manager.tools().stream().map(t -> t.name()).toList());

            ScriptedLlm llm = new ScriptedLlm();
            llm.replyWith("", new ToolCall("call-1", "mcp_demo_echo", "{\"text\":\"hi\"}"));
            llm.replyWith("done", new ToolCall[0]);

            ToolLoop loop = new ToolLoop(llm, manager::tools);
            ConversationMemory memory = new ConversationMemory();
            String reply = loop.run(memory, "please echo hi");

            assertEquals("done", reply);
            assertEquals(2, llm.requests.size());
            // second payload carries the assistant tool-call turn and the remote result
            List<ChatMessage> second = llm.requests.get(1);
            assertTrue(second.stream().anyMatch(m ->
                    "tool".equals(m.role()) && m.content().contains("remote says: hi")),
                    "remote tool result must be fed back to the model");
        }
    }

    /** Scripted model: each request consumes the next canned turn. */
    private static final class ScriptedLlm extends StubChatModel {

        final Deque<AssistantTurn> script = new ArrayDeque<>();
        final List<List<ChatMessage>> requests = new ArrayList<>();

        ScriptedLlm() {
            super(new LlmConfig("http://localhost", "key", "model"));
        }

        void replyWith(String content, ToolCall... calls) {
            script.add(new AssistantTurn(content, List.of(calls)));
        }

        @Override
        public AssistantTurn complete(List<ChatMessage> messages, List<ToolSpec> tools) {
            requests.add(List.copyOf(messages));
            return script.removeFirst();
        }

        public String chat(List<ChatMessage> messages) {
            requests.add(List.copyOf(messages));
            return script.removeFirst().content();
        }
    }
}
