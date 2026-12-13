package dev.kualu.agentscope;

import dev.kualu.llm.client.ChatModelClient;
import dev.kualu.llm.client.ImageSource;
import dev.kualu.llm.client.LlmClient;
import dev.kualu.llm.client.LlmConfig;

/** The in-house client against the shared contract (the reference behaviour). */
class LlmClientContractTest extends ChatModelClientContractTest {

    @Override
    protected ChatModelClient client(LlmConfig config, ImageSource images) {
        return new LlmClient(new dev.kualu.http.HttpClient(), config, images);
    }
}
