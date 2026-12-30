package dev.kualu.llm.client;

import dev.kualu.llm.AssistantTurn;
import dev.kualu.llm.ChatMessage;
import dev.kualu.llm.ToolSpec;

import java.util.List;
import java.util.function.Consumer;

/**
 * One model round-trip with function calling: what {@link dev.kualu.llm.tools.ToolLoop}
 * needs from a backend. The implementation is the AgentScope-backed client in
 * {@code llm-agentscope}; the seam keeps the loop, the summariser and the moderator
 * free of framework types.
 *
 * <p>Contract shared by every implementation:
 * <ul>
 *   <li>An empty {@code tools} list omits tool definitions from the request.</li>
 *   <li>The returned turn's {@code usage} is the round's usage, or {@code null} if the
 *       upstream reported none.</li>
 *   <li>Failures surface as {@link dev.kualu.llm.LlmException} with a user-readable
 *       message (see {@link LlmErrorMessages}); a stalled stream fails with
 *       {@link LlmErrorMessages#STALL_MESSAGE}.</li>
 *   <li>Streamed text deltas reach {@code onDelta} as they arrive, on the calling thread
 *       or not, but never after the method returns.</li>
 * </ul>
 */
public interface ChatModelClient {
    default String modelName() { return null; }


    /** The connection this client talks to (base URL, model, idle timeout). */
    LlmConfig config();

    /** Non-streamed round with an optional output-token cap ({@code null} = provider default). */
    AssistantTurn complete(List<ChatMessage> messages, List<ToolSpec> tools, Integer maxTokens);

    /** Non-streamed round with the provider's default output-token cap. */
    default AssistantTurn complete(List<ChatMessage> messages, List<ToolSpec> tools) {
        return complete(messages, tools, null);
    }

    /** Streamed round: text deltas go to {@code onDelta}; the full turn is returned. */
    AssistantTurn completeStream(List<ChatMessage> messages, List<ToolSpec> tools, Consumer<String> onDelta);
}
