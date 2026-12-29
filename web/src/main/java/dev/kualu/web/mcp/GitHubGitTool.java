package dev.kualu.web.mcp;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.kualu.llm.AgentTool;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static java.nio.charset.StandardCharsets.UTF_8;

/** GitHub credentials live only in gateway-side network Git processes. No host checkout. */
final class GitHubGitTool implements AgentTool {
    enum Operation { CLONE, PULL, PUSH }

    private static final long MAX_BYTES = 64L * 1024 * 1024;
    private final Operation operation;
    private final AgentTool shell;
    private final String token;

    GitHubGitTool(Operation operation, AgentTool shell, String token) {
        this.operation = operation;
        this.shell = shell;
        this.token = token;
    }

    @Override public String name() {
        return "mcp_sandbox_github_" + operation.name().toLowerCase(Locale.ROOT);
    }

    @Override public String description() {
        return switch (operation) {
            case CLONE -> "Clone one GitHub branch (default if omitted) into ~/projects/<owner>/<repo>. Never overwrites.";
            case PULL -> "Fast-forward the clean current branch from GitHub. Optional branch must match checkout.";
            case PUSH -> "Publish the current committed branch to GitHub without force. Requires explicit user request and branch.";
        };
    }

    @Override public String parametersJson() {
        return """
                {"type":"object","additionalProperties":false,"properties":{
                  "owner":{"type":"string"},"repo":{"type":"string"},"branch":{"type":"string"}},
                  "required":["owner","repo"%s]}
                """.formatted(operation == Operation.PUSH ? ",\"branch\"" : "");
    }

    @Override public String execute(String json) {
        try {
            JsonObject args = JsonParser.parseString(json).getAsJsonObject();
            String owner = args.get("owner").getAsString();
            String repo = args.get("repo").getAsString();
            String branch = args.has("branch") ? args.get("branch").getAsString() : null;
            if (!owner.matches("[a-zA-Z0-9][a-zA-Z0-9-]{0,99}") || !repo.matches("[a-zA-Z0-9._-]{1,100}")
                    || repo.equals(".") || repo.equals("..") || repo.endsWith(".git")
                    || (branch != null && !validBranch(branch)) || (operation == Operation.PUSH && branch == null)) {
                return "error: invalid GitHub owner, repo or branch";
            }
            String slug = owner + "/" + repo;
            return transfer(slug, branch, "https://github.com/" + slug + ".git");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "error: Git operation interrupted; check branch status before retrying";
        } catch (IOException e) {
            return "error: Git transfer failed; check gateway Git installation, storage and sandbox availability";
        } catch (Failure e) {
            return "error: " + e.getMessage();
        } catch (RuntimeException e) {
            return "error: invalid Git arguments or sandbox unavailable";
        }
    }

    private static boolean validBranch(String value) {
        return value.matches("[a-zA-Z0-9_][a-zA-Z0-9_./-]{0,199}") && !value.contains("..")
                && !value.contains("//") && !value.contains("/.") && !value.endsWith("/")
                && !value.endsWith(".") && !value.endsWith(".lock") && !value.equals("HEAD");
    }

