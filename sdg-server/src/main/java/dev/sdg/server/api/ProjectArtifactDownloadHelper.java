package dev.sdg.server.api;

import dev.sdg.exporters.parquet.ByteRangeSource;
import dev.sdg.exporters.parquet.ParquetPreviewReader;
import dev.sdg.server.ApiDtos;
import dev.sdg.server.GenerationJobService;
import dev.sdg.server.storage.ArtifactStore;
import dev.sdg.server.storage.ContentHashing;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.InputStreamResource;
import org.springframework.core.io.Resource;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.util.AntPathMatcher;
import org.springframework.web.servlet.HandlerMapping;
import org.springframework.web.util.UriUtils;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.NoSuchElementException;

/**
 * Package-private helper for {@code HEAD}, RFC 9110 single-range {@code 206 Partial Content} /
 * {@code 416 Range Not Satisfiable} streaming, bounded {@code maxBytes} previews, and full artifact downloads.
 */
final class ProjectArtifactDownloadHelper {

    static final int MAX_PREVIEW_BYTES = 1_048_576;
    private static final AntPathMatcher PATH_MATCHER = new AntPathMatcher();

    private record ByteRange(long startInclusive, long endInclusive) {}

    private ProjectArtifactDownloadHelper() {}

    static ResponseEntity<Resource> downloadArtifact(
            GenerationJobService jobService,
            String runId,
            Integer maxBytes,
            HttpServletRequest request
    ) throws IOException {
        String relPath = extractRelativePath(runId, request);

        if (HttpMethod.HEAD.matches(request.getMethod())) {
            ArtifactStore.ArtifactMetadata meta = jobService.statArtifact(runId, relPath);
            long totalLength = meta.totalLength();
            ResponseEntity.BodyBuilder builder = ResponseEntity.ok()
                    .header(HttpHeaders.ACCEPT_RANGES, "bytes")
                    .header(HttpHeaders.ETAG, buildArtifactEtag(runId, relPath, totalLength))
                    .cacheControl(CacheControl.noStore())
                    .contentType(resolveArtifactMediaType(meta.filename()));
            if (totalLength >= 0L) {
                builder.contentLength(totalLength);
            }
            return builder.build();
        }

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
                        .header(HttpHeaders.ACCEPT_RANGES, "bytes")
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

        String rangeHeader = request.getHeader(HttpHeaders.RANGE);
        if (rangeHeader != null && !rangeHeader.isBlank()) {
            ArtifactStore.ArtifactMetadata meta = jobService.statArtifact(runId, relPath);
            long totalLength = meta.totalLength();
            if (totalLength < 0L) {
                return streamFullArtifact(jobService, runId, relPath);
            }
            String etag = buildArtifactEtag(runId, relPath, totalLength);
            String ifRange = request.getHeader(HttpHeaders.IF_RANGE);
            if (!matchesStrongIfRange(ifRange, etag)) {
                return streamFullArtifact(jobService, runId, relPath);
            }
            ByteRange parsed = parseSingleByteRange(rangeHeader, totalLength);
            if (parsed == null) {
                return ResponseEntity.status(HttpStatus.REQUESTED_RANGE_NOT_SATISFIABLE)
                        .header(HttpHeaders.CONTENT_RANGE, "bytes */" + totalLength)
                        .header(HttpHeaders.ACCEPT_RANGES, "bytes")
                        .cacheControl(CacheControl.noStore())
                        .build();
            }
            ArtifactStore.ArtifactStream artifact = jobService.openArtifactRange(
                    runId, relPath, parsed.startInclusive(), parsed.endInclusive());
            try {
                long sliceLen = parsed.endInclusive() - parsed.startInclusive() + 1L;
                ResponseEntity.BodyBuilder builder = ResponseEntity.status(HttpStatus.PARTIAL_CONTENT)
                        .header(HttpHeaders.ACCEPT_RANGES, "bytes")
                        .header(HttpHeaders.CONTENT_RANGE,
                                "bytes " + parsed.startInclusive() + "-" + parsed.endInclusive() + "/" + totalLength)
                        .header(HttpHeaders.ETAG, etag)
                        .cacheControl(CacheControl.noStore())
                        .contentType(resolveArtifactMediaType(meta.filename()))
                        .contentLength(sliceLen);
                return builder.body(new InputStreamResource(artifact.inputStream()));
            } catch (RuntimeException | Error ex) {
                try {
                    artifact.close();
                } catch (IOException suppressed) {
                    ex.addSuppressed(suppressed);
                }
                throw ex;
            }
        }

        return streamFullArtifact(jobService, runId, relPath);
    }

