package dev.kualu.agentscope;

import dev.kualu.llm.AgentTool;
import dev.kualu.llm.ChatMessage;
import dev.kualu.llm.client.ChatModelClient;
import dev.kualu.llm.tools.ToolLoop;
import dev.kualu.llm.tools.ToolPermissions;
import dev.kualu.llm.tools.TurnRunner;

import java.util.List;
import java.util.Locale;
import java.util.function.Supplier;

/**
 * Which agent loop runs the main chat ({@code llm.turn-loop}, env {@code AGENT_TURN_LOOP}).
 * Temporary: goes away with {@link ToolLoop} (spec react-agent-turn-loop S2.10).
 */
public enum TurnLoop {

    /** Our own loop. It has no permission prompts: every tool runs without asking. */
    TOOL_LOOP {
        @Override
        public TurnRunner runner(ChatModelClient client, Supplier<List<AgentTool>> tools,
                Supplier<List<ChatMessage>> requestPreamble, ToolPermissions permissions) {
            return new ToolLoop(client, tools, requestPreamble);
        }
    },

    /** AgentScope's {@code ReActAgent}. Needs an {@link AgentScopeChatClient}. */
    REACT_AGENT {
        @Override
        public TurnRunner runner(ChatModelClient client, Supplier<List<AgentTool>> tools,
                Supplier<List<ChatMessage>> requestPreamble, ToolPermissions permissions) {
            if (!(client instanceof AgentScopeChatClient agentScope)) {
                throw new IllegalArgumentException("the react-agent turn loop needs an AgentScopeChatClient (got "
                        + client.getClass().getName() + ")");
            }
            return new AgentScopeTurnRunner(agentScope, tools, requestPreamble, permissions);
        }
    };

    /**
     * @param tools           supplies the tool list; evaluated once per turn
     * @param requestPreamble supplies request-only system messages; evaluated once per turn
     * @param permissions     asked before tool calls run; ignored by {@link #TOOL_LOOP}
     */
    public abstract TurnRunner runner(ChatModelClient client, Supplier<List<AgentTool>> tools,
            Supplier<List<ChatMessage>> requestPreamble, ToolPermissions permissions);

    /** Parses {@code tool-loop} or {@code react-agent}. */
    public static TurnLoop of(String value) {
        return switch (value.strip().toLowerCase(Locale.ROOT)) {
            case "tool-loop" -> TOOL_LOOP;
            case "react-agent" -> REACT_AGENT;
            default -> throw new IllegalArgumentException(
                    "unknown turn loop '" + value + "' (expected tool-loop or react-agent)");
        };
    }
}
