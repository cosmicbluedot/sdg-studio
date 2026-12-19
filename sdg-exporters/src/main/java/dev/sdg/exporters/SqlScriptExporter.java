package dev.sdg.exporters;

import dev.sdg.core.config.TableMode;
import dev.sdg.core.dialect.DatabaseDialect;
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
import java.util.*;

/**
 * Streaming dialect-aware SQL script exporter generating {@code INSERT INTO ... VALUES (...);},
 * periodic chunk {@code COMMIT;} statements, and deferred cyclic {@code UPDATE} statements.
 * <p>
 * For multi-datasource projects, automatically writes one dialect-accurate SQL file per data source
 * (e.g. {@code core-db2.sql} using DB2 z/OS quoting and {@code claims-mssql.sql} using SQL Server
 * {@code [schema].[table]} quoting).
 */
public final class SqlScriptExporter implements RowSink, AutoCloseable {

    private static final String DEFAULT_BUCKET = "__default__";

    private final Path outputDir;
    private final Map<String, StringWriter> inMemoryBuffers;
    private final DialectType defaultDialectType;
    private final Map<String, DialectType> dataSourceDialects;
    private final boolean singleFile;
    private final int commitInterval;

    private final Map<TableId, TableDef> tableLookup = new HashMap<>();
    private final Map<String, BufferedWriter> writersByBucket = new LinkedHashMap<>();

    private BufferedWriter activeWriter;
    private DatabaseDialect currentDialect;
    private TableDef currentTable;
    private List<ColumnDef> currentCols;
    private ColumnDef currentIdentityCol;
    private long currentIdentityMaxVal;
    private boolean sqlServerTxnOpen;
    private String currentInsertPrefix;
    private long rowsSinceCommit;

    public SqlScriptExporter(Path outputDir, DialectType dialectType, boolean singleFile, int commitInterval) throws IOException {
        this(outputDir, dialectType, Map.of(), singleFile, commitInterval);
    }

