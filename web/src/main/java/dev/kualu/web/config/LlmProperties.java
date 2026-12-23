package dev.kualu.web.config;

import dev.kualu.agentscope.TurnLoop;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Environment-level LLM upstream config (bound from {@code LLM_BASE_URL} /
 * {@code LLM_API_KEY} / {@code LLM_MODEL}). Admin overrides win per field; see
 * {@code dev.kualu.web.llm.LlmSettingsService}. {@code turnLoop} picks the chat's
 * agent loop ({@code AGENT_TURN_LOOP}).
 */
@ConfigurationProperties(prefix = "llm")
public record LlmProperties(
        String baseUrl,
        String apiKey,
        String model,
        @DefaultValue("90") long idleTimeoutSeconds,
        @DefaultValue("tool-loop") TurnLoop turnLoop) {
}
