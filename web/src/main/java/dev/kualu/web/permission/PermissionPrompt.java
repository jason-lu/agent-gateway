package dev.kualu.web.permission;

import java.time.Duration;
import java.util.List;

/** What a user is asked: all calls of one model round that need consent. */
public record PermissionPrompt(String requestId, List<Call> calls, Duration timeout) {

    /**
     * @param name        the name the model used
     * @param server      the MCP server, or {@code null} for a delegation
     * @param tool        the tool's name on that server, or {@code null} for a delegation
     * @param arguments   the complete arguments: the user must see everything they approve
     * @param alwaysOffered whether "always allow" is a possible answer
     */
    public record Call(String callId, String name, String server, String tool, String arguments,
            boolean alwaysOffered) {
    }
}
