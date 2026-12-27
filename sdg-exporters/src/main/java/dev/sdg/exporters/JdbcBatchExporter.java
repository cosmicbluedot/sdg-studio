package dev.sdg.exporters;

import dev.sdg.core.config.MaskingConfig;
import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.TableConfig;
import dev.sdg.core.config.TableMode;
import dev.sdg.core.dialect.DatabaseDialect;
import dev.sdg.core.dialect.DialectId;
import dev.sdg.core.dialect.DialectRegistry;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.generator.GeneratedRow;
import dev.sdg.core.generator.RowSink;
import dev.sdg.core.planner.GenerationPlan;
import dev.sdg.core.safety.ProductionGuard;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.ForeignKeyDef;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.schema.TableId;
import dev.sdg.exporters.copymask.ChunkedTargetCleaner;
import dev.sdg.exporters.copymask.JdbcUpsertSupport;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.sql.*;
import java.util.*;

/**
 * Direct JDBC streaming writer with {@link ProductionGuard} host checks, chunked
 * {@code CLEAN_AND_LOAD} target deletion, chunked commits, DB-assigned identity capture,
 * idempotent {@code UPSERT} resume/delta support, deferred cyclic FK updates, and
 * {@link RunManifest} recording.
 */
public final class JdbcBatchExporter implements RowSink, AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(JdbcBatchExporter.class);

    public enum LoadMode {
        APPEND,
        CLEAN_AND_LOAD
    }

    private final Connection connection;
    private final String jdbcUrl;
    private final DatabaseDialect dialect;
    private final ProjectConfig config;
    private final GenerationPlan plan;
    private final int chunkCommitSize;
    private final String runId;
    private final RunManifest.Writer manifestWriter;

    private final boolean originalAutoCommit;
    private final boolean preserveSourceIds;
    private final boolean tunedJdbcUrl;
    private boolean upsertMode;
    private BulkLoadOptions bulkLoadOptions = BulkLoadOptions.jdbcBatch();
    private final List<BulkLoadReport.TableLoadStats> tableLoadStats = new ArrayList<>();
    private final Map<TableId, TableDef> tableLookup = new HashMap<>();
    private final Map<TableId, Map<String, Map<Object, Object>>> colValueRemap = new HashMap<>();
    private final DeferredUpdateBatcher deferredBatcher;

    private TableDef currentTable;
    private List<ColumnDef> currentInsertCols;
    private ColumnDef currentIdentityPkCol;
    private boolean currentSqlServerIdentityInsertOn;
    private PreparedStatement currentPs;
    private BulkTableWriter activeBulkWriter;
    private String currentFallbackReason;
    private long currentTableStartNanos;
    private long currentTableRows;
    private int pendingInChunk;

    public JdbcBatchExporter(
            Connection connection, String jdbcUrl, ProjectConfig config, GenerationPlan plan,
            LoadMode loadMode, boolean allowProdOverride, Path manifestDir
    ) throws SQLException, IOException {
        this(connection, jdbcUrl, config, config.getDialectId(), plan, loadMode, allowProdOverride, manifestDir, null, false, null);
    }

    public JdbcBatchExporter(
            Connection connection, String jdbcUrl, ProjectConfig config, DialectType effectiveDialect,
            GenerationPlan plan, LoadMode loadMode, boolean allowProdOverride, Path manifestDir, String dataSourceFilter
    ) throws SQLException, IOException {
        this(connection, jdbcUrl, config, DialectId.from(effectiveDialect), plan, loadMode, allowProdOverride, manifestDir, dataSourceFilter, false, null);
    }

    public JdbcBatchExporter(
            Connection connection, String jdbcUrl, ProjectConfig config, DialectType effectiveDialect,
            GenerationPlan plan, LoadMode loadMode, boolean allowProdOverride, Path manifestDir,
            String dataSourceFilter, boolean preserveSourceIds, List<TableId> explicitDeleteScope
    ) throws SQLException, IOException {
        this(connection, jdbcUrl, config, effectiveDialect != null ? DialectId.from(effectiveDialect) : config.getDialectId(),
                plan, loadMode, allowProdOverride, manifestDir, dataSourceFilter, preserveSourceIds, explicitDeleteScope);
    }

    public JdbcBatchExporter(
            Connection connection, String jdbcUrl, ProjectConfig config, DialectId effectiveDialect,
            GenerationPlan plan, LoadMode loadMode, boolean allowProdOverride, Path manifestDir,
            String dataSourceFilter, boolean preserveSourceIds, List<TableId> explicitDeleteScope
    ) throws SQLException, IOException {
        ProductionGuard.assertSafeTarget(jdbcUrl, config.getProtectedHostPatterns(), allowProdOverride);

        this.connection = connection;
        this.jdbcUrl = jdbcUrl;
        DialectId resolvedDialect = effectiveDialect != null ? effectiveDialect : config.getDialectId();
        this.dialect = DialectRegistry.get(resolvedDialect);
        this.config = config;
        this.plan = plan;
        this.preserveSourceIds = preserveSourceIds;
        this.tunedJdbcUrl = BulkLoadOptions.isTunedJdbcUrlForDialect(jdbcUrl, resolvedDialect);
        this.chunkCommitSize = Math.max(1, config.getChunkCommitSize());
        String suffix = (dataSourceFilter != null && !dataSourceFilter.isBlank()) ? "-" + dataSourceFilter : "";
        this.runId = "run-" + System.currentTimeMillis() + "-" + Math.abs(config.getSeed()) + suffix;

        this.originalAutoCommit = connection.getAutoCommit();
        connection.setAutoCommit(false);

        List<TableId> scopedDeleteOrder = (explicitDeleteScope != null && !explicitDeleteScope.isEmpty())
                ? List.copyOf(explicitDeleteScope)
                : ((dataSourceFilter == null || dataSourceFilter.isBlank())
                        ? plan.deleteOrder()
                        : plan.deleteOrder().stream().filter(tid -> dataSourceFilter.equalsIgnoreCase(tid.dataSource())).toList());

        if (manifestDir != null) {
            Path manifestPath = manifestDir.resolve(runId + ".manifest.jsonl.gz");
            this.manifestWriter = RunManifest.createWriter(manifestPath, runId, resolvedDialect, scopedDeleteOrder);
        } else {
            this.manifestWriter = null;
        }

        if (loadMode == LoadMode.CLEAN_AND_LOAD) {
            cleanTargetTables(scopedDeleteOrder);
        }
        this.deferredBatcher = new DeferredUpdateBatcher(
                connection,
                dialect,
                this.chunkCommitSize,
                (ps, idx, val, col) -> JdbcBatchSqlHelper.setTypedParameter(dialect, ps, idx, val, col),
                (tbl, col, rawVal, isPk) -> isPk
                        ? lookupRemappedValue(tbl.id(), col, rawVal)
                        : remapSingleDeferredFkValue(tbl, col, rawVal)
        );
    }

    public String runId() {
        return runId;
    }

    public Path manifestPath() {
        return manifestWriter != null ? manifestWriter.path() : null;
    }

    public void setUpsertMode(boolean upsertMode) {
        this.upsertMode = upsertMode;
    }

    public boolean isUpsertMode() {
        return upsertMode;
    }

    public void setBulkLoadOptions(BulkLoadOptions options) {
        BulkLoadOptions base = options != null ? options : BulkLoadOptions.jdbcBatch();
        this.bulkLoadOptions = new BulkLoadOptions(
                base.mode(), base.batchSize(), this.preserveSourceIds || base.preserveSourceIds(),
                base.allowLocalInfile(), base.tableLock());
    }

    public BulkLoadReport bulkLoadReport() {
        return BulkLoadReport.fromEntries(bulkLoadOptions.mode(), tableLoadStats, 0L);
    }

    private void cleanTargetTables(List<TableId> deleteOrder) throws SQLException {
        Map<TableId, TableMode> modes = new HashMap<>();
        Map<TableId, TableDef> defs = new HashMap<>();
        plan.insertOrder().forEach(tp -> {
            modes.put(tp.table().id(), tp.mode());
            defs.put(tp.table().id(), tp.table());
        });
        int chunkSize = ChunkedTargetCleaner.DEFAULT_DELETE_CHUNK_SIZE;
        MaskingConfig masking = config.getMasking();
        if (masking != null && masking.getExecution() != null) {
            chunkSize = masking.getExecution().effectiveDeleteChunkSize();
        }
        ChunkedTargetCleaner.cleanTargetTables(connection, dialect, deleteOrder, defs, modes, chunkSize);
    }

    @Override
    public void onTableStart(TableDef table, TableMode mode) {
        deferredBatcher.flush();
        tableLookup.put(table.id(), table);
        if (mode == TableMode.SKIP || mode == TableMode.EXISTING_DB) {
            currentTable = null;
            return;
        }
        try {
            currentTable = table;
            activeBulkWriter = null;
            currentFallbackReason = null;
            currentTableStartNanos = System.nanoTime();
            currentTableRows = 0L;
            currentSqlServerIdentityInsertOn = false;

            boolean useUpsert = upsertMode && !table.primaryKeyColumns().isEmpty();
            if (!useUpsert && bulkLoadOptions.mode() != BulkLoadMode.JDBC_BATCH) {
                BulkTableWriter pluginWriter = JdbcBatchSqlHelper.trySelectPluginBulkWriter(
                        dialect.dialectId(), jdbcUrl, config, bulkLoadOptions, table);
                if (pluginWriter != null) {
                    activeBulkWriter = pluginWriter;
                    activeBulkWriter.onTableStart(table, mode);
                    return;
                }
                BulkLoadStrategy.Selection sel = BulkLoadStrategy.trySelectNative(
                        connection, dialect.dialectId(), table, bulkLoadOptions, manifestWriter, false,
                        hasActiveParentRemap(table));
                if (sel.isNative()) {
                    activeBulkWriter = sel.writer();
                    activeBulkWriter.onTableStart(table, mode);
                    return;
                }
                currentFallbackReason = sel.fallbackReason();
                if (bulkLoadOptions.mode() == BulkLoadMode.NATIVE_ONLY) {
                    throw new IllegalStateException("Native bulk loader required (NATIVE_ONLY) for "
                            + table.id().qualifiedName() + " but unavailable: " + sel.fallbackReason());
                }
            }

            ColumnDef identityPk = JdbcBatchSqlHelper.findSingleIdentityPk(table);
            boolean explicitIdentityInsert = (preserveSourceIds || useUpsert) && identityPk != null;
            if (explicitIdentityInsert) {
                currentIdentityPkCol = null;
                currentInsertCols = table.directInsertColumns(true);
                enableExplicitIdentityInsert(table, identityPk);
            } else {
                currentIdentityPkCol = identityPk;
                currentInsertCols = table.directInsertColumns(currentIdentityPkCol == null);
            }
            pendingInChunk = 0;

            String sql;
            if (useUpsert) {
                DatabaseDialect upsertDialect = isH2Connection(connection)
                        ? DialectRegistry.get(DialectType.GENERIC) : dialect;
                sql = JdbcUpsertSupport.buildUpsertSql(upsertDialect, table, currentInsertCols);
            } else {
                boolean overrideSystemValue = explicitIdentityInsert
                        && (DialectId.POSTGRESQL.equals(dialect.dialectId())
                        || DialectId.COCKROACHDB.equals(dialect.dialectId()));
                sql = JdbcBatchSqlHelper.buildInsertSql(dialect, table, currentInsertCols, overrideSystemValue);
            }
            currentPs = currentIdentityPkCol == null ? connection.prepareStatement(sql)
                    : dialect.type() == DialectType.ORACLE
                        ? connection.prepareStatement(sql, new String[]{dialect.quoteIdentifier(currentIdentityPkCol.name())})
                        : connection.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS);
        } catch (SQLException e) {
            throw new IllegalStateException("Failed preparing INSERT for " + table.id() + ": " + e.getMessage(), e);
        }
    }

    private void enableExplicitIdentityInsert(TableDef table, ColumnDef identityPk) throws SQLException {
        if (dialect.type() == DialectType.SQL_SERVER) {
            try (Statement st = connection.createStatement()) {
                st.execute("SET IDENTITY_INSERT " + dialect.formatTableName(table.id()) + " ON");
                currentSqlServerIdentityInsertOn = true;
            }
        } else if (dialect.type() == DialectType.DB2_LUW || dialect.type() == DialectType.DB2_ZOS) {
            try (Statement st = connection.createStatement()) {
                st.execute("ALTER TABLE " + dialect.formatTableName(table.id())
                        + " ALTER COLUMN " + dialect.quoteIdentifier(identityPk.name())
                        + " SET GENERATED BY DEFAULT");
            } catch (SQLException ignored) {
                // Already GENERATED BY DEFAULT or lacks ALTER privilege
            }
        }
    }

    @Override
    public void onRow(GeneratedRow row) {
        if (currentTable == null) return;
        if (activeBulkWriter != null) {
            activeBulkWriter.onRow(row);
            currentTableRows++;
            return;
        }
        if (currentPs == null) return;
        try {
            Map<String, Object> effectiveRow = remapForeignKeys(currentTable, row);
            for (int i = 0; i < currentInsertCols.size(); i++) {
                ColumnDef col = currentInsertCols.get(i);
                JdbcBatchSqlHelper.setTypedParameter(dialect, currentPs, i + 1, effectiveRow.get(col.name()), col);
            }

            if (currentIdentityPkCol != null) {
                currentPs.executeUpdate();
                Object syntheticId = row.get(currentIdentityPkCol.name());
                Object dbId = JdbcBatchSqlHelper.readGeneratedKey(currentPs, currentIdentityPkCol, syntheticId);
                recordColRemap(currentTable.id(), currentIdentityPkCol.name(), syntheticId, dbId);
                recordInheritedColumnRemaps(currentTable, row, effectiveRow);
                if (manifestWriter != null) {
                    manifestWriter.recordInsertedPk(currentTable.id(), Map.of(currentIdentityPkCol.name(), dbId));
                }
                pendingInChunk++;
                currentTableRows++;
                if (pendingInChunk >= chunkCommitSize) {
                    connection.commit();
                    pendingInChunk = 0;
                }
            } else {
                currentPs.addBatch();
                recordInheritedColumnRemaps(currentTable, row, effectiveRow);
                if (manifestWriter != null && !currentTable.primaryKeyColumns().isEmpty()) {
                    Map<String, Object> pk = new LinkedHashMap<>();
                    for (String pkCol : currentTable.primaryKeyColumns()) {
                        pk.put(pkCol, effectiveRow.get(pkCol));
                    }
                    manifestWriter.recordInsertedPk(currentTable.id(), pk);
                }
                pendingInChunk++;
                currentTableRows++;
                if (pendingInChunk >= chunkCommitSize) {
                    currentPs.executeBatch();
                    connection.commit();
                    pendingInChunk = 0;
                }
            }
        } catch (SQLException e) {
            rollbackQuietly();
            throw new IllegalStateException("Failed inserting row into " + currentTable.id() + ": " + e.getMessage(), e);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public void onTableEnd(TableDef table, long rowsEmitted) {
        if (currentTable == null) return;
        if (activeBulkWriter != null) {
            String loaderName = activeBulkWriter.loaderName();
            try {
                activeBulkWriter.onTableEnd(table, rowsEmitted);
                activeBulkWriter.releaseResources();
            } finally {
                long elapsedMs = (System.nanoTime() - currentTableStartNanos) / 1_000_000L;
                tableLoadStats.add(BulkLoadReport.TableLoadStats.of(
                        table.id().qualifiedName(), loaderName, currentTableRows, elapsedMs, null));
                activeBulkWriter = null;
                currentTable = null;
            }
            return;
        }
        if (currentPs == null) return;
        try {
            if (pendingInChunk > 0) {
                if (currentIdentityPkCol == null) {
                    currentPs.executeBatch();
                }
                connection.commit();
                pendingInChunk = 0;
            }
            currentPs.close();
            currentPs = null;
            if (currentSqlServerIdentityInsertOn && currentTable != null) {
                try (Statement st = connection.createStatement()) {
                    st.execute("SET IDENTITY_INSERT " + dialect.formatTableName(currentTable.id()) + " OFF");
                    connection.commit();
                } finally {
                    currentSqlServerIdentityInsertOn = false;
                }
            }
            long elapsedMs = (System.nanoTime() - currentTableStartNanos) / 1_000_000L;
            String loaderName = (tunedJdbcUrl && currentIdentityPkCol == null)
                    ? BulkLoadReport.LOADER_JDBC_TUNED : BulkLoadReport.LOADER_JDBC_BATCH;
            tableLoadStats.add(BulkLoadReport.TableLoadStats.of(
                    table.id().qualifiedName(), loaderName, currentTableRows, elapsedMs, currentFallbackReason));
            currentTable = null;
        } catch (SQLException e) {
            rollbackQuietly();
            throw new IllegalStateException("Failed committing table " + table.id() + ": " + e.getMessage(), e);
        }
    }

    @Override
    public void onDeferredUpdate(TableId tableId, Map<String, Object> pkValues, Map<String, Object> fkUpdates) {
        TableDef table = tableLookup.get(tableId);
        if (table == null) return;
        deferredBatcher.enqueue(table, pkValues, fkUpdates);
    }

    @Override
    public void flush() {
        deferredBatcher.flush();
    }

    @Override
    public void close() throws Exception {
        try {
            deferredBatcher.flush();
            if (activeBulkWriter != null) {
                activeBulkWriter.releaseResources();
                activeBulkWriter = null;
            }
            if (currentPs != null) currentPs.close();
        } finally {
            try {
                connection.setAutoCommit(originalAutoCommit);
            } finally {
                if (manifestWriter != null) manifestWriter.close();
            }
        }
    }

    private void recordColRemap(TableId tableId, String colName, Object syntheticVal, Object dbVal) {
        if (syntheticVal == null || dbVal == null) return;
        colValueRemap
                .computeIfAbsent(tableId, _ -> new HashMap<>())
                .computeIfAbsent(colName.toUpperCase(Locale.ROOT), _ -> new HashMap<>())
                .put(syntheticVal, dbVal);
    }

    private void recordInheritedColumnRemaps(TableDef table, GeneratedRow rawRow, Map<String, Object> effectiveRow) {
        for (Map.Entry<String, Object> e : effectiveRow.entrySet()) {
            Object raw = rawRow.get(e.getKey());
            Object eff = e.getValue();
            if (raw != null && eff != null && !Objects.equals(raw, eff)) {
                recordColRemap(table.id(), e.getKey(), raw, eff);
            }
        }
    }

    private Object lookupRemappedValue(TableId tableId, String colName, Object syntheticVal) {
        if (syntheticVal == null) return null;
        Map<String, Map<Object, Object>> tableRemaps = colValueRemap.get(tableId);
        if (tableRemaps == null) return syntheticVal;
        Map<Object, Object> colMap = tableRemaps.get(colName.toUpperCase(Locale.ROOT));
        if (colMap != null && colMap.containsKey(syntheticVal)) {
            return colMap.get(syntheticVal);
        }
        return syntheticVal;
    }

    private Map<String, Object> remapForeignKeys(TableDef table, GeneratedRow row) {
        Map<String, Object> out = new LinkedHashMap<>(row.values());
        for (ForeignKeyDef fk : table.foreignKeys()) {
            Map<String, Map<Object, Object>> parentRemaps = colValueRemap.get(fk.targetTable());
            if (parentRemaps == null || parentRemaps.isEmpty()) continue;
            int colCount = Math.min(fk.sourceColumns().size(), fk.targetColumns().size());
            for (int i = 0; i < colCount; i++) {
                String srcCol = table.findColumn(fk.sourceColumns().get(i))
                        .map(ColumnDef::name).orElse(fk.sourceColumns().get(i));
                String tgtColUpper = fk.targetColumns().get(i).toUpperCase(Locale.ROOT);
                Map<Object, Object> colMap = parentRemaps.get(tgtColUpper);
                if (colMap == null || colMap.isEmpty()) continue;
                Object synthVal = out.get(srcCol);
                if (synthVal != null && colMap.containsKey(synthVal)) {
                    out.put(srcCol, colMap.get(synthVal));
                }
            }
        }
        config.findTableConfig(table.id()).ifPresent(tc -> {
            for (TableConfig.PolymorphicForeignKeyConfig pfk : tc.getPolymorphicForeignKeys()) {
                Object disc = row.get(pfk.getDiscriminatorColumn());
                if (disc == null) continue;
                TableConfig.PolymorphicTarget target = pfk.getTargets().get(disc.toString());
                if (target == null) continue;
                TableId targetTableId = TableId.parse(target.getTable(), table.id().schema());
                String tgtCol = table.findColumn(pfk.getTargetColumn())
                        .map(ColumnDef::name).orElse(pfk.getTargetColumn());
                Object synthVal = out.get(tgtCol);
                Object remapped = lookupRemappedValue(targetTableId, target.getColumn(), synthVal);
                if (remapped != null && !Objects.equals(remapped, synthVal)) {
                    out.put(tgtCol, remapped);
                }
            }
        });
        return out;
    }

    private Object remapSingleDeferredFkValue(TableDef table, String fkCol, Object syntheticVal) {
        if (syntheticVal == null) return null;
        for (ForeignKeyDef fk : table.foreignKeys()) {
            for (int i = 0; i < Math.min(fk.sourceColumns().size(), fk.targetColumns().size()); i++) {
                if (fk.sourceColumns().get(i).equalsIgnoreCase(fkCol)) {
                    Object remapped = lookupRemappedValue(fk.targetTable(), fk.targetColumns().get(i), syntheticVal);
                    if (!Objects.equals(remapped, syntheticVal)) {
                        return remapped;
                    }
                }
            }
        }
        return syntheticVal;
    }

    private boolean hasActiveParentRemap(TableDef table) {
        if (colValueRemap.isEmpty()) return false;
        for (ForeignKeyDef fk : table.foreignKeys()) {
            Map<String, Map<Object, Object>> parentRemaps = colValueRemap.get(fk.targetTable());
            if (parentRemaps != null && !parentRemaps.isEmpty()) {
                return true;
            }
        }
        return false;
    }

    private static boolean isH2Connection(Connection connection) {
        try {
            String product = connection.getMetaData().getDatabaseProductName();
            return product != null && product.equalsIgnoreCase("H2");
        } catch (SQLException ignored) {
            return false;
        }
    }

    private void rollbackQuietly() {
        try {
            connection.rollback();
        } catch (SQLException e) {
            log.debug("Failed to roll back JDBC transaction during cleanup: {}", e.getMessage());
        }
    }
}
