package dev.kualu.web.mcp;

import dev.kualu.mcp.McpServerConfig;
import dev.kualu.mcp.McpUrls;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * One user-configured MCP server. Mirrors the {@code mcp.json} entry shapes, but
 * belongs to a single owner: credentials in {@code env}/{@code headers} are personal
 * and must never surface to other users.
 *
 * <p>Only remote HTTP servers are supported. Local stdio servers are operator configuration
 * ({@code mcp.json}); rows stored before that rule still load, so their owner can see and
 * delete them, but they are never connected.
 */
public record UserMcpServer(
        String name,
        String transport,
        String command,
        List<String> args,
        Map<String, String> env,
        String url,
        Map<String, String> headers,
        boolean enabled) {

    /** Matches the {@code mcp_<server>_<tool>} cleaning charset, so names stay stable. */
    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9_-]{1,64}");

    /** No longer accepted; kept to recognise old rows. */
    public static final String TRANSPORT_STDIO = "stdio";
    public static final String TRANSPORT_HTTP = "http";

    public UserMcpServer {
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(transport, "transport");
        args = args == null ? List.of() : List.copyOf(args);
        env = env == null ? Map.of() : Map.copyOf(env);
        headers = headers == null ? Map.of() : Map.copyOf(headers);
    }

    /** Copy with the enabled flag set. */
    public UserMcpServer withEnabled(boolean flag) {
        return new UserMcpServer(name, transport, command, args, env, url, headers, flag);
    }

    /** Whether the gateway may connect to this server. */
    public boolean supported() {
        return TRANSPORT_HTTP.equals(transport);
    }

    /** @throws IllegalArgumentException with a message fit for the API layer */
    public void validate() {
        if (!NAME.matcher(name).matches()) {
            throw new IllegalArgumentException(
                    "name must match [A-Za-z0-9_-]{1,64} (was '" + name + "')");
        }
        if (!supported()) {
            throw new IllegalArgumentException("transport must be 'http' (was '" + transport + "')");
        }
        if (url == null || url.isBlank()) {
            throw new IllegalArgumentException("http server '" + name + "' needs a url");
        }
        try {
            McpUrls.requireTrustedUrl(url);
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException(
                    "http server '" + name + "' must use an https url (loopback excepted): " + url);
        }
    }

    /**
     * Connection config for the llm-core manager. User-defined HTTP servers always use
     * static headers — the OAuth flow opens a browser on the host and is an
     * operator-level concern, so it stays in the global {@code mcp.json} layer.
     *
     * @throws IllegalStateException if this server is not {@link #supported()}
     */
    public McpServerConfig toMcpServerConfig() {
        if (!supported()) {
            throw new IllegalStateException("user server '" + name + "' has unsupported transport: " + transport);
        }
        return McpServerConfig.http(name, url, headers)
                .withAuthMode(McpServerConfig.AuthMode.HEADERS)
                .withEnabled(enabled);
    }
}
