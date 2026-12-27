package dev.kualu.shellrunner;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Real commands through ShellCommandTool and run-limited.sh. Linux only, like the container. */
@EnabledOnOs(OS.LINUX)
class ShellToolTest {

    @TempDir
    Path home;

    private ShellTool shell;

    @BeforeEach
    void setUp() {
        // Relative to the module directory, where Gradle runs tests.
        shell = new ShellTool(home, Path.of("docker/run-limited.sh").toAbsolutePath(), 20, 30, 100);
    }

    @Test
    void returnsExitCodeAndCombinedOutputFromTheHomeDirectory() {
        assertEquals("<returncode>3</returncode><stdout>" + home + "\nit's \"fine\" $HOME\noops</stdout><stderr></stderr>",
                shell.run("pwd; echo 'it'\\''s \"fine\" $HOME'; echo oops >&2; exit 3", null));
    }

    @Test
    void filesStayBetweenCalls() {
        shell.run("echo kept > note.txt", null);
        assertTrue(shell.run("cat note.txt", null).contains("kept"));
    }

    @Test
    void cutsLongOutputButLetsTheCommandFinish() {
        String result = shell.run("head -c 5000000 /dev/zero | tr '\\0' x; touch done", null);
        assertTrue(result.startsWith("<returncode>0<"), result);
        assertTrue(result.contains("[output cut: 4999900 more bytes]"), result);
        assertTrue(result.length() < 300, result);
        assertTrue(Files.exists(home.resolve("done")));
    }

    @Test
    void aTimeoutKeepsTheOutputAndEndsDetachedProcesses() throws Exception {
        String result = shell.run("echo started; (sleep 3; touch child) & "
                + "setsid bash -c 'sleep 3; touch detached' & wait", 1);
        assertEquals("<returncode>124</returncode><stdout>started\n\n[stopped after 1 seconds]</stdout>"
                + "<stderr></stderr>", result);
        Thread.sleep(4000);
        assertTrue(Files.notExists(home.resolve("child")));
        assertTrue(Files.notExists(home.resolve("detached")));
    }

    @Test
    void aCommandThatIgnoresTheSignalIsKilled() {
        String result = shell.run("trap '' TERM; echo stubborn; while :; do sleep 1; done", 1);
        assertTrue(result.startsWith("<returncode>137<"), result);
        assertTrue(result.contains("stubborn"), result);
    }

    @Test
    void aBackgroundProcessHoldingTheOutputDoesNotBlockTheCallAndLivesOn() throws Exception {
        long started = System.nanoTime();
        String result = shell.run("(sleep 4; echo late; touch alive) & echo up", null);
        assertTrue(result.startsWith("<returncode>0<"), result);
        assertTrue(result.contains("up"), result);
        assertTrue(System.nanoTime() - started < 3_000_000_000L);
        Thread.sleep(5000);
        assertTrue(Files.exists(home.resolve("alive")));
    }
}
