package dev.kualu.web.usage;

import dev.kualu.llm.TokenUsage;
import dev.kualu.web.SharedPostgres;
import dev.kualu.web.usage.TokenUsageStore.Bucket;
import dev.kualu.web.usage.TokenUsageStore.Granularity;
import dev.kualu.web.usage.TokenUsageStore.UserSummary;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Real-migration persistence for {@code agent.token_usage_events} (zonky embedded PostgreSQL). */
class PostgresTokenUsageStoreTest {

    /** 2026-02-01T00:30+08:00 and 2026-02-01T13:10+08:00 (same Shanghai day, different hours). */
    private static final Instant EARLY = Instant.parse("2026-01-31T16:30:00Z");
    private static final Instant LATE = Instant.parse("2026-02-01T05:10:00Z");
    private static final Instant NEXT_DAY = Instant.parse("2026-02-01T17:00:00Z");

    private static EmbeddedPostgres postgres;
    private static JdbcTemplate jdbc;
    private static PostgresTokenUsageStore store;

    @BeforeAll
    static void startDatabase() {
        postgres = SharedPostgres.get();
        jdbc = new JdbcTemplate(postgres.getPostgresDatabase());
        store = new PostgresTokenUsageStore(jdbc);
        Flyway.configure()
                .dataSource(postgres.getPostgresDatabase())
                .schemas("agent")
                .defaultSchema("agent")
                .locations("classpath:db/migration")
                .load()
                .migrate();
    }

    @BeforeEach
    void resetData() {
        jdbc.execute("truncate agent.token_usage_events");
    }

    @Test
    void storesTheAgentIdAndAggregatesAcrossAgents() {
        store.record("ada", "00000000-0000-0000-0000-000000000001", new TokenUsage(100, 20, 120, 0, 5), EARLY);
        store.record("ada", "00000000-0000-0000-0000-000000000001", "coder",
                new TokenUsage(30, 3, 33, 1, 2), EARLY);

        List<String> agents = jdbc.queryForList(
                "select coalesce(agent_id, '-') from agent.token_usage_events order by id", String.class);
        assertEquals(List.of("-", "coder"), agents);
        List<UserSummary> summaries = store.userSummaries(Instant.parse("2026-01-01T00:00:00Z"),
                Instant.parse("2026-03-01T00:00:00Z"));
        assertEquals(153, summaries.get(0).totalTokens());
    }

    @Test
    void bucketsByShanghaiDayWithOwnerFilter() {
        store.record("ada", "00000000-0000-0000-0000-000000000001",
                new TokenUsage(100, 20, 120, 0, 5), EARLY);
        store.record("ada", "00000000-0000-0000-0000-000000000002",
                new TokenUsage(50, 10, 60, 2, 0), LATE);
        store.record("bob", "00000000-0000-0000-0000-000000000003",
                new TokenUsage(99, 0, 99, 0, 0), NEXT_DAY);

        List<Bucket> onlyAda = store.buckets("ada", Instant.parse("2026-01-01T00:00:00Z"),
                Instant.parse("2026-03-01T00:00:00Z"), Granularity.DAY);

        assertEquals(1, onlyAda.size());
        assertEquals("2026-02-01", onlyAda.get(0).bucket());
        assertEquals(150, onlyAda.get(0).promptTokens());
        assertEquals(30, onlyAda.get(0).completionTokens());
        assertEquals(180, onlyAda.get(0).totalTokens());
        assertEquals(2, onlyAda.get(0).reasoningTokens());
        assertEquals(5, onlyAda.get(0).cachedTokens());

        List<Bucket> all = store.buckets(null, Instant.parse("2026-01-01T00:00:00Z"),
                Instant.parse("2026-03-01T00:00:00Z"), Granularity.DAY);
        assertEquals(2, all.size());
        assertEquals("2026-02-02", all.get(1).bucket());
    }

    @Test
    void bucketsByShanghaiHour() {
        store.record("ada", "00000000-0000-0000-0000-000000000001",
                new TokenUsage(100, 20, 120, 0, 0), EARLY);
        store.record("ada", "00000000-0000-0000-0000-000000000002",
                new TokenUsage(50, 10, 60, 0, 0), LATE);

        List<Bucket> buckets = store.buckets("ada", Instant.parse("2026-01-01T00:00:00Z"),
                Instant.parse("2026-03-01T00:00:00Z"), Granularity.HOUR);

        assertEquals(2, buckets.size());
        assertEquals("2026-02-01T00:00", buckets.get(0).bucket());
        assertEquals(120, buckets.get(0).totalTokens());
        assertEquals("2026-02-01T13:00", buckets.get(1).bucket());
        assertEquals(60, buckets.get(1).totalTokens());
    }

    @Test
    void windowBoundsAreHalfOpen() {
        store.record("ada", "00000000-0000-0000-0000-000000000001",
                new TokenUsage(1, 0, 1, 0, 0), EARLY);
        store.record("ada", "00000000-0000-0000-0000-000000000002",
                new TokenUsage(2, 0, 2, 0, 0), LATE);

        // [EARLY, LATE) keeps the first event only.
        List<Bucket> buckets = store.buckets("ada", EARLY, LATE, Granularity.DAY);
        assertEquals(1, buckets.size());
        assertEquals(1, buckets.get(0).totalTokens());
    }

    @Test
    void userSummariesRankByTotal() {
        store.record("ada", "00000000-0000-0000-0000-000000000001",
                new TokenUsage(10, 0, 10, 0, 0), EARLY);
        store.record("ada", "00000000-0000-0000-0000-000000000002",
                new TokenUsage(5, 0, 5, 0, 0), LATE);
        store.record("bob", "00000000-0000-0000-0000-000000000003",
                new TokenUsage(99, 0, 99, 0, 0), NEXT_DAY);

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
    void emptyUsageIsIgnored() {
        store.record("ada", "00000000-0000-0000-0000-000000000001",
                new TokenUsage(0, 0, 0, 0, 0), EARLY);
        store.record("ada", "00000000-0000-0000-0000-000000000001", null, EARLY);

        assertEquals(0, jdbc.queryForObject(
                "select count(*) from agent.token_usage_events", Integer.class));
    }
}
