package dev.kualu.llm.context;

import dev.kualu.llm.ChatMessage;
import dev.kualu.llm.ToolCall;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.Pattern;

/** Pure request projection. taskStart is fixed before the first tool or permission round. */
public final class ContextTriage {
    private ContextTriage() {}

    public enum Role { MAIN, CODER }
    public enum Decision { UNCHANGED, SELECTED, BLOCKED }
    public record Budget(int target, int toolTarget, int hardLimit) {
        public Budget {
            if (target <= 0 || toolTarget <= 0 || toolTarget > target || hardLimit <= 0)
                throw new IllegalArgumentException("Invalid input budget");
        }
    }
    public record Result(Decision decision, List<ChatMessage> messages, long before, long after,
                         int omittedGroups, int excerpts, String reason) {}
    private record Group(int start, int end, boolean batch) {}
    private record Candidate(Group group, int matches, boolean recent) {}

    // Shadow estimate only. Include framing and UTF-8 payload, never claim provider usage.
    public static int estimate(String text) {
        return (int) ((text.getBytes(StandardCharsets.UTF_8).length + 2L) / 3);
    }

    private static long fixedCost(ChatMessage m) {
        long n = 12L;
        if (m.toolCallId() != null) n += estimate(m.toolCallId());
        if (m.toolCalls() != null) {
            for (ToolCall c : m.toolCalls())
                n += 12L + estimate(c.id()) + estimate(c.name()) + estimate(c.arguments());
        }
        return n;
    }

    public static Result select(List<ChatMessage> input, int taskStart, Role role, Budget budget,
                                long schemaTokens) {
        if (taskStart < 0 || taskStart >= input.size() || !"user".equals(input.get(taskStart).role())
                || schemaTokens < 0)
            throw new IllegalArgumentException("Missing task boundary or schema cost");
        long before = schemaTokens;
        long tools = 0;
        long[] fixedCosts = new long[input.size()];
        int[] textCosts = new int[input.size()];
        for (int index = 0; index < input.size(); index++) {
            ChatMessage m = input.get(index);
            if (m.images() != null) return blocked(0, "unpriced-media");
            textCosts[index] = estimate(m.content());
            fixedCosts[index] = fixedCost(m);
            if ("tool".equals(m.role())) tools += textCosts[index];
            else fixedCosts[index] += textCosts[index];
            before += fixedCosts[index] + ("tool".equals(m.role()) ? textCosts[index] : 0);
        }
        List<Group> groups = new ArrayList<>();
        int latest = -1;
        int previousUser = -1;
        for (int i = 0; i < input.size();) {
            ChatMessage m = input.get(i);
            if ("tool".equals(m.role())) return blocked(before, "orphan-result");
            if (m.toolCalls() != null) {
                int start = i++;
                Set<String> pending = new HashSet<>();
                for (ToolCall c : m.toolCalls())
                    if (c.id().isBlank() || !pending.add(c.id())) return blocked(before, "duplicate-call");
                while (!pending.isEmpty()) {
                    if (i == input.size() || !"tool".equals(input.get(i).role())
                            || !pending.remove(input.get(i).toolCallId())) return blocked(before, "incomplete-batch");
                    i++;
                }
                if (start >= taskStart) latest = start;
                groups.add(new Group(start, i, true));
            } else {
                if (i < taskStart && "user".equals(m.role())) previousUser = i;
                groups.add(new Group(i, i + 1, false));
                i++;
            }
        }
        int target = Math.min(budget.target(), budget.hardLimit());
        if (before <= target && tools <= budget.toolTarget())
            return new Result(Decision.UNCHANGED, List.copyOf(input), before, before, 0, 0, "fits");

        // Bundle old exchanges. Keep system instructions and the newest tool batch independent.
        List<Group> units = new ArrayList<>();
        for (Group g : groups) {
            if (!units.isEmpty() && g.start < taskStart && g.start != latest
                    && !"user".equals(input.get(g.start).role()) && !"system".equals(input.get(g.start).role())) {
                Group prior = units.getLast();
                if (prior.start != latest && !"system".equals(input.get(prior.start).role())) {
                    units.set(units.size() - 1, new Group(prior.start, g.end, false));
                    continue;
                }
            }
            units.add(g);
        }
        Set<String> query = terms(input.get(taskStart).content());
        List<Candidate> optional = new ArrayList<>();
        List<Group> required = new ArrayList<>();
        for (Group g : units) {
            if (g.start == latest || "system".equals(input.get(g.start).role())
                    || (g.start >= taskStart && !g.batch)) {
                required.add(g);
            } else {
                Set<String> matched = new HashSet<>();
                for (ChatMessage m : input.subList(g.start, g.end)) {
                    collectTerms(m.content(), query, matched);
                }
                optional.add(new Candidate(g, matched.size(),
                        role == Role.CODER ? g.batch : g.start == previousUser && query.size() <= 2));
            }
        }
        optional.sort(Comparator.comparing(Candidate::recent).thenComparingInt(Candidate::matches)
                .thenComparingInt(c -> c.group.start).reversed());
        ChatMessage[] kept = new ChatMessage[input.size()];
        long used = schemaTokens;
        int toolLeft = budget.toolTarget();
        int excerpts = 0;
        int omitted = 0;
        // Reserve space for fixed content before allocating the newest results.
        required.sort(Comparator.comparing(Group::batch));
        List<Group> order = new ArrayList<>(required);
        optional.forEach(c -> order.add(c.group));
        for (int k = 0; k < order.size(); k++) {
            Group g = order.get(k);
            boolean pinned = k < required.size();
            int results = 0;
            long fixed = 0;
            for (int i = g.start; i < g.end; i++) {
                fixed += fixedCosts[i];
                if ("tool".equals(input.get(i).role())) results++;
            }
            if (!pinned && used + fixed > target) {
                omitted++;
                continue;
            }
            long available = target - used - fixed;
            if (pinned && available < 32L * results) available = budget.hardLimit() - used - fixed;
            int allowance = (int) Math.min(Math.max(0, available), toolLeft);
            int changed = 0;
            long amount = fixed;
            for (int i = g.start; i < g.end; i++) {
                ChatMessage m = input.get(i);
                if ("tool".equals(m.role())) {
                    int share = allowance / results--;
                    int tokens = textCosts[i];
                    if (tokens > share && share >= 32 && plain(m.content())) {
                        m = ChatMessage.tool(excerpt(m.content(), share), m.toolCallId());
                        tokens = estimate(m.content());
                        changed++;
                    }
                    allowance = Math.max(0, allowance - tokens);
                    amount += tokens;
                }
                kept[i] = m;
            }
            if (!pinned && (used + amount > target || amount - fixed > toolLeft)) {
                Arrays.fill(kept, g.start, g.end, null);
                omitted++;
                continue;
            }
            used += amount;
            if (used > budget.hardLimit()) return blocked(before, "protected-overflow");
            toolLeft = (int) Math.max(0, toolLeft - (amount - fixed));
            excerpts += changed;
        }
        List<ChatMessage> view = Arrays.stream(kept).filter(Objects::nonNull).toList();
        return new Result(omitted + excerpts == 0 ? Decision.UNCHANGED : Decision.SELECTED,
                view, before, used, omitted, excerpts, used > target ? "protected-overage" : "budget");
    }

