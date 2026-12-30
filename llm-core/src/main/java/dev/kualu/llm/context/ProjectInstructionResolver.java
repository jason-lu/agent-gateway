package dev.kualu.llm.context;

import java.io.IOException;
import java.util.*;
import java.util.function.ToIntFunction;

/** Resolve Linux sandbox paths relative to one authorized repository. No host filesystem access. */
public final class ProjectInstructionResolver {
    public static final List<String> DEFAULT_NAMES = List.of("AGENTS.md", "CLAUDE.md", "AGENT.md");

    @FunctionalInterface
    public interface SandboxReader {
        /** Must enforce root containment including symlinks. Empty only for absent files. */
        Optional<String> read(String relativePath) throws IOException;
    }

    public record Guidance(String source, String scope, String text) {
        public String labeled() {
            return "Project guidance (" + source + ", scope " + scope + ")\n" + text;
        }
    }

    private final List<String> names;
    private final boolean inherit;
    private final int maxTokens;
    private final ToIntFunction<String> counter;

    public ProjectInstructionResolver(List<String> names, boolean inherit, int maxTokens,
                                      ToIntFunction<String> counter) {
        this.names = List.copyOf(names);
        if (maxTokens <= 0 || names.isEmpty() || names.stream().anyMatch(name -> !validSegment(name)))
            throw new IllegalArgumentException("Invalid project instruction settings");
        this.inherit = inherit;
        this.maxTokens = maxTokens;
        this.counter = Objects.requireNonNull(counter);
    }

    /** Each call reads a fresh snapshot. Supply containing directories, using "." for the root. */
    public List<Guidance> resolve(Collection<String> directories, SandboxReader reader) throws IOException {
        Set<String> scopes = new TreeSet<>(Comparator.comparingInt((String s) ->
                ".".equals(s) ? -1 : (int) s.chars().filter(c -> c == '/').count()).thenComparing(s -> s));
        for (String directory : directories) {
            if (inherit || ".".equals(directory)) scopes.add(".");
            if (".".equals(directory)) continue;
            String path = "";
            for (String part : directory.split("/", -1)) {
                if (!validSegment(part)) throw new IllegalArgumentException("Invalid sandbox directory");
                path = path.isEmpty() ? part : path + "/" + part;
                if (inherit) scopes.add(path);
            }
            scopes.add(path);
        }
        List<Guidance> result = new ArrayList<>();
        long remaining = maxTokens;
        for (String scope : scopes) {
            Set<String> seen = new HashSet<>();
            for (String name : names) {
                String source = ".".equals(scope) ? name : scope + "/" + name;
                Optional<String> text = reader.read(source);
                if (text.isEmpty() || text.get().isBlank() || !seen.add(text.get())) continue;
                Guidance block = new Guidance(source, scope, text.get());
                int cost = counter.applyAsInt(block.labeled());
                if (cost < 0 || cost > remaining) throw new IOException("Project instruction budget exceeded");
                remaining -= cost;
                result.add(block);
            }
        }
        return List.copyOf(result);
    }

    private static boolean validSegment(String segment) {
        return !segment.isBlank() && !segment.equals(".") && !segment.equals("..")
                && !segment.contains("/") && !segment.contains("\\")
                && segment.chars().noneMatch(Character::isISOControl);
    }
}
