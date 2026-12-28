package dev.kualu.web.mcp;

import dev.kualu.mcp.McpServerConfig;
import dev.kualu.web.config.McpProperties;
import dev.kualu.web.tools.InMemoryUserToolEnvStore;
import dev.kualu.web.tools.UserToolEnvStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Composition of stored servers plus the synthesized GitHub one — no network. */
class UserMcpRegistryTest {

    private static UserMcpServerStore storeWith(UserMcpServer... servers) {
        InMemoryUserMcpServerStore store = new InMemoryUserMcpServerStore();
        for (UserMcpServer server : servers) {
            store.save("ada", server);
        }
        return store;
    }

    private static UserToolEnvStore toolEnvWith(String key, String value) {
        InMemoryUserToolEnvStore store = new InMemoryUserToolEnvStore();
        store.save("ada", key, value);
        return store;
    }

    private static UserMcpRegistry registry(UserMcpServerStore store, UserToolEnvStore toolEnv) {
        return registry(store, toolEnv, "");
    }

    private static UserMcpRegistry registry(UserMcpServerStore store, UserToolEnvStore toolEnv, String sandboxFile) {
        return new UserMcpRegistry(store, toolEnv, SandboxDirectory.of(sandboxFile),
                new McpProperties(true, "./mcp.json", 60, 8000, 300, sandboxFile, "", List.of()));
    }

    @Test
    void aTokenWithoutPersonalServersAddsTheSynthesizedGitHub() {
        try (UserMcpRegistry registry = registry(storeWith(), toolEnvWith("GH_TOKEN", "ghp_abc"))) {
            List<UserMcpServer> config = registry.effectiveConfig("ada");

            assertEquals(1, config.size());
            assertEquals("github", config.get(0).name());
            assertEquals("Bearer ghp_abc", config.get(0).headers().get("Authorization"));
        }
    }

    @Test
    void aPersonalGitHubServerSuppressesTheSynthesizedOne() {
        UserMcpServer mine = new UserMcpServer(
                "github", UserMcpServer.TRANSPORT_HTTP, null, List.of(), java.util.Map.of(),
                "https://example.invalid/mcp", java.util.Map.of("Authorization", "Bearer mine"), true);
        try (UserMcpRegistry registry = registry(storeWith(mine), toolEnvWith("GH_TOKEN", "ghp_abc"))) {
            List<UserMcpServer> config = registry.effectiveConfig("ada");

            assertEquals(List.of(mine), config);
        }
    }

    @Test
    void noTokenMeansNoGitHubToolsAtAll() {
        try (UserMcpRegistry registry = registry(storeWith(), toolEnvWith("NPM_TOKEN", "n"))) {
            assertTrue(registry.effectiveConfig("ada").isEmpty());
        }
    }

    @Test
    void storedStdioServersAreSkipped() {
        UserMcpServer old = new UserMcpServer(
                "old", UserMcpServer.TRANSPORT_STDIO, "npx", List.of(), java.util.Map.of(),
                null, java.util.Map.of(), true);
        UserMcpServer remote = new UserMcpServer(
                "remote", UserMcpServer.TRANSPORT_HTTP, null, List.of(), java.util.Map.of(),
                "https://example.invalid/mcp", java.util.Map.of(), true);
        try (UserMcpRegistry registry = registry(storeWith(old, remote), toolEnvWith("NPM_TOKEN", "n"))) {
            assertEquals(List.of(remote), registry.effectiveConfig("ada"));
        }
    }

    @Test
    void onlyListedUsersGetTheirOwnSandbox(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("users.json");
        Files.writeString(file, """
                {"ada": {"port": 8901, "token": "ada-token"}, "bob": {"port": 8902, "token": "bob-token"}}""");
        try (UserMcpRegistry registry = registry(storeWith(), new InMemoryUserToolEnvStore(), file.toString())) {
            McpServerConfig ada = registry.sandboxFor("ada").orElseThrow();
            assertEquals("http://127.0.0.1:8901/mcp", ada.url());
            assertEquals("Bearer ada-token", ada.headers().get("Authorization"));
            assertEquals(Duration.ofSeconds(330), ada.callTimeout());
            assertEquals("http://127.0.0.1:8902/mcp", registry.sandboxFor("bob").orElseThrow().url());
            assertTrue(registry.sandboxFor("eve").isEmpty());

            // Removing a user takes effect without a restart.
            Files.writeString(file, "{}");
            assertTrue(registry.sandboxFor("ada").isEmpty());
        }
    }

