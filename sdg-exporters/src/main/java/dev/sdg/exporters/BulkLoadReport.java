package dev.sdg.exporters;

import dev.sdg.core.dialect.DialectId;
import dev.sdg.core.dialect.DialectType;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Structured telemetry reporting which native bulk loader or JDBC batch engine loaded each table,
 * throughput, and any automatic per-table fallback reasons.
 */
public record BulkLoadReport(
        BulkLoadMode requestedMode,
        long totalRows,
        long durationMs,
        double rowsPerSecond,
        List<TableLoadStats> tables,
        List<String> notes
) {
    public static final String LOADER_PG_COPY = "PG_COPY";
    public static final String LOADER_MYSQL_LOAD_DATA = "MYSQL_LOAD_DATA";
    public static final String LOADER_MSSQL_BULK_COPY = "MSSQL_BULK_COPY";
    public static final String LOADER_JDBC_TUNED = "JDBC_BATCH_TUNED";
    public static final String LOADER_JDBC_BATCH = "JDBC_BATCH";

    public record TableLoadStats(
            String table,
            String loader,
            long rows,
            long durationMs,
            double rowsPerSecond,
            String fallbackReason
    ) {
        public static TableLoadStats of(String table, String loader, long rows, long durationMs, String fallbackReason) {
            long safeMs = Math.max(0L, durationMs);
            double rps = safeMs > 0 ? (rows * 1000.0) / safeMs : rows;
            return new TableLoadStats(table, loader, rows, safeMs, Math.round(rps * 10.0) / 10.0, fallbackReason);
        }
    }

    public BulkLoadReport {
        requestedMode = requestedMode == null ? BulkLoadMode.AUTO : requestedMode;
        tables = tables == null ? List.of() : List.copyOf(tables);
        notes = notes == null ? List.of() : List.copyOf(notes);
    }

    public static BulkLoadReport fromEntries(BulkLoadMode mode, List<TableLoadStats> entries, long wallDurationMs) {
        if (entries == null || entries.isEmpty()) {
            return new BulkLoadReport(mode, 0L, Math.max(0L, wallDurationMs), 0.0, List.of(), List.of());
        }
        long rows = 0L;
        long sumMs = 0L;
        Set<String> noteSet = new LinkedHashSet<>();
        for (TableLoadStats e : entries) {
            rows += e.rows();
            sumMs += e.durationMs();
            if (e.fallbackReason() != null && !e.fallbackReason().isBlank()) {
                noteSet.add(e.table() + ": " + e.fallbackReason());
            }
        }
        long effectiveMs = wallDurationMs > 0 ? wallDurationMs : sumMs;
        double rps = effectiveMs > 0 ? (rows * 1000.0) / effectiveMs : rows;
        return new BulkLoadReport(
                mode,
                rows,
                Math.max(0L, effectiveMs),
                Math.round(rps * 10.0) / 10.0,
                entries,
                new ArrayList<>(noteSet)
        );
    }

    public static BulkLoadReport merge(BulkLoadMode mode, List<BulkLoadReport> reports) {
        List<TableLoadStats> all = new ArrayList<>();
        long maxMs = 0L;
        for (BulkLoadReport r : reports) {
            if (r == null) continue;
            all.addAll(r.tables());
            maxMs += r.durationMs();
        }
        return fromEntries(mode, all, maxMs);
    }

    /**
     * Returns a concise, honest UI badge describing bulk-load support for the given dialect.
     */
    public static String capabilityLabel(DialectType dialect) {
        return capabilityLabelForDialect(DialectId.from(dialect));
    }

    public static String capabilityLabelForDialect(DialectId dialectId) {
        if (dialectId == null) return "JDBC Batch";
        return switch (dialectId.id()) {
            case "POSTGRESQL", "COCKROACHDB" -> "Native COPY API + \\copy script";
            case "MYSQL", "MARIADB" -> "In-memory LOAD DATA (opt-in) + rewriteBatched";
            case "SQL_SERVER" -> "Native SQLServerBulkCopy + bcp script";
            case "ORACLE" -> "JDBC Batch + sqlldr .ctl scripts";
            case "DB2_LUW", "DB2_ZOS" -> "JDBC Batch + LOAD OF DEL scripts";
            case "DUCKDB" -> "JDBC Batch + COPY PARQUET scripts";
            default -> "JDBC Batch";
        };
    }
}
