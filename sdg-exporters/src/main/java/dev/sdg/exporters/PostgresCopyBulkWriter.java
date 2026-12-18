package dev.sdg.exporters;

import dev.sdg.core.config.TableMode;
import dev.sdg.core.dialect.DatabaseDialect;
import dev.sdg.core.dialect.DialectRegistry;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.generator.GeneratedRow;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.TableDef;

import java.io.IOException;
import java.io.StringReader;
import java.io.UncheckedIOException;
import java.lang.reflect.Method;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Ultra-fast PostgreSQL {@code COPY ... FROM STDIN (FORMAT csv)} bulk writer (~15x-30x faster
 * than row-by-row JDBC INSERTs) that streams chunked CSV buffers directly into PostgreSQL's native
 * {@code CopyManager} while still recording inserted primary keys into a {@link RunManifest} for
 * surgical rollback.
 * <p>
 * Uses reflection against {@code org.postgresql.PGConnection} / {@code org.postgresql.copy.CopyManager}
 * so {@code sdg-exporters} has zero hard compile dependency on PostgreSQL internals and works even
 * with dynamically loaded drivers.
 */
public final class PostgresCopyBulkWriter implements BulkTableWriter {

    private static final String NULL_MARKER = "\\N";
    private static final HexFormat HEX = HexFormat.of();

    private final Connection connection;
    private final Object copyManager;
    private final Method copyInMethod;
    private final DatabaseDialect dialect = DialectRegistry.get(DialectType.POSTGRESQL);
    private final int flushRowCount;
    private final RunManifest.Writer manifestWriter;
    private final boolean ownsManifest;
    private final boolean includeIdentityCols;

    private TableDef currentTable;
    private List<ColumnDef> currentCols;
    private String currentCopySql;
    private final StringBuilder buffer = new StringBuilder(128 * 1024);
    private int bufferedRows;

    private PostgresCopyBulkWriter(
            Connection connection,
            Object copyManager,
            Method copyInMethod,
            int flushRowCount,
            RunManifest.Writer manifestWriter,
            boolean ownsManifest,
            boolean includeIdentityCols
    ) {
        this.connection = connection;
        this.copyManager = copyManager;
        this.copyInMethod = copyInMethod;
        this.flushRowCount = Math.max(500, flushRowCount);
        this.manifestWriter = manifestWriter;
        this.ownsManifest = ownsManifest;
        this.includeIdentityCols = includeIdentityCols;
    }

    /**
     * Attempts to create a native PostgreSQL {@code CopyManager}-backed bulk writer.
     * Returns {@code null} if the connection is not a PostgreSQL {@code PGConnection}.
     */
    public static PostgresCopyBulkWriter tryCreate(
            Connection connection,
            int chunkSize,
            RunManifest.Writer manifestWriter
    ) {
        return tryCreate(connection, chunkSize, manifestWriter, true, true);
    }

    /**
     * Attempts to create a native PostgreSQL {@code CopyManager}-backed bulk writer with explicit
     * manifest ownership and identity-column inclusion control.
     */
    public static PostgresCopyBulkWriter tryCreate(
            Connection connection,
            int chunkSize,
            RunManifest.Writer manifestWriter,
            boolean ownsManifest,
            boolean includeIdentityCols
    ) {
        try {
            Class<?> pgConnClass = Class.forName("org.postgresql.PGConnection", false, connection.getClass().getClassLoader());
            if (!connection.isWrapperFor(pgConnClass)) {
                return null;
            }
            Object pgConn = connection.unwrap(pgConnClass);
            Method getCopyApi = pgConnClass.getMethod("getCopyAPI");
            Object copyMgr = getCopyApi.invoke(pgConn);
            Method copyIn = copyMgr.getClass().getMethod("copyIn", String.class, java.io.Reader.class);
            return new PostgresCopyBulkWriter(connection, copyMgr, copyIn, chunkSize, manifestWriter, ownsManifest, includeIdentityCols);
        } catch (Throwable ignored) {
            return null;
        }
    }

    static PostgresCopyBulkWriter createForTest(
            Connection connection,
            Object copyManager,
            Method copyInMethod,
            int chunkSize,
            RunManifest.Writer manifestWriter,
            boolean includeIdentityCols
    ) {
        return new PostgresCopyBulkWriter(connection, copyManager, copyInMethod, chunkSize, manifestWriter, false, includeIdentityCols);
    }

