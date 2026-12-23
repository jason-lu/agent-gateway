package dev.kualu.agentscope;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * OpenAI-compatible upstream that answers each request with the next scripted SSE reply
 * and records the request bodies. An empty script answers HTTP 500.
 */
final class ScriptedUpstream implements AutoCloseable {

    private enum Ending { DONE, CUT, HANG }

    private record Reply(String body, Ending ending) {
    }

    private final HttpServer server;
    private final ExecutorService executor = Executors.newCachedThreadPool();
    private final Queue<Reply> replies = new ConcurrentLinkedQueue<>();
    private final List<String> bodies = new CopyOnWriteArrayList<>();
    private final CountDownLatch closing = new CountDownLatch(1);
    /** Counts down when the client drops a {@link #replyThenHang} response. */
    final CountDownLatch aborted = new CountDownLatch(1);

    ScriptedUpstream() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(executor);
        server.createContext("/", this::handle);
        server.start();
    }

    String baseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
    }

    /** A complete reply made of the given chunks. */
    ScriptedUpstream reply(String... chunks) {
        replies.add(new Reply(sse(chunks) + "data: [DONE]\n\n", Ending.DONE));
        return this;
    }

    /** Sends the chunks, then drops the connection mid-stream. */
    ScriptedUpstream replyThenCut(String... chunks) {
        replies.add(new Reply(sse(chunks), Ending.CUT));
        return this;
    }

    /** Sends the chunks, then keeps the stream open until the client leaves. */
    ScriptedUpstream replyThenHang(String... chunks) {
        replies.add(new Reply(sse(chunks), Ending.HANG));
        return this;
    }

    int requestCount() {
        return bodies.size();
    }

    JsonObject request(int index) {
        return JsonParser.parseString(bodies.get(index)).getAsJsonObject();
    }

    JsonArray messages(int index) {
        return request(index).getAsJsonArray("messages");
    }

    /** Content of the {@code tool} message answering {@code callId} in a request, or {@code null}. */
    String toolResult(int index, String callId) {
        for (var element : messages(index)) {
            JsonObject message = element.getAsJsonObject();
            if (message.has("tool_call_id") && callId.equals(message.get("tool_call_id").getAsString())) {
                return message.get("content").getAsString();
            }
        }
        return null;
    }

    private void handle(HttpExchange exchange) throws IOException {
        bodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
        Reply reply = replies.poll();
        if (reply == null) {
            exchange.sendResponseHeaders(500, -1);
            exchange.close();
            return;
        }
        byte[] bytes = reply.body().getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
        switch (reply.ending()) {
            case DONE -> {
                exchange.sendResponseHeaders(200, bytes.length);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(bytes);
                }
            }
            case CUT -> {
                // Promises more bytes than it sends, so the client sees a broken stream.
                exchange.sendResponseHeaders(200, bytes.length + 100);
                exchange.getResponseBody().write(bytes);
                exchange.getResponseBody().flush();
                exchange.close();
            }
            case HANG -> {
                exchange.sendResponseHeaders(200, 0);
                OutputStream os = exchange.getResponseBody();
                try {
                    os.write(bytes);
                    os.flush();
                    while (!closing.await(50, TimeUnit.MILLISECONDS)) {
                        os.write(": ping\n\n".getBytes(StandardCharsets.UTF_8));
                        os.flush();
                    }
                } catch (IOException | InterruptedException ex) {
                    aborted.countDown();
                } finally {
                    exchange.close();
                }
            }
        }
    }

    @Override
    public void close() {
        closing.countDown();
        server.stop(0);
        executor.shutdownNow();
    }

    private static String sse(String... chunks) {
        StringBuilder out = new StringBuilder();
        for (String chunk : chunks) {
            out.append("data: ").append(chunk).append("\n\n");
        }
        return out.toString();
    }

    static String text(String text) {
        JsonObject delta = new JsonObject();
        delta.addProperty("content", text);
        return chunk(delta, null);
    }

    /** Reasoning text, as thinking models stream it beside the answer. */
    static String thinking(String text) {
        JsonObject delta = new JsonObject();
        delta.addProperty("reasoning_content", text);
        return chunk(delta, null);
    }

    /** The closing chunk with the call's token usage. */
    static String usage(int prompt, int completion) {
        JsonObject usage = new JsonObject();
        usage.addProperty("prompt_tokens", prompt);
        usage.addProperty("completion_tokens", completion);
        usage.addProperty("total_tokens", prompt + completion);
        JsonObject chunk = new JsonObject();
        chunk.add("choices", new JsonArray());
        chunk.add("usage", usage);
        return chunk.toString();
    }

    /** @param id {@code null} leaves the id out, as some providers do */
    static String call(int index, String id, String name, String arguments) {
        JsonObject function = new JsonObject();
        function.addProperty("name", name);
        function.addProperty("arguments", arguments);
        JsonObject call = new JsonObject();
        call.addProperty("index", index);
        if (id != null) {
            call.addProperty("id", id);
        }
        call.addProperty("type", "function");
        call.add("function", function);
        JsonArray calls = new JsonArray();
        calls.add(call);
        JsonObject delta = new JsonObject();
        delta.add("tool_calls", calls);
        return chunk(delta, "tool_calls");
    }

    private static String chunk(JsonObject delta, String finishReason) {
        JsonObject choice = new JsonObject();
        choice.addProperty("index", 0);
        choice.add("delta", delta);
        if (finishReason != null) {
            choice.addProperty("finish_reason", finishReason);
        }
        JsonArray choices = new JsonArray();
        choices.add(choice);
        JsonObject chunk = new JsonObject();
        chunk.add("choices", choices);
        return chunk.toString();
    }
}
