package dev.kualu.shellrunner;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.util.Map;

/**
 * Entry point of the sandbox container: serves one user's shell over MCP.
 *
 * <p>The container is the sandbox. This process only runs commands, so it must never be
 * started on the gateway host itself.
 */
public final class ShellRunner {

    private static final Logger log = LoggerFactory.getLogger(ShellRunner.class);
    private static final int MIN_TOKEN_LENGTH = 32;

    private ShellRunner() {
    }

    public static void main(String[] args) throws Exception {
        Map<String, String> env = System.getenv();
        String token = env.getOrDefault("RUNNER_TOKEN", "");
        if (token.length() < MIN_TOKEN_LENGTH) {
            System.err.println("RUNNER_TOKEN must be set to at least " + MIN_TOKEN_LENGTH + " characters");
            System.exit(2);
        }
        ShellTool shell = new ShellTool(
                Path.of(env.getOrDefault("RUNNER_HOME", "/home/agent")),
                Path.of(env.getOrDefault("RUNNER_SCRIPT", "/opt/shell-runner/run-limited.sh")),
                number(env, "RUNNER_DEFAULT_TIMEOUT", 60),
                number(env, "RUNNER_MAX_TIMEOUT", 300),
                number(env, "RUNNER_OUTPUT_LIMIT", 8000));
        RunnerServer server = RunnerServer.start(number(env, "RUNNER_PORT", 8900), token, shell);
        Runtime.getRuntime().addShutdownHook(new Thread(server::close));
        log.info("shell runner listening on port {}", server.port());
        server.await();
    }

    private static int number(Map<String, String> env, String key, int fallback) {
        String value = env.get(key);
        return value == null || value.isBlank() ? fallback : Integer.parseInt(value.trim());
    }
}
