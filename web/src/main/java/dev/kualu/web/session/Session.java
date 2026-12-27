package dev.kualu.web.session;

import dev.kualu.llm.memory.ConversationMemory;

import java.time.Instant;
import java.util.Objects;

/**
 * A conversation session owned by a single authenticated user.
 */
public final class Session {

    private final String id;
    private final String owner;
    private final Instant createdAt;
    private final ConversationMemory memory;
    private final Object turnLock = new Object();
    private volatile String title;

    public Session(String id, String owner, Instant createdAt, ConversationMemory memory) {
        this(id, owner, createdAt, null, memory);
    }

    public Session(String id, String owner, Instant createdAt, String title, ConversationMemory memory) {
        this.id = Objects.requireNonNull(id, "id");
        this.owner = Objects.requireNonNull(owner, "owner");
        this.createdAt = Objects.requireNonNull(createdAt, "createdAt");
        this.title = title;
        this.memory = Objects.requireNonNull(memory, "memory");
    }

    public String id() {
        return id;
    }

    public String owner() {
        return owner;
    }

    public Instant createdAt() {
        return createdAt;
    }

    /** Short human label for listings; {@code null} until derived from the conversation. */
    public String title() {
        return title;
    }

    public void setTitle(String title) {
        this.title = title;
    }

    /** Guarded by its own monitor. Hold it only for short reads and updates. */
    public ConversationMemory memory() {
        return memory;
    }

    /**
     * Held for a whole turn, and by everything else that changes the memory. A turn can wait
     * minutes for the user, so readers must not need this lock. Always taken before the
     * memory's monitor, never the other way round.
     */
    public Object turnLock() {
        return turnLock;
    }

    public int messageCount() {
        synchronized (memory) {
            return memory.size();
        }
    }
}
