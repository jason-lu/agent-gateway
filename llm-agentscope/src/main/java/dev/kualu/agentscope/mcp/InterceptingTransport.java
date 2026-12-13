package dev.kualu.agentscope.mcp;

import io.modelcontextprotocol.json.TypeRef;
import io.modelcontextprotocol.spec.McpClientTransport;
import io.modelcontextprotocol.spec.McpSchema;
import io.modelcontextprotocol.spec.ProtocolVersions;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Wraps an SDK client transport to close two gaps pinned by {@code SdkMcpProbeTest}:
 * <ul>
 *   <li>every transport offers the full protocol-version list (stdio otherwise offers
 *       only {@code 2024-11-05});</li>
 *   <li>the raw {@code inputSchema} of each listed tool is kept, because the SDK's
 *       {@code JsonSchema} record drops top-level keywords such as {@code anyOf};</li>
 *   <li>{@code notifications/tools/list_changed} is taken out of the inbound stream and
 *       handed to {@link #onToolsChanged}: the SDK would otherwise re-list the tools itself
 *       with its unguarded pagination, on top of the manager's own refresh.</li>
 * </ul>
 */
final class InterceptingTransport implements McpClientTransport {

    static final List<String> PROTOCOL_VERSIONS = List.of(
            ProtocolVersions.MCP_2024_11_05,
            ProtocolVersions.MCP_2025_03_26,
            ProtocolVersions.MCP_2025_06_18,
            ProtocolVersions.MCP_2025_11_25);

    private final McpClientTransport delegate;
    /** Tool name → raw {@code inputSchema}, from the latest {@code tools/list} pages seen. */
    private final Map<String, Object> rawSchemas = new ConcurrentHashMap<>();
    private volatile Runnable toolsChanged = () -> {
    };

    InterceptingTransport(McpClientTransport delegate) {
        this.delegate = delegate;
    }

    McpClientTransport delegate() {
        return delegate;
    }

    /** Where {@code tools/list_changed} goes instead of the SDK. */
    void onToolsChanged(Runnable handler) {
        toolsChanged = handler;
    }

    /** The raw schema the server sent for {@code toolName}, or {@code null}. */
    Object rawSchema(String toolName) {
        return rawSchemas.get(toolName);
    }

    @Override
    public Mono<Void> connect(Function<Mono<McpSchema.JSONRPCMessage>, Mono<McpSchema.JSONRPCMessage>> handler) {
        return delegate.connect(inbound -> handler.apply(inbound
                .filter(this::passToSdk)
                .doOnNext(this::keepSchemas)));
    }

    private boolean passToSdk(McpSchema.JSONRPCMessage message) {
        if (message instanceof McpSchema.JSONRPCNotification notification
                && McpSchema.METHOD_NOTIFICATION_TOOLS_LIST_CHANGED.equals(notification.method())) {
            Thread.ofVirtual().name("mcp-tools-changed").start(toolsChanged);
            return false;
        }
        return true;
    }

    private void keepSchemas(McpSchema.JSONRPCMessage message) {
        if (!(message instanceof McpSchema.JSONRPCResponse response)
                || !(response.result() instanceof Map<?, ?> result)
                || !(result.get("tools") instanceof List<?> tools)) {
            return;
        }
        for (Object entry : tools) {
            if (entry instanceof Map<?, ?> tool && tool.get("name") instanceof String name
                    && tool.get("inputSchema") != null) {
                rawSchemas.put(name, tool.get("inputSchema"));
            }
        }
    }

    @Override
    public List<String> protocolVersions() {
        return PROTOCOL_VERSIONS;
    }

    @Override
    public Mono<Void> sendMessage(McpSchema.JSONRPCMessage message) {
        return delegate.sendMessage(message);
    }

    @Override
    public Mono<Void> closeGracefully() {
        return delegate.closeGracefully();
    }

    @Override
    public void close() {
        delegate.close();
    }

    @Override
    public <T> T unmarshalFrom(Object data, TypeRef<T> typeRef) {
        return delegate.unmarshalFrom(data, typeRef);
    }

    @Override
    public void setExceptionHandler(Consumer<Throwable> handler) {
        delegate.setExceptionHandler(handler);
    }
}
