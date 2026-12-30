package dev.kualu.agentscope;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.kualu.llm.AssistantTurn;
import dev.kualu.llm.ChatMessage;
import dev.kualu.llm.LlmException;
import dev.kualu.llm.TokenUsage;
import dev.kualu.llm.ToolCall;
import dev.kualu.llm.ToolSpec;
import dev.kualu.llm.client.ChatModelClient;
import dev.kualu.llm.client.ImageSource;
import dev.kualu.llm.client.LlmConfig;
import dev.kualu.llm.client.LlmErrorMessages;
import io.agentscope.core.agent.accumulator.ToolCallsAccumulator;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.ImageBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.message.URLSource;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.ChatUsage;
import io.agentscope.core.model.ExecutionConfig;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.model.transport.HttpTransport;
import io.agentscope.core.model.transport.HttpTransportConfig;
import io.agentscope.core.model.transport.JdkHttpTransport;
import io.agentscope.extensions.model.openai.OpenAIChatModel;
import io.agentscope.extensions.model.openai.exception.OpenAIException;
import reactor.core.publisher.Flux;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import java.util.stream.Stream;

/**
 * {@link ChatModelClient} backed by AgentScope's OpenAI-compatible chat model.
 *
 * <p>The model backend underneath {@link dev.kualu.llm.tools.ToolLoop}, the
 * summariser and the moderator, with the user-facing error texts of
 * {@link LlmErrorMessages}. AgentScope owns the wire protocol (request
 * formatting, SSE parsing, provider quirks); this class only maps types and keeps
 * our behavioural contract:
 * <ul>
 *   <li>URL = normalised API root + {@code /chat/completions} (AgentScope's default
 *       would insert {@code /v1} for roots without a version segment);</li>
 *   <li>no automatic retries (the bare model applies none; retry policy stays ours);</li>
 *   <li>stall → {@link LlmErrorMessages#STALL_MESSAGE}, HTTP errors →
 *       {@link LlmErrorMessages#forHttp};</li>
 *   <li>blocking API: the caller's thread waits for the stream, deltas are forwarded
 *       as they arrive, and an interrupted or failed caller cancels the upstream call.</li>
 * </ul>
 */
public final class AgentScopeChatClient implements ChatModelClient {

    private static final String COMPLETIONS_PATH = "/chat/completions";
    /** Idle timeout used when the config disables the watchdog ({@code <= 0}). */
    private static final Duration NO_IDLE_LIMIT = Duration.ofDays(1);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final TypeReference<Map<String, Object>> MAP = new TypeReference<>() {
    };
    /**
     * AgentScope 2.0.x invents an id from {@code currentTimeMillis()} when the upstream omits
     * one: {@code "streaming_<ms>"} in the stream parser, {@code "tool_call_<ms>"} in the
     * non-stream parser and accumulator. Two such calls in one millisecond collide, so we
     * treat them as missing.
     */
    private static final java.util.regex.Pattern SYNTHETIC_ID =
            java.util.regex.Pattern.compile("(?:streaming|tool_call)_\\d{13}");

    private final LlmConfig config;
    private final Model model;
    private final ImageSource imageSource;

    /** One-off client with its own transport (tests, scripts). Long-lived apps: {@link ChatModelClientFactory}. */
    public AgentScopeChatClient(LlmConfig config) {
        this(config, ImageSource.passThrough());
    }

    /** One-off client with its own transport (tests, scripts). Long-lived apps: {@link ChatModelClientFactory}. */
    public AgentScopeChatClient(LlmConfig config, ImageSource imageSource) {
        this(config, imageSource, transport(config.idleTimeout()));
    }

    /**
     * Client over a shared transport. Cheap to build per turn; the transport (HTTP client,
     * idle and first-chunk timeouts) is the expensive part and is owned by the caller.
     */
    public AgentScopeChatClient(LlmConfig config, ImageSource imageSource, HttpTransport transport) {
        this.config = Objects.requireNonNull(config, "config");
        this.imageSource = Objects.requireNonNull(imageSource, "imageSource");
        this.model = OpenAIChatModel.builder()
                .apiKey(config.apiKey())
                .baseUrl(apiRoot(config.baseUrl()))
                .endpointPath(COMPLETIONS_PATH)
                .modelName(config.model())
                .stream(true)
                .httpTransport(Objects.requireNonNull(transport, "transport"))
                .build();
    }

    @Override
    public LlmConfig config() {
        return config;
    }

    @Override
    public String modelName() { return model.getModelName(); }

    /** The underlying AgentScope model, for agents built on it (sub-agent delegation). */
    Model model() {
        return model;
    }

    /**
     * A transport with our stall semantics: {@code idleTimeout} bounds both the wait for the
     * first chunk and the gap between chunks ({@code <= 0} disables), and choice-level usage
     * is hoisted so AgentScope can read it. Close it when the owning app shuts down.
     */
    public static HttpTransport transport(Duration idleTimeout) {
        Duration idle = idleTimeout.isZero() || idleTimeout.isNegative() ? NO_IDLE_LIMIT : idleTimeout;
        // Silence counts from the start of the stream (as in the removed in-house client), so the
        // time-to-first-chunk budget is the idle timeout too (AgentScope default: 5 min).
        HttpTransportConfig config = HttpTransportConfig.builder()
                .streamIdleTimeout(idle)
                .responseTimeout(idle)
                .build();
        return new ChoiceUsageHoistingTransport(new JdkHttpTransport(java.net.http.HttpClient.newBuilder()
                .connectTimeout(config.getConnectTimeout())
                .build(), config));
    }

