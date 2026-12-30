package dev.kualu.llm.context;

import java.io.IOException;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ProjectInstructionResolverTest {
    private final ProjectInstructionResolver resolver = new ProjectInstructionResolver(
            ProjectInstructionResolver.DEFAULT_NAMES, true, 8192, ContextTriage::estimate);

    @Test void inheritsInOrderAndRefreshesWithoutScanningSiblings() throws IOException {
        var files = new HashMap<>(Map.of("AGENTS.md", "root", "CLAUDE.md", "root",
                "backend/AGENTS.md", "build", "backend/CLAUDE.md", "test", "frontend/AGENT.md", "UI"));
        List<String> reads = new ArrayList<>();
        ProjectInstructionResolver.SandboxReader reader = path -> {
            reads.add(path);
            return Optional.ofNullable(files.get(path));
        };
        var blocks = resolver.resolve(List.of("backend/src", "backend/test"), reader);
        assertEquals(List.of("root", "build", "test"), blocks.stream().map(b -> b.text()).toList());
        assertEquals(12, new HashSet<>(reads).size());
        assertEquals(12, reads.size());
        assertFalse(reads.stream().anyMatch(p -> p.startsWith("frontend")));
        files.remove("backend/CLAUDE.md");
        files.put("backend/AGENTS.md", "updated");
        assertEquals(List.of("root", "updated"), resolver.resolve(List.of("backend"), reader)
                .stream().map(b -> b.text()).toList());
        assertEquals("UI", resolver.resolve(List.of("frontend"), reader).getLast().text());
    }

    @Test void invalidPathsFailBeforeReadsAndFailuresNeverReturnPartialGuidance() {
        for (String path : List.of("../x", "/tmp", "x/../y", "x//y", "x\\y")) {
            assertThrows(IllegalArgumentException.class,
                    () -> resolver.resolve(List.of(path), p -> fail("unexpected read")));
        }
        assertThrows(IOException.class, () -> resolver.resolve(List.of("."), p -> {
            throw new IOException("symlink escape");
        }));
        assertThrows(IOException.class, () -> resolver.resolve(List.of("."), p -> Optional.of("X".repeat(25000))));
    }

    @Test void disabledInheritanceOnlyReadsTheTargetDirectory() throws IOException {
        var local = new ProjectInstructionResolver(List.of("AGENT.md"), false, 100, String::length);
        var blocks = local.resolve(List.of("a/b"), p -> Optional.of(p));
        assertEquals(List.of("a/b/AGENT.md"), blocks.stream().map(b -> b.source()).toList());
    }
}
