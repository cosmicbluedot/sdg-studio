package dev.sdg.exporters;

/**
 * Execution policy for loading generated or masked rows into a live JDBC target database.
 */
public enum BulkLoadMode {
    /**
     * Automatically use the dialect's native streaming bulk protocol when supported and eligible
     * for the table, falling back cleanly per-table to tuned JDBC batching otherwise.
     */
    AUTO,

    /**
     * Require a native streaming bulk loader for every loaded table; fail fast instead of
     * silently falling back to JDBC batching.
     */
    NATIVE_ONLY,

    /**
     * Always use standard (optionally URL-tuned) JDBC {@code PreparedStatement} batching.
     */
    JDBC_BATCH
}
