package dev.kualu.web.permission;

import com.google.gson.JsonObject;
import dev.kualu.agentscope.SubAgentDelegation;
import dev.kualu.llm.AgentTool;
import dev.kualu.llm.ToolCall;
import dev.kualu.llm.tools.ToolPermissions.Answer;
import dev.kualu.mcp.McpRemoteTool;
import dev.kualu.mcp.McpToolAdapter;
import dev.kualu.web.permission.ToolGrant.Scope;
import dev.kualu.web.permission.ToolPermissionService.Decision;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Which tools ask, and what happens to a prompt (the tables in spec react-agent-turn-loop S2.5). */
class ToolPermissionServiceTest {

    private final ToolGrantStore grants = new InMemoryToolGrantStore();
    private final ToolPermissionService service = service(true, Duration.ofSeconds(10));

    private ToolPermissionService service(boolean enabled, Duration timeout) {
        return new ToolPermissionService(new PermissionProperties(enabled, timeout), grants, Duration.ofMillis(20));
    }

    private static AgentTool mcp(String server, String tool) {
        return new McpToolAdapter(server, new McpRemoteTool(tool, "", new JsonObject()),
                (name, arguments, timeout) -> null, Duration.ofSeconds(1), 100);
    }

    private static AgentTool delegate(String name, AgentTool... inner) {
        return new SubAgentDelegation.Delegate() {
            @Override public List<AgentTool> innerTools() { return List.of(inner); }
            @Override public String name() { return name; }
            @Override public String description() { return ""; }
            @Override public String parametersJson() { return "{}"; }
            @Override public String execute(String argumentsJson) { return ""; }
        };
    }

    private static ToolCall call(String id, String name) {
        return new ToolCall(id, name, "{\"id\":\"" + id + "\"}");
    }

    /** A user who reacts to prompts on the spot. */
    private static PermissionChannel user(Consumer<PermissionPrompt> onPrompt) {
        return new PermissionChannel() {
            @Override public void prompt(PermissionPrompt prompt) { onPrompt.accept(prompt); }
            @Override public void keepAlive() { }
        };
    }

    // ---------------------------------------------------------------- which calls ask

    @Test
    void onlyMcpToolsOnUntrustedServersAsk() {
        TurnPermissions turn = service.forTurn("ada", "s1", null);
        turn.addOwn(List.of(mcp("github", "search")));
        turn.addShared(List.of(mcp("office", "create"), mcp("wiki", "edit")), Set.of("office"));

        assertFalse(turn.asks("mcp_office_create"));
        assertTrue(turn.asks("mcp_wiki_edit"));
        assertTrue(turn.asks("mcp_github_search"));
        assertTrue(turn.asks("mcp_never_heard_of"), "an MCP tool of unknown origin asks");
        for (String builtIn : List.of("web_search", "save_memory", "load_tool_schema")) {
            assertFalse(turn.asks(builtIn));
        }
    }

    @Test
    void aUsersOwnServerDoesNotInheritTrustOrConsentFromASharedOne() {
        grants.add("ada", new ToolGrant(Scope.SHARED, "office", "create"));
        TurnPermissions turn = service.forTurn("ada", "s1", null);
        turn.addOwn(List.of(mcp("office", "create")));
        // Not possible today, as the user's server hides the shared one; the first tool runs, so it counts.
        turn.addShared(List.of(mcp("office", "create")), Set.of("office"));

        assertTrue(turn.asks("mcp_office_create"));
    }

    @Test
    void aDelegationAsksIfAnythingInsideWould() {
        TurnPermissions turn = service.forTurn("ada", "s1", null);
        AgentTool shell = mcp("sandbox", "shell");
        turn.addOwn(List.of(shell));
        turn.addShared(List.of(mcp("office", "create")), Set.of("office"));
        turn.addDelegations(List.of(delegate("delegate_coder", shell, mcp("office", "create")),
                delegate("delegate_writer", mcp("office", "create"))));

        assertTrue(turn.asks("delegate_coder"));
        assertFalse(turn.asks("delegate_writer"));

        grants.add("ada", new ToolGrant(Scope.OWN, "sandbox", "shell"));
        assertFalse(turn.asks("delegate_coder"));
    }

    @Test
    void switchedOffNothingAsks() {
        TurnPermissions turn = service(false, Duration.ofSeconds(1)).forTurn("ada", "s1", null);
        turn.addOwn(List.of(mcp("github", "search")));
        assertFalse(turn.asks("mcp_github_search"));
    }

    // ---------------------------------------------------------------- answers

