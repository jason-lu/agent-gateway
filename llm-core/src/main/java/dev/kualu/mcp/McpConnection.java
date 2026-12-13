package dev.kualu.mcp;

import com.google.gson.JsonObject;

import java.time.Duration;
import java.util.List;

/**
 * An initialized connection to one MCP server, as {@link McpConnectionManager} uses it.
 * Implemented by the in-house {@link McpSession} and by the MCP Java SDK adapter in
 * {@code llm-agentscope} (spec S2.10, P2.2).
 */
public interface McpConnection extends AutoCloseable {

    /**
     * Every tool the server advertises. Pagination ends on a blank or repeated cursor
     * or after a page cap, never by looping forever.
     */
    List<McpRemoteTool> listTools(Duration timeout);

    /** Calls a tool and returns its raw result ({@code content} + {@code isError}). */
    McpCallResult callTool(String name, JsonObject arguments, Duration timeout);

    /** Runs {@code handler} on every {@code notifications/tools/list_changed}. */
    void onToolsChanged(Runnable handler);

    /** Runs {@code handler} once when the connection ends (close or transport loss). */
    void onClose(Runnable handler);

    boolean isOpen();

    String serverName();

    String protocolVersion();

    @Override
    void close();
}