    // remote is constructed by execute, never taken from the sandbox or model.
    String transfer(String slug, String branch, String remote) throws IOException, InterruptedException {
        String dir = "projects/" + slug;
        String bundle = "$PWD/.transfer-" + UUID.randomUUID() + ".bundle";
        String prefix = "b=\"" + bundle + "\"; ";
        String checkout = "test ! -L " + dir + " && test -d " + dir + "/.git || exit 1; cd " + dir
                + "; test \"$(git config --get remote.origin.url)\" = '" + remote + "'; ";
        String parent = dir.substring(0, dir.lastIndexOf('/'));
        run("test ! -L projects; test ! -L " + parent + "; mkdir -p " + parent,
                "invalid project parent");
        if (operation == Operation.CLONE) {
            run("test ! -e " + dir + "; test ! -L " + dir, "checkout exists; reuse it or pull");
        } else {
            String current = run(checkout + "git symbolic-ref --short HEAD", "check repository, origin and branch");
            if (!validBranch(current) || (branch != null && !branch.equals(current))) {
                throw new Failure("current branch differs or is unsupported");
            }
            branch = current;
        }
        Path temp = Files.createTempDirectory("gateway-git-");
        try {
            git(temp, false, "init", "--bare", "--quiet");
            if (branch == null) {
                String head = git(temp, true, "ls-remote", "--symref", remote, "HEAD");
                String first = head.lines().findFirst().orElse("");
                if (!first.startsWith("ref: refs/heads/") || !first.endsWith("\tHEAD")) {
                    throw new Failure("no default branch; check for an empty repository");
                }
                branch = first.substring("ref: refs/heads/".length(), first.indexOf('\t'));
                if (!validBranch(branch)) throw new Failure("unsupported default branch");
            }
            String ref = "refs/heads/" + branch;
            Path file = temp.resolve("transfer.bundle");
            if (operation == Operation.PUSH) {
                String tip = git(temp, true, "ls-remote", "--refs", remote, ref).split("\\s+")[0];
                String exclude = "";
                if (!tip.isEmpty()) {
                    if (!tip.matches("[a-f0-9]{40}")) throw new Failure("unexpected remote ref");
                    git(temp, true, "fetch", "--no-tags", remote, ref + ":refs/remotes/base");
                    exclude = " ^" + tip;
                    if (tip.equals(run(checkout + "git rev-parse HEAD", "missing commit"))) return "Already up to date";
                    run(checkout + "git merge-base --is-ancestor " + tip + " HEAD", "pull first; remote is ahead or diverged");
                }
                String size = run(prefix + checkout + "test \"$(git symbolic-ref HEAD)\" = " + ref
                        + "; git bundle create \"$b\" " + ref + exclude
                        + "; wc -c < \"$b\"", "cannot bundle local commits");
                receive(prefix, file, Long.parseLong(size));
                git(temp, false, "fetch", "--no-tags", file.toString(), ref + ":" + ref);
                git(temp, true, "push", remote, ref + ":" + ref);
                String published = git(temp, false, "rev-parse", ref);
                try {
                    run(checkout + "git update-ref refs/remotes/origin/" + branch + " " + published,
                            "tracking ref update failed");
                } catch (RuntimeException ignored) {
                    return "Push succeeded, but the sandbox origin tracking ref could not be updated";
                }
            } else {
                git(temp, true, "fetch", "--no-tags", remote, ref + ":" + ref);
                String exclude = "";
                if (operation == Operation.PULL) {
                    String base = run(checkout + "git rev-parse HEAD", "missing local commit");
                    if (!base.matches("[a-f0-9]{40}")) throw new Failure("invalid local commit");
                    if (base.equals(git(temp, false, "rev-parse", ref))) return "Already up to date";
                    git(temp, false, "merge-base", "--is-ancestor", base, ref);
                    exclude = "^" + base;
                }
                if (exclude.isEmpty()) git(temp, false, "bundle", "create", file.toString(), ref);
                else git(temp, false, "bundle", "create", file.toString(), ref, exclude);
                send(prefix, file);
                if (operation == Operation.CLONE) {
                    run(prefix + "git clone -q -b " + branch + " \"$b\" " + dir
                            + "; git -C " + dir + " remote set-url origin '" + remote + "'", "sandbox clone failed");
                } else {
                    run(prefix + checkout + "test \"$(git symbolic-ref HEAD)\" = " + ref
                            + "; state=$(git status --porcelain); test -z \"$state\"; git fetch -q \"$b\" " + ref
                            + "; git merge --ff-only -q FETCH_HEAD; git update-ref refs/remotes/origin/" + branch + " HEAD",
                            "pull requires clean working tree and fast-forward");
                }
            }
            return operation + " succeeded: /home/agent/" + dir + " (" + branch + ")";
        } finally {
            try { run(prefix + "rm -f -- \"$b\"", "cleanup failed"); } catch (RuntimeException ignored) { }
            try (var files = Files.walk(temp)) {
                for (Path path : files.sorted(Comparator.reverseOrder()).toList()) {
                    // Git for Windows marks pack files read-only.
                    if (java.io.File.separatorChar == '\\') path.toFile().setWritable(true);
                    Files.deleteIfExists(path);
                }
            }
        }
    }

