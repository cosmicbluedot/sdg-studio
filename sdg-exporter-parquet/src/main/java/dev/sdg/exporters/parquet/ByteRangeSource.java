package dev.sdg.exporters.parquet;

import java.io.IOException;
import java.io.InputStream;

/**
 * Pure-JDK abstraction over a length-known seekable byte artifact supporting inclusive HTTP/S3 byte ranges.
 */
public interface ByteRangeSource {

    /**
     * Total byte length of the underlying Parquet artifact.
     */
    long length() throws IOException;

    /**
     * Opens a stream over {@code [startInclusive, endInclusive]} (both inclusive, 0-based byte offsets).
     */
    InputStream openRange(long startInclusive, long endInclusive) throws IOException;
}
