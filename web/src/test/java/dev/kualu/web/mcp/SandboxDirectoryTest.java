package dev.kualu.web.mcp;

import dev.kualu.web.mcp.SandboxDirectory.Action;
import dev.kualu.web.mcp.SandboxDirectory.State;
import dev.kualu.web.mcp.SandboxDirectory.Status;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What a user sees of their sandbox, from the files {@code sandbox.sh} writes. */
class SandboxDirectoryTest {

    /** {@code printf %s ada | sha256sum | cut -c1-16}, as sandbox.sh computes it. */
    private static final String ADA = "fdee430d40bd57de";

    @TempDir
    Path dir;
    private Path requests;
    private SandboxDirectory sandboxes;

    @BeforeEach
    void setUp() throws IOException {
        requests = Files.createDirectory(dir.resolve("requests"));
        sandboxes = SandboxDirectory.of(dir.resolve("users.json").toString(), requests.toString());
        users();
        status("{\"max\": 2, \"busy\": [], \"errors\": {}, \"files\": []}");
    }

    private void users(String... names) throws IOException {
        Files.writeString(dir.resolve("users.json"), Stream.of(names)
                .map(name -> "\"" + name + "\": {\"port\": 8901, \"token\": \"t\"}")
                .collect(java.util.stream.Collectors.joining(",", "{", "}")));
    }

    private void status(String json) throws IOException {
        Files.writeString(dir.resolve("status.json"), json);
    }

    @Test
    void onOffAndFull() throws IOException {
        assertEquals(new Status(State.OFF, false, false, null), sandboxes.status("ada"));
        users("ada", "bob");
        assertEquals(new Status(State.ON, false, false, null), sandboxes.status("ada"));
        assertEquals(new Status(State.OFF, true, false, null), sandboxes.status("eve"));
    }

    @Test
    void aRequestIsPendingUntilTheServerSideIsDone() throws IOException {
        sandboxes.request("ada", Action.ON);

        Path file = requests.resolve(ADA + ".json");
        assertEquals("{\"user\":\"ada\",\"action\":\"on\"}", Files.readString(file));
        try (Stream<Path> all = Files.list(requests)) {
            assertEquals(List.of(file), all.toList());
        }
        assertEquals(State.PENDING, sandboxes.status("ada").state());
        assertEquals(State.OFF, sandboxes.status("bob").state());

        // The server side took the request and works on it.
        status("{\"max\": 2, \"busy\": [\"" + ADA + "\"], \"errors\": {}, \"files\": []}");
        Files.delete(file);
        assertEquals(State.PENDING, sandboxes.status("ada").state());

        users("ada");
        status("{\"max\": 2, \"busy\": [], \"errors\": {}, \"files\": [\"" + ADA + "\"]}");
        assertEquals(new Status(State.ON, false, true, null), sandboxes.status("ada"));
    }

    @Test
    void aFailedRequestSaysWhy() throws IOException {
        status("{\"max\": 2, \"busy\": [], \"errors\": {\"" + ADA + "\": \"disk\"}, \"files\": []}");
        assertEquals("disk", sandboxes.status("ada").error());
        assertEquals(null, sandboxes.status("bob").error());
    }

    @Test
    void aRequestNobodyPicksUpTimesOut() throws IOException {
        sandboxes.request("ada", Action.ON);
        Files.setLastModifiedTime(requests.resolve(ADA + ".json"),
                FileTime.from(Instant.now().minusSeconds(180)));
        assertEquals(new Status(State.OFF, false, false, "timeout"), sandboxes.status("ada"));

        // In a long queue it is still in progress.
        status("{\"max\": 2, \"busy\": [\"" + ADA + "\"], \"errors\": {}, \"files\": []}");
        assertEquals(State.PENDING, sandboxes.status("ada").state());
    }

    @Test
    void withoutARequestsDirectoryOnlyTheOperatorDecides() {
        assertTrue(sandboxes.selfService());
        assertFalse(SandboxDirectory.of(dir.resolve("users.json").toString()).selfService());
        assertFalse(SandboxDirectory.of("", requests.toString()).selfService());
    }
}
