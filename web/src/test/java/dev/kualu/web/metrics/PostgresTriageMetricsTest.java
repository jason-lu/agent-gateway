package dev.kualu.web.metrics;

import dev.kualu.llm.TokenUsage;
import dev.kualu.llm.context.ContextTriage.Role;
import dev.kualu.llm.context.TriageMeasurement;
import dev.kualu.llm.metrics.TurnTimings;
import dev.kualu.web.SharedPostgres;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import java.time.Instant;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;

class PostgresTriageMetricsTest {
    @Test void migrationOwnershipIdempotencyAndSessionDeletion() {
        var db = SharedPostgres.get().getPostgresDatabase();
        Flyway.configure().dataSource(db).schemas("agent").defaultSchema("agent").load().migrate();
        var jdbc = new JdbcTemplate(db);
        UUID id = UUID.randomUUID();
        String owner = "triage-" + id;
        jdbc.update("insert into agent.users(username,password_hash) values (?,?)", owner, "test");
        jdbc.update("insert into agent.sessions(id,owner) values (?,?)", id, owner);
        var turn = TurnTimings.begin();
        var registry = new SimpleMeterRegistry();
        try {
            var metrics = new TriageMetrics(registry, jdbc);
            var invocation = new TriageMeasurement.Invocation(new TriageMeasurement(UUID.randomUUID(),
                    Instant.now(), Role.CODER, "run-1", "model", 128, "SELECTED", "budget", 200, 120, 1, 0, 50));
            invocation.reported(new TokenUsage(208, 5, 213, 0, 10));
            String count = "select count(*) from agent.context_triage_events where session_id = ?";
            turn.track(invocation);
            metrics.flush("wrong-owner", id.toString(), turn);
            assertEquals(0, jdbc.queryForObject(count, Integer.class, id));
            turn.track(invocation);
            turn.track(invocation);
            metrics.flush(owner, id.toString(), turn);
            assertEquals(1, jdbc.queryForObject(count, Integer.class, id));
            assertEquals(208, jdbc.queryForObject(
                    "select prompt_tokens from agent.context_triage_events where turn_id = ? and run_id = 'run-1'",
                    Integer.class, turn.turnId()));
            jdbc.update("delete from agent.sessions where id = ?", id);
            assertEquals(0, jdbc.queryForObject(count, Integer.class, id));
        } finally {
            registry.close();
            TurnTimings.clear();
            jdbc.update("delete from agent.sessions where id = ?", id);
            jdbc.update("delete from agent.users where username = ?", owner);
        }
    }
}
