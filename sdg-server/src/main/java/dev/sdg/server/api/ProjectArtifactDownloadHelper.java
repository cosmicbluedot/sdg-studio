package dev.sdg.server.api;

import dev.sdg.exporters.parquet.ByteRangeSource;
import dev.sdg.exporters.parquet.ParquetPreviewReader;
import dev.sdg.server.ApiDtos;
import dev.sdg.server.GenerationJobService;
import dev.sdg.server.storage.ArtifactStore;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.InputStreamResource;
import org.springframework.core.io.Resource;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * Package-private helper for bounded HTTP Range artifact previews and full artifact downloads.
 */
final class ProjectArtifactDownloadHelper {

    static final int MAX_PREVIEW_BYTES = 1_048_576;

    private ProjectArtifactDownloadHelper() {}

    static ResponseEntity<Resource> downloadArtifact(
            GenerationJobService jobService,
            String runId,
            Integer maxBytes,
            HttpServletRequest request
    ) throws IOException {
        String prefix = "/api/v1/runs/" + runId + "/files/";
        String uri = request.getRequestURI();
        int idx = uri.indexOf(prefix);
        String relPath = idx >= 0 ? uri.substring(idx + prefix.length()) : "";

        if (maxBytes != null) {
            int limit = Math.max(1, Math.min(maxBytes, MAX_PREVIEW_BYTES));
            try (ArtifactStore.ArtifactStream artifact = jobService.openArtifactRange(runId, relPath, 0L, limit)) {
                MediaType mediaType = resolveArtifactMediaType(artifact.filename());
                byte[] raw = artifact.inputStream().readNBytes(limit + 1);
                boolean truncated = raw.length > limit;
                int previewLen = truncated ? trimIncompleteUtf8Tail(raw, limit) : raw.length;
                long totalBytes = artifact.totalLength() >= 0 ? artifact.totalLength() : artifact.contentLength();
                ResponseEntity.BodyBuilder builder = ResponseEntity.ok()
                        .header(HttpHeaders.CONTENT_DISPOSITION, "inline; filename=\"" + artifact.filename() + "\"")
                        .header("X-SDG-Truncated", String.valueOf(truncated))
                        .cacheControl(CacheControl.noStore())
                        .contentType(mediaType)
                        .contentLength(previewLen);
                if (totalBytes >= 0) {
                    builder.header("X-SDG-Total-Bytes", String.valueOf(totalBytes));
                }
                return builder.body(new ByteArrayResource(Arrays.copyOf(raw, previewLen)));
            }
        }

        ArtifactStore.ArtifactStream artifact = jobService.openArtifact(runId, relPath);
        try {
            MediaType mediaType = resolveArtifactMediaType(artifact.filename());
            ResponseEntity.BodyBuilder builder = ResponseEntity.ok()
                    .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + artifact.filename() + "\"")
                    .contentType(mediaType);
            if (artifact.contentLength() >= 0) {
                builder.contentLength(artifact.contentLength());
            }
            InputStream stream = artifact.inputStream();
            return builder.body(new InputStreamResource(stream));
        } catch (RuntimeException | Error ex) {
            try {
                artifact.close();
            } catch (IOException suppressed) {
                ex.addSuppressed(suppressed);
            }
            throw ex;
        }
    }

    static ApiDtos.ParquetPreviewResponse previewParquet(
            GenerationJobService jobService,
            String runId,
            String file,
            int limit
    ) throws IOException {
        if (file == null || file.isBlank()) {
            throw new IllegalArgumentException("Parquet file path must not be blank");
        }
        String normalized = file.trim();
        if (!normalized.toLowerCase(Locale.ROOT).endsWith(".parquet")) {
            throw new IllegalArgumentException("Artifact is not a .parquet file: " + normalized);
        }
        ArtifactStore.ArtifactMetadata meta = jobService.statArtifact(runId, normalized);
        ByteRangeSource source = new ByteRangeSource() {
            @Override
            public long length() {
                return meta.totalLength();
            }

            @Override
            public InputStream openRange(long startInclusive, long endInclusive) throws IOException {
                return jobService.openArtifactRange(runId, normalized, startInclusive, endInclusive).inputStream();
            }
        };
        ParquetPreviewReader.ParquetPreviewData data = ParquetPreviewReader.readPreview(source, normalized, limit);
        List<ApiDtos.ParquetColumnSchema> cols = data.schema().stream()
                .map(c -> new ApiDtos.ParquetColumnSchema(c.name(), c.type(), c.nullable()))
                .toList();
        return new ApiDtos.ParquetPreviewResponse(
                runId, data.path(), data.totalRows(), data.rowGroupCount(), data.codec(), cols, data.rows());
    }

    static MediaType resolveArtifactMediaType(String filename) {
        String lower = filename == null ? "" : filename.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".sql") || lower.endsWith(".txt") || lower.endsWith(".log")
                || lower.endsWith(".sh") || lower.endsWith(".ctl") || lower.endsWith(".bat")) {
            return MediaType.parseMediaType("text/plain;charset=UTF-8");
        }
        if (lower.endsWith(".csv")) return MediaType.parseMediaType("text/csv;charset=UTF-8");
        if (lower.endsWith(".json")) return MediaType.APPLICATION_JSON;
        if (lower.endsWith(".ndjson") || lower.endsWith(".jsonl")) {
            return MediaType.parseMediaType("application/x-ndjson;charset=UTF-8");
        }
        if (lower.endsWith(".md")) return MediaType.parseMediaType("text/markdown;charset=UTF-8");
        if (lower.endsWith(".yaml") || lower.endsWith(".yml")) {
            return MediaType.parseMediaType("application/yaml;charset=UTF-8");
        }
        return MediaType.APPLICATION_OCTET_STREAM;
    }

    static int trimIncompleteUtf8Tail(byte[] buf, int len) {
        int i = len - 1;
        int cont = 0;
        while (i >= 0 && (buf[i] & 0xC0) == 0x80 && cont < 3) {
            i--;
            cont++;
        }
        if (i < 0) return len;
        int lead = buf[i] & 0xFF;
        int expectedLen = lead < 0x80 ? 1 : (lead & 0xE0) == 0xC0 ? 2 : (lead & 0xF0) == 0xE0 ? 3 : 4;
        return (len - i) < expectedLen ? i : len;
    }
}
