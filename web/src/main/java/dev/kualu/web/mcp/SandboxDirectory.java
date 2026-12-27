package dev.kualu.web.mcp;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.kualu.mcp.McpServerConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;

/**
 * Which users have a shell sandbox and how to reach it. The operator's {@code sandbox.sh}
 * writes the file ({@code {"alice": {"port": 8901, "token": "…"}}}); the gateway only reads
 * it, on every lookup, so adding or removing a user needs no restart.
 *
 * <p>Fails closed: with a missing or broken file nobody has a shell.
 */
public final class SandboxDirectory {

    /** The one tool becomes {@code mcp_sandbox_shell}. */
    public static final String SERVER_NAME = "sandbox";

    /** Above the runner's longest command (300 s) plus its time to stop one. */
    private static final Duration CALL_TIMEOUT = Duration.ofSeconds(330);
    /** The runner cuts output at 8000 bytes itself; this leaves room for its exit code and notes. */
    private static final int OUTPUT_LIMIT = 8500;

    private static final Logger log = LoggerFactory.getLogger(SandboxDirectory.class);

    /** {@code null} when sandboxes are off. */
    private final Path file;

    private SandboxDirectory(Path file) {
        this.file = file;
    }

    /** @param file path of the users file; blank turns sandboxes off */
    public static SandboxDirectory of(String file) {
        return new SandboxDirectory(file == null || file.isBlank() ? null : Path.of(file.trim()));
    }

    /** The owner's sandbox, or empty when they have none. */
    public Optional<McpServerConfig> find(String owner) {
        if (file == null) {
            return Optional.empty();
        }
        try {
            JsonObject users = JsonParser.parseString(Files.readString(file)).getAsJsonObject();
            JsonElement entry = users.get(owner);
            if (entry == null) {
                return Optional.empty();
            }
            int port = entry.getAsJsonObject().get("port").getAsInt();
            String token = entry.getAsJsonObject().get("token").getAsString();
            if (port < 1 || port > 65535 || token.isBlank()) {
                throw new IllegalStateException("bad port or token");
            }
            return Optional.of(McpServerConfig
                    .http(SERVER_NAME, "http://127.0.0.1:" + port + "/mcp", Map.of("Authorization", "Bearer " + token))
                    .withAuthMode(McpServerConfig.AuthMode.HEADERS)
                    .withCallTimeout(CALL_TIMEOUT)
                    .withOutputLimit(OUTPUT_LIMIT));
        } catch (IOException | RuntimeException ex) {
            // The type only: a parser message could quote a token.
            log.warn("sandbox users file {} is not usable: {}", file, ex.getClass().getSimpleName());
            return Optional.empty();
        }
    }
}
