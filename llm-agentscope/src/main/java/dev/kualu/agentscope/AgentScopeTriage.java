package dev.kualu.agentscope;

import dev.kualu.llm.ChatMessage;
import dev.kualu.llm.ToolCall;
import dev.kualu.llm.context.ContextTriage;
import dev.kualu.llm.context.ShadowTriage;
import dev.kualu.llm.context.ShadowTriage.Issue;
import dev.kualu.llm.context.ShadowTriage.ProjectionFailure;
import io.agentscope.core.message.*;
import io.agentscope.core.model.ToolSchema;

import java.util.ArrayList;
import java.util.List;

/** Convert SDK blocks for measurement only. Leave original messages and tool results untouched. */
final class AgentScopeTriage {
    private AgentScopeTriage() {}

    static ShadowTriage.Input project(List<Msg> messages, int boundary, List<ToolSchema> tools) {
        List<ChatMessage> out = new ArrayList<>();
        int taskStart = -1;
        for (int i = 0; i < messages.size(); i++) {
            Msg msg = messages.get(i);
            StringBuilder text = new StringBuilder();
            List<ToolCall> calls = new ArrayList<>();
            int initial = out.size();
            for (ContentBlock block : msg.getContent()) {
                // Match TurnModel's projection. Never inspect or persist private SDK thinking.
                if (block instanceof ThinkingBlock && msg.getRole() == MsgRole.ASSISTANT) continue;
                if (block instanceof TextBlock t) text.append(t.getText());
                else if (block instanceof ToolUseBlock use) {
                    try {
                        calls.add(AgentScopeChatClient.toToolCall(use));
                    } catch (RuntimeException ex) {
                        throw new ProjectionFailure(Issue.INVALID_TOOL_CALL);
                    }
                }
                else if (block instanceof ToolResultBlock result) {
                    if (result.getId() == null || result.getId().isBlank() || result.getOutput() == null)
                        throw new ProjectionFailure(Issue.INVALID_TOOL_RESULT);
                    StringBuilder body = new StringBuilder();
                    for (var part : result.getOutput()) {
                        if (!(part instanceof TextBlock t)) throw new ProjectionFailure(Issue.UNSUPPORTED_RESULT);
                        body.append(t.getText());
                    }
                    out.add(ChatMessage.tool(body.toString(), result.getId()));
                } else throw new ProjectionFailure(Issue.UNSUPPORTED_CONTENT);
            }
            if (out.size() != initial) {
                if (!text.isEmpty() || !calls.isEmpty()) throw new ProjectionFailure(Issue.MIXED_RESULT);
                continue;
            }
            if (i >= boundary && taskStart < 0 && msg.getRole() == MsgRole.USER) taskStart = out.size();
            String body = text.toString();
            if (msg.getRole() == MsgRole.ASSISTANT && calls.isEmpty() && body.isBlank()) continue;
            out.add(switch (msg.getRole()) {
                case USER -> ChatMessage.user(body);
                case SYSTEM -> ChatMessage.system(body);
                case ASSISTANT -> calls.isEmpty() ? ChatMessage.assistant(body)
                        : ChatMessage.assistantToolCalls(body, calls);
                default -> throw new ProjectionFailure(Issue.UNSUPPORTED_ROLE);
            });
        }
        if (taskStart < 0) throw new ProjectionFailure(Issue.MISSING_TASK);
        long schemas = tools == null ? 0 : tools.stream().mapToLong(t ->
                16L + ContextTriage.estimate(t.getName()) + ContextTriage.estimate(t.getDescription())
                        + ContextTriage.estimate(String.valueOf(t.getParameters()))).sum();
        return new ShadowTriage.Input(out, taskStart, schemas);
    }
}
