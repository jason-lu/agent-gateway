package dev.kualu.web.files;

import java.io.IOException;
import java.nio.file.Path;

/** Turns one Office document into a PDF. Separate from the cache so tests can fake it. */
public interface PdfConverter {

    /**
     * Converts {@code input} and returns the produced PDF. {@code workDir} is a
     * private, empty directory the converter may write to; {@code slot} is the
     * index of the concurrency slot the caller holds (0 until max-concurrent - 1).
     *
     * @throws IOException when the conversion fails or times out
     */
    Path convert(Path input, Path workDir, int slot) throws IOException;
}