    private static ResponseEntity<Resource> streamFullArtifact(
            GenerationJobService jobService,
            String runId,
            String relPath
    ) throws IOException {
        ArtifactStore.ArtifactStream artifact = jobService.openArtifact(runId, relPath);
        try {
            MediaType mediaType = resolveArtifactMediaType(artifact.filename());
            long totalLen = artifact.totalLength() >= 0L ? artifact.totalLength() : artifact.contentLength();
            ResponseEntity.BodyBuilder builder = ResponseEntity.ok()
                    .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + artifact.filename() + "\"")
                    .header(HttpHeaders.ACCEPT_RANGES, "bytes")
                    .header(HttpHeaders.ETAG, buildArtifactEtag(runId, relPath, totalLen))
                    .cacheControl(CacheControl.noStore())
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

    static String extractRelativePath(String runId, HttpServletRequest request) {
        Object attrPath = request.getAttribute(HandlerMapping.PATH_WITHIN_HANDLER_MAPPING_ATTRIBUTE);
        Object bestPattern = request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
        String rawTail = null;
        if (attrPath instanceof String p && bestPattern instanceof String pat) {
            rawTail = PATH_MATCHER.extractPathWithinPattern(pat, p);
        }
        if (rawTail == null || rawTail.isBlank()) {
            String source = (attrPath instanceof String p && !p.isBlank()) ? p : request.getRequestURI();
            String prefix = "/api/v1/runs/" + runId + "/files/";
            int idx = source != null ? source.indexOf(prefix) : -1;
            if (idx >= 0) {
                rawTail = source.substring(idx + prefix.length());
            } else if (source != null) {
                int filesIdx = source.indexOf("/files/");
                rawTail = filesIdx >= 0 ? source.substring(filesIdx + "/files/".length()) : "";
            } else {
                rawTail = "";
            }
        }
        return validateAndNormalizeRelPath(rawTail);
    }

    static String validateAndNormalizeRelPath(String rawPath) {
        if (rawPath == null || rawPath.isBlank()) {
            throw new NoSuchElementException("Artifact path is required");
        }
        if (containsUnsafeEncoding(rawPath)) {
            throw new NoSuchElementException("Invalid artifact path: " + rawPath);
        }
        String decoded;
        try {
            decoded = UriUtils.decode(rawPath, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException ex) {
            throw new NoSuchElementException("Invalid artifact path: " + rawPath);
        }
        if (decoded.indexOf('\0') >= 0 || decoded.indexOf('\\') >= 0) {
            throw new NoSuchElementException("Invalid artifact path: " + rawPath);
        }
        String trimmed = decoded.trim();
        while (trimmed.startsWith("/")) {
            trimmed = trimmed.substring(1);
        }
        if (trimmed.isEmpty()) {
            throw new NoSuchElementException("Artifact path is required");
        }
        String[] segments = trimmed.split("/", -1);
        for (String seg : segments) {
            if (seg.isEmpty() || ".".equals(seg) || "..".equals(seg)) {
                throw new NoSuchElementException("Invalid artifact path: " + rawPath);
            }
        }
        return String.join("/", segments);
    }

    private static boolean containsUnsafeEncoding(String raw) {
        String lower = raw.toLowerCase(Locale.ROOT);
        return raw.indexOf('\0') >= 0
                || raw.indexOf('\\') >= 0
                || lower.contains("%00")
                || lower.contains("%5c")
                || lower.contains("%2e%2e");
    }

    static String buildArtifactEtag(String runId, String relPath, long totalLength) {
        String prefix = ContentHashing.sha256Hex(relPath).substring(0, 12);
        return "\"sdg-" + runId + "-" + prefix + "-" + totalLength + "\"";
    }

    static boolean matchesStrongIfRange(String ifRange, String currentEtag) {
        if (ifRange == null || ifRange.isBlank()) {
            return true;
        }
        String trimmed = ifRange.trim();
        if (trimmed.startsWith("W/") || trimmed.startsWith("w/")) {
            return false;
        }
        return trimmed.equals(currentEtag);
    }

    static ByteRange parseSingleByteRange(String rangeHeader, long totalLength) {
        if (rangeHeader == null || totalLength <= 0L) {
            return null;
        }
        String trimmed = rangeHeader.trim();
        if (trimmed.indexOf(',') >= 0) {
            return null;
        }
        int eq = trimmed.indexOf('=');
        if (eq <= 0) {
            return null;
        }
        String unit = trimmed.substring(0, eq).trim().toLowerCase(Locale.ROOT);
        if (!"bytes".equals(unit)) {
            return null;
        }
        String spec = trimmed.substring(eq + 1).trim();
        int dash = spec.indexOf('-');
        if (dash < 0 || spec.indexOf('-', dash + 1) >= 0) {
            return null;
        }
        String startPart = spec.substring(0, dash).trim();
        String endPart = spec.substring(dash + 1).trim();
        try {
            if (startPart.isEmpty()) {
                if (endPart.isEmpty()) return null;
                long suffix = Long.parseLong(endPart);
                if (suffix <= 0L) return null;
                long start = Math.max(0L, totalLength - suffix);
                return new ByteRange(start, totalLength - 1L);
            }
            long start = Long.parseLong(startPart);
            if (start < 0L || start >= totalLength) {
                return null;
            }
            if (endPart.isEmpty()) {
                return new ByteRange(start, totalLength - 1L);
            }
            long requestedEnd = Long.parseLong(endPart);
            if (requestedEnd < start) {
                return null;
            }
            return new ByteRange(start, Math.min(requestedEnd, totalLength - 1L));
        } catch (NumberFormatException ex) {
            return null;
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
        String normalized = validateAndNormalizeRelPath(file.trim());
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
        if (lower.endsWith(".wasm")) {
            return MediaType.valueOf("application/wasm");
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
