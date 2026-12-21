package dev.kualu.web.chat;

import dev.kualu.llm.ChatMessage;
import dev.kualu.llm.ToolCall;
import dev.kualu.llm.client.ChatModelClient;
import dev.kualu.llm.memory.MemoryCompressor;
import dev.kualu.web.llm.LlmSettingsService;
import dev.kualu.web.metrics.TurnMetrics;
import dev.kualu.web.session.InMemorySessionStore;
import dev.kualu.web.session.Session;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * {@link ChatService#branch}: the "从这里分叉" path. Narrow on purpose — it
 * covers the copy semantics only (prefix cut, summary-marker drop, image
 * inlining, title), not the surrounding chat/persist plumbing.
 */
class SessionBranchTest {

    @Test
    void branchKeepsThroughTheChosenTurnAndDropsTheRest() {
        InMemorySessionStore store = new InMemorySessionStore();
        Session source = store.create("ada", "sys");
        source.memory().replaceAll(List.of(
                ChatMessage.system("sys"),
                ChatMessage.user("q1"),
                ChatMessage.assistant("a1"),
                ChatMessage.user("q2"),
                ChatMessage.assistant("a2"),
                ChatMessage.user("q3"),
                ChatMessage.assistant("a3")));
        ChatService service = service(store);

        Session fork = service.branch(source, 3); // history index 3 = "a2" (q1, a1, q2, a2)

        List<ChatMessage> copied = fork.memory().messages();
        assertEquals(5, copied.size());
        assertEquals("sys", copied.get(0).content());
        assertEquals("q1", copied.get(1).content());
        assertEquals("a1", copied.get(2).content());
        assertEquals("q2", copied.get(3).content());
        assertEquals("a2", copied.get(4).content());
        assertFalse(copied.stream().anyMatch(m -> "q3".equals(m.content()) || "a3".equals(m.content())),
                "turns after the fork point must not be copied");

        // The source keeps its full transcript.
        assertEquals(7, source.memory().messages().size());
        assertEquals("ada", fork.owner());
    }

    @Test
    void branchSkipsHiddenTurnsWhenMappingTheHistoryIndex() {
        InMemorySessionStore store = new InMemorySessionStore();
        Session source = store.create("ada", null);
        // history() sees: "q1", "a1", "q2" — tool traffic and blank assistant stay hidden.
        source.memory().replaceAll(List.of(
                ChatMessage.user("q1"),
                ChatMessage.assistantToolCalls("", List.of(new ToolCall("c1", "exec", "{}"))),
                ChatMessage.tool("dump", "c1"),
                ChatMessage.assistant("a1"),
                ChatMessage.user("q2")));
        ChatService service = service(store);

        assertEquals(3, service.history(source).size());
        Session fork = service.branch(source, 1); // history index 1 = "a1"

        List<ChatMessage> copied = fork.memory().messages();
        assertEquals(4, copied.size());
        assertEquals("q1", copied.get(0).content());
        assertEquals("", copied.get(1).content());
        assertEquals("dump", copied.get(2).content());
        assertEquals("a1", copied.get(3).content());
    }

    @Test
    void branchDropsSummaryMarkersButKeepsFoldedRawTurns() {
        InMemorySessionStore store = new InMemorySessionStore();
        Session source = store.create("ada", "sys");
        source.memory().replaceAll(List.of(
                ChatMessage.system("sys"),
                ChatMessage.user("old question"),
                ChatMessage.assistant("old answer"),
                ChatMessage.system(MemoryCompressor.SUMMARY_PREFIX + "earlier talk"),
                ChatMessage.user("new question"),
                ChatMessage.assistant("new answer")));
        ChatService service = service(store);

        Session fork = service.branch(source, 3); // through "new answer"

        List<ChatMessage> copied = fork.memory().messages();
        assertEquals(5, copied.size());
        assertTrue(copied.stream().noneMatch(m -> m.content().startsWith(MemoryCompressor.SUMMARY_PREFIX)),
                "the summary marker must not travel into the branch");
        assertTrue(copied.stream().anyMatch(m -> "old question".equals(m.content())),
                "folded raw turns must survive in the branch");
        // The branch context is the whole prefix again — nothing folded yet.
        assertEquals(copied, fork.memory().context());
    }

    @Test
    void branchRejectsOutOfRangeIndexes() {
        InMemorySessionStore store = new InMemorySessionStore();
        Session source = store.create("ada", null);
        source.memory().addUser("q1");
        ChatService service = service(store);

        assertThrows(IllegalArgumentException.class, () -> service.branch(source, -1));
        assertThrows(IllegalArgumentException.class, () -> service.branch(source, 1));
    }

    @Test
    void branchTitlesFromTheLastUserTurnInThePrefix() {
        InMemorySessionStore store = new InMemorySessionStore();
        Session source = store.create("ada", null);
        source.memory().replaceAll(List.of(
                ChatMessage.user("第一个问题"),
                ChatMessage.assistant("答案"),
                ChatMessage.user("  第二个\n问题  "),
                ChatMessage.assistant("另一个答案")));
        ChatService service = service(store);

        Session fork = service.branch(source, 2); // through "第二个问题"

        assertEquals("分支 · 第二个 问题", fork.title());
    }

    @Test
    void branchInlinesImageRefsSoTheCopyOutlivesTheSource() {
        ImageStore store = new ImageStore();
        Session source = store.create("ada", null);
        store.putImage(source.id(), "abc123", "data:image/png;base64,PIXELS");
        source.memory().replaceAll(List.of(
                ChatMessage.user("look", List.of("ref:" + source.id() + "/abc123")),
                ChatMessage.assistant("seen")));
        ChatService service = service(store);

        Session fork = service.branch(source, 1);

        List<String> copied = fork.memory().messages().get(0).images();
        assertEquals(List.of("data:image/png;base64,PIXELS"), copied,
                "refs must become inline pixels so the branch is self-contained");
    }

    @Test
    void branchKeepsUnresolvableRefsAsIs() {
        InMemorySessionStore store = new InMemorySessionStore();
        Session source = store.create("ada", null);
        String dangling = "ref:" + source.id() + "/gone";
        source.memory().replaceAll(List.of(
                ChatMessage.user("look", List.of(dangling)),
                ChatMessage.assistant("seen")));
        ChatService service = service(store);

        Session fork = service.branch(source, 1);

        assertEquals(List.of(dangling), fork.memory().messages().get(0).images());
    }

    /** In-memory store that can answer image lookups (the plain one never externalises). */
    private static final class ImageStore extends InMemorySessionStore {
        private final Map<String, String> images = new HashMap<>();

        void putImage(String sessionId, String imageId, String content) {
            images.put(sessionId + "/" + imageId, content);
        }

        @Override
        public Optional<String> findImageContent(String sessionId, String imageId) {
            return Optional.ofNullable(images.get(sessionId + "/" + imageId));
        }
    }

    private static ChatService service(InMemorySessionStore store) {
        return new ChatService(store, emptyLlmSettings(), emptyCompressorProvider(), List.of(),
                emptyMcpProvider(), emptyUserMcpProvider(), testMetrics(), disabledModeration(), Runnable::run);
    }

    @SuppressWarnings("unchecked")
    private static ObjectProvider<dev.kualu.mcp.McpConnectionManager> emptyMcpProvider() {
        return mock(ObjectProvider.class);
    }

    @SuppressWarnings("unchecked")
    private static ObjectProvider<dev.kualu.web.mcp.UserMcpRegistry> emptyUserMcpProvider() {
        return mock(ObjectProvider.class);
    }

    private static LlmSettingsService emptyLlmSettings() {
        LlmSettingsService settings = mock(LlmSettingsService.class);
        when(settings.clientFor(any(), any(), any())).thenReturn((ChatModelClient) null);
        when(settings.isConfigured()).thenReturn(false);
        return settings;
    }

    @SuppressWarnings("unchecked")
    private static ObjectProvider<MemoryCompressor> emptyCompressorProvider() {
        ObjectProvider<MemoryCompressor> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(null);
        return provider;
    }

    private static TurnMetrics testMetrics() {
        return new TurnMetrics(new SimpleMeterRegistry());
    }

    /** Moderation off: these tests exercise fork plumbing, not content safety. */
    private static dev.kualu.web.moderation.ModerationService disabledModeration() {
        return new dev.kualu.web.moderation.ModerationService(
                new dev.kualu.web.moderation.ModerationProperties(false, null, null, null),
                new dev.kualu.web.moderation.InMemoryModerationEventStore(),
                emptyLlmSettings());
    }
}