    @Test
    void aBrokenSandboxFileMeansNoShell(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("users.json");
        try (UserMcpRegistry registry = registry(storeWith(), new InMemoryUserToolEnvStore(), file.toString())) {
            assertTrue(registry.sandboxFor("ada").isEmpty());
            for (String broken : List.of("", "[]", "{\"ada\": 1}", "{\"ada\": {\"port\": 8901}}",
                    "{\"ada\": {\"port\": 0, \"token\": \"t\"}}")) {
                Files.writeString(file, broken);
                assertTrue(registry.sandboxFor("ada").isEmpty(), broken);
            }
        }
    }

    @Test
    void aPersonalServerNamedSandboxNeverGetsTheToken(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("users.json");
        Files.writeString(file, "{\"ada\": {\"port\": 8901, \"token\": \"t\"}}");
        UserMcpServer mine = new UserMcpServer(
                "sandbox", UserMcpServer.TRANSPORT_HTTP, null, List.of(), java.util.Map.of(),
                "https://example.invalid/mcp", java.util.Map.of(), false);
        try (UserMcpRegistry registry = registry(storeWith(mine), new InMemoryUserToolEnvStore(), file.toString())) {
            assertTrue(registry.sandboxFor("ada").isEmpty());
            assertEquals(List.of(mine), registry.effectiveConfig("ada"));
        }
    }

    @Test
    void whoeverCanTurnOneOnIsOfferedASandbox(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("users.json");
        Files.writeString(file, "{\"bob\": {\"port\": 1, \"token\": \"t\"}}");
        Files.writeString(dir.resolve("status.json"), "{\"max\": 2}");
        SandboxDirectory selfService = SandboxDirectory.of(file.toString(), dir.toString());
        McpProperties properties = new McpProperties(true, "./mcp.json", 60, 8000, 300, "", "", List.of());
        try (UserMcpRegistry registry = new UserMcpRegistry(
                storeWith(), new InMemoryUserToolEnvStore(), selfService, properties)) {
            var offer = registry.toolsFor("ada").tools();
            assertEquals(List.of(OfferSandboxTool.NAME), offer.stream().map(tool -> tool.name()).toList());
            assertTrue(offer.get(0).execute("{}").contains("button"));
            assertTrue(registry.toolsFor("bob").tools().isEmpty());

            Files.writeString(dir.resolve("status.json"), "{\"max\": 1}");
            assertTrue(offer.get(0).execute("{}").contains("taken"));
        }
        UserMcpServer mine = new UserMcpServer(
                "sandbox", UserMcpServer.TRANSPORT_HTTP, null, List.of(), java.util.Map.of(),
                "https://example.invalid/mcp", java.util.Map.of(), false);
        try (UserMcpRegistry hidden = new UserMcpRegistry(
                    storeWith(mine), new InMemoryUserToolEnvStore(), selfService, properties);
                UserMcpRegistry operatorOnly = registry(storeWith(), new InMemoryUserToolEnvStore(), file.toString())) {
            assertTrue(hidden.toolsFor("ada").tools().isEmpty());
            assertTrue(operatorOnly.toolsFor("ada").tools().isEmpty());
        }
    }

    @Test
    void tokenRotationChangesTheEffectiveConfig() {
        UserToolEnvStore toolEnv = toolEnvWith("GH_TOKEN", "old");
        try (UserMcpRegistry registry = registry(storeWith(), toolEnv)) {
            List<UserMcpServer> before = registry.effectiveConfig("ada");
            toolEnv.save("ada", "GH_TOKEN", "new");
            List<UserMcpServer> after = registry.effectiveConfig("ada");

            assertEquals(1, before.size());
            assertEquals(1, after.size());
            assertEquals("Bearer old", before.get(0).headers().get("Authorization"));
            assertEquals("Bearer new", after.get(0).headers().get("Authorization"));
        }
    }
}
