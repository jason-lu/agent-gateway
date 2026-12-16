package dev.kualu.web.files;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Headless LibreOffice: {@code soffice --headless --convert-to pdf}. Each
 * concurrency slot gets its own user profile directory — two soffice processes
 * sharing one profile block on its lock — and reuses it across runs, which
 * keeps later conversions to a couple of seconds.
 */
public final class SofficePdfConverter implements PdfConverter {

    private static final Logger log = LoggerFactory.getLogger(SofficePdfConverter.class);
    private static final int LOG_TAIL_CHARS = 2000;

    private final String soffice;
    private final Path profileRoot;
    private final Duration timeout;

    public SofficePdfConverter(String soffice, Path profileRoot, Duration timeout) {
        this.soffice = soffice;
        this.profileRoot = profileRoot.toAbsolutePath().normalize();
        this.timeout = timeout;
    }

    @Override
    public Path convert(Path input, Path workDir, int slot) throws IOException {
        Path profile = profileRoot.resolve("slot-" + slot);
        Files.createDirectories(profile);
        Path outDir = Files.createDirectories(workDir.resolve("out"));
        Path processLog = workDir.resolve("soffice.log");
        List<String> command = List.of(
                soffice,
                "-env:UserInstallation=" + profile.toUri(),
                "--headless", "--norestore", "--nologo", "--nolockcheck", "--nodefault",
                "--convert-to", "pdf",
                "--outdir", outDir.toString(),
                input.toAbsolutePath().toString());
        Process process = new ProcessBuilder(command)
                .redirectErrorStream(true)
                .redirectOutput(processLog.toFile())
                .start();
        boolean finished;
        try {
            finished = process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            kill(process);
            throw new IOException("conversion interrupted", e);
        }
        if (!finished) {
            kill(process);
            throw new IOException("conversion timed out after " + timeout.toSeconds() + "s");
        }
        String name = input.getFileName().toString();
        int dot = name.lastIndexOf('.');
        Path pdf = outDir.resolve((dot < 0 ? name : name.substring(0, dot)) + ".pdf");
        if (process.exitValue() != 0 || !Files.isRegularFile(pdf) || Files.size(pdf) == 0) {
            String tail = tail(processLog);
            log.warn("soffice conversion failed: exit={} output={}", process.exitValue(), tail);
            throw new IOException("conversion failed (exit " + process.exitValue() + ")");
        }
        return pdf;
    }

    private static void kill(Process process) {
        process.descendants().forEach(ProcessHandle::destroyForcibly);
        process.destroyForcibly();
    }

    private static String tail(Path file) {
        try {
            String text = Files.readString(file, StandardCharsets.UTF_8);
            return text.length() <= LOG_TAIL_CHARS ? text.strip() : text.substring(text.length() - LOG_TAIL_CHARS).strip();
        } catch (IOException e) {
            return "<no output>";
        }
    }
}
