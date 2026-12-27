package dev.kualu.web;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.kualu.agentscope.AgentScopeChatClient;
import dev.kualu.llm.AgentTool;
import dev.kualu.llm.client.LlmConfig;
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
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.result.MockMvcResultMatchers;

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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Permission prompts through the real stack (spec react-agent-turn-loop S2.5): the stream sends
 * the prompt and waits, the answer comes in as a second request, and meanwhile the session can
 * be read. The fake shell has an MCP name but no known server, so it always asks.
 */
@SpringBootTest(properties = {
        "agent.store=memory",
        "agent.security.jwt-secret=test-secret-test-secret-test-secret-1234",
        "agent.security.users[0].username=alice",
        "agent.security.users[0].password=password123",
        "agent.security.users[0].roles[0]=USER",
        "agent.security.users[1].username=bob",
        "agent.security.users[1].password=password123",
        "agent.security.users[1].roles[0]=USER",
        "agent.tools.mcp.enabled=false",
        "llm.turn-loop=react-agent",
        "llm.base-url=http://localhost",
        "llm.api-key=test",
        "llm.model=test-model"
})
@AutoConfigureMockMvc
class PermissionPromptIntegrationTest {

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

    @MockitoBean
    private dev.kualu.web.llm.LlmSettingsService llmSettings;

    @BeforeAll
    static void startUpstream() throws IOException {
        upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/", PermissionPromptIntegrationTest::handle);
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
    void theTurnWaitsForTheOwnersAnswer() throws Exception {
        STREAMS.add(sse(toolCall("c1", "mcp_sandbox_shell", "{\"command\":\"echo hello\"}")));
        STREAMS.add(sse(content("It printed hello.")));
        String alice = login("alice");
        String session = createSession(alice);

        MvcResult stream = startStream(alice, session);
        JsonObject prompt = awaitPrompt(stream);
        JsonObject call = prompt.getAsJsonArray("calls").get(0).getAsJsonObject();
        assertThat(call.get("name").getAsString()).isEqualTo("mcp_sandbox_shell");
        assertThat(call.get("arguments").getAsString()).isEqualTo("{\"command\":\"echo hello\"}");
        assertThat(call.get("alwaysOffered").getAsBoolean()).isFalse();
        assertThat(EXEC_CALLS).isEmpty();

        // The session stays readable, and shows only finished turns.
        long started = System.nanoTime();
        mockMvc.perform(get("/api/v1/sessions/" + session + "/messages").header("Authorization", "Bearer " + alice))
                .andExpect(status().isOk())
                .andExpect(MockMvcResultMatchers.content().json("[]"));
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(5));

        String request = prompt.get("requestId").getAsString();
        assertThat(answer(login("bob"), session, request, "c1", "once")).isEqualTo(404);
        assertThat(answer(alice, session, request, "other", "once")).isEqualTo(400);
        assertThat(answer(alice, session, request, "c1", "maybe")).isEqualTo(400);
        assertThat(EXEC_CALLS).isEmpty();
        assertThat(answer(alice, session, request, "c1", "once")).isEqualTo(204);

        String body = finish(stream);
        assertThat(EXEC_CALLS).containsExactly("{\"command\":\"echo hello\"}");
        assertThat(parse(body).stream().map(Sse::name).filter(name -> !name.equals("delta")).toList())
                .containsExactly("permission", "tool", "tool", "done");
        assertThat(answer(alice, session, request, "c1", "once")).isEqualTo(404);
        mockMvc.perform(get("/api/v1/sessions/" + session + "/messages").header("Authorization", "Bearer " + alice))
                .andExpect(MockMvcResultMatchers.content().json("[{\"role\":\"user\"},{\"content\":\"It printed hello.\"}]"));
    }

