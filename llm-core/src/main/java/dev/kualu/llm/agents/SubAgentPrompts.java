package dev.kualu.llm.agents;

import dev.kualu.llm.AgentTool;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;

/**
 * Loads sub-agent system prompts from classpath resources under
 * {@code dev/kualu/llm/} (so {@code agents/coder.md} is
 * {@code dev/kualu/llm/agents/coder.md}), next to the tool policy. Loading goes
 * through this module so the lookup works when {@code llm-core} is a named module.
 */
public final class SubAgentPrompts {

    private SubAgentPrompts() {
    }

    public static String load(String resource) {
        if (resource == null || resource.isBlank() || resource.startsWith("/") || resource.contains("..")) {
            throw new IllegalArgumentException("invalid sub-agent prompt resource: " + resource);
        }
        try (InputStream in = AgentTool.class.getResourceAsStream(resource.strip())) {
            if (in == null) {
                throw new IllegalArgumentException("missing sub-agent prompt resource dev/kualu/llm/" + resource.strip());
            }
            String text = new String(in.readAllBytes(), StandardCharsets.UTF_8).strip();
            if (text.isEmpty()) {
                throw new IllegalArgumentException("empty sub-agent prompt resource dev/kualu/llm/" + resource.strip());
            }
            return text;
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }
}
