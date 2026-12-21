package dev.kualu.llm.client;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.kualu.llm.LlmException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@link ModelCatalog} against a local {@code GET /models} endpoint (cases moved from the removed LlmClientTest). */
class ModelCatalogTest {

    private final AtomicReference<String> capturedAuth = new AtomicReference<>();
    private final AtomicReference<String> capturedPath = new AtomicReference<>();
    private final AtomicReference<String> capturedAccept = new AtomicReference<>();
    private int modelsStatus = 200;
    private String modelsBody = """
            {"object":"list","data":[{"id":"gpt-4o"},{"id":"gpt-4o-mini"}]}
            """;
    private HttpServer server;
    private LlmConfig config;

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/models", this::handleModels);
        server.createContext("/models", this::handleModels);
        server.start();
        config = new LlmConfig("http://127.0.0.1:" + server.getAddress().getPort() + "/v1", "test-api-key", "test-model");
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    private void handleModels(HttpExchange exchange) throws IOException {
        capturedPath.set(exchange.getRequestURI().getPath());
        capturedAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
        capturedAccept.set(exchange.getRequestHeaders().getFirst("Accept"));
        exchange.getRequestBody().readAllBytes();

        byte[] bytes = modelsBody.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(modelsStatus, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }

    @Test
    void list_sendsBearerAuthAndDecodesIdsInOrder() {
        List<String> ids = ModelCatalog.list(new dev.kualu.http.HttpClient(), config.baseUrl(), config.apiKey());

        assertEquals(List.of("gpt-4o", "gpt-4o-mini"), ids);
        assertEquals("/v1/models", capturedPath.get());
        assertEquals("Bearer test-api-key", capturedAuth.get());
        assertEquals("application/json", capturedAccept.get());
    }

    @Test
    void list_normalizesTheApiRoot() {
        String origin = "http://127.0.0.1:" + server.getAddress().getPort();

        ModelCatalog.list(new dev.kualu.http.HttpClient(), origin + "/v1/chat/completions/", "k");
        assertEquals("/v1/models", capturedPath.get());

        ModelCatalog.list(new dev.kualu.http.HttpClient(), origin, "k");
        assertEquals("/models", capturedPath.get());
    }

    @Test
    void list_skipsMalformedEntries() {
        modelsBody = """
                {"data":[{"id":"a"},{"id":42},{"object":"model"},{"id":"  "},{"id":"b"}]}
                """;

        assertEquals(List.of("a", "b"),
                ModelCatalog.list(new dev.kualu.http.HttpClient(), config.baseUrl(), "k"));
    }

    @Test
    void list_httpError_throwsWithStatusAndMessage() {
        modelsStatus = 401;
        modelsBody = """
                {"error":{"message":"Invalid API key","type":"invalid_request_error"}}
                """;

        LlmException ex = assertThrows(LlmException.class,
                () -> ModelCatalog.list(new dev.kualu.http.HttpClient(), config.baseUrl(), "k"));

        assertEquals(401, ex.statusCode());
        assertTrue(ex.getMessage().contains("Invalid API key"));
    }

    @Test
    void list_errorFieldInOkBody_throws() {
        modelsBody = """
                {"error":{"message":"listing disabled"}}
                """;

        LlmException ex = assertThrows(LlmException.class,
                () -> ModelCatalog.list(new dev.kualu.http.HttpClient(), config.baseUrl(), "k"));

        assertTrue(ex.getMessage().contains("listing disabled"));
    }

    @Test
    void list_withoutDataArray_throws() {
        modelsBody = """
                {"object":"list"}
                """;

        LlmException ex = assertThrows(LlmException.class,
                () -> ModelCatalog.list(new dev.kualu.http.HttpClient(), config.baseUrl(), "k"));

        assertTrue(ex.getMessage().contains("data array"));
    }

    @Test
    void list_invalidJson_throws() {
        modelsBody = "{\"data\": [";

        LlmException ex = assertThrows(LlmException.class,
                () -> ModelCatalog.list(new dev.kualu.http.HttpClient(), config.baseUrl(), "k"));

        assertTrue(ex.getMessage().contains("JSON"), ex.getMessage());
    }

    @Test
    void list_blankConnection_throws() {
        assertThrows(LlmException.class,
                () -> ModelCatalog.list(new dev.kualu.http.HttpClient(), " ", "k"));
        assertThrows(LlmException.class,
                () -> ModelCatalog.list(new dev.kualu.http.HttpClient(), config.baseUrl(), " "));
    }
}
