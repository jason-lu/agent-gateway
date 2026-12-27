package dev.kualu.shellrunner;

import com.google.gson.JsonObject;
import dev.kualu.agentscope.mcp.SdkMcpSessionFactory;
import dev.kualu.mcp.McpCallResult;
import dev.kualu.mcp.McpConnection;
import dev.kualu.mcp.McpRemoteTool;
import dev.kualu.mcp.McpServerConfig;
import dev.kualu.mcp.auth.StaticHeadersAuth;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The MCP side, called by the gateway's own client. No command runs. */
class RunnerServerTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final String TOKEN = "t".repeat(32);

    private final List<String> calls = new CopyOnWriteArrayList<>();
    private RunnerServer server;

    @BeforeEach
    void start() throws Exception {
        server = RunnerServer.start(0, TOKEN, new CommandRunner() {
            @Override
            public String description() {
                return "test shell";
            }

            @Override
            public int defaultTimeoutSeconds() {
                return 60;
            }

            @Override
            public int maxTimeoutSeconds() {
                return 300;
            }

            @Override
            public String run(String command, Integer timeoutSeconds) {
                calls.add(command + "|" + timeoutSeconds);
                return "ran " + command;
            }
        });
    }

    @AfterEach
    void stop() {
        server.close();
    }

    @Test
    void theGatewayClientListsAndCallsTheShell() {
        try (McpConnection session = open(TOKEN)) {
            List<McpRemoteTool> tools = session.listTools(TIMEOUT);
            assertEquals(List.of("shell"), tools.stream().map(McpRemoteTool::name).toList());
            // Longer schemas are held back by the gateway's LazyTools, and coder can't load them.
            assertTrue(tools.getFirst().inputSchema().toString().length() <= 500);

            assertEquals("ran ls", text(call(session, "ls", null)));
            assertEquals("ran echo 你好", text(call(session, "echo 你好", 5)));
            assertEquals(List.of("ls|null", "echo 你好|5"), calls);
        }
    }

    @Test
    void aBlankCommandIsAnErrorAndRunsNothing() {
        try (McpConnection session = open(TOKEN)) {
            assertTrue(call(session, " ", null).error());
            assertTrue(calls.isEmpty());
        }
    }

    @Test
    void aWrongTokenGetsNothing() throws Exception {
        assertThrows(RuntimeException.class, () -> open("x".repeat(32)).close());

        HttpRequest request = HttpRequest.newBuilder(URI.create(url("/mcp")))
                .header("Accept", "application/json, text/event-stream")
                .POST(HttpRequest.BodyPublishers.ofString("""
                        {"jsonrpc":"2.0","id":1,"method":"tools/call",
                         "params":{"name":"shell","arguments":{"command":"ls"}}}"""))
                .build();
        assertEquals(401, HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString()).statusCode());
        assertTrue(calls.isEmpty());
    }

    private McpConnection open(String token) {
        return new SdkMcpSessionFactory().open(McpServerConfig.http("sandbox", url("/mcp"), Map.of()),
                new StaticHeadersAuth(Map.of("Authorization", "Bearer " + token)), TIMEOUT);
    }

    private String url(String path) {
        return "http://127.0.0.1:" + server.port() + path;
    }

    private static McpCallResult call(McpConnection session, String command, Integer timeout) {
        JsonObject arguments = new JsonObject();
        arguments.addProperty("command", command);
        if (timeout != null) {
            arguments.addProperty("timeout_seconds", timeout);
        }
        return session.callTool("shell", arguments, TIMEOUT);
    }

    private static String text(McpCallResult result) {
        assertFalse(result.error());
        return result.content().get(0).getAsJsonObject().get("text").getAsString();
    }
}
