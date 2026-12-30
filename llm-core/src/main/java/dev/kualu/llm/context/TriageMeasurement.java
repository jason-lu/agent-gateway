package dev.kualu.llm.context;

import dev.kualu.llm.TokenUsage;

import java.time.Instant;
import java.util.UUID;

/** Metadata only. Never retain the input, selected messages or projection exception. */
public record TriageMeasurement(UUID invocationId, Instant started, ContextTriage.Role role,
                                String runId, String model, int target, String decision,
                                String reason, long before, long after, int omitted, int excerpts,
                                long micros) {
    public boolean valid() {
        return decision.equals("SELECTED") || decision.equals("UNCHANGED");
    }

    /** One handle per provider subscription. Stream chunks can repeat cumulative usage. */
    public static final class Invocation {
        public final TriageMeasurement measurement;
        private volatile TokenUsage usage;

        public Invocation(TriageMeasurement measurement) {
            this.measurement = measurement;
        }

        public void reported(TokenUsage value) {
            if (value != null) usage = value;
        }

        public TokenUsage usage() { return usage; }
    }
}
