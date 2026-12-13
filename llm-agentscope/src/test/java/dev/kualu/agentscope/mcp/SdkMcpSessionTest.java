package dev.kualu.agentscope.mcp;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.kualu.llm.AgentTool;
import dev.kualu.mcp.McpCallResult;
import dev.kualu.mcp.McpConnection;
import dev.kualu.mcp.McpConnectionManager;
import dev.kualu.mcp.McpException;
import dev.kualu.mcp.McpRemoteTool;
import dev.kualu.mcp.McpServerConfig;
import dev.kualu.mcp.auth.InMemoryTokenStore;
import dev.kualu.mcp.auth.McpAuth;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link SdkMcpSession} against scripted servers: the behaviour the in-house
 * {@code McpSession} guarantees (spec S2.10), including the shims over the SDK gaps
 * that {@link SdkMcpProbeTest} pins.
 */
class SdkMcpSessionTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(5);
    private final SdkMcpSessionFactory factory = new SdkMcpSessionFactory();

    @Test
    void httpListsAndCallsToolsWithAuthHeaders() throws Exception {
        try (FakeHttpMcpServer server = new FakeHttpMcpServer((method, message, headers) -> null);
             McpConnection session = factory.open(http(server), bearer("token-1"), TIMEOUT)) {
            assertEquals("2025-06-18", session.protocolVersion());
            assertEquals("fake-http-mcp", session.serverName());
            assertEquals(List.of("echo"), names(session.listTools(TIMEOUT)));

            McpCallResult result = session.callTool("echo", args("hi"), TIMEOUT);
            assertFalse(result.error());
            assertEquals("echo: {\"text\":\"hi\"}",
                    result.content().get(0).getAsJsonObject().get("text").getAsString());
            assertTrue(server.authorizations().stream().allMatch("Bearer token-1"::equals),
                    server.authorizations().toString());
        }
    }

    @Test
    void paginationStopsOnARepeatedCursor() throws Exception {
        try (FakeHttpMcpServer server = new FakeHttpMcpServer((method, message, headers) ->
                "tools/list".equals(method) ? FakeHttpMcpServer.Reply.json(FakeHttpMcpServer.result(message,
                        FakeHttpMcpServer.toolsPage("same", FakeHttpMcpServer.tool("echo")))) : null);
             McpConnection session = factory.open(http(server), McpAuth.none(), TIMEOUT)) {
            assertEquals(2, session.listTools(TIMEOUT).size());
            assertEquals(2, server.count("tools/list"));
        }
    }

    @Test
    void paginationFollowsCursorsAndStopsOnABlankOne() throws Exception {
        try (FakeHttpMcpServer server = new FakeHttpMcpServer((method, message, headers) -> {
            if (!"tools/list".equals(method)) {
                return null;
            }
            JsonObject params = message.getAsJsonObject("params");
            boolean first = params == null || !params.has("cursor");
            return FakeHttpMcpServer.Reply.json(FakeHttpMcpServer.result(message, first
                    ? FakeHttpMcpServer.toolsPage("page-2", FakeHttpMcpServer.tool("a"))
                    : FakeHttpMcpServer.toolsPage("", FakeHttpMcpServer.tool("b"))));
        });
             McpConnection session = factory.open(http(server), McpAuth.none(), TIMEOUT)) {
            assertEquals(List.of("a", "b"), names(session.listTools(TIMEOUT)));
        }
    }

    @Test
    void expiredHttpSessionIsRetriedOnce() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        try (FakeHttpMcpServer server = new FakeHttpMcpServer((method, message, headers) ->
                "tools/call".equals(method) && calls.incrementAndGet() == 1
                        ? FakeHttpMcpServer.Reply.status(404, Map.of())
                        : null);
             McpConnection session = factory.open(http(server), McpAuth.none(), TIMEOUT)) {
            assertFalse(session.callTool("echo", args("again"), TIMEOUT).error());
            assertEquals(2, server.count("initialize"));
            assertEquals(2, server.count("tools/call"));
        }
    }

    @Test
    void unauthorizedRefreshesCredentialsAndRetries() throws Exception {
        AtomicReference<String> token = new AtomicReference<>("stale");
        AtomicReference<Map<String, String>> challengeHeaders = new AtomicReference<>();
        McpAuth auth = new McpAuth() {
            @Override
            public void apply(Map<String, String> headers) {
                headers.put("Authorization", "Bearer " + token.get());
            }

            @Override
            public boolean onUnauthorized(int status, Map<String, String> responseHeaders) {
                challengeHeaders.set(responseHeaders);
                token.set("fresh");
                return true;
            }
        };
        try (FakeHttpMcpServer server = new FakeHttpMcpServer((method, message, headers) ->
                "Bearer fresh".equals(headers.getFirst("Authorization")) ? null
                        : FakeHttpMcpServer.Reply.status(401, Map.of(
                                "WWW-Authenticate", "Bearer resource_metadata=\"https://example.test/prm\"")));
             McpConnection session = factory.open(http(server), auth, TIMEOUT)) {
            assertEquals(List.of("echo"), names(session.listTools(TIMEOUT)));
            String challenge = challengeHeaders.get().entrySet().stream()
                    .filter(entry -> entry.getKey().equalsIgnoreCase("WWW-Authenticate"))
                    .map(Map.Entry::getValue).findFirst().orElse("");
            assertTrue(challenge.contains("resource_metadata"), challengeHeaders.get().toString());
        }
    }

    @Test
    void unauthorizedWithoutRefreshFailsNamingTheStatus() throws Exception {
        try (FakeHttpMcpServer server = new FakeHttpMcpServer((method, message, headers) ->
                FakeHttpMcpServer.Reply.status(403, Map.of()))) {
            McpException failure = assertThrows(McpException.class,
                    () -> factory.open(http(server), McpAuth.none(), TIMEOUT));
            assertTrue(failure.getMessage().contains("403"), failure.getMessage());
            assertEquals(1, server.count("initialize"));
        }
    }

    @Test
    void rawInputSchemaIsKept() throws Exception {
        JsonObject schema = FakeHttpMcpServer.tool("x").getAsJsonObject("inputSchema");
        JsonArray anyOf = new JsonArray();
        JsonObject branch = new JsonObject();
        branch.add("required", new JsonArray());
        anyOf.add(branch);
        schema.add("anyOf", anyOf);
        schema.addProperty("description", "top-level description");
        try (FakeHttpMcpServer server = new FakeHttpMcpServer((method, message, headers) ->
                "tools/list".equals(method) ? FakeHttpMcpServer.Reply.json(FakeHttpMcpServer.result(message,
                        FakeHttpMcpServer.toolsPage(null, FakeHttpMcpServer.tool("x", schema)))) : null);
             McpConnection session = factory.open(http(server), McpAuth.none(), TIMEOUT)) {
            assertEquals(schema, session.listTools(TIMEOUT).get(0).inputSchema());
        }
    }

    @Test
    void callTimeoutIsTheCallersAndTheSessionSurvivesIt() throws Exception {
        try (FakeHttpMcpServer server = new FakeHttpMcpServer((method, message, headers) -> {
            if ("tools/call".equals(method) && "slow".equals(
                    message.getAsJsonObject("params").getAsJsonObject("arguments").get("text").getAsString())) {
                sleep(3000);
            }
            return null;
        });
             McpConnection session = factory.open(http(server), McpAuth.none(), TIMEOUT)) {
            McpException failure = assertThrows(McpException.class,
                    () -> session.callTool("echo", args("slow"), Duration.ofMillis(300)));
            assertTrue(failure.getMessage().contains("timed out"), failure.getMessage());
            assertFalse(session.callTool("echo", args("fast"), TIMEOUT).error());
        }
    }

    @Test
    void insecureRemoteUrlIsRejected() {
        McpServerConfig server = McpServerConfig.http("remote", "http://example.com/mcp", Map.of());
        assertThrows(IllegalArgumentException.class, () -> factory.open(server, McpAuth.none(), TIMEOUT));
    }

    @Test
    void stdioNegotiatesCurrentProtocolAndPassesEnvAndNonAsciiNames() {
        McpServerConfig server = McpServerConfig.stdio("fake", FakeStdioMcpServer.command(),
                Map.of("PROBE_VAR", "probe-value"));
        try (McpConnection session = factory.open(server, McpAuth.none(), TIMEOUT)) {
            assertEquals("2025-06-18", session.protocolVersion());
            assertTrue(names(session.listTools(TIMEOUT)).contains("你好"));
            assertEquals("probe-value", session.callTool("env", args("PROBE_VAR"), TIMEOUT)
                    .content().get(0).getAsJsonObject().get("text").getAsString());
        }
    }

    @Test
    void stdioListChangedReachesTheHandler() throws Exception {
        McpServerConfig server = McpServerConfig.stdio("fake", FakeStdioMcpServer.command(), Map.of());
        try (McpConnection session = factory.open(server, McpAuth.none(), TIMEOUT)) {
            CountDownLatch changed = new CountDownLatch(1);
            session.onToolsChanged(changed::countDown);
            session.callTool("notify", args(""), TIMEOUT);
            assertTrue(changed.await(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void stdioServerExitClosesTheSessionWithoutWaitingOutTheCall() throws Exception {
        McpServerConfig server = McpServerConfig.stdio("fake", FakeStdioMcpServer.command(), Map.of());
        McpConnection session = factory.open(server, McpAuth.none(), TIMEOUT);
        CountDownLatch closed = new CountDownLatch(1);
        session.onClose(closed::countDown);
        long started = System.nanoTime();
        assertThrows(McpException.class, () -> session.callTool("die", args(""), Duration.ofSeconds(30)));
        long elapsedMs = (System.nanoTime() - started) / 1_000_000;
        assertTrue(elapsedMs < 10_000, "failed after " + elapsedMs + "ms");
        assertTrue(closed.await(5, TimeUnit.SECONDS));
        assertFalse(session.isOpen());
    }

    @Test
    void connectionManagerRunsOnTheSdkFactory() throws Exception {
        try (FakeHttpMcpServer server = new FakeHttpMcpServer((method, message, headers) -> null);
             McpConnectionManager manager = new McpConnectionManager(List.of(http(server)), TIMEOUT, TIMEOUT,
                     3000, Duration.ZERO, new InMemoryTokenStore(), factory)) {
            manager.start();
            List<AgentTool> tools = manager.tools();
            assertEquals(1, tools.size());
            assertEquals(Map.of("remote", true), manager.serverStates());
        }
    }

    private static McpServerConfig http(FakeHttpMcpServer server) {
        return McpServerConfig.http("remote", server.url(), Map.of());
    }

    private static McpAuth bearer(String token) {
        return headers -> headers.put("Authorization", "Bearer " + token);
    }

    private static JsonObject args(String text) {
        JsonObject args = new JsonObject();
        args.addProperty("text", text);
        return args;
    }

    private static List<String> names(List<McpRemoteTool> tools) {
        return tools.stream().map(McpRemoteTool::name).toList();
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }
}
