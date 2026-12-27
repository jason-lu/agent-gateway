package dev.kualu.shellrunner;

import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.tool.coding.ShellCommandTool;

import java.nio.file.Path;
import java.util.stream.Collectors;

/**
 * AgentScope's {@link ShellCommandTool} plus what it lacks: a cap on the output and an end to
 * every started process on timeout. Both live in {@code run-limited.sh}.
 */
final class ShellTool implements CommandRunner {

    /** Lets the script's own timeout act first, including its 5 s before SIGKILL. */
    private static final int GRACE_SECONDS = 10;

    private final ShellCommandTool shell;
    private final Path script;
    private final int defaultTimeout;
    private final int maxTimeout;
    private final int outputLimit;

    ShellTool(Path home, Path script, int defaultTimeout, int maxTimeout, int outputLimit) {
        // No whitelist: whatever the container allows is allowed.
        this.shell = new ShellCommandTool(home.toString(), null, null);
        this.script = script;
        this.defaultTimeout = Math.min(defaultTimeout, maxTimeout);
        this.maxTimeout = maxTimeout;
        this.outputLimit = outputLimit;
    }

    @Override
    public String description() {
        return "Runs a bash command in the user's own sandbox (a Linux container) and returns its exit code"
                + " and combined output. Starts in the home directory. Files there persist, and so does software"
                + " installed there (pip install, npm install -g). There is no root and no apt."
                + " Start servers and other background processes with: nohup CMD >FILE 2>&1 &."
                + " Output beyond " + outputLimit + " bytes is cut, so filter long output.";
    }

    @Override
    public int maxTimeoutSeconds() {
        return maxTimeout;
    }

    @Override
    public int defaultTimeoutSeconds() {
        return defaultTimeout;
    }

    @Override
    public String run(String command, Integer timeoutSeconds) {
        int timeout = timeoutSeconds == null || timeoutSeconds < 1
                ? defaultTimeout : Math.min(timeoutSeconds, maxTimeout);
        String wrapped = "exec bash " + quote(script.toString())
                + " " + outputLimit + " " + timeout + " " + quote(command);
        return text(shell.executeShellCommand(wrapped, timeout + GRACE_SECONDS).block());
    }

    private static String text(ToolResultBlock result) {
        return result.getOutput().stream()
                .filter(TextBlock.class::isInstance)
                .map(block -> ((TextBlock) block).getText())
                .collect(Collectors.joining());
    }

    private static String quote(String value) {
        return "'" + value.replace("'", "'\\''") + "'";
    }
}
