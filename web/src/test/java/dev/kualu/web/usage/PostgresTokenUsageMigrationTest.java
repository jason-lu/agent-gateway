package dev.kualu.web.usage;

import dev.kualu.llm.TokenUsage;
import dev.kualu.web.SharedPostgres;
import dev.kualu.web.usage.TokenUsageStore.Bucket;
import dev.kualu.web.usage.TokenUsageStore.Granularity;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The V15 → V16 and V16 → V17 carry-overs: each test stands on a schema it builds
 * itself (migrate to the old version, write rows, migrate to latest), so a fresh
 * schema per test is the fixture — which is why this is separate from the store tests.
 */
class PostgresTokenUsageMigrationTest {

    private static EmbeddedPostgres postgres;
    private static JdbcTemplate jdbc;
    private static PostgresTokenUsageStore store;

    @BeforeAll
    static void startDatabase() {
        postgres = SharedPostgres.get();
        jdbc = new JdbcTemplate(postgres.getPostgresDatabase());
        store = new PostgresTokenUsageStore(jdbc);
    }

    @Test
    void backfillsPerMessageUsageIntoEvents() {
        jdbc.execute("drop schema if exists agent cascade");
        migrateTo("15");
        jdbc.update("insert into agent.users (username, password_hash) values ('ada', 'x')");
        jdbc.update("insert into agent.sessions (id, owner) values"
                + " ('00000000-0000-0000-0000-000000000001', 'ada')");
        // Two assistant rounds of one tool-loop turn (summed usage = the turn total),
        // one usage-free user row, and one all-zero usage row the backfill skips.
        jdbc.update("insert into agent.session_messages"
                + " (session_id, seq, role, content, token_usage, created_at) values"
                + " ('00000000-0000-0000-0000-000000000001', 0, 'user', 'hi', null,"
                + "  '2026-01-31T16:30:00Z'),"
                + " ('00000000-0000-0000-0000-000000000001', 1, 'assistant', 'round1',"
                + "  '{\"promptTokens\":100,\"completionTokens\":20,\"totalTokens\":120,"
                + "\"reasoningTokens\":0,\"cachedTokens\":5}'::jsonb, '2026-01-31T16:30:00Z'),"
                + " ('00000000-0000-0000-0000-000000000001', 2, 'assistant', 'round2',"
                + "  '{\"promptTokens\":50,\"completionTokens\":10,\"totalTokens\":60,"
                + "\"reasoningTokens\":2,\"cachedTokens\":0}'::jsonb, '2026-01-31T16:31:00Z'),"
                + " ('00000000-0000-0000-0000-000000000001', 3, 'assistant', 'blank',"
                + "  '{\"promptTokens\":0,\"completionTokens\":0,\"totalTokens\":0,"
                + "\"reasoningTokens\":0,\"cachedTokens\":0}'::jsonb, '2026-01-31T16:32:00Z')");
        migrateTo(null);

        List<Bucket> buckets = store.buckets("ada", Instant.parse("2026-01-01T00:00:00Z"),
                Instant.parse("2026-03-01T00:00:00Z"), Granularity.DAY);

        assertEquals(1, buckets.size());
        assertEquals("2026-02-01", buckets.get(0).bucket());
        assertEquals(150, buckets.get(0).promptTokens());
        assertEquals(30, buckets.get(0).completionTokens());
        assertEquals(180, buckets.get(0).totalTokens());
        assertEquals(2, buckets.get(0).reasoningTokens());
        assertEquals(5, buckets.get(0).cachedTokens());
    }

    @Test
    void v17KeepsExistingEventsAsOrchestratorRows() {
        jdbc.execute("drop schema if exists agent cascade");
        migrateTo("16");
        jdbc.update("insert into agent.token_usage_events (created_at, owner, session_id, prompt_tokens,"
                + " completion_tokens, total_tokens, reasoning_tokens, cached_tokens) values"
                + " ('2026-01-31T16:30:00Z', 'ada', null, 100, 20, 120, 0, 5)");
        migrateTo(null);

        assertEquals(List.of("ada|-|120"), jdbc.queryForList(
                "select owner || '|' || coalesce(agent_id, '-') || '|' || total_tokens"
                        + " from agent.token_usage_events", String.class));
        store.record("ada", null, "coder", new TokenUsage(1, 1, 2, 0, 0), Instant.parse("2026-02-01T00:00:00Z"));
        assertEquals(1, jdbc.queryForObject(
                "select count(*) from agent.token_usage_events where agent_id = 'coder'", Integer.class));
    }

    /** @param target version to stop at, or {@code null} for the latest */
    private static void migrateTo(String target) {
        var configurer = Flyway.configure()
                .dataSource(postgres.getPostgresDatabase())
                .schemas("agent")
                .defaultSchema("agent")
                .locations("classpath:db/migration");
        if (target != null) {
            configurer.target(MigrationVersion.fromVersion(target));
        }
        configurer.load().migrate();
    }
}
