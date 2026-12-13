package dev.kualu.agentscope;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentscope.core.model.transport.HttpRequest;
import io.agentscope.core.model.transport.HttpResponse;
import io.agentscope.core.model.transport.HttpTransport;
import io.agentscope.core.model.transport.HttpTransportException;
import reactor.core.publisher.Flux;

import java.util.Objects;

/**
 * Moves a {@code usage} block reported inside a streamed choice (Kimi and similar
 * OpenAI-compatible backends) to the chunk's top level, where AgentScope 2.0.x reads it.
 * AgentScope's choice DTO has no {@code usage} field, so without this the round's usage
 * is silently dropped (the in-house client handled it since commit 9f1fc98).
 *
 * <p>Chunks without a choice-level usage, or that already carry a top-level one, pass
 * through untouched. Remove once AgentScope reads choice-level usage itself.
 */
final class ChoiceUsageHoistingTransport implements HttpTransport {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String DATA_PREFIX = "data:";

    private final HttpTransport delegate;

    ChoiceUsageHoistingTransport(HttpTransport delegate) {
        this.delegate = Objects.requireNonNull(delegate, "delegate");
    }

    @Override
    public HttpResponse execute(HttpRequest request) throws HttpTransportException {
        return delegate.execute(request);
    }

    @Override
    public Flux<String> stream(HttpRequest request) {
        return delegate.stream(request).map(ChoiceUsageHoistingTransport::hoist);
    }

    @Override
    public void close() {
        delegate.close();
    }

    static String hoist(String item) {
        if (item == null || !item.contains("\"usage\"")) {
            return item;
        }
        boolean prefixed = item.startsWith(DATA_PREFIX);
        String payload = prefixed ? item.substring(DATA_PREFIX.length()).trim() : item.trim();
        try {
            JsonNode root = JSON.readTree(payload);
            if (!(root instanceof ObjectNode chunk) || hasUsage(chunk)
                    || !(chunk.get("choices") instanceof ArrayNode choices)) {
                return item;
            }
            for (JsonNode choice : choices) {
                JsonNode usage = choice.get("usage");
                if (usage != null && usage.isObject()) {
                    chunk.set("usage", usage);
                    String rewritten = JSON.writeValueAsString(chunk);
                    return prefixed ? DATA_PREFIX + " " + rewritten : rewritten;
                }
            }
            return item;
        } catch (Exception e) {
            return item; // not JSON (e.g. [DONE]) or malformed: let AgentScope decide
        }
    }

    private static boolean hasUsage(ObjectNode chunk) {
        JsonNode usage = chunk.get("usage");
        return usage != null && usage.isObject();
    }
}
