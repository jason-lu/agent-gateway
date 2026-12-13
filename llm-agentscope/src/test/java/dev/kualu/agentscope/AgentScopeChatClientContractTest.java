package dev.kualu.agentscope;

import dev.kualu.llm.client.ChatModelClient;
import dev.kualu.llm.client.ImageSource;
import dev.kualu.llm.client.LlmConfig;

/** The AgentScope-backed client against the shared contract. */
class AgentScopeChatClientContractTest extends ChatModelClientContractTest {

    @Override
    protected ChatModelClient client(LlmConfig config, ImageSource images) {
        return new AgentScopeChatClient(config, images);
    }
}
