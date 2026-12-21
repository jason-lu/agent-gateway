package dev.kualu.web.chat;

import dev.kualu.llm.AssistantTurn;
import dev.kualu.llm.ChatMessage;
import dev.kualu.llm.TokenUsage;
import dev.kualu.llm.ToolSpec;
import dev.kualu.llm.client.ChatModelClient;
import dev.kualu.llm.client.LlmConfig;
import dev.kualu.llm.memory.MemoryCompressor;
import dev.kualu.llm.metrics.TurnTimings;
import dev.kualu.web.llm.LlmSettingsService;
import dev.kualu.web.metrics.TurnMetrics;
import dev.kualu.web.session.InMemorySessionStore;
import dev.kualu.web.session.Session;
import dev.kualu.web.usage.InMemoryTokenUsageStore;
import dev.kualu.web.usage.TokenUsageStore.UserSummary;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Turn and compression token consumption land in the {@link dev.kualu.web.usage.TokenUsageStore}. */
class TokenUsageRecordingTest {

    /** Tool-loop rounds answer with {@code turnUsage}; summarisation with {@code summaryUsage}. */
    static class UsageLlm extends StubChatModel {
        TokenUsage turnUsage = new TokenUsage(100, 20, 120, 0, 5);
        TokenUsage summaryUsage = new TokenUsage(50, 10, 60, 1, 7);

        UsageLlm() {
            super(new LlmConfig("http://localhost", "key", "model"));
        }

        @Override
        public AssistantTurn complete(List<ChatMessage> messages, List<ToolSpec> tools) {
            return new AssistantTurn("REPLY", List.of(), turnUsage);
        }

        public String chat(List<ChatMessage> messages, Integer maxTokens) {
            return "SUMMARY-TEXT";
        }

        /** The compressor calls this overload; keep its usage distinct from turn usage. */
        @Override
        public AssistantTurn complete(List<ChatMessage> messages, List<ToolSpec> tools, Integer maxTokens) {
            return new AssistantTurn(chat(messages, maxTokens), List.of(), summaryUsage);
        }
    }

    @Test
    void chatTurnRecordsOneEvent() {
        InMemoryTokenUsageStore usage = new InMemoryTokenUsageStore();
        Harness harness = harness(usage, new UsageLlm(), null);

        TurnTimings.begin();
        try {
            harness.service().chat(harness.session(), "hello", null, null, null);
        } finally {
            TurnTimings.clear();
        }

        List<UserSummary> summaries = usage.userSummaries(
                Instant.now().minusSeconds(60), Instant.now().plusSeconds(60));
        assertEquals(1, summaries.size());
        assertEquals("ada", summaries.get(0).username());
        assertEquals(100, summaries.get(0).promptTokens());
        assertEquals(20, summaries.get(0).completionTokens());
        assertEquals(120, summaries.get(0).totalTokens());
        assertEquals(5, summaries.get(0).cachedTokens());
    }

    @Test
    void subAgentUsageGetsItsOwnRowAndTheOrchestratorRowIsTheRest() {
        InMemoryTokenUsageStore usage = new InMemoryTokenUsageStore();
        UsageLlm llm = new UsageLlm() {
            @Override
            public AssistantTurn complete(List<ChatMessage> messages, List<ToolSpec> tools) {
                // What UsageRecordingModel does while a delegation runs inside the turn.
                TurnTimings.current().addAgentTokenUsage("coder", new TokenUsage(30, 3, 33, 1, 2));
                return super.complete(messages, tools);
            }
        };
        Harness harness = harness(usage, llm, null);

        TurnTimings timings = TurnTimings.begin();
        try {
            harness.service().chat(harness.session(), "hello", null, null, null);
        } finally {
            TurnTimings.clear();
        }

        assertEquals(new TokenUsage(130, 23, 153, 1, 7), timings.tokenUsage(), "turn total includes coder");
        List<InMemoryTokenUsageStore.Event> events = usage.events();
        assertEquals(2, events.size());
        assertEquals(null, events.get(0).agentId());
        assertEquals(new TokenUsage(100, 20, 120, 0, 5), events.get(0).usage());
        assertEquals("coder", events.get(1).agentId());
        assertEquals(new TokenUsage(30, 3, 33, 1, 2), events.get(1).usage());
        assertEquals(harness.session().id(), events.get(1).sessionId());
        // Aggregates still see the whole turn.
        assertEquals(153, usage.userSummaries(Instant.now().minusSeconds(60), Instant.now().plusSeconds(60))
                .get(0).totalTokens());
    }

