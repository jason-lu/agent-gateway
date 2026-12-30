package dev.kualu.agentscope;

import dev.kualu.llm.TokenUsage;
import dev.kualu.llm.context.ContextTriage;
import dev.kualu.llm.context.ShadowTriage;
import dev.kualu.llm.metrics.TurnTimings;
import io.agentscope.core.message.Msg;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import reactor.core.publisher.Flux;

import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Adds each model round's usage to the orchestrator turn's {@link TurnTimings} under
 * the sub-agent's id, so {@code done.tokenUsage} includes sub-agent tokens and the
 * usage store can attribute them (spec S2.11).
 * Sub-agent rounds run on Reactor threads, which can't see the turn's thread-local,
 * so the collector is captured up front. The last usage seen in a round wins, as in
 * {@link AgentScopeChatClient}.
 */
final class UsageRecordingModel implements Model {

    private final Model delegate;
    private final TurnTimings collector;

    private final String agentId;

    private final String runId;

    UsageRecordingModel(Model delegate, TurnTimings collector, String agentId, String runId) {
        this.runId = runId;
        this.delegate = Objects.requireNonNull(delegate, "delegate");
        this.collector = collector;
        this.agentId = Objects.requireNonNull(agentId, "agentId");
    }

    @Override
    public Flux<ChatResponse> stream(List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
        return Flux.defer(() -> observeStream(messages, tools, options));
    }

    private Flux<ChatResponse> observeStream(List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
        var observation = "coder".equals(agentId)
                ? ShadowTriage.observe(ContextTriage.Role.CODER, collector, runId, delegate::getModelName,
                        () -> AgentScopeTriage.project(messages, 0, tools)) : null;
        if (collector == null) return delegate.stream(messages, tools, options);
        AtomicReference<TokenUsage> last = new AtomicReference<>();
        return delegate.stream(messages, tools, options)
                .doOnNext(response -> {
                    if (response.getUsage() != null) {
                        last.set(AgentScopeChatClient.toUsage(response.getUsage()));
                        if (observation != null) observation.reported(last.get());
                    }
                })
                .doFinally(signal -> {
                    TokenUsage usage = last.getAndSet(null);
                    if (usage != null) {
                        collector.addAgentTokenUsage(agentId, usage);
                    }
                });
    }

    @Override
    public String getModelName() {
        return delegate.getModelName();
    }

    @Override
    public boolean supportsNativeStructuredOutput() {
        return delegate.supportsNativeStructuredOutput();
    }

    @Override
    public boolean supportsNativeStructuredOutputWithTools() {
        return delegate.supportsNativeStructuredOutputWithTools();
    }

    @Override
    public boolean supportsToolChoiceSpecific() {
        return delegate.supportsToolChoiceSpecific();
    }

    @Override
    public int getContextWindowSize() {
        return delegate.getContextWindowSize();
    }
}
