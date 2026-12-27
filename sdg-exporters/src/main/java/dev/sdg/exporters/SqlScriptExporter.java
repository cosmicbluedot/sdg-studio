package dev.sdg.exporters;

import dev.sdg.core.config.TableMode;
import dev.sdg.core.dialect.DatabaseDialect;
import dev.sdg.core.dialect.DialectId;
import dev.sdg.core.dialect.DialectRegistry;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.generator.GeneratedRow;
import dev.sdg.core.generator.RowSink;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.schema.TableId;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.StringWriter;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.format.DateTimeParseException;
import java.util.*;

/**
 * Streaming dialect-aware SQL script exporter generating {@code INSERT INTO ... VALUES (...);},
 * dialect-accurate transaction boundaries, and deferred cyclic {@code UPDATE} statements.
 * <p>
 * For multi-datasource projects, automatically writes one dialect-accurate SQL file per data source
 * (e.g. {@code core-db2.sql} using DB2 z/OS quoting and {@code claims-mssql.sql} using SQL Server
 * {@code [schema].[table]} quoting).
 */
public final class SqlScriptExporter implements RowSink, AutoCloseable {

    private static final String DEFAULT_BUCKET = "__default__";

    private static final class WriterState {
        final BufferedWriter writer;
        final DialectId dialect;
        boolean txnOpen;
        long stmtsSinceCommit;

        WriterState(BufferedWriter writer, DialectId dialect) {
            this.writer = writer;
            this.dialect = dialect;
        }
    }

    private final Path outputDir;
    private final Map<String, StringWriter> inMemoryBuffers;
    private final DialectId defaultDialectId;
    private final Map<String, DialectId> dataSourceDialects;
    private final boolean singleFile;
    private final int commitInterval;

    private final Map<TableId, TableDef> tableLookup = new HashMap<>();
    private final Map<String, WriterState> writersByBucket = new LinkedHashMap<>();

    private WriterState activeWriterState;
    private WriterState deferredWriter;
    private DatabaseDialect currentDialect;
    private TableDef currentTable;
    private List<ColumnDef> currentCols;
    private ColumnDef currentIdentityCol;
    private long currentIdentityMaxVal;
    private String currentInsertPrefix;

    public SqlScriptExporter(Path outputDir, DialectType dialectType, boolean singleFile, int commitInterval) throws IOException {
        this(outputDir, DialectId.from(dialectType), Map.of(), singleFile, commitInterval);
    }

    public SqlScriptExporter(Path outputDir, DialectId dialectId, boolean singleFile, int commitInterval) throws IOException {
        this(outputDir, dialectId, Map.of(), singleFile, commitInterval);
    }

    public SqlScriptExporter(
            Path outputDir,
            DialectType defaultDialectType,
            Map<String, DialectType> dataSourceDialects,
            boolean singleFile,
            int commitInterval
    ) throws IOException {
        this(outputDir, null, DialectId.from(defaultDialectType), toIdMap(dataSourceDialects), singleFile, commitInterval);
    }

    public SqlScriptExporter(
            Path outputDir,
            DialectId defaultDialectId,
            Map<String, DialectId> dataSourceDialects,
            boolean singleFile,
            int commitInterval
    ) throws IOException {
        this(outputDir, null, defaultDialectId, dataSourceDialects, singleFile, commitInterval);
    }

    /**
     * Creates a zero-disk in-memory SQL exporter that writes each data source's script into
     * {@code outBuffers} keyed by filename (e.g. {@code seed.sql} or {@code <dataSource>.sql}).
     */
    public static SqlScriptExporter inMemory(
            DialectType defaultDialectType,
            Map<String, DialectType> dataSourceDialects,
            int commitInterval,
            Map<String, StringWriter> outBuffers
    ) {
        return inMemoryWithIds(DialectId.from(defaultDialectType), toIdMap(dataSourceDialects), commitInterval, outBuffers);
    }

