package dev.kualu.agentscope.mcp;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.kualu.mcp.McpCallResult;
import dev.kualu.mcp.McpConnection;
import dev.kualu.mcp.McpException;
import dev.kualu.mcp.McpRemoteTool;
import dev.kualu.mcp.auth.McpAuth;
import io.modelcontextprotocol.client.McpAsyncClient;
import io.modelcontextprotocol.client.transport.StdioClientTransport;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.spec.McpSchema;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Mono;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

/**
 * {@link McpConnection} over the MCP Java SDK's {@link McpAsyncClient} (spec S2.10, P2.2).
 * Per-call deadlines come from the caller, so the SDK's own request timeout is effectively off.
 * The shims for the gaps pinned by {@code SdkMcpProbeTest}:
 * <ul>
 *   <li>{@code tools/list} is paged by hand and stops on a blank or repeated cursor;</li>
 *   <li>a request that fails because the HTTP session is gone (404) is retried once, after
 *       the SDK re-initializes;</li>
 *   <li>a request that failed on {@code 401}/{@code 403} (seen by
 *       {@link ChallengeRecordingHttpClient}) goes to {@link McpAuth#onUnauthorized} and is
 *       retried once when it refreshed the credentials;</li>
 *   <li>a stdio server that exits closes the connection at once, so pending calls fail
 *       and the manager reconnects instead of waiting out the call timeout.</li>
 * </ul>
 */
final class SdkMcpSession implements McpConnection {

    /** Pagination stops after this many {@code tools/list} pages. */
    static final int MAX_TOOL_PAGES = 50;
    /** {@code clientInfo} sent in {@code initialize}. */
    static final String CLIENT_NAME = "dev.kualu.agent";
    static final String CLIENT_VERSION = "1.0";

    private static final Logger log = LoggerFactory.getLogger(SdkMcpSession.class);
    private static final McpJsonMapper JSON = McpJsonMapper.getDefault();

    private final String name;
    private final McpAsyncClient client;
    private final InterceptingTransport transport;
    private final ChallengeRecordingHttpClient http;
    private final McpAuth auth;
    private final List<Runnable> toolsChangedHandlers = new CopyOnWriteArrayList<>();
    private final List<Runnable> closeHandlers = new CopyOnWriteArrayList<>();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicBoolean closeFired = new AtomicBoolean();

    private volatile McpSchema.InitializeResult initialized;

    /**
     * @param http the recording client under an HTTP transport, {@code null} for stdio
     */
    SdkMcpSession(String name, McpAsyncClient client,
                  InterceptingTransport transport, ChallengeRecordingHttpClient http, McpAuth auth) {
        this.name = Objects.requireNonNull(name, "name");
        this.transport = Objects.requireNonNull(transport, "transport");
        this.http = http;
        this.auth = Objects.requireNonNull(auth, "auth");
        transport.onToolsChanged(this::toolsChanged);
        this.client = Objects.requireNonNull(client, "client");
    }

    /** Runs on {@code notifications/tools/list_changed} (via {@link InterceptingTransport}). */
    void toolsChanged() {
        for (Runnable handler : toolsChangedHandlers) {
            try {
                handler.run();
            } catch (RuntimeException ex) {
                log.warn("mcp tools-changed handler failed for {}: {}", name, ex.getMessage());
            }
        }
    }

    /** Runs the {@code initialize} handshake; closes the session when it fails. */
    void open(Duration handshakeTimeout) {
        try {
            initialized = run("initialize", client::initialize, handshakeTimeout);
        } catch (RuntimeException ex) {
            close();
            throw ex;
        }
        if (transport.delegate() instanceof StdioClientTransport stdio) {
            watchExit(stdio);
        }
        log.info("mcp-session opened: server={}, protocolVersion={} (sdk)",
                serverName(), initialized.protocolVersion());
    }

    private void watchExit(StdioClientTransport stdio) {
        Thread watcher = new Thread(() -> {
            try {
                stdio.awaitForExit();
            } catch (RuntimeException ex) {
                return;
            }
            if (!closed.get()) {
                log.warn("mcp stdio server {} exited", name);
                close();
            }
        }, "mcp-exit-" + name);
        watcher.setDaemon(true);
        watcher.start();
    }

    @Override
    public List<McpRemoteTool> listTools(Duration timeout) {
        List<McpRemoteTool> tools = new ArrayList<>();
        Set<String> seenCursors = new HashSet<>();
        String cursor = null;
        for (int page = 1; ; page++) {
            String pageCursor = cursor;
            McpSchema.ListToolsResult result = run("tools/list", () -> client.listTools(pageCursor), timeout);
            for (McpSchema.Tool tool : result.tools() == null ? List.<McpSchema.Tool>of() : result.tools()) {
                if (tool.name() == null) {
                    continue;
                }
                Object schema = transport.rawSchema(tool.name());
                tools.add(new McpRemoteTool(tool.name(), tool.description(),
                        toJsonObject(schema != null ? schema : tool.inputSchema())));
            }
            cursor = result.nextCursor();
            if (cursor == null || cursor.isBlank()) {
                break;
            }
            if (!seenCursors.add(cursor)) {
                log.warn("mcp tools/list returned a repeated cursor; stopping pagination after {} page(s)", page);
                break;
            }
            if (page >= MAX_TOOL_PAGES) {
                log.warn("mcp tools/list exceeded {} pages; stopping pagination", MAX_TOOL_PAGES);
                break;
            }
        }
        return tools;
    }

