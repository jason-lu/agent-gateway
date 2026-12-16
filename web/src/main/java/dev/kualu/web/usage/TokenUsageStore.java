package dev.kualu.web.usage;

import dev.kualu.llm.TokenUsage;

import java.time.Instant;
import java.util.List;

/** Per-user token-consumption persistence (see {@code V16__token_usage_events.sql}). */
public interface TokenUsageStore {

    /**
     * Bucket width for time-series aggregation. Bucket labels follow
     * Asia/Shanghai wall time ({@code yyyy-MM-dd} / {@code yyyy-MM-dd'T'HH:00}).
     */
    enum Granularity {
        DAY, HOUR;

        /** @throws IllegalArgumentException when {@code value} is neither {@code day} nor {@code hour} */
        public static Granularity parse(String value) {
            if (value == null || value.isBlank()) {
                return DAY;
            }
            return switch (value.toLowerCase(java.util.Locale.ROOT)) {
                case "day" -> DAY;
                case "hour" -> HOUR;
                default -> throw new IllegalArgumentException("granularity must be day or hour");
            };
        }
    }

    /** Records one consumption event (a chat turn or a memory-compression run); empty usages are ignored. */
    default void record(String owner, String sessionId, TokenUsage usage, Instant at) {
        record(owner, sessionId, null, usage, at);
    }

    /**
     * Records one consumption event attributed to {@code agentId} (a sub-agent id, see
     * {@code V17__token_usage_agent_id.sql}); {@code null} means the orchestrator or a
     * memory-compression run. Empty usages are ignored.
     */
    void record(String owner, String sessionId, String agentId, TokenUsage usage, Instant at);

    /**
     * Sums usage per bucket inside {@code [from, to)}, ascending by bucket.
     * {@code owner == null} aggregates every user; empty buckets are omitted.
     */
    List<Bucket> buckets(String owner, Instant from, Instant to, Granularity granularity);

    /** Per-user sums inside {@code [from, to)}, largest total first. */
    List<UserSummary> userSummaries(Instant from, Instant to);

    record Bucket(String bucket, long promptTokens, long completionTokens, long totalTokens,
                  long reasoningTokens, long cachedTokens) {
    }

    record UserSummary(String username, long promptTokens, long completionTokens, long totalTokens,
                       long reasoningTokens, long cachedTokens, Instant lastUsedAt) {
    }
}
