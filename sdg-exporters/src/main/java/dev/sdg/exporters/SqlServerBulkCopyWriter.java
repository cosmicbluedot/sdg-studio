package dev.sdg.exporters;

import dev.sdg.core.config.TableMode;
import dev.sdg.core.dialect.DatabaseDialect;
import dev.sdg.core.dialect.DialectRegistry;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.generator.GeneratedRow;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.TableDef;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.Date;
import java.sql.SQLException;
import java.sql.Time;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Native Microsoft SQL Server {@code SQLServerBulkCopy} streaming writer backed by an in-memory
 * {@code ISQLServerBulkData} dynamic proxy (zero temporary files, zero compile-time dependency on
 * {@code mssql-jdbc}, compatible with runtime-loaded JARs in {@code ./drivers/}).
 */
public final class SqlServerBulkCopyWriter implements BulkTableWriter {

    private final Connection connection;
    private final Object sqlServerConnection;
    private final ClassLoader driverClassLoader;
    private final Constructor<?> bulkCopyCtor;
    private final Class<?> bulkDataInterface;
    private final Class<?> bulkOptionsClass;
    private final Method setDestTable;
    private final Method setBulkOptions;
    private final Method addColumnMapping;
    private final Method writeToServer;
    private final Method closeBulkCopy;
    private final Method optSetBatchSize;
    private final Method optSetKeepIdentity;
    private final Method optSetKeepNulls;
    private final Method optSetTableLock;
    private final Method optSetCheckConstraints;

    private final DatabaseDialect dialect = DialectRegistry.get(DialectType.SQL_SERVER);
    private final BulkLoadOptions options;
    private final int flushRowCount;
    private final RunManifest.Writer manifestWriter;
    private final boolean ownsManifest;

    private TableDef currentTable;
    private List<ColumnDef> currentCols;
    private Set<Integer> currentOrdinals;
    private final List<Object[]> chunkRows = new ArrayList<>();

    private SqlServerBulkCopyWriter(
            Connection connection,
            Object sqlServerConnection,
            ClassLoader driverClassLoader,
            Constructor<?> bulkCopyCtor,
            Class<?> bulkDataInterface,
            Class<?> bulkOptionsClass,
            BulkLoadOptions options,
            RunManifest.Writer manifestWriter,
            boolean ownsManifest
    ) throws NoSuchMethodException {
        this.connection = connection;
        this.sqlServerConnection = sqlServerConnection;
        this.driverClassLoader = driverClassLoader;
        this.bulkCopyCtor = bulkCopyCtor;
        this.bulkDataInterface = bulkDataInterface;
        this.bulkOptionsClass = bulkOptionsClass;
        this.options = options;
        this.flushRowCount = Math.max(500, options.batchSize());
        this.manifestWriter = manifestWriter;
        this.ownsManifest = ownsManifest;

        Class<?> bulkCopyClass = bulkCopyCtor.getDeclaringClass();
        this.setDestTable = bulkCopyClass.getMethod("setDestinationTableName", String.class);
        this.setBulkOptions = bulkCopyClass.getMethod("setBulkCopyOptions", bulkOptionsClass);
        this.addColumnMapping = bulkCopyClass.getMethod("addColumnMapping", int.class, String.class);
        this.writeToServer = bulkCopyClass.getMethod("writeToServer", bulkDataInterface);
        this.closeBulkCopy = bulkCopyClass.getMethod("close");

        this.optSetBatchSize = bulkOptionsClass.getMethod("setBatchSize", int.class);
        this.optSetKeepIdentity = bulkOptionsClass.getMethod("setKeepIdentity", boolean.class);
        this.optSetKeepNulls = bulkOptionsClass.getMethod("setKeepNulls", boolean.class);
        this.optSetTableLock = bulkOptionsClass.getMethod("setTableLock", boolean.class);
        this.optSetCheckConstraints = bulkOptionsClass.getMethod("setCheckConstraints", boolean.class);
    }

