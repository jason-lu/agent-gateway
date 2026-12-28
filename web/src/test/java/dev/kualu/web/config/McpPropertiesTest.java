package dev.kualu.web.config;

import dev.kualu.agentscope.mcp.SdkMcpSessionFactory;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertTrue;

/** MCP connections use the SDK stack (spec S2.10). */
class McpPropertiesTest {

    @Test
    void sessionsOpenOnTheSdkStack() {
        assertTrue(properties().sessionFactory() instanceof SdkMcpSessionFactory);
    }

    private static McpProperties properties() {
        return new McpProperties(true, "./mcp.json", 60, 3000, 300, "", "", List.of());
    }
}
