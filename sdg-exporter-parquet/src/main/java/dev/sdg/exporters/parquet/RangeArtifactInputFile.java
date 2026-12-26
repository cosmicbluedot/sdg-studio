package dev.sdg.exporters.parquet;

import org.apache.parquet.io.DelegatingSeekableInputStream;
import org.apache.parquet.io.InputFile;
import org.apache.parquet.io.SeekableInputStream;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.util.Objects;

/**
 * Package-private Parquet {@link InputFile} backed by a buffered {@link ByteRangeSource}.
 * Keeps all Parquet I/O types strictly encapsulated inside {@code sdg-exporter-parquet}.
 */
final class RangeArtifactInputFile implements InputFile {

    static final int BUFFER_SIZE = 65_536;

    private final ByteRangeSource source;
    private final long length;

    RangeArtifactInputFile(ByteRangeSource source, long length) {
        this.source = Objects.requireNonNull(source, "source");
        if (length < 0L) {
            throw new IllegalArgumentException("Negative Parquet artifact length: " + length);
        }
        this.length = length;
    }

    @Override
    public long getLength() {
        return length;
    }

    @Override
    public SeekableInputStream newStream() {
        BufferedRangeStream buffered = new BufferedRangeStream(source, length);
        return new DelegatingSeekableInputStream(buffered) {
            @Override
            public long getPos() {
                return buffered.getPos();
            }

            @Override
            public void seek(long newPos) throws IOException {
                buffered.seek(newPos);
            }
        };
    }

    private static final class BufferedRangeStream extends InputStream {
        private final ByteRangeSource source;
        private final long length;
        private final byte[] buf = new byte[BUFFER_SIZE];
        private long pos;
        private long bufStart = -1L;
        private int bufLen;

        private BufferedRangeStream(ByteRangeSource source, long length) {
            this.source = source;
            this.length = length;
        }

        private long getPos() {
            return pos;
        }

        private void seek(long newPos) throws IOException {
            if (newPos < 0L || newPos > length) {
                throw new EOFException("Seek offset out of bounds: " + newPos + " (length=" + length + ")");
            }
            this.pos = newPos;
        }

        @Override
        public int read() throws IOException {
            if (!ensureBuffered()) {
                return -1;
            }
            int idx = (int) (pos - bufStart);
            pos++;
            return buf[idx] & 0xFF;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            Objects.checkFromIndexSize(off, len, b.length);
            if (len == 0) {
                return 0;
            }
            if (!ensureBuffered()) {
                return -1;
            }
            int bufOffset = (int) (pos - bufStart);
            int toCopy = Math.min(len, bufLen - bufOffset);
            System.arraycopy(buf, bufOffset, b, off, toCopy);
            pos += toCopy;
            return toCopy;
        }

        private boolean ensureBuffered() throws IOException {
            if (pos >= length) {
                return false;
            }
            if (bufStart >= 0L && pos >= bufStart && pos < bufStart + bufLen) {
                return true;
            }
            long endInclusive = Math.min(length - 1L, pos + BUFFER_SIZE - 1L);
            int expected = (int) (endInclusive - pos + 1L);
            try (InputStream rangeStream = source.openRange(pos, endInclusive)) {
                int total = 0;
                while (total < expected) {
                    int n = rangeStream.read(buf, total, expected - total);
                    if (n < 0) {
                        break;
                    }
                    total += n;
                }
                if (total <= 0) {
                    return false;
                }
                bufStart = pos;
                bufLen = total;
                return true;
            }
        }
    }
}
