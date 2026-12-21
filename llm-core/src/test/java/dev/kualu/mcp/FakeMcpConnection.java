package dev.kualu.mcp;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiFunction;
import java.util.function.Supplier;

/**
 * In-memory {@link McpConnection} for manager tests: tools come from a supplier, a
 * call answers {@code called:<name>} unless {@link #onCall} is replaced, and tests
 * fire list-changed notifications and dropped connections by hand.
 */
final class FakeMcpConnection implements McpConnection {

    private final String serverName;
    private final Supplier<List<String>> toolNames;
    private final List<Runnable> toolsChanged = new CopyOnWriteArrayList<>();
    private final List<Runnable> closeHandlers = new CopyOnWriteArrayList<>();
    private final AtomicBoolean open = new AtomicBoolean(true);
    /** Set to make {@code tools/list} fail (rate limit, flaky upstream). */
    volatile boolean failToolsList;
    volatile BiFunction<String, JsonObject, McpCallResult> onCall = (name, arguments) -> text("called:" + name);

    FakeMcpConnection(String serverName, Supplier<List<String>> toolNames) {
        this.serverName = serverName;
        this.toolNames = toolNames;
    }

    static McpCallResult text(String text) {
        JsonArray content = new JsonArray();
        JsonObject block = new JsonObject();
        block.addProperty("type", "text");
        block.addProperty("text", text);
        content.add(block);
        return new McpCallResult(content, false, null);
    }

    @Override
    public List<McpRemoteTool> listTools(Duration timeout) {
        if (failToolsList) {
            throw new McpException("rate limited");
        }
        return toolNames.get().stream()
                .map(name -> new McpRemoteTool(name, "tool " + name, new JsonObject()))
                .toList();
    }

    @Override
    public McpCallResult callTool(String name, JsonObject arguments, Duration timeout) {
        return onCall.apply(name, arguments);
    }

    @Override
    public void onToolsChanged(Runnable handler) {
        toolsChanged.add(handler);
    }

    @Override
    public void onClose(Runnable handler) {
        closeHandlers.add(handler);
    }

    @Override
    public boolean isOpen() {
        return open.get();
    }

    @Override
    public String serverName() {
        return serverName;
    }

    @Override
    public String protocolVersion() {
        return "2025-06-18";
    }

    @Override
    public void close() {
        if (open.compareAndSet(true, false)) {
            closeHandlers.forEach(Runnable::run);
        }
    }

    /** As if the server sent {@code notifications/tools/list_changed}. */
    void toolsChanged() {
        toolsChanged.forEach(Runnable::run);
    }

    /** Simulates a dropped connection (process exit, stream end). */
    void disconnect() {
        close();
    }
}
