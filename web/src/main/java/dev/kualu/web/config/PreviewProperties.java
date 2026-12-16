package dev.kualu.web.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

/**
 * In-browser preview of tool artifacts ({@code GET /api/v1/previews/**}): Office
 * files are converted to PDF by a headless LibreOffice ({@code soffice}) and
 * cached on local disk, whichever {@link FileProperties#store()} holds the
 * originals.
 */
@ConfigurationProperties(prefix = "agent.files.preview")
public record PreviewProperties(
        @DefaultValue("true") boolean enabled,
        @DefaultValue("soffice") String soffice,
        @DefaultValue("output/preview-cache") String cacheDir,
        @DefaultValue("90s") Duration timeout,
        @DefaultValue("1") int maxConcurrent,
        @DefaultValue("30s") Duration queueWait,
        @DefaultValue("52428800") long maxInputBytes,
        @DefaultValue("7d") Duration cacheTtl) {

    public PreviewProperties {
        if (soffice == null || soffice.isBlank()) {
            throw new IllegalArgumentException("agent.files.preview.soffice must not be blank");
        }
        if (cacheDir == null || cacheDir.isBlank()) {
            throw new IllegalArgumentException("agent.files.preview.cache-dir must not be blank");
        }
        if (maxConcurrent < 1) {
            throw new IllegalArgumentException("agent.files.preview.max-concurrent must be >= 1");
        }
        if (timeout == null || timeout.isZero() || timeout.isNegative()) {
            throw new IllegalArgumentException("agent.files.preview.timeout must be positive");
        }
        if (maxInputBytes < 1) {
            throw new IllegalArgumentException("agent.files.preview.max-input-bytes must be positive");
        }
    }
}
