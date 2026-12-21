package dev.kualu.web.chat;

import dev.kualu.llm.client.ChatModelClient;
import dev.kualu.web.llm.LlmSettingsService;
import dev.kualu.web.metrics.TurnMetrics;
import dev.kualu.web.session.InMemorySessionStore;
import dev.kualu.web.session.Session;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ChatServiceConcurrencyTest {

    private static TurnMetrics testMetrics() {
        return new TurnMetrics(new SimpleMeterRegistry());
    }

    /** Moderation off: this test exercises lock plumbing, not content safety. */
    private static dev.kualu.web.moderation.ModerationService disabledModeration() {
        return new dev.kualu.web.moderation.ModerationService(
                new dev.kualu.web.moderation.ModerationProperties(false, null, null, null),
                new dev.kualu.web.moderation.InMemoryModerationEventStore(),
                mock(LlmSettingsService.class));
    }

    @Test
    void parallelChatsOnOneSessionDoNotCorruptHistory() throws Exception {
        ChatModelClient client = mock(ChatModelClient.class);
        when(client.complete(anyList(), anyList())).thenAnswer(invocation -> {
            Thread.sleep(5);
            return new dev.kualu.llm.AssistantTurn("ok", List.of());
        });

        InMemorySessionStore store = new InMemorySessionStore();
        Session session = store.create("ada", null);
        ChatService service = new ChatService(
                store,
                llmSettings(client),
                emptyCompressorProvider(),
                List.of(), emptyMcpProvider(), emptyUserMcpProvider(), testMetrics(), disabledModeration(), Runnable::run);

        int workers = 8;
        CountDownLatch start = new CountDownLatch(1);
        var pool = Executors.newFixedThreadPool(workers);
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < workers; i++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    service.chat(session, "hello", null, null, null);
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> future : futures) {
                future.get(5, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }

        assertEquals(workers * 2, session.messageCount());
        assertEquals(workers * 2, store.find("ada", session.id()).orElseThrow().messageCount());
    }

    @Test
    void updateDoesNotResurrectDeletedSession() {
        InMemorySessionStore store = new InMemorySessionStore();
        Session session = store.create("ada", null);
        assertTrue(store.delete("ada", session.id()));
        store.appendMessages(session);
        assertTrue(store.find("ada", session.id()).isEmpty());
    }

    private static LlmSettingsService llmSettings(ChatModelClient client) {
        LlmSettingsService settings = mock(LlmSettingsService.class);
        when(settings.clientFor(any(), any(), any())).thenReturn(client);
        when(settings.isConfigured()).thenReturn(true);
        return settings;
    }

    @SuppressWarnings("unchecked")
    private static org.springframework.beans.factory.ObjectProvider<dev.kualu.llm.memory.MemoryCompressor> emptyCompressorProvider() {
        return mock(org.springframework.beans.factory.ObjectProvider.class);
    }

    @SuppressWarnings("unchecked")
    private static org.springframework.beans.factory.ObjectProvider<dev.kualu.mcp.McpConnectionManager> emptyMcpProvider() {
        return mock(org.springframework.beans.factory.ObjectProvider.class);
    }

    @SuppressWarnings("unchecked")
    private static org.springframework.beans.factory.ObjectProvider<dev.kualu.web.mcp.UserMcpRegistry> emptyUserMcpProvider() {
        return mock(org.springframework.beans.factory.ObjectProvider.class);
    }
}
