package dev.kualu.web;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.kualu.agentscope.AgentScopeChatClient;
import dev.kualu.llm.AgentTool;
import dev.kualu.llm.TokenUsage;
import dev.kualu.llm.client.LlmConfig;
import dev.kualu.web.usage.InMemoryTokenUsageStore;
import dev.kualu.web.usage.TokenUsageStore;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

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

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Multi-agent through the real stack (spec agentscope-migration S2.11, P4.4): the
 * streaming endpoint, {@code ChatService}, the AgentScope client and sub-agent
 * delegation, against a scripted OpenAI-compatible upstream. Checks the wire shape
 * of the {@code agent} and sub-agent {@code tool} SSE events, the turn total in
 * {@code done}, and the per-agent usage rows (V17).
 */
@SpringBootTest(properties = {
        "agent.store=memory",
        "agent.security.jwt-secret=test-secret-test-secret-test-secret-1234",
        "agent.security.users[0].username=alice",
        "agent.security.users[0].password=password123",
        "agent.security.users[0].roles[0]=USER",
        "agent.tools.mcp.enabled=false",
        "llm.base-url=http://localhost",
        "llm.api-key=test",
        "llm.model=test-model"
})
@AutoConfigureMockMvc
class MultiAgentRuntimeTest {

    private static HttpServer upstream;
    private static String baseUrl;
    private static final Queue<String> STREAMS = new ConcurrentLinkedQueue<>();
    private static final List<String> BODIES = new CopyOnWriteArrayList<>();
    /** Calls the fake shell received. */
    private static final List<String> EXEC_CALLS = new CopyOnWriteArrayList<>();

    /** Stands in for the sandbox shell, so the coder is offered. */
    @TestConfiguration
    static class FakeExec {
        @Bean
        AgentTool fakeExecTool() {
            return new AgentTool() {
                @Override public String name() { return "mcp_sandbox_shell"; }
                @Override public String description() { return "Runs a shell command"; }
                @Override public String parametersJson() {
                    return "{\"type\":\"object\",\"properties\":{\"command\":{\"type\":\"string\"}},"
                            + "\"required\":[\"command\"]}";
                }
                @Override public String execute(String argumentsJson) {
                    EXEC_CALLS.add(argumentsJson);
                    return "hello-from-exec";
                }
            };
        }
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private TokenUsageStore usageStore;

    @Autowired
    private MeterRegistry meters;

    @MockitoBean
    private dev.kualu.web.llm.LlmSettingsService llmSettings;

    @BeforeAll
    static void startUpstream() throws IOException {
        upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/", MultiAgentRuntimeTest::handle);
        upstream.start();
        baseUrl = "http://127.0.0.1:" + upstream.getAddress().getPort() + "/v1";
    }

    @AfterAll
    static void stopUpstream() {
        upstream.stop(0);
    }

    @BeforeEach
    void wireLlm() {
        STREAMS.clear();
        BODIES.clear();
        EXEC_CALLS.clear();
        AgentScopeChatClient client = new AgentScopeChatClient(
                new LlmConfig(baseUrl, "test-key", "test-model", Duration.ofSeconds(10)));
        when(llmSettings.clientFor(any(), any(), any())).thenReturn(client);
        when(llmSettings.isConfigured()).thenReturn(true);
    }

