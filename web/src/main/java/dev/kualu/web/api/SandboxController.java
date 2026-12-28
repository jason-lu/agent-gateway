package dev.kualu.web.api;

import dev.kualu.web.api.ApiDtos.SandboxBody;
import dev.kualu.web.api.ApiDtos.SandboxResponse;
import dev.kualu.web.mcp.SandboxDirectory;
import dev.kualu.web.mcp.SandboxDirectory.Action;
import dev.kualu.web.mcp.SandboxDirectory.State;
import dev.kualu.web.mcp.SandboxDirectory.Status;
import dev.kualu.web.mcp.UserMcpServerStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.util.Locale;

/**
 * The caller's own shell sandbox. Changes take a few seconds: they answer 202 and the state is
 * {@code pending} until they are done.
 */
@RestController
@RequestMapping("/api/v1/settings/sandbox")
public class SandboxController {

    private static final Logger log = LoggerFactory.getLogger(SandboxController.class);

    private final SandboxDirectory sandboxes;
    private final UserMcpServerStore mcpServers;

    public SandboxController(SandboxDirectory sandboxes, UserMcpServerStore mcpServers) {
        this.sandboxes = sandboxes;
        this.mcpServers = mcpServers;
    }

    @GetMapping
    public SandboxResponse get(@AuthenticationPrincipal String username) {
        if (!sandboxes.selfService()) {
            return new SandboxResponse(false, "off", false, false, null);
        }
        Status status = sandboxes.status(username);
        return new SandboxResponse(true, status.state().name().toLowerCase(Locale.ROOT),
                status.full(), status.files(), status.error());
    }

    @PutMapping
    @ResponseStatus(HttpStatus.ACCEPTED)
    public SandboxResponse set(@AuthenticationPrincipal String username, @RequestBody SandboxBody body) {
        if (body.enabled() == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "enabled is required");
        }
        Status status = changeable(username);
        boolean on = status.state() == State.ON;
        if (body.enabled() == on) {
            return get(username);
        }
        if (body.enabled()) {
            if (status.full()) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "沙箱名额已满，请稍后再试或联系管理员");
            }
            if (mcpServers.find(username, SandboxDirectory.SERVER_NAME).isPresent()) {
                throw new ResponseStatusException(HttpStatus.CONFLICT,
                        "你有一个名为 sandbox 的 MCP 服务器，它会挡住沙箱，请先删除或改名");
            }
        }
        return request(username, body.enabled() ? Action.ON : Action.OFF);
    }

    /** Turns the sandbox off and deletes everything in it. */
    @DeleteMapping
    @ResponseStatus(HttpStatus.ACCEPTED)
    public SandboxResponse delete(@AuthenticationPrincipal String username) {
        changeable(username);
        return request(username, Action.DELETE);
    }

    private Status changeable(String username) {
        if (!sandboxes.selfService()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "这里没有开放沙箱自助开关");
        }
        Status status = sandboxes.status(username);
        if (status.state() == State.PENDING) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "上一次操作还在进行中，请稍候");
        }
        return status;
    }

    private SandboxResponse request(String username, Action action) {
        try {
            sandboxes.request(username, action);
        } catch (IOException ex) {
            log.warn("sandbox request could not be written: {}", ex.toString());
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "沙箱服务暂时不可用");
        }
        log.info("sandbox request: owner={} action={}", username, action);
        return get(username);
    }
}