    @Test
    void answersReachTheirCallsAndAlwaysIsRemembered() {
        List<PermissionPrompt> prompts = new ArrayList<>();
        TurnPermissions turn = service.forTurn("ada", "s1", user(prompt -> {
            prompts.add(prompt);
            assertTrue(service.answer("ada", "s1", prompt.requestId(),
                    Map.of("c1", Decision.ONCE, "c2", Decision.ALWAYS, "c3", Decision.DENY)));
            assertFalse(service.answer("ada", "s1", prompt.requestId(),
                    Map.of("c1", Decision.ONCE, "c2", Decision.ONCE, "c3", Decision.ONCE)), "only one answer counts");
        }));
        turn.addOwn(List.of(mcp("github", "search"), mcp("github", "issues/create"), mcp("mail", "send")));

        assertEquals(List.of(Answer.ALLOW, Answer.ALLOW, Answer.DENY), turn.ask(List.of(
                call("c1", "mcp_github_search"), call("c2", "mcp_github_issues_create"),
                call("c3", "mcp_mail_send"))));

        PermissionPrompt.Call shown = prompts.getFirst().calls().get(1);
        assertEquals(new PermissionPrompt.Call("c2", "mcp_github_issues_create", "github", "issues/create",
                "{\"id\":\"c2\"}", true), shown);
        assertTrue(turn.asks("mcp_github_search"));
        assertFalse(turn.asks("mcp_github_issues_create"), "counts for the rest of the turn");
        assertTrue(turn.asks("mcp_mail_send"));
        assertEquals(1, service.granted("ada").size());
        assertTrue(service.granted("bob").isEmpty());

        assertTrue(service.revoke("ada", new ToolGrant(Scope.OWN, "github", "issues/create")));
        assertTrue(turn.asks("mcp_github_issues_create"), "revoking works at once");
    }

    @Test
    void onlyTheOwnerCanAnswerAndOnlyCompletely() {
        TurnPermissions turn = service.forTurn("ada", "s1", user(prompt -> {
            Map<String, Decision> yes = Map.of("c1", Decision.ONCE);
            assertFalse(service.answer("bob", "s1", prompt.requestId(), yes));
            assertFalse(service.answer("ada", "s2", prompt.requestId(), yes));
            assertFalse(service.answer("ada", "s1", "no-such-request", yes));
            assertThrows(IllegalArgumentException.class,
                    () -> service.answer("ada", "s1", prompt.requestId(), Map.of()));
            assertThrows(IllegalArgumentException.class, () -> service.answer("ada", "s1", prompt.requestId(),
                    Map.of("c1", Decision.ONCE, "c9", Decision.ONCE)));
            // A delegation can't be allowed for good.
            assertThrows(IllegalArgumentException.class,
                    () -> service.answer("ada", "s1", prompt.requestId(), Map.of("c1", Decision.ALWAYS)));
            assertFalse(prompt.calls().getFirst().alwaysOffered());
            assertTrue(service.answer("ada", "s1", prompt.requestId(), Map.of("c1", Decision.DENY)));
        }));
        assertEquals(List.of(Answer.DENY), turn.ask(List.of(call("c1", "delegate_coder"))));
    }

    @Test
    void noAnswerInTimeDenies() {
        List<String> requests = new ArrayList<>();
        ToolPermissionService quick = service(true, Duration.ofMillis(100));
        TurnPermissions turn = quick.forTurn("ada", "s1", user(prompt -> requests.add(prompt.requestId())));

        assertEquals(List.of(Answer.deny(ToolPermissionService.NO_ANSWER)),
                turn.ask(List.of(call("c1", "mcp_x_y"))));
        assertFalse(quick.answer("ada", "s1", requests.getFirst(), Map.of("c1", Decision.ONCE)), "too late");
    }

    @Test
    void aTurnWithoutAWayToAskDenies() {
        assertEquals(List.of(Answer.deny(ToolPermissionService.CANNOT_ASK)),
                service.forTurn("ada", "s1", null).ask(List.of(call("c1", "mcp_x_y"))));
    }

    @Test
    void aClientThatLeftIsNoticedWhileWaiting() {
        IllegalStateException gone = new IllegalStateException("SSE send failed");
        List<String> requests = new ArrayList<>();
        TurnPermissions turn = service.forTurn("ada", "s1", new PermissionChannel() {
            @Override public void prompt(PermissionPrompt prompt) { requests.add(prompt.requestId()); }
            @Override public void keepAlive() { throw gone; }
        });

        assertSame(gone, assertThrows(IllegalStateException.class,
                () -> turn.ask(List.of(call("c1", "mcp_x_y")))));
        assertFalse(service.answer("ada", "s1", requests.getFirst(), Map.of("c1", Decision.ONCE)));
    }

    @Test
    void changingAnOwnServerForgetsOnlyItsConsent() {
        grants.add("ada", new ToolGrant(Scope.OWN, "wiki", "edit"));
        grants.add("ada", new ToolGrant(Scope.OWN, "wiki2", "edit"));
        grants.add("ada", new ToolGrant(Scope.SHARED, "wiki", "edit"));
        grants.add("bob", new ToolGrant(Scope.OWN, "wiki", "edit"));

        service.forgetOwnServer("ada", "wiki");

        assertEquals(List.of(new ToolGrant(Scope.OWN, "wiki2", "edit"), new ToolGrant(Scope.SHARED, "wiki", "edit")),
                service.granted("ada").stream().map(ToolGrantStore.Stored::grant).toList());
        assertEquals(1, service.granted("bob").size());
    }
}
