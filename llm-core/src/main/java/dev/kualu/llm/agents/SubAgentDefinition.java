package dev.kualu.llm.agents;

import dev.kualu.llm.tools.ToolLoop;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.regex.Pattern;

/**
 * A sub-agent the orchestrator may delegate to (spec agentscope-migration S2.11).
 *
 * <p>{@code tools} is an allowlist of tool names, intersected with the session
 * owner's tools at delegation time (see {@link SubAgentRegistry#offeredFor}); it
 * never grants a tool the user lacks. Blank {@code provider} / {@code model} mean
 * "use the session's".
 *
 * @param id           stable identifier, also used as {@code agentId} in usage and events
 * @param description  shown to the orchestrator so it knows when to delegate
 * @param systemPrompt the sub-agent's own system prompt (already resolved text)
 * @param provider     provider id, or blank for the session's provider
 * @param model        model name, or blank for the session's model
 * @param tools        allowlisted tool names, in offer order, no duplicates
 * @param maxRounds    model-round cap for one delegation
 */
public record SubAgentDefinition(
        String id,
        String description,
        String systemPrompt,
        String provider,
        String model,
        List<String> tools,
        int maxRounds) {

    private static final Pattern ID = Pattern.compile("[a-z][a-z0-9_-]{0,31}");

    public SubAgentDefinition {
        if (id == null || !ID.matcher(id).matches()) {
            throw new IllegalArgumentException("sub-agent id must match " + ID.pattern() + ": " + id);
        }
        if (description == null || description.isBlank()) {
            throw new IllegalArgumentException("sub-agent '" + id + "' needs a description");
        }
        if (systemPrompt == null || systemPrompt.isBlank()) {
            throw new IllegalArgumentException("sub-agent '" + id + "' needs a system prompt");
        }
        if (tools == null || tools.isEmpty()) {
            throw new IllegalArgumentException("sub-agent '" + id + "' needs at least one allowlisted tool");
        }
        if (tools.stream().anyMatch(t -> t == null || t.isBlank())) {
            throw new IllegalArgumentException("sub-agent '" + id + "' has a blank tool name");
        }
        if (new LinkedHashSet<>(tools).size() != tools.size()) {
            throw new IllegalArgumentException("sub-agent '" + id + "' lists a tool twice: " + tools);
        }
        if (maxRounds < 1 || maxRounds > ToolLoop.DEFAULT_MAX_ROUNDS) {
            throw new IllegalArgumentException("sub-agent '" + id + "' max-rounds must be 1.."
                    + ToolLoop.DEFAULT_MAX_ROUNDS + ": " + maxRounds);
        }
        description = description.strip();
        systemPrompt = systemPrompt.strip();
        provider = provider == null ? "" : provider.strip();
        model = model == null ? "" : model.strip();
        tools = List.copyOf(tools);
    }
}
