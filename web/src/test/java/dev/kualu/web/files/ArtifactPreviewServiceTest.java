package dev.kualu.web.files;

import dev.kualu.web.files.ArtifactPreviewService.PreviewException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ArtifactPreviewServiceTest {

    private static final Instant NOW = Instant.parse("2026-12-16T12:00:00Z");

    @TempDir
    Path root;

    private Path artifacts;
    private Path cache;
    private final AtomicInteger conversions = new AtomicInteger();

    @BeforeEach
    void setUp() throws IOException {
        artifacts = Files.createDirectories(root.resolve("artifacts"));
        cache = root.resolve("cache");
        Files.createDirectories(artifacts.resolve("reports"));
        Files.writeString(artifacts.resolve("reports/q1.docx"), "docx-bytes");
    }

    private final PdfConverter fake = (input, workDir, slot) -> {
        conversions.incrementAndGet();
        Path pdf = workDir.resolve("out.pdf");
        Files.writeString(pdf, "%PDF " + Files.readString(input));
        return pdf;
    };

    private ArtifactPreviewService service(PdfConverter converter, int maxConcurrent, Duration queueWait) {
        return new ArtifactPreviewService(new LocalArtifactStore(artifacts), converter, cache,
                maxConcurrent, queueWait, 1024, Duration.ofDays(7), Clock.fixed(NOW, ZoneOffset.UTC));
    }

    @Test
    void convertsOnceAndServesFromCache() throws IOException {
        ArtifactPreviewService service = service(fake, 1, Duration.ofSeconds(1));

        Path first = service.pdfFor("reports/q1.docx");
        Path second = service.pdfFor("reports/q1.docx");

        assertThat(first).isEqualTo(second).startsWith(cache.toAbsolutePath());
        assertThat(Files.readString(first, StandardCharsets.UTF_8)).isEqualTo("%PDF docx-bytes");
        assertThat(conversions).hasValue(1);
        assertThat(cache.resolve("work")).isEmptyDirectory();
    }

    @Test
    void reconvertsWhenTheFileSizeChanges() throws IOException {
        ArtifactPreviewService service = service(fake, 1, Duration.ofSeconds(1));
        service.pdfFor("reports/q1.docx");

        Files.writeString(artifacts.resolve("reports/q1.docx"), "a longer rewrite");
        Path pdf = service.pdfFor("reports/q1.docx");

        assertThat(conversions).hasValue(2);
        assertThat(Files.readString(pdf)).isEqualTo("%PDF a longer rewrite");
    }

    @Test
    void rejectsUnsupportedMissingAndOversizedFiles() throws IOException {
        ArtifactPreviewService service = service(fake, 1, Duration.ofSeconds(1));
        Files.writeString(artifacts.resolve("notes.txt"), "text");
        Files.write(artifacts.resolve("big.xlsx"), new byte[2048]);

        assertThatThrownBy(() -> service.pdfFor("notes.txt"))
                .isInstanceOfSatisfying(PreviewException.class,
                        e -> assertThat(e.reason()).isEqualTo(PreviewException.Reason.UNSUPPORTED));
        assertThatThrownBy(() -> service.pdfFor("missing.pptx")).isInstanceOf(NoSuchFileException.class);
        assertThatThrownBy(() -> service.pdfFor("big.xlsx"))
                .isInstanceOfSatisfying(PreviewException.class,
                        e -> assertThat(e.reason()).isEqualTo(PreviewException.Reason.TOO_LARGE));
        assertThat(conversions).hasValue(0);
    }

    @Test
    void converterFailureIsReportedAndNothingIsCached() throws IOException {
        ArtifactPreviewService failing = service((input, workDir, slot) -> {
            throw new IOException("conversion failed (exit 1)");
        }, 1, Duration.ofSeconds(1));

        assertThatThrownBy(() -> failing.pdfFor("reports/q1.docx"))
                .isInstanceOfSatisfying(PreviewException.class,
                        e -> assertThat(e.reason()).isEqualTo(PreviewException.Reason.FAILED));
        assertThat(service(fake, 1, Duration.ofSeconds(1)).pdfFor("reports/q1.docx")).exists();
        assertThat(conversions).hasValue(1);
    }

    @Test
    void busyWhenNoSlotFreesUpInTime() throws Exception {
        Files.writeString(artifacts.resolve("other.pptx"), "pptx");
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ArtifactPreviewService service = service((input, workDir, slot) -> {
            entered.countDown();
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return fake.convert(input, workDir, slot);
        }, 1, Duration.ofMillis(100));

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<Path> slow = pool.submit(() -> service.pdfFor("reports/q1.docx"));
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();

            assertThatThrownBy(() -> service.pdfFor("other.pptx"))
                    .isInstanceOfSatisfying(PreviewException.class,
                            e -> assertThat(e.reason()).isEqualTo(PreviewException.Reason.BUSY));

            release.countDown();
            assertThat(slow.get(5, TimeUnit.SECONDS)).exists();
            assertThat(service.pdfFor("other.pptx")).exists();
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void evictsCachedPdfsOlderThanTheTtl() throws IOException {
        ArtifactPreviewService service = service(fake, 1, Duration.ofSeconds(1));
        Path pdf = service.pdfFor("reports/q1.docx");
        Files.setLastModifiedTime(pdf, FileTime.from(NOW.minus(Duration.ofDays(8))));

        service.evictExpired();

        assertThat(pdf).doesNotExist();
    }
}
