package dev.kualu.web;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.startsWith;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * {@code /api/v1/previews/**}: same auth and path sandbox as downloads, PDFs
 * inline as-is, unsupported types 415, and a converter that cannot run 502 —
 * {@code soffice} points at a command that does not exist, so this runs on
 * machines without LibreOffice. Real conversion is covered by the server smoke.
 */
@SpringBootTest(properties = {
        "agent.store=memory",
        "agent.files.store=local",
        "agent.security.jwt-secret=test-secret-test-secret-test-secret-1234",
        "agent.security.users[0].username=alice",
        "agent.security.users[0].password=password123",
        "agent.security.users[0].roles[0]=USER",
        "agent.files.dir=build/test-preview-files",
        "agent.files.preview.soffice=pa-no-such-soffice",
        "agent.files.preview.cache-dir=build/test-preview-cache"
})
@AutoConfigureMockMvc
class FilePreviewIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @BeforeEach
    void seed() throws IOException {
        Path dir = Files.createDirectories(Path.of("build/test-preview-files/reports"));
        Files.writeString(dir.resolve("q1.pdf"), "%PDF-1.7 fake", StandardCharsets.UTF_8);
        Files.writeString(dir.resolve("q1.docx"), "fake-docx", StandardCharsets.UTF_8);
        Files.writeString(dir.resolve("notes.txt"), "text", StandardCharsets.UTF_8);
    }

    @Test
    void previewRequiresAuth() throws Exception {
        mockMvc.perform(get("/api/v1/previews/reports/q1.pdf"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void pdfIsServedInline() throws Exception {
        mockMvc.perform(get("/api/v1/previews/reports/q1.pdf").header("Authorization", "Bearer " + login()))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Type", "application/pdf"))
                .andExpect(header().string("Content-Disposition", startsWith("inline")))
                .andExpect(header().string("Content-Disposition", containsString("q1.pdf")))
                .andExpect(content().string("%PDF-1.7 fake"));
    }

    @Test
    void unsupportedTypeIs415() throws Exception {
        mockMvc.perform(get("/api/v1/previews/reports/notes.txt").header("Authorization", "Bearer " + login()))
                .andExpect(status().isUnsupportedMediaType());
    }

    @Test
    void missingFileIs404AndEscapeIs400() throws Exception {
        String token = login();
        mockMvc.perform(get("/api/v1/previews/reports/nope.docx").header("Authorization", "Bearer " + token))
                .andExpect(status().isNotFound());
        mockMvc.perform(get("/api/v1/previews/../secret.docx").header("Authorization", "Bearer " + token))
                .andExpect(status().isBadRequest());
    }

    @Test
    void converterThatCannotRunIs502() throws Exception {
        mockMvc.perform(get("/api/v1/previews/reports/q1.docx").header("Authorization", "Bearer " + login()))
                .andExpect(status().isBadGateway());
    }

    private String login() throws Exception {
        var result = mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"alice\",\"password\":\"password123\"}"))
                .andExpect(status().isOk())
                .andReturn();
        return com.jayway.jsonpath.JsonPath.read(result.getResponse().getContentAsString(), "$.token");
    }
}
