package dev.kualu.llm.context;

import dev.kualu.llm.ChatMessage;
import dev.kualu.llm.ToolSpec;
import dev.kualu.llm.context.ContextTriage.Budget;
import dev.kualu.llm.context.ContextTriage.Role;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.time.Instant;
import java.util.UUID;
import dev.kualu.llm.metrics.TurnTimings;
import dev.kualu.llm.context.TriageMeasurement.Invocation;
import java.util.function.Supplier;

/** Observe only. No selected message can reach the provider through this API. */
public final class ShadowTriage {
    private static final Logger log = LoggerFactory.getLogger(ShadowTriage.class);
    private ShadowTriage() {}

    public record Input(List<ChatMessage> messages, int taskStart, long schemaTokens) {}

    /** Only these fixed labels may cross the SDK boundary into logs and metrics. */
    public enum Issue { UNSUPPORTED_RESULT, UNSUPPORTED_CONTENT, MIXED_RESULT, UNSUPPORTED_ROLE,
        MISSING_TASK, INVALID_TOOL_CALL, INVALID_TOOL_RESULT }

    public static final class ProjectionFailure extends IllegalArgumentException {
        private final Issue issue;
        public ProjectionFailure(Issue issue) { this.issue = issue; }
    }

    public static Invocation main(List<ChatMessage> messages, int taskStart, List<ToolSpec> tools,
                                  Supplier<String> model) {
        return observe(Role.MAIN, TurnTimings.current(), null, model,
                () -> new Input(messages, taskStart, tools.stream().mapToLong(t ->
                16L + ContextTriage.estimate(t.name()) + ContextTriage.estimate(t.description())
                        + ContextTriage.estimate(t.parametersJson())).sum()));
    }

    public static Invocation observe(Role role, TurnTimings timings, String runId,
                                     Supplier<String> model, Supplier<Input> input) {
        String prefix = "AGENT_CONTEXT_TRIAGE_" + role.name() + "_";
        if (!"shadow".equalsIgnoreCase(System.getenv(prefix + "MODE"))) return null;
        return measure(role, timings, runId, model, input, prefix);
    }

    static Invocation measure(Role role, TurnTimings timings, String runId,
                              Supplier<String> model, Supplier<Input> input, String prefix) {
        Instant timestamp = Instant.now();
        long started = System.nanoTime();
        int target = 0;
        String name = null;
        ContextTriage.Result result = null;
        String failureReason = "invalid-settings";
        try {
            target = setting(prefix + "INPUT_TARGET", role == Role.MAIN ? 32768 : 49152);
            int tools = setting(prefix + "TOOL_TEXT_TARGET", role == Role.MAIN ? 8192 : 32768);
            // No known model window in this preview. Measure against the soft target only.
            var budget = new Budget(target, tools, Integer.MAX_VALUE);
            failureReason = "projection-error";
            Input request = input.get();
            failureReason = "selection-error";
            result = ContextTriage.select(request.messages(), request.taskStart(), role,
                    budget, request.schemaTokens());
        } catch (ProjectionFailure failure) {
            failureReason = failure.issue.name().toLowerCase(java.util.Locale.ROOT).replace('_', '-');
        } catch (RuntimeException failure) {
            // Only the phase is safe to report. Never include exception messages or payloads.
        }
        long micros = (System.nanoTime() - started) / 1000;
        try { name = model.get(); } catch (RuntimeException ignored) { /* optional metadata */ }
        var event = new TriageMeasurement(UUID.randomUUID(), timestamp, role, runId, name, target,
                result == null ? "UNAVAILABLE" : result.decision().name(),
                result == null ? failureReason : result.reason(),
                result == null ? 0 : result.before(), result == null ? 0 : result.after(),
                result == null ? 0 : result.omittedGroups(), result == null ? 0 : result.excerpts(), micros);
        Invocation invocation = new Invocation(event);
        if (timings != null) timings.track(invocation);
        log.info("context-triage mode=shadow role={} counter=utf8-estimate target={} decision={} "
                        + "before={} after={} omitted={} excerpts={} reason={} micros={} invocation={} turn={} run={}",
                role, target, event.decision(), event.before(), event.after(), event.omitted(), event.excerpts(),
                event.reason(), micros, event.invocationId(), timings == null ? null : timings.turnId(), runId);
        return invocation;
    }

    private static int setting(String key, int fallback) {
        String value = System.getenv(key);
        return value == null ? fallback : Integer.parseInt(value);
    }
}
