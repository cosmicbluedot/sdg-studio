package dev.sdg.exporters.copymask;

import dev.sdg.core.config.TableMode;
import dev.sdg.core.dialect.DatabaseDialect;
import dev.sdg.core.dialect.DialectRegistry;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.ForeignKeyDef;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.schema.TableId;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Map;

/**
 * Dialect-aware bounded chunked {@code DELETE} cleaner for {@code CLEAN_AND_LOAD} target tables.
 * Preserves nullable self-referencing FK nulling prior to chunked deletion and commits after each
 * bounded batch to prevent transaction-log exhaustion on multi-terabyte tables.
 */
public final class ChunkedTargetCleaner {

    public static final int DEFAULT_DELETE_CHUNK_SIZE = 50_000;

    private ChunkedTargetCleaner() {}

    public static long cleanTargetTables(
            Connection connection,
            DatabaseDialect dialect,
            List<TableId> deleteOrder,
            Map<TableId, TableDef> tableDefs,
            Map<TableId, TableMode> modes,
            int deleteChunkSize
    ) throws SQLException {
        int chunkSize = deleteChunkSize > 0 ? deleteChunkSize : DEFAULT_DELETE_CHUNK_SIZE;
        long totalDeleted = 0L;

        for (TableId tableId : deleteOrder) {
            TableMode mode = modes.getOrDefault(tableId, TableMode.GENERATE);
            if (mode == TableMode.SKIP || mode == TableMode.EXISTING_DB) {
                continue;
            }
            nullifySelfReferencingFks(connection, dialect, tableId, tableDefs.get(tableId));
            totalDeleted += deleteTableInChunks(connection, dialect, tableId, chunkSize);
        }
        return totalDeleted;
    }

    static void nullifySelfReferencingFks(
            Connection connection,
            DatabaseDialect dialect,
            TableId tableId,
            TableDef def
    ) throws SQLException {
        if (def == null) {
            return;
        }
        List<String> nullableSelfRefCols = def.foreignKeys().stream()
                .filter(ForeignKeyDef::isSelfReference)
                .flatMap(fk -> fk.sourceColumns().stream())
                .filter(c -> def.findColumn(c).map(ColumnDef::nullable).orElse(false))
                .distinct()
                .toList();
        if (nullableSelfRefCols.isEmpty()) {
            return;
        }
        StringBuilder upd = new StringBuilder("UPDATE ")
                .append(dialect.formatTableName(tableId))
                .append(" SET ");
        for (int i = 0; i < nullableSelfRefCols.size(); i++) {
            if (i > 0) upd.append(", ");
            upd.append(dialect.quoteIdentifier(nullableSelfRefCols.get(i))).append(" = NULL");
        }
        try (Statement st = connection.createStatement()) {
            st.executeUpdate(upd.toString());
        }
        connection.commit();
    }

    public static long deleteTableInChunks(
            Connection connection,
            DatabaseDialect dialect,
            TableId tableId,
            int chunkSize
    ) throws SQLException {
        int effectiveChunk = chunkSize > 0 ? chunkSize : DEFAULT_DELETE_CHUNK_SIZE;
        DatabaseDialect execDialect = isH2Connection(connection) ? DialectRegistry.get(DialectType.GENERIC) : dialect;
        String sql = buildChunkDeleteSql(execDialect, tableId);
        long totalDeleted = 0L;
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            int deleted;
            do {
                ps.setInt(1, effectiveChunk);
                deleted = ps.executeUpdate();
                connection.commit();
                totalDeleted += deleted;
            } while (deleted >= effectiveChunk);
        }
        return totalDeleted;
    }

    private static boolean isH2Connection(Connection connection) {
        try {
            String product = connection.getMetaData().getDatabaseProductName();
            return product != null && product.equalsIgnoreCase("H2");
        } catch (SQLException ignored) {
            return false;
        }
    }

    public static String buildChunkDeleteSql(DatabaseDialect dialect, TableId tableId) {
        String fq = dialect.formatTableName(tableId);
        return switch (dialect.type()) {
            case POSTGRESQL -> "DELETE FROM " + fq + " WHERE ctid IN (SELECT ctid FROM " + fq + " LIMIT ?)";
            case MYSQL, GENERIC -> "DELETE FROM " + fq + " LIMIT ?";
            case SQL_SERVER -> "DELETE TOP (?) FROM " + fq;
            case ORACLE -> "DELETE FROM " + fq + " WHERE ROWNUM <= ?";
            case DB2_LUW, DB2_ZOS -> "DELETE FROM (SELECT 1 FROM " + fq + " FETCH FIRST ? ROWS ONLY) AS del_chunk";
        };
    }
}
