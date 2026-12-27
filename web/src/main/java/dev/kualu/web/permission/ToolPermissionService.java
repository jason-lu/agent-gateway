package dev.kualu.web.permission;

import dev.kualu.llm.ToolCall;
import dev.kualu.llm.tools.ToolPermissions.Answer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Asks users before tool calls run and matches their answers to the waiting turns
 * (spec react-agent-turn-loop S2.5).
 *
 * <p>The waiting turns live in this process, so an answer has to reach the instance that runs
 * the turn. Session locks assume a single instance already.
 */
public class ToolPermissionService {

    public enum Decision {
        ONCE,
        ALWAYS,
        DENY
    }

    static final String NO_ANSWER = "Permission denied: the user did not answer in time";
    static final String CANNOT_ASK = "Permission denied: this kind of request can't ask the user for permission";

    private static final Logger log = LoggerFactory.getLogger(ToolPermissionService.class);
    private static final Duration KEEP_ALIVE = Duration.ofSeconds(5);

    /** A prompt somebody has to answer. {@code grants}: what "always" would store, by call id. */
    private record Waiting(TurnPermissions turn, Map<String, ToolGrant> grants,
            CompletableFuture<Map<String, Decision>> answer) {
    }

    private final PermissionProperties properties;
    private final ToolGrantStore grants;
    private final Duration keepAlive;
    private final Map<String, Waiting> waiting = new ConcurrentHashMap<>();

    public ToolPermissionService(PermissionProperties properties, ToolGrantStore grants) {
        this(properties, grants, KEEP_ALIVE);
    }

    /** Visible for tests. */
    ToolPermissionService(PermissionProperties properties, ToolGrantStore grants, Duration keepAlive) {
        this.properties = properties;
        this.grants = grants;
        this.keepAlive = keepAlive;
    }

    boolean enabled() {
        return properties.enabled();
    }

    boolean isGranted(String owner, ToolGrant grant) {
        return grants.contains(owner, grant);
    }

    /** @param channel how to reach the user, or {@code null} if this turn can't; its asking calls are denied */
    public TurnPermissions forTurn(String owner, String sessionId, PermissionChannel channel) {
        return new TurnPermissions(this, owner, sessionId, channel);
    }

    /** Sends one prompt and waits on the turn's thread. */
    List<Answer> ask(TurnPermissions turn, List<ToolCall> calls) {
        if (turn.channel == null) {
            return calls.stream().map(call -> Answer.deny(CANNOT_ASK)).toList();
        }
        String requestId = UUID.randomUUID().toString();
        Map<String, ToolGrant> offered = new HashMap<>();
        List<PermissionPrompt.Call> shown = new ArrayList<>();
        for (ToolCall call : calls) {
            ToolGrant grant = turn.grantFor(call.name());
            offered.put(call.id(), grant);
            shown.add(new PermissionPrompt.Call(call.id(), call.name(),
                    grant == null ? null : grant.server(), grant == null ? null : grant.tool(),
                    call.arguments(), grant != null));
        }
        Waiting request = new Waiting(turn, offered, new CompletableFuture<>());
        // Registered first: the answer can be faster than prompt() returns.
        waiting.put(requestId, request);
        Map<String, Decision> decisions;
        try {
            turn.channel.prompt(new PermissionPrompt(requestId, shown, properties.timeout()));
            decisions = await(request);
        } finally {
            waiting.remove(requestId);
        }
        log.info("tool permission: session={} owner={} tools={} answer={}", turn.sessionId, turn.owner,
                calls.stream().map(ToolCall::name).toList(),
                decisions.isEmpty() ? "none" : calls.stream().map(call -> decisions.get(call.id())).toList());
        return calls.stream().map(call -> answer(turn, offered.get(call.id()), decisions.get(call.id()))).toList();
    }

    private Answer answer(TurnPermissions turn, ToolGrant grant, Decision decision) {
        if (decision == null) {
            return Answer.deny(NO_ANSWER);
        }
        if (decision == Decision.ALWAYS) {
            try {
                grants.add(turn.owner, grant);
            } catch (RuntimeException ex) {
                log.warn("\"always allow\" was not stored for owner={}; the user will be asked again", turn.owner, ex);
            }
        }
        return decision == Decision.DENY ? Answer.DENY : Answer.ALLOW;
    }

    /** @return the decisions by call id; empty if nobody answered in time */
    private Map<String, Decision> await(Waiting request) {
        long deadline = System.nanoTime() + properties.timeout().toNanos();
        while (true) {
            long left = deadline - System.nanoTime();
            if (left <= 0) {
                // An answer that arrives at this very moment was accepted, so it counts.
                request.answer().complete(Map.of());
                return request.answer().join();
            }
            try {
                return request.answer().get(Math.min(left, keepAlive.toNanos()), TimeUnit.NANOSECONDS);
            } catch (TimeoutException ex) {
                request.turn().channel.keepAlive();
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new CancellationException("interrupted while waiting for permission");
            } catch (ExecutionException ex) {
                throw new IllegalStateException(ex.getCause());
            }
        }
    }

    /**
     * Delivers a user's answer. Takes no session lock: the turn that waits holds one.
     *
     * @param decisions one per call of the prompt, by call id
     * @return {@code false} if this owner has no such prompt waiting in this session (any more)
     * @throws IllegalArgumentException if the decisions don't fit the prompt; it keeps waiting
     */
    public boolean answer(String owner, String sessionId, String requestId, Map<String, Decision> decisions) {
        Waiting request = waiting.get(requestId);
        if (request == null || !request.turn().owner.equals(owner) || !request.turn().sessionId.equals(sessionId)) {
            return false;
        }
        if (!decisions.keySet().equals(request.grants().keySet())) {
            throw new IllegalArgumentException("exactly one decision per call is required");
        }
        decisions.forEach((callId, decision) -> {
            if (decision == Decision.ALWAYS && request.grants().get(callId) == null) {
                throw new IllegalArgumentException("'always' is not possible for call " + callId);
            }
        });
        return request.answer().complete(Map.copyOf(decisions));
    }

    public List<ToolGrantStore.Stored> granted(String owner) {
        return grants.listByOwner(owner);
    }

    /** Takes effect at once, also in a turn that is running. */
    public boolean revoke(String owner, ToolGrant grant) {
        return grants.remove(owner, grant);
    }

    /** For a server the user added, changed or deleted: it may not be the one they said yes to. */
    public void forgetOwnServer(String owner, String server) {
        grants.removeServer(owner, ToolGrant.Scope.OWN, server);
    }
}
