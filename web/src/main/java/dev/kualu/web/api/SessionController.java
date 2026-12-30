package dev.kualu.web.api;

import dev.kualu.web.api.ApiDtos.BranchSessionRequest;
import dev.kualu.web.api.ApiDtos.ContextStatsResponse;
import dev.kualu.web.api.ApiDtos.CreateSessionRequest;
import dev.kualu.web.api.ApiDtos.HistoryMessage;
import dev.kualu.web.api.ApiDtos.MessageResponse;
import dev.kualu.web.api.ApiDtos.RawMessage;
import dev.kualu.web.api.ApiDtos.SessionResponse;
import dev.kualu.web.api.ApiDtos.SseDelta;
import dev.kualu.web.api.ApiDtos.SseDone;
import dev.kualu.web.api.ApiDtos.SseError;
import dev.kualu.web.api.ApiDtos.SseModeration;
import dev.kualu.web.api.ApiDtos.SsePermission;
import dev.kualu.web.api.ApiDtos.SsePermissionCall;
import dev.kualu.web.api.ApiDtos.SseAgent;
import dev.kualu.web.api.ApiDtos.SseTool;
import dev.kualu.llm.ToolEvent;
import dev.kualu.llm.metrics.TurnTimings;
import dev.kualu.web.chat.ChatService;
import dev.kualu.web.chat.LlmNotConfiguredException;
import dev.kualu.web.chat.SessionNotFoundException;
import dev.kualu.web.metrics.TurnMetrics;
import dev.kualu.web.permission.PermissionChannel;
import dev.kualu.web.permission.PermissionPrompt;
import dev.kualu.web.session.Session;
import dev.kualu.web.session.SessionStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.List;
import java.util.concurrent.TimeUnit;

@RestController
@RequestMapping("/api/v1/sessions")
public class SessionController {

    private static final Logger log = LoggerFactory.getLogger(SessionController.class);

    /**
     * Tomcat's connector-wide async timeout is 30s from the moment the async request
     * starts, and SSE writes do not reset it. {@code new SseEmitter()} inherits that
     * default, so any generation longer than 30s is cut mid-stream without a terminal
     * event. Override it with a ceiling generous enough for the longest answers.
     */
    private static final long SSE_TIMEOUT_MS = TimeUnit.MINUTES.toMillis(30);

    /** Per-message image cap — enough for a photo set, small enough to bound the payload. */
    private static final int MAX_IMAGES = 10;

    /** Per-image cap in characters (base64 data URIs included); ~18 MB of binary. */
    private static final int MAX_IMAGE_CHARS = 25_000_000;

    /**
     * Per-message text cap. Long pastes inflate the prompt (slower first token)
     * and crowd the context window; over-limit input is refused with a split hint
     * rather than silently truncated.
     */
    private static final int MAX_CONTENT_CHARS = 8_000;

    /**
     * Per-field cap for live {@code tool} events. These are display hints, not
     * the record of the call — a web_search dump would dwarf the SSE stream — so
     * both arguments and result are clipped here with a visible marker.
     */
    private static final int MAX_TOOL_EVENT_CHARS = 4_000;

    private final SessionStore sessionStore;
    private final ChatService chatService;
    private final TurnMetrics turnMetrics;

    public SessionController(SessionStore sessionStore, ChatService chatService, TurnMetrics turnMetrics) {
        this.sessionStore = sessionStore;
        this.chatService = chatService;
        this.turnMetrics = turnMetrics;
    }

    @GetMapping
    public List<SessionResponse> list(@AuthenticationPrincipal String username) {
        TurnTimings timings = TurnTimings.begin();
        try {
            return sessionStore.listByOwner(username).stream()
                    .map(summary -> new SessionResponse(
                            summary.id(), summary.owner(), summary.title(),
                            summary.createdAt().toString(), summary.messageCount()))
                    .toList();
        } finally {
            turnMetrics.complete("list", "-", timings);
            TurnTimings.clear();
        }
    }

    @PostMapping
    public ResponseEntity<SessionResponse> create(
            @AuthenticationPrincipal String username,
            @RequestBody(required = false) CreateSessionRequest request) {
        String systemPrompt = request == null ? null : request.systemPrompt();
        Session session = sessionStore.create(username, systemPrompt);
        return ResponseEntity.status(HttpStatus.CREATED).body(toResponse(session));
    }

