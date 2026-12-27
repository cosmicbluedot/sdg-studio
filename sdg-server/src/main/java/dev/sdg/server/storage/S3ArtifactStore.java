package dev.sdg.server.storage;

import dev.sdg.core.security.AwsSigV4Signer;
import dev.sdg.core.security.s3.S3MultipartClient;
import dev.sdg.core.security.s3.S3XmlHelper;
import dev.sdg.server.ApiDtos;
import dev.sdg.server.SdgProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Stateless multi-replica S3-compatible implementation of {@link ArtifactStore} backed by pure-Java
 * {@link S3MultipartClient} (AWS SigV4 over {@link HttpClient}). Works seamlessly with AWS S3,
 * MinIO, Cloudflare R2, Google Cloud Storage S3-interop, Ceph, and Azure Blob S3 gateways with
 * streaming uploads (single-PUT below threshold, multipart {@code FileChannel} streaming above).
 */
public class S3ArtifactStore implements ArtifactStore {

    private static final Logger log = LoggerFactory.getLogger(S3ArtifactStore.class);
    public static final long DEFAULT_MULTIPART_THRESHOLD_BYTES = S3MultipartClient.MIN_PART_SIZE_BYTES;

    private final FilesystemArtifactStore localStaging;
    private final String bucket;
    private final String prefix;
    private final boolean deleteLocalAfterUpload;
    private final long multipartThresholdBytes;
    private final int partSizeBytes;
    private final S3MultipartClient s3Client;

    public S3ArtifactStore(
            FilesystemArtifactStore localStaging,
            SdgProperties.S3Properties s3
    ) {
        this(localStaging, s3, HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build());
    }

    public S3ArtifactStore(
            FilesystemArtifactStore localStaging,
            SdgProperties.S3Properties s3,
            HttpClient http
    ) {
        this(localStaging, s3, http, DEFAULT_MULTIPART_THRESHOLD_BYTES, S3MultipartClient.DEFAULT_PART_SIZE_BYTES);
    }

    public S3ArtifactStore(
            FilesystemArtifactStore localStaging,
            SdgProperties.S3Properties s3,
            HttpClient http,
            long multipartThresholdBytes,
            int partSizeBytes
    ) {
        this.localStaging = Objects.requireNonNull(localStaging);
        if (s3 == null || s3.bucket().isBlank()) {
            throw new IllegalStateException("sdg.artifacts.s3.bucket (SDG_S3_BUCKET) is required when sdg.artifacts.backend=s3");
        }
        this.bucket = s3.bucket().trim();
        String region = s3.region().isBlank() ? "us-east-1" : s3.region().trim();
        this.prefix = trimSlashes(s3.prefix());
        this.deleteLocalAfterUpload = s3.isDeleteLocalAfterUpload();
        String ep = s3.endpoint().isBlank()
                ? "https://s3." + region + ".amazonaws.com"
                : trimTrailingSlash(s3.endpoint().trim());
        AwsSigV4Signer.Credentials credentials = new AwsSigV4Signer.Credentials(
                s3.accessKey(), s3.secretKey(), s3.sessionToken());
        this.multipartThresholdBytes = Math.max(S3MultipartClient.MIN_PART_SIZE_BYTES, multipartThresholdBytes);
        this.partSizeBytes = Math.max(S3MultipartClient.MIN_PART_SIZE_BYTES, partSizeBytes);
        this.s3Client = new S3MultipartClient(
                URI.create(ep), this.bucket, region, s3.isPathStyle(), credentials, true, http);
    }

    @Override
    public String backendLabel() {
        String keyPrefix = prefix.isEmpty() ? "" : "/" + prefix;
        return "S3 (s3://" + bucket + keyPrefix + ")";
    }

    @Override
    public boolean isHealthy() {
        try {
            HttpResponse<Void> resp = s3Client.headBucket();
            return resp.statusCode() >= 200 && resp.statusCode() < 400;
        } catch (Exception e) {
            log.warn("S3 artifact bucket health check failed for '{}': {}", bucket, e.getMessage());
            return false;
        }
    }

    @Override
    public Path allocateOutputDir(String safeWorkspace, String runId) throws IOException {
        return localStaging.allocateOutputDir(safeWorkspace, runId);
    }

    @Override
    public Path resolveRunsDir(String safeWorkspace) {
        return localStaging.resolveRunsDir(safeWorkspace);
    }

    @Override
    public Path resolveArtifact(Path runOutputDir, String relativeFile) {
        return localStaging.resolveArtifact(runOutputDir, relativeFile);
    }

