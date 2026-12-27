package dev.kualu.web.permission;

import java.util.Objects;

/**
 * One MCP tool a user allowed for good. The scope is part of the identity: a user's own server
 * can have the same name as a shared one, and neither may use the other's consent.
 */
public record ToolGrant(Scope scope, String server, String tool) {

    public enum Scope {
        /** The user's own servers, including the GitHub and sandbox servers made for them. */
        OWN,
        /** Servers the operator configured for everybody. */
        SHARED
    }

    public ToolGrant {
        Objects.requireNonNull(scope, "scope");
        Objects.requireNonNull(server, "server");
        Objects.requireNonNull(tool, "tool");
    }
}
