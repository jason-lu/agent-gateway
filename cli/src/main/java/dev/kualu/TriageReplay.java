package dev.kualu;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import dev.kualu.agentscope.AgentScopeChatClient;
import dev.kualu.llm.*;
import dev.kualu.llm.client.LlmConfig;
import dev.kualu.llm.context.ContextTriage;
import dev.kualu.llm.context.ContextTriage.Budget;
import dev.kualu.llm.context.ContextTriage.Role;

import java.math.BigDecimal;
import java.math.MathContext;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.function.Function;

/** Single-decision replay. Never run a tool or publish a prompt, completion or exception body. */
public final class TriageReplay {
    private static final Gson JSON = new GsonBuilder().serializeNulls().create();

    record Fixture(String id, Role role, List<ChatMessage> messages, int taskStart,
                   Budget budget, String expected, List<String> required) {
        Fixture {
            if (!id.matches("[a-zA-Z0-9_-]{1,64}") || expected.isBlank() || required.isEmpty())
                throw new IllegalArgumentException("Invalid fixture");
            Objects.requireNonNull(role);
            Objects.requireNonNull(budget);
            messages = List.copyOf(messages);
            required = List.copyOf(required);
            if (messages.stream().anyMatch(m -> m.images() != null))
                throw new IllegalArgumentException("Only text fixtures are supported");
        }
    }

    record Rates(BigDecimal input, BigDecimal cached, BigDecimal output) {
        Rates {
            if (input.signum() < 0 || cached.signum() < 0 || output.signum() < 0)
                throw new IllegalArgumentException("Rates must be nonnegative");
        }

        BigDecimal cost(TokenUsage u) {
            if (u == null || u.cachedTokens() > u.promptTokens() || u.cachedTokens() < 0
                    || u.completionTokens() < 0) return null;
            return input.multiply(BigDecimal.valueOf(u.promptTokens() - u.cachedTokens()))
                    .add(cached.multiply(BigDecimal.valueOf(u.cachedTokens())))
                    .add(output.multiply(BigDecimal.valueOf(u.completionTokens()))).movePointLeft(6);
        }
    }

    record Arm(boolean evidence, String verdict, TokenUsage usage, BigDecimal cost, long elapsedMs) {}
    record Pair(String id, Role role, boolean originalFirst, String decision, long before, Long after,
                Arm original, Arm selected) {}

    static Pair replay(Fixture fixture, boolean originalFirst, Function<List<ChatMessage>, AssistantTurn> infer,
                       Rates rates) {
        var result = ContextTriage.select(fixture.messages, fixture.taskStart, fixture.role, fixture.budget, 0);
        if (result.decision() == ContextTriage.Decision.BLOCKED)
            return new Pair(fixture.id, fixture.role, originalFirst, result.reason(), result.before(), null,
                    null, null);
        var first = evaluate(fixture, originalFirst ? fixture.messages : result.messages(), infer, rates);
        var second = evaluate(fixture, originalFirst ? result.messages() : fixture.messages, infer, rates);
        return new Pair(fixture.id, fixture.role, originalFirst, result.decision().name(),
                result.before(), result.after(), originalFirst ? first : second, originalFirst ? second : first);
    }

    private static Arm evaluate(Fixture f, List<ChatMessage> messages,
                                Function<List<ChatMessage>, AssistantTurn> infer, Rates rates) {
        boolean retained = f.required.stream().allMatch(term ->
                messages.stream().anyMatch(m -> m.content().contains(term)));
        if (infer == null) return new Arm(retained, "offline", null, null, 0);
        long start = System.nanoTime();
        try {
            var answer = infer.apply(messages);
            String text = answer.content().strip();
            String verdict = answer.hasToolCalls() ? "divergent-tool"
                    : text.equals(f.expected) ? "pass"
                    : text.isEmpty() ? "empty"
                    : text.equalsIgnoreCase(f.expected) ? "case-mismatch"
                    : text.contains(f.expected) ? "extra-text" : "different-answer";
            return new Arm(retained, verdict, answer.usage(), rates == null ? null : rates.cost(answer.usage()),
                    (System.nanoTime() - start) / 1_000_000);
        } catch (RuntimeException failure) {
            return new Arm(retained, "error", null, null, (System.nanoTime() - start) / 1_000_000);
        }
    }

