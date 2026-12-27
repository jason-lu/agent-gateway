package dev.kualu.agentscope;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.kualu.llm.AgentEvent;
import dev.kualu.llm.AgentTool;
import dev.kualu.llm.ChatMessage;
import dev.kualu.llm.TokenUsage;
import dev.kualu.llm.ToolEvent;
import dev.kualu.llm.agents.MultiAgentLimits;
import dev.kualu.llm.agents.SubAgentDefinition;
import dev.kualu.llm.agents.SubAgentRegistry;
import dev.kualu.llm.client.ChatModelClient;
import dev.kualu.llm.client.LlmConfig;
import dev.kualu.llm.memory.ConversationMemory;
import dev.kualu.llm.metrics.TurnTimings;
import dev.kualu.llm.tools.ToolLoop;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Sub-agent delegation (spec agentscope-migration S2.11, P4.2) over a scripted
 * OpenAI-compatible upstream: isolation, permission intersection, result handling,
 * usage, limits and cancellation.
 */
class SubAgentDelegationTest {

    private static final String CODER_PROMPT = "You are the test coder.";
    /** Upstream reply that never arrives: the handler parks until the test ends. */
    private static final String HANG = "__hang__";

    private HttpServer server;
    private String baseUrl;
    private final Queue<String> streams = new ConcurrentLinkedQueue<>();
    private final List<String> bodies = new CopyOnWriteArrayList<>();
    private final CountDownLatch release = new CountDownLatch(1);
    private final CountDownLatch requestArrived = new CountDownLatch(1);
    private final CountDownLatch requestAborted = new CountDownLatch(1);

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(java.util.concurrent.Executors.newCachedThreadPool());
        server.createContext("/", this::handle);
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
        TurnTimings.begin();
    }

    @AfterEach
    void tearDown() {
        TurnTimings.clear();
        release.countDown();
        server.stop(0);
    }

    private void handle(HttpExchange exchange) throws IOException {
        bodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
        requestArrived.countDown();
        String body = streams.poll();
        if (body == null) {
            exchange.sendResponseHeaders(500, -1);
            exchange.close();
            return;
        }
        exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
        if (HANG.equals(body)) {
            exchange.sendResponseHeaders(200, 0);
            OutputStream os = exchange.getResponseBody();
            try {
                // Heartbeat comments until the client goes away or the test ends.
                while (!release.await(50, TimeUnit.MILLISECONDS)) {
                    os.write(": ping\n\n".getBytes(StandardCharsets.UTF_8));
                    os.flush();
                }
            } catch (IOException | InterruptedException ex) {
                requestAborted.countDown();
            } finally {
                exchange.close();
            }
            return;
        }
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(200, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }

    // ---------------------------------------------------------------- fixtures

    private static String sse(String... payloads) {
        StringBuilder out = new StringBuilder();
        for (String p : payloads) {
            out.append("data: ").append(p).append("\n\n");
        }
        return out.append("data: [DONE]\n\n").toString();
    }

    private static String content(String t) {
        JsonObject delta = new JsonObject();
        delta.addProperty("content", t);
        JsonObject choice = new JsonObject();
        choice.addProperty("index", 0);
        choice.add("delta", delta);
        JsonArray choices = new JsonArray();
        choices.add(choice);
        JsonObject chunk = new JsonObject();
        chunk.add("choices", choices);
        return chunk.toString();
    }

    private static String toolCall(String id, String name, String arguments) {
        return toolCall(0, id, name, arguments);
    }

    private static String toolCall(int index, String id, String name, String arguments) {
        JsonObject function = new JsonObject();
        function.addProperty("name", name);
        function.addProperty("arguments", arguments);
        JsonObject call = new JsonObject();
        call.addProperty("index", index);
        call.addProperty("id", id);
        call.addProperty("type", "function");
        call.add("function", function);
        JsonArray calls = new JsonArray();
        calls.add(call);
        JsonObject delta = new JsonObject();
        delta.add("tool_calls", calls);
        JsonObject choice = new JsonObject();
        choice.addProperty("index", 0);
        choice.add("delta", delta);
        choice.addProperty("finish_reason", "tool_calls");
        JsonArray choices = new JsonArray();
        choices.add(choice);
        JsonObject chunk = new JsonObject();
        chunk.add("choices", choices);
        return chunk.toString();
    }

    private static String usage(int prompt, int completion) {
        return "{\"choices\":[],\"usage\":{\"prompt_tokens\":" + prompt + ",\"completion_tokens\":" + completion
                + ",\"total_tokens\":" + (prompt + completion) + "}}";
    }

    /** Records its calls; stands in for exec. */
    private static final class FakeTool implements AgentTool {
        final String name;
        final List<String> calls = new CopyOnWriteArrayList<>();

        FakeTool(String name) {
            this.name = name;
        }

        @Override public String name() { return name; }
        @Override public String description() { return "runs " + name; }
        @Override public String parametersJson() {
            return "{\"type\":\"object\",\"properties\":{\"command\":{\"type\":\"string\"}},\"required\":[\"command\"]}";
        }
        @Override public String execute(String argumentsJson) {
            calls.add(argumentsJson);
            return "hello from " + name;
        }
    }

    private AgentScopeChatClient client() {
        return new AgentScopeChatClient(new LlmConfig(baseUrl, "test-key", "test-model", Duration.ofSeconds(10)));
    }

    private static SubAgentDefinition coder(int maxRounds) {
        return new SubAgentDefinition("coder", "Writes and runs code", CODER_PROMPT, "", "", List.of("exec"), maxRounds);
    }

    private static SubAgentDelegation delegation(MultiAgentLimits limits) {
        return new SubAgentDelegation(new SubAgentRegistry(List.of(coder(5))), limits);
    }

    private static AgentTool only(List<AgentTool> tools) {
        assertEquals(1, tools.size(), "one delegate tool");
        return tools.getFirst();
    }

    private static String task(String text) {
        JsonObject args = new JsonObject();
        args.addProperty("task", text);
        return args.toString();
    }

    // ---------------------------------------------------------------- cases

    @Test
    void orchestratorDelegatesAndTheCoderWorksInIsolation() {
        FakeTool exec = new FakeTool("exec");
        FakeTool other = new FakeTool("web_search");
        AgentScopeChatClient client = client();
        List<AgentTool> base = List.of(exec, other);
        List<AgentEvent> agentEvents = new CopyOnWriteArrayList<>();
        List<ToolEvent> toolEvents = new CopyOnWriteArrayList<>();
        List<AgentTool> delegates = delegation(MultiAgentLimits.DEFAULTS).toolsFor(base,
                new SubAgentDelegation.TurnContext("ada", "s1", def -> client, t -> t,
                        agentEvents::add, toolEvents::add));
        AgentTool delegate = only(delegates);
        assertEquals("delegate_coder", delegate.name());

        // 1 orchestrator asks to delegate, 2 coder calls exec, 3 coder answers, 4 orchestrator replies.
        streams.add(sse(toolCall("call_o1", "delegate_coder", task("print hello")), usage(100, 10)));
        streams.add(sse(toolCall("call_c1", "exec", "{\"command\":\"echo hello\"}"), usage(50, 5)));
        streams.add(sse(content("## Result\nPrinted hello."), usage(60, 6)));
        streams.add(sse(content("The coder printed hello."), usage(120, 12)));

        ConversationMemory memory = new ConversationMemory()
                .addSystem("you are the orchestrator")
                .addUser("secret earlier question")
                .addAssistant("secret earlier answer");
        List<AgentTool> all = new java.util.ArrayList<>(base);
        all.addAll(delegates);
        String reply = new ToolLoop(client, () -> all).run(memory, "please print hello", delta -> { });

        assertEquals("The coder printed hello.", reply);
        assertEquals(List.of("{\"command\":\"echo hello\"}"), exec.calls);
        assertTrue(other.calls.isEmpty());

        // The coder's first request: its own prompt and the task, nothing from the session.
        String coderRequest = bodies.get(1);
        assertTrue(coderRequest.contains(CODER_PROMPT), coderRequest);
        assertTrue(coderRequest.contains("print hello"));
        assertFalse(coderRequest.contains("secret earlier"), "no session memory");
        assertFalse(coderRequest.contains("you are the orchestrator"), "no orchestrator prompt");
        JsonArray coderTools = JsonParser.parseString(coderRequest).getAsJsonObject().getAsJsonArray("tools");
        assertEquals(1, coderTools.size(), "only the intersected tool: " + coderTools);
        assertEquals("exec", coderTools.get(0).getAsJsonObject().getAsJsonObject("function").get("name").getAsString());

        // The orchestrator got the coder's final text back as the tool result, without a session id.
        ChatMessage toolResult = memory.messages().stream()
                .filter(m -> "tool".equals(m.role())).findFirst().orElseThrow();
        assertEquals("## Result\nPrinted hello.", toolResult.content());

        // Turn usage includes the coder's rounds, and the coder's share is attributed.
        assertEquals(100 + 50 + 60 + 120, TurnTimings.current().tokenUsage().promptTokens());
        assertEquals(10 + 5 + 6 + 12, TurnTimings.current().tokenUsage().completionTokens());
        assertEquals(Map.of("coder", new TokenUsage(110, 11, 121, 0, 0)), TurnTimings.current().agentTokenUsage());
        assertEquals(120, TurnTimings.current().lastPromptTokens(), "orchestrator context size");

        // Agent events: start then end, same run, with task and result preview.
        assertEquals(2, agentEvents.size(), agentEvents.toString());
        AgentEvent start = agentEvents.get(0);
        AgentEvent end = agentEvents.get(1);
        assertEquals(AgentEvent.Phase.START, start.phase());
        assertEquals("coder", start.agentId());
        assertEquals("print hello", start.task());
        assertEquals(AgentEvent.Phase.END, end.phase());
        assertEquals(start.runId(), end.runId());
        assertEquals("## Result\nPrinted hello.", end.resultPreview());
        assertEquals(null, end.error());

        // The coder's exec call as tool events, attributed to the run.
        assertEquals(2, toolEvents.size(), toolEvents.toString());
        assertEquals(List.of(ToolEvent.Phase.START, ToolEvent.Phase.END),
                toolEvents.stream().map(ToolEvent::phase).toList());
        for (ToolEvent event : toolEvents) {
            assertEquals("exec", event.name());
            assertEquals("call_c1", event.callId());
            assertEquals("coder", event.agentId());
            assertEquals(start.runId(), event.runId());
        }
        assertEquals("hello from exec", toolEvents.get(1).result());
    }

    @Test
    void toolCallsOfOneRoundRunOneAfterAnother() {
        // Two commands of one round share the user's workspace, so they must not overlap.
        AtomicInteger running = new AtomicInteger();
        AtomicInteger peak = new AtomicInteger();
        List<String> order = new CopyOnWriteArrayList<>();
        AgentTool exec = new AgentTool() {
            @Override public String name() { return "exec"; }
            @Override public String description() { return "runs exec"; }
            @Override public String parametersJson() { return "{\"type\":\"object\"}"; }
            @Override public String execute(String argumentsJson) {
                peak.accumulateAndGet(running.incrementAndGet(), Math::max);
                order.add(argumentsJson);
                try {
                    Thread.sleep(200);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                }
                running.decrementAndGet();
                return "ok";
            }
        };
        AgentScopeChatClient client = client();
        AgentTool delegate = only(delegation(MultiAgentLimits.DEFAULTS).toolsFor(List.of(exec),
                new SubAgentDelegation.TurnContext("ada", "s1", def -> client, t -> t, null, null)));
        streams.add(sse(toolCall(0, "call_1", "exec", "{\"command\":\"first\"}"),
                toolCall(1, "call_2", "exec", "{\"command\":\"second\"}")));
        streams.add(sse(content("done")));

        assertEquals("done", delegate.execute(task("run two commands")));

        assertEquals(List.of("{\"command\":\"first\"}", "{\"command\":\"second\"}"), order);
        assertEquals(1, peak.get(), "commands ran at the same time");
    }

    @Test
    void failedDelegationEndsWithAnErrorEvent() {
        AgentScopeChatClient client = client();
        List<AgentEvent> agentEvents = new CopyOnWriteArrayList<>();
        AgentTool delegate = only(delegation(MultiAgentLimits.DEFAULTS).toolsFor(List.of(new FakeTool("exec")),
                new SubAgentDelegation.TurnContext("ada", "s1", def -> client, t -> t, agentEvents::add, null)));

        String result = delegate.execute(task("do it")); // no scripted stream: upstream 500

        assertTrue(result.startsWith("error:"), result);
        assertEquals(2, agentEvents.size());
        assertEquals(result, agentEvents.get(1).error());
        assertEquals(null, agentEvents.get(1).resultPreview());
    }

    @Test
    void undeliverableEventCancelsTheSubAgent() throws Exception {
        AgentScopeChatClient client = client();
        // The client went away: the first sub-agent tool event can't be sent.
        java.util.function.Consumer<ToolEvent> deadClient = event -> {
            throw new IllegalStateException("SSE send failed");
        };
        AgentTool delegate = only(delegation(MultiAgentLimits.DEFAULTS).toolsFor(List.of(new FakeTool("exec")),
                new SubAgentDelegation.TurnContext("ada", "s1", def -> client, t -> t, null, deadClient)));
        streams.add(sse(toolCall("call_c1", "exec", "{\"command\":\"echo hi\"}")));
        streams.add(HANG);

        long start = System.nanoTime();
        String result = delegate.execute(task("long job"));

        assertEquals("error: sub-agent 'coder' was cancelled (client disconnected)", result);
        assertTrue(Duration.ofNanos(System.nanoTime() - start).compareTo(Duration.ofSeconds(10)) < 0);
        // The next model round may or may not have started before the cancel landed;
        // if it did, it must be aborted rather than left running.
        if (bodies.size() > 1) {
            assertTrue(requestAborted.await(5, TimeUnit.SECONDS), "upstream request aborted");
        }
    }

    @Test
    void coderNotOfferedWithoutExecOrAModel() {
        SubAgentDelegation delegation = delegation(MultiAgentLimits.DEFAULTS);
        AgentScopeChatClient client = client();

        assertTrue(delegation.toolsFor(List.of(new FakeTool("web_search")), def -> client, t -> t).isEmpty());

        assertTrue(delegation.toolsFor(List.of(new FakeTool("exec")), def -> null, t -> t).isEmpty());

        SubAgentDelegation off = new SubAgentDelegation(SubAgentRegistry.empty(), MultiAgentLimits.DEFAULTS);
        assertFalse(off.enabled());
        assertTrue(off.toolsFor(List.of(new FakeTool("exec")), def -> client, t -> t).isEmpty());
    }

    @Test
    void resultPassesTheGateAndIsTruncated() {
        AgentScopeChatClient client = client();
        AtomicReference<String> gated = new AtomicReference<>();
        AgentTool delegate = only(delegation(MultiAgentLimits.DEFAULTS).toolsFor(List.of(new FakeTool("exec")),
                def -> client, t -> {
                    gated.set(t);
                    return "x".repeat(SubAgentDelegation.RESULT_LIMIT + 5);
                }));
        streams.add(sse(content("raw coder output")));

        String result = delegate.execute(task("do it"));

        assertEquals("raw coder output", gated.get());
        assertTrue(result.startsWith("x".repeat(SubAgentDelegation.RESULT_LIMIT)));
        assertTrue(result.endsWith("[truncated: 5 more chars]"), result);
    }

    @Test
    void badArgumentsAndUpstreamFailuresComeBackAsErrorText() {
        AgentScopeChatClient client = client();
        AgentTool delegate = only(delegation(MultiAgentLimits.DEFAULTS)
                .toolsFor(List.of(new FakeTool("exec")), def -> client, t -> t));

        assertTrue(delegate.execute("{}").startsWith("error: 'delegate_coder' needs"));
        assertTrue(delegate.execute("{\"task\":\"  \"}").startsWith("error:"));
        assertTrue(delegate.execute("not json").startsWith("error:"));

        // No scripted stream: the upstream answers 500.
        String failed = delegate.execute(task("do it"));
        assertTrue(failed.startsWith("error: sub-agent 'coder' failed"), failed);
    }

    @Test
    void budgetRunningOutCancelsTheSubAgentAndItsUpstreamCall() throws Exception {
        AgentScopeChatClient client = client();
        AgentTool delegate = only(delegation(new MultiAgentLimits(2, 3, Duration.ofMillis(500)))
                .toolsFor(List.of(new FakeTool("exec")), def -> client, t -> t));
        streams.add(HANG);

        long start = System.nanoTime();
        String result = delegate.execute(task("long job"));

        assertEquals("error: sub-agent 'coder' ran out of the turn's time budget", result);
        assertTrue(Duration.ofNanos(System.nanoTime() - start).compareTo(Duration.ofSeconds(5)) < 0);
        assertTrue(requestAborted.await(5, TimeUnit.SECONDS), "upstream request aborted");

        // The budget is per turn: a later delegation in the same turn is refused at once.
        assertTrue(delegate.execute(task("again")).startsWith("error: the time budget"));
    }

    /** The user may take minutes to approve a delegation. */
    @Test
    void waitingBeforeADelegationCostsNoBudget() throws Exception {
        AgentScopeChatClient client = client();
        AgentTool delegate = only(delegation(new MultiAgentLimits(2, 3, Duration.ofMillis(500)))
                .toolsFor(List.of(new FakeTool("exec")), def -> client, t -> t));
        Thread.sleep(700);
        streams.add(HANG);
        assertEquals("error: sub-agent 'coder' ran out of the turn's time budget", delegate.execute(task("job")));
    }

    @Test
    void interruptingTheOrchestratorCancelsTheSubAgent() throws Exception {
        AgentScopeChatClient client = client();
        AgentTool delegate = only(delegation(MultiAgentLimits.DEFAULTS)
                .toolsFor(List.of(new FakeTool("exec")), def -> client, t -> t));
        streams.add(HANG);
        AtomicReference<String> result = new AtomicReference<>();
        AtomicReference<Boolean> interruptKept = new AtomicReference<>();
        Thread worker = Thread.ofVirtual().start(() -> {
            result.set(delegate.execute(task("long job")));
            interruptKept.set(Thread.currentThread().isInterrupted());
        });

        assertTrue(requestArrived.await(5, TimeUnit.SECONDS));
        worker.interrupt();
        worker.join(5000);

        assertEquals("error: sub-agent 'coder' was cancelled", result.get());
        assertTrue(interruptKept.get(), "interrupt status restored");
        assertTrue(requestAborted.await(5, TimeUnit.SECONDS), "upstream request aborted");
    }

    @Test
    void concurrentDelegationsBeyondTheLimitAreRefused() throws Exception {
        AgentScopeChatClient client = client();
        AgentTool delegate = only(delegation(new MultiAgentLimits(2, 1, Duration.ofSeconds(30)))
                .toolsFor(List.of(new FakeTool("exec")), def -> client, t -> t));
        streams.add(HANG);
        Thread first = Thread.ofVirtual().start(() -> delegate.execute(task("first")));
        assertTrue(requestArrived.await(5, TimeUnit.SECONDS));

        assertEquals("error: too many sub-agents running at once; wait for one to finish",
                delegate.execute(task("second")));

        first.interrupt();
        first.join(5000);
    }
}
