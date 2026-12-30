package dev.kualu.agentscope;

import dev.kualu.llm.AssistantTurn;
import dev.kualu.llm.LlmException;
import dev.kualu.llm.context.ContextTriage;
import dev.kualu.llm.context.ShadowTriage;
import dev.kualu.llm.TokenUsage;
import io.agentscope.core.agent.accumulator.ToolCallsAccumulator;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ThinkingBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import reactor.core.publisher.Flux;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

/**
 * The model as one turn's agent sees it. Each call sends the turn's fixed prefix in front of
 * the agent's own messages, forwards text as it arrives and records the finished round.
 *
 * <p>{@code onDelta} runs inside the stream, so when it throws, the round fails before any of
 * its tools can run.
 */
final class TurnModel implements Model {

    private final Model delegate;
    private final List<Msg> prefix;
    private final List<ToolSchema> schemas;
    private final TurnRecorder recorder;

    /** @param schemas the turn's tools in order; the agent's toolkit doesn't keep one */
    TurnModel(Model delegate, List<Msg> prefix, List<ToolSchema> schemas, TurnRecorder recorder) {
        this.delegate = delegate;
        this.prefix = prefix;
        this.schemas = schemas;
        this.recorder = recorder;
    }

    @Override
    public Flux<ChatResponse> stream(List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
        return Flux.defer(() -> {
            recorder.startRound(callId -> resultOf(messages, callId));
            // The wrap-up call at the round limit offers no tools.
            boolean withTools = tools != null && !tools.isEmpty();
            Round round = new Round(withTools);
            List<Msg> payload = request(messages);
            var observation = ShadowTriage.observe(ContextTriage.Role.MAIN, recorder.timings(), null,
                    delegate::getModelName,
                    () -> AgentScopeTriage.project(payload, prefix.size(), withTools ? schemas : null));
            return delegate.stream(payload, withTools ? schemas : null, options)
                    .map(round::accept)
                    .doOnNext(ignored -> {
                        if (observation != null) observation.reported(round.usage);
                    })
                    .concatWith(Flux.defer(round::finish));
        }).onErrorMap(ex -> {
            LlmException failure = AgentScopeChatClient.translate(ex);
            recorder.fail(failure);
            return failure;
        });
    }

    @Override
    public String getModelName() {
        return delegate.getModelName();
    }

    private List<Msg> request(List<Msg> messages) {
        List<Msg> request = new ArrayList<>(prefix);
        for (Msg message : messages) {
            // Dropped, as ToolLoop never sent them: the agent's name (it would reach the wire as
            // "name") and thinking text, which some providers reject in a request.
            List<ContentBlock> content = message.getContent().stream()
                    .filter(block -> !(block instanceof ThinkingBlock))
                    .toList();
            if (message.getRole() == MsgRole.ASSISTANT && isBlank(content)) {
                continue;
            }
            request.add(Msg.builder().role(message.getRole()).content(content).build());
        }
        return request;
    }

    private static boolean isBlank(List<ContentBlock> content) {
        return content.stream().allMatch(block -> block instanceof TextBlock text
                && (text.getText() == null || text.getText().isBlank()));
    }

    private static String resultOf(List<Msg> messages, String callId) {
        for (Msg message : messages) {
            for (ToolResultBlock result : message.getContentBlocks(ToolResultBlock.class)) {
                if (callId.equals(result.getId())) {
                    return result.getOutput().stream()
                            .filter(TextBlock.class::isInstance)
                            .map(block -> ((TextBlock) block).getText())
                            .collect(Collectors.joining("\n"));
                }
            }
        }
        return null;
    }

    /** One model call. Tool calls are held back until the stream ends, then checked and passed on whole. */
    private final class Round {
        private final boolean withTools;
        private final long started = System.nanoTime();
        private final StringBuilder text = new StringBuilder();
        private final ToolCallsAccumulator calls = new ToolCallsAccumulator();
        private TokenUsage usage;

        Round(boolean withTools) {
            this.withTools = withTools;
        }

        ChatResponse accept(ChatResponse response) {
            if (response.getUsage() != null) {
                usage = AgentScopeChatClient.toUsage(response.getUsage());
            }
            if (response.getContent() == null) {
                return response;
            }
            List<ContentBlock> passed = new ArrayList<>();
            for (ContentBlock block : response.getContent()) {
                if (block instanceof ToolUseBlock use) {
                    // Without tools on offer a call is a hallucination and is ignored.
                    if (withTools) {
                        calls.add(use);
                    }
                    continue;
                }
                if (block instanceof TextBlock t && t.getText() != null && !t.getText().isEmpty()) {
                    text.append(t.getText());
                    recorder.delta(t.getText());
                }
                passed.add(block);
            }
            return passed.size() == response.getContent().size() ? response : ChatResponse.builder()
                    .id(response.getId())
                    .content(passed)
                    .usage(response.getUsage())
                    .metadata(response.getMetadata())
                    .finishReason(response.getFinishReason())
                    .build();
        }

        Flux<ChatResponse> finish() {
            List<ContentBlock> uses = new ArrayList<>();
            for (ToolUseBlock use : AgentScopeChatClient.finishedCalls(calls)) {
                uses.add(new ToolUseBlock(recorder.uniqueCallId(use.getId()), use.getName(), use.getInput(),
                        use.getContent(), use.getMetadata()));
            }
            recorder.finishRound(
                    new AssistantTurn(text.toString(), uses.stream()
                            .map(use -> AgentScopeChatClient.toToolCall((ToolUseBlock) use)).toList(), usage),
                    (System.nanoTime() - started) / 1_000_000);
            return uses.isEmpty() ? Flux.empty() : Flux.just(ChatResponse.builder().content(uses).build());
        }
    }
}
