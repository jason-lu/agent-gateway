package dev.kualu.web.usage;

import dev.kualu.llm.TokenUsage;

import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** In-memory token consumption, for {@code agent.store=memory}. */
public class InMemoryTokenUsageStore implements TokenUsageStore {

    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    /** One stored consumption event; {@code agentId} is {@code null} for the orchestrator. */
    public record Event(String owner, String sessionId, String agentId, TokenUsage usage, Instant at) {
    }

    private final List<Event> events = Collections.synchronizedList(new ArrayList<>());

    @Override
    public void record(String owner, String sessionId, String agentId, TokenUsage usage, Instant at) {
        if (usage == null || usage.isEmpty()) {
            return;
        }
        events.add(new Event(owner, sessionId, agentId, usage, at));
    }

    /** Everything recorded so far, oldest first (tests). */
    public List<Event> events() {
        synchronized (events) {
            return List.copyOf(events);
        }
    }

    @Override
    public List<Bucket> buckets(String owner, Instant from, Instant to, Granularity granularity) {
        Map<String, long[]> byBucket = new LinkedHashMap<>();
        synchronized (events) {
            for (Event event : events) {
                if (owner != null && !owner.equals(event.owner())) {
                    continue;
                }
                if (event.at().isBefore(from) || !event.at().isBefore(to)) {
                    continue;
                }
                long[] sums = byBucket.computeIfAbsent(label(event.at(), granularity), k -> new long[5]);
                sums[0] += event.usage().promptTokens();
                sums[1] += event.usage().completionTokens();
                sums[2] += event.usage().totalTokens();
                sums[3] += event.usage().reasoningTokens();
                sums[4] += event.usage().cachedTokens();
            }
        }
        return byBucket.entrySet().stream()
                .map(e -> new Bucket(e.getKey(), e.getValue()[0], e.getValue()[1], e.getValue()[2],
                        e.getValue()[3], e.getValue()[4]))
                .toList();
    }

    @Override
    public List<UserSummary> userSummaries(Instant from, Instant to) {
        Map<String, long[]> byOwner = new LinkedHashMap<>();
        Map<String, Instant> lastUsed = new LinkedHashMap<>();
        synchronized (events) {
            for (Event event : events) {
                if (event.at().isBefore(from) || !event.at().isBefore(to)) {
                    continue;
                }
                long[] sums = byOwner.computeIfAbsent(event.owner(), k -> new long[5]);
                sums[0] += event.usage().promptTokens();
                sums[1] += event.usage().completionTokens();
                sums[2] += event.usage().totalTokens();
                sums[3] += event.usage().reasoningTokens();
                sums[4] += event.usage().cachedTokens();
                lastUsed.merge(event.owner(), event.at(), (a, b) -> a.isAfter(b) ? a : b);
            }
        }
        List<UserSummary> out = new ArrayList<>();
        byOwner.forEach((owner, sums) -> out.add(
                new UserSummary(owner, sums[0], sums[1], sums[2], sums[3], sums[4], lastUsed.get(owner))));
        out.sort(Comparator.comparingLong(UserSummary::totalTokens).reversed().thenComparing(UserSummary::username));
        return List.copyOf(out);
    }

    /** Bucket label in Asia/Shanghai wall time, matching the Postgres {@code to_char} formats. */
    private static String label(Instant at, Granularity granularity) {
        ZonedDateTime zdt = at.atZone(ZONE);
        if (granularity == Granularity.DAY) {
            return zdt.toLocalDate().toString();
        }
        return String.format("%sT%02d:00", zdt.toLocalDate(), zdt.getHour());
    }
}
