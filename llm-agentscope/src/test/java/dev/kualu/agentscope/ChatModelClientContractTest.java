package dev.kualu.agentscope;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.kualu.llm.AssistantTurn;
import dev.kualu.llm.ChatMessage;
import dev.kualu.llm.LlmException;
import dev.kualu.llm.ToolCall;
import dev.kualu.llm.ToolSpec;
import dev.kualu.llm.client.ChatModelClient;
import dev.kualu.llm.client.ImageSource;
import dev.kualu.llm.client.LlmConfig;
import dev.kualu.llm.client.LlmErrorMessages;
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
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The {@link ChatModelClient} contract. Derived from the removed in-house client's
 * tests (the behaviour the app was built against) plus the cases the AgentScope
 * spike added; kept abstract so a future backend runs the same suite. Asserts what callers rely on — wire shape, parsed turns,
 * user-facing error texts, streaming, usage, stall and cancellation — and leaves
 * internal wording of structural errors to each implementation.
 */
abstract class ChatModelClientContractTest {

    /** Builds the implementation under test. */
    protected abstract ChatModelClient client(LlmConfig config, ImageSource images);

    private HttpServer server;
    private String root;

    private volatile int status = 200;
    private volatile String jsonBody = """
            {"choices":[{"message":{"role":"assistant","content":"Hello from model"}}]}
            """;
    /** When set, the reply is an SSE stream with this body instead of {@link #jsonBody}. */
    private volatile String streamBody;
    /** When set, the server writes {@link #streamBody} then blocks until counted down. */
    private volatile CountDownLatch holdAfterStream;

    private final List<String> bodies = new CopyOnWriteArrayList<>();
    private final AtomicReference<String> path = new AtomicReference<>();
    private final AtomicReference<String> auth = new AtomicReference<>();