    // Stay below Linux's single-argument limit and the runner's 8000-byte response limit.
    private void send(String prefix, Path file) throws IOException {
        checkSize(Files.size(file));
        try (var in = Files.newInputStream(file)) {
            for (byte[] bytes; (bytes = in.readNBytes(48 * 1024)).length > 0;) {
                String data = Base64.getEncoder().encodeToString(bytes);
                run(prefix + "printf %s " + data + " | base64 -d >> \"$b\"", "sandbox bundle write failed");
            }
        }
    }

    private void receive(String prefix, Path file, long size) throws IOException {
        checkSize(size);
        try (var out = Files.newOutputStream(file)) {
            for (long offset = 0; offset < size; offset += 5400) {
                String data = run(prefix + "dd if=\"$b\" bs=5400 skip=" + offset / 5400
                        + " count=1 status=none | base64 -w0", "sandbox bundle read failed");
                byte[] bytes = Base64.getDecoder().decode(data);
                if (bytes.length != Math.min(5400, size - offset)) throw new Failure("incomplete bundle");
                out.write(bytes);
            }
        }
    }

    private static void checkSize(long size) {
        if (size < 1 || size > MAX_BYTES) throw new Failure("bundle must be nonempty and at most 64 MiB");
    }

    private String run(String command, String error) {
        JsonObject args = new JsonObject();
        args.addProperty("command", "set -eo pipefail; " + command);
        args.addProperty("timeout_seconds", 120);
        String result = shell.execute(args.toString());
        String start = "<returncode>0</returncode><stdout>";
        int end = result.indexOf("</stdout>");
        if (!result.startsWith(start) || end < start.length()) throw new Failure(error);
        return result.substring(start.length(), end).strip();
    }

    private String git(Path dir, boolean network, String... args) throws IOException, InterruptedException {
        List<String> cmd = new ArrayList<>(List.of("git", "-c", "http.followRedirects=false",
                "-c", "fetch.fsckObjects=true", "-c", "credential.helper="));
        cmd.addAll(List.of(args));
        Path output = dir.resolve("command.output");
        ProcessBuilder builder = new ProcessBuilder(cmd).directory(dir.toFile())
                .redirectOutput(output.toFile()).redirectError(ProcessBuilder.Redirect.DISCARD);
        var env = builder.environment();
        env.keySet().removeIf(k -> !List.of("PATH", "SYSTEMROOT", "TEMP", "TMP").contains(k.toUpperCase(Locale.ROOT)));
        env.put("GIT_CONFIG_NOSYSTEM", "1");
        env.put("GIT_CONFIG_GLOBAL", dir.resolve("no-global-config").toString());
        env.put("GIT_TERMINAL_PROMPT", "0");
        if (network) {
            env.put("GIT_CONFIG_COUNT", "1");
            env.put("GIT_CONFIG_KEY_0", "http.https://github.com/.extraheader");
            env.put("GIT_CONFIG_VALUE_0", "Authorization: Basic " + Base64.getEncoder()
                    .encodeToString(("x-access-token:" + token).getBytes(UTF_8)));
        }
        Process process = builder.start();
        try {
            if (!process.waitFor(120, TimeUnit.SECONDS)) throw new Failure("gateway Git timed out");
            if (process.exitValue() != 0) {
                throw new Failure("Git " + args[0] + " failed; check access, branch and fast-forward status");
            }
            return Files.readString(output).strip();
        } finally {
            if (process.isAlive()) {
                process.descendants().forEach(ProcessHandle::destroyForcibly);
                process.destroyForcibly();
            }
        }
    }

    private static final class Failure extends RuntimeException {
        Failure(String message) { super(message); }
    }
}
