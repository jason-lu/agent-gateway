package dev.kualu.agentscope;

import dev.kualu.http.HttpClient;
import dev.kualu.llm.client.ChatModelClient;
import dev.kualu.llm.client.ImageSource;
import dev.kualu.llm.client.LlmClient;
import dev.kualu.llm.client.LlmConfig;
import io.agentscope.core.model.transport.HttpTransport;

import java.time.Duration;
import java.util.Objects;

/**
 * Builds the {@link ChatModelClient} for a turn according to the deployment's
 * {@link LlmRuntime}. Clients are cheap and built per turn (provider edits apply
 * immediately); the HTTP machinery underneath is shared and owned here.
 *
 * <p>The AgentScope transport is created lazily — a {@code legacy} deployment never
 * builds one — and carries the deployment-wide idle timeout; {@link #close()} releases
 * it on shutdown.
 */
public final class ChatModelClientFactory implements AutoCloseable {

    private final LlmRuntime runtime;
    private final HttpClient http;
    private final ImageSource imageSource;
    private final Duration idleTimeout;
    private volatile HttpTransport transport;

    public ChatModelClientFactory(LlmRuntime runtime, HttpClient http, ImageSource imageSource, Duration idleTimeout) {
        this.runtime = Objects.requireNonNull(runtime, "runtime");
        this.http = Objects.requireNonNull(http, "http");
        this.imageSource = Objects.requireNonNull(imageSource, "imageSource");
        this.idleTimeout = Objects.requireNonNull(idleTimeout, "idleTimeout");
    }

    public LlmRuntime runtime() {
        return runtime;
    }

    /** A client for one connection. {@code config}'s idle timeout should match the factory's. */
    public ChatModelClient create(LlmConfig config) {
        Objects.requireNonNull(config, "config");
        return switch (runtime) {
            case LEGACY -> new LlmClient(http, config, imageSource);
            case AGENTSCOPE -> new AgentScopeChatClient(config, imageSource, transport());
        };
    }

    private HttpTransport transport() {
        HttpTransport current = transport;
        if (current == null) {
            synchronized (this) {
                current = transport;
                if (current == null) {
                    current = AgentScopeChatClient.transport(idleTimeout);
                    transport = current;
                }
            }
        }
        return current;
    }

    @Override
    public synchronized void close() {
        HttpTransport current = transport;
        transport = null;
        if (current != null) {
            current.close();
        }
    }
}