    @Override
    public void publishRunArtifacts(String safeWorkspace, String runId, Path localRunOutputDir) throws IOException {
        if (localRunOutputDir == null || !Files.isDirectory(localRunOutputDir)) {
            return;
        }
        List<Path> files;
        try (Stream<Path> walk = Files.walk(localRunOutputDir)) {
            files = walk.filter(Files::isRegularFile)
                    .filter(p -> !Objects.requireNonNull(p.getFileName()).toString().startsWith("."))
                    .sorted()
                    .toList();
        }
        int uploaded = 0;
        for (Path file : files) {
            String rel = localRunOutputDir.relativize(file).toString().replace('\\', '/');
            String key = objectKey(safeWorkspace, runId, rel);
            String contentType = detectContentType(rel);
            long size = Files.size(file);
            if (size >= multipartThresholdBytes) {
                s3Client.uploadFileMultipart(key, file, contentType, partSizeBytes);
            } else {
                s3Client.putObject(key, file, contentType);
            }
            uploaded++;
        }
        log.info("Published {} artifact(s) for run {} to {}", uploaded, runId, backendLabel());

        if (deleteLocalAfterUpload && uploaded > 0) {
            try (Stream<Path> walk = Files.walk(localRunOutputDir)) {
                for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
                    Files.deleteIfExists(p);
                }
            } catch (Exception e) {
                log.debug("Could not remove local staging dir {} after S3 upload: {}", localRunOutputDir, e.getMessage());
            }
        }
    }

    @Override
    public ArtifactStream openArtifact(
            String safeWorkspace,
            String runId,
            Path runOutputDir,
            String relativeFile
    ) throws IOException {
        String safeRel = sanitizeRelativePath(relativeFile);
        if (runOutputDir != null && Files.isDirectory(runOutputDir)) {
            Path local = runOutputDir.toAbsolutePath().normalize().resolve(safeRel).normalize();
            if (local.startsWith(runOutputDir.toAbsolutePath().normalize()) && Files.isRegularFile(local)) {
                return new ArtifactStream(Objects.requireNonNull(local.getFileName()).toString(), Files.size(local), Files.newInputStream(local));
            }
        }
        String key = objectKey(safeWorkspace, runId, safeRel);
        HttpResponse<InputStream> resp = s3Client.getObject(key, Map.of());
        if (resp.statusCode() == 404) {
            closeQuietly(resp.body());
            throw new NoSuchElementException("Artifact not found in S3: " + safeRel);
        }
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            closeQuietly(resp.body());
            throw new IOException("S3 GET failed for key '" + key + "' (HTTP " + resp.statusCode() + ")");
        }
        long len = resp.headers().firstValueAsLong("content-length").orElse(-1L);
        String filename = safeRel.contains("/") ? safeRel.substring(safeRel.lastIndexOf('/') + 1) : safeRel;
        return new ArtifactStream(filename, len, resp.body());
    }

    @Override
    public ArtifactMetadata statArtifact(
            String safeWorkspace,
            String runId,
            Path runOutputDir,
            String relativeFile
    ) throws IOException {
        String safeRel = sanitizeRelativePath(relativeFile);
        if (runOutputDir != null && Files.isDirectory(runOutputDir)) {
            Path normRoot = runOutputDir.toAbsolutePath().normalize();
            Path local = normRoot.resolve(safeRel).normalize();
            if (local.startsWith(normRoot) && Files.isRegularFile(local)) {
                return new ArtifactMetadata(Objects.requireNonNull(local.getFileName()).toString(), Files.size(local));
            }
        }
        String key = objectKey(safeWorkspace, runId, safeRel);
        HttpResponse<Void> resp = s3Client.headObject(key);
        if (resp.statusCode() == 404) {
            throw new NoSuchElementException("Artifact not found in S3: " + safeRel);
        }
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            throw new IOException("S3 HEAD failed for key '" + key + "' (HTTP " + resp.statusCode() + ")");
        }
        long len = resp.headers().firstValueAsLong("content-length").orElse(-1L);
        String filename = safeRel.contains("/") ? safeRel.substring(safeRel.lastIndexOf('/') + 1) : safeRel;
        return new ArtifactMetadata(filename, len);
    }

    @Override
    public ArtifactStream openArtifactRange(
            String safeWorkspace,
            String runId,
            Path runOutputDir,
            String relativeFile,
            long startInclusive,
            long endInclusive
    ) throws IOException {
        ArtifactStore.validateByteRange(startInclusive, endInclusive);
        String safeRel = sanitizeRelativePath(relativeFile);
        if (runOutputDir != null && Files.isDirectory(runOutputDir)) {
            Path normRoot = runOutputDir.toAbsolutePath().normalize();
            Path local = normRoot.resolve(safeRel).normalize();
            if (local.startsWith(normRoot) && Files.isRegularFile(local)) {
                return ArtifactStore.openLocalArtifactRange(local, startInclusive, endInclusive);
            }
        }
        String key = objectKey(safeWorkspace, runId, safeRel);
        Map<String, String> rangeHeaders = Map.of("Range", "bytes=" + startInclusive + "-" + endInclusive);
        HttpResponse<InputStream> resp = s3Client.getObject(key, rangeHeaders);
        int status = resp.statusCode();
        String filename = safeRel.contains("/") ? safeRel.substring(safeRel.lastIndexOf('/') + 1) : safeRel;
        long requestedLen = ArtifactStore.requestedRangeLength(startInclusive, endInclusive);

        if (status == 404) {
            closeQuietly(resp.body());
            throw new NoSuchElementException("Artifact not found in S3: " + safeRel);
        }
        if (status == 416) {
            closeQuietly(resp.body());
            long total = parseContentRangeTotal(resp.headers().firstValue("content-range").orElse(null));
            if ((total == 0L && startInclusive == 0L) || (total >= 0L && startInclusive >= total)) {
                return new ArtifactStream(filename, 0L, total, InputStream.nullInputStream());
            }
            throw new IOException("S3 Range GET unsatisfied for key '" + key + "' (HTTP 416)");
        }
        if (status == 206) {
            long total = parseContentRangeTotal(resp.headers().firstValue("content-range").orElse(null));
            long contentLen = resp.headers().firstValueAsLong("content-length").orElse(-1L);
            long sliceLen = contentLen >= 0L ? Math.min(contentLen, requestedLen) : -1L;
            return new ArtifactStream(filename, sliceLen, total, ArtifactStore.boundedStream(resp.body(), requestedLen, null));
        }
        if (status >= 200 && status < 300) {
            long contentLen = resp.headers().firstValueAsLong("content-length").orElse(-1L);
            InputStream body = resp.body();
            try {
                if (startInclusive > 0L) {
                    body.skipNBytes(startInclusive);
                }
            } catch (EOFException eof) {
                closeQuietly(body);
                return new ArtifactStream(filename, 0L, contentLen, InputStream.nullInputStream());
            } catch (IOException | RuntimeException e) {
                closeQuietly(body);
                throw e;
            }
            long sliceLen = contentLen >= 0L ? Math.max(0L, Math.min(contentLen - startInclusive, requestedLen)) : -1L;
            return new ArtifactStream(filename, sliceLen, contentLen, ArtifactStore.boundedStream(body, requestedLen, null));
        }
        closeQuietly(resp.body());
        throw new IOException("S3 Range GET failed for key '" + key + "' (HTTP " + status + ")");
    }

    @Override
    public void streamDirectoryZip(Path runOutputDir, OutputStream out) throws IOException {
        localStaging.streamDirectoryZip(runOutputDir, out);
    }

    @Override
    public void streamRunZip(String safeWorkspace, String runId, Path runOutputDir, OutputStream out) throws IOException {
        if (runOutputDir != null && Files.isDirectory(runOutputDir)) {
            List<ApiDtos.ExportedFileInfo> localFiles = localStaging.collectFileDetails(runOutputDir);
            if (!localFiles.isEmpty()) {
                localStaging.streamDirectoryZip(runOutputDir, out);
                return;
            }
        }
        List<ApiDtos.ExportedFileInfo> objects = listObjectsUnder(runPrefix(safeWorkspace, runId));
        if (objects.isEmpty()) {
            throw new NoSuchElementException("No artifacts found in S3 for run: " + runId);
        }
        try (ZipOutputStream zos = new ZipOutputStream(out)) {
            for (ApiDtos.ExportedFileInfo info : objects) {
                zos.putNextEntry(new ZipEntry(info.path()));
                try (ArtifactStream stream = openArtifact(safeWorkspace, runId, null, info.path())) {
                    stream.inputStream().transferTo(zos);
                }
                zos.closeEntry();
            }
        }
    }

    @Override
    public List<ApiDtos.ExportedFileInfo> collectFileDetails(Path runOutputDir) throws IOException {
        return localStaging.collectFileDetails(runOutputDir);
    }

    @Override
    public List<ApiDtos.ExportedFileInfo> listRunArtifacts(
            String safeWorkspace,
            String runId,
            Path runOutputDir
    ) throws IOException {
        if (runOutputDir != null && Files.isDirectory(runOutputDir)) {
            List<ApiDtos.ExportedFileInfo> local = localStaging.collectFileDetails(runOutputDir);
            if (!local.isEmpty()) {
                return local;
            }
        }
        return listObjectsUnder(runPrefix(safeWorkspace, runId));
    }

    @Override
    public void deleteWorkspaceOutputs(String safeWorkspace) {
        localStaging.deleteWorkspaceOutputs(safeWorkspace);
        try {
            deleteObjectsByPrefix(workspacePrefix(safeWorkspace));
        } catch (Exception e) {
            log.warn("Could not delete S3 artifacts for workspace '{}': {}", safeWorkspace, e.getMessage());
        }
    }

    @Override
    public DeletedArtifactsResult deleteRunArtifacts(
            String safeWorkspace,
            String runId,
            Path runOutputDir
    ) throws IOException {
        DeletedArtifactsResult local = localStaging.deleteRunArtifacts(safeWorkspace, runId, runOutputDir);
        S3MultipartClient.DeletedObjectsResult remote = deleteObjectsByPrefix(runPrefix(safeWorkspace, runId));
        int totalFiles = (int) Math.min(Integer.MAX_VALUE, local.filesDeleted() + remote.filesDeleted());
        return new DeletedArtifactsResult(
                totalFiles,
                local.bytesReclaimed() + remote.bytesReclaimed()
        );
    }

    /**
     * Deletes all objects under {@code keyPrefix} and reports deleted object count and reclaimed bytes.
     */
    public S3MultipartClient.DeletedObjectsResult deleteObjectsByPrefix(String keyPrefix) throws IOException {
        return s3Client.deleteObjectsByPrefix(keyPrefix);
    }

    public String runKeyPrefix(String safeWorkspace, String runId) {
        return runPrefix(safeWorkspace, runId);
    }

    private List<ApiDtos.ExportedFileInfo> listObjectsUnder(String keyPrefix) throws IOException {
        List<S3XmlHelper.S3ObjectSummary> summaries = s3Client.listObjectsV2(keyPrefix);
        List<ApiDtos.ExportedFileInfo> out = new ArrayList<>(summaries.size());
        for (S3XmlHelper.S3ObjectSummary summary : summaries) {
            String fullKey = summary.key();
            if (!fullKey.startsWith(keyPrefix)) continue;
            String rel = fullKey.substring(keyPrefix.length());
            if (rel.isEmpty() || rel.endsWith("/") || rel.startsWith(".")) continue;
            out.add(new ApiDtos.ExportedFileInfo(rel, ArtifactStore.categorize(rel), summary.sizeBytes()));
        }
        out.sort(Comparator.comparing(ApiDtos.ExportedFileInfo::path));
        return List.copyOf(out);
    }

    private String workspacePrefix(String safeWorkspace) {
        return prefix.isEmpty() ? safeWorkspace + "/" : prefix + "/" + safeWorkspace + "/";
    }

    private String runPrefix(String safeWorkspace, String runId) {
        return workspacePrefix(safeWorkspace) + runId + "/";
    }

    private String objectKey(String safeWorkspace, String runId, String relPath) {
        return runPrefix(safeWorkspace, runId) + sanitizeRelativePath(relPath);
    }

    private static String sanitizeRelativePath(String relPath) {
        if (relPath == null || relPath.isBlank()) {
            throw new IllegalArgumentException("Artifact path is required");
        }
        String norm = relPath.replace('\\', '/');
        while (norm.startsWith("/")) norm = norm.substring(1);
        for (String seg : norm.split("/")) {
            if ("..".equals(seg) || seg.startsWith(".")) {
                throw new NoSuchElementException("Invalid artifact path: " + relPath);
            }
        }
        return norm;
    }

    private static String trimSlashes(String s) {
        if (s == null) return "";
        String t = s.trim();
        while (t.startsWith("/")) t = t.substring(1);
        while (t.endsWith("/")) t = t.substring(0, t.length() - 1);
        return t;
    }

    private static String trimTrailingSlash(String s) {
        return s.endsWith("/") ? s.substring(0, s.length() - 1) : s;
    }

    private static String detectContentType(String rel) {
        String lower = rel.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".json") || lower.endsWith(".ndjson")) return "application/json";
        if (lower.endsWith(".csv")) return "text/csv";
        if (lower.endsWith(".sql") || lower.endsWith(".sh") || lower.endsWith(".ctl")) return "text/plain; charset=utf-8";
        if (lower.endsWith(".parquet")) return "application/vnd.apache.parquet";
        return "application/octet-stream";
    }

    private static long parseContentRangeTotal(String contentRange) {
        if (contentRange == null || contentRange.isBlank()) return -1L;
        int slash = contentRange.lastIndexOf('/');
        if (slash < 0 || slash == contentRange.length() - 1) return -1L;
        String totalPart = contentRange.substring(slash + 1).trim();
        if ("*".equals(totalPart)) return -1L;
        try {
            long total = Long.parseLong(totalPart);
            return total >= 0L ? total : -1L;
        } catch (NumberFormatException e) {
            return -1L;
        }
    }

    private static void closeQuietly(InputStream in) {
        if (in != null) {
            try { in.close(); } catch (IOException ignored) {}
        }
    }
}
