package dev.sdg.exporters;

import dev.sdg.core.dialect.DialectId;
import dev.sdg.core.dialect.DialectType;

import java.util.Locale;

/**
 * Configuration knobs controlling native bulk loading and JDBC URL throughput tuning.
 */
public record BulkLoadOptions(
        BulkLoadMode mode,
        int batchSize,
        boolean preserveSourceIds,
        boolean allowLocalInfile,
        boolean tableLock
) {
    public BulkLoadOptions {
        mode = mode == null ? BulkLoadMode.AUTO : mode;
        batchSize = Math.clamp(batchSize <= 0 ? 2_000 : batchSize, 100, 100_000);
    }

    public static BulkLoadOptions defaults() {
        return new BulkLoadOptions(BulkLoadMode.AUTO, 2_000, false, false, false);
    }

    public static BulkLoadOptions jdbcBatch() {
        return new BulkLoadOptions(BulkLoadMode.JDBC_BATCH, 2_000, false, false, false);
    }

    public static BulkLoadOptions of(BulkLoadMode mode, int batchSize, boolean preserveSourceIds, boolean allowLocalInfile) {
        return new BulkLoadOptions(mode, batchSize, preserveSourceIds, allowLocalInfile, false);
    }

    /**
     * Appends safe, driver-native batch throughput parameters to a target JDBC URL without
     * overriding parameters already supplied by the caller.
     *
     * <p>For MySQL, {@code allowLoadLocalInfile=true} is added <b>only</b> when
     * {@link #allowLocalInfile()} is explicitly enabled by the user (and {@link MySqlLoadDataBulkWriter}
     * always binds an in-memory {@code InputStream} rather than reading local filesystem paths).</p>
     */
    public static String optimizeJdbcUrl(String jdbcUrl, DialectType dialect, BulkLoadOptions options) {
        return optimizeJdbcUrlForDialect(jdbcUrl, dialect == null ? null : DialectId.from(dialect), options);
    }

    public static String optimizeJdbcUrlForDialect(String jdbcUrl, DialectId dialect, BulkLoadOptions options) {
        if (jdbcUrl == null || jdbcUrl.isBlank() || dialect == null) {
            return jdbcUrl;
        }
        BulkLoadOptions opts = options != null ? options : defaults();
        String lower = jdbcUrl.toLowerCase(Locale.ROOT);
        if (lower.startsWith("jdbc:h2:")) {
            return jdbcUrl;
        }
        return switch (dialect.id()) {
            case "POSTGRESQL", "COCKROACHDB" -> appendQueryParam(jdbcUrl, "reWriteBatchedInserts", "true");
            case "MYSQL", "MARIADB" -> {
                String out = appendQueryParam(jdbcUrl, "rewriteBatchedStatements", "true");
                if (opts.allowLocalInfile() && opts.mode() != BulkLoadMode.JDBC_BATCH) {
                    out = appendQueryParam(out, "allowLoadLocalInfile", "true");
                }
                yield out;
            }
            case "SQL_SERVER" -> appendSemicolonParam(jdbcUrl, "useBulkCopyForBatchInsert", "true");
            default -> jdbcUrl;
        };
    }

    /**
     * Returns {@code true} when the given JDBC URL carries a dialect-specific batch-rewriting hint.
     */
    public static boolean isTunedJdbcUrl(String jdbcUrl, DialectType dialect) {
        return isTunedJdbcUrlForDialect(jdbcUrl, dialect == null ? null : DialectId.from(dialect));
    }

    public static boolean isTunedJdbcUrlForDialect(String jdbcUrl, DialectId dialect) {
        if (jdbcUrl == null || dialect == null) return false;
        String lower = jdbcUrl.toLowerCase(Locale.ROOT);
        return switch (dialect.id()) {
            case "POSTGRESQL", "COCKROACHDB" -> lower.contains("rewritebatchedinserts=true");
            case "MYSQL", "MARIADB" -> lower.contains("rewritebatchedstatements=true");
            case "SQL_SERVER" -> lower.contains("usebulkcopyforbatchinsert=true");
            default -> false;
        };
    }

    private static String appendQueryParam(String url, String key, String value) {
        if (url.toLowerCase(Locale.ROOT).contains(key.toLowerCase(Locale.ROOT) + "=")) {
            return url;
        }
        return url + (url.contains("?") ? "&" : "?") + key + "=" + value;
    }

    private static String appendSemicolonParam(String url, String key, String value) {
        if (url.toLowerCase(Locale.ROOT).contains(key.toLowerCase(Locale.ROOT) + "=")) {
            return url;
        }
        return url.endsWith(";") ? url + key + "=" + value : url + ";" + key + "=" + value;
    }
}
