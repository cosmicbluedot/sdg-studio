package dev.sdg.exporters;

import dev.sdg.core.dialect.DatabaseDialect;
import dev.sdg.core.dialect.DialectId;
import dev.sdg.core.dialect.DialectRegistry;
import dev.sdg.core.schema.TableId;

import java.io.IOException;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.*;

/**
 * Surgically deletes ONLY the rows inserted during a specific run by replaying its
 * {@link RunManifest} in reverse foreign-key order with chunked commits, safely breaking
 * self-referencing FKs before deleting rows in reverse insertion order.
 */
public final class JdbcRunRollback {

    public record RollbackResult(
            String runId,
            long totalDeleted,
            Map<String, Long> deletedByTable
    ) {}

    public RollbackResult rollback(Connection connection, Path manifestPath, int chunkCommitSize)
            throws IOException, SQLException {
        RunManifest.LoadedManifest loaded = RunManifest.read(manifestPath);
        DialectId dialectId = loaded.header().dialectId();
        DatabaseDialect dialect = DialectRegistry.get(dialectId);
        int chunk = Math.max(1, chunkCommitSize);

        boolean originalAutoCommit = connection.getAutoCommit();
        connection.setAutoCommit(false);

        Map<String, Long> deletedByTable = new LinkedHashMap<>();
        long totalDeleted = 0;

        try {
            // Order tables by manifest deleteOrder first, then any remaining tables in manifest
            List<TableId> orderedTables = new ArrayList<>();
            for (String name : loaded.header().deleteOrder()) {
                orderedTables.add(TableId.parse(name, null));
            }
            for (TableId tid : loaded.pksByTable().keySet()) {
                if (!orderedTables.contains(tid)) orderedTables.add(tid);
            }

            for (TableId tableId : orderedTables) {
                List<Map<String, Object>> pkRows = loaded.pksByTable().get(tableId);
                if (pkRows == null || pkRows.isEmpty()) continue;

                List<String> pkCols = new ArrayList<>(pkRows.getFirst().keySet());

                // 1. Break any self-referencing FK pointers on the rows we are about to delete
                List<String> selfRefCols = findSelfReferencingFkColumns(connection, dialect, tableId);
                if (!selfRefCols.isEmpty()) {
                    nullSelfReferences(connection, dialect, tableId, selfRefCols, pkCols, pkRows, chunk);
                }

                // 2. Delete inserted PKs in reverse insertion order (children before earlier-inserted parents)
                StringBuilder sql = new StringBuilder("DELETE FROM ")
                        .append(dialect.formatTableName(tableId))
                        .append(" WHERE ");
                for (int i = 0; i < pkCols.size(); i++) {
                    if (i > 0) sql.append(" AND ");
                    sql.append(dialect.quoteIdentifier(pkCols.get(i))).append(" = ?");
                }

                long tableDeleted = 0;
                int pending = 0;
                try (PreparedStatement ps = connection.prepareStatement(sql.toString())) {
                    for (int rowIdx = pkRows.size() - 1; rowIdx >= 0; rowIdx--) {
                        Map<String, Object> pk = pkRows.get(rowIdx);
                        for (int i = 0; i < pkCols.size(); i++) {
                            ps.setObject(i + 1, pk.get(pkCols.get(i)));
                        }
                        ps.addBatch();
                        pending++;
                        if (pending >= chunk) {
                            tableDeleted += sumCounts(ps.executeBatch());
                            connection.commit();
                            pending = 0;
                        }
                    }
                    if (pending > 0) {
                        tableDeleted += sumCounts(ps.executeBatch());
                        connection.commit();
                    }
                }
                deletedByTable.put(tableId.qualifiedName(), tableDeleted);
                totalDeleted += tableDeleted;
            }
        } catch (SQLException e) {
            try {
                connection.rollback();
            } catch (SQLException ignored) {}
            throw e;
        } finally {
            connection.setAutoCommit(originalAutoCommit);
        }

        return new RollbackResult(loaded.header().runId(), totalDeleted, deletedByTable);
    }

    private static List<String> findSelfReferencingFkColumns(
            Connection connection,
            DatabaseDialect dialect,
            TableId tableId
    ) {
        List<String> cols = new ArrayList<>();
        try {
            DatabaseMetaData meta = connection.getMetaData();
            boolean catalogIsSchema = dialect.capabilities().catalogIsSchema();
            String catalog = catalogIsSchema ? tableId.schema() : connection.getCatalog();
            String schema = catalogIsSchema ? null : tableId.schema();
            try (ResultSet rs = meta.getImportedKeys(catalog, schema, tableId.name())) {
                while (rs.next()) {
                    String pkTable = rs.getString("PKTABLE_NAME");
                    String fkTable = rs.getString("FKTABLE_NAME");
                    String pkSchema = catalogIsSchema ? rs.getString("PKTABLE_CAT") : rs.getString("PKTABLE_SCHEM");
                    String fkSchema = catalogIsSchema ? rs.getString("FKTABLE_CAT") : rs.getString("FKTABLE_SCHEM");
                    boolean sameTable = pkTable != null && pkTable.equalsIgnoreCase(fkTable);
                    boolean sameSchema = (pkSchema == null && fkSchema == null)
                            || (pkSchema != null && pkSchema.equalsIgnoreCase(fkSchema));
                    if (sameTable && sameSchema) {
                        String fkCol = rs.getString("FKCOLUMN_NAME");
                        if (fkCol != null && !cols.contains(fkCol)) {
                            cols.add(fkCol);
                        }
                    }
                }
            }
        } catch (SQLException ignored) {
            // Fall back to reverse-order delete if metadata lookup fails
        }
        return cols;
    }

    private static void nullSelfReferences(
            Connection connection,
            DatabaseDialect dialect,
            TableId tableId,
            List<String> selfRefCols,
            List<String> pkCols,
            List<Map<String, Object>> pkRows,
            int chunk
    ) throws SQLException {
        StringBuilder upd = new StringBuilder("UPDATE ")
                .append(dialect.formatTableName(tableId))
                .append(" SET ");
        for (int i = 0; i < selfRefCols.size(); i++) {
            if (i > 0) upd.append(", ");
            upd.append(dialect.quoteIdentifier(selfRefCols.get(i))).append(" = NULL");
        }
        upd.append(" WHERE ");
        for (int i = 0; i < pkCols.size(); i++) {
            if (i > 0) upd.append(" AND ");
            upd.append(dialect.quoteIdentifier(pkCols.get(i))).append(" = ?");
        }

        int pending = 0;
        try (PreparedStatement ps = connection.prepareStatement(upd.toString())) {
            for (Map<String, Object> pk : pkRows) {
                for (int i = 0; i < pkCols.size(); i++) {
                    ps.setObject(i + 1, pk.get(pkCols.get(i)));
                }
                ps.addBatch();
                pending++;
                if (pending >= chunk) {
                    ps.executeBatch();
                    connection.commit();
                    pending = 0;
                }
            }
            if (pending > 0) {
                ps.executeBatch();
                connection.commit();
            }
        }
    }

    private static long sumCounts(int[] counts) {
        long sum = 0;
        for (int c : counts) {
            if (c > 0) sum += c;
            else if (c == PreparedStatement.SUCCESS_NO_INFO) sum += 1;
        }
        return sum;
    }
}