    static List<Fixture> examples() {
        Budget small = new Budget(512, 160, 4096);
        String noise = "unrelated weather forecast ".repeat(120);
        return List.of(
                new Fixture("correction", Role.MAIN, List.of(ChatMessage.user("Atlas label is amber"),
                        ChatMessage.assistant("OK"), ChatMessage.user("Correction: Atlas label is jade"),
                        ChatMessage.assistant("Updated"), ChatMessage.user("Forecast?"), ChatMessage.assistant(noise),
                        ChatMessage.user("Return only the latest Atlas label.")), 6, small, "jade",
                        List.of("Atlas label is jade")),
                new Fixture("chinese", Role.MAIN, List.of(ChatMessage.user("发票模块的入口是 Billing.java"),
                        ChatMessage.assistant("好"), ChatMessage.user("天气"), ChatMessage.assistant(noise),
                        ChatMessage.user("只返回发票模块的入口文件名。")), 4, small, "Billing.java", List.of("Billing.java")),
                new Fixture("build-error", Role.CODER, List.of(ChatMessage.user("Return only the first error code."),
                        ChatMessage.assistantToolCalls("", List.of(new ToolCall("a", "test", "{}"))),
                        ChatMessage.tool(noise + "\nERROR E413 parser failed\n" + noise + "\nexit 1", "a")),
                        0, small, "E413", List.of("E413", "exit 1")),
                new Fixture("latest-test", Role.CODER, List.of(ChatMessage.user("Return only the final test status."),
                        ChatMessage.assistantToolCalls("", List.of(new ToolCall("a", "test", "{}"))),
                        ChatMessage.tool("FAIL " + noise, "a"),
                        ChatMessage.assistantToolCalls("", List.of(new ToolCall("b", "test", "{}"))),
                        ChatMessage.tool("PASS", "b")), 0, small, "PASS", List.of("PASS")));
    }

    static final class Totals {
        int attempts, successes, missingCost;
        long input, cached, output;
        int reported;
        BigDecimal cost;

        void add(Arm a) {
            attempts++;
            if (a == null || a.cost == null) {
                missingCost++;
                cost = null;
            } else if (missingCost == 0) {
                cost = cost == null ? a.cost : cost.add(a.cost);
            }
            if (a != null && a.verdict.equals("pass")) successes++;
            if (a != null && a.usage != null) {
                reported++;
                input += a.usage.promptTokens();
                cached += a.usage.cachedTokens();
                output += a.usage.completionTokens();
            }
        }

        BigDecimal perSuccess() {
            return successes == 0 || missingCost != 0 ? null : cost.divide(BigDecimal.valueOf(successes), MathContext.DECIMAL64);
        }
    }

    public static void main(String[] args) throws Exception {
        boolean live = false;
        int repeats = 1;
        List<Fixture> fixtures = examples();
        Rates rates = null;
        for (String arg : args) {
            if ("--live".equals(arg)) live = true;
            else if (arg.startsWith("--repeat=")) repeats = Integer.parseInt(arg.substring(9));
            else if (arg.startsWith("--fixtures=")) {
                fixtures = List.of(JSON.fromJson(Files.readString(Path.of(arg.substring(11))), Fixture[].class));
            } else if (arg.startsWith("--rates=")) {
                String[] values = arg.substring(8).split(",", -1);
                if (values.length != 3) throw new IllegalArgumentException("Expected three rates per million");
                rates = new Rates(new BigDecimal(values[0]), new BigDecimal(values[1]), new BigDecimal(values[2]));
            } else throw new IllegalArgumentException("Unknown replay option");
        }
        if (fixtures.isEmpty() || repeats < 1 || repeats > 5)
            throw new IllegalArgumentException("Supply fixtures and 1 to 5 repeats");
        var client = live ? new AgentScopeChatClient(LlmConfig.fromEnvironment()) : null;
        Totals original = new Totals();
        Totals selected = new Totals();
        int losses = 0, blocked = 0, regressions = 0;
        for (int repeat = 0; repeat < repeats; repeat++) {
            for (int index = 0; index < fixtures.size(); index++) {
                Pair p = replay(fixtures.get(index), (repeat + index) % 2 == 0,
                        live ? messages -> client.complete(messages, List.of(), 256) : null, rates);
                System.out.println(JSON.toJson(p));
                original.add(p.original);
                selected.add(p.selected);
                if (p.original == null) blocked++;
                else {
                    if (!p.original.evidence || !p.selected.evidence) losses++;
                    if (p.original.verdict.equals("pass") && !p.selected.verdict.equals("pass")) regressions++;
                }
            }
        }
        if (live) {
            System.out.println("originalTotals=" + JSON.toJson(original));
            System.out.println("selectedTotals=" + JSON.toJson(selected));
        }
        System.out.printf("model=%s pairs=%d blocked=%d evidenceFailures=%d answerRegressions=%d "
                        + "originalPasses=%s selectedPasses=%s originalCostPerPass=%s selectedCostPerPass=%s%n",
                live ? client.modelName() : "offline", original.attempts, blocked, losses, regressions,
                live ? original.successes : null, live ? selected.successes : null,
                original.perSuccess(), selected.perSuccess());
        if (losses + blocked + regressions > 0 || live && (selected.successes < selected.attempts
                || original.successes < original.attempts))
            throw new IllegalStateException("Replay needs review");
    }
}
