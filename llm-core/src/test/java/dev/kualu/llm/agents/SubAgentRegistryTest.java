package dev.kualu.llm.agents;

import dev.kualu.llm.AgentTool;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SubAgentRegistryTest {

    private record FakeTool(String name) implements AgentTool {
        @Override public String description() { return name; }
        @Override public String parametersJson() { return "{\"type\":\"object\"}"; }
        @Override public String execute(String argumentsJson) { return "ok"; }
    }

    private static SubAgentDefinition def(String id, List<String> tools) {
        return new SubAgentDefinition(id, "does " + id, "prompt", "", "", tools, 20);
    }

    @Test
    void offersOnlyTheIntersectionOfAllowlistAndSessionTools() {
        SubAgentRegistry registry = new SubAgentRegistry(List.of(def("helper", List.of("exec", "web_search", "missing"))));
        FakeTool exec = new FakeTool("exec");
        FakeTool search = new FakeTool("web_search");

        List<SubAgentRegistry.Offered> offered = registry.offeredFor(List.of(new FakeTool("memory_save"), search, exec));

        assertEquals(1, offered.size());
        assertEquals(List.of(exec, search), offered.get(0).tools(), "allowlist order, session tools only");
    }

    @Test
    void coderIsHiddenWhenTheSessionHasNoExec() {
        SubAgentRegistry registry = new SubAgentRegistry(List.of(def("coder", List.of("exec"))));

        assertTrue(registry.offeredFor(List.of(new FakeTool("web_search"))).isEmpty());
        assertEquals(1, registry.offeredFor(List.of(new FakeTool("exec"))).size());
    }

    @Test
    void duplicateSessionToolNamesFirstEntryWins() {
        SubAgentRegistry registry = new SubAgentRegistry(List.of(def("coder", List.of("exec"))));
        FakeTool first = new FakeTool("exec");

        List<SubAgentRegistry.Offered> offered = registry.offeredFor(List.of(first, new FakeTool("exec")));

        assertSame(first, offered.get(0).tools().get(0));
    }

    @Test
    void keepsConfigurationOrderAndLooksUpById() {
        SubAgentRegistry registry = new SubAgentRegistry(List.of(def("b", List.of("x")), def("a", List.of("x"))));

        assertEquals(List.of("b", "a"), registry.offeredFor(List.of(new FakeTool("x"))).stream()
                .map(o -> o.definition().id()).toList());
        assertEquals("a", registry.find("a").orElseThrow().id());
        assertTrue(registry.find("zzz").isEmpty());
    }

    @Test
    void emptyRegistryMeansMultiAgentOff() {
        SubAgentRegistry registry = SubAgentRegistry.empty();

        assertTrue(registry.isEmpty());
        assertTrue(registry.offeredFor(List.of(new FakeTool("exec"))).isEmpty());
    }

    @Test
    void rejectsDuplicateIds() {
        assertThrows(IllegalArgumentException.class,
                () -> new SubAgentRegistry(List.of(def("coder", List.of("exec")), def("coder", List.of("exec")))));
    }

    @Test
    void definitionValidation() {
        assertThrows(IllegalArgumentException.class, () -> def("Coder", List.of("exec")), "id pattern");
        assertThrows(IllegalArgumentException.class, () -> def("coder", List.of()), "no tools");
        assertThrows(IllegalArgumentException.class, () -> def("coder", List.of("exec", "exec")), "duplicate tool");
        assertThrows(IllegalArgumentException.class,
                () -> new SubAgentDefinition("coder", " ", "p", "", "", List.of("exec"), 20), "blank description");
        assertThrows(IllegalArgumentException.class,
                () -> new SubAgentDefinition("coder", "d", "", "", "", List.of("exec"), 20), "blank prompt");
        assertThrows(IllegalArgumentException.class,
                () -> new SubAgentDefinition("coder", "d", "p", "", "", List.of("exec"), 0), "rounds too low");
        assertThrows(IllegalArgumentException.class,
                () -> new SubAgentDefinition("coder", "d", "p", "", "", List.of("exec"), 31), "rounds over loop cap");

        SubAgentDefinition normalised = new SubAgentDefinition("coder", " d ", " p ", null, " m ", List.of("exec"), 20);
        assertEquals("d", normalised.description());
        assertEquals("", normalised.provider());
        assertEquals("m", normalised.model());
    }

    @Test
    void loadsTheShippedCoderPrompt() {
        String prompt = SubAgentPrompts.load("agents/coder.md");

        assertTrue(prompt.startsWith("You are the code agent."), prompt);
        assertTrue(prompt.contains("## Open issues"));
    }

    @Test
    void promptLoaderRejectsMissingAndEscapingResources() {
        assertThrows(IllegalArgumentException.class, () -> SubAgentPrompts.load("agents/nope.md"));
        assertThrows(IllegalArgumentException.class, () -> SubAgentPrompts.load("../tools/tool-policy.txt"));
        assertThrows(IllegalArgumentException.class, () -> SubAgentPrompts.load("/dev/kualu/llm/agents/coder.md"));
    }

    @Test
    void limitsValidation() {
        assertEquals(new MultiAgentLimits(2, 3, Duration.ofSeconds(300)), MultiAgentLimits.DEFAULTS);
        assertThrows(IllegalArgumentException.class, () -> new MultiAgentLimits(0, 3, Duration.ofSeconds(1)));
        assertThrows(IllegalArgumentException.class, () -> new MultiAgentLimits(2, 0, Duration.ofSeconds(1)));
        assertThrows(IllegalArgumentException.class, () -> new MultiAgentLimits(2, 3, Duration.ZERO));
    }
}
