package dev.kualu.llm.memory;

import dev.kualu.llm.ChatMessage;
import dev.kualu.llm.ToolCall;
import dev.kualu.llm.ToolSpec;

import java.util.Collection;
import java.util.List;

/**
 * Token-estimate breakdown of one request payload by content kind: standing
 * prompts, the conversation (user/assistant turns and the folded
 * {@code 【历史对话摘要】}), tool-call traffic, and the tool definitions split into
 * built-in ("skill") and MCP.
 *
 * <p>The five buckets partition the payload. System messages count as prompts
 * except the fold summary — it stands in for older turns, so it counts as
 * history. Tool results and {@code tool_calls} arguments count as tool traffic
 * whatever their source. Tool definitions count as MCP when their wire name
 * starts with {@code mcp_} (the convention {@code McpToolAdapter} builds) and as
 * skill otherwise, so exec / web_search / memory tools land in skill.
 *
 * <p>Estimates reuse {@link MemoryCompressor}'s rough text gauge (CJK-aware,
 * not a tokenizer), so the numbers track payload pressure rather than exact
 * upstream accounting. Images count a flat {@link #IMAGE_TOKENS} each — a
 * vision model's real cost varies with size and detail.
 */
public record ContextBreakdown(int promptTokens, int historyTokens, int toolCallTokens,
                               int skillTokens, int mcpTokens) {

    /** Flat per-image estimate; actual vision tokens vary with size and model. */
    static final int IMAGE_TOKENS = 512;

    /** Wire-name prefix of every MCP tool ({@code mcp_<server>_<tool>}). */
    static final String MCP_PREFIX = "mcp_";

    /** The five buckets summed — the estimated size of the whole payload. */
    public int totalTokens() {
        return promptTokens + historyTokens + toolCallTokens + skillTokens + mcpTokens;
    }

    /**
     * Classifies one payload into the five buckets.
     *
     * @param context      the bounded context view ({@link ConversationMemory#context()}):
     *                     leading system prompt, folded summary, and the verbatim tail
     * @param extraPrompts request-only system messages leading the payload (tool policy,
     *                     memory preamble) — counted as prompts
     * @param tools        the tool definitions offered to the model, built-in and MCP alike
     */
    public static ContextBreakdown of(List<ChatMessage> context, List<ChatMessage> extraPrompts,
                                      Collection<ToolSpec> tools) {
        int prompt = 0;
        int history = 0;
        int toolCalls = 0;
        for (ChatMessage extra : extraPrompts) {
            prompt += MemoryCompressor.estimateTokens(extra.content());
        }
        for (ChatMessage message : context) {
            switch (message.role()) {
                case "system" -> {
                    if (message.content().startsWith(MemoryCompressor.SUMMARY_PREFIX)) {
                        history += MemoryCompressor.estimateTokens(message.content());
                    } else {
                        prompt += MemoryCompressor.estimateTokens(message.content());
                    }
                }
                case "tool" -> toolCalls += MemoryCompressor.estimateTokens(message.content());
                default -> {
                    history += MemoryCompressor.estimateTokens(message.content());
                    if (message.images() != null) {
                        history += message.images().size() * IMAGE_TOKENS;
                    }
                    if (message.toolCalls() != null) {
                        for (ToolCall call : message.toolCalls()) {
                            toolCalls += MemoryCompressor.estimateTokens(call.name())
                                    + MemoryCompressor.estimateTokens(call.arguments());
                        }
                    }
                }
            }
        }
        int skill = 0;
        int mcp = 0;
        for (ToolSpec spec : tools) {
            int tokens = specTokens(spec);
            if (spec.name().startsWith(MCP_PREFIX)) {
                mcp += tokens;
            } else {
                skill += tokens;
            }
        }
        return new ContextBreakdown(prompt, history, toolCalls, skill, mcp);
    }

    private static int specTokens(ToolSpec spec) {
        return MemoryCompressor.estimateTokens(spec.name())
                + MemoryCompressor.estimateTokens(spec.description())
                + MemoryCompressor.estimateTokens(spec.parametersJson());
    }
}
