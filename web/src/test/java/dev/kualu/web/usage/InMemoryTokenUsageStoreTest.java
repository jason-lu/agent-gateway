package dev.kualu.web.usage;

import dev.kualu.llm.TokenUsage;
import dev.kualu.web.usage.TokenUsageStore.Bucket;
import dev.kualu.web.usage.TokenUsageStore.Granularity;
import dev.kualu.web.usage.TokenUsageStore.UserSummary;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class InMemoryTokenUsageStoreTest {

    /** 2026-02-01T00:30+08:00 and 2026-02-01T13:10+08:00 (same Shanghai day, different hours). */
    private static final Instant EARLY = Instant.parse("2026-01-31T16:30:00Z");
    private static final Instant LATE = Instant.parse("2026-02-01T05:10:00Z");
    private static final Instant NEXT_DAY = Instant.parse("2026-02-01T17:00:00Z");

    private final InMemoryTokenUsageStore store = new InMemoryTokenUsageStore();

    @Test
    void bucketsByShanghaiDay() {
        store.record("ada", "s1", new TokenUsage(100, 20, 120, 0, 5), EARLY);
        store.record("ada", "s2", new TokenUsage(50, 10, 60, 2, 0), LATE);
        store.record("ada", "s3", new TokenUsage(1, 1, 2, 0, 0), NEXT_DAY);

        List<Bucket> buckets = store.buckets("ada", Instant.parse("2026-01-01T00:00:00Z"),
                Instant.parse("2026-03-01T00:00:00Z"), Granularity.DAY);

        assertEquals(2, buckets.size());
        assertEquals("2026-02-01", buckets.get(0).bucket());
        assertEquals(150, buckets.get(0).promptTokens());
        assertEquals(30, buckets.get(0).completionTokens());
        assertEquals(180, buckets.get(0).totalTokens());
        assertEquals(2, buckets.get(0).reasoningTokens());
        assertEquals(5, buckets.get(0).cachedTokens());
        assertEquals("2026-02-02", buckets.get(1).bucket());
        assertEquals(2, buckets.get(1).totalTokens());
    }

    @Test
    void bucketsByShanghaiHour() {
        store.record("ada", "s1", new TokenUsage(100, 20, 120, 0, 0), EARLY);
        store.record("ada", "s2", new TokenUsage(50, 10, 60, 0, 0), LATE);

        List<Bucket> buckets = store.buckets("ada", Instant.parse("2026-01-01T00:00:00Z"),
                Instant.parse("2026-03-01T00:00:00Z"), Granularity.HOUR);

        assertEquals(2, buckets.size());
        assertEquals("2026-02-01T00:00", buckets.get(0).bucket());
        assertEquals("2026-02-01T13:00", buckets.get(1).bucket());
    }

    @Test
    void ownerFilterAndWindowNarrowTheSeries() {
        store.record("ada", "s1", new TokenUsage(10, 0, 10, 0, 0), EARLY);
        store.record("bob", "s2", new TokenUsage(99, 0, 99, 0, 0), LATE);

        List<Bucket> onlyAda = store.buckets("ada", Instant.parse("2026-01-01T00:00:00Z"),
                Instant.parse("2026-03-01T00:00:00Z"), Granularity.DAY);
        assertEquals(1, onlyAda.size());
        assertEquals(10, onlyAda.get(0).totalTokens());

        List<Bucket> window = store.buckets(null, EARLY, LATE, Granularity.DAY);
        assertEquals(1, window.size());
        assertEquals(10, window.get(0).totalTokens());
    }

    @Test
    void userSummariesRankByTotal() {
        store.record("ada", "s1", new TokenUsage(10, 0, 10, 0, 0), EARLY);
        store.record("ada", "s2", new TokenUsage(5, 0, 5, 0, 0), LATE);
        store.record("bob", "s3", new TokenUsage(99, 0, 99, 0, 0), NEXT_DAY);

        List<UserSummary> summaries = store.userSummaries(
                Instant.parse("2026-01-01T00:00:00Z"), Instant.parse("2026-03-01T00:00:00Z"));

        assertEquals(2, summaries.size());
        assertEquals("bob", summaries.get(0).username());
        assertEquals(99, summaries.get(0).totalTokens());
        assertEquals(NEXT_DAY, summaries.get(0).lastUsedAt());
        assertEquals("ada", summaries.get(1).username());
        assertEquals(15, summaries.get(1).totalTokens());
        assertEquals(LATE, summaries.get(1).lastUsedAt());
    }

    @Test
    void emptyUsageIsIgnoredAndBadGranularityRejected() {
        store.record("ada", "s1", new TokenUsage(0, 0, 0, 0, 0), EARLY);
        store.record("ada", "s1", null, EARLY);

        assertEquals(List.of(), store.buckets("ada", Instant.parse("2026-01-01T00:00:00Z"),
                Instant.parse("2026-03-01T00:00:00Z"), Granularity.DAY));
        assertThrows(IllegalArgumentException.class, () -> Granularity.parse("week"));
    }
}
