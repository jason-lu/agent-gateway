package dev.kualu.web.permission;

import java.time.Instant;
import java.util.List;

/** The "always allow" answers. Implementations must isolate by {@code owner}. */
public interface ToolGrantStore {

    record Stored(ToolGrant grant, Instant createdAt) {
    }

    /** Ordered by scope, server and tool. */
    List<Stored> listByOwner(String owner);

    boolean contains(String owner, ToolGrant grant);

    /** Adding a grant twice keeps the first. */
    void add(String owner, ToolGrant grant);

    boolean remove(String owner, ToolGrant grant);

    /** Forgets everything the owner allowed on one server. */
    void removeServer(String owner, ToolGrant.Scope scope, String server);
}
