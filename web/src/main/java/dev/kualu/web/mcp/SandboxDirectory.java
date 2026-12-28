package dev.kualu.web.mcp;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.kualu.mcp.McpServerConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Which users have a shell sandbox and how to reach it. The operator's {@code sandbox.sh}
 * writes the file ({@code {"alice": {"port": 8901, "token": "…"}}}); the gateway only reads
 * it, on every lookup, so adding or removing a user needs no restart.
 *
 * <p>Fails closed: with a missing or broken file nobody has a shell.
 *
 * <p>With a requests directory, users can turn their own sandbox on and off. The gateway has no
 * access to Docker, so it only leaves a request there. {@code sandbox.sh sync}, started by
 * systemd, checks it, does the work and reports in {@code status.json} next to the users file.
 */
public final class SandboxDirectory {

    /** The one tool becomes {@code mcp_sandbox_shell}. */
    public static final String SERVER_NAME = "sandbox";

    /** Above the runner's longest command (300 s) plus its time to stop one. */
    private static final Duration CALL_TIMEOUT = Duration.ofSeconds(330);
    /** The runner cuts output at 8000 bytes itself; this leaves room for its exit code and notes. */
    private static final int OUTPUT_LIMIT = 8500;

    /** A request nobody picked up for this long won't be: the server side isn't running. */
    private static final Duration REQUEST_TIMEOUT = Duration.ofMinutes(2);

    private static final Logger log = LoggerFactory.getLogger(SandboxDirectory.class);

    public enum State { OFF, PENDING, ON }

    public enum Action { ON, OFF, DELETE }

    /**
     * @param full  every sandbox is taken by someone else
     * @param files the owner has files, also while the sandbox is off
     * @param error why the last request failed ({@code full}, {@code disk}, {@code failed},
     *              {@code timeout}), or {@code null}
     */
    public record Status(State state, boolean full, boolean files, String error) {
    }

    /** {@code null} when sandboxes are off. */
    private final Path file;
    /** {@code null} when only the operator can turn sandboxes on and off. */
    private final Path requests;

    private SandboxDirectory(Path file, Path requests) {
        this.file = file;
        this.requests = requests;
    }

    /** @param file path of the users file; blank turns sandboxes off */
    public static SandboxDirectory of(String file) {
        return of(file, "");
    }

    /** @param requests directory for users' own requests; blank means they can't make any */
    public static SandboxDirectory of(String file, String requests) {
        Path users = pathOrNull(file);
        return new SandboxDirectory(users, users == null ? null : pathOrNull(requests));
    }

    private static Path pathOrNull(String path) {
        return path == null || path.isBlank() ? null : Path.of(path.trim());
    }

    /** Whether users can turn their own sandbox on and off. */
    public boolean selfService() {
        return requests != null;
    }

    /** Only with {@link #selfService()}. */
    public Status status(String owner) {
        String id = id(owner);
        // In the order the server side changes them, so a request is never seen as neither
        // waiting, nor in progress, nor done: request file, status file, users file.
        Optional<Instant> requested = requestedAt(id);
        JsonObject status = readObject(file.resolveSibling("status.json"));
        JsonObject users = readObject(file);

        boolean waiting = requested.isPresent()
                && requested.get().isAfter(Instant.now().minus(REQUEST_TIMEOUT));
        boolean on = users.has(owner);
        State state = waiting || contains(status, "busy", id) ? State.PENDING : on ? State.ON : State.OFF;
        boolean full = !on && status.has("max") && users.size() >= status.get("max").getAsInt();
        String error = null;
        if (state != State.PENDING) {
            if (requested.isPresent()) {
                error = "timeout";
            } else if (status.has("errors") && status.getAsJsonObject("errors").has(id)) {
                error = status.getAsJsonObject("errors").get(id).getAsString();
            }
        }
        return new Status(state, full, contains(status, "files", id), error);
    }

    /** Asks the server side to act; {@link #status} tells how it goes. Only with {@link #selfService()}. */
    public void request(String owner, Action action) throws IOException {
        JsonObject body = new JsonObject();
        body.addProperty("user", owner);
        body.addProperty("action", action.name().toLowerCase(java.util.Locale.ROOT));
        Path target = requests.resolve(id(owner) + ".json");
        Path written = requests.resolve("." + UUID.randomUUID() + ".tmp");
        try {
            Files.writeString(written, body.toString());
            Files.move(written, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(written);
        }
    }

    private Optional<Instant> requestedAt(String id) {
        try {
            return Optional.of(Files.getLastModifiedTime(requests.resolve(id + ".json")).toInstant());
        } catch (IOException ex) {
            return Optional.empty();
        }
    }

    private static boolean contains(JsonObject status, String list, String id) {
        if (status.has(list)) {
            for (JsonElement entry : status.getAsJsonArray(list)) {
                if (id.equals(entry.getAsString())) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Empty for a missing or broken file. */
    private static JsonObject readObject(Path path) {
        try {
            return JsonParser.parseString(Files.readString(path)).getAsJsonObject();
        } catch (IOException | RuntimeException ex) {
            log.warn("sandbox file {} is not usable: {}", path, ex.getClass().getSimpleName());
            return new JsonObject();
        }
    }

    /** The name {@code sandbox.sh} files a user under ({@code disk_id}). */
    static String id(String owner) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(owner.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash, 0, 8);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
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
