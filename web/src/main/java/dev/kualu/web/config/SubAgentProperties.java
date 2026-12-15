package dev.kualu.web.config;

import dev.kualu.llm.agents.MultiAgentLimits;
import dev.kualu.llm.agents.SubAgentDefinition;
import dev.kualu.llm.agents.SubAgentPrompts;
import dev.kualu.llm.agents.SubAgentRegistry;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;
import java.util.List;

/**
 * Sub-agent definitions ({@code agent.sub-agents}) and delegation limits
 * ({@code agent.multi-agent.*}), spec agentscope-migration S2.11 / S2.12. An
 * empty list turns multi-agent off. Defaults live in {@code application.yml}.
 */
@ConfigurationProperties(prefix = "agent")
public record SubAgentProperties(List<SubAgent> subAgents, MultiAgent multiAgent) {

    public SubAgentProperties {
        subAgents = subAgents == null ? List.of() : List.copyOf(subAgents);
        multiAgent = multiAgent == null ? new MultiAgent(2, 3, 300) : multiAgent;
    }

    /**
     * One {@code agent.sub-agents[n]} entry. {@code system-prompt-resource} is a
     * classpath resource under {@code dev/kualu/llm/} (see {@link SubAgentPrompts}).
     */
    public record SubAgent(
            String id,
            String description,
            String systemPromptResource,
            String provider,
            String model,
            List<String> tools,
            @DefaultValue("20") int maxRounds) {

        SubAgentDefinition toDefinition() {
            return new SubAgentDefinition(id, description, SubAgentPrompts.load(systemPromptResource),
                    provider, model, tools, maxRounds);
        }
    }

    public record MultiAgent(
            @DefaultValue("2") int maxDepth,
            @DefaultValue("3") int maxConcurrent,
            @DefaultValue("300") long turnBudgetSeconds) {
    }

    /** Builds and validates the registry; a bad entry fails startup. */
    public SubAgentRegistry registry() {
        return new SubAgentRegistry(subAgents.stream().map(SubAgent::toDefinition).toList());
    }

    public MultiAgentLimits limits() {
        return new MultiAgentLimits(multiAgent.maxDepth(), multiAgent.maxConcurrent(),
                Duration.ofSeconds(multiAgent.turnBudgetSeconds()));
    }
}
