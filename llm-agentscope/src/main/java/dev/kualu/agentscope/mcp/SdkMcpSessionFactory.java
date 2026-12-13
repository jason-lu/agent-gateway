package dev.kualu.agentscope.mcp;

import dev.kualu.agentscope.LlmRuntime;
import dev.kualu.mcp.McpConnection;
import dev.kualu.mcp.McpException;
import dev.kualu.mcp.McpServerConfig;
import dev.kualu.mcp.McpSessionFactory;
import dev.kualu.mcp.StreamableHttpTransport;
import dev.kualu.mcp.auth.McpAuth;
import io.modelcontextprotocol.client.McpAsyncClient;
import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport;
import io.modelcontextprotocol.client.transport.ServerParameters;
import io.modelcontextprotocol.client.transport.StdioClientTransport;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.spec.McpClientTransport;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Opens MCP connections through the MCP Java SDK 0.17.2, used directly rather than
 * through AgentScope's wrapper (which drops {@code list_changed} and adds nothing we
 * need; spec S2.10). Selected with {@code AGENT_MCP_RUNTIME=agentscope}.
 */
public final class SdkMcpSessionFactory implements McpSessionFactory {

    /** Effectively off: every call passes its own deadline ({@link SdkMcpSession}). */
    private static final Duration SDK_REQUEST_TIMEOUT = Duration.ofDays(1);
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);

    private static final Logger log = LoggerFactory.getLogger(SdkMcpSessionFactory.class);

    /**
     * The MCP stack for {@code AGENT_MCP_RUNTIME}: the in-house one for {@code legacy},
     * the SDK one for {@code agentscope}.
     */
    public static McpSessionFactory forRuntime(LlmRuntime runtime) {
        return switch (Objects.requireNonNull(runtime, "runtime")) {
            case LEGACY -> McpSessionFactory.legacy();
            case AGENTSCOPE -> new SdkMcpSessionFactory();
        };
    }

    @Override
    public McpConnection open(McpServerConfig server, McpAuth auth, Duration handshakeTimeout) {
        Objects.requireNonNull(server, "server");
        Objects.requireNonNull(handshakeTimeout, "handshakeTimeout");
        return switch (server.transport()) {
            case STDIO -> openStdio(server, handshakeTimeout);
            case HTTP -> openHttp(server, Objects.requireNonNull(auth, "auth"), handshakeTimeout);
        };
    }

    private McpConnection openStdio(McpServerConfig server, Duration handshakeTimeout) {
        try {
            return open(server.name(), stdio(server, server.command()), null, McpAuth.none(), handshakeTimeout);
        } catch (McpException directFailure) {
            List<String> wrapped = windowsShell(server.command());
            if (wrapped == null || !mentions(directFailure, "Failed to start process")) {
                throw directFailure;
            }
            // npx and friends are .cmd scripts on Windows, which only start through the shell
            log.debug("direct spawn failed ({}), retrying through shell", directFailure.getMessage());
            return open(server.name(), stdio(server, wrapped), null, McpAuth.none(), handshakeTimeout);
        }
    }

    private static StdioClientTransport stdio(McpServerConfig server, List<String> command) {
        ServerParameters params = ServerParameters.builder(command.getFirst())
                .args(command.subList(1, command.size()))
                .env(server.env())
                .build();
        StdioClientTransport transport = new StdioClientTransport(params, McpJsonMapper.getDefault());
        transport.setStdErrorHandler(line -> log.info("[mcp-server] {}", line));
        return transport;
    }

    private McpConnection openHttp(McpServerConfig server, McpAuth auth, Duration handshakeTimeout) {
        URI uri = URI.create(StreamableHttpTransport.requireTrustedUrl(server.url()));
        String endpoint = (uri.getRawPath() == null || uri.getRawPath().isEmpty() ? "/" : uri.getRawPath())
                + (uri.getRawQuery() == null ? "" : "?" + uri.getRawQuery());
        ChallengeRecordingHttpClient[] http = new ChallengeRecordingHttpClient[1];
        HttpClientStreamableHttpTransport transport = HttpClientStreamableHttpTransport
                .builder(uri.getScheme() + "://" + uri.getRawAuthority())
                .endpoint(endpoint)
                .clientBuilder(ChallengeRecordingHttpClient.builder(http))
                .connectTimeout(CONNECT_TIMEOUT)
                .httpRequestCustomizer((request, method, target, body, context) -> {
                    Map<String, String> headers = new LinkedHashMap<>();
                    auth.apply(headers);
                    headers.forEach(request::setHeader);
                })
                .build();
        if (http[0] == null) {
            throw new IllegalStateException("MCP SDK did not build its HttpClient from the supplied builder");
        }
        return open(server.name(), transport, http[0], auth, handshakeTimeout);
    }

    private static SdkMcpSession open(String name, McpClientTransport raw, ChallengeRecordingHttpClient http,
                                      McpAuth auth, Duration handshakeTimeout) {
        InterceptingTransport transport = new InterceptingTransport(raw);
        SdkMcpSession session = new SdkMcpSession(name, client(transport), transport, http, auth);
        session.open(handshakeTimeout);
        return session;
    }

    private static McpAsyncClient client(InterceptingTransport transport) {
        return McpClient.async(transport)
                .clientInfo(SdkMcpSession.clientInfo())
                .requestTimeout(SDK_REQUEST_TIMEOUT)
                .initializationTimeout(SDK_REQUEST_TIMEOUT)
                .build();
    }

    private static boolean mentions(Throwable failure, String text) {
        for (Throwable t = failure; t != null; t = t.getCause()) {
            if (t.getMessage() != null && t.getMessage().contains(text)) {
                return true;
            }
        }
        return false;
    }

    private static List<String> windowsShell(List<String> command) {
        if (!System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win")) {
            return null;
        }
        List<String> wrapped = new ArrayList<>(List.of("cmd.exe", "/c"));
        wrapped.addAll(command);
        return wrapped;
    }
}
