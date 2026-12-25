package dev.sdg.exporters;

import dev.sdg.core.dialect.DatabaseDialect;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.schema.TableId;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * Batches {@code onDeferredUpdate} SQL {@code UPDATE} statements by canonical SQL shape
 * ({@code tableId + sorted SET cols + sorted WHERE PK cols}) so multi-thousand-row cyclic FK
 * and cascading rollup updates execute in bounded JDBC batches with a single commit per chunk
 * instead of one prepare + execute + commit per row.
 */
final class DeferredUpdateBatcher {

    @FunctionalInterface
    interface ParamBinder {
        void bind(PreparedStatement ps, int index, Object value, ColumnDef col) throws SQLException;
    }

    @FunctionalInterface
    interface ValueRemapper {
        Object remap(TableDef table, String colName, Object rawVal, boolean isPk);
    }

    private final Connection connection;
    private final DatabaseDialect dialect;
    private final int batchSize;
    private final ParamBinder paramBinder;
    private final ValueRemapper valueRemapper;

    private String activeSql;
    private TableId activeTableId;
    private PreparedStatement activePs;
    private int pendingCount;

    DeferredUpdateBatcher(
            Connection connection,
            DatabaseDialect dialect,
            int batchSize,
            ParamBinder paramBinder,
            ValueRemapper valueRemapper
    ) {
        this.connection = connection;
        this.dialect = dialect;
        this.batchSize = Math.max(1, batchSize);
        this.paramBinder = paramBinder;
        this.valueRemapper = valueRemapper;
    }

    void enqueue(TableDef table, Map<String, Object> pkValues, Map<String, Object> updates) {
        if (table == null || pkValues == null || pkValues.isEmpty() || updates == null || updates.isEmpty()) {
            return;
        }
        List<String> setCols = new ArrayList<>(updates.keySet());
        List<String> pkCols = new ArrayList<>(pkValues.keySet());
        Collections.sort(setCols);
        Collections.sort(pkCols);

        String sql = buildUpdateSql(table.id(), setCols, pkCols);
        if (activePs != null && !sql.equals(activeSql)) {
            flush();
        }
        try {
            if (activePs == null) {
                activePs = connection.prepareStatement(sql);
                activeSql = sql;
                activeTableId = table.id();
            }
            int idx = 1;
            for (int i = 0; i < setCols.size(); i++) {
                String col = setCols.get(i);
                Object val = valueRemapper.remap(table, col, updates.get(col), false);
                paramBinder.bind(activePs, idx++, val, table.findColumn(col).orElse(null));
            }
            for (int i = 0; i < pkCols.size(); i++) {
                String pkCol = pkCols.get(i);
                Object pkVal = valueRemapper.remap(table, pkCol, pkValues.get(pkCol), true);
                paramBinder.bind(activePs, idx++, pkVal, table.findColumn(pkCol).orElse(null));
            }
            activePs.addBatch();
            pendingCount++;
            if (pendingCount >= batchSize) {
                flush();
            }
        } catch (SQLException e) {
            TableId failedTable = table.id();
            resetAfterError();
            throw new IllegalStateException("Failed deferred FK update on " + failedTable + ": " + e.getMessage(), e);
        }
    }

    void flush() {
        if (activePs == null) {
            pendingCount = 0;
            return;
        }
        TableId tableId = activeTableId;
        try {
            if (pendingCount > 0) {
                activePs.executeBatch();
                connection.commit();
            }
            closeActiveStatementQuietly();
        } catch (SQLException e) {
            resetAfterError();
            throw new IllegalStateException("Failed deferred FK update on " + tableId + ": " + e.getMessage(), e);
        }
    }

    private String buildUpdateSql(TableId tableId, List<String> setCols, List<String> pkCols) {
        StringBuilder sql = new StringBuilder(128)
                .append("UPDATE ")
                .append(dialect.formatTableName(tableId))
                .append(" SET ");
        for (int i = 0; i < setCols.size(); i++) {
            if (i > 0) sql.append(", ");
            sql.append(dialect.quoteIdentifier(setCols.get(i))).append(" = ?");
        }
        sql.append(" WHERE ");
        for (int i = 0; i < pkCols.size(); i++) {
            if (i > 0) sql.append(" AND ");
            sql.append(dialect.quoteIdentifier(pkCols.get(i))).append(" = ?");
        }
        return sql.toString();
    }

    private void resetAfterError() {
        pendingCount = 0;
        closeActiveStatementQuietly();
        try {
            connection.rollback();
        } catch (SQLException ignored) {
            // Preserve primary SQLException
        }
    }

    private void closeActiveStatementQuietly() {
        pendingCount = 0;
        activeSql = null;
        activeTableId = null;
        if (activePs != null) {
            try {
                activePs.close();
            } catch (SQLException ignored) {
                // Best-effort statement close
            } finally {
                activePs = null;
            }
        }
    }
}
