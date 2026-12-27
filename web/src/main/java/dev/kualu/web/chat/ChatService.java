package dev.kualu.web.chat;

import dev.kualu.agentscope.SubAgentDelegation;
import dev.kualu.agentscope.TurnLoop;
import dev.kualu.llm.AgentEvent;
import dev.kualu.llm.AgentTool;
import dev.kualu.llm.ChatMessage;
import dev.kualu.llm.agents.MultiAgentLimits;
import dev.kualu.llm.agents.SubAgentRegistry;
import dev.kualu.llm.TokenUsage;
import dev.kualu.llm.ToolEvent;
import dev.kualu.llm.ToolSpec;
import dev.kualu.llm.client.ChatModelClient;
import dev.kualu.llm.LlmException;
import dev.kualu.llm.memory.ContextBreakdown;
import dev.kualu.llm.memory.ConversationMemory;
import dev.kualu.llm.memory.MemoryCompressor;
import dev.kualu.llm.metrics.TurnTimings;
import dev.kualu.llm.tools.ToolLoop;
import dev.kualu.llm.tools.TurnRunner;
import dev.kualu.mcp.McpConnectionManager;
import dev.kualu.web.api.ApiDtos.ContextStatsResponse;
import dev.kualu.web.api.ApiDtos.HistoryMessage;
import dev.kualu.web.api.ApiDtos.RawMessage;
import dev.kualu.web.api.ApiDtos.RawToolCall;
import dev.kualu.web.config.LlmProperties;
import dev.kualu.web.llm.LlmSettingsService;
import dev.kualu.web.memory.SemanticMemory;
import dev.kualu.web.mcp.UserMcpRegistry;
import dev.kualu.web.metrics.TurnMetrics;
import dev.kualu.web.permission.InMemoryToolGrantStore;
import dev.kualu.web.permission.PermissionChannel;
import dev.kualu.web.permission.PermissionProperties;
import dev.kualu.web.permission.ToolPermissionService;
import dev.kualu.web.permission.TurnPermissions;
import dev.kualu.web.session.ImageRef;
import dev.kualu.web.session.Session;
import dev.kualu.web.session.SessionStore;
import dev.kualu.web.usage.InMemoryTokenUsageStore;
import dev.kualu.web.usage.TokenUsageStore;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

/**
 * Turns HTTP chat operations into llm-core calls and session updates.
 * Tool calls (built-in + MCP tools) are run by the {@link TurnRunner} inside the turn;
 * the tool list is re-read every turn so MCP tools can come and go.
 *
 * <p>A turn holds {@link Session#turnLock()} from start to end, which can include
 * minutes of waiting for the user's permission. It works on a copy of the session
 * memory and publishes the result at the end, so reading the session never waits for
 * a turn and only ever shows finished, moderated turns.
 *
 * <p>Memory compression runs after the turn, on a background executor: the fold
 * plan is taken under the memory lock, the summarisation call runs outside any lock
 * (so a slow model cannot block the next turn), and the fold is applied under
 * the turn lock. The turn that crosses the threshold therefore pays one
 * uncompressed payload instead of waiting for the summariser.
 */
@Service
public class ChatService {
    private static final Logger log = LoggerFactory.getLogger(ChatService.class);

    /** Listing titles stay one short line. */
    private static final int TITLE_MAX_CHARS = 40;

    private final SessionStore sessionStore;
    private final LlmSettingsService llmSettings;
    private final MemoryCompressor compressor;
    private final List<AgentTool> staticTools;
    private final ObjectProvider<McpConnectionManager> mcpManagers;
    private final ObjectProvider<UserMcpRegistry> userMcpRegistries;
    private final TurnMetrics turnMetrics;
    private final dev.kualu.web.moderation.ModerationService moderation;
    private final SemanticMemory semanticMemory;
    private final TokenUsageStore tokenUsageStore;
    private final Executor compressExecutor;
    private final SubAgentDelegation subAgents;
    private final TurnLoop turnLoop;
    private final ToolPermissionService toolPermissions;

