package dev.kualu.web.permission;

import dev.kualu.web.SharedPostgres;
import dev.kualu.web.permission.ToolGrant.Scope;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Real-migration persistence for {@code agent.user_tool_grants} (zonky embedded PostgreSQL). */
class PostgresToolGrantStoreTest {

    private static JdbcTemplate jdbc;
    private static PostgresToolGrantStore store;

    @BeforeAll
    static void startDatabase() {
        var database = SharedPostgres.get().getPostgresDatabase();
        jdbc = new JdbcTemplate(database);
        store = new PostgresToolGrantStore(jdbc);
        Flyway.configure().dataSource(database).schemas("agent").defaultSchema("agent")
                .locations("classpath:db/migration").load().migrate();
        jdbc.update("insert into agent.users (username, password_hash) values ('ada', 'x'), ('bob', 'x')"
                + " on conflict (username) do nothing");
    }

    @BeforeEach
    void resetData() {
        jdbc.execute("truncate agent.user_tool_grants");
    }

    @Test
    void grantsAreKeptPerOwnerScopeServerAndTool() {
        ToolGrant own = new ToolGrant(Scope.OWN, "wiki", "页面/edit");
        store.add("ada", own);
        store.add("ada", own);

        assertTrue(store.contains("ada", own));
        assertFalse(store.contains("bob", own));
        assertFalse(store.contains("ada", new ToolGrant(Scope.SHARED, "wiki", "页面/edit")));
        assertFalse(store.contains("ada", new ToolGrant(Scope.OWN, "wiki", "other")));
        assertEquals(List.of(own), store.listByOwner("ada").stream().map(ToolGrantStore.Stored::grant).toList());

        assertFalse(store.remove("bob", own));
        assertTrue(store.remove("ada", own));
        assertFalse(store.contains("ada", own));
    }

    @Test
    void removingAServerLeavesTheRest() {
        ToolGrant shared = new ToolGrant(Scope.SHARED, "wiki", "edit");
        ToolGrant other = new ToolGrant(Scope.OWN, "mail", "send");
        for (ToolGrant grant : List.of(shared, other, new ToolGrant(Scope.OWN, "wiki", "edit"),
                new ToolGrant(Scope.OWN, "wiki", "read"))) {
            store.add("ada", grant);
        }
        store.removeServer("ada", Scope.OWN, "wiki");
        assertEquals(List.of(other, shared),
                store.listByOwner("ada").stream().map(ToolGrantStore.Stored::grant).toList());
    }
}