    /**
     * Attempts to create a SQL Server native {@code SQLServerBulkCopy} writer for the connection.
     */
    public static SqlServerBulkCopyWriter tryCreate(
            Connection connection,
            BulkLoadOptions options,
            RunManifest.Writer manifestWriter,
            boolean ownsManifest,
            String[] reasonOut
    ) {
        try {
            ClassLoader cl = connection.getClass().getClassLoader();
            Class<?> isqlConnClass = Class.forName("com.microsoft.sqlserver.jdbc.ISQLServerConnection", false, cl);
            if (!connection.isWrapperFor(isqlConnClass)) {
                setReason(reasonOut, "Connection does not wrap SQL Server ISQLServerConnection");
                return null;
            }
            Object unwrapped = connection.unwrap(isqlConnClass);
            Class<?> bulkCopyClass = Class.forName("com.microsoft.sqlserver.jdbc.SQLServerBulkCopy", false, cl);
            Class<?> bulkDataClass = Class.forName("com.microsoft.sqlserver.jdbc.ISQLServerBulkData", false, cl);
            Class<?> bulkOptionsClass = Class.forName("com.microsoft.sqlserver.jdbc.SQLServerBulkCopyOptions", false, cl);
            Constructor<?> ctor = bulkCopyClass.getConstructor(Connection.class);
            BulkLoadOptions eff = options != null ? options : BulkLoadOptions.defaults();
            return new SqlServerBulkCopyWriter(
                    connection, unwrapped, cl, ctor, bulkDataClass, bulkOptionsClass,
                    eff, manifestWriter, ownsManifest);
        } catch (ClassNotFoundException e) {
            setReason(reasonOut, "mssql-jdbc driver not present on classpath");
            return null;
        } catch (Throwable t) {
            setReason(reasonOut, "SQLServerBulkCopy initialization failed: " + t.getMessage());
            return null;
        }
    }

    static SqlServerBulkCopyWriter createForTest(
            Connection connection,
            Constructor<?> bulkCopyCtor,
            Class<?> bulkDataInterface,
            Class<?> bulkOptionsClass,
            BulkLoadOptions options,
            RunManifest.Writer manifestWriter
    ) throws NoSuchMethodException {
        return new SqlServerBulkCopyWriter(
                connection, connection, bulkDataInterface.getClassLoader(),
                bulkCopyCtor, bulkDataInterface, bulkOptionsClass,
                options, manifestWriter, false);
    }

    @Override
    public String loaderName() {
        return BulkLoadReport.LOADER_MSSQL_BULK_COPY;
    }

    @Override
    public void onTableStart(TableDef table, TableMode mode) {
        if (mode == TableMode.SKIP || mode == TableMode.EXISTING_DB) {
            currentTable = null;
            return;
        }
        currentTable = table;
        currentCols = table.directInsertColumns(options.preserveSourceIds());
        Set<Integer> ordinals = new LinkedHashSet<>();
        for (int i = 1; i <= currentCols.size(); i++) {
            ordinals.add(i);
        }
        currentOrdinals = Collections.unmodifiableSet(ordinals);
        chunkRows.clear();
    }

    @Override
    public void onRow(GeneratedRow row) {
        if (currentTable == null) return;
        Object[] values = new Object[currentCols.size()];
        for (int i = 0; i < currentCols.size(); i++) {
            values[i] = convertForBulkCopy(row.get(currentCols.get(i).name()));
        }
        chunkRows.add(values);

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

        if (chunkRows.size() >= flushRowCount) {
            flushChunk();
        }
    }

