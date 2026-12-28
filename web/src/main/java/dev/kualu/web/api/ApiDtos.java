package dev.kualu.web.api;

import com.fasterxml.jackson.annotation.JsonInclude;
import dev.kualu.llm.TokenUsage;

import java.util.List;
import java.util.Map;

public final class ApiDtos {

    private ApiDtos() {
    }

    public record LoginResponse(String token, String tokenType, long expiresIn, String refreshToken) {
    }

    public record CreateSessionRequest(String systemPrompt) {
    }

    /**
     * Fork body: {@code atIndex} is an index into the history listing; the new
     * session keeps every raw turn up to and including that one.
     */
    public record BranchSessionRequest(int atIndex) {
    }

    public record SessionResponse(String id, String owner, String title, String createdAt, int messageCount) {
    }

    /** One chat reply; {@code usage} is the turn's token total, or {@code null} when not reported. */
    public record MessageResponse(String reply, TokenUsage usage) {
    }

    public record HistoryMessage(String role, String content, List<String> images) {
    }

    /** One tool call on an assistant turn, as stored ({@code tool_calls[]} entry). */
    public record RawToolCall(String id, String name, String arguments) {
    }

    /**
     * One stored turn in raw form for debug exports: every role including system
     * prompts, memory-compression summaries (their content carries the
     * {@code MemoryCompressor.SUMMARY_PREFIX} marker), and tool traffic. Images are
     * returned as stored — {@code ref:<sessionId>/<imageId>} for externalised
     * pixels, untouched data URIs otherwise. {@code usage} is the token accounting
     * of the assistant turn's model call, or {@code null} when not reported.
     */
    public record RawMessage(String role, String content, String toolCallId, List<RawToolCall> toolCalls,
            List<String> images, TokenUsage usage) {
    }

    /**
     * Estimated token breakdown of one session's context by content kind. The
     * five buckets partition what the next request would carry: standing
     * prompts (system prompt, tool policy, memory preamble), the conversation
     * (user/assistant turns plus the folded summary), tool-call traffic, and
     * the tool definitions split into built-in ({@code skillTokens}) and MCP.
     * Estimates use the memory compressor's rough text gauge, not a tokenizer;
     * {@code totalTokens} is the five summed.
     */
    public record ContextStatsResponse(int promptTokens, int historyTokens, int toolCallTokens,
            int skillTokens, int mcpTokens, int totalTokens) {
    }

    public record HealthResponse(String status, boolean llmConfigured, boolean dbUp) {
    }

    public record AdminUserResponse(String username, List<String> roles) {
    }

    /**
     * One admin-configured LLM provider: a connection (base URL + API key) and the
     * model IDs it offers. {@code apiKey} is masked ({@code SettingsController.MASK})
     * — the real key never leaves the server. {@code primary} marks the deployment
     * default used by users who have not picked a model.
     */
    public record LlmProviderResponse(
            String id,
            String name,
            String baseUrl,
            String apiKey,
            List<String> models,
            String defaultModel,
            boolean primary) {
    }

    /**
     * Create/update body for a provider. {@code apiKey} follows the mask convention:
     * {@code SettingsController.MASK} (or a blank) keeps the stored key on update,
     * anything else replaces it; create needs a real key.
     */
    public record LlmProviderBody(
            String name,
            String baseUrl,
            String apiKey,
            List<String> models,
            String defaultModel) {
    }

    /**
     * Draft connection for a model probe: {@code id} optionally anchors the merge to a
     * stored provider (so the mask/blank keeps its key), and the remaining fields are
     * what the admin form currently holds.
     */
    public record LlmProviderProbeBody(String id, String baseUrl, String apiKey) {
    }

    /**
     * Model IDs detected on the probed upstream (OpenAI-compatible {@code GET /models});
     * feeds the admin model list so names need no manual entry.
     */
    public record AdminLlmModelsResponse(List<String> models) {
    }

    /** One pickable model in the chat window: which provider offers it and under what name. */
    public record LlmModelOption(String providerId, String providerName, String model) {
    }