    /**
     * Retry and total-duration policy stay ours: AgentScope's model defaults (3 attempts,
     * 5-minute cap per call) would change today's behaviour and cut long answers off.
     * Stalls are still bounded by the transport's idle timeout.
     */
    static final ExecutionConfig NO_RETRY_NO_CAP = ExecutionConfig.builder()
            .maxAttempts(1)
            .timeout(NO_IDLE_LIMIT)
            .build();

    @Override
    public AssistantTurn complete(List<ChatMessage> messages, List<ToolSpec> tools, Integer maxTokens) {
        GenerateOptions.Builder options = GenerateOptions.builder().stream(false).executionConfig(NO_RETRY_NO_CAP);
        if (maxTokens != null) {
            options.maxTokens(maxTokens);
        }
        return run(messages, tools, options.build(), null);
    }

    @Override
    public AssistantTurn completeStream(List<ChatMessage> messages, List<ToolSpec> tools, Consumer<String> onDelta) {
        Objects.requireNonNull(onDelta, "onDelta");
        return run(messages, tools,
                GenerateOptions.builder().stream(true).executionConfig(NO_RETRY_NO_CAP).build(), onDelta);
    }

    private AssistantTurn run(List<ChatMessage> messages, List<ToolSpec> tools, GenerateOptions options,
            Consumer<String> onDelta) {
        List<Msg> msgs = toMsgs(messages);
        List<ToolSchema> schemas = toSchemas(tools);

        StringBuilder text = new StringBuilder();
        ToolCallsAccumulator calls = new ToolCallsAccumulator();
        TokenUsage[] usage = new TokenUsage[1];
        RuntimeException[] consumerFailure = new RuntimeException[1];

        Flux<ChatResponse> responses = model.stream(msgs, schemas.isEmpty() ? null : schemas, options);
        // A blocking Stream keeps delivery on this thread, so onDelta never runs after we
        // return; closing it (normally or because onDelta/the caller failed) cancels the
        // subscription, which aborts the upstream HTTP request.
        try (Stream<ChatResponse> chunks = responses.toStream(1)) {
            chunks.forEach(response -> {
                if (response.getUsage() != null) {
                    usage[0] = toUsage(response.getUsage());
                }
                if (response.getContent() == null) {
                    return;
                }
                for (ContentBlock block : response.getContent()) {
                    if (block instanceof TextBlock t && t.getText() != null && !t.getText().isEmpty()) {
                        text.append(t.getText());
                        if (onDelta != null) {
                            try {
                                onDelta.accept(t.getText());
                            } catch (RuntimeException e) {
                                consumerFailure[0] = e;
                                throw e;
                            }
                        }
                    } else if (block instanceof ToolUseBlock use) {
                        calls.add(use);
                    }
                }
            });
        } catch (RuntimeException ex) {
            // The caller's own failure (e.g. the SSE client went away) is not an LLM error.
            throw consumerFailure[0] != null ? consumerFailure[0] : translate(ex);
        }

        List<ToolCall> toolCalls = finishedCalls(calls).stream().map(AgentScopeChatClient::toToolCall).toList();
        if (onDelta == null && text.isEmpty() && toolCalls.isEmpty()) {
            throw new LlmException("LLM response had no content");
        }
        return new AssistantTurn(text.toString(), toolCalls, usage[0]);
    }

    // ---- outbound mapping ------------------------------------------------------------

    List<Msg> toMsgs(List<ChatMessage> messages) {
        if (messages == null || messages.isEmpty()) {
            throw new LlmException("messages must not be empty");
        }
        Map<String, String> toolNames = new HashMap<>();
        List<Msg> out = new ArrayList<>(messages.size());
        for (ChatMessage message : messages) {
            Objects.requireNonNull(message, "message");
            boolean carriesTools = message.toolCalls() != null || "tool".equals(message.role());
            boolean carriesImages = message.images() != null && !message.images().isEmpty();
            if (message.content().isBlank() && !carriesTools && !carriesImages) {
                if ("assistant".equals(message.role())) {
                    // An empty model answer stored by an older version. It says nothing, and
                    // refusing it would fail every later message of that chat.
                    continue;
                }
                throw new LlmException("message content must not be blank");
            }
            out.add(switch (message.role()) {
                case "system" -> textMsg(MsgRole.SYSTEM, message.content());
                case "user" -> userMsg(message);
                case "assistant" -> assistantMsg(message, toolNames);
                case "tool" -> toolMsg(message, toolNames);
                default -> throw new LlmException("unsupported message role: " + message.role());
            });
        }
        return out;
    }

