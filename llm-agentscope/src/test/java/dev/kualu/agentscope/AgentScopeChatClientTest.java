package dev.kualu.agentscope;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.kualu.llm.AgentTool;
import dev.kualu.llm.AssistantTurn;
import dev.kualu.llm.ChatMessage;
import dev.kualu.llm.LlmException;
import dev.kualu.llm.ToolSpec;
import dev.kualu.llm.client.IdleWatchdog;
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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P0 spike: {@link AgentScopeChatClient} against a scripted OpenAI-compatible upstream.
 * Each test maps to a go criterion in docs/compose/spec/agentscope-migration.md.
 */
class AgentScopeChatClientTest {

    /** One scripted upstream reply; consumed in order, one per request. */
    private interface Reply {
        void write(HttpExchange exchange) throws IOException;
    }

    private HttpServer server;
    private String baseUrl;
    private final Queue<Reply> replies = new ConcurrentLinkedQueue<>();
    private final List<String> bodies = new CopyOnWriteArrayList<>();
    private final List<String> paths = new CopyOnWriteArrayList<>();
    private final AtomicReference<String> auth = new AtomicReference<>();

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            paths.add(exchange.getRequestURI().getPath());
            auth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            bodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            Reply reply = replies.poll();
            if (reply == null) {
                exchange.sendResponseHeaders(500, -1);
                exchange.close();
                return;
            }
            reply.write(exchange);
        });
        server.setExecutor(java.util.concurrent.Executors.newCachedThreadPool());
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    private AgentScopeChatClient client(String path, Duration idle) {
        return new AgentScopeChatClient(new LlmConfig(baseUrl + path, "test-key", "test-model", idle));
    }

    private AgentScopeChatClient client() {
        return client("/v1", Duration.ofSeconds(10));
    }

    private static String sse(String... dataLines) {
        StringBuilder out = new StringBuilder();
        for (String data : dataLines) {
            out.append("data: ").append(data).append("\n\n");
        }
        return out.toString();
    }

    private static Reply stream(String body) {
        return exchange -> {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        };
    }

    private static Reply json(int status, String body) {
        return exchange -> {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        };
    }

    private static String textChunk(String text) {
        return "{\"choices\":[{\"index\":0,\"delta\":{\"content\":\"" + text + "\"}}]}";
    }

    private static final String USAGE_TRAILER =
            "{\"choices\":[],\"usage\":{\"prompt_tokens\":11,\"completion_tokens\":7,\"total_tokens\":18}}";

    // ---- request shape ----------------------------------------------------------------

    @Test
    void request_hitsChatCompletionsUnderTheVersionedRoot_withAuthModelAndUsageOption() {
        replies.add(stream(sse(textChunk("hi"), USAGE_TRAILER, "[DONE]")));

        client().completeStream(List.of(ChatMessage.user("hello")), List.of(), d -> { });

        assertEquals("/v1/chat/completions", paths.getFirst());
        assertEquals("Bearer test-key", auth.get());
        String body = bodies.getFirst();
        assertTrue(body.contains("\"model\":\"test-model\""), body);
        assertTrue(body.contains("\"include_usage\":true"), body);
        assertFalse(body.contains("\"tools\""), "no tools offered -> no tools field: " + body);
    }

    @Test
    void request_unversionedRoot_isNotGivenAV1Segment() {
        replies.add(stream(sse(textChunk("hi"), "[DONE]")));

        client("/compatible-mode", Duration.ofSeconds(10))
                .completeStream(List.of(ChatMessage.user("hello")), List.of(), d -> { });

        assertEquals("/compatible-mode/chat/completions", paths.getFirst());
    }

    @Test
    void request_fullCompletionsUrlAsBase_isNotDuplicated() {
        replies.add(stream(sse(textChunk("hi"), "[DONE]")));

        client("/v4/chat/completions/", Duration.ofSeconds(10))
                .completeStream(List.of(ChatMessage.user("hello")), List.of(), d -> { });

        assertEquals("/v4/chat/completions", paths.getFirst());
    }

    @Test
    void complete_nonStreamed_sendsMaxTokensAndDecodesTextAndUsage() {
        replies.add(json(200, """
                {"choices":[{"index":0,"message":{"role":"assistant","content":"Hello from model"},
                 "finish_reason":"stop"}],
                 "usage":{"prompt_tokens":3,"completion_tokens":4,"total_tokens":7}}
                """));

        AssistantTurn turn = client().complete(List.of(ChatMessage.user("hi")), List.of(), 64);

        assertEquals("Hello from model", turn.content());
        assertNotNull(turn.usage());
        assertEquals(7, turn.usage().totalTokens());
        String body = bodies.getFirst();
        assertTrue(body.contains("\"max_tokens\":64") || body.contains("\"max_completion_tokens\":64"), body);
        assertFalse(body.contains("\"stream\":true"), body);
    }

    @Test
    void request_toolHistory_roundTripsCallsIdsAndRawArguments() {
        replies.add(stream(sse(textChunk("done"), "[DONE]")));
        List<ChatMessage> history = List.of(
                ChatMessage.user("weather?"),
                ChatMessage.assistantToolCalls("", List.of(
                        new dev.kualu.llm.ToolCall("call_1", "weather", "{\"city\":\"杭州\",\"days\":2}"))),
                ChatMessage.tool("sunny", "call_1"));
        ToolSpec spec = new ToolSpec("weather", "Weather lookup",
                "{\"type\":\"object\",\"properties\":{\"city\":{\"type\":\"string\"},\"days\":{\"type\":\"integer\",\"minimum\":1}}}");

        client().completeStream(history, List.of(spec), d -> { });

        String body = bodies.getFirst();
        assertTrue(body.contains("\"tool_call_id\":\"call_1\""), body);
        assertTrue(body.contains("\"id\":\"call_1\""), body);
        assertTrue(body.contains("\"name\":\"weather\""), body);
        assertTrue(body.contains("\"minimum\":1"), "integer schema values stay integers: " + body);
        assertTrue(body.contains("days\\\":2") || body.contains("\\\"days\\\":2"), body);
    }

    // ---- criterion 3: deltas forwarded as they arrive ---------------------------------

    @Test
    void stream_forwardsTheFirstDeltaBeforeTheUpstreamFinishes() throws Exception {
        CountDownLatch firstDeltaSeen = new CountDownLatch(1);
        replies.add(exchange -> {
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(sse(textChunk("first")).getBytes(StandardCharsets.UTF_8));
                os.flush();
                // Hold the rest back until the client has surfaced the first delta.
                boolean seen = awaitQuietly(firstDeltaSeen, 5);
                os.write(sse(textChunk(seen ? " second" : " LATE"), "[DONE]").getBytes(StandardCharsets.UTF_8));
            }
        });

        List<String> deltas = new ArrayList<>();
        AssistantTurn turn = client().completeStream(List.of(ChatMessage.user("go")), List.of(), d -> {
            deltas.add(d);
            firstDeltaSeen.countDown();
        });

        assertEquals(List.of("first", " second"), deltas);
        assertEquals("first second", turn.content());
    }

    // ---- criterion 4: usage -------------------------------------------------------------

    @Test
    void stream_usageFromTheTrailingEmptyChoicesChunk() {
        replies.add(stream(sse(textChunk("a"), textChunk("b"), USAGE_TRAILER, "[DONE]")));

        AssistantTurn turn = client().completeStream(List.of(ChatMessage.user("go")), List.of(), d -> { });

        assertNotNull(turn.usage());
        assertEquals(11, turn.usage().promptTokens());
        assertEquals(7, turn.usage().completionTokens());
        assertEquals(18, turn.usage().totalTokens());
    }

    /** Kimi-style: usage inside the finishing choice, no top-level usage (in-house fix 9f1fc98). */
    @Test
    void stream_usageInsideTheFinishingChoice() {
        replies.add(stream(sse(
                textChunk("a"),
                "{\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\","
                        + "\"usage\":{\"prompt_tokens\":5,\"completion_tokens\":2,\"total_tokens\":7}}]}",
                "[DONE]")));

        AssistantTurn turn = client().completeStream(List.of(ChatMessage.user("go")), List.of(), d -> { });

        assertNotNull(turn.usage(), "usage reported only inside the finishing choice was lost");
        assertEquals(7, turn.usage().totalTokens());
    }

    // ---- streamed tool calls ------------------------------------------------------------

    @Test
    void stream_accumulatesToolCallFragmentsAlongsideText() {
        replies.add(stream(sse(
                textChunk("Let me check."),
                "{\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"call_9\",\"type\":\"function\","
                        + "\"function\":{\"name\":\"weather\",\"arguments\":\"{\\\"ci\"}}]}}]}",
                "{\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[{\"index\":0,"
                        + "\"function\":{\"arguments\":\"ty\\\":\\\"杭州\\\"}\"}}]}}]}",
                "{\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"tool_calls\"}]}",
                USAGE_TRAILER,
                "[DONE]")));
        ToolSpec spec = new ToolSpec("weather", "Weather lookup", "{\"type\":\"object\"}");

        List<String> deltas = new ArrayList<>();
        AssistantTurn turn = client().completeStream(List.of(ChatMessage.user("go")), List.of(spec), deltas::add);

        assertEquals("Let me check.", turn.content());
        assertEquals(1, turn.toolCalls().size());
        assertEquals("call_9", turn.toolCalls().getFirst().id());
        assertEquals("weather", turn.toolCalls().getFirst().name());
        assertEquals("{\"city\":\"杭州\"}", turn.toolCalls().getFirst().arguments().replace(" ", ""));
        assertEquals(List.of("Let me check."), deltas, "tool-call fragments never leak into text deltas");
        assertTrue(bodies.getFirst().contains("\"tools\""), bodies.getFirst());
    }

    // ---- criterion 5 + error texts --------------------------------------------------------

    @Test
    void stream_stalledUpstream_failsWithTheFriendlyStallMessage() {
        CountDownLatch release = new CountDownLatch(1);
        replies.add(exchange -> {
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(sse(textChunk("partial")).getBytes(StandardCharsets.UTF_8));
                os.flush();
                awaitQuietly(release, 10);
            } catch (IOException ignored) {
                // client gave up: expected
            }
        });

        try {
            LlmException ex = assertTimeoutPreemptively(Duration.ofSeconds(8), () -> assertThrows(LlmException.class,
                    () -> client("/v1", Duration.ofMillis(700))
                            .completeStream(List.of(ChatMessage.user("go")), List.of(), d -> { })));
            assertEquals(IdleWatchdog.STALL_MESSAGE, ex.getMessage());
        } finally {
            release.countDown();
        }
    }

    @Test
    void stream_httpError_mapsToTheSameUserFacingMessageAndStatus() {
        replies.add(json(401, "{\"error\":{\"message\":\"Incorrect API key provided\",\"type\":\"invalid_request_error\"}}"));

        LlmException ex = assertThrows(LlmException.class,
                () -> client().completeStream(List.of(ChatMessage.user("go")), List.of(), d -> { }));

        assertEquals(401, ex.statusCode());
        assertEquals(dev.kualu.llm.client.LlmErrorMessages.forHttp(401,
                "{\"error\":{\"message\":\"Incorrect API key provided\",\"type\":\"invalid_request_error\"}}"), ex.getMessage());
    }

    @Test
    void stream_rateLimited_isNotRetriedByTheBareModel() {
        replies.add(json(429, "{\"error\":{\"message\":\"slow down\"}}"));
        replies.add(stream(sse(textChunk("should not be reached"), "[DONE]")));

        LlmException ex = assertThrows(LlmException.class,
                () -> client().completeStream(List.of(ChatMessage.user("go")), List.of(), d -> { }));

        assertEquals(429, ex.statusCode());
        assertEquals(1, bodies.size(), "no automatic retry: retry policy stays ours");
    }

    // ---- criterion 6: cancellation closes the upstream ----------------------------------

    @Test
    void failingConsumer_cancelsTheUpstreamConnection() throws Exception {
        CountDownLatch upstreamClosed = new CountDownLatch(1);
        replies.add(exchange -> {
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            OutputStream os = exchange.getResponseBody();
            try {
                // An endless stream: only a client-side cancel ends it.
                for (int i = 0; i < 400; i++) {
                    os.write(sse(textChunk("tick" + i)).getBytes(StandardCharsets.UTF_8));
                    os.flush();
                    Thread.sleep(25);
                }
            } catch (IOException e) {
                upstreamClosed.countDown();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                exchange.close();
            }
        });

        RuntimeException boom = new IllegalStateException("client went away");
        RuntimeException thrown = assertThrows(RuntimeException.class,
                () -> client().completeStream(List.of(ChatMessage.user("go")), List.of(), d -> {
                    throw boom;
                }));

        assertTrue(thrown == boom || thrown.getCause() == boom, "consumer failure propagates: " + thrown);
        assertTrue(upstreamClosed.await(5, TimeUnit.SECONDS),
                "upstream kept streaming after the consumer failed: connection not cancelled");
    }

    // ---- criterion 7: ToolLoop parity over the new client (B1, B2, B5, B7, B8) ----------

    @Test
    void toolLoop_runsAFullToolRoundWithPolicyAndPreambleRequestOnly() {
        replies.add(stream(sse(
                "{\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"call_1\",\"type\":\"function\","
                        + "\"function\":{\"name\":\"echo\",\"arguments\":\"{\\\"text\\\":\\\"ping\\\"}\"}}]}}]}",
                "{\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"tool_calls\"}]}",
                "[DONE]")));
        replies.add(stream(sse(textChunk("echoed: pong"), USAGE_TRAILER, "[DONE]")));

        ConversationMemory memory = new ConversationMemory();
        List<String> deltas = new ArrayList<>();
        String reply = new ToolLoop(client(), () -> List.of(new EchoTool()),
                () -> List.of(ChatMessage.system("【用户记忆】likes tea")))
                .run(memory, "say ping", deltas::add);

        assertEquals("echoed: pong", reply);
        com.google.gson.JsonArray sent = com.google.gson.JsonParser.parseString(bodies.get(0))
                .getAsJsonObject().getAsJsonArray("messages");
        assertEquals("system", sent.get(0).getAsJsonObject().get("role").getAsString());
        assertEquals(ToolLoop.TOOL_POLICY, sent.get(0).getAsJsonObject().get("content").getAsString(),
                "B1: policy leads the request");
        assertEquals("【用户记忆】likes tea", sent.get(1).getAsJsonObject().get("content").getAsString(),
                "B2: preamble follows the policy");
        assertEquals("user", sent.get(2).getAsJsonObject().get("role").getAsString());
        String second = bodies.get(1);
        assertTrue(second.contains("\"tool_call_id\":\"call_1\""), second);
        assertTrue(second.contains("pong"), "tool output fed back: " + second);

        List<ChatMessage> stored = memory.messages();
        assertEquals(List.of("user", "assistant", "tool", "assistant"),
                stored.stream().map(ChatMessage::role).toList(), "B8 commit order; policy/preamble not stored");
        assertNotNull(stored.getLast().usage(), "B9 assistant carries its round's usage");
        assertNull(stored.get(1).usage(), "tool-call round reported no usage");
    }

    @Test
    void toolLoop_midStreamFailure_commitsThePartialTextBeforeRethrowing() {
        replies.add(stream(sse(textChunk("half an ans"))
                + "data: {\"error\":{\"message\":\"upstream exploded\",\"code\":500}}\n\n"));

        ConversationMemory memory = new ConversationMemory();
        assertThrows(RuntimeException.class,
                () -> new ToolLoop(client(), List.of()).run(memory, "hi", d -> { }));

        List<ChatMessage> stored = memory.messages();
        assertEquals("user", stored.getFirst().role());
        assertTrue(stored.stream().anyMatch(m -> "assistant".equals(m.role()) && m.content().contains("half an ans")),
                "B7: partial streamed text is committed: " + stored);
    }

    // ---- helpers ------------------------------------------------------------------------

    private static boolean awaitQuietly(CountDownLatch latch, int seconds) {
        try {
            return latch.await(seconds, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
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
