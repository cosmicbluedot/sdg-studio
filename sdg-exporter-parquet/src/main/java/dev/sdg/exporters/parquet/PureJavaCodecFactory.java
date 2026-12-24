package dev.sdg.exporters.parquet;

import io.airlift.compress.Compressor;
import io.airlift.compress.Decompressor;
import io.airlift.compress.snappy.SnappyCompressor;
import io.airlift.compress.snappy.SnappyDecompressor;
import io.airlift.compress.zstd.ZstdCompressor;
import io.airlift.compress.zstd.ZstdDecompressor;
import org.apache.parquet.bytes.BytesInput;
import org.apache.parquet.compression.CompressionCodecFactory;
import org.apache.parquet.hadoop.metadata.CompressionCodecName;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * Pure-Java, zero-Hadoop-XML {@link CompressionCodecFactory} supporting {@code UNCOMPRESSED},
 * {@code SNAPPY}, {@code GZIP}, and {@code ZSTD} without initializing {@code org.apache.hadoop.conf.Configuration}.
 */
final class PureJavaCodecFactory implements CompressionCodecFactory {

    static final PureJavaCodecFactory INSTANCE = new PureJavaCodecFactory();

    private PureJavaCodecFactory() {}

    @Override
    public BytesInputCompressor getCompressor(CompressionCodecName codecName) {
        return switch (codecName) {
            case UNCOMPRESSED -> NO_OP_COMPRESSOR;
            case SNAPPY -> new AirliftCompressor(CompressionCodecName.SNAPPY, new SnappyCompressor());
            case ZSTD -> new AirliftCompressor(CompressionCodecName.ZSTD, new ZstdCompressor());
            case GZIP -> GZIP_COMPRESSOR;
            default -> throw new IllegalArgumentException(
                    "Unsupported Parquet compression codec: " + codecName
                            + " (supported: UNCOMPRESSED, SNAPPY, GZIP, ZSTD)");
        };
    }

    @Override
    public BytesInputDecompressor getDecompressor(CompressionCodecName codecName) {
        return switch (codecName) {
            case UNCOMPRESSED -> NO_OP_DECOMPRESSOR;
            case SNAPPY -> new AirliftDecompressor(new SnappyDecompressor());
            case ZSTD -> new AirliftDecompressor(new ZstdDecompressor());
            case GZIP -> GZIP_DECOMPRESSOR;
            default -> throw new IllegalArgumentException(
                    "Unsupported Parquet decompression codec: " + codecName);
        };
    }

    @Override
    public void release() {
        // Stateless / pure-Java heap buffers; nothing to release.
    }

    private static final BytesInputCompressor NO_OP_COMPRESSOR = new BytesInputCompressor() {
        @Override
        public BytesInput compress(BytesInput bytes) {
            return bytes;
        }

        @Override
        public CompressionCodecName getCodecName() {
            return CompressionCodecName.UNCOMPRESSED;
        }

        @Override
        public void release() {}
    };

    private static final BytesInputDecompressor NO_OP_DECOMPRESSOR = new BytesInputDecompressor() {
        @Override
        public BytesInput decompress(BytesInput bytes, int uncompressedSize) {
            return bytes;
        }

        @Override
        public void decompress(ByteBuffer input, int compressedSize, ByteBuffer output, int uncompressedSize) {
            ByteBuffer slice = input.slice();
            slice.limit(compressedSize);
            output.put(slice);
        }

        @Override
        public void release() {}
    };

    private static final BytesInputCompressor GZIP_COMPRESSOR = new BytesInputCompressor() {
        @Override
        public BytesInput compress(BytesInput bytes) throws IOException {
            byte[] raw = bytes.toByteArray();
            ByteArrayOutputStream baos = new ByteArrayOutputStream(Math.max(64, raw.length / 2));
            try (GZIPOutputStream gz = new GZIPOutputStream(baos)) {
                gz.write(raw);
            }
            return BytesInput.from(baos.toByteArray());
        }

        @Override
        public CompressionCodecName getCodecName() {
            return CompressionCodecName.GZIP;
        }

        @Override
        public void release() {}
    };

    private static final BytesInputDecompressor GZIP_DECOMPRESSOR = new BytesInputDecompressor() {
        @Override
        public BytesInput decompress(BytesInput bytes, int uncompressedSize) throws IOException {
            byte[] out = new byte[uncompressedSize];
            try (GZIPInputStream gz = new GZIPInputStream(new ByteArrayInputStream(bytes.toByteArray()))) {
                int offset = 0;
                while (offset < uncompressedSize) {
                    int n = gz.read(out, offset, uncompressedSize - offset);
                    if (n < 0) break;
                    offset += n;
                }
            }
            return BytesInput.from(out);
        }

        @Override
        public void decompress(ByteBuffer input, int compressedSize, ByteBuffer output, int uncompressedSize)
                throws IOException {
            byte[] compressed = new byte[compressedSize];
            input.get(compressed);
            output.put(decompress(BytesInput.from(compressed), uncompressedSize).toByteArray());
        }

        @Override
        public void release() {}
    };

    private record AirliftCompressor(CompressionCodecName codecName, Compressor compressor)
            implements BytesInputCompressor {
        @Override
        public BytesInput compress(BytesInput bytes) throws IOException {
            byte[] raw = bytes.toByteArray();
            byte[] out = new byte[compressor.maxCompressedLength(raw.length)];
            int len = compressor.compress(raw, 0, raw.length, out, 0, out.length);
            return BytesInput.from(out, 0, len);
        }

        @Override
        public CompressionCodecName getCodecName() {
            return codecName;
        }

        @Override
        public void release() {}
    }

    private record AirliftDecompressor(Decompressor decompressor) implements BytesInputDecompressor {
        @Override
        public BytesInput decompress(BytesInput bytes, int uncompressedSize) throws IOException {
            byte[] raw = bytes.toByteArray();
            byte[] out = new byte[uncompressedSize];
            int len = decompressor.decompress(raw, 0, raw.length, out, 0, out.length);
            return BytesInput.from(out, 0, len);
        }

        @Override
        public void decompress(ByteBuffer input, int compressedSize, ByteBuffer output, int uncompressedSize) {
            ByteBuffer inSlice = input.slice();
            inSlice.limit(compressedSize);
            decompressor.decompress(inSlice, output);
        }

        @Override
        public void release() {}
    }
}
