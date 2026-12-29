package dev.kualu.web.mcp;

import com.google.gson.JsonParser;
import dev.kualu.llm.AgentTool;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static dev.kualu.web.mcp.GitHubGitTool.Operation.*;
import static org.junit.jupiter.api.Assertions.*;

class GitHubGitToolTest {
    @TempDir Path home;
    private static final String SECRET = "test-only-credential";
    private static final String COMMIT = "git -c user.name=test -c user.email=test@example.org commit -qm ";

    private String bash(String command) {
        try {
            String bash = java.io.File.separatorChar == '\\' ? "C:/Program Files/Git/bin/bash.exe" : "bash";
            Files.writeString(home.resolve("script"), "set -eo pipefail\n" + command);
            Process process = new ProcessBuilder(bash, "script").directory(home.toFile())
                    .redirectErrorStream(true).start();
            String text = new String(process.getInputStream().readAllBytes());
            assertEquals(0, process.waitFor(), text);
            return text.strip();
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    private final AgentTool shell = new AgentTool() {
        public String name() { return "mcp_sandbox_shell"; }
        public String description() { return ""; }
        public String parametersJson() { return "{}"; }
        public String execute(String args) {
            assertFalse(args.contains(SECRET));
            String command = JsonParser.parseString(args).getAsJsonObject().get("command").getAsString();
            String output = bash("set +e\n(\n" + command + "\n)\necho CODE:$?");
            int i = output.lastIndexOf("CODE:");
            return "<returncode>" + output.substring(i + 5) + "</returncode><stdout>"
                    + output.substring(0, i) + "</stdout><stderr></stderr>";
        }
    };

    @Test void rejectsInvalidInputBeforeCallingShell() {
        var tool = new GitHubGitTool(PUSH, shell, SECRET);
        for (String args : new String[]{"{}", "{\"owner\":\"a\",\"repo\":\"b\"}",
                "{\"owner\":\"a\",\"repo\":\"..\",\"branch\":\"main\"}",
                "{\"owner\":\"a\",\"repo\":\"b\",\"branch\":\"main;echo bad\"}"}) {
            assertTrue(tool.execute(args).startsWith("error:"));
        }
        assertFalse(Files.exists(home.resolve("script")));
    }

    @Test void roundTrip() throws Exception {
        String slug = "alice/demo";
        String remote = home.resolve("remote.git").toString().replace('\\', '/');
        String cd = "cd projects/alice/demo; ";
        bash("git init -q --bare -b main remote.git; git init -q -b main source; cd source; "
                + "head -c 60000 /dev/urandom > binary; git add binary; " + COMMIT
                + "initial; git push -q ../remote.git main");
        var clone = new GitHubGitTool(CLONE, shell, SECRET);
        var pull = new GitHubGitTool(PULL, shell, SECRET);
        var push = new GitHubGitTool(PUSH, shell, SECRET);
        assertTrue(clone.transfer(slug, null, remote).contains("succeeded"));
        assertThrows(RuntimeException.class, () -> clone.transfer(slug, null, remote));
        assertFalse(Files.readString(home.resolve("projects/alice/demo/.git/config")).contains(SECRET));
        bash("cd source; echo change > file; git add file; " + COMMIT + "second; git push -q ../remote.git main");
        bash(cd + "echo dirty >> binary");
        assertThrows(RuntimeException.class, () -> pull.transfer(slug, null, remote));
        assertTrue(bash(cd + "git status --porcelain").contains("binary"));
        bash(cd + "git restore binary");
        assertTrue(pull.transfer(slug, null, remote).contains("succeeded"));
        assertEquals("change", bash(cd + "cat file"));
        bash(cd + "head -c 12000 /dev/urandom >> binary; git add binary; " + COMMIT + "third");
        assertThrows(RuntimeException.class, () -> push.transfer(slug, "other", remote));
        assertTrue(push.transfer(slug, "main", remote).contains("succeeded"));
        assertEquals(bash(cd + "git rev-parse HEAD"), bash("git -C remote.git rev-parse main"));
        assertEquals(bash(cd + "git rev-parse HEAD"), bash(cd + "git rev-parse origin/main"));
        bash("cd source; git pull -q --ff-only ../remote.git main; echo upstream >> file; git add file; "
                + COMMIT + "upstream; git push -q ../remote.git main");
        String upstream = bash("git -C remote.git rev-parse main");
        bash(cd + "echo local >> file; git add file; " + COMMIT + "local");
        assertThrows(RuntimeException.class, () -> push.transfer(slug, "main", remote));
        assertEquals(upstream, bash("git -C remote.git rev-parse main"));
        bash(cd + "git checkout -qb feature/demo");
        assertTrue(push.transfer(slug, "feature/demo", remote).contains("succeeded"));
        assertEquals(bash(cd + "git rev-parse HEAD"), bash("git -C remote.git rev-parse feature/demo"));
    }
}
