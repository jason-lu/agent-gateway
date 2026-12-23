package dev.kualu.agentscope;

import dev.kualu.llm.AgentTool;
import dev.kualu.llm.ChatMessage;
import dev.kualu.llm.client.ChatModelClient;
import dev.kualu.llm.tools.ToolLoop;
import dev.kualu.llm.tools.TurnRunner;

import java.util.List;
import java.util.Locale;
import java.util.function.Supplier;

/**
 * Which agent loop runs the main chat ({@code llm.turn-loop}, env {@code AGENT_TURN_LOOP}).
 * Temporary: goes away with {@link ToolLoop} (spec react-agent-turn-loop S2.10).
 */
public enum TurnLoop {

    /** Our own loop. */
    TOOL_LOOP {
        @Override
        public TurnRunner runner(ChatModelClient client, Supplier<List<AgentTool>> tools,
                Supplier<List<ChatMessage>> requestPreamble) {
            return new ToolLoop(client, tools, requestPreamble);
        }
    },

    /** AgentScope's {@code ReActAgent}. Needs an {@link AgentScopeChatClient}. */
    REACT_AGENT {
        @Override
        public TurnRunner runner(ChatModelClient client, Supplier<List<AgentTool>> tools,
                Supplier<List<ChatMessage>> requestPreamble) {
            if (!(client instanceof AgentScopeChatClient agentScope)) {
                throw new IllegalArgumentException("the react-agent turn loop needs an AgentScopeChatClient (got "
                        + client.getClass().getName() + ")");
            }
            return new AgentScopeTurnRunner(agentScope, tools, requestPreamble);
        }
    };

    /**
     * @param tools           supplies the tool list; evaluated once per turn
     * @param requestPreamble supplies request-only system messages; evaluated once per turn
     */
    public abstract TurnRunner runner(ChatModelClient client, Supplier<List<AgentTool>> tools,
            Supplier<List<ChatMessage>> requestPreamble);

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