    @Test
    void unreportedUsageRecordsNothing() {
        InMemoryTokenUsageStore usage = new InMemoryTokenUsageStore();
        UsageLlm llm = new UsageLlm();
        llm.turnUsage = null;
        Harness harness = harness(usage, llm, null);

        TurnTimings.begin();
        try {
            harness.service().chat(harness.session(), "hello", null, null, null);
        } finally {
            TurnTimings.clear();
        }

        assertEquals(List.of(), usage.userSummaries(
                Instant.now().minusSeconds(60), Instant.now().plusSeconds(60)));
    }

    @Test
    void compressionRunRecordsItsOwnEvent() {
        InMemoryTokenUsageStore usage = new InMemoryTokenUsageStore();
        UsageLlm llm = new UsageLlm();
        Harness harness = harness(usage, llm,
                new MemoryCompressor(llm, 8, 3, null, 4000));
        for (int i = 0; i < 10; i++) {
            harness.session().memory().addUser("u" + i);
            harness.session().memory().addAssistant("a" + i);
        }

        TurnTimings.begin();
        try {
            harness.service().chat(harness.session(), "new question", null, null, null);
        } finally {
            TurnTimings.clear();
        }

        // Turn (120) plus the post-turn fold's summarisation call (60).
        List<UserSummary> summaries = usage.userSummaries(
                Instant.now().minusSeconds(60), Instant.now().plusSeconds(60));
        assertEquals(1, summaries.size());
        assertEquals(180, summaries.get(0).totalTokens());
        assertEquals(1, summaries.get(0).reasoningTokens());
        assertEquals(12, summaries.get(0).cachedTokens());
    }

    private static Harness harness(InMemoryTokenUsageStore usage, ChatModelClient llm, MemoryCompressor compressor) {
        InMemorySessionStore sessions = new InMemorySessionStore();
        Session session = sessions.create("ada", "sys");
        ChatService service = new ChatService(
                sessions,
                llmSettings(llm),
                compressorProvider(compressor),
                List.of(), emptyMcpProvider(), emptyUserMcpProvider(),
                new TurnMetrics(new SimpleMeterRegistry()),
                disabledModeration(),
                Runnable::run,
                dev.kualu.web.memory.SemanticMemory.disabled(),
                usage);
        return new Harness(service, session);
    }

    private record Harness(ChatService service, Session session) {
    }

    @SuppressWarnings("unchecked")
    private static ObjectProvider<dev.kualu.mcp.McpConnectionManager> emptyMcpProvider() {
        return mock(ObjectProvider.class);
    }

    @SuppressWarnings("unchecked")
    private static ObjectProvider<dev.kualu.web.mcp.UserMcpRegistry> emptyUserMcpProvider() {
        return mock(ObjectProvider.class);
    }

    @SuppressWarnings("unchecked")
    private static ObjectProvider<MemoryCompressor> compressorProvider(MemoryCompressor compressor) {
        ObjectProvider<MemoryCompressor> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(compressor);
        return provider;
    }

    private static LlmSettingsService llmSettings(ChatModelClient client) {
        LlmSettingsService settings = mock(LlmSettingsService.class);
        when(settings.clientFor(any(), any(), any())).thenReturn(client);
        when(settings.isConfigured()).thenReturn(client != null);
        return settings;
    }

    private static dev.kualu.web.moderation.ModerationService disabledModeration() {
        return new dev.kualu.web.moderation.ModerationService(
                new dev.kualu.web.moderation.ModerationProperties(false, null, null, null),
                new dev.kualu.web.moderation.InMemoryModerationEventStore(),
                llmSettings(null));
    }
}
