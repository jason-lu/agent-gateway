package dev.kualu.web.metrics;

import dev.kualu.llm.TokenUsage;
import dev.kualu.llm.context.TriageMeasurement;
import dev.kualu.llm.metrics.TurnTimings;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/** One bounded batch per completed turn. No prompts or user identifiers in meter tags. */
final class TriageMetrics {
    private static final Logger log = LoggerFactory.getLogger(TriageMetrics.class);
    private static final String INSERT = """
            insert into agent.context_triage_events
              (invocation_id, session_id, turn_id, run_id, round_number, started_at, agent_role, model,
               policy_version, mode, target, decision, reason, estimated_before, estimated_after,
               omitted_groups, excerpts, selection_micros, prompt_tokens, cached_tokens, completion_tokens)
            select ?, s.id, ?, ?, ?, ?, ?, ?, 'utf8-v2', 'shadow', ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?
            from agent.sessions s where s.id = ?::uuid and s.owner = ?
            on conflict (invocation_id) do nothing
            """;

    private final MeterRegistry registry;
    private final JdbcTemplate jdbc;

    TriageMetrics(MeterRegistry registry, JdbcTemplate jdbc) {
        this.registry = registry;
        this.jdbc = jdbc;
    }

    void flush(String owner, String sessionId, TurnTimings timings) {
        var observations = timings.drainTriage();
        if (observations.isEmpty()) return;
        Map<String, Integer> rounds = new HashMap<>();
        List<Object[]> rows = new ArrayList<>();
        for (var observation : observations) {
            TriageMeasurement m = observation.measurement;
            TokenUsage usage = observation.usage();
            int round = rounds.merge(m.runId(), 1, Integer::sum);
            try {
                record(m, usage);
            } catch (RuntimeException failure) {
                log.warn("Triage meter recording failed for invocation={}", m.invocationId());
            }
            if (jdbc != null) {
                rows.add(new Object[]{m.invocationId(), timings.turnId(), m.runId(), round,
                        Timestamp.from(m.started()), m.role().name(), m.model(), m.target(), m.decision(),
                        m.reason(), m.valid() ? m.before() : null, m.valid() ? m.after() : null,
                        m.omitted(), m.excerpts(), m.micros(), usage == null ? null : usage.promptTokens(),
                        usage == null ? null : usage.cachedTokens(), usage == null ? null : usage.completionTokens(),
                        sessionId, owner});
            }
        }
        if (!rows.isEmpty()) {
            try {
                jdbc.batchUpdate(INSERT, rows);
            } catch (RuntimeException failure) {
                log.warn("Triage persistence failed turn={} events={} type={}", timings.turnId(), rows.size(),
                        failure.getClass().getSimpleName());
            }
        }
    }

    private void record(TriageMeasurement m, TokenUsage usage) {
        String role = m.role().name();
        if (!m.valid()) {
            registry.counter("agent.triage.failures", "role", role, "reason", m.reason()).increment();
        }
        registry.counter("agent.triage.requests", "role", role, "decision", m.decision(),
                "usage", usage == null ? "missing" : "reported").increment();
        Timer.builder("agent.triage.selection").tag("role", role).publishPercentileHistogram()
                .register(registry).record(m.micros(), TimeUnit.MICROSECONDS);
        if (m.valid()) {
            registry.counter("agent.triage.estimated", "role", role, "stage", "before").increment(m.before());
            registry.counter("agent.triage.estimated", "role", role, "stage", "after").increment(m.after());
            if (usage != null) {
                registry.counter("agent.triage.calibration", "role", role, "source", "estimate").increment(m.before());
                registry.counter("agent.triage.calibration", "role", role, "source", "provider").increment(usage.promptTokens());
            }
        }
        if (usage != null) {
            registry.counter("agent.triage.tokens", "role", role, "kind", "input").increment(usage.promptTokens());
            registry.counter("agent.triage.tokens", "role", role, "kind", "cached").increment(usage.cachedTokens());
            registry.counter("agent.triage.tokens", "role", role, "kind", "output").increment(usage.completionTokens());
        }
    }
}
