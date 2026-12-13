package dev.kualu.agentscope;

import dev.kualu.llm.AgentTool;
import dev.kualu.llm.ChatMessage;
import dev.kualu.llm.client.ChatModelClient;
import dev.kualu.llm.client.LlmClient;
import dev.kualu.llm.client.LlmConfig;
import dev.kualu.llm.memory.ConversationMemory;
import dev.kualu.llm.tools.ToolLoop;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Live smoke against the provider in {@code agent/.env}: one streamed, tool-using turn
 * through {@link ToolLoop}, run on the in-house client and on the AgentScope client.
 *
 * <p>Sends real requests (a few hundred tokens). Never runs unless {@code LIVE_LLM=1}.
 */
@EnabledIfEnvironmentVariable(named = "LIVE_LLM", matches = "1")
class AgentScopeLiveSmokeTest {

    private static final String PROMPT =
            "Call the lookup_code tool with key \"alpha\", then reply with exactly the code it returns and nothing else.";

    @Test
    void sameToolTurnOnBothClients() {
        LlmConfig config = LlmConfig.fromEnvironment(Path.of("../.env"));
        System.out.printf("live smoke: model=%s host=%s%n", config.model(),
                java.net.URI.create(config.baseUrl()).getHost());

        Result legacy = runTurn("legacy", new LlmClient(config));
        Result agentscope = runTurn("agentscope", new AgentScopeChatClient(config));

        for (Result r : List.of(legacy, agentscope)) {
            assertEquals(1, r.toolCalls, r.name + ": tool executed once");
            assertTrue(r.reply.contains("ZX-4417"), r.name + ": reply carries the tool output: " + r.reply);
            assertTrue(r.deltas > 0, r.name + ": streamed deltas");
            assertNotNull(r.usage, r.name + ": final round usage present");
            assertEquals(List.of("user", "assistant", "tool", "assistant"), r.roles, r.name + ": commit order");
        }
    }

    private static Result runTurn(String name, ChatModelClient client) {
        AtomicInteger toolCalls = new AtomicInteger();
        AgentTool lookup = new AgentTool() {
            @Override
            public String name() {
                return "lookup_code";
            }

            @Override
            public String description() {
                return "Returns the secret code for a key.";
            }

            @Override
            public String parametersJson() {
                return "{\"type\":\"object\",\"properties\":{\"key\":{\"type\":\"string\"}},\"required\":[\"key\"]}";
            }

            @Override
            public String execute(String argumentsJson) {
                toolCalls.incrementAndGet();
                return argumentsJson.contains("alpha") ? "ZX-4417" : "unknown key";
            }
        };

        ConversationMemory memory = new ConversationMemory();
        List<String> deltas = new ArrayList<>();
        long start = System.nanoTime();
        String reply = new ToolLoop(client, List.of(lookup)).run(memory, PROMPT, deltas::add);
        long ms = (System.nanoTime() - start) / 1_000_000;

        List<ChatMessage> stored = memory.messages();
        var usage = stored.getLast().usage();
        System.out.printf("[%s] %d ms, tool calls=%d, deltas=%d, reply=%s, usage=%s%n",
                name, ms, toolCalls.get(), deltas.size(), reply.strip(), usage);
        return new Result(name, reply, toolCalls.get(), deltas.size(), usage,
                stored.stream().map(ChatMessage::role).toList());
    }

    private record Result(String name, String reply, int toolCalls, int deltas, Object usage, List<String> roles) {
    }
}
