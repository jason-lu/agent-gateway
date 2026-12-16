package dev.kualu.web.api;

import dev.kualu.web.files.ArtifactNames;
import dev.kualu.web.files.ArtifactPreviewService;
import dev.kualu.web.files.ArtifactPreviewService.PreviewException;
import dev.kualu.web.files.ArtifactStore;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.InputStreamResource;
import org.springframework.core.io.Resource;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.util.UriUtils;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Duration;

/**
 * Inline PDF previews of tool artifacts: {@code GET /api/v1/previews/<relative-name>}.
 * Same names and auth as {@code /api/v1/files/**}. Office files are converted by
 * {@link ArtifactPreviewService}; PDFs are streamed as they are. Unsupported
 * types are 415, oversized ones 413, a busy converter 503 and a failed
 * conversion 502, so the UI can fall back to a download.
 */
@RestController
@RequestMapping("/api/v1/previews")
public class FilePreviewController {

    private static final String PREFIX = "/api/v1/previews/";
    private static final CacheControl CACHE = CacheControl.maxAge(Duration.ofHours(1)).cachePrivate();

    private final ArtifactStore store;
    private final ObjectProvider<ArtifactPreviewService> previews;

    public FilePreviewController(ArtifactStore store, ObjectProvider<ArtifactPreviewService> previews) {
        this.store = store;
        this.previews = previews;
    }

    @GetMapping("/**")
    public ResponseEntity<Resource> preview(HttpServletRequest request) {
        String uri = request.getRequestURI();
        if (!uri.startsWith(PREFIX) || uri.length() == PREFIX.length()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "not found");
        }
        String name;
        try {
            name = ArtifactNames.normalize(UriUtils.decode(uri.substring(PREFIX.length()), StandardCharsets.UTF_8));
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        }
        String fileName = ArtifactNames.fileName(name);
        String ext = ArtifactPreviewService.extension(fileName);
        try {
            if ("pdf".equals(ext)) {
                return passThrough(name, fileName);
            }
            ArtifactPreviewService service = previews.getIfAvailable();
            if (service == null) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, "previews are disabled");
            }
            Path pdf = service.pdfFor(name);
            return pdfResponse(stem(fileName) + ".pdf", Files.size(pdf), new FileSystemResource(pdf));
        } catch (PreviewException e) {
            HttpStatus status = switch (e.reason()) {
                case UNSUPPORTED -> HttpStatus.UNSUPPORTED_MEDIA_TYPE;
                case TOO_LARGE -> HttpStatus.CONTENT_TOO_LARGE;
                case BUSY -> HttpStatus.SERVICE_UNAVAILABLE;
                case FAILED -> HttpStatus.BAD_GATEWAY;
            };
            throw new ResponseStatusException(status, e.getMessage());
        } catch (NoSuchFileException e) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "not found");
        } catch (IOException e) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "not found");
        }
    }

    private ResponseEntity<Resource> passThrough(String name, String fileName) throws IOException {
        if (!store.exists(name)) {
            throw new NoSuchFileException(name);
        }
        return pdfResponse(fileName, store.size(name), new InputStreamResource(store.open(name)));
    }

    private static ResponseEntity<Resource> pdfResponse(String fileName, long size, Resource body) {
        ContentDisposition disposition = ContentDisposition.inline()
                .filename(fileName, StandardCharsets.UTF_8)
                .build();
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_PDF)
                .contentLength(size)
                .cacheControl(CACHE)
                .header(HttpHeaders.CONTENT_DISPOSITION, disposition.toString())
                .body(body);
    }

    private static String stem(String fileName) {
        int dot = fileName.lastIndexOf('.');
        return dot < 0 ? fileName : fileName.substring(0, dot);
    }
}
