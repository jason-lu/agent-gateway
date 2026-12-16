package dev.kualu.web.files;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * PDF previews of Office artifacts. Converted PDFs are cached on local disk,
 * keyed by artifact name and size (tools write a new name per generated file,
 * and a rewrite under the same name almost always changes the size). The same
 * artifact is converted at most once at a time; distinct ones share
 * {@code maxConcurrent} converter slots and wait up to {@code queueWait} for one.
 */
public final class ArtifactPreviewService {

    private static final Logger log = LoggerFactory.getLogger(ArtifactPreviewService.class);

    /** Office formats LibreOffice converts well; PDFs are served as-is by the controller. */
    public static final Set<String> CONVERTIBLE = Set.of(
            "docx", "doc", "xlsx", "xls", "pptx", "ppt", "odt", "ods", "odp", "rtf");

    private final ArtifactStore store;
    private final PdfConverter converter;
    private final Path cacheDir;
    private final Path workRoot;
    private final long maxInputBytes;
    private final Duration queueWait;
    private final Duration cacheTtl;
    private final Clock clock;
    private final BlockingQueue<Integer> slots;
    private final ConcurrentHashMap<String, Object> inFlight = new ConcurrentHashMap<>();

    public ArtifactPreviewService(ArtifactStore store, PdfConverter converter, Path cacheDir,
                                  int maxConcurrent, Duration queueWait, long maxInputBytes,
                                  Duration cacheTtl, Clock clock) {
        this.store = store;
        this.converter = converter;
        this.cacheDir = cacheDir.toAbsolutePath().normalize();
        this.workRoot = this.cacheDir.resolve("work");
        this.maxInputBytes = maxInputBytes;
        this.queueWait = queueWait;
        this.cacheTtl = cacheTtl;
        this.clock = clock;
        this.slots = new ArrayBlockingQueue<>(maxConcurrent);
        for (int i = 0; i < maxConcurrent; i++) {
            slots.add(i);
        }
    }

    /** @return lower-case extension of a file name, or "" */
    public static String extension(String fileName) {
        int dot = fileName.lastIndexOf('.');
        return dot < 0 ? "" : fileName.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    /**
     * @param name a name already validated by {@link ArtifactNames#normalize}
     * @return the cached PDF for this artifact, converting it first if needed
     * @throws NoSuchFileException when the artifact does not exist
     * @throws PreviewException    when the type is unsupported, the file too large,
     *                             no converter slot frees up, or conversion fails
     */
    public Path pdfFor(String name) throws IOException {
        String ext = extension(ArtifactNames.fileName(name));
        if (!CONVERTIBLE.contains(ext)) {
            throw new PreviewException(PreviewException.Reason.UNSUPPORTED, "no preview for ." + ext + " files");
        }
        if (!store.exists(name)) {
            throw new NoSuchFileException(name);
        }
        long size = store.size(name);
        if (size > maxInputBytes) {
            throw new PreviewException(PreviewException.Reason.TOO_LARGE,
                    "file is too large to preview (" + size + " bytes)");
        }
        String key = cacheKey(name, size);
        Path cached = cacheDir.resolve(key + ".pdf");
        if (Files.isRegularFile(cached)) {
            return cached;
        }
        Object lock = inFlight.computeIfAbsent(key, k -> new Object());
        try {
            synchronized (lock) {
                if (Files.isRegularFile(cached)) {
                    return cached;
                }
                convertInto(name, ext, cached);
                return cached;
            }
        } finally {
            inFlight.remove(key, lock);
        }
    }

    private void convertInto(String name, String ext, Path cached) throws IOException {
        Integer slot;
        try {
            slot = slots.poll(queueWait.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new PreviewException(PreviewException.Reason.BUSY, "interrupted while waiting for a converter");
        }
        if (slot == null) {
            throw new PreviewException(PreviewException.Reason.BUSY, "preview converter is busy, try again shortly");
        }
        Path work = workRoot.resolve(UUID.randomUUID().toString());
        long started = System.nanoTime();
        try {
            Files.createDirectories(work);
            Path input = work.resolve("input." + ext);
            try (InputStream in = store.open(name)) {
                Files.copy(in, input);
            }
            Path pdf;
            try {
                pdf = converter.convert(input, work, slot);
            } catch (IOException e) {
                throw new PreviewException(PreviewException.Reason.FAILED, e.getMessage(), e);
            }
            Path staged = cacheDir.resolve(cached.getFileName() + "." + UUID.randomUUID() + ".tmp");
            Files.move(pdf, staged);
            try {
                Files.move(staged, cached, StandardCopyOption.ATOMIC_MOVE);
            } catch (FileAlreadyExistsException e) {
                Files.deleteIfExists(staged);
            }
            log.info("preview converted: name={} ms={} pdfBytes={}", name,
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started), Files.size(cached));
        } finally {
            slots.add(slot);
            deleteTree(work);
        }
        evictExpired();
    }

    /** Drops cached PDFs older than the TTL. Cheap enough to run after each conversion. */
    void evictExpired() {
        FileTime cutoff = FileTime.from(clock.instant().minus(cacheTtl));
        try (Stream<Path> files = Files.list(cacheDir)) {
            files.filter(p -> p.getFileName().toString().endsWith(".pdf"))
                    .filter(p -> {
                        try {
                            return Files.getLastModifiedTime(p).compareTo(cutoff) < 0;
                        } catch (IOException e) {
                            return false;
                        }
                    })
                    .forEach(p -> {
                        try {
                            Files.deleteIfExists(p);
                        } catch (IOException e) {
                            log.debug("could not evict {}", p, e);
                        }
                    });
        } catch (IOException | UncheckedIOException e) {
            log.debug("preview cache eviction skipped", e);
        }
    }

    private static String cacheKey(String name, long size) {
        try {
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            byte[] digest = sha.digest((name + "\u0000" + size).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest, 0, 16);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void deleteTree(Path dir) {
        if (!Files.exists(dir)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException e) {
                    log.debug("could not delete {}", p, e);
                }
            });
        } catch (IOException | UncheckedIOException e) {
            log.debug("could not clean {}", dir, e);
        }
    }

    /** Why a preview could not be produced; the controller maps it to a status code. */
    public static final class PreviewException extends IOException {

        public enum Reason { UNSUPPORTED, TOO_LARGE, BUSY, FAILED }

        private final Reason reason;

        public PreviewException(Reason reason, String message) {
            super(message);
            this.reason = reason;
        }

        public PreviewException(Reason reason, String message, Throwable cause) {
            super(message, cause);
            this.reason = reason;
        }

        public Reason reason() {
            return reason;
        }
    }
}
