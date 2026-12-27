package dev.kualu.web.permission;

import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Locale;

/** Grants in {@code agent.user_tool_grants} (see {@code V18__user_tool_grants.sql}). */
public class PostgresToolGrantStore implements ToolGrantStore {

    private final JdbcTemplate jdbc;

    public PostgresToolGrantStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public List<Stored> listByOwner(String owner) {
        return jdbc.query(
                "select scope, server, tool, created_at from agent.user_tool_grants"
                        + " where owner = ? order by scope, server, tool",
                (rs, rowNum) -> new Stored(
                        new ToolGrant(ToolGrant.Scope.valueOf(rs.getString("scope").toUpperCase(Locale.ROOT)),
                                rs.getString("server"), rs.getString("tool")),
                        rs.getTimestamp("created_at").toInstant()),
                owner);
    }

    @Override
    public boolean contains(String owner, ToolGrant grant) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "select exists (select 1 from agent.user_tool_grants"
                        + " where owner = ? and scope = ? and server = ? and tool = ?)",
                Boolean.class, owner, column(grant.scope()), grant.server(), grant.tool()));
    }

    @Override
    public void add(String owner, ToolGrant grant) {
        jdbc.update(
                "insert into agent.user_tool_grants (owner, scope, server, tool) values (?, ?, ?, ?)"
                        + " on conflict do nothing",
                owner, column(grant.scope()), grant.server(), grant.tool());
    }

    @Override
    public boolean remove(String owner, ToolGrant grant) {
        return jdbc.update(
                "delete from agent.user_tool_grants where owner = ? and scope = ? and server = ? and tool = ?",
                owner, column(grant.scope()), grant.server(), grant.tool()) > 0;
    }

    @Override
    public void removeServer(String owner, ToolGrant.Scope scope, String server) {
        jdbc.update("delete from agent.user_tool_grants where owner = ? and scope = ? and server = ?",
                owner, column(scope), server);
    }

    private static String column(ToolGrant.Scope scope) {
        return scope.name().toLowerCase(Locale.ROOT);
    }
}