    public static SqlScriptExporter inMemoryWithIds(
            DialectId defaultDialectId,
            Map<String, DialectId> dataSourceDialects,
            int commitInterval,
            Map<String, StringWriter> outBuffers
    ) {
        try {
            return new SqlScriptExporter(
                    null, Objects.requireNonNull(outBuffers, "outBuffers"),
                    defaultDialectId, dataSourceDialects, true, commitInterval);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static Map<String, DialectId> toIdMap(Map<String, DialectType> legacy) {
        if (legacy == null || legacy.isEmpty()) return Map.of();
        Map<String, DialectId> out = new LinkedHashMap<>(legacy.size());
        legacy.forEach((k, v) -> out.put(k, DialectId.from(v)));
        return out;
    }

    private SqlScriptExporter(
            Path outputDir,
            Map<String, StringWriter> inMemoryBuffers,
            DialectId defaultDialectId,
            Map<String, DialectId> dataSourceDialects,
            boolean singleFile,
            int commitInterval
    ) throws IOException {
        this.outputDir = outputDir;
        this.inMemoryBuffers = inMemoryBuffers;
        this.defaultDialectId = defaultDialectId == null ? DialectId.GENERIC : defaultDialectId;
        this.dataSourceDialects = dataSourceDialects == null ? Map.of() : Map.copyOf(dataSourceDialects);
        this.singleFile = singleFile;
        this.commitInterval = Math.max(0, commitInterval);
        if (outputDir != null) {
            Files.createDirectories(outputDir);
        }
    }

    @Override
    public void onTableStart(TableDef table, TableMode mode) {
        tableLookup.put(table.id(), table);
        if (mode == TableMode.SKIP || mode == TableMode.EXISTING_DB) {
            currentTable = null;
            return;
        }
        try {
            currentTable = table;
            currentCols = table.generatableColumns();
            DialectId dt = dialectIdFor(table.id());
            currentDialect = DialectRegistry.get(dt);
            currentIdentityCol = currentCols.stream().filter(ColumnDef::identity).findFirst().orElse(null);
            currentIdentityMaxVal = 0;

            if (singleFile) {
                activeWriterState = writerStateForBucket(table.id().dataSource(), dt);
            } else {
                closeNonPooledWriter();
                Path targetFile = resolvePerTableFile(table.id());
                Path targetParent = targetFile.getParent();
                if (targetParent != null) {
                    Files.createDirectories(targetParent);
                }
                activeWriterState = new WriterState(
                        Files.newBufferedWriter(targetFile, StandardCharsets.UTF_8), dt);
            }
            BufferedWriter w = activeWriterState.writer;
            w.write("-- Table: " + table.id().sqlName()
                    + (table.id().dataSource() != null ? " [source: " + table.id().dataSource() + "]" : "")
                    + " (" + mode + ")\n");
            if (!singleFile && currentDialect.capabilities().catalogIsSchema()) {
                w.write("SET NAMES utf8mb4;\n");
            }

            if (currentIdentityCol != null) {
                if (dt.equals(DialectId.SQL_SERVER)) {
                    w.write("SET IDENTITY_INSERT " + currentDialect.formatTableName(table.id()) + " ON;\n");
                } else if (dt.equals(DialectId.DB2_LUW) || dt.equals(DialectId.DB2_ZOS)) {
                    w.write("ALTER TABLE " + currentDialect.formatTableName(table.id())
                            + " ALTER COLUMN " + currentDialect.quoteIdentifier(currentIdentityCol.name())
                            + " SET GENERATED BY DEFAULT;\n");
                }
            }

            StringBuilder prefix = new StringBuilder("INSERT INTO ")
                    .append(currentDialect.formatTableName(table.id()))
                    .append(" (");
            for (int i = 0; i < currentCols.size(); i++) {
                if (i > 0) prefix.append(", ");
                prefix.append(currentDialect.quoteIdentifier(currentCols.get(i).name()));
            }
            if (currentIdentityCol != null && (dt.equals(DialectId.POSTGRESQL) || dt.equals(DialectId.COCKROACHDB))) {
                prefix.append(") OVERRIDING SYSTEM VALUE VALUES (");
            } else {
                prefix.append(") VALUES (");
            }
            currentInsertPrefix = prefix.toString();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public void onRow(GeneratedRow row) {
        if (currentTable == null || activeWriterState == null) return;
        try {
            ensureTransactionOpen(activeWriterState);
            BufferedWriter w = activeWriterState.writer;
            w.write(currentInsertPrefix);
            for (int i = 0; i < currentCols.size(); i++) {
                if (i > 0) w.write(", ");
                ColumnDef col = currentCols.get(i);
                Object val = row.get(col.name());
                if (col == currentIdentityCol && val instanceof Number n) {
                    currentIdentityMaxVal = Math.max(currentIdentityMaxVal, n.longValue());
                }
                w.write(formatLiteralSafe(currentDialect, val, col));
            }
            w.write(");\n");
            activeWriterState.stmtsSinceCommit++;
            if (commitInterval > 0 && activeWriterState.stmtsSinceCommit >= commitInterval) {
                commitIfOpen(activeWriterState);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public void onTableEnd(TableDef table, long rowsEmitted) {
        if (currentTable == null || activeWriterState == null) return;
        try {
            if (commitInterval > 0) {
                commitIfOpen(activeWriterState);
            }
            BufferedWriter w = activeWriterState.writer;
            if (currentIdentityCol != null) {
                if (currentDialect.type() == DialectType.SQL_SERVER) {
                    w.write("SET IDENTITY_INSERT " + currentDialect.formatTableName(table.id()) + " OFF;\n");
                } else if ((currentDialect.type() == DialectType.DB2_LUW || currentDialect.type() == DialectType.DB2_ZOS)
                        && currentIdentityMaxVal > 0) {
                    w.write("ALTER TABLE " + currentDialect.formatTableName(table.id())
                            + " ALTER COLUMN " + currentDialect.quoteIdentifier(currentIdentityCol.name())
                            + " RESTART WITH " + (currentIdentityMaxVal + 1) + ";\n");
                }
            }
            w.write('\n');
            w.flush();
            if (!singleFile) {
                closeNonPooledWriter();
            }
            currentTable = null;
            currentIdentityCol = null;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public void onDeferredUpdate(TableId tableId, Map<String, Object> pkValues, Map<String, Object> fkUpdates) {
        TableDef table = tableLookup.get(tableId);
        if (table == null || pkValues.isEmpty() || fkUpdates.isEmpty()) return;
        try {
            DialectId dt = dialectIdFor(tableId);
            DatabaseDialect dialect = DialectRegistry.get(dt);
            WriterState state = singleFile
                    ? writerStateForBucket(tableId.dataSource(), dt)
                    : deferredWriterState(dt);
            ensureTransactionOpen(state);

            StringBuilder sb = new StringBuilder("UPDATE ")
                    .append(dialect.formatTableName(tableId))
                    .append(" SET ");
            int i = 0;
            for (Map.Entry<String, Object> e : fkUpdates.entrySet()) {
                if (i++ > 0) sb.append(", ");
                ColumnDef col = table.findColumn(e.getKey()).orElse(null);
                sb.append(dialect.quoteIdentifier(e.getKey())).append(" = ")
                        .append(formatLiteralSafe(dialect, e.getValue(), col));
            }
            sb.append(" WHERE ");
            i = 0;
            for (Map.Entry<String, Object> e : pkValues.entrySet()) {
                if (i++ > 0) sb.append(" AND ");
                ColumnDef col = table.findColumn(e.getKey()).orElse(null);
                sb.append(dialect.quoteIdentifier(e.getKey())).append(" = ")
                        .append(formatLiteralSafe(dialect, e.getValue(), col));
            }
            sb.append(";\n");
            state.writer.write(sb.toString());
            state.stmtsSinceCommit++;
            if (commitInterval > 0 && state.stmtsSinceCommit >= commitInterval) {
                commitIfOpen(state);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public boolean supportsParallelComponents() {
        return !singleFile && inMemoryBuffers == null && outputDir != null;
    }

    @Override
    public RowSink forkForComponent(int componentIndex) {
        if (!supportsParallelComponents()) return this;
        try {
            return new SqlScriptExporter(outputDir, defaultDialectId, dataSourceDialects, false, commitInterval);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public void close() throws IOException {
        List<WriterState> toClose = new ArrayList<>(writersByBucket.values());
        if (!singleFile) {
            if (activeWriterState != null) toClose.add(activeWriterState);
            if (deferredWriter != null) toClose.add(deferredWriter);
        }
        writersByBucket.clear();
        activeWriterState = null;
        deferredWriter = null;

        IOException first = null;
        for (WriterState state : toClose) {
            try {
                commitIfOpen(state);
                state.writer.flush();
                state.writer.close();
            } catch (IOException e) {
                if (first == null) first = e;
                else first.addSuppressed(e);
            }
        }
        if (first != null) throw first;
    }

    private static String formatLiteralSafe(DatabaseDialect dialect, Object val, ColumnDef col) {
        try {
            return dialect.formatSqlLiteral(val, col);
        } catch (DateTimeParseException ex) {
            return "'" + String.valueOf(val).replace("\u0000", "").replace("'", "''") + "'";
        }
    }

    static String beginTransactionStatement(DialectType dt) {
        return beginTransactionStatement(DialectId.from(dt));
    }

    static String beginTransactionStatement(DialectId dt) {
        if (dt == null) return "BEGIN;\n";
        return switch (dt.id()) {
            case "MYSQL", "MARIADB" -> "START TRANSACTION;\n";
            case "SQL_SERVER" -> "BEGIN TRANSACTION;\n";
            case "DB2_LUW", "DB2_ZOS", "ORACLE" -> null;
            default -> "BEGIN;\n";
        };
    }

    static String commitTransactionStatement(DialectType dt) {
        return commitTransactionStatement(DialectId.from(dt));
    }

    static String commitTransactionStatement(DialectId dt) {
        return DialectId.SQL_SERVER.equals(dt) ? "COMMIT TRANSACTION;\n" : "COMMIT;\n";
    }

    private static void ensureTransactionOpen(WriterState state) throws IOException {
        if (!state.txnOpen) {
            String begin = beginTransactionStatement(state.dialect);
            if (begin != null) {
                state.writer.write(begin);
            }
            state.txnOpen = true;
        }
    }

    private static void commitIfOpen(WriterState state) throws IOException {
        if (state.txnOpen) {
            state.writer.write(commitTransactionStatement(state.dialect));
            state.txnOpen = false;
            state.stmtsSinceCommit = 0;
        }
    }

    private WriterState writerStateForBucket(String dataSourceId, DialectId dt) throws IOException {
        String key = (dataSourceId == null || dataSourceId.isBlank()) ? DEFAULT_BUCKET : dataSourceId;
        WriterState existing = writersByBucket.get(key);
        if (existing != null) return existing;

        String fileName = DEFAULT_BUCKET.equals(key) ? "seed.sql" : sanitizeFileName(key) + ".sql";
        BufferedWriter created;
        if (inMemoryBuffers != null) {
            StringWriter sw = new StringWriter(4096);
            inMemoryBuffers.put(fileName, sw);
            created = new BufferedWriter(sw);
        } else {
            created = Files.newBufferedWriter(outputDir.resolve(fileName), StandardCharsets.UTF_8);
        }
        created.write("-- Generated by Synthetic Data Generator"
                + (DEFAULT_BUCKET.equals(key) ? "" : " | Data Source: " + key)
                + " | Dialect: " + dt + "\n");
        if (DialectRegistry.get(dt).capabilities().catalogIsSchema()) {
            created.write("SET NAMES utf8mb4;\n");
        }
        created.write("\n");
        WriterState state = new WriterState(created, dt);
        writersByBucket.put(key, state);
        return state;
    }

    private WriterState deferredWriterState(DialectId dt) throws IOException {
        if (deferredWriter == null) {
            BufferedWriter w = Files.newBufferedWriter(
                    outputDir.resolve("deferred_updates.sql"),
                    StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE,
                    StandardOpenOption.APPEND
            );
            deferredWriter = new WriterState(w, dt);
        }
        return deferredWriter;
    }

    private DialectId dialectIdFor(TableId id) {
        if (id.dataSource() != null && dataSourceDialects.containsKey(id.dataSource())) {
            return dataSourceDialects.get(id.dataSource());
        }
        return defaultDialectId;
    }

    private Path resolvePerTableFile(TableId id) {
        if (id.dataSource() != null) {
            return outputDir.resolve(sanitizeFileName(id.dataSource()))
                    .resolve(sanitizeFileName(id.sqlName()) + ".sql");
        }
        return outputDir.resolve(sanitizeFileName(id.sqlName()) + ".sql");
    }

    private void closeNonPooledWriter() throws IOException {
        if (activeWriterState != null) {
            commitIfOpen(activeWriterState);
            activeWriterState.writer.flush();
            activeWriterState.writer.close();
            activeWriterState = null;
        }
    }

    static String sanitizeFileName(String name) {
        return name.replaceAll("[^A-Za-z0-9._-]", "_");
    }

    static String resolveRelativeTableKey(TableId id, String extension) {
        if (id.dataSource() != null) {
            return sanitizeFileName(id.dataSource()) + "/" + sanitizeFileName(id.sqlName()) + extension;
        }
        return sanitizeFileName(id.sqlName()) + extension;
    }

    static Path resolveTableFile(Path baseDir, TableId id, String extension) throws IOException {
        if (id.dataSource() != null) {
            Path dsDir = baseDir.resolve(sanitizeFileName(id.dataSource()));
            Files.createDirectories(dsDir);
            return dsDir.resolve(sanitizeFileName(id.sqlName()) + extension);
        }
        return baseDir.resolve(sanitizeFileName(id.sqlName()) + extension);
    }
}