    /** A concrete (provider, model) choice — what a user picks and what a turn uses. */
    public record LlmModelChoice(String providerId, String model) {
    }

    /**
     * The chat-window model picker: every pair on offer, the deployment default
     * (primary provider's default model), and the caller's effective selection —
     * their saved choice when it is still on offer, else the default.
     */
    public record LlmModelCatalogResponse(
            List<LlmModelOption> models,
            LlmModelChoice defaultChoice,
            LlmModelChoice selected) {
    }

    /**
     * One user-configured MCP server. {@code env}/{@code headers} values are masked
     * ({@code ••••••••}) — real credentials never leave the server. {@code status} is
     * {@code connected}, {@code no_tools} (session up but tools/list still failing),
     * {@code disconnected}, {@code disabled} or {@code unknown}.
     */
    public record McpServerResponse(
            String name,
            String transport,
            String command,
            List<String> args,
            Map<String, String> env,
            String url,
            Map<String, String> headers,
            boolean enabled,
            String status) {
    }

    /**
     * Outbound SMTP account used for invite mails. {@code password} is masked
     * ({@code SettingsController.MASK}) — the real value never leaves the server.
     */
    public record EmailSettingsResponse(
            String host,
            int port,
            String username,
            String password,
            String fromAddress,
            boolean useSsl) {
    }

    /**
     * Update body for the SMTP account. {@code password} follows the mask
     * convention: {@code SettingsController.MASK} (or a blank) keeps the stored
     * password, anything else replaces it.
     */
    public record EmailSettingsBody(
            String host,
            int port,
            String username,
            String password,
            String fromAddress,
            boolean useSsl) {
    }

    /** Test-send target; proves the stored SMTP account actually works. */
    public record EmailTestBody(String to) {
    }

    /** One registration invite code and its delivery/consumption state. */
    public record InviteCodeResponse(
            String code,
            String email,
            String note,
            String createdBy,
            String createdAt,
            String expiresAt,
            String sentAt,
            String usedBy,
            String usedAt) {
    }

    /** Mint body for an invite code; {@code validDays} null uses the default window. */
    public record InviteCodeBody(String email, String note, Integer validDays) {
    }

    /** The address an invite code would bind to the new account at registration. */
    public record InvitePreviewResponse(String email) {
    }

    public record ErrorResponse(int status, String error, String message) {
    }

    public record SseDelta(String text) {
    }

    /**
     * SSE {@code done} event. {@code usage} is the turn's token total summed over
     * its model rounds (tool-call rounds included), or {@code null} when the
     * upstream reported no accounting.
     */
    public record SseDone(String reply, TokenUsage usage) {
    }

    public record SseError(String message) {
    }

    /**
     * SSE {@code tool} event: one tool call started or finished while streaming.
     * {@code phase} is {@code start} or {@code end}; {@code arguments} is present
     * on both, {@code result}/{@code error} only on {@code end}. Payloads are
     * truncated for display — the full text lives in the session memory.
     */
    public record SseTool(String id, String name, String phase, String arguments, String result, Boolean error,
            @JsonInclude(JsonInclude.Include.NON_NULL) String agentId,
            @JsonInclude(JsonInclude.Include.NON_NULL) String runId) {
    }

    /**
     * SSE {@code agent} event: a sub-agent delegation started or finished (spec
     * agentscope-migration S2.11). {@code phase} is {@code start} or {@code end};
     * {@code task} is present on both, {@code resultPreview} on a successful end and
     * {@code error} on a failed one. The sub-agent's tool calls arrive as {@code tool}
     * events with the same {@code agentId} and {@code runId}. Clients that don't know
     * the event ignore it.
     */
    public record SseAgent(String runId, String agentId, String phase, String task,
            @JsonInclude(JsonInclude.Include.NON_NULL) String resultPreview,
            @JsonInclude(JsonInclude.Include.NON_NULL) String error) {
    }

    /** SSE {@code moderation} event: a finding intercepted the stream. */
    public record SseModeration(String action, String category, String direction) {
    }

