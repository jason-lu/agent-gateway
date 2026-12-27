package dev.kualu.web.permission;

import dev.kualu.agentscope.SubAgentDelegation;
import dev.kualu.llm.AgentTool;
import dev.kualu.llm.ToolCall;
import dev.kualu.llm.tools.ToolPermissions;
import dev.kualu.mcp.McpToolAdapter;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Who has to be asked in one turn. Every MCP tool asks, except on shared servers the operator
 * marked as trusted. A delegation asks if the sub-agent has a tool that would ask, because calls
 * inside a sub-agent can't.
 *
 * <p>Filled while the turn's tool list is put together, in the same order: if two tools have the
 * same name, the first one is the one that runs, so it is also the one that counts here.
 */
public final class TurnPermissions implements ToolPermissions {

    /** Wire-name prefix of every MCP tool. */
    private static final String MCP_PREFIX = "mcp_";

    final String owner;
    final String sessionId;
    final PermissionChannel channel;
    private final ToolPermissionService service;

    private final Map<String, ToolGrant> mcpTools = new HashMap<>();
    private final Set<String> trusted = new HashSet<>();
    private final Map<String, List<String>> delegations = new HashMap<>();

    TurnPermissions(ToolPermissionService service, String owner, String sessionId, PermissionChannel channel) {
        this.service = service;
        this.owner = owner;
        this.sessionId = sessionId;
        this.channel = channel;
    }

    /** Tools from the user's own servers. They are never trusted. */
    public void addOwn(List<AgentTool> tools) {
        add(ToolGrant.Scope.OWN, tools, Set.of());
    }

    /** Tools from the operator's servers. */
    public void addShared(List<AgentTool> tools, Set<String> trustedServers) {
        add(ToolGrant.Scope.SHARED, tools, trustedServers);
    }

    private void add(ToolGrant.Scope scope, List<AgentTool> tools, Set<String> trustedServers) {
        for (AgentTool tool : tools) {
            if (tool instanceof McpToolAdapter mcp && mcpTools.putIfAbsent(
                    mcp.name(), new ToolGrant(scope, mcp.serverName(), mcp.toolName())) == null
                    && trustedServers.contains(mcp.serverName())) {
                trusted.add(mcp.name());
            }
        }
    }

    public void addDelegations(List<AgentTool> tools) {
        for (AgentTool tool : tools) {
            if (tool instanceof SubAgentDelegation.Delegate delegate) {
                delegations.putIfAbsent(tool.name(),
                        delegate.innerTools().stream().map(AgentTool::name).toList());
            }
        }
    }

    @Override
    public boolean asks(String toolName) {
        if (!service.enabled()) {
            return false;
        }
        List<String> inner = delegations.get(toolName);
        if (inner != null) {
            return inner.stream().anyMatch(this::asks);
        }
        ToolGrant grant = mcpTools.get(toolName);
        if (grant == null) {
            // An MCP tool we know nothing about asks; built-in tools don't.
            return toolName.startsWith(MCP_PREFIX);
        }
        return !trusted.contains(toolName) && !service.isGranted(owner, grant);
    }

    @Override
    public List<Answer> ask(List<ToolCall> calls) {
        return service.ask(this, calls);
    }

    /** What "always allow" would store for this tool, or {@code null} if it can't be offered. */
    ToolGrant grantFor(String toolName) {
        return mcpTools.get(toolName);
    }
}