    private static Msg textMsg(MsgRole role, String text) {
        return Msg.builder().role(role).content(TextBlock.builder().text(text).build()).build();
    }

    private Msg userMsg(ChatMessage message) {
        if (message.images() == null || message.images().isEmpty()) {
            return textMsg(MsgRole.USER, message.content());
        }
        List<ContentBlock> blocks = new ArrayList<>();
        if (!message.content().isBlank()) {
            blocks.add(TextBlock.builder().text(message.content()).build());
        }
        for (String url : message.images()) {
            blocks.add(ImageBlock.builder().source(new URLSource(imageSource.materialize(url))).build());
        }
        return Msg.builder().role(MsgRole.USER).content(blocks).build();
    }

    private static Msg assistantMsg(ChatMessage message, Map<String, String> toolNames) {
        List<ContentBlock> blocks = new ArrayList<>();
        if (!message.content().isEmpty()) {
            blocks.add(TextBlock.builder().text(message.content()).build());
        }
        if (message.toolCalls() != null) {
            for (ToolCall call : message.toolCalls()) {
                toolNames.put(call.id(), call.name());
                // Raw arguments as content: AgentScope sends valid JSON content verbatim.
                blocks.add(new ToolUseBlock(call.id(), call.name(), Map.of(), call.arguments(), null));
            }
        }
        return Msg.builder().role(MsgRole.ASSISTANT).content(blocks).build();
    }

    private static Msg toolMsg(ChatMessage message, Map<String, String> toolNames) {
        String id = message.toolCallId();
        String name = id == null ? null : toolNames.get(id);
        ToolResultBlock result = ToolResultBlock.of(id, name, TextBlock.builder().text(message.content()).build());
        return Msg.builder().role(MsgRole.TOOL).content(result).build();
    }

    static List<ToolSchema> toSchemas(List<ToolSpec> tools) {
        if (tools == null || tools.isEmpty()) {
            return List.of();
        }
        List<ToolSchema> schemas = new ArrayList<>(tools.size());
        for (ToolSpec tool : tools) {
            schemas.add(ToolSchema.builder()
                    .name(tool.name())
                    .description(tool.description())
                    .parameters(parseObject(tool.parametersJson(), "tool '" + tool.name() + "' parameters"))
                    .build());
        }
        return schemas;
    }

    // ---- inbound mapping -------------------------------------------------------------

    /** The calls of a finished stream. One without an id or a name is an upstream error. */
    static List<ToolUseBlock> finishedCalls(ToolCallsAccumulator calls) {
        List<ToolUseBlock> finished = calls.buildAllToolCalls();
        for (ToolUseBlock use : finished) {
            if (use.getId() == null || use.getId().isBlank() || SYNTHETIC_ID.matcher(use.getId()).matches()) {
                throw new LlmException("LLM stream returned a tool call without an id or name");
            }
            if (use.getName() == null || use.getName().isBlank()) {
                throw new LlmException("LLM stream returned a tool call without a name");
            }
        }
        return finished;
    }

    static ToolCall toToolCall(ToolUseBlock use) {
        return new ToolCall(use.getId(), use.getName(), argumentsOf(use));
    }

    private static String argumentsOf(ToolUseBlock use) {
        if (use.getContent() != null && !use.getContent().isBlank()) {
            return use.getContent();
        }
        try {
            return JSON.writeValueAsString(use.getInput() == null ? Map.of() : use.getInput());
        } catch (Exception e) {
            return "{}";
        }
    }

    static TokenUsage toUsage(ChatUsage usage) {
        return new TokenUsage(
                usage.getInputTokens(),
                usage.getOutputTokens(),
                usage.getTotalTokens(),
                usage.getReasoningTokens(),
                usage.getCachedTokens());
    }

    /** Maps AgentScope/transport failures onto our {@link LlmException} vocabulary. */
    static LlmException translate(Throwable ex) {
        if (ex instanceof LlmException llm) {
            return llm;
        }
        for (Throwable t = ex; t != null; t = t.getCause()) {
            if (t instanceof TimeoutException) {
                return new LlmException(LlmErrorMessages.STALL_MESSAGE, ex);
            }
            if (t instanceof OpenAIException http && http.getStatusCode() != null) {
                String body = http.getResponseBody() == null ? "" : http.getResponseBody();
                return new LlmException(LlmErrorMessages.forHttp(http.getStatusCode(), body),
                        http.getStatusCode(), body);
            }
        }
        String reason = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
        return new LlmException("LLM request failed: " + reason, ex);
    }

    private static Map<String, Object> parseObject(String json, String what) {
        try {
            Map<String, Object> map = JSON.readValue(json, MAP);
            return map == null ? Map.of() : map;
        } catch (Exception e) {
            throw new LlmException(what + " is not a JSON object", e);
        }
    }

    /** Strips trailing slashes and a trailing completions path (same rule as {@code ModelCatalog}). */
    static String apiRoot(String baseUrl) {
        String base = baseUrl.trim();
        while (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        if (base.endsWith(COMPLETIONS_PATH)) {
            base = base.substring(0, base.length() - COMPLETIONS_PATH.length());
        }
        return base;
    }
}
