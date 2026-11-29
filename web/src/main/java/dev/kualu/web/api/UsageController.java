package dev.kualu.web.api;

import dev.kualu.web.api.ApiDtos.UsageBucket;
import dev.kualu.web.api.ApiDtos.UsageStatsResponse;
import dev.kualu.web.api.ApiDtos.UsageTotals;
import dev.kualu.web.api.ApiDtos.UsageUserSummary;
import dev.kualu.web.usage.TokenUsageStore;
import dev.kualu.web.usage.TokenUsageStore.Bucket;
import dev.kualu.web.usage.TokenUsageStore.Granularity;
import dev.kualu.web.usage.TokenUsageStore.UserSummary;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * Token-consumption statistics. Users read their own usage; admins also read
 * every user's usage (and per-user summaries). Buckets are labelled in
 * Asia/Shanghai wall time and cover chat turns plus memory-compression runs.
 */
@RestController
@RequestMapping("/api/v1")
public class UsageController {

    /** Default window when the caller passes neither bound. */
    private static final Duration DEFAULT_WINDOW = Duration.ofDays(30);

    private final TokenUsageStore store;

    public UsageController(TokenUsageStore store) {
        this.store = store;
    }

    /** The caller's own token consumption, bucketed by {@code granularity=day|hour}. */
    @GetMapping("/usage")
    public UsageStatsResponse myUsage(
            @AuthenticationPrincipal String username,
            @RequestParam(defaultValue = "day") String granularity,
            @RequestParam(required = false) String from,
            @RequestParam(required = false) String to) {
        return stats(username, granularity, from, to);
    }

    /** All-users consumption, or one user's when {@code user} is set. */
    @GetMapping("/admin/usage")
    @PreAuthorize("hasRole('ADMIN')")
    public UsageStatsResponse adminUsage(
            @RequestParam(required = false) String user,
            @RequestParam(defaultValue = "day") String granularity,
            @RequestParam(required = false) String from,
            @RequestParam(required = false) String to) {
        return stats(user, granularity, from, to);
    }

    /** Per-user consumption summaries (largest total first) for the admin table. */
    @GetMapping("/admin/usage/users")
    @PreAuthorize("hasRole('ADMIN')")
    public List<UsageUserSummary> adminUsers(
            @RequestParam(required = false) String from,
            @RequestParam(required = false) String to) {
        Instant toInstant = parseInstant(to, Instant.now());
        Instant fromInstant = parseInstant(from, toInstant.minus(DEFAULT_WINDOW));
        return store.userSummaries(fromInstant, toInstant).stream()
                .map(UsageController::toResponse)
                .toList();
    }

    /** {@code owner} of {@code null} aggregates every user (admin overview). */
    private UsageStatsResponse stats(String owner, String granularity, String from, String to) {
        Granularity g = parseGranularity(granularity);
        Instant toInstant = parseInstant(to, Instant.now());
        Instant fromInstant = parseInstant(from, toInstant.minus(DEFAULT_WINDOW));
        List<Bucket> buckets = store.buckets(owner, fromInstant, toInstant, g);
        long prompt = 0;
        long completion = 0;
        long total = 0;
        long reasoning = 0;
        long cached = 0;
        List<UsageBucket> out = new ArrayList<>(buckets.size());
        for (Bucket bucket : buckets) {
            prompt += bucket.promptTokens();
            completion += bucket.completionTokens();
            total += bucket.totalTokens();
            reasoning += bucket.reasoningTokens();
            cached += bucket.cachedTokens();
            out.add(new UsageBucket(bucket.bucket(), bucket.promptTokens(), bucket.completionTokens(),
                    bucket.totalTokens(), bucket.reasoningTokens(), bucket.cachedTokens()));
        }
        return new UsageStatsResponse(g == Granularity.DAY ? "day" : "hour",
                fromInstant.toString(), toInstant.toString(),
                new UsageTotals(prompt, completion, total, reasoning, cached), out);
    }

    private static UsageUserSummary toResponse(UserSummary summary) {
        return new UsageUserSummary(summary.username(), summary.promptTokens(), summary.completionTokens(),
                summary.totalTokens(), summary.reasoningTokens(), summary.cachedTokens(),
                summary.lastUsedAt().toString());
    }

    private static Granularity parseGranularity(String value) {
        try {
            return Granularity.parse(value);
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, ex.getMessage());
        }
    }

    private static Instant parseInstant(String value, Instant fallback) {
        if (value == null || value.isBlank()) {
            return fallback;
        }
        try {
            return Instant.parse(value);
        } catch (DateTimeException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "invalid instant: " + value);
        }
    }
}
