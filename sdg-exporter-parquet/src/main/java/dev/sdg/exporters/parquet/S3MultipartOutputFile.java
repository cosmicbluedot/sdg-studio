package dev.sdg.exporters.parquet;

import dev.sdg.core.security.s3.S3MultipartClient;
import dev.sdg.core.security.s3.S3XmlHelper;
import org.apache.parquet.io.OutputFile;
import org.apache.parquet.io.PositionOutputStream;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/**
 * Streaming Parquet {@link OutputFile} backed by {@link S3MultipartClient}.
 *
 * <p>Buffers up to {@code partSizeBytes} (minimum 5 MiB, default 16 MiB) before initiating a
 * multipart upload: objects smaller than {@code partSizeBytes} (including 0-byte empty Parquet
 * files) are committed with a single {@code PutObject}, while larger streams flush parts
 * sequentially and abort incomplete multipart uploads on error.</p>
 */
public final class S3MultipartOutputFile implements OutputFile {

    public static final String PARQUET_CONTENT_TYPE = "application/vnd.apache.parquet";
    private static final int INITIAL_BUFFER_BYTES = 64 * 1024;

    private final S3MultipartClient client;
    private final String key;
    private final int partSizeBytes;
    private final String contentType;

    public S3MultipartOutputFile(S3MultipartClient client, String key) {
        this(client, key, S3MultipartClient.DEFAULT_PART_SIZE_BYTES, PARQUET_CONTENT_TYPE);
    }

    public S3MultipartOutputFile(S3MultipartClient client, String key, int partSizeBytes) {
        this(client, key, partSizeBytes, PARQUET_CONTENT_TYPE);
    }

    public S3MultipartOutputFile(S3MultipartClient client, String key, int partSizeBytes, String contentType) {
        this.client = Objects.requireNonNull(client, "client must not be null");
        if (key == null || key.isBlank()) {
            throw new IllegalArgumentException("S3 object key must not be blank.");
        }
        if (partSizeBytes < S3MultipartClient.MIN_PART_SIZE_BYTES) {
            throw new IllegalArgumentException(
                    "S3 multipart part size must be at least " + S3MultipartClient.MIN_PART_SIZE_BYTES + " bytes.");
        }
        this.key = key;
        this.partSizeBytes = partSizeBytes;
        this.contentType = (contentType == null || contentType.isBlank()) ? PARQUET_CONTENT_TYPE : contentType;
    }

    @Override
    public PositionOutputStream create(long blockSizeHint) {
        return new S3PositionOutputStream();
    }

    @Override
    public PositionOutputStream createOrOverwrite(long blockSizeHint) {
        return new S3PositionOutputStream();
    }

    @Override
    public boolean supportsBlockSize() {
        return false;
    }

    @Override
    public long defaultBlockSize() {
        return partSizeBytes;
    }

    @Override
    public String getPath() {
        return "s3://" + client.bucket() + "/" + key;
    }

    private final class S3PositionOutputStream extends PositionOutputStream {
        private final List<S3XmlHelper.CompletedPart> parts = new ArrayList<>();
        private byte[] buffer = new byte[Math.min(INITIAL_BUFFER_BYTES, partSizeBytes)];
        private int buffered;
        private long totalPos;
        private String uploadId;
        private boolean failed;
        private boolean closed;

        @Override
        public long getPos() throws IOException {
            ensureOpen();
            return totalPos;
        }

        @Override
        public void write(int b) throws IOException {
            ensureOpen();
            ensureCapacity(buffered + 1);
            buffer[buffered++] = (byte) b;
            totalPos++;
            if (buffered == partSizeBytes) {
                flushPart();
            }
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            Objects.checkFromIndexSize(off, len, b.length);
            ensureOpen();
            if (len == 0) {
                return;
            }
            int cursor = off;
            int remaining = len;
            while (remaining > 0) {
                int space = partSizeBytes - buffered;
                int chunk = Math.min(remaining, space);
                ensureCapacity(buffered + chunk);
                System.arraycopy(b, cursor, buffer, buffered, chunk);
                buffered += chunk;
                totalPos += chunk;
                cursor += chunk;
                remaining -= chunk;
                if (buffered == partSizeBytes) {
                    flushPart();
                }
            }
        }

        @Override
        public void flush() throws IOException {
            ensureOpen();
        }

        @Override
        public void close() throws IOException {
            if (closed) {
                return;
            }
            closed = true;
            if (failed) {
                abortQuietly(null);
                return;
            }
            try {
                if (uploadId == null) {
                    client.putObject(key, buffer, 0, buffered, contentType);
                } else {
                    if (buffered > 0) {
                        flushPart();
                    }
                    client.completeMultipartUpload(key, uploadId, parts);
                }
            } catch (IOException | RuntimeException e) {
                failed = true;
                abortQuietly(e);
                throw e;
            }
        }

        private void flushPart() throws IOException {
            try {
                if (uploadId == null) {
                    uploadId = client.createMultipartUpload(key, contentType);
                }
                int partNumber = parts.size() + 1;
                String etag = client.uploadPart(key, uploadId, partNumber, buffer, 0, buffered);
                parts.add(new S3XmlHelper.CompletedPart(partNumber, etag));
                buffered = 0;
            } catch (IOException | RuntimeException e) {
                failed = true;
                throw e;
            }
        }

        private void abortQuietly(Throwable primary) {
            if (uploadId == null) {
                return;
            }
            try {
                client.abortMultipartUpload(key, uploadId);
            } catch (IOException | RuntimeException abortErr) {
                if (primary != null) {
                    primary.addSuppressed(abortErr);
                }
            }
        }

        private void ensureCapacity(int required) {
            if (required <= buffer.length) {
                return;
            }
            int nextSize = Math.min(partSizeBytes, Math.max(buffer.length * 2, required));
            buffer = Arrays.copyOf(buffer, nextSize);
        }

        private void ensureOpen() throws IOException {
            if (closed) {
                throw new IOException("S3MultipartOutputFile stream is already closed");
            }
        }
    }
}
