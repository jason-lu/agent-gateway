package dev.kualu.shellrunner;

/** What {@link RunnerServer} publishes as its one MCP tool. */
interface CommandRunner {

    String description();

    int defaultTimeoutSeconds();

    int maxTimeoutSeconds();

    /** @param timeoutSeconds {@code null} for the default; larger values than the maximum are capped */
    String run(String command, Integer timeoutSeconds);
}
