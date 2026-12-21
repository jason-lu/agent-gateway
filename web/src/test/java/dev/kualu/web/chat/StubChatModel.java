package dev.kualu.web.chat;

import dev.kualu.llm.AssistantTurn;
import dev.kualu.llm.ChatMessage;
import dev.kualu.llm.ToolSpec;
import dev.kualu.llm.client.ChatModelClient;
import dev.kualu.llm.client.LlmConfig;

import java.util.List;
import java.util.function.Consumer;

/**
 * Test double for {@link ChatModelClient}: subclasses override the calls a test
 * scripts; anything unscripted fails loudly.
 */
public class StubChatModel implements ChatModelClient {

    private final LlmConfig config;

    public StubChatModel() {
        this(new LlmConfig("http://localhost", "key", "model"));
    }

    public StubChatModel(LlmConfig config) {
        this.config = config;
    }

    @Override
    public LlmConfig config() {
        return config;
    }

    @Override
    public AssistantTurn complete(List<ChatMessage> messages, List<ToolSpec> tools, Integer maxTokens) {
        throw new UnsupportedOperationException("complete(.., maxTokens) not scripted");
    }

    @Override
    public AssistantTurn completeStream(List<ChatMessage> messages, List<ToolSpec> tools, Consumer<String> onDelta) {
        throw new UnsupportedOperationException("completeStream not scripted");
    }
}
