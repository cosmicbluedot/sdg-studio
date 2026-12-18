package dev.sdg.exporters;

import dev.sdg.core.generator.RowSink;

/**
 * Common contract for streaming native database bulk writers that plug into {@link BulkLoadStrategy}
 * and {@link JdbcBatchExporter} without adding compile-time JDBC driver dependencies.
 */
public interface BulkTableWriter extends RowSink, AutoCloseable {

    /**
     * Canonical loader identifier recorded in {@link BulkLoadReport} (e.g. {@code PG_COPY}).
     */
    String loaderName();

    /**
     * Releases any driver-owned resources without closing a caller-owned {@link RunManifest.Writer}.
     */
    default void releaseResources() {
        // default no-op
    }
}
