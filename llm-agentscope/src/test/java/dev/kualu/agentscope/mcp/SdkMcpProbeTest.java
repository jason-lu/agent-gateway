package dev.kualu.agentscope.mcp;

import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport;
import io.modelcontextprotocol.client.transport.ServerParameters;
import io.modelcontextprotocol.client.transport.StdioClientTransport;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.spec.McpSchema;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pins the raw MCP Java SDK 0.17.2 behaviours that {@code SdkMcpSession} works around
 * (spec S2.10 / P2.2). Each test asserts the gap as it is today: when an SDK upgrade makes
 * one fail, the gap is gone and the matching shim can be dropped.
 */
class SdkMcpProbeTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(5);

    @Test
    void listToolsFollowsARepeatedCursorForever() throws Exception {
        try (FakeHttpMcpServer server = new FakeHttpMcpServer((method, message, headers) ->
                "tools/list".equals(method)
                        ? FakeHttpMcpServer.Reply.json(FakeHttpMcpServer.result(message,
                                FakeHttpMcpServer.toolsPage("same-cursor", FakeHttpMcpServer.tool("echo"))))
                        : null)) {
            McpSyncClient client = http(server.url());
            client.initialize();
            CompletableFuture<McpSchema.ListToolsResult> listing = CompletableFuture.supplyAsync(client::listTools);
            assertThrows(TimeoutException.class, () -> listing.get(1500, TimeUnit.MILLISECONDS));
            assertTrue(server.count("tools/list") > 10, "pages requested: " + server.count("tools/list"));
            client.closeGracefully();
        }
    }

    @Test
    void sessionNotFoundFailsTheRequestAndOnlyTheNextOneSucceeds() throws Exception {
        boolean[] expired = {false};
        try (FakeHttpMcpServer server = new FakeHttpMcpServer((method, message, headers) -> {
            if ("tools/call".equals(method) && !expired[0]) {
                expired[0] = true;
                return FakeHttpMcpServer.Reply.status(404, Map.of());
            }
            return null;
        })) {
            McpSyncClient client = http(server.url());
            client.initialize();
            McpSchema.CallToolRequest call = new McpSchema.CallToolRequest("echo", Map.of("text", "hi"));
            Exception failure = assertThrows(Exception.class, () -> client.callTool(call));
            assertTrue(chain(failure).contains("session with server terminated"), chain(failure));
            assertEquals(1, server.count("initialize"), "no re-initialize before the failure surfaced");

            McpSchema.CallToolResult retried = client.callTool(call);
            assertFalse(Boolean.TRUE.equals(retried.isError()));
            assertEquals(2, server.count("initialize"), "the next request re-initialized first");
            client.closeGracefully();
        }
    }

    @Test
    void unauthorizedSurfacesWithoutStatusOrHeaders() throws Exception {
        try (FakeHttpMcpServer server = new FakeHttpMcpServer((method, message, headers) ->
                FakeHttpMcpServer.Reply.status(401, Map.of(
                        "WWW-Authenticate", "Bearer resource_metadata=\"https://example.test/prm\"")))) {
            McpSyncClient client = http(server.url());
            Exception failure = assertThrows(Exception.class, client::initialize);
            String chain = chain(failure);
            assertTrue(chain.contains("Failed to send message: DummyEvent"), chain);
            assertFalse(chain.contains("401"), "the status is not in the error: " + chain);
            assertFalse(chain.contains("resource_metadata"), "the challenge header is not exposed: " + chain);
            client.closeGracefully();
        }
    }

    @Test
    void stdioOffersOnlyTheOldestProtocolVersion() {
        McpSyncClient client = stdio(FakeStdioMcpServer.command());
        assertEquals("2024-11-05", client.initialize().protocolVersion());
        client.closeGracefully();
    }

    @Test
    void inputSchemaDropsTopLevelKeywordsOutsideTheSdkRecord() throws Exception {
        com.google.gson.JsonObject schema = FakeHttpMcpServer.tool("x").getAsJsonObject("inputSchema");
        schema.addProperty("description", "top-level description");
        com.google.gson.JsonArray anyOf = new com.google.gson.JsonArray();
        com.google.gson.JsonObject branch = new com.google.gson.JsonObject();
        com.google.gson.JsonArray required = new com.google.gson.JsonArray();
        required.add("text");
        branch.add("required", required);
        anyOf.add(branch);
        schema.add("anyOf", anyOf);
        try (FakeHttpMcpServer server = new FakeHttpMcpServer((method, message, headers) ->
                "tools/list".equals(method)
                        ? FakeHttpMcpServer.Reply.json(FakeHttpMcpServer.result(message,
                                FakeHttpMcpServer.toolsPage(null, FakeHttpMcpServer.tool("x", schema))))
                        : null)) {
            McpSyncClient client = http(server.url());
            client.initialize();
            McpSchema.JsonSchema parsed = client.listTools().tools().get(0).inputSchema();
            assertTrue(parsed.properties().containsKey("text"));
            assertFalse(parsed.toString().contains("anyOf"), parsed.toString());
            assertFalse(parsed.toString().contains("top-level description"), parsed.toString());
            client.closeGracefully();
        }
    }

    @Test
    void stdioNonJsonLineOnStdoutEndsTheConnection() {
        McpSyncClient client = stdio(FakeStdioMcpServer.command("--banner"));
        Exception failure = assertThrows(Exception.class, client::initialize);
        assertTrue(chain(failure).toLowerCase().contains("timeout")
                        || chain(failure).toLowerCase().contains("closed"),
                chain(failure));
        client.closeGracefully();
    }

    @Test
    void stdioServerExitFailsThePendingCallOnlyAfterTheRequestTimeout() {
        McpSyncClient client = stdio(FakeStdioMcpServer.command());
        client.initialize();
        long started = System.nanoTime();
        assertThrows(Exception.class, () ->
                client.callTool(new McpSchema.CallToolRequest("die", Map.of())));
        long elapsedMs = (System.nanoTime() - started) / 1_000_000;
        assertTrue(elapsedMs >= TIMEOUT.toMillis() - 500, "failed after " + elapsedMs + "ms");
        client.closeGracefully();
    }

    @Test
    void stdioPassesEnvAndNonAsciiToolNames() {
        McpSyncClient client = McpClient.sync(new StdioClientTransport(
                        params(FakeStdioMcpServer.command()).env(Map.of("PROBE_VAR", "probe-value")).build(),
                        McpJsonMapper.getDefault()))
                .requestTimeout(TIMEOUT).initializationTimeout(TIMEOUT).build();
        client.initialize();
        McpSchema.CallToolResult result = client.callTool(
                new McpSchema.CallToolRequest("env", Map.of("text", "PROBE_VAR")));
        assertEquals("probe-value", ((McpSchema.TextContent) result.content().get(0)).text());
        assertTrue(client.listTools().tools().stream().anyMatch(tool -> tool.name().equals("你好")));
        client.closeGracefully();
    }

    private static McpSyncClient http(String url) {
        URI uri = URI.create(url);
        HttpClientStreamableHttpTransport transport = HttpClientStreamableHttpTransport
                .builder(uri.getScheme() + "://" + uri.getAuthority())
                .endpoint(uri.getPath())
                .build();
        return McpClient.sync(transport).requestTimeout(TIMEOUT).initializationTimeout(TIMEOUT).build();
    }

    private static McpSyncClient stdio(List<String> command) {
        return McpClient.sync(new StdioClientTransport(params(command).build(), McpJsonMapper.getDefault()))
                .requestTimeout(TIMEOUT).initializationTimeout(TIMEOUT).build();
    }

    private static ServerParameters.Builder params(List<String> command) {
        return ServerParameters.builder(command.get(0)).args(command.subList(1, command.size()));
    }

    /** Class names and messages of the whole cause chain, for assertions on wrapped errors. */
    private static String chain(Throwable failure) {
        StringBuilder text = new StringBuilder();
        for (Throwable t = failure; t != null; t = t.getCause()) {
            text.append(t.getClass().getName()).append(": ").append(t.getMessage()).append(" <- ");
        }
        return text.toString();
    }
}
