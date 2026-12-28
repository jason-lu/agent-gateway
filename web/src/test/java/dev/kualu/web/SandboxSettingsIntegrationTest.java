package dev.kualu.web;

import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** The sandbox switch: who may change what, and what reaches the server side. */
@SpringBootTest(properties = {
        "agent.store=memory",
        "agent.security.jwt-secret=test-secret-test-secret-test-secret-1234",
        "agent.security.users[0].username=alice",
        "agent.security.users[0].password=password123",
        "agent.security.users[0].roles[0]=USER",
        "agent.tools.mcp.config=./no-such-mcp.json"
})
@AutoConfigureMockMvc
class SandboxSettingsIntegrationTest {

    private static final String URL = "/api/v1/settings/sandbox";

    @TempDir
    static Path dir;

    @DynamicPropertySource
    static void sandboxFiles(DynamicPropertyRegistry registry) {
        registry.add("agent.tools.mcp.sandbox-users-file", () -> dir.resolve("users.json").toString());
        registry.add("agent.tools.mcp.sandbox-requests-dir", () -> dir.resolve("requests").toString());
    }

    @Autowired
    private MockMvc mockMvc;

    private String token;

    @BeforeEach
    void freshServerSide() throws Exception {
        Files.createDirectories(dir.resolve("requests"));
        for (Path request : requests()) {
            Files.delete(request);
        }
        users("{}");
        Files.writeString(dir.resolve("status.json"), "{\"max\": 1, \"busy\": [], \"errors\": {}, \"files\": []}");
        String login = mockMvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"alice\",\"password\":\"password123\"}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        token = JsonPath.read(login, "$.token");
    }

    @Test
    void needsALogin() throws Exception {
        mockMvc.perform(get(URL)).andExpect(status().isUnauthorized());
    }

    @Test
    void turningItOnLeavesOneRequestForTheCaller() throws Exception {
        call(get(URL)).andExpect(jsonPath("$.available").value(true)).andExpect(jsonPath("$.state").value("off"));
        // A name in the body is ignored: the request is always for the logged-in user.
        toggle("{\"enabled\":true,\"user\":\"bob\"}").andExpect(status().isAccepted())
                .andExpect(jsonPath("$.state").value("pending"));
        assertThat(requests()).singleElement().satisfies(request ->
                assertThat(Files.readString(request)).isEqualTo("{\"user\":\"alice\",\"action\":\"on\"}"));

        toggle("{\"enabled\":false}").andExpect(status().isConflict());
        call(delete(URL)).andExpect(status().isConflict());
    }

    @Test
    void turningItOffAndDeletingFiles() throws Exception {
        users("{\"alice\": {\"port\": 8901, \"token\": \"secret-token\"}}");
        String body = call(get(URL)).andExpect(jsonPath("$.state").value("on"))
                .andReturn().getResponse().getContentAsString();
        assertThat(body).doesNotContain("secret-token").doesNotContain("8901");
        toggle("{\"enabled\":true}").andExpect(status().isAccepted());
        assertThat(requests()).isEmpty();

        toggle("{\"enabled\":false}").andExpect(status().isAccepted());
        assertThat(Files.readString(requests().get(0))).contains("\"off\"");
        Files.delete(requests().get(0));
        call(delete(URL)).andExpect(status().isAccepted());
        assertThat(Files.readString(requests().get(0))).contains("\"delete\"");
    }

    @Test
    void refusedWhenFullOrWithoutAChoice() throws Exception {
        users("{\"bob\": {\"port\": 8901, \"token\": \"t\"}}");
        call(get(URL)).andExpect(jsonPath("$.full").value(true));
        toggle("{\"enabled\":true}").andExpect(status().isConflict());
        toggle("{}").andExpect(status().isBadRequest());
        assertThat(requests()).isEmpty();
    }

    private ResultActions toggle(String body) throws Exception {
        return call(put(URL).contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private ResultActions call(MockHttpServletRequestBuilder request) throws Exception {
        return mockMvc.perform(request.header("Authorization", "Bearer " + token));
    }

    private static void users(String json) throws IOException {
        Files.writeString(dir.resolve("users.json"), json);
    }

    private static List<Path> requests() throws IOException {
        try (Stream<Path> files = Files.list(dir.resolve("requests"))) {
            return files.toList();
        }
    }
}
