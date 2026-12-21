package dev.kualu.agentscope;

import java.util.Locale;

/**
 * Which backend carries chat turns: the in-house {@code LlmClient} or the
 * AgentScope-backed {@link AgentScopeChatClient}. Selected per deployment
 * ({@code AGENT_RUNTIME}); see docs/compose/spec/agentscope-migration.md.
 */
public enum LlmRuntime {
    LEGACY,
    AGENTSCOPE;

    /** The runtime used when nothing is configured ({@code legacy} stays selectable for rollback until P5 deletes it). */
    public static final LlmRuntime DEFAULT = AGENTSCOPE;

    /**
     * Parses a configured value, case-insensitively. Blank means {@link #DEFAULT}; anything
     * else unknown is a configuration error, reported with the accepted values.
     */
    public static LlmRuntime parse(String value) {
        if (value == null || value.isBlank()) {
            return DEFAULT;
        }
        try {
            return valueOf(value.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(
                    "unknown AGENT_RUNTIME '" + value.trim() + "' (expected: legacy, agentscope)", e);
        }
    }

    /** Lower-case name, as written in configuration. */
    public String id() {
        return name().toLowerCase(Locale.ROOT);
    }
}
