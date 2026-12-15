package dev.kualu.llm.agents;

import dev.kualu.llm.AgentTool;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The configured sub-agents and the per-turn permission intersection
 * (spec agentscope-migration S2.11).
 *
 * <p>A sub-agent's tools are its allowlist intersected with the session owner's
 * tools for this turn. A sub-agent whose intersection is empty is not offered at
 * all, so {@code coder} disappears when the session has no {@code exec}. An empty
 * registry means multi-agent is off.
 */
public final class SubAgentRegistry {

    /** A sub-agent offered for one turn, with the tools it may actually use. */
    public record Offered(SubAgentDefinition definition, List<AgentTool> tools) {
        public Offered {
            tools = List.copyOf(tools);
        }
    }

    private final Map<String, SubAgentDefinition> byId;
    private final List<SubAgentDefinition> ordered;

    public SubAgentRegistry(List<SubAgentDefinition> definitions) {
        Map<String, SubAgentDefinition> map = new LinkedHashMap<>();
        for (SubAgentDefinition def : definitions) {
            if (map.putIfAbsent(def.id(), def) != null) {
                throw new IllegalArgumentException("duplicate sub-agent id: " + def.id());
            }
        }
        this.byId = Map.copyOf(map);
        this.ordered = List.copyOf(map.values());
    }

    public static SubAgentRegistry empty() {
        return new SubAgentRegistry(List.of());
    }

    public boolean isEmpty() {
        return ordered.isEmpty();
    }

    public List<SubAgentDefinition> definitions() {
        return ordered;
    }

    public Optional<SubAgentDefinition> find(String id) {
        return Optional.ofNullable(byId.get(id));
    }

    /**
     * Sub-agents to offer the orchestrator this turn, in configuration order.
     *
     * @param sessionTools the owner's tool snapshot for this turn; on duplicate
     *                     names the first entry wins, as in {@code ToolLoop}
     */
    public List<Offered> offeredFor(List<AgentTool> sessionTools) {
        if (ordered.isEmpty()) {
            return List.of();
        }
        Map<String, AgentTool> available = new HashMap<>();
        for (AgentTool tool : sessionTools) {
            available.putIfAbsent(tool.name(), tool);
        }
        List<Offered> offered = new ArrayList<>(ordered.size());
        for (SubAgentDefinition def : ordered) {
            List<AgentTool> granted = new ArrayList<>(def.tools().size());
            for (String name : def.tools()) {
                AgentTool tool = available.get(name);
                if (tool != null) {
                    granted.add(tool);
                }
            }
            if (!granted.isEmpty()) {
                offered.add(new Offered(def, granted));
            }
        }
        return List.copyOf(offered);
    }
}
