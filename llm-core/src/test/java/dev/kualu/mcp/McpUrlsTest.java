package dev.kualu.mcp;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class McpUrlsTest {

    @Test
    void remoteUrlsMustBeHttps_loopbackExcepted() {
        assertThrows(IllegalArgumentException.class, () -> McpUrls.requireTrustedUrl("http://example.com/mcp"));
        assertEquals("https://example.com/mcp", McpUrls.requireTrustedUrl("https://example.com/mcp"));
        assertEquals("http://127.0.0.1:8080/mcp", McpUrls.requireTrustedUrl("http://127.0.0.1:8080/mcp"));
        assertEquals("http://localhost:8080/mcp", McpUrls.requireTrustedUrl("http://localhost:8080/mcp"));
    }
}
