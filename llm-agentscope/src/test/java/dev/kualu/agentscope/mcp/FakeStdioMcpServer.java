package dev.kualu.agentscope.mcp;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * Stdio MCP server run as a child process by the stdio tests (NDJSON, one message per line).
 * Args: {@code --banner} prints a non-JSON line on stdout before serving (as some servers do).
 * Tools: {@code echo}, {@code env} (returns the env var named by {@code text}), {@code die}
 * (exits without answering), {@code notify} (sends {@code tools/list_changed} first) and
 * {@code 你好} (a non-ASCII name).
 */
public final class FakeStdioMcpServer {

    private FakeStdioMcpServer() {
    }

    public static void main(String[] args) throws Exception {
        PrintStream out = new PrintStream(System.out, true, StandardCharsets.UTF_8);
        if (List.of(args).contains("--banner")) {
            out.println("fake stdio mcp server starting...");
        }
        BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        String line;
        while ((line = in.readLine()) != null) {
            if (line.isBlank()) {
                continue;
            }
            JsonObject message = JsonParser.parseString(line).getAsJsonObject();
            if (!message.has("id") || !message.has("method")) {
                continue;
            }
            String method = message.get("method").getAsString();
            JsonObject reply = switch (method) {
                case "initialize" -> FakeHttpMcpServer.result(message, FakeHttpMcpServer.initializeResult(message));
                case "tools/list" -> FakeHttpMcpServer.result(message, FakeHttpMcpServer.toolsPage(null,
                        FakeHttpMcpServer.tool("echo"), FakeHttpMcpServer.tool("env"),
                        FakeHttpMcpServer.tool("die"), FakeHttpMcpServer.tool("notify"),
                        FakeHttpMcpServer.tool("你好")));
                case "tools/call" -> {
                    if ("notify".equals(message.getAsJsonObject("params").get("name").getAsString())) {
                        out.println("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/tools/list_changed\"}");
                    }
                    yield call(message);
                }
                default -> FakeHttpMcpServer.result(message, new JsonObject());
            };
            if (reply == null) {
                System.exit(3);
            }
            out.println(reply);
        }
    }

    private static JsonObject call(JsonObject message) {
        JsonObject params = message.getAsJsonObject("params");
        String name = params.get("name").getAsString();
        JsonObject arguments = params.has("arguments") ? params.getAsJsonObject("arguments") : new JsonObject();
        String text = arguments.has("text") ? arguments.get("text").getAsString() : "";
        return switch (name) {
            case "die" -> null;
            case "env" -> FakeHttpMcpServer.result(message, FakeHttpMcpServer.textResult(
                    String.valueOf(System.getenv(text))));
            default -> FakeHttpMcpServer.result(message, FakeHttpMcpServer.textResult(name + ": " + text));
        };
    }

    /**
     * Command line that runs this server with the test JVM and classpath. The classpath goes
     * through an {@code @argfile}: on Windows it would overflow the command-line limit.
     */
    static List<String> command(String... extraArgs) {
        String javaExe = ProcessHandle.current().info().command().orElse("java");
        String classpath = System.getProperty("java.class.path").replace('\\', '/');
        java.nio.file.Path argfile;
        try {
            argfile = java.nio.file.Files.createTempFile("fake-mcp-cp", ".args");
            argfile.toFile().deleteOnExit();
            java.nio.file.Files.writeString(argfile, "-cp \"" + classpath + "\"\n", StandardCharsets.UTF_8);
        } catch (java.io.IOException ex) {
            throw new java.io.UncheckedIOException(ex);
        }
        List<String> command = new java.util.ArrayList<>(List.of(
                javaExe, "@" + argfile, FakeStdioMcpServer.class.getName()));
        command.addAll(List.of(extraArgs));
        return command;
    }
}
