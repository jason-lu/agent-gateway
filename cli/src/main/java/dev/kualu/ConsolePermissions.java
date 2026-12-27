package dev.kualu;

import dev.kualu.llm.AgentTool;
import dev.kualu.llm.ToolCall;
import dev.kualu.llm.tools.ToolPermissions;
import dev.kualu.mcp.McpToolAdapter;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Asks on the console before an MCP tool runs, unless its server is marked as trusted in
 * {@code mcp.json}. "always" lasts until the program ends.
 */
final class ConsolePermissions implements ToolPermissions {

    private final BufferedReader in;
    private final PrintStream out;
    private final Set<String> trusted = new HashSet<>();
    private final Set<String> always = new HashSet<>();

    ConsolePermissions(BufferedReader in, PrintStream out) {
        this.in = in;
        this.out = out;
    }

    /** Called with each turn's MCP tools. */
    void offer(List<AgentTool> mcpTools, Set<String> trustedServers) {
        trusted.clear();
        for (AgentTool tool : mcpTools) {
            if (tool instanceof McpToolAdapter mcp && trustedServers.contains(mcp.serverName())) {
                trusted.add(mcp.name());
            }
        }
    }

    @Override
    public boolean asks(String toolName) {
        return toolName.startsWith("mcp_") && !trusted.contains(toolName) && !always.contains(toolName);
    }

    @Override
    public List<Answer> ask(List<ToolCall> calls) {
        List<Answer> answers = new ArrayList<>();
        out.println();
        for (ToolCall call : calls) {
            // Answered "always" a moment ago, for an earlier call of the same round.
            answers.add(asks(call.name()) ? ask(call) : Answer.ALLOW);
        }
        return answers;
    }

    private Answer ask(ToolCall call) {
        out.println("The model wants to run " + visible(call.name()) + " " + visible(call.arguments()));
        while (true) {
            out.print("Allow? (y / n / always) ");
            out.flush();
            String line = readLine();
            if (line == null) {
                return Answer.DENY;
            }
            switch (line.strip().toLowerCase(Locale.ROOT)) {
                case "y", "yes" -> {
                    return Answer.ALLOW;
                }
                case "a", "always" -> {
                    always.add(call.name());
                    return Answer.ALLOW;
                }
                case "n", "no" -> {
                    return Answer.DENY;
                }
                default -> {
                    // Ask again: a stray line must not approve anything.
                }
            }
        }
    }

    /** Control characters could move the cursor and hide what is being approved. */
    private static String visible(String text) {
        StringBuilder shown = new StringBuilder();
        text.codePoints().forEach(c -> {
            int type = Character.getType(c);
            if (type == Character.CONTROL || type == Character.FORMAT) {
                shown.append(String.format("\\u%04x", c));
            } else {
                shown.appendCodePoint(c);
            }
        });
        return shown.toString();
    }

    private String readLine() {
        try {
            return in.readLine();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