    /** One audit row for the review queue. The excerpt is masked; the raw text is never stored. */
    public record ModerationEventResponse(
            long id,
            String createdAt,
            String owner,
            String sessionId,
            String direction,
            String category,
            String severity,
            String action,
            String detector,
            String excerpt,
            boolean needsReview,
            boolean reviewed,
            String reviewNote,
            String reviewOverride) {
    }

    /** Reviewer verdict: {@code override} is {@code CONFIRM} (true positive) or {@code NONE} (false kill). */
    public record ModerationReviewBody(String note, String override) {
    }

    /** The whitelisted personal archive; null fields are absent. */
    public record ProfileResponse(String nickname, String gender, String city) {
    }

    /** Profile write (PUT semantics: null clears the field). */
    public record ProfileBody(String nickname, String gender, String city) {
    }

    /** One semantic-memory entry. */
    public record MemoryEntryResponse(String id, String kind, String content, String source,
                                      String sourceSessionId, String createdAt, String updatedAt) {
    }

    /** The memory panel payload: profile plus every active entry. */
    public record MemoryListResponse(ProfileResponse profile, List<MemoryEntryResponse> entries) {
    }

    /** Entry edit: content only (kind and source are immutable). */
    public record MemoryUpdateBody(String content) {
    }

    /**
     * One time bucket of token consumption. {@code bucket} is the bucket start in
     * Asia/Shanghai wall time: {@code yyyy-MM-dd} for day granularity, {@code yyyy-MM-dd'T'HH:00} for hour.
     */
    public record UsageBucket(String bucket, long promptTokens, long completionTokens, long totalTokens,
            long reasoningTokens, long cachedTokens) {
    }

    /** Token sums over the whole queried window. */
    public record UsageTotals(long promptTokens, long completionTokens, long totalTokens,
            long reasoningTokens, long cachedTokens) {
    }

    /**
     * Token consumption over {@code [from, to)}: the bucket series plus the window
     * totals. {@code granularity} is {@code day} or {@code hour}.
     */
    public record UsageStatsResponse(String granularity, String from, String to,
            UsageTotals totals, List<UsageBucket> buckets) {
    }

    /** Per-user consumption summary for the admin view; largest total first. */
    public record UsageUserSummary(String username, long promptTokens, long completionTokens, long totalTokens,
            long reasoningTokens, long cachedTokens, String lastUsedAt) {
    }

    /**
     * The turn waits for the user's consent ({@code permission} event). Answered with
     * {@code POST /sessions/{id}/permissions/{requestId}}.
     *
     * @param timeoutSeconds after this the calls count as denied
     */
    public record SsePermission(String requestId, List<SsePermissionCall> calls, long timeoutSeconds) {
    }

    /**
     * One call to decide on. {@code arguments} is never shortened. {@code server} and {@code tool}
     * are absent for a delegation to a sub-agent, which can't be allowed for good.
     */
    public record SsePermissionCall(String id, String name, String server, String tool, String arguments,
            boolean alwaysOffered) {
    }

    /** One decision per call of the prompt. */
    public record PermissionAnswerBody(List<PermissionDecision> decisions) {
    }

    /** @param decision {@code once}, {@code always} or {@code deny} */
    public record PermissionDecision(String callId, String decision) {
    }

    /** @param scope {@code own} (the user's own server) or {@code shared} */
    public record ToolGrantResponse(String scope, String server, String tool, String createdAt) {
    }

    /** @param enabled whether the caller wants a shell sandbox */
    public record SandboxBody(Boolean enabled) {
    }

    /**
     * @param available users may turn their sandbox on and off here
     * @param state     {@code off}, {@code pending} or {@code on}
     * @param full      off, and every sandbox is taken
     * @param files     the caller has files in a sandbox, also while it is off
     * @param error     why the last change failed: {@code full}, {@code disk}, {@code failed}, {@code timeout}
     */
    public record SandboxResponse(boolean available, String state, boolean full, boolean files, String error) {
    }
}
