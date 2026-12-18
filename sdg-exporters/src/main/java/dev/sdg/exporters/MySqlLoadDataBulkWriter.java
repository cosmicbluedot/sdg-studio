package dev.sdg.exporters;

import dev.sdg.core.config.TableMode;
import dev.sdg.core.dialect.DatabaseDialect;
import dev.sdg.core.dialect.DialectRegistry;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.generator.GeneratedRow;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.TableDef;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * High-speed MySQL / MariaDB {@code LOAD DATA LOCAL INFILE} bulk writer that streams chunked CSV
 * buffers <b>strictly from memory</b> via {@code com.mysql.cj.jdbc.JdbcStatement#setLocalInfileInputStream}
 * (zero temporary files written to disk, and never reads arbitrary filesystem paths).
 *
 * <p>Uses reflection so {@code sdg-exporters} has zero compile-time dependency on
 * {@code mysql-connector-j}. Gated behind {@link BulkLoadOptions#allowLocalInfile()} and a quick
 * pre-flight check that the server has {@code local_infile = ON}.</p>
 */
public final class MySqlLoadDataBulkWriter implements BulkTableWriter {

    private static final String VIRTUAL_FILE = "sdg_stream.csv";
    private static final String NULL_MARKER = "\\N";

    private final Connection connection;
    private final Class<?> jdbcStmtClass;
    private final Method setInfileStreamMethod;
    private final DatabaseDialect dialect = DialectRegistry.get(DialectType.MYSQL);
    private final int flushRowCount;
    private final RunManifest.Writer manifestWriter;
    private final boolean ownsManifest;
    private final boolean includeIdentityCols;

    private TableDef currentTable;
    private List<ColumnDef> currentCols;
    private String currentLoadSql;
    private final StringBuilder buffer = new StringBuilder(128 * 1024);
    private int bufferedRows;

    private MySqlLoadDataBulkWriter(
            Connection connection,
            Class<?> jdbcStmtClass,
            Method setInfileStreamMethod,
            int flushRowCount,
            RunManifest.Writer manifestWriter,
            boolean ownsManifest,
            boolean includeIdentityCols
    ) {
        this.connection = connection;
        this.jdbcStmtClass = jdbcStmtClass;
        this.setInfileStreamMethod = setInfileStreamMethod;
        this.flushRowCount = Math.max(500, flushRowCount);
        this.manifestWriter = manifestWriter;
        this.ownsManifest = ownsManifest;
        this.includeIdentityCols = includeIdentityCols;
    }

    /**
     * Attempts to create a MySQL in-memory {@code LOAD DATA LOCAL INFILE} writer.
     *
     * @return a configured writer, or {@code null} (with an explanatory message in {@code reasonOut[0]})
     * if unavailable or disabled by policy/server configuration
     */
    public static MySqlLoadDataBulkWriter tryCreate(
            Connection connection,
            BulkLoadOptions options,
            RunManifest.Writer manifestWriter,
            boolean ownsManifest,
            String[] reasonOut
    ) {
        if (options == null || !options.allowLocalInfile()) {
            setReason(reasonOut, "MySQL LOAD DATA LOCAL INFILE requires opt-in (allowLocalInfile=true); using JDBC batch");
            return null;
        }
        try {
            ClassLoader cl = connection.getClass().getClassLoader();
            Class<?> jdbcStmtClass = Class.forName("com.mysql.cj.jdbc.JdbcStatement", false, cl);
            Method setStream = jdbcStmtClass.getMethod("setLocalInfileInputStream", InputStream.class);
            try (Statement probe = connection.createStatement()) {
                if (!probe.isWrapperFor(jdbcStmtClass)) {
                    setReason(reasonOut, "Connection statement does not wrap MySQL JdbcStatement");
                    return null;
                }
                try (ResultSet rs = probe.executeQuery("SHOW VARIABLES LIKE 'local_infile'")) {
                    if (rs.next()) {
                        String val = rs.getString(2);
                        if (val != null && !val.equalsIgnoreCase("ON") && !val.equals("1")) {
                            setReason(reasonOut, "MySQL server has local_infile=" + val + "; using tuned JDBC batch");
                            return null;
                        }
                    }
                }
            }
            return new MySqlLoadDataBulkWriter(
                    connection, jdbcStmtClass, setStream, options.batchSize(),
                    manifestWriter, ownsManifest, options.preserveSourceIds());
        } catch (ClassNotFoundException e) {
            setReason(reasonOut, "MySQL Connector/J driver class not present on classpath");
            return null;
        } catch (Throwable t) {
            setReason(reasonOut, "MySQL LOAD DATA probe failed: " + t.getMessage());
            return null;
        }
    }

    static MySqlLoadDataBulkWriter createForTest(
            Connection connection,
            Class<?> stmtInterface,
            Method setStreamMethod,
            int chunkSize,
            RunManifest.Writer manifestWriter,
            boolean includeIdentityCols
    ) {
        return new MySqlLoadDataBulkWriter(connection, stmtInterface, setStreamMethod, chunkSize, manifestWriter, false, includeIdentityCols);
    }

    @Override
    public String loaderName() {
        return BulkLoadReport.LOADER_MYSQL_LOAD_DATA;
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

        StringBuilder sql = new StringBuilder("LOAD DATA LOCAL INFILE '")
                .append(VIRTUAL_FILE)
                .append("' INTO TABLE ")
                .append(dialect.formatTableName(table.id()))
                .append(" CHARACTER SET utf8mb4")
                .append(" FIELDS TERMINATED BY ',' OPTIONALLY ENCLOSED BY '\"' ESCAPED BY '\\\\'")
                .append(" LINES TERMINATED BY '\\n' (");
        for (int i = 0; i < currentCols.size(); i++) {
            if (i > 0) sql.append(", ");
            sql.append(dialect.quoteIdentifier(currentCols.get(i).name()));
        }
        sql.append(')');
        currentLoadSql = sql.toString();
    }

    @Override
    public void onRow(GeneratedRow row) {
        if (currentTable == null) return;
        for (int i = 0; i < currentCols.size(); i++) {
            if (i > 0) buffer.append(',');
            appendEscapedValue(buffer, row.get(currentCols.get(i).name()));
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
        try {
            if (bufferedRows > 0) {
                flushBuffer();
            }
            if (!connection.getAutoCommit()) {
                connection.commit();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("MySQL LOAD DATA commit failed for " + table.id() + ": " + e.getMessage(), e);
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
        byte[] bytes = buffer.toString().getBytes(StandardCharsets.UTF_8);
        try (Statement st = connection.createStatement()) {
            Object unwrapped = st.unwrap(jdbcStmtClass);
            try (ByteArrayInputStream in = new ByteArrayInputStream(bytes)) {
                setInfileStreamMethod.invoke(unwrapped, in);
                st.execute(currentLoadSql);
            } finally {
                try {
                    setInfileStreamMethod.invoke(unwrapped, new Object[]{null});
                } catch (Throwable ignored) {}
            }
            if (!connection.getAutoCommit()) {
                connection.commit();
            }
            buffer.setLength(0);
            bufferedRows = 0;
        } catch (Exception e) {
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            throw new IllegalStateException("MySQL LOAD DATA failed for " + currentTable.id() + ": " + cause.getMessage(), cause);
        }
    }

    static void appendEscapedValue(StringBuilder sb, Object val) {
        if (val == null) {
            sb.append(NULL_MARKER);
            return;
        }
        if (val instanceof Boolean b) {
            sb.append(b ? '1' : '0');
            return;
        }
        String s = (val instanceof LocalDateTime ldt)
                ? ldt.toString().replace('T', ' ')
                : val.toString();
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '\\' -> sb.append("\\\\");
                case '"' -> sb.append("\\\"");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\0' -> sb.append("\\0");
                default -> sb.append(c);
            }
        }
        sb.append('"');
    }

    private static void setReason(String[] out, String msg) {
        if (out != null && out.length > 0) out[0] = msg;
    }
}
