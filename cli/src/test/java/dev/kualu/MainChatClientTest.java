package dev.kualu;

import com.sun.net.httpserver.HttpServer;
import dev.kualu.agentscope.AgentScopeChatClient;
import dev.kualu.agentscope.ChatModelClientFactory;
import dev.kualu.agentscope.TurnLoop;
import dev.kualu.llm.client.ChatModelClient;
import dev.kualu.llm.client.ImageSource;
import dev.kualu.llm.client.LlmConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.io.StringReader;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** CLI chat client wiring (spec P1.5). */
class MainChatClientTest {

    @Test
    void factoryBuildsAnAgentScopeClient() {
        try (ChatModelClientFactory factory = factory()) {
            assertInstanceOf(AgentScopeChatClient.class,
                    factory.create(new LlmConfig("http://test.local/v1", "k", "m")));
        }
    }

    @ParameterizedTest
    @EnumSource(TurnLoop.class)
    void consoleTurn_runsOverTheAgentScopeClient(TurnLoop turnLoop) throws Exception {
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
        try (ChatModelClientFactory factory = factory()) {
            ChatModelClient client = factory.create(new LlmConfig(
                    "http://127.0.0.1:" + server.getAddress().getPort() + "/v1", "k", "test-model",
                    Duration.ofSeconds(10)));
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            new ChatConsole(client, new BufferedReader(new StringReader("hi\n")),
                    new PrintStream(bytes, true, StandardCharsets.UTF_8), true, null, List::of, null, turnLoop,
                    dev.kualu.llm.tools.ToolPermissions.ALLOW_ALL).run();

            String out = bytes.toString(StandardCharsets.UTF_8);
            assertTrue(out.contains("Hello from AgentScope"), out);
            assertTrue(out.contains("test-model"), "status shows the client's config: " + out);
        } finally {
            server.stop(0);
        }
    }

    private static ChatModelClientFactory factory() {
        return new ChatModelClientFactory(ImageSource.passThrough(), Duration.ofSeconds(10));
    }
}
