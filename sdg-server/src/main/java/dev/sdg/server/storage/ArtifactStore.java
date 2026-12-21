package dev.sdg.server.storage;

import dev.sdg.server.ApiDtos;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * Storage Service Provider Interface for generated run output artifacts (SQL, CSV, JSON, Parquet)
 * and rollback manifests. Defaults to {@link FilesystemArtifactStore} (local disk or shared K8s PVC)
 * and supports stateless multi-replica cloud object storage via {@link S3ArtifactStore} (AWS S3,
 * MinIO, Cloudflare R2, Google Cloud Storage S3-compat, Ceph).
 */
public interface ArtifactStore {

    record ArtifactStream(String filename, long contentLength, InputStream inputStream) implements AutoCloseable {
        @Override
        public void close() throws IOException {
            if (inputStream != null) {
                inputStream.close();
            }
        }
    }

    default String backendLabel() {
        return "Local Filesystem";
    }

    default boolean isHealthy() {
        return true;
    }

    Path allocateOutputDir(String safeWorkspace, String runId) throws IOException;

    Path resolveRunsDir(String safeWorkspace);

    Path resolveArtifact(Path runOutputDir, String relativeFile);

    /**
     * Publishes locally staged artifacts from {@code localRunOutputDir} to durable remote storage
     * (no-op for local filesystem backend; uploads to bucket prefix for S3/object storage).
     */
    default void publishRunArtifacts(String safeWorkspace, String runId, Path localRunOutputDir) throws IOException {}

    /**
     * Opens a readable stream for a single run artifact, supporting both local disk and remote object storage.
     */
    default ArtifactStream openArtifact(
            String safeWorkspace,
            String runId,
            Path runOutputDir,
            String relativeFile
    ) throws IOException {
        Path file = resolveArtifact(runOutputDir, relativeFile);
        return new ArtifactStream(
                Objects.requireNonNull(file.getFileName()).toString(),
                Files.size(file),
                Files.newInputStream(file)
        );
    }

    void streamDirectoryZip(Path runOutputDir, OutputStream out) throws IOException;

    /**
     * Streams a ZIP archive containing all artifacts for {@code (safeWorkspace, runId)}.
     */
    default void streamRunZip(String safeWorkspace, String runId, Path runOutputDir, OutputStream out) throws IOException {
        streamDirectoryZip(runOutputDir, out);
    }

    List<ApiDtos.ExportedFileInfo> collectFileDetails(Path runOutputDir) throws IOException;

    /**
     * Lists exported artifact metadata for {@code (safeWorkspace, runId)} across local or object storage.
     */
    default List<ApiDtos.ExportedFileInfo> listRunArtifacts(
            String safeWorkspace,
            String runId,
            Path runOutputDir
    ) throws IOException {
        return collectFileDetails(runOutputDir);
    }

    void deleteWorkspaceOutputs(String safeWorkspace);

    static String categorize(String rel) {
        String lower = rel == null ? "" : rel.toLowerCase(Locale.ROOT);
        if (lower.startsWith("quality-report")) return "REPORT";
        if (lower.startsWith("bulk-loaders/") || lower.endsWith(".ctl") || lower.endsWith(".sh")) return "BULK_SCRIPT";
        if (lower.endsWith(".sql")) return "SQL";
        if (lower.endsWith(".csv")) return "CSV";
        if (lower.endsWith(".ndjson")) return "NDJSON";
        if (lower.endsWith(".json")) return "JSON";
        if (lower.endsWith(".parquet")) return "PARQUET";
        return "OTHER";
    }
}