    public SqlScriptExporter(
            Path outputDir,
            DialectType defaultDialectType,
            Map<String, DialectType> dataSourceDialects,
            boolean singleFile,
            int commitInterval
    ) throws IOException {
        this(outputDir, null, defaultDialectType, dataSourceDialects, singleFile, commitInterval);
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
        try {
            return new SqlScriptExporter(
                    null, Objects.requireNonNull(outBuffers, "outBuffers"),
                    defaultDialectType, dataSourceDialects, true, commitInterval);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private SqlScriptExporter(
            Path outputDir,
            Map<String, StringWriter> inMemoryBuffers,
            DialectType defaultDialectType,
            Map<String, DialectType> dataSourceDialects,
            boolean singleFile,
            int commitInterval
    ) throws IOException {
        this.outputDir = outputDir;
        this.inMemoryBuffers = inMemoryBuffers;
        this.defaultDialectType = defaultDialectType == null ? DialectType.GENERIC : defaultDialectType;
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
            DialectType dt = dialectTypeFor(table.id());
            currentDialect = DialectRegistry.get(dt);
            currentIdentityCol = currentCols.stream().filter(ColumnDef::identity).findFirst().orElse(null);
            currentIdentityMaxVal = 0;
            sqlServerTxnOpen = false;
            rowsSinceCommit = 0;

            if (singleFile) {
                activeWriter = writerForBucket(table.id().dataSource(), dt);
            } else {
                closeNonPooledWriter();
                Path targetFile = resolvePerTableFile(table.id());
                Files.createDirectories(targetFile.getParent());
                activeWriter = Files.newBufferedWriter(targetFile, StandardCharsets.UTF_8);
            }
            activeWriter.write("-- Table: " + table.id().sqlName()
                    + (table.id().dataSource() != null ? " [source: " + table.id().dataSource() + "]" : "")
                    + " (" + mode + ")\n");

            if (currentIdentityCol != null) {
                if (dt == DialectType.SQL_SERVER) {
                    activeWriter.write("SET IDENTITY_INSERT " + currentDialect.formatTableName(table.id()) + " ON;\n");
                } else if (dt == DialectType.DB2_LUW || dt == DialectType.DB2_ZOS) {
                    activeWriter.write("ALTER TABLE " + currentDialect.formatTableName(table.id())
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
            if (currentIdentityCol != null && dt == DialectType.POSTGRESQL) {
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
        if (currentTable == null || activeWriter == null) return;
        try {
            if (commitInterval > 0 && currentDialect.type() == DialectType.SQL_SERVER && !sqlServerTxnOpen) {
                activeWriter.write("BEGIN TRANSACTION;\n");
                sqlServerTxnOpen = true;
            }
            activeWriter.write(currentInsertPrefix);
            for (int i = 0; i < currentCols.size(); i++) {
                if (i > 0) activeWriter.write(", ");
                ColumnDef col = currentCols.get(i);
                Object val = row.get(col.name());
                if (col == currentIdentityCol && val instanceof Number n) {
                    currentIdentityMaxVal = Math.max(currentIdentityMaxVal, n.longValue());
                }
                activeWriter.write(currentDialect.formatSqlLiteral(val, col));
            }
            activeWriter.write(");\n");
            rowsSinceCommit++;
            if (commitInterval > 0 && rowsSinceCommit >= commitInterval) {
                if (currentDialect.type() == DialectType.SQL_SERVER) {
                    activeWriter.write("COMMIT TRANSACTION;\n");
                    sqlServerTxnOpen = false;
                } else {
                    activeWriter.write("COMMIT;\n");
                }
                rowsSinceCommit = 0;
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public void onTableEnd(TableDef table, long rowsEmitted) {
        if (currentTable == null || activeWriter == null) return;
        try {
            if (commitInterval > 0 && rowsSinceCommit > 0) {
                if (currentDialect.type() == DialectType.SQL_SERVER) {
                    if (sqlServerTxnOpen) {
                        activeWriter.write("COMMIT TRANSACTION;\n");
                        sqlServerTxnOpen = false;
                    }
                } else {
                    activeWriter.write("COMMIT;\n");
                }
                rowsSinceCommit = 0;
            }
            if (currentIdentityCol != null) {
                if (currentDialect.type() == DialectType.SQL_SERVER) {
                    activeWriter.write("SET IDENTITY_INSERT " + currentDialect.formatTableName(table.id()) + " OFF;\n");
                } else if ((currentDialect.type() == DialectType.DB2_LUW || currentDialect.type() == DialectType.DB2_ZOS)
                        && currentIdentityMaxVal > 0) {
                    activeWriter.write("ALTER TABLE " + currentDialect.formatTableName(table.id())
                            + " ALTER COLUMN " + currentDialect.quoteIdentifier(currentIdentityCol.name())
                            + " RESTART WITH " + (currentIdentityMaxVal + 1) + ";\n");
                }
            }
            activeWriter.write('\n');
            activeWriter.flush();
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
            DialectType dt = dialectTypeFor(tableId);
            DatabaseDialect dialect = DialectRegistry.get(dt);
            BufferedWriter writer = singleFile
                    ? writerForBucket(tableId.dataSource(), dt)
                    : Files.newBufferedWriter(
                            outputDir.resolve("deferred_updates.sql"),
                            StandardCharsets.UTF_8,
                            java.nio.file.StandardOpenOption.CREATE,
                            java.nio.file.StandardOpenOption.APPEND
                    );

            StringBuilder sb = new StringBuilder("UPDATE ")
                    .append(dialect.formatTableName(tableId))
                    .append(" SET ");
            int i = 0;
            for (Map.Entry<String, Object> e : fkUpdates.entrySet()) {
                if (i++ > 0) sb.append(", ");
                ColumnDef col = table.findColumn(e.getKey()).orElse(null);
                sb.append(dialect.quoteIdentifier(e.getKey())).append(" = ")
                        .append(dialect.formatSqlLiteral(e.getValue(), col));
            }
            sb.append(" WHERE ");
            i = 0;
            for (Map.Entry<String, Object> e : pkValues.entrySet()) {
                if (i++ > 0) sb.append(" AND ");
                ColumnDef col = table.findColumn(e.getKey()).orElse(null);
                sb.append(dialect.quoteIdentifier(e.getKey())).append(" = ")
                        .append(dialect.formatSqlLiteral(e.getValue(), col));
            }
            sb.append(";\n");
            writer.write(sb.toString());
            if (!singleFile) {
                writer.close();
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public void close() throws IOException {
        if (!singleFile) {
            closeNonPooledWriter();
        }
        IOException first = null;
        for (BufferedWriter w : writersByBucket.values()) {
            try {
                w.flush();
                w.close();
            } catch (IOException e) {
                if (first == null) first = e;
                else first.addSuppressed(e);
            }
        }
        writersByBucket.clear();
        activeWriter = null;
        if (first != null) throw first;
    }

    private BufferedWriter writerForBucket(String dataSourceId, DialectType dt) throws IOException {
        String key = (dataSourceId == null || dataSourceId.isBlank()) ? DEFAULT_BUCKET : dataSourceId;
        BufferedWriter existing = writersByBucket.get(key);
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
                + " | Dialect: " + dt + "\n\n");
        writersByBucket.put(key, created);
        return created;
    }

    private DialectType dialectTypeFor(TableId id) {
        if (id.dataSource() != null && dataSourceDialects.containsKey(id.dataSource())) {
            return dataSourceDialects.get(id.dataSource());
        }
        return defaultDialectType;
    }

    private Path resolvePerTableFile(TableId id) {
        if (id.dataSource() != null) {
            return outputDir.resolve(sanitizeFileName(id.dataSource()))
                    .resolve(sanitizeFileName(id.sqlName()) + ".sql");
        }
        return outputDir.resolve(sanitizeFileName(id.sqlName()) + ".sql");
    }

    private void closeNonPooledWriter() throws IOException {
        if (activeWriter != null) {
            activeWriter.flush();
            activeWriter.close();
            activeWriter = null;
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