    @Autowired
    public ChatService(
            SessionStore sessionStore,
            LlmSettingsService llmSettings,
            ObjectProvider<MemoryCompressor> compressors,
            List<AgentTool> tools,
            ObjectProvider<McpConnectionManager> mcpManagers,
            ObjectProvider<UserMcpRegistry> userMcpRegistries,
            TurnMetrics turnMetrics,
            dev.kualu.web.moderation.ModerationService moderation,
            SemanticMemory semanticMemory,
            TokenUsageStore tokenUsageStore,
            SubAgentDelegation subAgents,
            LlmProperties llmProperties,
            ToolPermissionService toolPermissions) {
        this(sessionStore, llmSettings, compressors, tools, mcpManagers, userMcpRegistries,
                turnMetrics, moderation, newDaemonExecutor(), semanticMemory, tokenUsageStore, subAgents,
                llmProperties.turnLoop(), toolPermissions);
        log.info("chat turns run on {}", turnLoop);
    }

    /** Visible for tests: semantic memory off (keeps older call sites compiling). */
    ChatService(
            SessionStore sessionStore,
            LlmSettingsService llmSettings,
            ObjectProvider<MemoryCompressor> compressors,
            List<AgentTool> tools,
            ObjectProvider<McpConnectionManager> mcpManagers,
            ObjectProvider<UserMcpRegistry> userMcpRegistries,
            TurnMetrics turnMetrics,
            dev.kualu.web.moderation.ModerationService moderation,
            Executor compressExecutor) {
        this(sessionStore, llmSettings, compressors, tools, mcpManagers, userMcpRegistries,
                turnMetrics, moderation, compressExecutor, SemanticMemory.disabled(), new InMemoryTokenUsageStore());
    }

    /** Visible for tests: lets them run compression inline (e.g. {@code Runnable::run}). */
    ChatService(
            SessionStore sessionStore,
            LlmSettingsService llmSettings,
            ObjectProvider<MemoryCompressor> compressors,
            List<AgentTool> tools,
            ObjectProvider<McpConnectionManager> mcpManagers,
            ObjectProvider<UserMcpRegistry> userMcpRegistries,
            TurnMetrics turnMetrics,
            dev.kualu.web.moderation.ModerationService moderation,
            Executor compressExecutor,
            SemanticMemory semanticMemory) {
        this(sessionStore, llmSettings, compressors, tools, mcpManagers, userMcpRegistries,
                turnMetrics, moderation, compressExecutor, semanticMemory, new InMemoryTokenUsageStore());
    }

    /** Visible for tests: full control, including the usage store under test; no sub-agents. */
    ChatService(
            SessionStore sessionStore,
            LlmSettingsService llmSettings,
            ObjectProvider<MemoryCompressor> compressors,
            List<AgentTool> tools,
            ObjectProvider<McpConnectionManager> mcpManagers,
            ObjectProvider<UserMcpRegistry> userMcpRegistries,
            TurnMetrics turnMetrics,
            dev.kualu.web.moderation.ModerationService moderation,
            Executor compressExecutor,
            SemanticMemory semanticMemory,
            TokenUsageStore tokenUsageStore) {
        this(sessionStore, llmSettings, compressors, tools, mcpManagers, userMcpRegistries,
                turnMetrics, moderation, compressExecutor, semanticMemory, tokenUsageStore,
                new SubAgentDelegation(SubAgentRegistry.empty(), MultiAgentLimits.DEFAULTS), TurnLoop.TOOL_LOOP,
                new ToolPermissionService(
                        new PermissionProperties(true, Duration.ofMinutes(5)), new InMemoryToolGrantStore()));
    }

