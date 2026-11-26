package dev.kualu.llm.memory;

import dev.kualu.llm.ChatMessage;
import dev.kualu.llm.ToolCall;
import dev.kualu.llm.ToolSpec;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ContextBreakdownTest {

    private static ToolSpec tool(String name, String text) {
        return new ToolSpec(name, text, text);
    }

    @Test
    void emptyPayload_isAllZero() {
        ContextBreakdown breakdown = ContextBreakdown.of(List.of(), List.of(), List.of());
        assertEquals(0, breakdown.promptTokens());
        assertEquals(0, breakdown.historyTokens());
        assertEquals(0, breakdown.toolCallTokens());
        assertEquals(0, breakdown.skillTokens());
        assertEquals(0, breakdown.mcpTokens());
        assertEquals(0, breakdown.totalTokens());
    }

    @Test
    void systemPromptAndRequestOnlyPrompts_countAsPrompts() {
        // 4 wide chars = 4 tokens each side; "abcd" = 1 token.
        ContextBreakdown breakdown = ContextBreakdown.of(
                List.of(ChatMessage.system("四个汉字")),
                List.of(ChatMessage.system("abcd")),
                List.of());
        assertEquals(5, breakdown.promptTokens());
        assertEquals(0, breakdown.historyTokens());
    }

    @Test
    void foldSummary_countsAsHistoryNotPrompt() {
        // The marker 【历史对话摘要】 is 8 wide chars = 8 tokens on top of the body.
        ContextBreakdown breakdown = ContextBreakdown.of(
                List.of(ChatMessage.system(MemoryCompressor.SUMMARY_PREFIX + "四个汉字")),
                List.of(),
                List.of());
        assertEquals(0, breakdown.promptTokens());
        assertEquals(12, breakdown.historyTokens());
    }

    @Test
    void userAndAssistantTurns_countAsHistory() {
        ContextBreakdown breakdown = ContextBreakdown.of(
                List.of(ChatMessage.user("abcd"), ChatMessage.assistant("四个汉字")),
                List.of(),
                List.of());
        assertEquals(5, breakdown.historyTokens());
        assertEquals(0, breakdown.toolCallTokens());
    }

    @Test
    void toolResultsAndToolCalls_countAsToolTraffic() {
        ChatMessage callTurn = ChatMessage.assistantToolCalls(
                "",
                List.of(new ToolCall("id1", "exec", "四个汉字")));
        ContextBreakdown breakdown = ContextBreakdown.of(
                List.of(callTurn, ChatMessage.tool("abcdefgh", "id1")),
                List.of(),
                List.of());
        // call name "exec" (1) + arguments (4) + result (2)
        assertEquals(7, breakdown.toolCallTokens());
        assertEquals(0, breakdown.historyTokens());
    }

    @Test
    void toolDefinitions_splitIntoSkillAndMcpByName() {
        // "exec" = 1 token; "mcp_github_get_issue" = 20 ASCII chars = 5 tokens.
        ContextBreakdown breakdown = ContextBreakdown.of(
                List.of(), List.of(),
                List.of(tool("exec", ""), tool("mcp_github_get_issue", "")));
        assertEquals(1, breakdown.skillTokens());
        assertEquals(5, breakdown.mcpTokens());
    }

    @Test
    void images_addFlatEstimateToHistory() {
        ContextBreakdown breakdown = ContextBreakdown.of(
                List.of(ChatMessage.user("abcd", List.of("data:image/png;base64,xxxx"))),
                List.of(),
                List.of());
        assertEquals(1 + ContextBreakdown.IMAGE_TOKENS, breakdown.historyTokens());
    }

    @Test
    void totalTokens_isTheFiveBucketsSummed() {
        ContextBreakdown breakdown = ContextBreakdown.of(
                List.of(ChatMessage.system("abcd"), ChatMessage.user("abcd"),
                        ChatMessage.tool("abcd", "id1")),
                List.of(ChatMessage.system("abcd")),
                List.of(tool("exec", ""), tool("mcp_demo_x", "")));
        assertEquals(2, breakdown.promptTokens());
        assertEquals(1, breakdown.historyTokens());
        assertEquals(1, breakdown.toolCallTokens());
        assertEquals(1, breakdown.skillTokens());
        assertEquals(3, breakdown.mcpTokens());
        assertEquals(8, breakdown.totalTokens());
    }
}