    @BeforeEach
    void startUpstream() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::handle);
        server.setExecutor(Executors.newCachedThreadPool());
        server.start();
        root = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void stopUpstream() {
        CountDownLatch hold = holdAfterStream;
        if (hold != null) {
            hold.countDown();
        }
        server.stop(0);
    }

    private void handle(HttpExchange exchange) throws IOException {
        path.set(exchange.getRequestURI().getPath());
        auth.set(exchange.getRequestHeaders().getFirst("Authorization"));
        bodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
        String stream = streamBody;
        if (stream != null && status == 200) {
            byte[] bytes = stream.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            CountDownLatch hold = holdAfterStream;
            exchange.sendResponseHeaders(200, hold != null ? 0 : bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
                os.flush();
                if (hold != null) {
                    await(hold, 15);
                }
            } catch (IOException clientGone) {
                // the client hung up: fine for stall/cancel cases
            }
            return;
        }
        String text = stream != null ? stream : jsonBody;
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }

    // ---- helpers ------------------------------------------------------------------------

    private ChatModelClient client() {
        return client(root + "/v1", Duration.ofSeconds(10));
    }

    private ChatModelClient client(String base, Duration idle) {
        return client(new LlmConfig(base, "test-api-key", "test-model", idle), ImageSource.passThrough());
    }

    private JsonObject lastBody() {
        return JsonParser.parseString(bodies.getLast()).getAsJsonObject();
    }

    private JsonArray sentMessages() {
        return lastBody().getAsJsonArray("messages");
    }

    private static List<ChatMessage> hi() {
        return List.of(ChatMessage.user("hi"));
    }

    private static List<ToolSpec> execTools() {
        return List.of(new ToolSpec("exec", "run a command", "{\"type\":\"object\"}"));
    }

    private static String sse(String... payloads) {
        StringBuilder out = new StringBuilder();
        for (String p : payloads) {
            out.append("data: ").append(p).append("\n\n");
        }
        return out.toString();
    }

    private AssistantTurn stream(List<ChatMessage> messages, List<ToolSpec> tools, List<String> seen) {
        return client().completeStream(messages, tools, seen::add);
    }

    private static boolean await(CountDownLatch latch, int seconds) {
        try {
            return latch.await(seconds, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    // ==== request shape =====================================================================

    @Test
    void request_sendsPathAuthModelAndMessages() {
        AssistantTurn turn = client().complete(List.of(ChatMessage.user("Hi there")), List.of());

        assertEquals("Hello from model", turn.content());
        assertEquals("/v1/chat/completions", path.get());
        assertEquals("Bearer test-api-key", auth.get());
        assertEquals("test-model", lastBody().get("model").getAsString());
        JsonObject first = sentMessages().get(0).getAsJsonObject();
        assertEquals("user", first.get("role").getAsString());
        assertEquals("Hi there", first.get("content").getAsString());
    }

    @Test
    void request_unversionedRoot_appendsOnlyTheCompletionsPath() {
        client(root, Duration.ofSeconds(10)).complete(hi(), List.of());

        assertEquals("/chat/completions", path.get());
    }

    @Test
    void request_fullCompletionsUrl_isNotDuplicated() {
        client(root + "/v1/chat/completions", Duration.ofSeconds(10)).complete(hi(), List.of());

        assertEquals("/v1/chat/completions", path.get());
    }

    @Test
    void request_sendsTheFullHistoryInOrder() {
        client().complete(List.of(
                ChatMessage.system("be brief"),
                ChatMessage.user("Hi"),
                ChatMessage.assistant("Hello"),
                ChatMessage.user("Bye")), List.of());

        JsonArray messages = sentMessages();
        assertEquals(4, messages.size());
        String[][] expected = {{"system", "be brief"}, {"user", "Hi"}, {"assistant", "Hello"}, {"user", "Bye"}};
        for (int i = 0; i < expected.length; i++) {
            JsonObject m = messages.get(i).getAsJsonObject();
            assertEquals(expected[i][0], m.get("role").getAsString(), "role " + i);
            assertEquals(expected[i][1], m.get("content").getAsString(), "content " + i);
        }
    }

    @Test
    void request_imagesSerializeAsMultimodalParts() {
        client().complete(List.of(ChatMessage.user("what is this?",
                List.of("data:image/png;base64,AAAA", "https://example.com/cat.png"))), List.of());

        JsonArray parts = sentMessages().get(0).getAsJsonObject().getAsJsonArray("content");
        assertEquals(3, parts.size());
        assertEquals("text", parts.get(0).getAsJsonObject().get("type").getAsString());
        assertEquals("what is this?", parts.get(0).getAsJsonObject().get("text").getAsString());
        assertEquals("image_url", parts.get(1).getAsJsonObject().get("type").getAsString());
        assertEquals("data:image/png;base64,AAAA",
                parts.get(1).getAsJsonObject().getAsJsonObject("image_url").get("url").getAsString());
        assertEquals("https://example.com/cat.png",
                parts.get(2).getAsJsonObject().getAsJsonObject("image_url").get("url").getAsString());
    }

    @Test
    void request_imagesAreMaterializedThroughTheImageSource() {
        ChatModelClient client = client(new LlmConfig(root + "/v1", "k", "m"),
                image -> image.startsWith("ref:") ? "data:image/png;base64,MAT" : image);

        client.complete(List.of(ChatMessage.user("what is this?",
                List.of("ref:sess/img1", "data:image/png;base64,KEEP"))), List.of());

        JsonArray parts = sentMessages().get(0).getAsJsonObject().getAsJsonArray("content");
        assertEquals("data:image/png;base64,MAT",
                parts.get(1).getAsJsonObject().getAsJsonObject("image_url").get("url").getAsString());
        assertEquals("data:image/png;base64,KEEP",
                parts.get(2).getAsJsonObject().getAsJsonObject("image_url").get("url").getAsString());
    }

    @Test
    void request_imageOnlyMessage_omitsTheBlankTextPart() {
        client().complete(List.of(ChatMessage.user("", List.of("data:image/jpeg;base64,BBBB"))), List.of());

        JsonArray parts = sentMessages().get(0).getAsJsonObject().getAsJsonArray("content");
        assertEquals(1, parts.size());
        assertEquals("image_url", parts.get(0).getAsJsonObject().get("type").getAsString());
    }

    @Test
    void request_toolResultCarriesItsCallIdAndVerbatimContent() {
        client().complete(List.of(
                ChatMessage.user("run ls"),
                ChatMessage.tool("file1\nfile2", "call_abc")), List.of());

        JsonArray messages = sentMessages();
        assertEquals(2, messages.size());
        JsonObject tool = messages.get(1).getAsJsonObject();
        assertEquals("tool", tool.get("role").getAsString());
        assertEquals("file1\nfile2", tool.get("content").getAsString());
        assertEquals("call_abc", tool.get("tool_call_id").getAsString());
        assertFalse(messages.get(0).getAsJsonObject().has("tool_call_id"));
    }

    @Test
    void request_assistantToolCallTurnsAndEmptyToolResultsRoundTrip() {
        jsonBody = """
                {"choices":[{"message":{"role":"assistant","content":"done"}}]}
                """;

        client().complete(List.of(
                ChatMessage.user("run ls"),
                ChatMessage.assistantToolCalls("", List.of(new ToolCall("call_1", "exec", "{\"command\":\"ls\"}"))),
                ChatMessage.tool("", "call_1")), execTools());

        JsonArray messages = sentMessages();
        JsonObject assistant = messages.get(1).getAsJsonObject();
        assertEquals("assistant", assistant.get("role").getAsString());
        JsonObject call = assistant.getAsJsonArray("tool_calls").get(0).getAsJsonObject();
        assertEquals("call_1", call.get("id").getAsString());
        assertEquals("function", call.get("type").getAsString());
        assertEquals("exec", call.getAsJsonObject("function").get("name").getAsString());
        assertEquals("{\"command\":\"ls\"}", call.getAsJsonObject("function").get("arguments").getAsString());

        JsonObject toolResult = messages.get(2).getAsJsonObject();
        assertEquals("tool", toolResult.get("role").getAsString());
        assertEquals("", toolResult.get("content").getAsString());
        assertEquals("call_1", toolResult.get("tool_call_id").getAsString());
    }

    @Test
    void request_toolDefinitionsUseTheFunctionShape() {
        client().complete(List.of(ChatMessage.user("run ls")), List.of(new ToolSpec("exec", "run a command",
                "{\"type\":\"object\",\"properties\":{\"n\":{\"type\":\"integer\",\"minimum\":1}}}")));

        JsonObject tool = lastBody().getAsJsonArray("tools").get(0).getAsJsonObject();
        assertEquals("function", tool.get("type").getAsString());
        JsonObject function = tool.getAsJsonObject("function");
        assertEquals("exec", function.get("name").getAsString());
        assertEquals("run a command", function.get("description").getAsString());
        JsonObject parameters = function.getAsJsonObject("parameters");
        assertEquals("object", parameters.get("type").getAsString());
        assertEquals("1", parameters.getAsJsonObject("properties").getAsJsonObject("n").get("minimum").toString(),
                "integer schema values stay integers");
    }

    @Test
    void request_withoutTools_sendsNoToolsField() {
        client().complete(hi(), List.of());

        assertFalse(lastBody().has("tools"));
    }

    @Test
    void request_maxTokens_sentAsMaxTokensOnlyWhenGiven() {
        client().complete(hi(), List.of());
        assertFalse(lastBody().has("max_tokens"), "uncapped -> provider default");
        assertFalse(lastBody().has("max_completion_tokens"), "uncapped -> provider default");

        client().complete(hi(), List.of(), 123);
        assertEquals(123, lastBody().get("max_tokens").getAsInt());
    }

    @Test
    void request_nonStreamedCall_doesNotAskForAStream() {
        client().complete(hi(), List.of());

        assertFalse(lastBody().has("stream") && lastBody().get("stream").getAsBoolean());
    }

    @Test
    void request_streamedCall_asksForAStreamWithUsage() {
        streamBody = sse("{\"choices\":[{\"delta\":{\"content\":\"hi\"}}]}", "[DONE]");

        client().completeStream(hi(), List.of(), d -> { });

        assertTrue(lastBody().get("stream").getAsBoolean());
        assertTrue(lastBody().getAsJsonObject("stream_options").get("include_usage").getAsBoolean());
    }

    @Test
    void request_emptyOrBlankMessages_areRejectedBeforeSending() {
        assertThrows(LlmException.class, () -> client().complete(List.of(), List.of()));
        assertThrows(LlmException.class, () -> client().complete(List.of(ChatMessage.user(" ")), List.of()));
        assertThrows(LlmException.class, () -> client().completeStream(List.of(ChatMessage.user(" ")), List.of(), d -> { }));
        assertTrue(bodies.isEmpty(), "nothing reaches the upstream");
    }

    // ==== non-streamed responses ============================================================

    @Test
    void complete_decodesEscapedText() {
        jsonBody = """
                {"choices":[{"message":{"content":"line1\\nline2 \\"quoted\\""}}]}
                """;

        assertEquals("line1\nline2 \"quoted\"", client().complete(hi(), List.of()).content());
    }

    @Test
    void complete_parsesToolCalls() {
        jsonBody = """
                {"choices":[{"message":{"role":"assistant","content":null,"tool_calls":[
                  {"id":"call_1","type":"function","function":{"name":"exec","arguments":"{\\"command\\":\\"ls\\"}"}}
                ]}}]}
                """;

        AssistantTurn turn = client().complete(List.of(ChatMessage.user("run ls")), execTools());

        assertEquals("", turn.content());
        assertEquals(1, turn.toolCalls().size());
        assertEquals("call_1", turn.toolCalls().getFirst().id());
        assertEquals("exec", turn.toolCalls().getFirst().name());
        assertEquals("{\"command\":\"ls\"}", turn.toolCalls().getFirst().arguments());
    }

    @Test
    void complete_contentlessWithoutToolCalls_throws() {
        jsonBody = """
                {"choices":[{"message":{"role":"assistant","content":null}}]}
                """;

        assertThrows(LlmException.class, () -> client().complete(hi(), execTools()));
    }

    @Test
    void complete_emptyChoices_throws() {
        jsonBody = "{\"choices\":[]}";

        assertThrows(LlmException.class, () -> client().complete(hi(), List.of()));
    }

    @Test
    void complete_invalidJson_throws() {
        jsonBody = "{\"choices\": [";

        assertThrows(LlmException.class, () -> client().complete(hi(), List.of()));
    }

    @Test
    void complete_decodesUsageIncludingReasoningAndCachedTokens() {
        jsonBody = """
                {"choices":[{"message":{"role":"assistant","content":"hi"}}],
                 "usage":{"prompt_tokens":27,"completion_tokens":23,"total_tokens":50,
                          "completion_tokens_details":{"reasoning_tokens":20},
                          "prompt_tokens_details":{"cached_tokens":5}}}
                """;

        AssistantTurn turn = client().complete(hi(), List.of());

        assertEquals(27, turn.usage().promptTokens());
        assertEquals(23, turn.usage().completionTokens());
        assertEquals(50, turn.usage().totalTokens());
        assertEquals(20, turn.usage().reasoningTokens());
        assertEquals(5, turn.usage().cachedTokens());
    }

    @Test
    void complete_withoutUsage_leavesUsageNull() {
        jsonBody = """
                {"choices":[{"message":{"role":"assistant","content":"hi"}}]}
                """;

        assertNull(client().complete(hi(), List.of()).usage());
    }

    // ==== HTTP errors (user-facing texts) ===================================================

    @Test
    void error_401_carriesStatusUpstreamMessageAndBody() {
        status = 401;
        jsonBody = "{\"error\":{\"message\":\"Invalid API key\",\"type\":\"invalid_request_error\"}}";

        LlmException ex = assertThrows(LlmException.class, () -> client().complete(hi(), List.of()));

        assertEquals(401, ex.statusCode());
        assertTrue(ex.getMessage().contains("Invalid API key"), ex.getMessage());
        assertTrue(ex.getMessage().contains("401"), ex.getMessage());
        assertTrue(ex.responseBody().contains("Invalid API key"), ex.responseBody());
    }

    @Test
    void error_429_saysRateLimited() {
        status = 429;
        jsonBody = "{\"error\":{\"message\":\"Slow down\"}}";

        LlmException ex = assertThrows(LlmException.class, () -> client().complete(hi(), List.of()));

        assertEquals(429, ex.statusCode());
        assertTrue(ex.getMessage().contains("rate limited"), ex.getMessage());
    }

    @Test
    void error_429_isNotRetried() {
        status = 429;
        jsonBody = "{\"error\":{\"message\":\"Slow down\"}}";
        streamBody = null;

        assertThrows(LlmException.class, () -> client().completeStream(hi(), List.of(), d -> { }));

        assertEquals(1, bodies.size(), "retry policy is the caller's, not the client's");
    }

    @Test
    void error_500WithoutJsonBody_carriesTheStatus() {
        status = 500;
        jsonBody = "boom";

        LlmException ex = assertThrows(LlmException.class, () -> client().complete(hi(), List.of()));

        assertEquals(500, ex.statusCode());
        assertTrue(ex.getMessage().contains("500"), ex.getMessage());
    }

    @Test
    void error_onAStreamedCall_carriesStatusAndUpstreamMessage() {
        status = 401;
        jsonBody = "{\"error\":{\"message\":\"Invalid API key\"}}";

        LlmException ex = assertThrows(LlmException.class, () -> client().completeStream(hi(), List.of(), d -> { }));

        assertEquals(401, ex.statusCode());
        assertTrue(ex.getMessage().contains("Invalid API key"), ex.getMessage());
    }

    @Test
    void error_eventInsideTheStream_throwsWithTheUpstreamMessage() {
        streamBody = sse("{\"choices\":[{\"delta\":{\"content\":\"partial\"}}]}",
                "{\"error\":{\"message\":\"model overloaded\"}}", "[DONE]");

        LlmException ex = assertThrows(LlmException.class, () -> client().completeStream(hi(), List.of(), d -> { }));

        assertTrue(ex.getMessage().contains("model overloaded"), ex.getMessage());
    }

    // ==== streaming ===========================================================================

    @Test
    void stream_forwardsDeltasAndReturnsTheFullText() {
        streamBody = sse("{\"choices\":[{\"delta\":{\"content\":\"Hel\"}}]}",
                "{\"choices\":[{\"delta\":{\"content\":\"lo!\"}}]}",
                "{\"choices\":[{\"delta\":{}}]}", "[DONE]");

        List<String> seen = new ArrayList<>();
        AssistantTurn turn = stream(hi(), List.of(), seen);

        assertEquals(List.of("Hel", "lo!"), seen);
        assertEquals("Hello!", turn.content());
    }

    @Test
    void stream_withoutDoneTerminator_stillCompletes() {
        streamBody = sse("{\"choices\":[{\"delta\":{\"content\":\"only\"}}]}");

        List<String> seen = new ArrayList<>();
        assertEquals("only", stream(hi(), List.of(), seen).content());
        assertEquals(List.of("only"), seen);
    }

    @Test
    void stream_forwardsTheFirstDeltaBeforeTheUpstreamFinishes() {
        CountDownLatch firstSeen = new CountDownLatch(1);
        holdAfterStream = firstSeen; // the server holds the stream open until we've seen a delta
        streamBody = sse("{\"choices\":[{\"delta\":{\"content\":\"first\"}}]}");

        assertTimeoutPreemptively(Duration.ofSeconds(10), () -> {
            List<String> seen = new ArrayList<>();
            AssistantTurn turn = client().completeStream(hi(), List.of(), d -> {
                seen.add(d);
                firstSeen.countDown();
            });
            assertEquals(List.of("first"), seen);
            assertEquals("first", turn.content());
        });
    }

    @Test
    void stream_stalledUpstream_failsPromptlyWithTheFriendlyStallMessage() {
        holdAfterStream = new CountDownLatch(1);
        streamBody = sse("{\"choices\":[{\"delta\":{\"content\":\"par\"}}]}");

        List<String> seen = new ArrayList<>();
        long start = System.nanoTime();
        LlmException ex = assertThrows(LlmException.class,
                () -> client(root + "/v1", Duration.ofMillis(600)).completeStream(hi(), List.of(), seen::add));
        long ms = (System.nanoTime() - start) / 1_000_000;

        assertEquals(LlmErrorMessages.STALL_MESSAGE, ex.getMessage());
        assertEquals(List.of("par"), seen);
        assertTrue(ms < 10_000, "stall should abort promptly, took " + ms + "ms");
    }

    @Test
    void stream_idleWatchdogDisabled_completesNormally() {
        streamBody = sse("{\"choices\":[{\"delta\":{\"content\":\"quick\"}}]}", "[DONE]");

        List<String> seen = new ArrayList<>();
        AssistantTurn turn = client(root + "/v1", Duration.ZERO).completeStream(hi(), List.of(), seen::add);

        assertEquals("quick", turn.content());
    }

    @Test
    void stream_consumerFailure_propagatesUnchangedAndCancelsTheUpstream() {
        CountDownLatch upstreamGone = new CountDownLatch(1);
        streamBody = null;
        server.removeContext("/");
        server.createContext("/", exchange -> {
            bodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            OutputStream os = exchange.getResponseBody();
            try {
                for (int i = 0; i < 400; i++) { // ~10 s of ticks; only a cancel ends it early
                    os.write(sse("{\"choices\":[{\"delta\":{\"content\":\"t" + i + "\"}}]}")
                            .getBytes(StandardCharsets.UTF_8));
                    os.flush();
                    Thread.sleep(25);
                }
            } catch (IOException e) {
                upstreamGone.countDown();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                exchange.close();
            }
        });

        RuntimeException boom = new IllegalStateException("SSE client went away");
        RuntimeException thrown = assertThrows(RuntimeException.class,
                () -> client().completeStream(hi(), List.of(), d -> {
                    throw boom;
                }));

        assertSame(boom, thrown, "the caller's own failure is not turned into an LLM error");
        assertTrue(await(upstreamGone, 5), "upstream kept streaming: the call was not cancelled");
    }

    /**
     * The LLM moderator abandons a slow classification with {@code Future.cancel(true)} on
     * a single-thread executor: an interrupted {@code complete} must give the thread back
     * at once (or every later classification queues behind it) and drop the upstream.
     */
    @Test
    void complete_interrupted_returnsPromptlyAndAbortsTheUpstream() throws Exception {
        CountDownLatch requestArrived = new CountDownLatch(1);
        CountDownLatch upstreamGone = new CountDownLatch(1);
        server.removeContext("/");
        server.createContext("/", exchange -> {
            bodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, 0);
            requestArrived.countDown();
            OutputStream os = exchange.getResponseBody();
            try {
                // Leading whitespace keeps the body valid JSON while holding the reply back
                // for ~10 s; only a client-side abort ends it early.
                for (int i = 0; i < 400; i++) {
                    os.write(' ');
                    os.flush();
                    Thread.sleep(25);
                }
            } catch (IOException e) {
                upstreamGone.countDown();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                exchange.close();
            }
        });

        ChatModelClient client = client();
        java.util.concurrent.atomic.AtomicReference<Throwable> outcome = new java.util.concurrent.atomic.AtomicReference<>();
        Thread caller = new Thread(() -> {
            try {
                client.complete(hi(), List.of());
                outcome.set(new AssertionError("complete returned normally after an interrupt"));
            } catch (Throwable t) {
                outcome.set(t);
            }
        }, "contract-interrupt");
        caller.start();
        assertTrue(await(requestArrived, 5), "the request never reached the upstream");

        caller.interrupt();
        caller.join(2000);

        assertFalse(caller.isAlive(), "complete kept blocking after the interrupt");
        assertFalse(outcome.get() instanceof AssertionError, String.valueOf(outcome.get()));
        assertTrue(await(upstreamGone, 5), "the upstream request was not aborted");
    }

    // ==== streamed usage ======================================================================

    @Test
    void streamUsage_fromTheFinalEmptyChoicesChunk() {
        streamBody = sse("{\"choices\":[{\"delta\":{\"content\":\"hi\"}}],\"usage\":null}",
                "{\"choices\":[],\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":5,\"total_tokens\":15}}",
                "[DONE]");

        AssistantTurn turn = stream(hi(), List.of(), new ArrayList<>());

        assertEquals("hi", turn.content());
        assertEquals(10, turn.usage().promptTokens());
        assertEquals(5, turn.usage().completionTokens());
        assertEquals(15, turn.usage().totalTokens());
    }

    @Test
    void streamUsage_kimiStyleInChoiceAndTrailingChunk() {
        String head = "{\"id\":\"cmpl-1\",\"object\":\"chat.completion.chunk\",\"model\":\"kimi-k3.1-pro\",";
        streamBody = sse(
                head + "\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\"\"},\"finish_reason\":null}]}",
                head + "\"choices\":[{\"index\":0,\"delta\":{\"content\":\"你好\"},\"finish_reason\":null}]}",
                head + "\"choices\":[{\"index\":0,\"delta\":{\"content\":\"。\"},\"finish_reason\":null}]}",
                head + "\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\","
                        + "\"usage\":{\"prompt_tokens\":19,\"completion_tokens\":13,\"total_tokens\":32}}]}",
                head + "\"choices\":[],\"usage\":{\"prompt_tokens\":19,\"completion_tokens\":13,\"total_tokens\":32}}",
                "[DONE]");

        List<String> seen = new ArrayList<>();
        AssistantTurn turn = stream(hi(), List.of(), seen);

        assertEquals(List.of("你好", "。"), seen);
        assertEquals("你好。", turn.content());
        assertEquals(32, turn.usage().totalTokens());
    }

    @Test
    void streamUsage_fromInsideTheFinishingChoiceOnly() {
        streamBody = sse("{\"choices\":[{\"index\":0,\"delta\":{\"content\":\"hi\"},\"finish_reason\":null}]}",
                "{\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\","
                        + "\"usage\":{\"prompt_tokens\":19,\"completion_tokens\":13,\"total_tokens\":32}}]}",
                "[DONE]");

        AssistantTurn turn = stream(hi(), List.of(), new ArrayList<>());

        assertEquals(19, turn.usage().promptTokens());
        assertEquals(13, turn.usage().completionTokens());
        assertEquals(32, turn.usage().totalTokens());
    }

    @Test
    void streamUsage_lastReportedWins() {
        streamBody = sse(
                "{\"choices\":[{\"delta\":{\"content\":\"a\"}}],\"usage\":{\"prompt_tokens\":1,\"completion_tokens\":1,\"total_tokens\":2}}",
                "{\"choices\":[{\"delta\":{\"content\":\"b\"}}],\"usage\":{\"prompt_tokens\":1,\"completion_tokens\":2,\"total_tokens\":3}}",
                "[DONE]");

        AssistantTurn turn = stream(hi(), List.of(), new ArrayList<>());

        assertEquals("ab", turn.content());
        assertEquals(2, turn.usage().completionTokens());
        assertEquals(3, turn.usage().totalTokens());
    }

    // ==== streamed tool calls =================================================================

    @Test
    void streamTools_accumulatesFragmentsWithoutLeakingIntoText() {
        streamBody = sse(
                "{\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"call_9\",\"type\":\"function\",\"function\":{\"name\":\"exec\",\"arguments\":\"\"}}]}}]}",
                "{\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"function\":{\"arguments\":\"{\\\"comm\"}}]}}]}",
                "{\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"function\":{\"arguments\":\"and\\\":\\\"ls\\\"}\"}}]}}]}",
                "[DONE]");

        List<String> seen = new ArrayList<>();
        AssistantTurn turn = stream(List.of(ChatMessage.user("run ls")), execTools(), seen);

        assertEquals(List.of(), seen);
        assertEquals(1, turn.toolCalls().size());
        assertEquals("call_9", turn.toolCalls().getFirst().id());
        assertEquals("exec", turn.toolCalls().getFirst().name());
        assertEquals("{\"command\":\"ls\"}", turn.toolCalls().getFirst().arguments());
    }

    @Test
    void streamTools_mixedTextAndToolCallsInOneTurn() {
        streamBody = sse("{\"choices\":[{\"delta\":{\"content\":\"let me look\"}}]}",
                "{\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"call_1\",\"function\":{\"name\":\"exec\",\"arguments\":\"{}\"}}]}}]}",
                "[DONE]");

        List<String> seen = new ArrayList<>();
        AssistantTurn turn = stream(hi(), execTools(), seen);

        assertEquals(List.of("let me look"), seen);
        assertEquals("let me look", turn.content());
        assertEquals(1, turn.toolCalls().size());
    }

    @Test
    void streamTools_callMissingItsId_throws() {
        streamBody = sse("{\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"function\":{\"name\":\"exec\",\"arguments\":\"{}\"}}]}}]}",
                "[DONE]");

        assertThrows(LlmException.class, () -> client().completeStream(hi(), execTools(), d -> { }));
    }
}