    private static Result blocked(long before, String reason) {
        return new Result(Decision.BLOCKED, List.of(), before, 0, 0, 0, reason);
    }

    private static boolean plain(String text) {
        String stripped = text.stripLeading();
        return !stripped.startsWith("{") && !stripped.startsWith("[");
    }

    private static final Pattern DIAGNOSTIC = Pattern.compile(
            "(?i)\\b(?:error|failed|failure|exception|fatal|assertionerror|traceback)\\b|错误|失败|异常");

    private static String gap(int bytes) {
        return "\n[omitted " + bytes + " bytes]\n";
    }

    private static String excerpt(String text, int tokens) {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        int head = (tokens * 3 - 48) / 2;
        int tail = bytes.length - head;
        while ((bytes[head] & 0xc0) == 0x80) head--;
        while ((bytes[tail] & 0xc0) == 0x80) tail++;
        if (tokens >= 96) {
            var match = DIAGNOSTIC.matcher(text);
            if (match.find()) {
                int at = text.substring(0, match.start()).getBytes(StandardCharsets.UTF_8).length;
                // Reserve two gap markers, a bounded diagnostic window and both ends.
                int window = (tokens * 3 - 80) / 2;
                int endSize = window / 2;
                int start = Math.max(endSize, at - window / 3);
                int end = Math.min(bytes.length - endSize, start + window);
                if (at >= endSize && at + 24 < bytes.length - endSize) {
                    head = endSize;
                    tail = bytes.length - endSize;
                    while ((bytes[head] & 0xc0) == 0x80) head--;
                    while ((bytes[start] & 0xc0) == 0x80) start++;
                    while ((bytes[end] & 0xc0) == 0x80) end--;
                    while ((bytes[tail] & 0xc0) == 0x80) tail++;
                    return new String(bytes, 0, head, StandardCharsets.UTF_8)
                            + (start > head ? gap(start - head) : "")
                            + new String(bytes, start, end - start, StandardCharsets.UTF_8)
                            + (tail > end ? gap(tail - end) : "")
                            + new String(bytes, tail, bytes.length - tail, StandardCharsets.UTF_8);
                }
            }
        }
        return new String(bytes, 0, head, StandardCharsets.UTF_8)
                + gap(tail - head)
                + new String(bytes, tail, bytes.length - tail, StandardCharsets.UTF_8);
    }

    private static final Pattern TERM = Pattern.compile("[\\p{IsHan}]+|[\\p{L}\\p{N}_./-]+");

    private static Set<String> terms(String text) {
        Set<String> terms = new HashSet<>();
        collectTerms(text, null, terms);
        return terms;
    }

    private static void collectTerms(String text, Set<String> query, Set<String> terms) {
        if (query != null && terms.size() == query.size()) return;
        String lower = text.toLowerCase(Locale.ROOT);
        // A short query often shares no identifiers with a large log. Avoid tokenizing
        // the entire log when even a substring match is impossible.
        int attainable = query == null ? Integer.MAX_VALUE : query.size();
        if (query != null && query.size() <= 32 && lower.length() > 512) {
            attainable = terms.size();
            for (String term : query)
                if (!terms.contains(term) && lower.contains(term)) attainable++;
            if (attainable == terms.size()) return;
        }
        var matcher = TERM.matcher(lower);
        while (matcher.find()) {
            if (terms.size() == attainable) break;
            String word = matcher.group();
            if (Character.UnicodeScript.of(word.codePointAt(0)) == Character.UnicodeScript.HAN) {
                for (int i = 0; i < word.length();) {
                    int next = word.offsetByCodePoints(i, 1);
                    if (next == word.length()) break;
                    String pair = word.substring(i, word.offsetByCodePoints(next, 1));
                    if (query == null || query.contains(pair)) terms.add(pair);
                    i = next;
                }
            }
            if (query == null || query.contains(word)) terms.add(word);
        }
    }
}