    @Override
    public String loaderName() {
        return BulkLoadReport.LOADER_PG_COPY;
    }

    /**
     * Optimizes MySQL JDBC URLs with {@code rewriteBatchedStatements=true} for ~10x faster JDBC batching.
     */
    public static String optimizeTargetJdbcUrl(String jdbcUrl, DialectType dialectType) {
        if (jdbcUrl == null || dialectType != DialectType.MYSQL) return jdbcUrl;
        if (jdbcUrl.toLowerCase().contains("rewritebatchedstatements")) return jdbcUrl;
        return jdbcUrl + (jdbcUrl.contains("?") ? "&" : "?") + "rewriteBatchedStatements=true";
    }

    @Override
    public void onTableStart(TableDef table, TableMode mode) {
        if (mode == TableMode.SKIP || mode == TableMode.EXISTING_DB) {
            currentTable = null;
            return;
        }
        currentTable = table;
        currentCols = table.directInsertColumns(includeIdentityCols);
        buffer.setLength(0);
        bufferedRows = 0;

        StringBuilder sql = new StringBuilder("COPY ")
                .append(dialect.formatTableName(table.id()))
                .append(" (");
        for (int i = 0; i < currentCols.size(); i++) {
            if (i > 0) sql.append(", ");
            sql.append(dialect.quoteIdentifier(currentCols.get(i).name()));
        }
        sql.append(") FROM STDIN WITH (FORMAT csv, NULL '").append(NULL_MARKER).append("')");
        currentCopySql = sql.toString();
    }

    @Override
    public void onRow(GeneratedRow row) {
        if (currentTable == null) return;
        for (int i = 0; i < currentCols.size(); i++) {
            if (i > 0) buffer.append(',');
            Object val = row.get(currentCols.get(i).name());
            appendCsvValue(buffer, val);
        }
        buffer.append('\n');
        bufferedRows++;

        if (manifestWriter != null && !currentTable.primaryKeyColumns().isEmpty()) {
            try {
                Map<String, Object> pk = new LinkedHashMap<>();
                for (String pkCol : currentTable.primaryKeyColumns()) {
                    pk.put(pkCol, row.get(pkCol));
                }
                manifestWriter.recordInsertedPk(currentTable.id(), pk);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }

        if (bufferedRows >= flushRowCount) {
            flushBuffer();
        }
    }

    @Override
    public void onTableEnd(TableDef table, long rowsEmitted) {
        if (currentTable == null) return;
        if (bufferedRows > 0) {
            flushBuffer();
        }
        try {
            if (!connection.getAutoCommit()) {
                connection.commit();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("PostgreSQL COPY commit failed for " + table.id() + ": " + e.getMessage(), e);
        } finally {
            currentTable = null;
        }
    }

    @Override
    public void close() throws IOException {
        if (ownsManifest && manifestWriter != null) {
            manifestWriter.close();
        }
    }

    private void flushBuffer() {
        try {
            copyInMethod.invoke(copyManager, currentCopySql, new StringReader(buffer.toString()));
            if (!connection.getAutoCommit()) {
                connection.commit();
            }
            buffer.setLength(0);
            bufferedRows = 0;
        } catch (Exception e) {
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            throw new IllegalStateException("PostgreSQL COPY failed for " + currentTable.id() + ": " + cause.getMessage(), cause);
        }
    }

    static void appendCsvValue(StringBuilder sb, Object val) {
        if (val == null) {
            sb.append(NULL_MARKER);
            return;
        }
        if (val instanceof byte[] bytes) {
            sb.append("\\x").append(HEX.formatHex(bytes));
            return;
        }
        String s = val.toString();
        boolean needsQuote = s.equals(NULL_MARKER)
                || s.indexOf(',') >= 0 || s.indexOf('"') >= 0
                || s.indexOf('\n') >= 0 || s.indexOf('\r') >= 0;
        if (!needsQuote) {
            sb.append(s);
            return;
        }
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '"') sb.append("\"\"");
            else sb.append(c);
        }
        sb.append('"');
    }
}