    private static void handle(HttpExchange exchange) throws IOException {
        BODIES.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
        String body = STREAMS.poll();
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

    @Test
    void streamedTurnDelegatesToCoderAndReportsItsActivity() throws Exception {
        // 1 orchestrator delegates, 2 coder calls the shell, 3 coder answers, 4 orchestrator replies.
        STREAMS.add(sse(toolCall("call_o1", "delegate_coder", "{\"task\":\"print hello\"}"), usage(100, 10)));
        STREAMS.add(sse(toolCall("call_c1", "mcp_sandbox_shell", "{\"command\":\"echo hello\"}"), usage(50, 5)));
        STREAMS.add(sse(content("## Result\nPrinted hello."), usage(60, 6)));
        STREAMS.add(sse(content("The coder printed hello."), usage(120, 12)));

        String token = login();
        String sessionId = createSession(token);
        String body = readSse(token, sessionId, "{\"content\":\"please print hello\"}");

        // The coder ran with only its prompt, the task and the shell.
        assertThat(EXEC_CALLS).containsExactly("{\"command\":\"echo hello\"}");
        assertThat(BODIES).hasSize(4);
        assertThat(BODIES.get(1)).contains("You are the code agent.").contains("print hello")
                .doesNotContain("please print hello").doesNotContain("delegate_coder");

        List<Sse> events = parse(body);
        List<String> order = events.stream()
                .map(e -> e.name() + (e.data().has("phase") ? ":" + e.data().get("phase").getAsString() : "")
                        + (e.data().has("agentId") ? "@" + e.data().get("agentId").getAsString() : ""))
                .filter(s -> !s.startsWith("delta"))
                .toList();
        assertThat(order).containsExactly(
                "tool:start",            // delegate_coder (orchestrator: no agentId)
                "agent:start@coder",
                "tool:start@coder",      // the shell inside the coder
                "tool:end@coder",
                "agent:end@coder",
                "tool:end",              // delegate_coder returns
                "done");

        JsonObject agentStart = events.stream().filter(e -> e.name().equals("agent")).findFirst().orElseThrow().data();
        JsonObject agentEnd = events.stream().filter(e -> e.name().equals("agent")).reduce((a, b) -> b).orElseThrow().data();
        String runId = agentStart.get("runId").getAsString();
        assertThat(runId).isNotBlank();
        assertThat(agentStart.get("task").getAsString()).isEqualTo("print hello");
        assertThat(agentStart.has("resultPreview")).isFalse();
        assertThat(agentStart.has("error")).isFalse();
        assertThat(agentEnd.get("runId").getAsString()).isEqualTo(runId);
        assertThat(agentEnd.get("resultPreview").getAsString()).isEqualTo("## Result\nPrinted hello.");
        assertThat(agentEnd.has("error")).isFalse();

        List<JsonObject> tools = events.stream().filter(e -> e.name().equals("tool")).map(Sse::data).toList();
        JsonObject delegateStart = tools.get(0);
        assertThat(delegateStart.get("name").getAsString()).isEqualTo("delegate_coder");
        assertThat(delegateStart.has("agentId")).isFalse();
        assertThat(delegateStart.has("runId")).isFalse();
        JsonObject execEnd = tools.get(2);
        assertThat(execEnd.get("name").getAsString()).isEqualTo("mcp_sandbox_shell");
        assertThat(execEnd.get("runId").getAsString()).isEqualTo(runId);
        assertThat(execEnd.get("result").getAsString()).isEqualTo("hello-from-exec");
        assertThat(execEnd.get("error").getAsBoolean()).isFalse();
        assertThat(tools.get(3).get("result").getAsString()).isEqualTo("## Result\nPrinted hello.");

        // done carries the whole turn; the store splits it by agent.
        JsonObject done = events.stream().filter(e -> e.name().equals("done")).findFirst().orElseThrow().data();
        assertThat(done.get("reply").getAsString()).isEqualTo("The coder printed hello.");
        assertThat(done.getAsJsonObject("usage").get("promptTokens").getAsInt()).isEqualTo(330);
        List<InMemoryTokenUsageStore.Event> rows = ((InMemoryTokenUsageStore) usageStore).events().stream()
                .filter(e -> sessionId.equals(e.sessionId())).toList();
        assertThat(rows).extracting(InMemoryTokenUsageStore.Event::agentId).containsExactly(null, "coder");
        assertThat(rows.get(0).usage()).isEqualTo(new TokenUsage(220, 22, 242, 0, 0));
        assertThat(rows.get(1).usage()).isEqualTo(new TokenUsage(110, 11, 121, 0, 0));

        // The SSE response closes just before the per-turn metrics flush.
        checkShadowInput("MAIN", 220);
        checkShadowInput("CODER", 110);
    }

    private void checkShadowInput(String role, int expected) {
        if (!"shadow".equalsIgnoreCase(System.getenv("AGENT_CONTEXT_TRIAGE_" + role + "_MODE"))) return;
        org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
            var counter = meters.find("agent.triage.tokens").tags("role", role, "kind", "input").counter();
            assertThat(counter).isNotNull();
            assertThat(counter.count()).isEqualTo(expected);
        });
    }

