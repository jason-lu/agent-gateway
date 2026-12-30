package dev.kualu.agentscope;

import dev.kualu.llm.ChatMessage;
import dev.kualu.llm.ToolCall;
import dev.kualu.llm.context.ContextTriage;
import dev.kualu.llm.context.ShadowTriage;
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
                if (block instanceof TextBlock t) text.append(t.getText());
                else if (block instanceof ToolUseBlock use) calls.add(AgentScopeChatClient.toToolCall(use));
                else if (block instanceof ToolResultBlock result) {
                    StringBuilder body = new StringBuilder();
                    for (var part : result.getOutput()) {
                        if (!(part instanceof TextBlock t)) throw new IllegalArgumentException("unsupported result");
                        body.append(t.getText());
                    }
                    out.add(ChatMessage.tool(body.toString(), result.getId()));
                } else throw new IllegalArgumentException("unsupported content");
            }
            if (out.size() != initial) {
                if (!text.isEmpty() || !calls.isEmpty()) throw new IllegalArgumentException("mixed result");
                continue;
            }
            if (i >= boundary && taskStart < 0 && msg.getRole() == MsgRole.USER) taskStart = out.size();
            String body = text.toString();
            out.add(switch (msg.getRole()) {
                case USER -> ChatMessage.user(body);
                case SYSTEM -> ChatMessage.system(body);
                case ASSISTANT -> calls.isEmpty() ? ChatMessage.assistant(body)
                        : ChatMessage.assistantToolCalls(body, calls);
                default -> throw new IllegalArgumentException("unsupported role");
            });
        }
        long schemas = tools == null ? 0 : tools.stream().mapToLong(t ->
                16L + ContextTriage.estimate(t.getName()) + ContextTriage.estimate(t.getDescription())
                        + ContextTriage.estimate(String.valueOf(t.getParameters()))).sum();
        return new ShadowTriage.Input(out, taskStart, schemas);
    }
}
