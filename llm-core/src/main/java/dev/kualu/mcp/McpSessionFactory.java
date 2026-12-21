package dev.kualu.mcp;

import dev.kualu.mcp.auth.McpAuth;

import java.time.Duration;

/**
 * Opens an initialized {@link McpConnection} for one configured server. The
 * implementation is the MCP Java SDK one in {@code llm-agentscope}
 * ({@code SdkMcpSessionFactory}); tests supply fakes.
 */
@FunctionalInterface
public interface McpSessionFactory {

    /**
     * @param auth credentials for HTTP servers ({@link McpAuth#none()} for stdio)
     * @throws McpException when the server can't be reached or the handshake fails
     */
    McpConnection open(McpServerConfig server, McpAuth auth, Duration handshakeTimeout);
}
