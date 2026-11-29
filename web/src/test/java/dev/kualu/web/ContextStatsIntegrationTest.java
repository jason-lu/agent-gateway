package dev.kualu.web;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The context panel's feed: a per-session token breakdown of what the next
 * request would carry. Sizes only — no content — so the session owner reads it
 * (unlike the ADMIN-only raw log).
 */
@SpringBootTest(properties = {
        "agent.store=memory",
        "agent.security.jwt-secret=test-secret-test-secret-test-secret-1234",
        "agent.security.users[0].username=alice",
        "agent.security.users[0].password=password123",
        "agent.security.users[0].roles[0]=USER"
})
@AutoConfigureMockMvc
class ContextStatsIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Test
    void ownerSeesTheFiveBucketsAndTheirTotal() throws Exception {
        String alice = login("alice");
        String sessionId = createSession(alice);

        var result = mockMvc.perform(get("/api/v1/sessions/" + sessionId + "/context-stats")
                        .header("Authorization", "Bearer " + alice))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.promptTokens").isNumber())
                .andExpect(jsonPath("$.historyTokens").isNumber())
                .andExpect(jsonPath("$.toolCallTokens").isNumber())
                .andExpect(jsonPath("$.skillTokens").isNumber())
                .andExpect(jsonPath("$.mcpTokens").isNumber())
                .andExpect(jsonPath("$.totalTokens").isNumber())
                .andReturn();

        String body = result.getResponse().getContentAsString();
        int total = com.jayway.jsonpath.JsonPath.read(body, "$.totalTokens");
        int sum = (int) com.jayway.jsonpath.JsonPath.read(body, "$.promptTokens")
                + (int) com.jayway.jsonpath.JsonPath.read(body, "$.historyTokens")
                + (int) com.jayway.jsonpath.JsonPath.read(body, "$.toolCallTokens")
                + (int) com.jayway.jsonpath.JsonPath.read(body, "$.skillTokens")
                + (int) com.jayway.jsonpath.JsonPath.read(body, "$.mcpTokens");
        assertThat(total).isEqualTo(sum);
    }

    @Test
    void contextStatsIsDeniedToAnonymousCallers() throws Exception {
        String alice = login("alice");
        String sessionId = createSession(alice);

        mockMvc.perform(get("/api/v1/sessions/" + sessionId + "/context-stats"))
                .andExpect(status().isUnauthorized());
    }

    private String createSession(String token) throws Exception {
        var result = mockMvc.perform(post("/api/v1/sessions")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"systemPrompt\":\"be brief\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        return com.jayway.jsonpath.JsonPath.read(result.getResponse().getContentAsString(), "$.id");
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