    @Override
    public McpCallResult callTool(String toolName, JsonObject arguments, Duration timeout) {
        McpSchema.CallToolRequest request = new McpSchema.CallToolRequest(JSON,
                Objects.requireNonNull(toolName, "name"),
                arguments == null ? "{}" : arguments.toString());
        McpSchema.CallToolResult result = run("tools/call", () -> client.callTool(request), timeout);
        JsonArray content = result.content() == null ? new JsonArray() : toJson(result.content()).getAsJsonArray();
        JsonObject structured = result.structuredContent() == null ? null
                : toJson(result.structuredContent()) instanceof JsonObject object ? object : null;
        return new McpCallResult(content, Boolean.TRUE.equals(result.isError()), structured);
    }

    /**
     * Runs one request under {@code timeout}, retrying once after an auth refresh or a
     * lost HTTP session. Every failure leaves as an {@link McpException}.
     */
    private <T> T run(String method, Supplier<Mono<T>> request, Duration timeout) {
        for (int attempt = 1; ; attempt++) {
            long mark = http == null ? 0 : http.mark();
            try {
                return await(method, request.get(), timeout);
            } catch (McpException ex) {
                if (attempt > 1 || closed.get()) {
                    throw ex;
                }
                Optional<ChallengeRecordingHttpClient.Challenge> challenge =
                        http == null ? Optional.empty() : http.challengeSince(mark);
                if (challenge.isPresent()) {
                    int status = challenge.get().status();
                    if (!auth.onUnauthorized(status, challenge.get().headers())) {
                        throw new McpException("mcp http " + status + " for " + method + " (not authorized)", ex);
                    }
                    log.info("mcp {} got {} from {}; credentials refreshed, retrying once", method, status, name);
                } else if (sessionGone(ex)) {
                    log.info("mcp session of {} expired during {}; retrying once", name, method);
                } else {
                    throw ex;
                }
            }
        }
    }

    private <T> T await(String method, Mono<T> request, Duration timeout) {
        if (closed.get()) {
            throw new McpException("mcp session is closed: " + method);
        }
        try {
            T value = request.timeout(timeout).block();
            if (value == null) {
                throw new McpException("mcp request returned nothing: " + method);
            }
            return value;
        } catch (McpException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            if (causedBy(ex, TimeoutException.class)) {
                throw new McpException("mcp request timed out after " + timeout.toMillis() + "ms: " + method);
            }
            throw new McpException("mcp request failed: " + method + ": " + rootMessage(ex), ex);
        }
    }

    /** The SDK's sign that the server dropped the HTTP session (404 with a session id). */
    private static boolean sessionGone(Throwable failure) {
        for (Throwable t = failure; t != null; t = t.getCause()) {
            if (t instanceof io.modelcontextprotocol.spec.McpTransportSessionNotFoundException
                    || (t.getMessage() != null && t.getMessage().contains("session with server terminated"))) {
                return true;
            }
        }
        return false;
    }

    private static boolean causedBy(Throwable failure, Class<? extends Throwable> type) {
        for (Throwable t = failure; t != null; t = t.getCause()) {
            if (type.isInstance(t)) {
                return true;
            }
        }
        return false;
    }

    private static String rootMessage(Throwable failure) {
        Throwable root = failure;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        return root.getMessage() != null ? root.getMessage() : root.getClass().getSimpleName();
    }

    private static com.google.gson.JsonElement toJson(Object value) {
        try {
            return JsonParser.parseString(JSON.writeValueAsString(value));
        } catch (IOException ex) {
            throw new McpException("mcp result could not be converted: " + ex.getMessage(), ex);
        }
    }

    private static JsonObject toJsonObject(Object value) {
        if (value == null) {
            return new JsonObject();
        }
        com.google.gson.JsonElement json = toJson(value);
        return json.isJsonObject() ? json.getAsJsonObject() : new JsonObject();
    }

    @Override
    public void onToolsChanged(Runnable handler) {
        toolsChangedHandlers.add(Objects.requireNonNull(handler, "handler"));
    }

    @Override
    public void onClose(Runnable handler) {
        closeHandlers.add(Objects.requireNonNull(handler, "handler"));
    }

    @Override
    public boolean isOpen() {
        return !closed.get() && initialized != null;
    }

    @Override
    public String serverName() {
        McpSchema.InitializeResult result = initialized;
        return result != null && result.serverInfo() != null ? result.serverInfo().name() : "unknown";
    }

    @Override
    public String protocolVersion() {
        McpSchema.InitializeResult result = initialized;
        return result != null ? result.protocolVersion() : null;
    }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            try {
                client.close();
            } catch (RuntimeException ex) {
                log.debug("mcp client close failed for {}: {}", name, ex.getMessage());
            }
        }
        if (closeFired.compareAndSet(false, true)) {
            for (Runnable handler : closeHandlers) {
                try {
                    handler.run();
                } catch (RuntimeException ex) {
                    log.warn("mcp close handler failed for {}: {}", name, ex.getMessage());
                }
            }
        }
    }

    /** Client name and version sent in {@code initialize}, shared with the in-house stack. */
    static McpSchema.Implementation clientInfo() {
        return new McpSchema.Implementation(CLIENT_NAME, CLIENT_VERSION);
    }
}
