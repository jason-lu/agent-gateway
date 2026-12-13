package dev.kualu.web.config;

import dev.kualu.agentscope.mcp.SdkMcpSessionFactory;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@code agent.tools.mcp.runtime} ({@code AGENT_MCP_RUNTIME}) picks the MCP stack (spec P2.2). */
class McpPropertiesTest {

    @Test
    void runtimeSelectsTheMcpStack() {
        assertFalse(properties("legacy").sessionFactory() instanceof SdkMcpSessionFactory);
        assertTrue(properties("agentscope").sessionFactory() instanceof SdkMcpSessionFactory);
    }

    @Test
    void unknownRuntimeFailsAtBinding() {
        assertThrows(IllegalArgumentException.class, () -> properties("sdk"));
    }

    private static McpProperties properties(String runtime) {
        return new McpProperties(true, "./mcp.json", 60, 3000, 300, List.of(), runtime);
    }
}