    @GetMapping("/{id}")
    public SessionResponse get(@AuthenticationPrincipal String username, @PathVariable String id) {
        TurnTimings timings = TurnTimings.begin();
        try {
            return toResponse(requireSession(username, id));
        } finally {
            turnMetrics.complete("get", id, timings);
            TurnTimings.clear();
        }
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<Void> delete(@AuthenticationPrincipal String username, @PathVariable String id) {
        if (!sessionStore.delete(username, id)) {
            throw new SessionNotFoundException();
        }
        return ResponseEntity.noContent().build();
    }

    /**
     * Forks a new session from this one: every raw turn up to and including
     * {@code atIndex} (an index into the {@link #history} listing) is copied
     * into a fresh session and the source is left untouched. The chat window's
     * "从这里分叉" action uses this to revisit an earlier decision point with a
     * different choice.
     */
    @PostMapping("/{id}/branch")
    public ResponseEntity<SessionResponse> branch(
            @AuthenticationPrincipal String username,
            @PathVariable String id,
            @RequestBody BranchSessionRequest body) {
        if (body == null || body.atIndex() < 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "atIndex must be >= 0");
        }
        Session source = requireSession(username, id);
        TurnTimings timings = TurnTimings.begin();
        try {
            Session created = chatService.branch(source, body.atIndex());
            return ResponseEntity.status(HttpStatus.CREATED).body(toResponse(created));
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, ex.getMessage());
        } finally {
            turnMetrics.complete("branch", id, timings);
            TurnTimings.clear();
        }
    }

    /**
     * Serves one stored message image as raw bytes. History returns these URLs
     * (not the pixels) so opening a chat does not transfer every image inline;
     * the owner check on the session is the authorisation.
     */
    @GetMapping("/{id}/images/{imageId}")
    public ResponseEntity<byte[]> image(
            @AuthenticationPrincipal String username,
            @PathVariable String id,
            @PathVariable String imageId) {
        requireSession(username, id);
        String dataUri = sessionStore.findImageContent(id, imageId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "image not found"));
        return dataUriResponse(dataUri);
    }

    private static ResponseEntity<byte[]> dataUriResponse(String dataUri) {
        int semi = dataUri.indexOf(';');
        int comma = dataUri.indexOf(',');
        if (!dataUri.startsWith("data:") || semi < 0 || comma < 0 || comma < semi) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "image not found");
        }
        byte[] bytes = java.util.Base64.getDecoder().decode(dataUri.substring(comma + 1));
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType(dataUri.substring("data:".length(), semi)))
                .body(bytes);
    }

    @GetMapping("/{id}/messages")
    public List<HistoryMessage> history(@AuthenticationPrincipal String username, @PathVariable String id) {
        TurnTimings timings = TurnTimings.begin();
        try {
            return chatService.history(requireSession(username, id));
        } finally {
            turnMetrics.complete("history", id, timings);
            TurnTimings.clear();
        }
    }

    /**
     * The unfiltered message log for JSON export/debugging: system prompts,
     * memory-compression summaries, and tool traffic included. ADMIN-only
     * (see the security rules in {@code AppConfig}); {@link #history} stays
     * the clean transcript the chat window renders.
     */
    @GetMapping("/{id}/messages/raw")
    public List<RawMessage> rawHistory(@AuthenticationPrincipal String username, @PathVariable String id) {
        TurnTimings timings = TurnTimings.begin();
        try {
            return chatService.rawHistory(requireSession(username, id));
        } finally {
            turnMetrics.complete("raw-history", id, timings);
            TurnTimings.clear();
        }
    }

    /**
     * Estimated token breakdown of the session's context by content kind
     * (prompts / history / tool calls / skill / MCP definitions) plus the total.
     * The chat window's context panel reads this to show what fills the payload.
     */
    @GetMapping("/{id}/context-stats")
    public ContextStatsResponse contextStats(@AuthenticationPrincipal String username, @PathVariable String id) {
        TurnTimings timings = TurnTimings.begin();
        try {
            return chatService.contextStats(requireSession(username, id));
        } finally {
            turnMetrics.complete("context-stats", id, timings);
            TurnTimings.clear();
        }
    }

    @PostMapping("/{id}/messages")
    public MessageResponse send(
            @AuthenticationPrincipal String username,
            @PathVariable String id,
            @RequestBody MessageBody body) {
        validate(body);
        TurnTimings timings = TurnTimings.begin();
        try {
            Session session = requireSession(username, id);
            String reply = chatService.chat(session, body.content(), body.images(), body.providerId(), body.model());
            return new MessageResponse(reply, timings.tokenUsage());
        } finally {
            turnMetrics.completeChat("send", username, id, timings);
            TurnTimings.clear();
        }
    }

    @PostMapping(value = "/{id}/messages/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter stream(
            @AuthenticationPrincipal String username,
            @PathVariable String id,
            @RequestBody MessageBody body) {
        validate(body);
        // Bound before the worker thread is created so it inherits this collector;
        // the load segment records on the request thread, the rest inside the worker.
        TurnTimings timings = TurnTimings.begin();
        Session session;
        try {
            session = requireSession(username, id);
        } catch (RuntimeException ex) {
            TurnTimings.clear();
            throw ex;
        }
        SseEmitter emitter = new SseEmitter(SSE_TIMEOUT_MS);
        // Virtual thread: the worker spends the turn blocked on upstream I/O. It
        // inherits the InheritableThreadLocal collector like a platform thread would.
        Thread.ofVirtual().name("chat-sse-" + id).start(() -> {
            try {
                String reply = chatService.chatStream(session, body.content(), body.images(),
                        body.providerId(), body.model(), delta -> {
                    try {
                        emitter.send(SseEmitter.event().name("delta").data(new SseDelta(delta)));
                    } catch (Exception ex) {
                        throw new IllegalStateException("SSE send failed", ex);
                    }
                }, tool -> {
                    try {
                        emitter.send(SseEmitter.event().name("tool").data(toSseTool(tool)));
                    } catch (Exception ex) {
                        throw new IllegalStateException("SSE send failed", ex);
                    }
                }, agent -> {
                    // Sub-agent sends come from Reactor threads; a failure here makes
                    // the delegation cancel itself (the client is gone).
                    try {
                        emitter.send(SseEmitter.event().name("agent").data(toSseAgent(agent)));
                    } catch (Exception ex) {
                        throw new IllegalStateException("SSE send failed", ex);
                    }
                }, new SsePermissionChannel(emitter));
                emitter.send(SseEmitter.event().name("done").data(new SseDone(reply, timings.tokenUsage())));
                emitter.complete();
            } catch (dev.kualu.llm.moderation.ModerationBlockedException ex) {
                // Content moderation refused the turn: a structured event for the
                // UI, then close with the standard wording (never the rule or term).
                log.info("moderation blocked a stream for session={}: direction={} category={}",
                        id, ex.direction(), ex.hit().category());
                try {
                    emitter.send(SseEmitter.event().name("moderation").data(new SseModeration(
                            "blocked", ex.hit().category().name(), ex.direction().name())));
                    if (ex.direction() == dev.kualu.llm.moderation.Direction.OUTPUT) {
                        emitter.send(SseEmitter.event().name("done")
                                .data(new SseDone(dev.kualu.llm.moderation.ModerationMessages.OUTPUT_REFUSAL,
                                        timings.tokenUsage())));
                    } else {
                        emitter.send(SseEmitter.event().name("error")
                                .data(new SseError(dev.kualu.llm.moderation.ModerationMessages.BLOCK_MESSAGE)));
                    }
                    emitter.complete();
                } catch (Exception ignored) {
                    emitter.completeWithError(ex);
                }
            } catch (Exception ex) {
                String message = ex instanceof LlmNotConfiguredException
                        ? ex.getMessage()
                        : (ex instanceof dev.kualu.web.chat.UpstreamLlmException
                                ? ex.getMessage()
                                : "stream failed");
                // The event below reaches only the caller; the server log is the
                // place an operator sees why turns keep failing.
                if (ex instanceof dev.kualu.web.chat.UpstreamLlmException || ex instanceof LlmNotConfiguredException) {
                    log.warn("chat stream failed for session={}: {}", id, message);
                } else {
                    log.warn("chat stream failed for session={}", id, ex);
                }
                try {
                    emitter.send(SseEmitter.event().name("error").data(new SseError(message)));
                    emitter.complete();
                } catch (Exception ignored) {
                    emitter.completeWithError(ex);
                }
            } finally {
                turnMetrics.completeChat("stream", username, id, timings);
                TurnTimings.clear();
            }
        });
        // The worker inherited its own binding at construction; clearing here only
        // releases the servlet thread's slot.
        TurnTimings.clear();
        return emitter;
    }

    /** Puts permission prompts on the turn's own stream; the answer comes in as a separate request. */
    private record SsePermissionChannel(SseEmitter emitter) implements PermissionChannel {

        @Override
        public void prompt(PermissionPrompt prompt) {
            send(SseEmitter.event().name("permission").data(new SsePermission(
                    prompt.requestId(),
                    prompt.calls().stream()
                            .map(call -> new SsePermissionCall(call.callId(), call.name(), call.server(),
                                    call.tool(), call.arguments(), call.alwaysOffered()))
                            .toList(),
                    prompt.timeout().toSeconds())));
        }

        /** A comment line: clients ignore it, and writing it fails once the client is gone. */
        @Override
        public void keepAlive() {
            send(SseEmitter.event().comment("waiting for permission"));
        }

        private void send(SseEmitter.SseEventBuilder event) {
            try {
                emitter.send(event);
            } catch (Exception ex) {
                throw new IllegalStateException("SSE send failed", ex);
            }
        }
    }

    private Session requireSession(String username, String id) {
        return sessionStore.find(username, id).orElseThrow(SessionNotFoundException::new);
    }

    /** One loop {@link ToolEvent} as a display-bounded SSE payload. */
    private static SseTool toSseTool(ToolEvent event) {
        return new SseTool(
                event.callId(),
                event.name(),
                event.phase() == ToolEvent.Phase.START ? "start" : "end",
                clip(event.argumentsJson()),
                clip(event.result()),
                event.phase() == ToolEvent.Phase.END ? event.error() : null,
                event.agentId(),
                event.runId());
    }

    /** One sub-agent delegation start/end as an SSE payload. */
    private static SseAgent toSseAgent(dev.kualu.llm.AgentEvent event) {
        return new SseAgent(
                event.runId(),
                event.agentId(),
                event.phase() == dev.kualu.llm.AgentEvent.Phase.START ? "start" : "end",
                clip(event.task()),
                clip(event.resultPreview()),
                clip(event.error()));
    }

    private static String clip(String text) {
        if (text == null || text.length() <= MAX_TOOL_EVENT_CHARS) {
            return text;
        }
        return text.substring(0, MAX_TOOL_EVENT_CHARS) + "…（已截断）";
    }

    private static SessionResponse toResponse(Session session) {
        return new SessionResponse(
                session.id(),
                session.owner(),
                session.title(),
                session.createdAt().toString(),
                session.messageCount());
    }

    /**
     * A turn is text and/or images: image-only messages are legal (recognition
     * without a question), blank-and-imageless ones are not.
     */
    private static void validate(MessageBody body) {
        if (body.content().isBlank() && body.images().isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "content and images must not both be empty");
        }
        if (body.content().length() > MAX_CONTENT_CHARS) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "输入过长（" + body.content().length() + " 字符），请分段发送（单次上限 "
                            + MAX_CONTENT_CHARS + " 字符）");
        }
        if (body.images().isEmpty()) {
            return;
        }
        if (body.images().size() > MAX_IMAGES) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST, "at most " + MAX_IMAGES + " images per message");
        }
        for (String image : body.images()) {
            if (image == null || image.isBlank()) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "image entries must not be blank");
            }
            if (image.length() > MAX_IMAGE_CHARS) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "image exceeds the size limit");
            }
            if (!isSupportedImageUrl(image)) {
                throw new ResponseStatusException(
                        HttpStatus.BAD_REQUEST, "images must be data:image/ or http(s) image URLs");
            }
        }
    }

    private static boolean isSupportedImageUrl(String image) {
        return image.startsWith("data:image/")
                || image.startsWith("http://")
                || image.startsWith("https://");
    }

    /**
     * @param content    user text; {@code null} is normalized to blank (image-only turns)
     * @param images     image URLs or {@code data:image/...} URIs for vision models;
     *                   {@code null} is normalized to an empty list
     * @param providerId the provider the chat window picked (optional); {@code null} or an
     *                   unknown pair falls back to the saved choice and then the default
     * @param model      the model the chat window picked (optional), see {@code providerId}
     */
    public record MessageBody(String content, List<String> images, String providerId, String model) {

        public MessageBody {
            content = content == null ? "" : content;
            images = images == null ? List.of() : List.copyOf(images);
        }
    }
}
