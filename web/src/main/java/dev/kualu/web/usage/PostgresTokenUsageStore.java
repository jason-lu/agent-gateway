package dev.kualu.web.usage;

import dev.kualu.llm.TokenUsage;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/** Consumption rows in {@code agent.token_usage_events} (see {@code V16__token_usage_events.sql}). */
public class PostgresTokenUsageStore implements TokenUsageStore {

    private static final RowMapper<Bucket> BUCKET_MAPPER = (rs, rowNum) -> new Bucket(
            rs.getString("bucket"),
            rs.getLong("prompt_tokens"),
            rs.getLong("completion_tokens"),
            rs.getLong("total_tokens"),
            rs.getLong("reasoning_tokens"),
            rs.getLong("cached_tokens"));

    private static final RowMapper<UserSummary> SUMMARY_MAPPER = (rs, rowNum) -> new UserSummary(
            rs.getString("owner"),
            rs.getLong("prompt_tokens"),
            rs.getLong("completion_tokens"),
            rs.getLong("total_tokens"),
            rs.getLong("reasoning_tokens"),
            rs.getLong("cached_tokens"),
            rs.getTimestamp("last_used_at").toInstant());

    private final JdbcTemplate jdbc;

    public PostgresTokenUsageStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void record(String owner, String sessionId, String agentId, TokenUsage usage, Instant at) {
        if (usage == null || usage.isEmpty()) {
            return;
        }
        jdbc.update("""
                insert into agent.token_usage_events
                    (created_at, owner, session_id, agent_id, prompt_tokens, completion_tokens,
                     total_tokens, reasoning_tokens, cached_tokens)
                values (?, ?, ?::uuid, ?, ?, ?, ?, ?, ?)
                """,
                Timestamp.from(at), owner, sessionId, agentId,
                usage.promptTokens(), usage.completionTokens(), usage.totalTokens(),
                usage.reasoningTokens(), usage.cachedTokens());
    }

    @Override
    public List<Bucket> buckets(String owner, Instant from, Instant to, Granularity granularity) {
        String trunc = granularity == Granularity.DAY ? "day" : "hour";
        String pattern = granularity == Granularity.DAY ? "YYYY-MM-DD" : "YYYY-MM-DD\"T\"HH24:00";
        StringBuilder sql = new StringBuilder("""
                select to_char(date_trunc('%s', created_at at time zone 'Asia/Shanghai'), '%s') as bucket,
                       coalesce(sum(prompt_tokens), 0) as prompt_tokens,
                       coalesce(sum(completion_tokens), 0) as completion_tokens,
                       coalesce(sum(total_tokens), 0) as total_tokens,
                       coalesce(sum(reasoning_tokens), 0) as reasoning_tokens,
                       coalesce(sum(cached_tokens), 0) as cached_tokens
                from agent.token_usage_events
                where created_at >= ? and created_at < ?
                """.formatted(trunc, pattern));
        List<Object> args = new ArrayList<>(3);
        args.add(Timestamp.from(from));
        args.add(Timestamp.from(to));
        if (owner != null) {
            sql.append(" and owner = ?");
            args.add(owner);
        }
        sql.append(" group by 1 order by 1");
        return jdbc.query(sql.toString(), BUCKET_MAPPER, args.toArray());
    }

    @Override
    public List<UserSummary> userSummaries(Instant from, Instant to) {
        return jdbc.query("""
                select owner,
                       coalesce(sum(prompt_tokens), 0) as prompt_tokens,
                       coalesce(sum(completion_tokens), 0) as completion_tokens,
                       coalesce(sum(total_tokens), 0) as total_tokens,
                       coalesce(sum(reasoning_tokens), 0) as reasoning_tokens,
                       coalesce(sum(cached_tokens), 0) as cached_tokens,
                       max(created_at) as last_used_at
                from agent.token_usage_events
                where created_at >= ? and created_at < ?
                group by owner
                order by sum(total_tokens) desc, owner
                """,
                SUMMARY_MAPPER, Timestamp.from(from), Timestamp.from(to));
    }
}
