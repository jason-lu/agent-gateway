import dev.kualu.llm.ChatMessage;
import dev.kualu.llm.ToolCall;
import dev.kualu.llm.context.ContextTriage;
import java.util.*;

// From agent after :llm-core:classes, run java -cp llm-core/build/classes/java/main ops/TriageBenchmark.java
class TriageBenchmark {
    public static void main(String[] args) {
        var history = new ArrayList<ChatMessage>();
        history.add(ChatMessage.user("请修复 Parser.java 中的 token 错误"));
        for (int i = 0; i < 24; i++) {
            String id = "t" + i;
            history.add(ChatMessage.assistantToolCalls("", List.of(new ToolCall(id, "test", "{}"))));
            history.add(ChatMessage.tool(("Parser.java:55 unexpected token 日志 " + i + "\n").repeat(200), id));
        }
        var budget = new ContextTriage.Budget(32768, 8192, 64000);
        long[] samples = new long[100];
        long checksum = 0;
        for (int i = -20; i < samples.length; i++) {
            long start = System.nanoTime();
            var view = ContextTriage.select(history, 0, ContextTriage.Role.MAIN, budget, 1024);
            if (i >= 0) samples[i] = (System.nanoTime() - start) / 1000;
            checksum += view.before() + view.after() + view.messages().size();
        }
        Arrays.sort(samples);
        System.out.printf("p50_us=%d p95_us=%d checksum=%d%n", samples[49], samples[94], checksum);
    }
}