    @Override
    public void onTableEnd(TableDef table, long rowsEmitted) {
        if (currentTable == null) return;
        try {
            if (!chunkRows.isEmpty()) {
                flushChunk();
            }
            if (!connection.getAutoCommit()) {
                connection.commit();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("SQLServerBulkCopy commit failed for " + table.id() + ": " + e.getMessage(), e);
        } finally {
            currentTable = null;
            chunkRows.clear();
        }
    }

    @Override
    public void close() throws IOException {
        if (ownsManifest && manifestWriter != null) {
            manifestWriter.close();
        }
    }

    private void flushChunk() {
        Object bulkCopy = null;
        try {
            bulkCopy = bulkCopyCtor.newInstance(sqlServerConnection);
            Object opts = bulkOptionsClass.getDeclaredConstructor().newInstance();
            optSetBatchSize.invoke(opts, flushRowCount);
            optSetKeepIdentity.invoke(opts, options.preserveSourceIds());
            optSetKeepNulls.invoke(opts, true);
            optSetTableLock.invoke(opts, options.tableLock());
            optSetCheckConstraints.invoke(opts, true);
            setBulkOptions.invoke(bulkCopy, opts);
            setDestTable.invoke(bulkCopy, dialect.formatTableName(currentTable.id()));
            for (int i = 0; i < currentCols.size(); i++) {
                addColumnMapping.invoke(bulkCopy, i + 1, currentCols.get(i).name());
            }
            Object dataProxy = buildBulkDataProxy(currentCols, currentOrdinals, chunkRows);
            writeToServer.invoke(bulkCopy, dataProxy);
            if (!connection.getAutoCommit()) {
                connection.commit();
            }
            chunkRows.clear();
        } catch (ReflectiveOperationException | SQLException e) {
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            throw new IllegalStateException("SQLServerBulkCopy failed for " + currentTable.id() + ": " + cause.getMessage(), cause);
        } finally {
            if (bulkCopy != null) {
                try { closeBulkCopy.invoke(bulkCopy); } catch (Throwable ignored) {}
            }
        }
    }

    private Object buildBulkDataProxy(List<ColumnDef> cols, Set<Integer> ordinals, List<Object[]> rows) {
        final int[] cursor = {-1};
        InvocationHandler handler = (_, method, args) -> switch (method.getName()) {
            case "getColumnOrdinals" -> ordinals;
            case "getColumnName" -> cols.get(((Integer) args[0]) - 1).name();
            case "getColumnType" -> jdbcType(cols.get(((Integer) args[0]) - 1));
            case "getPrecision" -> columnPrecision(cols.get(((Integer) args[0]) - 1));
            case "getScale" -> {
                Integer sc = cols.get(((Integer) args[0]) - 1).scale();
                yield sc != null && sc >= 0 ? sc : 0;
            }
            case "next" -> (++cursor[0]) < rows.size();
            case "getRowData" -> rows.get(cursor[0]);
            case "toString" -> "SdgBulkData[" + rows.size() + " rows]";
            default -> throw new UnsupportedOperationException("Unsupported ISQLServerBulkData method: " + method.getName());
        };
        return Proxy.newProxyInstance(driverClassLoader, new Class<?>[]{bulkDataInterface}, handler);
    }

    static Object convertForBulkCopy(Object val) {
        if (val == null) return null;
        return switch (val) {
            case LocalDate d -> Date.valueOf(d);
            case LocalTime t -> Time.valueOf(t);
            case LocalDateTime dt -> Timestamp.valueOf(dt);
            default -> val;
        };
    }

    static int jdbcType(ColumnDef col) {
        return switch (col.logicalType()) {
            case INTEGER -> Types.INTEGER;
            case BIGINT -> Types.BIGINT;
            case DECIMAL -> Types.DECIMAL;
            case DOUBLE -> Types.DOUBLE;
            case BOOLEAN -> Types.BIT;
            case CHAR -> Types.NCHAR;
            case STRING, UUID, JSON, XML, CLOB, ARRAY, STRUCT, VECTOR -> Types.NVARCHAR;
            case BINARY -> Types.VARBINARY;
            case DATE -> Types.DATE;
            case TIME -> Types.TIME;
            case TIMESTAMP -> Types.TIMESTAMP;
        };
    }

    static int columnPrecision(ColumnDef col) {
        return switch (col.logicalType()) {
            case DECIMAL -> col.precision() != null && col.precision() > 0 ? col.precision() : 18;
            case STRING, CHAR, JSON, UUID -> col.length() != null && col.length() > 0 ? col.length() : 4000;
            case CLOB, XML -> 0; // MAX
            case BINARY -> col.length() != null && col.length() > 0 ? col.length() : 8000;
            default -> 0;
        };
    }

    private static void setReason(String[] out, String msg) {
        if (out != null && out.length > 0) out[0] = msg;
    }
}
