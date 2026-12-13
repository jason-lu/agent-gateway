package dev.kualu.agentscope.mcp;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Scripted Streamable HTTP MCP server on loopback. Every POSTed JSON-RPC message
 * goes to the {@link Handler}; GET (server push) is answered 405 and DELETE 200,
 * which the spec allows. {@link #methods()} records what arrived, in order.
 */
final class FakeHttpMcpServer implements AutoCloseable {

    /** Answers one inbound JSON-RPC message; {@code null} means "use {@link #standard}". */
    @FunctionalInterface
    interface Handler {
        Reply handle(String method, JsonObject message, Headers requestHeaders);
    }

    record Reply(int status, String body, Map<String, String> headers) {

        static Reply json(JsonObject body) {
            return new Reply(200, body.toString(), Map.of("Content-Type", "application/json"));
        }

        static Reply sse(JsonObject body) {
            return new Reply(200, "event: message\ndata: " + body + "\n\n",
                    Map.of("Content-Type", "text/event-stream"));
        }

        static Reply status(int status, Map<String, String> headers) {
            return new Reply(status, "", headers);
        }

        Reply withHeader(String name, String value) {
            Map<String, String> merged = new LinkedHashMap<>(headers);
            merged.put(name, value);
            return new Reply(status, body, merged);
        }
    }

    static final String SESSION_ID = "session-1";

    private final HttpServer server;
    private final List<String> methods = Collections.synchronizedList(new ArrayList<>());
    private final List<String> authorizations = Collections.synchronizedList(new ArrayList<>());

    FakeHttpMcpServer(Handler handler) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/mcp", exchange -> {
            try (exchange) {
                serve(exchange, handler);
            }
        });
        server.setExecutor(java.util.concurrent.Executors.newCachedThreadPool());
        server.start();
    }

    private void serve(HttpExchange exchange, Handler handler) throws IOException {
        switch (exchange.getRequestMethod()) {
            case "POST" -> {
            }
            case "DELETE" -> {
                exchange.sendResponseHeaders(200, -1);
                return;
            }
            default -> {
                exchange.sendResponseHeaders(405, -1);
                return;
            }
        }
        String raw = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        JsonObject message = JsonParser.parseString(raw).getAsJsonObject();
        String method = message.has("method") ? message.get("method").getAsString() : "<response>";
        methods.add(method);
        String authorization = exchange.getRequestHeaders().getFirst("Authorization");
        authorizations.add(authorization == null ? "" : authorization);
        Reply reply = handler.handle(method, message, exchange.getRequestHeaders());
        if (reply == null) {
            reply = standard(method, message);
        }
        reply.headers().forEach((name, value) -> exchange.getResponseHeaders().add(name, value));
        byte[] body = reply.body().getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(reply.status(), body.length == 0 ? -1 : body.length);
        if (body.length > 0) {
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        }
    }

    /** Spec-following answers: initialize assigns {@link #SESSION_ID}, one {@code echo} tool. */
    static Reply standard(String method, JsonObject message) {
        if (!message.has("id")) {
            return Reply.status(202, Map.of());
        }
        return switch (method) {
            case "initialize" -> Reply.json(result(message, initializeResult(message)))
                    .withHeader("Mcp-Session-Id", SESSION_ID);
            case "tools/list" -> Reply.json(result(message, toolsPage(null, tool("echo"))));
            case "tools/call" -> Reply.json(result(message, textResult("echo: "
                    + message.getAsJsonObject("params").getAsJsonObject("arguments"))));
            default -> Reply.json(result(message, new JsonObject()));
        };
    }

    /** Versions this fake speaks; like a real server it echoes the client's if it knows it. */
    static final List<String> SERVER_VERSIONS = List.of("2024-11-05", "2025-03-26", "2025-06-18");

    static JsonObject initializeResult(JsonObject initializeRequest) {
        JsonObject params = initializeRequest.getAsJsonObject("params");
        String requested = params != null && params.has("protocolVersion")
                ? params.get("protocolVersion").getAsString() : "";
        JsonObject result = new JsonObject();
        result.addProperty("protocolVersion",
                SERVER_VERSIONS.contains(requested) ? requested : SERVER_VERSIONS.getLast());
        JsonObject capabilities = new JsonObject();
        JsonObject tools = new JsonObject();
        tools.addProperty("listChanged", true);
        capabilities.add("tools", tools);
        result.add("capabilities", capabilities);
        JsonObject info = new JsonObject();
        info.addProperty("name", "fake-http-mcp");
        info.addProperty("version", "test");
        result.add("serverInfo", info);
        return result;
    }

    static JsonObject result(JsonObject request, JsonObject result) {
        JsonObject response = new JsonObject();
        response.addProperty("jsonrpc", "2.0");
        response.add("id", request.get("id"));
        response.add("result", result);
        return response;
    }

    static JsonObject tool(String name) {
        JsonObject schema = new JsonObject();
        schema.addProperty("type", "object");
        JsonObject properties = new JsonObject();
        JsonObject text = new JsonObject();
        text.addProperty("type", "string");
        properties.add("text", text);
        schema.add("properties", properties);
        return tool(name, schema);
    }

    static JsonObject tool(String name, JsonObject inputSchema) {
        JsonObject tool = new JsonObject();
        tool.addProperty("name", name);
        tool.addProperty("description", "tool " + name);
        tool.add("inputSchema", inputSchema);
        return tool;
    }

    static JsonObject toolsPage(String nextCursor, JsonObject... tools) {
        JsonObject result = new JsonObject();
        JsonArray array = new JsonArray();
        for (JsonElement tool : tools) {
            array.add(tool);
        }
        result.add("tools", array);
        if (nextCursor != null) {
            result.addProperty("nextCursor", nextCursor);
        }
        return result;
    }

    static JsonObject textResult(String text) {
        JsonObject result = new JsonObject();
        JsonArray content = new JsonArray();
        JsonObject block = new JsonObject();
        block.addProperty("type", "text");
        block.addProperty("text", text);
        content.add(block);
        result.add("content", content);
        result.addProperty("isError", false);
        return result;
    }

    String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/mcp";
    }

    List<String> methods() {
        synchronized (methods) {
            return List.copyOf(methods);
        }
    }

    long count(String method) {
        return methods().stream().filter(method::equals).count();
    }

    List<String> authorizations() {
        synchronized (authorizations) {
            return List.copyOf(authorizations);
        }
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
