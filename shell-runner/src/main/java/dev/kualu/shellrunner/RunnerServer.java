package dev.kualu.shellrunner;

import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.server.McpServer;
import io.modelcontextprotocol.server.McpStatelessSyncServer;
import io.modelcontextprotocol.server.transport.HttpServletStatelessServerTransport;
import io.modelcontextprotocol.spec.McpSchema;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.apache.catalina.Context;
import org.apache.catalina.LifecycleException;
import org.apache.catalina.startup.Tomcat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.List;
import java.util.Map;

/** MCP over Streamable HTTP at {@code /mcp}, behind a bearer token, with the single tool {@code shell}. */
final class RunnerServer implements AutoCloseable {

    static final String TOOL = "shell";
    private static final String MCP_PATH = "/mcp";

    private final Tomcat tomcat;
    private final McpStatelessSyncServer mcp;

    private RunnerServer(Tomcat tomcat, McpStatelessSyncServer mcp) {
        this.tomcat = tomcat;
        this.mcp = mcp;
    }

    /** @param port 0 picks a free one */
    static RunnerServer start(int port, String token, CommandRunner runner) throws IOException, LifecycleException {
        HttpServletStatelessServerTransport transport = HttpServletStatelessServerTransport.builder()
                .jsonMapper(McpJsonMapper.getDefault())
                .messageEndpoint(MCP_PATH)
                .build();
        McpStatelessSyncServer mcp = McpServer.sync(transport)
                .serverInfo("shell-runner", "1.0")
                .requestTimeout(Duration.ofSeconds(runner.maxTimeoutSeconds() + 30L))
                .capabilities(McpSchema.ServerCapabilities.builder().tools(false).build())
                .toolCall(tool(runner), (context, request) -> call(runner, request.arguments()))
                .build();

        Tomcat tomcat = new Tomcat();
        tomcat.setBaseDir(Files.createTempDirectory("shell-runner").toString());
        tomcat.setPort(port);
        tomcat.getConnector();
        Context context = tomcat.addContext("", null);
        Tomcat.addServlet(context, "mcp", new TokenServlet(token, transport)).setAsyncSupported(true);
        context.addServletMappingDecoded(MCP_PATH, "mcp");
        Tomcat.addServlet(context, "health", new HealthServlet());
        context.addServletMappingDecoded("/health", "health");
        tomcat.start();
        if (tomcat.getConnector().getLocalPort() < 1) {
            tomcat.destroy();
            throw new IOException("could not listen on port " + port);
        }
        return new RunnerServer(tomcat, mcp);
    }

    int port() {
        return tomcat.getConnector().getLocalPort();
    }

    void await() {
        tomcat.getServer().await();
    }

    @Override
    public void close() {
        mcp.close();
        try {
            tomcat.stop();
            tomcat.destroy();
        } catch (LifecycleException ex) {
            throw new IllegalStateException("shell runner did not stop cleanly", ex);
        }
    }

    private static McpSchema.Tool tool(CommandRunner runner) {
        Map<String, Object> properties = Map.of(
                "command", Map.of("type", "string", "description", "The bash command to run"),
                "timeout_seconds", Map.of("type", "integer", "description",
                        "Stop the command after this many seconds (default " + runner.defaultTimeoutSeconds()
                                + ", at most " + runner.maxTimeoutSeconds() + ")"));
        return McpSchema.Tool.builder()
                .name(TOOL)
                .description(runner.description())
                .inputSchema(new McpSchema.JsonSchema("object", properties, List.of("command"), null, null, null))
                .build();
    }

    private static McpSchema.CallToolResult call(CommandRunner runner, Map<String, Object> arguments) {
        if (arguments == null || !(arguments.get("command") instanceof String command) || command.isBlank()) {
            return McpSchema.CallToolResult.builder().addTextContent("command must be a non-empty string")
                    .isError(true).build();
        }
        Integer timeout = arguments.get("timeout_seconds") instanceof Number number ? number.intValue() : null;
        return McpSchema.CallToolResult.builder().addTextContent(runner.run(command, timeout)).isError(false).build();
    }

    private static final class TokenServlet extends HttpServlet {

        private final transient byte[] expected;
        private final transient HttpServlet delegate;

        TokenServlet(String token, HttpServlet delegate) {
            this.expected = ("Bearer " + token).getBytes(StandardCharsets.UTF_8);
            this.delegate = delegate;
        }

        @Override
        protected void service(HttpServletRequest request, HttpServletResponse response)
                throws ServletException, IOException {
            String actual = request.getHeader("Authorization");
            if (actual == null || !MessageDigest.isEqual(expected, actual.getBytes(StandardCharsets.UTF_8))) {
                response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
                return;
            }
            // JSON is UTF-8, but without a charset in the header Tomcat reads it as Latin-1.
            request.setCharacterEncoding(StandardCharsets.UTF_8);
            delegate.service(request, response);
        }
    }

    private static final class HealthServlet extends HttpServlet {

        @Override
        protected void doGet(HttpServletRequest request, HttpServletResponse response) {
            response.setStatus(HttpServletResponse.SC_NO_CONTENT);
        }
    }
}