    @Test
    void aDeniedDelegationNeverStartsTheSubAgent() throws Exception {
        STREAMS.add(sse(toolCall("c1", "delegate_coder", "{\"task\":\"print hello\"}")));
        STREAMS.add(sse(content("Fine.")));
        String alice = login("alice");
        String session = createSession(alice);

        MvcResult stream = startStream(alice, session);
        JsonObject prompt = awaitPrompt(stream);
        assertThat(prompt.toString()).contains("print hello");
        assertThat(answer(alice, session, prompt.get("requestId").getAsString(), "c1", "deny")).isEqualTo(204);

        String body = finish(stream);
        assertThat(EXEC_CALLS).isEmpty();
        assertThat(BODIES).hasSize(2);
        assertThat(BODIES.get(1)).contains("Permission denied by user");
        assertThat(parse(body).stream().map(Sse::name)).doesNotContain("agent");
    }

    /** One approval covers the sub-agent's own calls. */
    @Test
    void anApprovedDelegationRunsWithoutFurtherPrompts() throws Exception {
        STREAMS.add(sse(toolCall("c1", "delegate_coder", "{\"task\":\"print hello\"}")));
        STREAMS.add(sse(toolCall("c2", "mcp_sandbox_shell", "{\"command\":\"echo hello\"}")));
        STREAMS.add(sse(content("Printed hello.")));
        STREAMS.add(sse(content("Done.")));
        String alice = login("alice");
        String session = createSession(alice);

        MvcResult stream = startStream(alice, session);
        String request = awaitPrompt(stream).get("requestId").getAsString();
        assertThat(answer(alice, session, request, "c1", "once")).isEqualTo(204);

        String body = finish(stream);
        assertThat(EXEC_CALLS).hasSize(1);
        assertThat(parse(body).stream().filter(event -> event.name().equals("permission"))).hasSize(1);
    }

    @Test
    void aRequestThatCannotAskIsDenied() throws Exception {
        STREAMS.add(sse(toolCall("c1", "mcp_sandbox_shell", "{\"command\":\"echo hello\"}")));
        STREAMS.add(sse(content("I could not run it.")));
        String alice = login("alice");
        mockMvc.perform(post("/api/v1/sessions/" + createSession(alice) + "/messages")
                        .header("Authorization", "Bearer " + alice)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"content\":\"please print hello\"}"))
                .andExpect(status().isOk());
        assertThat(EXEC_CALLS).isEmpty();
        assertThat(BODIES.get(1)).contains("can't ask the user");
    }

    private MvcResult startStream(String token, String session) throws Exception {
        return mockMvc.perform(post("/api/v1/sessions/" + session + "/messages/stream")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .accept(MediaType.TEXT_EVENT_STREAM)
                        .content("{\"content\":\"please print hello\"}"))
                .andExpect(request().asyncStarted())
                .andReturn();
    }

    private static JsonObject awaitPrompt(MvcResult stream) throws Exception {
        for (int i = 0; i < 200; i++) {
            String sent = stream.getResponse().getContentAsString(StandardCharsets.UTF_8);
            // Only whole events: the last one may still be being written.
            int end = sent.lastIndexOf("\n\n");
            for (Sse event : end < 0 ? List.<Sse>of() : parse(sent.substring(0, end))) {
                if (event.name().equals("permission")) {
                    return event.data();
                }
            }
            Thread.sleep(50);
        }
        throw new AssertionError("no prompt in: " + stream.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private int answer(String token, String session, String request, String callId, String decision) throws Exception {
        return mockMvc.perform(post("/api/v1/sessions/" + session + "/permissions/" + request)
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"decisions\":[{\"callId\":\"" + callId + "\",\"decision\":\"" + decision + "\"}]}"))
                .andReturn().getResponse().getStatus();
    }

    private static String finish(MvcResult stream) throws Exception {
        stream.getAsyncResult(30_000);
        return stream.getResponse().getContentAsString(StandardCharsets.UTF_8);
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

    // ---------------------------------------------------------------- HTTP helpers

    private String login(String user) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + user + "\",\"password\":\"password123\"}"))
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
}
