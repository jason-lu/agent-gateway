package dev.kualu.agentscope;

import com.google.gson.JsonArray;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.kualu.llm.AgentTool;
import dev.kualu.llm.ChatMessage;
import dev.kualu.llm.ToolCall;
import dev.kualu.llm.ToolSpec;
import dev.kualu.llm.client.LlmConfig;
import dev.kualu.llm.memory.ConversationMemory;
import dev.kualu.llm.tools.ToolLoop;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * AgentScope-specific checks on top of {@link ChatModelClientContractTest}: {@link ToolLoop}
 * behaviour (spec B1, B2, B7, B8, B9) running over {@link AgentScopeChatClient}, and
 * mapping details the contract doesn't pin (non-ASCII raw arguments).
 */
class AgentScopeChatClientTest {

    private HttpServer server;
    private String baseUrl;
    private final Queue<String> streams = new ConcurrentLinkedQueue<>();
    private final List<String> bodies = new CopyOnWriteArrayList<>();

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::handle);
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    private void handle(HttpExchange exchange) throws IOException {
        bodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
        String body = streams.poll();
        if (body == null) {
            exchange.sendResponseHeaders(500, -1);
            exchange.close();
            return;
        }
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
        exchange.sendResponseHeaders(200, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }

    private AgentScopeChatClient client() {
        return new AgentScopeChatClient(new LlmConfig(baseUrl, "test-key", "test-model", Duration.ofSeconds(10)));
    }

    private static String sse(String... payloads) {
        StringBuilder out = new StringBuilder();
        for (String p : payloads) {
            out.append("data: ").append(p).append("\n\n");
        }
        return out.toString();
    }

    private static String text(String t) {
        return "{\"choices\":[{\"index\":0,\"delta\":{\"content\":\"" + t + "\"}}]}";
    }

    private static final String USAGE =
            "{\"choices\":[],\"usage\":{\"prompt_tokens\":11,\"completion_tokens\":7,\"total_tokens\":18}}";

    @Test
    void request_nonAsciiRawArgumentsRoundTripVerbatim() {
        streams.add(sse(text("done"), "[DONE]"));

        client().completeStream(List.of(
                ChatMessage.user("weather?"),
                ChatMessage.assistantToolCalls("", List.of(new ToolCall("call_1", "weather", "{\"city\":\"杭州\",\"days\":2}"))),
                ChatMessage.tool("sunny", "call_1")),
                List.of(new ToolSpec("weather", "Weather lookup", "{\"type\":\"object\"}")), d -> { });

        JsonArray messages = JsonParser.parseString(bodies.getFirst()).getAsJsonObject().getAsJsonArray("messages");
        assertEquals("{\"city\":\"杭州\",\"days\":2}", messages.get(1).getAsJsonObject()
                .getAsJsonArray("tool_calls").get(0).getAsJsonObject()
                .getAsJsonObject("function").get("arguments").getAsString());
    }

    @Test
    void toolLoop_fullToolRound_policyAndPreambleAreRequestOnly() {
        streams.add(sse(
                "{\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"call_1\",\"type\":\"function\","
                        + "\"function\":{\"name\":\"echo\",\"arguments\":\"{\\\"text\\\":\\\"ping\\\"}\"}}]}}]}",
                "{\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"tool_calls\"}]}",
                "[DONE]"));
        streams.add(sse(text("echoed: pong"), USAGE, "[DONE]"));

        ConversationMemory memory = new ConversationMemory();
        List<String> deltas = new ArrayList<>();
        String reply = new ToolLoop(client(), () -> List.of(new EchoTool()),
                () -> List.of(ChatMessage.system("【用户记忆】likes tea")))
                .run(memory, "say ping", deltas::add);

        assertEquals("echoed: pong", reply);
        JsonArray sent = JsonParser.parseString(bodies.get(0)).getAsJsonObject().getAsJsonArray("messages");
        assertEquals(ToolLoop.TOOL_POLICY, sent.get(0).getAsJsonObject().get("content").getAsString(), "B1");
        assertEquals("【用户记忆】likes tea", sent.get(1).getAsJsonObject().get("content").getAsString(), "B2");
        assertEquals("user", sent.get(2).getAsJsonObject().get("role").getAsString());
        String second = bodies.get(1);
        assertTrue(second.contains("\"tool_call_id\":\"call_1\""), second);
        assertTrue(second.contains("pong"), "tool output fed back: " + second);

        List<ChatMessage> stored = memory.messages();
        assertEquals(List.of("user", "assistant", "tool", "assistant"),
                stored.stream().map(ChatMessage::role).toList(), "B8 order; policy/preamble never stored");
        assertNotNull(stored.getLast().usage(), "B9: final assistant carries its round's usage");
        assertNull(stored.get(1).usage(), "tool-call round reported no usage");
    }

    @Test
    void toolLoop_midStreamFailure_commitsThePartialTextBeforeRethrowing() {
        streams.add(sse(text("half an ans")) + "data: {\"error\":{\"message\":\"upstream exploded\",\"code\":500}}\n\n");

        ConversationMemory memory = new ConversationMemory();
        assertThrows(RuntimeException.class, () -> new ToolLoop(client(), List.of()).run(memory, "hi", d -> { }));

        List<ChatMessage> stored = memory.messages();
        assertEquals("user", stored.getFirst().role());
        assertTrue(stored.stream().anyMatch(m -> "assistant".equals(m.role()) && m.content().contains("half an ans")),
                "B7: partial streamed text is committed: " + stored);
    }

    private static final class EchoTool implements AgentTool {
        @Override
        public String name() {
            return "echo";
        }

        @Override
        public String description() {
            return "Echoes text back, swapping ping for pong";
        }

        @Override
        public String parametersJson() {
            return "{\"type\":\"object\",\"properties\":{\"text\":{\"type\":\"string\"}},\"required\":[\"text\"]}";
        }

        @Override
        public String execute(String argumentsJson) {
            return argumentsJson.contains("ping") ? "pong" : "?";
        }
    }
}
