package dev.kualu.web.api;

import dev.kualu.web.api.ApiDtos.PermissionAnswerBody;
import dev.kualu.web.api.ApiDtos.PermissionDecision;
import dev.kualu.web.api.ApiDtos.ToolGrantResponse;
import dev.kualu.web.permission.ToolGrant;
import dev.kualu.web.permission.ToolPermissionService;
import dev.kualu.web.permission.ToolPermissionService.Decision;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Answers to permission prompts, and the caller's own "always allow" list. */
@RestController
@RequestMapping("/api/v1")
public class ToolPermissionController {

    private final ToolPermissionService permissions;

    public ToolPermissionController(ToolPermissionService permissions) {
        this.permissions = permissions;
    }

    /** Answers the prompt a streaming turn sent as its {@code permission} event. */
    @PostMapping("/sessions/{id}/permissions/{requestId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void answer(@AuthenticationPrincipal String username, @PathVariable String id,
            @PathVariable String requestId, @RequestBody PermissionAnswerBody body) {
        boolean delivered;
        try {
            delivered = permissions.answer(username, id, requestId, decisions(body));
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, ex.getMessage());
        }
        if (!delivered) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "这个授权请求已处理或已过期");
        }
    }

    @GetMapping("/settings/tool-permissions")
    public List<ToolGrantResponse> list(@AuthenticationPrincipal String username) {
        return permissions.granted(username).stream()
                .map(stored -> new ToolGrantResponse(
                        stored.grant().scope().name().toLowerCase(Locale.ROOT),
                        stored.grant().server(), stored.grant().tool(), stored.createdAt().toString()))
                .toList();
    }

    /** Query parameters because MCP tool names may contain slashes. */
    @DeleteMapping("/settings/tool-permissions")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void revoke(@AuthenticationPrincipal String username, @RequestParam String scope,
            @RequestParam String server, @RequestParam String tool) {
        ToolGrant.Scope parsed = switch (scope) {
            case "own" -> ToolGrant.Scope.OWN;
            case "shared" -> ToolGrant.Scope.SHARED;
            default -> throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "scope must be own or shared");
        };
        if (!permissions.revoke(username, new ToolGrant(parsed, server, tool))) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "no such permission");
        }
    }

    private static Map<String, Decision> decisions(PermissionAnswerBody body) {
        Map<String, Decision> decisions = new HashMap<>();
        for (PermissionDecision entry : body.decisions() == null ? List.<PermissionDecision>of() : body.decisions()) {
            Decision decision = switch (entry.decision() == null ? "" : entry.decision()) {
                case "once" -> Decision.ONCE;
                case "always" -> Decision.ALWAYS;
                case "deny" -> Decision.DENY;
                default -> throw new IllegalArgumentException("decision must be once, always or deny");
            };
            if (entry.callId() == null || decisions.put(entry.callId(), decision) != null) {
                throw new IllegalArgumentException("exactly one decision per call is required");
            }
        }
        return decisions;
    }
}
