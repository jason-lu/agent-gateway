package dev.kualu.agentscope;

import dev.kualu.llm.client.ChatModelClient;
import dev.kualu.llm.client.ImageSource;
import dev.kualu.llm.client.LlmConfig;
import io.agentscope.core.model.transport.HttpTransport;

import java.time.Duration;
import java.util.Objects;

/**
 * Builds the {@link ChatModelClient} for a turn. Clients are cheap and built per turn
 * (provider edits apply immediately); the AgentScope transport underneath is shared
 * and owned here.
 *
 * <p>The transport is created lazily with the deployment-wide idle timeout;
 * {@link #close()} releases it on shutdown.
 */
public final class ChatModelClientFactory implements AutoCloseable {

    private final ImageSource imageSource;
    private final Duration idleTimeout;
    private volatile HttpTransport transport;

    public ChatModelClientFactory(ImageSource imageSource, Duration idleTimeout) {
        this.imageSource = Objects.requireNonNull(imageSource, "imageSource");
        this.idleTimeout = Objects.requireNonNull(idleTimeout, "idleTimeout");
    }

    /** A client for one connection. {@code config}'s idle timeout should match the factory's. */
    public ChatModelClient create(LlmConfig config) {
        Objects.requireNonNull(config, "config");
        return new AgentScopeChatClient(config, imageSource, transport());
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
