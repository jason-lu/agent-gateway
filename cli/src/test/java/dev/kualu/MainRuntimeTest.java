package dev.kualu;

import com.sun.net.httpserver.HttpServer;
import dev.kualu.agentscope.AgentScopeChatClient;
import dev.kualu.agentscope.ChatModelClientFactory;
import dev.kualu.agentscope.LlmRuntime;
import dev.kualu.llm.client.ChatModelClient;
import dev.kualu.llm.client.ImageSource;
import dev.kualu.llm.client.LlmClient;
import dev.kualu.llm.client.LlmConfig;
import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.io.StringReader;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** CLI wiring for {@code AGENT_RUNTIME} (spec P1.5). */
class MainRuntimeTest {

    @Test
    void unsetEverywhere_isAgentScope() {
        assertEquals(LlmRuntime.AGENTSCOPE, Main.runtime(null, Map.of()));
        assertEquals(LlmRuntime.AGENTSCOPE, Main.runtime("  ", Map.of("AGENT_RUNTIME", "")));
        assertEquals(LlmRuntime.AGENTSCOPE, Main.runtime("AGENT_MCP_RUNTIME", null, Map.of()));
    }

    @Test
    void dotenvApplies_whenTheProcessEnvIsUnset() {
        assertEquals(LlmRuntime.LEGACY, Main.runtime(null, Map.of("AGENT_RUNTIME", "legacy")));
    }

    @Test
    void mcpRuntimeReadsItsOwnKey_independentOfTheChatRuntime() {
        Map<String, String> dotenv = Map.of("AGENT_RUNTIME", "legacy");
        assertEquals(LlmRuntime.AGENTSCOPE, Main.runtime("AGENT_MCP_RUNTIME", null, dotenv));
        assertEquals(LlmRuntime.LEGACY,
                Main.runtime("AGENT_MCP_RUNTIME", null, Map.of("AGENT_MCP_RUNTIME", "legacy")));
    }

    @Test
    void processEnvWinsOverDotenv() {
        assertEquals(LlmRuntime.LEGACY, Main.runtime("legacy", Map.of("AGENT_RUNTIME", "agentscope")));
        assertEquals(LlmRuntime.AGENTSCOPE, Main.runtime("AGENTSCOPE", Map.of("AGENT_RUNTIME", "legacy")));
    }

    @Test
    void unknownValue_isRejectedWithTheAcceptedValues() {
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> Main.runtime(null, Map.of("AGENT_RUNTIME", "langchain")));
        assertTrue(ex.getMessage().contains("legacy, agentscope"), ex.getMessage());
    }

    @Test
    void factoryBuildsTheSelectedClient() {
        LlmConfig config = new LlmConfig("http://test.local/v1", "k", "m");
        try (var legacy = factory(LlmRuntime.LEGACY); var agentscope = factory(LlmRuntime.AGENTSCOPE)) {
            assertInstanceOf(LlmClient.class, legacy.create(config));
            assertInstanceOf(AgentScopeChatClient.class, agentscope.create(config));
        }
    }

    @Test
    void consoleTurn_runsOverTheAgentScopeClient() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> {
            ex.getRequestBody().readAllBytes();
            byte[] body = ("data: {\"choices\":[{\"delta\":{\"content\":\"Hello \"}}]}\n\n"
                    + "data: {\"choices\":[{\"delta\":{\"content\":\"from AgentScope\"}}]}\n\n"
                    + "data: [DONE]\n\n").getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "text/event-stream");
            ex.sendResponseHeaders(200, body.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(body);
            }
        });
        server.start();
        try (ChatModelClientFactory factory = factory(LlmRuntime.AGENTSCOPE)) {
            ChatModelClient client = factory.create(new LlmConfig(
                    "http://127.0.0.1:" + server.getAddress().getPort() + "/v1", "k", "test-model",
                    Duration.ofSeconds(10)));
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            new ChatConsole(client, new BufferedReader(new StringReader("hi\n")),
                    new PrintStream(bytes, true, StandardCharsets.UTF_8), true).run();

            String out = bytes.toString(StandardCharsets.UTF_8);
            assertTrue(out.contains("Hello from AgentScope"), out);
            assertTrue(out.contains("test-model"), "status shows the client's config: " + out);
        } finally {
            server.stop(0);
        }
    }

    private static ChatModelClientFactory factory(LlmRuntime runtime) {
        return new ChatModelClientFactory(runtime, new dev.kualu.http.HttpClient(), ImageSource.passThrough(),
                Duration.ofSeconds(10));
    }
}
