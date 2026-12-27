package dev.sdg.server.storage;

import dev.sdg.server.ApiDtos;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Locale;
import java.util.NoSuchElementException;
import java.util.Objects;

/**
 * Storage Service Provider Interface for generated run output artifacts (SQL, CSV, JSON, Parquet)
 * and rollback manifests. Defaults to {@link FilesystemArtifactStore} (local disk or shared K8s PVC)
 * and supports stateless multi-replica cloud object storage via {@link S3ArtifactStore} (AWS S3,
 * MinIO, Cloudflare R2, Google Cloud Storage S3-compat, Ceph).
 */
public interface ArtifactStore {

    record ArtifactMetadata(String filename, long totalLength) {}

    record DeletedArtifactsResult(int filesDeleted, long bytesReclaimed) {}

    record ArtifactStream(String filename, long contentLength, long totalLength, InputStream inputStream)
            implements AutoCloseable {
        public ArtifactStream(String filename, long contentLength, InputStream inputStream) {
            this(filename, contentLength, contentLength, inputStream);
        }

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

    default ArtifactMetadata statArtifact(
            String safeWorkspace,
            String runId,
            Path runOutputDir,
            String relativeFile
    ) throws IOException {
        try (ArtifactStream s = openArtifact(safeWorkspace, runId, runOutputDir, relativeFile)) {
            return new ArtifactMetadata(s.filename(), s.totalLength());
        }
    }

    /**
     * Opens a readable stream for a single run artifact, supporting both local disk and remote object storage.
     */
    default ArtifactStream openArtifact(
            String safeWorkspace,
            String runId,
            Path runOutputDir,
            String relativeFile
    ) throws IOException {
        if (runOutputDir == null) {
            throw new NoSuchElementException("Artifact not found: " + relativeFile);
        }
        Path file = resolveArtifact(runOutputDir, relativeFile);
        return new ArtifactStream(
                Objects.requireNonNull(file.getFileName()).toString(),
                Files.size(file),
                Files.newInputStream(file)
        );
    }

    /**
     * Opens a bounded byte-range stream [{@code startInclusive}, {@code endInclusive}] for a run artifact.
     */
    default ArtifactStream openArtifactRange(
            String safeWorkspace,
            String runId,
            Path runOutputDir,
            String relativeFile,
            long startInclusive,
            long endInclusive
    ) throws IOException {
        validateByteRange(startInclusive, endInclusive);
        if (runOutputDir == null) {
            throw new NoSuchElementException("Artifact not found: " + relativeFile);
        }
        Path file = resolveArtifact(runOutputDir, relativeFile);
        return openLocalArtifactRange(file, startInclusive, endInclusive);
    }

    static void validateByteRange(long startInclusive, long endInclusive) {
        if (startInclusive < 0L || endInclusive < startInclusive) {
            throw new IllegalArgumentException(
                    "Invalid byte range [" + startInclusive + ", " + endInclusive + "]");
        }
    }

    static long requestedRangeLength(long startInclusive, long endInclusive) {
        long span = endInclusive - startInclusive;
        return span >= Long.MAX_VALUE - 1L ? Long.MAX_VALUE : span + 1L;
    }

    static ArtifactStream openLocalArtifactRange(Path file, long startInclusive, long endInclusive)
            throws IOException {
        validateByteRange(startInclusive, endInclusive);
        String filename = Objects.requireNonNull(file.getFileName()).toString();
        long totalSize = Files.size(file);
        if (startInclusive >= totalSize) {
            return new ArtifactStream(filename, 0L, totalSize, InputStream.nullInputStream());
        }
        long requestedLen = requestedRangeLength(startInclusive, endInclusive);
        long sliceLen = Math.max(0L, Math.min(totalSize - startInclusive, requestedLen));
        FileChannel channel = FileChannel.open(file, StandardOpenOption.READ);
        try {
            channel.position(startInclusive);
            InputStream channelIn = Channels.newInputStream(channel);
            return new ArtifactStream(filename, sliceLen, totalSize, boundedStream(channelIn, sliceLen, channel));
        } catch (Throwable t) {
            try {
                channel.close();
            } catch (IOException suppressed) {
                t.addSuppressed(suppressed);
            }
            throw t;
        }
    }

    static InputStream boundedStream(InputStream delegate, long maxBytes, AutoCloseable extraCloseable) {
        return new BoundedRangeInputStream(delegate, maxBytes, extraCloseable);
    }

    final class BoundedRangeInputStream extends InputStream {
        private final InputStream delegate;
        private final AutoCloseable extraCloseable;
        private long remaining;

        BoundedRangeInputStream(InputStream delegate, long maxBytes, AutoCloseable extraCloseable) {
            this.delegate = Objects.requireNonNull(delegate);
            this.extraCloseable = extraCloseable;
            this.remaining = Math.max(0L, maxBytes);
        }

        @Override
        public int read() throws IOException {
            if (remaining <= 0L) {
                return -1;
            }
            int b = delegate.read();
            if (b >= 0) {
                remaining--;
            }
            return b;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            Objects.checkFromIndexSize(off, len, b.length);
            if (len == 0) {
                return 0;
            }
            if (remaining <= 0L) {
                return -1;
            }
            int toRead = (int) Math.min(len, remaining);
            int n = delegate.read(b, off, toRead);
            if (n > 0) {
                remaining -= n;
            }
            return n;
        }

        @Override
        public long skip(long n) throws IOException {
            if (n <= 0L || remaining <= 0L) {
                return 0L;
            }
            long skipped = delegate.skip(Math.min(n, remaining));
            if (skipped > 0L) {
                remaining -= skipped;
            }
            return skipped;
        }

        @Override
        public int available() throws IOException {
            return (int) Math.min(delegate.available(), remaining);
        }

        @Override
        public void close() throws IOException {
            IOException first = null;
            try {
                delegate.close();
            } catch (IOException e) {
                first = e;
            }
            if (extraCloseable != null) {
                try {
                    extraCloseable.close();
                } catch (IOException e) {
                    if (first == null) first = e;
                    else first.addSuppressed(e);
                } catch (Exception e) {
                    IOException wrapped = new IOException(e);
                    if (first == null) first = wrapped;
                    else first.addSuppressed(wrapped);
                }
            }
            if (first != null) {
                throw first;
            }
        }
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

    default DeletedArtifactsResult deleteRunArtifacts(
            String safeWorkspace,
            String runId,
            Path runOutputDir
    ) throws IOException {
        return new DeletedArtifactsResult(0, 0L);
    }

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
