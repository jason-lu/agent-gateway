package dev.kualu.llm.context;

import dev.kualu.llm.ChatMessage;
import dev.kualu.llm.ToolSpec;
import dev.kualu.llm.context.ContextTriage.Budget;
import dev.kualu.llm.context.ContextTriage.Role;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.function.Supplier;

/** Observe only. No selected message can reach the provider through this API. */
public final class ShadowTriage {
    private static final Logger log = LoggerFactory.getLogger(ShadowTriage.class);
    private ShadowTriage() {}

    public record Input(List<ChatMessage> messages, int taskStart, long schemaTokens) {}

    public static void main(List<ChatMessage> messages, int taskStart, List<ToolSpec> tools) {
        observe(Role.MAIN, () -> new Input(messages, taskStart, tools.stream().mapToLong(t ->
                16L + ContextTriage.estimate(t.name()) + ContextTriage.estimate(t.description())
                        + ContextTriage.estimate(t.parametersJson())).sum()));
    }

    public static void observe(Role role, Supplier<Input> input) {
        String prefix = "AGENT_CONTEXT_TRIAGE_" + role.name() + "_";
        if (!"shadow".equalsIgnoreCase(System.getenv(prefix + "MODE"))) return;
        long started = System.nanoTime();
        try {
            int target = setting(prefix + "INPUT_TARGET", role == Role.MAIN ? 32768 : 49152);
            int tools = setting(prefix + "TOOL_TEXT_TARGET", role == Role.MAIN ? 8192 : 32768);
            // No known model window in this preview. Measure against the soft target only.
            var budget = new Budget(target, tools, Integer.MAX_VALUE);
            Input request = input.get();
            var result = ContextTriage.select(request.messages(), request.taskStart(), role,
                    budget, request.schemaTokens());
            log.info("context-triage mode=shadow role={} counter=utf8-estimate target={} decision={} "
                            + "before={} after={} omitted={} excerpts={} reason={} micros={}",
                    role, target, result.decision(), result.before(), result.after(), result.omittedGroups(),
                    result.excerpts(), result.reason(), (System.nanoTime() - started) / 1000);
        } catch (RuntimeException failure) {
            // Never log provider exceptions or message text.
            log.warn("context-triage mode=shadow role={} reason=unavailable type={}",
                    role, failure.getClass().getSimpleName());
        }
    }

    private static int setting(String key, int fallback) {
        String value = System.getenv(key);
        return value == null ? fallback : Integer.parseInt(value);
    }
}