    /** Visible for tests: full control, sub-agent delegation and the turn loop included. */
    ChatService(
            SessionStore sessionStore,
            LlmSettingsService llmSettings,
            ObjectProvider<MemoryCompressor> compressors,
            List<AgentTool> tools,
            ObjectProvider<McpConnectionManager> mcpManagers,
            ObjectProvider<UserMcpRegistry> userMcpRegistries,
            TurnMetrics turnMetrics,
            dev.kualu.web.moderation.ModerationService moderation,
            Executor compressExecutor,
            SemanticMemory semanticMemory,
            TokenUsageStore tokenUsageStore,
            SubAgentDelegation subAgents,
            TurnLoop turnLoop,
            ToolPermissionService toolPermissions) {
        this.subAgents = subAgents;
        this.turnLoop = turnLoop;
        this.toolPermissions = toolPermissions;
        this.sessionStore = sessionStore;
        this.llmSettings = llmSettings;
        this.compressor = compressors.getIfAvailable();
        this.staticTools = List.copyOf(tools);
        this.mcpManagers = mcpManagers;
        this.userMcpRegistries = userMcpRegistries;
        this.turnMetrics = turnMetrics;
        this.moderation = moderation;
        this.compressExecutor = compressExecutor;
        this.semanticMemory = semanticMemory;
        this.tokenUsageStore = tokenUsageStore;
    }

