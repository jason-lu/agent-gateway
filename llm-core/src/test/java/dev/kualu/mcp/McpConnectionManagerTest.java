package dev.kualu.mcp;

import dev.kualu.llm.AgentTool;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class McpConnectionManagerTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(2);

    @Test
    void connectsAndExposesNamespacedTools() {
        AtomicReference<List<String>> toolNames = new AtomicReference<>(List.of("navigate"));
        List<FakeMcpConnection> created = new CopyOnWriteArrayList<>();
        try (McpConnectionManager manager = manager(created, toolNames,
                List.of(McpServerConfig.stdio("playwright", List.of("cmd"), null)))) {
            manager.start();
            List<AgentTool> tools = manager.tools();
            assertEquals(1, tools.size());
            AgentTool tool = tools.get(0);
            assertEquals("mcp_playwright_navigate", tool.name());
            assertTrue(tool.description().contains("(MCP tool: playwright/navigate)"));
        }
    }

    @Test
    void startAsyncConnectsInTheBackground() {
        AtomicReference<List<String>> toolNames = new AtomicReference<>(List.of("navigate"));
        List<FakeMcpConnection> created = new CopyOnWriteArrayList<>();
        try (McpConnectionManager manager = manager(created, toolNames,
                List.of(McpServerConfig.stdio("playwright", List.of("cmd"), null)))) {
            manager.startAsync();
            assertTrue(manager.awaitInitialConnect(Duration.ofSeconds(5)));
            assertEquals(List.of("mcp_playwright_navigate"), names(manager.tools()));
        }
    }

    @Test
    void aFailedToolsListRecoversOnTheNextRefresh() {
        List<FakeMcpConnection> created = new CopyOnWriteArrayList<>();
        AtomicReference<List<String>> toolNames = new AtomicReference<>(List.of("alpha"));
        try (McpConnectionManager manager = new McpConnectionManager(
                List.of(McpServerConfig.stdio("demo", List.of("cmd"), null)),
                TIMEOUT, TIMEOUT, 1000, Duration.ZERO, null, (server, auth, timeout) -> {
                    FakeMcpConnection connection = new FakeMcpConnection(server.name(), toolNames::get);
                    connection.failToolsList = true;
                    created.add(connection);
                    return connection;
                })) {
            manager.start();
            assertTrue(manager.awaitInitialConnect(Duration.ofSeconds(5)));
            // Session up but the tool list failed: connected in name only.
            assertTrue(manager.tools().isEmpty());
            assertEquals(0, manager.serverToolCounts().get("demo"));

            created.get(0).failToolsList = false;
            created.get(0).toolsChanged();

            assertEquals(List.of("mcp_demo_alpha"), names(manager.tools()));
            assertEquals(1, manager.serverToolCounts().get("demo"));
        }
    }

    @Test
    void toolsRetryDelayBacksOffTowardFiveMinutes() {
        assertEquals(Duration.ofSeconds(15), McpConnectionManager.toolsRetryDelay(1));
        assertEquals(Duration.ofSeconds(30), McpConnectionManager.toolsRetryDelay(2));
        assertEquals(Duration.ofSeconds(60), McpConnectionManager.toolsRetryDelay(3));
        assertEquals(Duration.ofSeconds(240), McpConnectionManager.toolsRetryDelay(5));
        assertEquals(Duration.ofMinutes(5), McpConnectionManager.toolsRetryDelay(9));
        assertEquals(Duration.ofMinutes(5), McpConnectionManager.toolsRetryDelay(50));
    }

    @Test
    void toolCallsRouteToTheServerSession() {
        List<FakeMcpConnection> created = new CopyOnWriteArrayList<>();
        try (McpConnectionManager manager = manager(created, new AtomicReference<>(List.of("echo")),
                List.of(McpServerConfig.stdio("demo", List.of("cmd"), null)))) {
            manager.start();
            String result = manager.tools().get(0).execute("{\"text\":\"hi\"}");
            assertTrue(result.contains("called:echo"));
        }
    }

    @Test
    void listChangedNotificationRefreshesTools() {
        AtomicReference<List<String>> toolNames = new AtomicReference<>(List.of("alpha"));
        List<FakeMcpConnection> created = new CopyOnWriteArrayList<>();
        try (McpConnectionManager manager = manager(created, toolNames,
                List.of(McpServerConfig.stdio("demo", List.of("cmd"), null)))) {
            manager.start();
            assertEquals(List.of("mcp_demo_alpha"), names(manager.tools()));

            toolNames.set(List.of("beta"));
            created.get(0).toolsChanged();

            assertEquals(List.of("mcp_demo_beta"), names(manager.tools()));
        }
    }

    @Test
    void droppedConnectionRemovesToolsUntilReconnect() throws Exception {
        AtomicReference<List<String>> toolNames = new AtomicReference<>(List.of("t"));
        List<FakeMcpConnection> created = new CopyOnWriteArrayList<>();
        try (McpConnectionManager manager = manager(created, toolNames,
                List.of(McpServerConfig.stdio("demo", List.of("cmd"), null)))) {
            manager.start();
            assertEquals(1, manager.tools().size());

            created.get(0).disconnect();
            assertEquals(0, manager.tools().size());

            // first retry fires after 1s of backoff and rebuilds the session
            Thread.sleep(1500);
            assertEquals(List.of("mcp_demo_t"), names(manager.tools()));
        }
    }

    @Test
    void disabledServersAreSkipped() {
        List<FakeMcpConnection> created = new CopyOnWriteArrayList<>();
        McpServerConfig disabled = McpServerConfig.stdio("off", List.of("cmd"), null).withEnabled(false);
        try (McpConnectionManager manager = manager(created, new AtomicReference<>(List.of()), List.of(disabled))) {
            manager.start();
            assertTrue(manager.tools().isEmpty());
            assertTrue(created.isEmpty());
        }
    }

    @Test
    void duplicateServerNamesAreRejected() {
        assertThrows(IllegalArgumentException.class, () -> new McpConnectionManager(
                List.of(McpServerConfig.stdio("demo", List.of("cmd"), null),
                        McpServerConfig.stdio("demo", List.of("cmd"), null)),
                (server, auth, timeout) -> new FakeMcpConnection(server.name(), List::of)));
    }

    @Test
    void backoffGrowsAndIsCapped() {
        assertEquals(Duration.ofSeconds(1), McpConnectionManager.backoff(1));
        assertEquals(Duration.ofSeconds(2), McpConnectionManager.backoff(2));
        assertEquals(Duration.ofSeconds(4), McpConnectionManager.backoff(3));
        assertEquals(Duration.ofMinutes(5), McpConnectionManager.backoff(50));
    }

    private static McpConnectionManager manager(
            List<FakeMcpConnection> created,
            AtomicReference<List<String>> toolNames,
            List<McpServerConfig> servers) {
        return new McpConnectionManager(servers, TIMEOUT, TIMEOUT, 1000, Duration.ZERO, null,
                (server, auth, timeout) -> {
                    FakeMcpConnection connection = new FakeMcpConnection(server.name(), toolNames::get);
                    created.add(connection);
                    return connection;
                });
    }

    private static List<String> names(List<AgentTool> tools) {
        List<String> names = new ArrayList<>();
        for (AgentTool tool : tools) {
            names.add(tool.name());
        }
        return names;
    }
}
