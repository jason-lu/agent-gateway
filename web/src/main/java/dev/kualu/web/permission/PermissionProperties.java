package dev.kualu.web.permission;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

/**
 * Permission prompts before MCP tool calls. They exist only with {@code llm.turn-loop=react-agent}.
 *
 * @param timeout how long a prompt waits before the calls count as denied
 */
@ConfigurationProperties(prefix = "agent.tools.permissions")
public record PermissionProperties(@DefaultValue("true") boolean enabled, @DefaultValue("5m") Duration timeout) {

    public PermissionProperties {
        if (timeout.isNegative() || timeout.isZero()) {
            throw new IllegalArgumentException("agent.tools.permissions.timeout must be positive");
        }
    }
}