    private static ExecutorService newDaemonExecutor() {
        return Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "memory-compress");
            t.setDaemon(true);
            return t;
        });
    }

    /**
     * Stores one consumption event for the owner. Statistics persistence must
     * never fail a turn, so errors are logged and dropped.
     */
    private void recordUsageQuietly(Session session, TokenUsage usage) {
        recordUsageQuietly(session, null, usage);
    }

    private void recordUsageQuietly(Session session, String agentId, TokenUsage usage) {
        if (usage == null || usage.isEmpty()) {
            return;
        }
        try {
            tokenUsageStore.record(session.owner(), session.id(), agentId, usage, Instant.now());
        } catch (RuntimeException ex) {
            log.warn("token-usage record failed for session={}", session.id(), ex);
        }
    }

    /**
     * Stores a chat turn's usage: one orchestrator row (the turn total minus the
     * sub-agents' shares) plus one row per sub-agent (spec S2.11, V17), so the rows
     * still sum to the turn total.
     */
    private void recordTurnUsageQuietly(Session session, TurnTimings collector) {
        if (collector == null) {
            return;
        }
        TokenUsage total = collector.tokenUsage();
        Map<String, TokenUsage> byAgent = collector.agentTokenUsage();
        TokenUsage orchestrator = total;
        for (TokenUsage share : byAgent.values()) {
            orchestrator = minus(orchestrator, share);
        }
        recordUsageQuietly(session, null, orchestrator);
        byAgent.forEach((agentId, usage) -> recordUsageQuietly(session, agentId, usage));
    }

    private static TokenUsage minus(TokenUsage a, TokenUsage b) {
        if (a == null || b == null) {
            return a;
        }
        return new TokenUsage(
                Math.max(0, a.promptTokens() - b.promptTokens()),
                Math.max(0, a.completionTokens() - b.completionTokens()),
                Math.max(0, a.totalTokens() - b.totalTokens()),
                Math.max(0, a.reasoningTokens() - b.reasoningTokens()),
                Math.max(0, a.cachedTokens() - b.cachedTokens()));
    }

    @PreDestroy
    void shutdown() {
        if (compressExecutor instanceof ExecutorService service) {
            service.shutdown();
        }
    }

    /**
     * One turn's tool view: static beans (web search) bound to the owner via
     * {@link AgentTool#forUser}, the owner's own MCP tools, and the
     * shared {@code mcp.json} tools — minus any shared server the owner redefines
     * under the same name. The owner's semantic-memory tools ride along when the
     * feature is on. Re-read every turn so tools can come and go.
     *
     * @param permissions learns where each MCP tool comes from
     */
    private List<AgentTool> toolsFor(String owner, TurnPermissions permissions) {
        List<AgentTool> all = new ArrayList<>(staticTools.size());
        for (AgentTool tool : staticTools) {
            all.add(tool.forUser(owner));
        }
        all.addAll(semanticMemory.toolsFor(owner));
        Set<String> overridden = Set.of();
        UserMcpRegistry registry = userMcpRegistries.getIfAvailable();
        if (registry != null) {
            UserMcpRegistry.UserTools userTools = registry.toolsFor(owner);
            all.addAll(userTools.tools());
            permissions.addOwn(userTools.tools());
            overridden = userTools.serverNames();
        }
        McpConnectionManager manager = mcpManagers.getIfAvailable();
        if (manager != null) {
            List<AgentTool> shared = manager.toolsExcluding(overridden);
            all.addAll(shared);
            permissions.addShared(shared, manager.trustedServers());
        }
        return dev.kualu.llm.tools.LazyTools.wrap(all);
    }

    /**
     * Per-turn loop: the tool list is re-read from the owner's MCP managers on
     * run(), and the semantic-memory preamble (policy + {@code 【用户记忆】} block)
     * is rebuilt per request — request-only, never stored.
     */
    private TurnRunner turnRunner(Session session, ChatModelClient client, String userContent) {
        return turnRunner(session, client, userContent, null, null, null);
    }

    /** @param channel asks the user about tool calls; {@code null} denies the calls that need it */
    private TurnRunner turnRunner(Session session, ChatModelClient client, String userContent,
            Consumer<AgentEvent> onAgent, Consumer<ToolEvent> onTool, PermissionChannel channel) {
        String owner = session.owner();
        TurnPermissions permissions = toolPermissions.forTurn(owner, session.id(), channel);
        return turnLoop.runner(client,
                () -> withSubAgents(session, client, toolsFor(owner, permissions), onAgent, onTool, permissions),
                () -> semanticMemory.preamble(owner, userContent), permissions);
    }

    /**
     * Adds the turn's delegate tools (spec agentscope-migration S2.11). Sub-agents get
     * the owner's tools minus delegate tools, a blank model means the session's
     * client, and their results pass the output moderation gate. Their activity goes
     * to {@code onAgent} / {@code onTool} (P4.3).
     */
    private List<AgentTool> withSubAgents(Session session, ChatModelClient sessionClient, List<AgentTool> tools,
            Consumer<AgentEvent> onAgent, Consumer<ToolEvent> onTool, TurnPermissions permissions) {
        if (!subAgents.enabled()) {
            return tools;
        }
        List<AgentTool> delegates = subAgents.toolsFor(tools, new SubAgentDelegation.TurnContext(
                session.owner(), session.id(),
                def -> def.model().isBlank()
                        ? sessionClient
                        : llmSettings.clientForModel(def.provider(), def.model()),
                text -> moderation.gateDelegated(session.owner(), session.id(), text),
                onAgent, onTool));
        if (delegates.isEmpty()) {
            return tools;
        }
        permissions.addDelegations(delegates);
        List<AgentTool> all = new ArrayList<>(tools.size() + delegates.size());
        all.addAll(tools);
        all.addAll(delegates);
        return all;
    }

    public boolean isLlmConfigured() {
        return llmSettings.isConfigured();
    }

    /**
     * One turn, picking the upstream from the requested (provider, model) — see
     * {@link LlmSettingsService#clientFor}. Falls back to the owner's saved choice
     * and then to the primary provider's default model.
     */
    public String chat(Session session, String content, List<String> images, String providerId, String model) {
        ChatModelClient client = requireLlm(session.owner(), providerId, model);
        // Captured up front: an inline compressor (tests) rebinds the thread-local
        // collector, but this reference keeps the turn's totals readable.
        TurnTimings collector = TurnTimings.current();
        synchronized (session.turnLock()) {
            ConversationMemory memory = workingCopy(session);
            String effective = gateInput(session, memory, content);
            try {
                // The tool loop commits the user turn, any tool rounds, and the reply.
                String reply = turnRunner(session, client, effective).run(memory, effective, images);
                String finalReply = moderation.gateOutput(memory, session.owner(), session.id(), reply);
                publish(session, memory);
                scheduleCompress(session);
                return finalReply;
            } catch (LlmException ex) {
                copyBack(session, memory);
                throw new UpstreamLlmException(ex.getMessage(), ex);
            } catch (RuntimeException ex) {
                copyBack(session, memory);
                throw ex;
            } finally {
                recordTurnUsageQuietly(session, collector);
            }
        }
    }

    public String chatStream(Session session, String content, List<String> images, String providerId, String model,
            Consumer<String> onDelta, Consumer<ToolEvent> onTool) {
        return chatStream(session, content, images, providerId, model, onDelta, onTool, null, null);
    }

    /**
     * Streamed turn. {@code onAgent} receives sub-agent delegation start/end
     * (spec S2.11); sub-agent tool calls arrive on {@code onTool} with
     * {@link ToolEvent#agentId()} set. Neither passes the moderation segment gate.
     * {@code permissions} asks the user before tools run that need consent; without it
     * those calls are denied.
     */
    public String chatStream(Session session, String content, List<String> images, String providerId, String model,
            Consumer<String> onDelta, Consumer<ToolEvent> onTool, Consumer<AgentEvent> onAgent,
            PermissionChannel permissions) {
        ChatModelClient client = requireLlm(session.owner(), providerId, model);
        // See chat(): the inline compressor rebinds the thread-local, not this reference.
        TurnTimings collector = TurnTimings.current();
        synchronized (session.turnLock()) {
            ConversationMemory memory = workingCopy(session);
            String effective = gateInput(session, memory, content);
            // Segments are checked (and masked) before they reach the client; a
            // BLOCK finding aborts the run with ModerationBlockedException.
            var gate = moderation.enabled()
                    ? moderation.segmentGate(onDelta, session.owner(), session.id())
                    : null;
            Consumer<String> sink = gate != null ? gate : onDelta;
            try {
                // Tool events are loop metadata, not model text: they bypass the
                // moderation segment gate and reach the caller unchanged.
                String reply = turnRunner(session, client, effective, onAgent, onTool, permissions)
                        .run(memory, effective, images, sink, onTool);
                if (gate != null) {
                    gate.finish();
                }
                String finalReply = moderation.gateOutput(memory, session.owner(), session.id(), reply);
                publish(session, memory);
                scheduleCompress(session);
                return finalReply;
            } catch (dev.kualu.llm.moderation.ModerationBlockedException ex) {
                // Segment abort: the tool loop already committed the partial reply,
                // so replace it with the standard refusal before persisting.
                moderation.applyOutputBlock(memory, session.owner(), session.id(), ex.hit());
                publish(session, memory);
                throw ex;
            } catch (RuntimeException ex) {
                // Mid-stream failure (client disconnect, emitter timeout, upstream cut):
                // the tool loop has already committed whatever happened, so the turn
                // survives instead of being lost.
                publish(session, memory);
                throw ex instanceof LlmException llm
                        ? new UpstreamLlmException(llm.getMessage(), llm)
                        : ex;
            } finally {
                recordTurnUsageQuietly(session, collector);
            }
        }
    }

    /** What a turn works on. The caller holds the turn lock, so nobody changes the original meanwhile. */
    private static ConversationMemory workingCopy(Session session) {
        synchronized (session.memory()) {
            return new ConversationMemory().replaceAll(session.memory().messages());
        }
    }

    /** Makes a turn's result visible and durable. The caller holds the turn lock. */
    private void publish(Session session, ConversationMemory turn) {
        copyBack(session, turn);
        persistAppendedQuietly(session);
    }

    /** On its own for a failed non-streamed turn: it stays in memory, and the next persist stores it. */
    private static void copyBack(Session session, ConversationMemory turn) {
        synchronized (session.memory()) {
            session.memory().replaceAll(turn.messages());
        }
    }

    /**
     * Input moderation under the turn lock. On BLOCK the placeholder turn is
     * already in the memory; it is persisted before the exception propagates.
     */
    private String gateInput(Session session, ConversationMemory memory, String content) {
        try {
            return moderation.gateInput(memory, session.owner(), session.id(), content);
        } catch (dev.kualu.llm.moderation.ModerationBlockedException ex) {
            publish(session, memory);
            throw ex;
        }
    }

    public List<HistoryMessage> history(Session session) {
        synchronized (session.memory()) {
            return session.memory().messages().stream()
                    .filter(ChatService::visibleInHistory)
                    .map(message -> new HistoryMessage(message.role(), message.content(),
                            message.images() == null ? null : message.images().stream()
                                    .map(ChatService::toDisplayUrl)
                                    .toList()))
                    .toList();
        }
    }

    /**
     * The unfiltered message log for debug exports: system prompts, compression
     * summaries, and tool traffic included. Unlike {@link #history}, images are
     * returned as stored and blank assistant turns are kept.
     */
    public List<RawMessage> rawHistory(Session session) {
        synchronized (session.memory()) {
            return session.memory().messages().stream()
                    .map(message -> new RawMessage(
                            message.role(),
                            message.content(),
                            message.toolCallId(),
                            message.toolCalls() == null ? null : message.toolCalls().stream()
                                    .map(call -> new RawToolCall(call.id(), call.name(), call.arguments()))
                                    .toList(),
                            message.images(),
                            message.usage()))
                    .toList();
        }
    }

    /**
     * Forks a new session from {@code source}: every raw turn up to and including
     * {@code historyIndex} (an index into {@link #history}) is copied over, and the
     * source is left untouched. Summary markers are dropped — compression never
     * deletes raw turns, so the branch starts from the full transcript of the
     * prefix and the model sees the forked window verbatim. Tool digests stay as
     * stored: their raw text was already replaced in the source. Image refs are
     * resolved to content so the branch outlives the source session.
     *
     * @throws IllegalArgumentException when {@code historyIndex} is out of range
     */
    public Session branch(Session source, int historyIndex) {
        List<ChatMessage> prefix;
        String title;
        synchronized (source.memory()) {
            List<ChatMessage> all = source.memory().messages();
            int cutoff = historyToRawIndex(all, historyIndex);
            prefix = new ArrayList<>(cutoff + 1);
            for (int i = 0; i <= cutoff; i++) {
                ChatMessage message = all.get(i);
                if (isSummaryMarker(message)) {
                    continue;
                }
                prefix.add(resolveImages(message));
            }
            title = branchTitle(prefix);
        }
        Session target = sessionStore.create(source.owner(), null);
        target.setTitle(title);
        target.memory().replaceAll(prefix);
        sessionStore.appendMessages(target);
        return target;
    }

    /**
     * Maps an index into the {@link #history} listing to its raw position in
     * {@code all}. The two listings share {@link #visibleInHistory}, so tool
     * traffic and blank assistant turns shift the raw index without appearing
     * in the listing.
     */
    private static int historyToRawIndex(List<ChatMessage> all, int historyIndex) {
        if (historyIndex < 0) {
            throw new IllegalArgumentException("history index must be >= 0 (got " + historyIndex + ")");
        }
        int seen = 0;
        for (int i = 0; i < all.size(); i++) {
            if (visibleInHistory(all.get(i))) {
                if (seen == historyIndex) {
                    return i;
                }
                seen++;
            }
        }
        throw new IllegalArgumentException(
                "history index out of range: " + historyIndex + " (visible turns: " + seen + ")");
    }

    /** Turns the chat window renders: every user turn, and assistant turns that say something. */
    private static boolean visibleInHistory(ChatMessage message) {
        return "user".equals(message.role())
                || ("assistant".equals(message.role()) && !message.content().isBlank());
    }

    private static boolean isSummaryMarker(ChatMessage message) {
        return "system".equals(message.role())
                && message.content().startsWith(MemoryCompressor.SUMMARY_PREFIX);
    }

    /** "分支 · <last user snippet>" so a fork is easy to spot in the sidebar. */
    private static String branchTitle(List<ChatMessage> prefix) {
        String lastUser = null;
        for (ChatMessage message : prefix) {
            if ("user".equals(message.role()) && !message.content().isBlank()) {
                lastUser = message.content();
            }
        }
        return lastUser == null ? "分支" : "分支 · " + deriveTitle(lastUser);
    }

    /**
     * Inlines externalised image pixels so the copy is self-contained: the store
     * keys image rows by session, so a raw ref would dangle once the source
     * session is deleted. Unresolvable refs are kept as-is (reachable while the
     * source lives).
     */
    private ChatMessage resolveImages(ChatMessage message) {
        List<String> images = message.images();
        if (images == null || images.isEmpty()) {
            return message;
        }
        List<String> resolved = new ArrayList<>(images.size());
        boolean changed = false;
        for (String image : images) {
            if (ImageRef.isRef(image)) {
                String content = sessionStore
                        .findImageContent(ImageRef.sessionIdOf(image), ImageRef.imageIdOf(image))
                        .orElse(null);
                if (content != null) {
                    resolved.add(content);
                    changed = true;
                    continue;
                }
            }
            resolved.add(image);
        }
        if (!changed) {
            return message;
        }
        return new ChatMessage(message.role(), message.content(), message.toolCallId(),
                message.toolCalls(), resolved, message.usage());
    }

    /**
     * Estimated token breakdown of what the next request would carry for this
     * session: the request-only prompts (tool policy, memory preamble), the
     * context view of the conversation, tool-call traffic, and the tool
     * definitions split into built-in ("skill") and MCP. The conversation part
     * reflects the bounded context view, so turns already folded into the
     * summary are not double-counted.
     */
    public ContextStatsResponse contextStats(Session session) {
        synchronized (session.memory()) {
            List<AgentTool> tools = toolsFor(session.owner(),
                    toolPermissions.forTurn(session.owner(), session.id(), null));
            List<ToolSpec> specs = tools.stream().map(ToolSpec::of).toList();
            List<ChatMessage> requestOnly = new ArrayList<>(2);
            if (!specs.isEmpty()) {
                // Mirrors ToolLoop: the policy leads the request whenever tools are on offer.
                requestOnly.add(ChatMessage.system(ToolLoop.TOOL_POLICY));
            }
            requestOnly.addAll(semanticMemory.previewPreamble(session.owner(), lastUserContent(session)));
            ContextBreakdown breakdown = ContextBreakdown.of(
                    session.memory().context(), requestOnly, specs);
            return new ContextStatsResponse(
                    breakdown.promptTokens(), breakdown.historyTokens(), breakdown.toolCallTokens(),
                    breakdown.skillTokens(), breakdown.mcpTokens(), breakdown.totalTokens());
        }
    }

    /**
     * The newest user turn, as the anchor the memory block's relevance ranking
     * would use for the next request. Blank when the session has no user turn yet.
     */
    private static String lastUserContent(Session session) {
        List<ChatMessage> all = session.memory().messages();
        for (int i = all.size() - 1; i >= 0; i--) {
            if ("user".equals(all.get(i).role())) {
                return all.get(i).content();
            }
        }
        return "";
    }

    /**
     * Stored image refs become fetchable URLs under the session the ref names
     * (a forked branch may carry pixels whose rows live in another session);
     * data URIs and http(s) URLs pass through.
     */
    private static String toDisplayUrl(String image) {
        return ImageRef.isRef(image)
                ? "/api/v1/sessions/" + ImageRef.sessionIdOf(image) + "/images/" + ImageRef.imageIdOf(image)
                : image;
    }

    /**
     * Best-effort compression after the turn: never on the user's critical path.
     * Two stages: bulky tool results are digested first, and the conversation is
     * folded into the summary only when that is not enough. Each stage snapshots
     * its plan under the memory lock, runs the summarisation call outside it,
     * and applies (plus a persist) under the turn lock: a fold in the middle of a turn
     * would be overwritten when that turn publishes its copy.
     */
    private void scheduleCompress(Session session) {
        if (compressor == null || !compressor.shouldCompress(session.memory())) {
            return;
        }
        compressExecutor.execute(() -> runCompression(session));
    }

    private void runCompression(Session session) {
        // The executor thread may have inherited the submitting turn's collector.
        TurnTimings.clear();
        TurnTimings timings = TurnTimings.begin();
        long startedAt = System.nanoTime();
        boolean fired = false;
        int summaryChars = 0;
        try {
            summaryChars += runToolDigest(session);
            boolean over;
            synchronized (session.memory()) {
                over = compressor.stillOverThreshold(session.memory());
            }
            if (summaryChars > 0 && !over) {
                fired = true;
            } else {
                int foldChars = runFold(session);
                summaryChars += foldChars;
                fired = summaryChars > 0;
            }
        } catch (RuntimeException ex) {
            log.warn("async memory-compress failed for session={}; history left unchanged", session.id(), ex);
        } finally {
            TurnTimings.recordCompress((System.nanoTime() - startedAt) / 1_000_000, fired, summaryChars);
            turnMetrics.complete("compress", session.id(), timings);
            recordUsageQuietly(session, timings.tokenUsage());
            TurnTimings.clear();
        }
    }

    /** Stage 1: condense bulky tool results in place. Returns digest chars written (0 = skipped/failed). */
    private int runToolDigest(Session session) {
        try {
            MemoryCompressor.ToolDigestPlan plan;
            synchronized (session.memory()) {
                plan = compressor.prepareToolDigest(session.memory());
            }
            if (plan == null) {
                return 0;
            }
            Map<String, String> digests = compressor.summarizeToolDigest(plan);
            if (digests.isEmpty()) {
                return 0;
            }
            boolean applied;
            synchronized (session.turnLock()) {
                synchronized (session.memory()) {
                    applied = compressor.applyToolDigest(session.memory(), plan, digests,
                            "session=" + session.id());
                }
                if (applied) {
                    // Digests rewrite message contents in place: append-only
                    // persistence cannot express that, so rewrite the full list.
                    persistRewrittenQuietly(session);
                }
            }
            if (!applied) {
                return 0;
            }
            return digests.values().stream()
                    .mapToInt(d -> Math.min(d.strip().length(), plan.maxDigestChars()))
                    .sum();
        } catch (RuntimeException ex) {
            log.warn("async tool-digest failed for session={}; tool results left unchanged", session.id(), ex);
            return 0;
        }
    }

    /** Stage 2: fold older turns into the summary. Returns summary chars written (0 = skipped/failed). */
    private int runFold(Session session) {
        MemoryCompressor.FoldPlan plan;
        synchronized (session.memory()) {
            plan = compressor.prepare(session.memory(), "session=" + session.id());
        }
        if (plan == null) {
            return 0;
        }
        String summary = compressor.summarize(plan);
        boolean fired;
        synchronized (session.turnLock()) {
            synchronized (session.memory()) {
                fired = compressor.apply(session.memory(), plan, summary, "session=" + session.id());
            }
            if (fired) {
                // The fold marker moved mid-history: positional appends are
                // invalid now, so this persists the full reshuffled list.
                persistRewrittenQuietly(session);
            }
        }
        return fired ? Math.min(summary == null ? 0 : summary.length(), plan.maxTokens()) : 0;
    }

    /**
     * Durability must not cost the user an answer that was already produced: if the
     * write fails the turn stays in process memory and the failure is loud in the logs
     * (and visible via {@code health.dbUp}), rather than surfaced as an error.
     * Appends are self-healing — the next persist writes whatever suffix is missing.
     */
    private void persistAppendedQuietly(Session session) {
        try {
            ensureTitle(session);
            sessionStore.appendMessages(session);
        } catch (RuntimeException ex) {
            log.warn("session-persist failed for session={}; the turn is kept in memory but is not durable",
                    session.id(), ex);
        }
    }

    private void persistRewrittenQuietly(Session session) {
        try {
            ensureTitle(session);
            sessionStore.replaceMessages(session);
        } catch (RuntimeException ex) {
            log.warn("session-rewrite failed for session={}; stored history keeps the pre-fold order",
                    session.id(), ex);
        }
    }

    /** Derives the listing title from the first user message exactly once per session. */
    private void ensureTitle(Session session) {
        if (session.title() != null) {
            return;
        }
        synchronized (session.memory()) {
            if (session.title() != null) {
                return;
            }
            session.memory().messages().stream()
                    .filter(message -> "user".equals(message.role()) && !message.content().isBlank())
                    .findFirst()
                    .ifPresent(message -> session.setTitle(deriveTitle(message.content())));
        }
    }

    private static String deriveTitle(String firstUserMessage) {
        String oneLine = firstUserMessage.replaceAll("\\s+", " ").trim();
        return oneLine.length() <= TITLE_MAX_CHARS ? oneLine : oneLine.substring(0, TITLE_MAX_CHARS);
    }

    /**
     * The client for this turn: the requested (provider, model) when still on offer,
     * else the owner's saved choice, else the primary's default. Admin provider
     * edits take effect without a restart.
     */
    private ChatModelClient requireLlm(String owner, String providerId, String model) {
        ChatModelClient client = llmSettings.clientFor(owner, providerId, model);
        if (client == null) {
            throw new LlmNotConfiguredException("LLM is not configured");
        }
        return client;
    }
}
