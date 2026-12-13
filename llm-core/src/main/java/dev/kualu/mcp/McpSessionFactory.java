package dev.kualu.mcp;

import dev.kualu.mcp.auth.McpAuth;

import java.time.Duration;
import java.util.Objects;
import java.util.function.Function;

/**
 * Opens an initialized {@link McpConnection} for one configured server. {@link #legacy()}
 * is the in-house JSON-RPC stack; the MCP Java SDK one lives in {@code llm-agentscope}.
 */
@FunctionalInterface
public interface McpSessionFactory {

    /**
     * @param auth credentials for HTTP servers ({@link McpAuth#none()} for stdio)
     * @throws McpException when the server can't be reached or the handshake fails
     */
    McpConnection open(McpServerConfig server, McpAuth auth, Duration handshakeTimeout);

    /** The in-house stack: {@link StdioTransport} / {@link StreamableHttpTransport} under {@link McpSession}. */
    static McpSessionFactory legacy() {
        return legacy(null);
    }

    /**
     * The in-house stack over transports from {@code transports} (tests inject fakes);
     * {@code null} picks stdio or HTTP from the config.
     */
    static McpSessionFactory legacy(Function<McpServerConfig, McpTransport> transports) {
        return (server, auth, handshakeTimeout) -> {
            McpTransport transport = transports != null
                    ? transports.apply(server)
                    : switch (server.transport()) {
                        case STDIO -> new StdioTransport(server.command(), server.env());
                        case HTTP -> new StreamableHttpTransport(server.url(), Objects.requireNonNull(auth, "auth"));
                    };
            McpSession session = new McpSession(transport);
            session.open(handshakeTimeout);
            return session;
        };
    }
}
