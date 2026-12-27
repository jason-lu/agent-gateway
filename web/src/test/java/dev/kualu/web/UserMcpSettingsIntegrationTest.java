package dev.kualu.web;

import dev.kualu.web.mcp.UserMcpServer;
import dev.kualu.web.mcp.UserMcpServerStore;
import dev.kualu.web.permission.ToolGrant;
import dev.kualu.web.permission.ToolGrantStore;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Per-user MCP settings: CRUD, secret masking, and owner isolation. The servers
 * named here are never actually reachable — a failed connection must not fail the API.
 */
@SpringBootTest(properties = {
        "agent.store=memory",
        "agent.security.jwt-secret=test-secret-test-secret-test-secret-1234",
        "agent.security.users[0].username=alice",
        "agent.security.users[0].password=password123",
        "agent.security.users[0].roles[0]=USER",
        "agent.security.users[1].username=bob",
        "agent.security.users[1].password=password123",
        "agent.security.users[1].roles[0]=USER"
})
@AutoConfigureMockMvc
class UserMcpSettingsIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private UserMcpServerStore store;

    @Autowired
    private ToolGrantStore grants;

    @Test
    void listRequiresAuth() throws Exception {
        mockMvc.perform(get("/api/v1/settings/mcp-servers"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void createMasksSecretsAndStoresThem() throws Exception {
        String token = login("alice");
        mockMvc.perform(post("/api/v1/settings/mcp-servers")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"name":"masked-one","transport":"http","url":"http://127.0.0.1:1/mcp",
                                 "headers":{"Authorization":"Bearer s3cret"},
                                 "env":{},"args":[],"enabled":true}
                                """))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.headers.Authorization").value("••••••••"))
                .andExpect(content().string(not(containsString("s3cret"))));

        mockMvc.perform(get("/api/v1/settings/mcp-servers")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(content().string(not(containsString("s3cret"))))
                .andExpect(content().string(containsString("••••••••")));

        // The real value is stored server-side; only the response is masked.
        UserMcpServer saved = store.find("alice", "masked-one").orElseThrow();
        assertThat(saved.headers()).containsEntry("Authorization", "Bearer s3cret");
    }

    @Test
    void createRejectsInsecureRemoteUrls() throws Exception {
        String token = login("alice");
        var result = mockMvc.perform(post("/api/v1/settings/mcp-servers")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"name":"moji_weather","transport":"http","url":"http://mcp.example.com/mcp",
                                 "headers":{},"env":{},"args":[],"enabled":true}
                                """))
                .andExpect(status().isBadRequest())
                .andReturn();
        assertThat(result.getResponse().getContentAsString()).contains("https");
        assertThat(store.find("alice", "moji_weather")).isEmpty();
    }

    @Test
    void stdioServersAreRejected() throws Exception {
        String token = login("alice");
        mockMvc.perform(post("/api/v1/settings/mcp-servers")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"name":"local-one","transport":"stdio","command":"nope","args":[],
                                 "env":{},"headers":{},"enabled":true}
                                """))
                .andExpect(status().isBadRequest());
        assertThat(store.find("alice", "local-one")).isEmpty();
    }

    @Test
    void aStoredStdioServerIsListedAsUnsupportedAndCanOnlyBeDeleted() throws Exception {
        String token = login("alice");
        // A row from before the rule; the API no longer creates these.
        store.save("alice", new UserMcpServer("old-local", UserMcpServer.TRANSPORT_STDIO, "nope",
                List.of(), Map.of(), null, Map.of(), true));

        mockMvc.perform(get("/api/v1/settings/mcp-servers")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[?(@.name=='old-local')].status").value("unsupported"));

        mockMvc.perform(put("/api/v1/settings/mcp-servers/old-local")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"name":"old-local","transport":"stdio","command":"nope","args":[],
                                 "env":{},"headers":{},"enabled":true}
                                """))
                .andExpect(status().isBadRequest());

        mockMvc.perform(delete("/api/v1/settings/mcp-servers/old-local")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isNoContent());
    }

    @Test
    void maskedUpdateKeepsStoredValue() throws Exception {
        String token = login("alice");
        createServer(token, "keep-one", "GITHUB_TOKEN", "original-secret");

        // The mask round-trips: the key is kept, the stored value survives.
        mockMvc.perform(put("/api/v1/settings/mcp-servers/keep-one")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"name":"keep-one","transport":"http","url":"http://127.0.0.1:1/mcp","args":[],
                                 "env":{},"headers":{"GITHUB_TOKEN":"••••••••"},"enabled":true}
                                """))
                .andExpect(status().isOk());
        assertThat(store.find("alice", "keep-one").orElseThrow().headers())
                .containsEntry("GITHUB_TOKEN", "original-secret");

        // A masked value for a key that was never stored must not be accepted.
        mockMvc.perform(put("/api/v1/settings/mcp-servers/keep-one")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"name":"keep-one","transport":"http","url":"http://127.0.0.1:1/mcp","args":[],
                                 "env":{},"headers":{"NEVER_STORED":"••••••••"},"enabled":true}
                                """))
                .andExpect(status().isBadRequest());
    }

    /** The user said yes to the old server, not to whatever the name points at now. */
    @Test
    void changingAServerForgetsItsPermissions() throws Exception {
        String token = login("alice");
        createServer(token, "allowed-one", "TOKEN", "v");
        grants.add("alice", new ToolGrant(ToolGrant.Scope.OWN, "allowed-one", "tools/run"));
        grants.add("alice", new ToolGrant(ToolGrant.Scope.SHARED, "allowed-one", "tools/run"));

        mockMvc.perform(put("/api/v1/settings/mcp-servers/allowed-one")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"name":"allowed-one","transport":"http","url":"http://127.0.0.1:2/mcp","args":[],
                                 "env":{},"headers":{},"enabled":true}
                                """))
                .andExpect(status().isOk());

        mockMvc.perform(get("/api/v1/settings/tool-permissions").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(1)))
                .andExpect(jsonPath("$[0].scope").value("shared"));

        for (int expected : new int[] {204, 404}) {
            mockMvc.perform(delete("/api/v1/settings/tool-permissions")
                            .param("scope", "shared").param("server", "allowed-one").param("tool", "tools/run")
                            .header("Authorization", "Bearer " + token))
                    .andExpect(status().is(expected));
        }
        mockMvc.perform(get("/api/v1/settings/tool-permissions")).andExpect(status().isUnauthorized());
    }

    @Test
    void emptyValueRemovesKey() throws Exception {
        String token = login("alice");
        mockMvc.perform(post("/api/v1/settings/mcp-servers")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"name":"drop-one","transport":"http","url":"http://127.0.0.1:1/mcp","args":[],
                                 "env":{},"headers":{"KEEP":"v","DROP":"v"},"enabled":true}
                                """))
                .andExpect(status().isCreated());

        mockMvc.perform(put("/api/v1/settings/mcp-servers/drop-one")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"name":"drop-one","transport":"http","url":"http://127.0.0.1:1/mcp","args":[],
                                 "env":{},"headers":{"KEEP":"••••••••","DROP":""},"enabled":true}
                                """))
                .andExpect(status().isOk());

        assertThat(store.find("alice", "drop-one").orElseThrow().headers())
                .containsEntry("KEEP", "v")
                .doesNotContainKey("DROP");
    }

    @Test
    void ownerIsolation() throws Exception {
        String alice = login("alice");
        String bob = login("bob");
        createServer(alice, "private-one", "TOKEN", "alice-only");

        mockMvc.perform(get("/api/v1/settings/mcp-servers")
                        .header("Authorization", "Bearer " + bob))
                .andExpect(jsonPath("$[?(@.name=='private-one')]", hasSize(0)));

        mockMvc.perform(put("/api/v1/settings/mcp-servers/private-one")
                        .header("Authorization", "Bearer " + bob)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"name":"private-one","transport":"http","url":"http://127.0.0.1:1/mcp","args":[],
                                 "env":{},"headers":{},"enabled":true}
                                """))
                .andExpect(status().isNotFound());

        mockMvc.perform(delete("/api/v1/settings/mcp-servers/private-one")
                        .header("Authorization", "Bearer " + bob))
                .andExpect(status().isNotFound());
    }

    @Test
    void deleteAndDuplicateAndValidation() throws Exception {
        String token = login("alice");
        createServer(token, "lifecycle-one", "TOKEN", "v");

        mockMvc.perform(post("/api/v1/settings/mcp-servers")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"name":"lifecycle-one","transport":"http","url":"http://127.0.0.1:1/mcp","args":[],
                                 "env":{},"headers":{},"enabled":true}
                                """))
                .andExpect(status().isConflict());

        mockMvc.perform(post("/api/v1/settings/mcp-servers")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"name":"bad name!","transport":"http","url":"http://127.0.0.1:1/mcp","args":[],
                                 "env":{},"headers":{},"enabled":true}
                                """))
                .andExpect(status().isBadRequest());

        mockMvc.perform(post("/api/v1/settings/mcp-servers")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"name":"no-url","transport":"http","args":[],
                                 "env":{},"headers":{},"enabled":true}
                                """))
                .andExpect(status().isBadRequest());

        mockMvc.perform(delete("/api/v1/settings/mcp-servers/lifecycle-one")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isNoContent());

        mockMvc.perform(delete("/api/v1/settings/mcp-servers/lifecycle-one")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isNotFound());
    }

    private void createServer(String token, String name, String envKey, String envValue) throws Exception {
        mockMvc.perform(post("/api/v1/settings/mcp-servers")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"name":"%s","transport":"http","url":"http://127.0.0.1:1/mcp","args":[],
                                 "env":{},"headers":{"%s":"%s"},"enabled":true}
                                """.formatted(name, envKey, envValue)))
                .andExpect(status().isCreated());
    }

    private String login(String username) throws Exception {
        var result = mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + username + "\",\"password\":\"password123\"}"))
                .andExpect(status().isOk())
                .andReturn();
        return com.jayway.jsonpath.JsonPath.read(result.getResponse().getContentAsString(), "$.token");
    }
}