    // ---------------------------------------------------------------- SSE + upstream fixtures

    private record Sse(String name, JsonObject data) {
    }

    private static List<Sse> parse(String body) {
        List<Sse> out = new ArrayList<>();
        for (String block : body.replace("\r", "").split("\n\n")) {
            String name = "message";
            StringBuilder data = new StringBuilder();
            for (String line : block.split("\n")) {
                if (line.startsWith("event:")) {
                    name = line.substring(6).trim();
                } else if (line.startsWith("data:")) {
                    data.append(line.substring(5));
                }
            }
            if (!data.isEmpty()) {
                out.add(new Sse(name, com.google.gson.JsonParser.parseString(data.toString()).getAsJsonObject()));
            }
        }
        return out;
    }

    private static String sse(String... payloads) {
        StringBuilder out = new StringBuilder();
        for (String p : payloads) {
            out.append("data: ").append(p).append("\n\n");
        }
        return out.append("data: [DONE]\n\n").toString();
    }

    private static String content(String text) {
        JsonObject delta = new JsonObject();
        delta.addProperty("content", text);
        return chunk(delta, null);
    }

    private static String toolCall(String id, String name, String arguments) {
        JsonObject function = new JsonObject();
        function.addProperty("name", name);
        function.addProperty("arguments", arguments);
        JsonObject call = new JsonObject();
        call.addProperty("index", 0);
        call.addProperty("id", id);
        call.addProperty("type", "function");
        call.add("function", function);
        JsonArray calls = new JsonArray();
        calls.add(call);
        JsonObject delta = new JsonObject();
        delta.add("tool_calls", calls);
        return chunk(delta, "tool_calls");
    }

    private static String chunk(JsonObject delta, String finishReason) {
        JsonObject choice = new JsonObject();
        choice.addProperty("index", 0);
        choice.add("delta", delta);
        if (finishReason != null) {
            choice.addProperty("finish_reason", finishReason);
        }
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

    // ---------------------------------------------------------------- HTTP helpers

    private String login() throws Exception {
        MvcResult result = mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"alice\",\"password\":\"password123\"}"))
                .andExpect(status().isOk())
                .andReturn();
        return com.jayway.jsonpath.JsonPath.read(result.getResponse().getContentAsString(), "$.token");
    }

    private String createSession(String token) throws Exception {
        MvcResult created = mockMvc.perform(post("/api/v1/sessions")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isCreated())
                .andReturn();
        return com.jayway.jsonpath.JsonPath.read(created.getResponse().getContentAsString(), "$.id");
    }

    private String readSse(String token, String sessionId, String jsonBody) throws Exception {
        MvcResult mvcResult = mockMvc.perform(post("/api/v1/sessions/" + sessionId + "/messages/stream")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .accept(MediaType.TEXT_EVENT_STREAM)
                        .content(jsonBody))
                .andExpect(request().asyncStarted())
                .andReturn();
        mvcResult.getAsyncResult(30_000);
        MockHttpServletResponse response = mvcResult.getResponse();
        assertThat(response.getStatus()).isEqualTo(200);
        return response.getContentAsString(StandardCharsets.UTF_8);
    }
}
