package dev.kualu.web.config;

import dev.kualu.llm.agents.MultiAgentLimits;
import dev.kualu.llm.agents.SubAgentDefinition;
import dev.kualu.llm.agents.SubAgentRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.bind.PropertySourcesPlaceholdersResolver;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.MutablePropertySources;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SubAgentPropertiesTest {

    private static SubAgentProperties bindShippedYaml() throws IOException {
        List<PropertySource<?>> loaded = new YamlPropertySourceLoader()
                .load("application", new ClassPathResource("application.yml"));
        MutablePropertySources sources = new MutablePropertySources();
        loaded.forEach(sources::addLast);
        Binder binder = new Binder(ConfigurationPropertySources.from(sources),
                new PropertySourcesPlaceholdersResolver(sources));
        return binder.bind("agent", SubAgentProperties.class).get();
    }

    @Test
    void shippedDefaultsDefineCoderWithTheSandboxShellOnly() throws IOException {
        SubAgentProperties props = bindShippedYaml();

        SubAgentRegistry registry = props.registry();
        SubAgentDefinition coder = registry.find("coder").orElseThrow();
        assertEquals(List.of("mcp_sandbox_shell"), coder.tools());
        assertEquals(20, coder.maxRounds());
        assertEquals("", coder.provider());
        assertEquals("", coder.model());
        assertTrue(coder.systemPrompt().startsWith("You are the code agent."));
        assertEquals(new MultiAgentLimits(2, 3, Duration.ofSeconds(300)), props.limits());
    }

    @Test
    void missingSectionMeansMultiAgentOffWithDefaultLimits() {
        SubAgentProperties props = new Binder(new MapConfigurationPropertySource(Map.of("agent.store", "memory")))
                .bindOrCreate("agent", SubAgentProperties.class);

        assertTrue(props.registry().isEmpty());
        assertEquals(MultiAgentLimits.DEFAULTS, props.limits());
    }

    @Test
    void badEntryFailsWhenTheRegistryIsBuilt() {
        SubAgentProperties props = new Binder(new MapConfigurationPropertySource(Map.of(
                "agent.sub-agents[0].id", "coder",
                "agent.sub-agents[0].description", "d",
                "agent.sub-agents[0].system-prompt-resource", "agents/missing.md",
                "agent.sub-agents[0].tools[0]", "exec")))
                .bind("agent", SubAgentProperties.class).get();

        assertThrows(IllegalArgumentException.class, props::registry);
    }
}
