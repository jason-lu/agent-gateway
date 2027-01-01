package dev.kualu.web.metrics;

import dev.kualu.llm.TokenUsage;
import dev.kualu.llm.context.ContextTriage.Role;
import dev.kualu.llm.context.TriageMeasurement;
import dev.kualu.llm.metrics.TurnTimings;
import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class TriageMetricsTest {
    private final PrometheusMeterRegistry registry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
    private final TurnTimings turn = TurnTimings.begin();

    @AfterEach void clear() {
        TurnTimings.clear();
        registry.close();
    }

    private void add(Role role, String decision, long before, long after, TokenUsage usage) {
        var call = new TriageMeasurement.Invocation(new TriageMeasurement(UUID.randomUUID(), Instant.now(),
                role, role == Role.MAIN ? null : "private-run", "private-model", 32768, decision,
                "test", before, after, 0, 0, 123));
        call.reported(usage);
        turn.track(call);
    }

    @Test void validPairsOnlyAndNoDuplicateFlushOrHighCardinalityLabels() {
        add(Role.MAIN, "SELECTED", 40000, 20000, new TokenUsage(41000, 10, 41010, 0, 100));
        add(Role.MAIN, "UNCHANGED", 10000, 10000, null);
        add(Role.MAIN, "BLOCKED", 90000, 0, null);
        add(Role.CODER, "UNAVAILABLE", 0, 0, new TokenUsage(300, 5, 305, 0, 100));
        var metrics = new TriageMetrics(registry, null);
        metrics.flush("private-owner", "private-session", turn);
        metrics.flush("private-owner", "private-session", turn);
        assertEquals(50000, registry.get("agent.triage.estimated").tag("stage", "before").counter().count());
        assertEquals(30000, registry.get("agent.triage.estimated").tag("stage", "after").counter().count());
        assertEquals(40000, registry.get("agent.triage.calibration").tag("source", "estimate").counter().count());
        assertEquals(41000, registry.get("agent.triage.calibration").tag("source", "provider").counter().count());
        assertEquals(300, registry.get("agent.triage.tokens").tags("role", "CODER", "kind", "input").counter().count());
        String scrape = registry.scrape();
        assertFalse(scrape.contains("private-"));
        for (String metric : List.of("selection_seconds_bucket", "requests_total", "estimated_total", "failures_total",
                "tokens_total", "calibration_total")) assertTrue(scrape.contains("agent_triage_" + metric), metric);
    }

    @Test void ownerScopedBatchHasSeparateRoundsAndMissingUsageAndFailureIsNonFatal() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.batchUpdate(anyString(), anyList())).thenAnswer(invocation -> {
            String sql = invocation.getArgument(0);
            List<Object[]> rows = invocation.getArgument(1);
            assertTrue(sql.contains("s.owner = ?"));
            assertTrue(sql.contains("on conflict (invocation_id) do nothing"));
            assertEquals(3, rows.size());
            for (Object[] row : rows) {
                assertEquals(sql.chars().filter(c -> c == '?').count(), row.length);
                assertEquals(turn.turnId(), row[1]);
                assertEquals("owner", row[row.length - 1]);
            }
            assertEquals(1, rows.get(0)[3]);
            assertEquals(1, rows.get(1)[3]);
            assertEquals(2, rows.get(2)[3]);
            assertNull(rows.get(0)[15]);
            assertNull(rows.get(1)[10]);
            assertNull(rows.get(1)[11]);
            assertEquals(25, rows.get(2)[15]);
            throw new IllegalStateException("test outage");
        });
        add(Role.MAIN, "UNCHANGED", 20, 20, null);
        add(Role.CODER, "BLOCKED", 200, 0, null);
        add(Role.MAIN, "UNCHANGED", 20, 20, new TokenUsage(25, 1, 26, 0, 0));
        assertDoesNotThrow(() -> new TriageMetrics(registry, jdbc).flush("owner", "session", turn));
        verify(jdbc).batchUpdate(anyString(), anyList());
    }
}
