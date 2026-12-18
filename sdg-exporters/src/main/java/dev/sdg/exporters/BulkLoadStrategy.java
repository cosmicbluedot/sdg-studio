package dev.sdg.exporters;

import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.LogicalType;
import dev.sdg.core.schema.TableDef;

import java.sql.Connection;
import java.util.List;

/**
 * Selects the fastest eligible native {@link BulkTableWriter} for a table and dialect, returning
 * an explicit fallback reason whenever standard/tuned JDBC batching should be used instead.
 */
public final class BulkLoadStrategy {

    private BulkLoadStrategy() {}

    public record Selection(BulkTableWriter writer, String fallbackReason) {
        public boolean isNative() {
            return writer != null;
        }
    }

    /**
     * Checks per-table eligibility and attempts to open a native streaming bulk writer.
     *
     * @param ownsManifest when {@code false}, the caller ({@link JdbcBatchExporter} or parallel
     *                     coordinator) owns and closes {@code manifestWriter}
     */
    public static Selection trySelectNative(
            Connection connection,
            DialectType dialect,
            TableDef table,
            BulkLoadOptions options,
            RunManifest.Writer manifestWriter,
            boolean ownsManifest,
            boolean hasActiveParentRemap
    ) {
        BulkLoadOptions opts = options != null ? options : BulkLoadOptions.defaults();
        if (opts.mode() == BulkLoadMode.JDBC_BATCH) {
            return new Selection(null, null);
        }
        if (connection == null || dialect == null || table == null) {
            return new Selection(null, "Missing connection, dialect, or table metadata");
        }
        if (hasActiveParentRemap) {
            return new Selection(null, "Parent IDENTITY key was remapped; using JDBC batch for FK remapping");
        }

        ColumnDef identityPk = findSingleIdentityPk(table);
        if (identityPk != null && !opts.preserveSourceIds()) {
            return new Selection(null, "Table has DB-assigned IDENTITY PK '" + identityPk.name()
                    + "' (preserveSourceIds=false); using JDBC to capture generated keys");
        }

        String unsupportedCol = findUnsupportedColumnReason(table, dialect, opts.preserveSourceIds());
        if (unsupportedCol != null) {
            return new Selection(null, unsupportedCol);
        }

        String[] reason = new String[1];
        BulkTableWriter writer = switch (dialect) {
            case POSTGRESQL -> {
                PostgresCopyBulkWriter pg = PostgresCopyBulkWriter.tryCreate(
                        connection, opts.batchSize(), manifestWriter, ownsManifest, opts.preserveSourceIds());
                if (pg == null) {
                    reason[0] = "Connection does not wrap PostgreSQL PGConnection CopyAPI";
                }
                yield pg;
            }
            case MYSQL -> MySqlLoadDataBulkWriter.tryCreate(connection, opts, manifestWriter, ownsManifest, reason);
            case SQL_SERVER -> SqlServerBulkCopyWriter.tryCreate(connection, opts, manifestWriter, ownsManifest, reason);
            case ORACLE -> {
                reason[0] = "Oracle uses tuned JDBC batch over JDBC (use CSV + native loader scripts for sqlldr DIRECT=TRUE)";
                yield null;
            }
            case DB2_LUW, DB2_ZOS -> {
                reason[0] = "DB2 uses tuned JDBC batch over JDBC (use CSV + native loader scripts for LOAD OF DEL)";
                yield null;
            }
            case GENERIC -> {
                reason[0] = "Generic dialect uses JDBC batch";
                yield null;
            }
        };
        return new Selection(writer, writer == null ? reason[0] : null);
    }

    private static ColumnDef findSingleIdentityPk(TableDef table) {
        if (table.primaryKeyColumns().size() != 1) return null;
        return table.findColumn(table.primaryKeyColumns().getFirst())
                .filter(ColumnDef::identity)
                .orElse(null);
    }

    private static String findUnsupportedColumnReason(TableDef table, DialectType dialect, boolean includeIdentity) {
        List<ColumnDef> cols = table.directInsertColumns(includeIdentity);
        for (ColumnDef col : cols) {
            if (dialect == DialectType.MYSQL && col.logicalType() == LogicalType.BINARY) {
                return "Column '" + col.name() + "' is BINARY; using JDBC batch for MySQL";
            }
            if (dialect == DialectType.SQL_SERVER && col.logicalType() == LogicalType.XML) {
                return "Column '" + col.name() + "' is XML; using JDBC batch for SQL Server";
            }
        }
        return null;
    }
}
