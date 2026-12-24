package dev.sdg.exporters;

import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.TableConfig;
import dev.sdg.core.config.TableMode;
import dev.sdg.core.dialect.DatabaseDialect;
import dev.sdg.core.dialect.DialectRegistry;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.generator.GeneratedRow;
import dev.sdg.core.generator.RowSink;
import dev.sdg.core.planner.GenerationPlan;
import dev.sdg.core.safety.ProductionGuard;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.ForeignKeyDef;
import dev.sdg.core.schema.LogicalType;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.schema.TableId;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.sql.*;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.*;

/**
 * Direct JDBC streaming writer with:
 * <ul>
 *   <li>{@link ProductionGuard} host safety checks</li>
 *   <li>{@code APPEND} (default, safe for shared Dev/QA) and {@code CLEAN_AND_LOAD} (reverse-FK delete)</li>
 *   <li>Chunked commits to avoid DB2/SQL Server transaction-log-full errors</li>
 *   <li>Automatic DB-assigned {@code IDENTITY}/{@code BIGSERIAL} key capture and child FK remapping</li>
 *   <li>Deferred cyclic FK {@code UPDATE} execution</li>
 *   <li>Streaming {@link RunManifest} recording for surgical rollback</li>
 * </ul>
 */
public final class JdbcBatchExporter implements RowSink, AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(JdbcBatchExporter.class);

    public enum LoadMode {
        APPEND,
        CLEAN_AND_LOAD
    }

    private final Connection connection;
    private final DatabaseDialect dialect;
    private final ProjectConfig config;
    private final GenerationPlan plan;
    private final int chunkCommitSize;
    private final String runId;
    private final RunManifest.Writer manifestWriter;

    private final boolean originalAutoCommit;
    private final boolean preserveSourceIds;
    private final boolean tunedJdbcUrl;
    private BulkLoadOptions bulkLoadOptions = BulkLoadOptions.jdbcBatch();
    private final List<BulkLoadReport.TableLoadStats> tableLoadStats = new ArrayList<>();
    private final Map<TableId, TableDef> tableLookup = new HashMap<>();
    // Maps (table, UPPER_COLUMN_NAME) -> (syntheticValue -> actual DB value)
    // Handles single identity PKs, composite PK/FK chains, and multi-hop identifying relationships.
    private final Map<TableId, Map<String, Map<Object, Object>>> colValueRemap = new HashMap<>();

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
            Connection connection,
            String jdbcUrl,
            ProjectConfig config,
            GenerationPlan plan,
            LoadMode loadMode,
            boolean allowProdOverride,
            Path manifestDir
    ) throws SQLException, IOException {
        this(connection, jdbcUrl, config, config.getDialect(), plan, loadMode, allowProdOverride, manifestDir, null);
    }

    public JdbcBatchExporter(
            Connection connection,
            String jdbcUrl,
            ProjectConfig config,
            dev.sdg.core.dialect.DialectType effectiveDialect,
            GenerationPlan plan,
            LoadMode loadMode,
            boolean allowProdOverride,
            Path manifestDir,
            String dataSourceFilter
    ) throws SQLException, IOException {
        this(connection, jdbcUrl, config, effectiveDialect, plan, loadMode, allowProdOverride, manifestDir, dataSourceFilter, false, null);
    }

    public JdbcBatchExporter(
            Connection connection,
            String jdbcUrl,
            ProjectConfig config,
            dev.sdg.core.dialect.DialectType effectiveDialect,
            GenerationPlan plan,
            LoadMode loadMode,
            boolean allowProdOverride,
            Path manifestDir,
            String dataSourceFilter,
            boolean preserveSourceIds,
            List<TableId> explicitDeleteScope
    ) throws SQLException, IOException {
        ProductionGuard.assertSafeTarget(jdbcUrl, config.getProtectedHostPatterns(), allowProdOverride);

        this.connection = connection;
        dev.sdg.core.dialect.DialectType resolvedDialect = effectiveDialect != null ? effectiveDialect : config.getDialect();
        this.dialect = DialectRegistry.get(resolvedDialect);
        this.config = config;
        this.plan = plan;
        this.preserveSourceIds = preserveSourceIds;
        this.tunedJdbcUrl = BulkLoadOptions.isTunedJdbcUrl(jdbcUrl, resolvedDialect);
        this.chunkCommitSize = Math.max(1, config.getChunkCommitSize());
        String suffix = (dataSourceFilter != null && !dataSourceFilter.isBlank()) ? "-" + dataSourceFilter : "";
        this.runId = "run-" + System.currentTimeMillis() + "-" + Math.abs(config.getSeed()) + suffix;

        this.originalAutoCommit = connection.getAutoCommit();
        connection.setAutoCommit(false);

        List<TableId> scopedDeleteOrder;
        if (explicitDeleteScope != null && !explicitDeleteScope.isEmpty()) {
            scopedDeleteOrder = List.copyOf(explicitDeleteScope);
        } else {
            scopedDeleteOrder = (dataSourceFilter == null || dataSourceFilter.isBlank())
                    ? plan.deleteOrder()
                    : plan.deleteOrder().stream()
                        .filter(tid -> dataSourceFilter.equalsIgnoreCase(tid.dataSource()))
                        .toList();
        }

        if (manifestDir != null) {
            Path manifestPath = manifestDir.resolve(runId + ".manifest.jsonl.gz");
            this.manifestWriter = RunManifest.createWriter(manifestPath, runId, resolvedDialect, scopedDeleteOrder);
        } else {
            this.manifestWriter = null;
        }

        if (loadMode == LoadMode.CLEAN_AND_LOAD) {
            cleanTargetTables(scopedDeleteOrder);
        }
    }

    public String runId() {
        return runId;
    }

    public Path manifestPath() {
        return manifestWriter != null ? manifestWriter.path() : null;
    }

    /**
     * Enables per-table native bulk loading (and records throughput/fallback telemetry).
     */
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

        try (Statement st = connection.createStatement()) {
            for (TableId tableId : deleteOrder) {
                TableMode mode = modes.getOrDefault(tableId, TableMode.GENERATE);
                if (mode == TableMode.SKIP || mode == TableMode.EXISTING_DB) continue;

                // Break nullable self-referencing FKs before DELETE so DB2/SQL Server/Oracle don't reject DELETE
                TableDef def = defs.get(tableId);
                if (def != null) {
                    List<String> nullableSelfRefCols = def.foreignKeys().stream()
                            .filter(ForeignKeyDef::isSelfReference)
                            .flatMap(fk -> fk.sourceColumns().stream())
                            .filter(c -> def.findColumn(c).map(ColumnDef::nullable).orElse(false))
                            .distinct()
                            .toList();
                    if (!nullableSelfRefCols.isEmpty()) {
                        StringBuilder upd = new StringBuilder("UPDATE ")
                                .append(dialect.formatTableName(tableId))
                                .append(" SET ");
                        for (int i = 0; i < nullableSelfRefCols.size(); i++) {
                            if (i > 0) upd.append(", ");
                            upd.append(dialect.quoteIdentifier(nullableSelfRefCols.get(i))).append(" = NULL");
                        }
                        st.executeUpdate(upd.toString());
                    }
                }
                st.executeUpdate("DELETE FROM " + dialect.formatTableName(tableId));
            }
            connection.commit();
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
            activeBulkWriter = null;
            currentFallbackReason = null;
            currentTableStartNanos = System.nanoTime();
            currentTableRows = 0L;
            currentSqlServerIdentityInsertOn = false;

            if (bulkLoadOptions.mode() != BulkLoadMode.JDBC_BATCH) {
                BulkLoadStrategy.Selection sel = BulkLoadStrategy.trySelectNative(
                        connection, dialect.type(), table, bulkLoadOptions, manifestWriter, false,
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

            ColumnDef identityPk = findSingleIdentityPk(table);
            boolean explicitIdentityInsert = preserveSourceIds && identityPk != null;
            if (explicitIdentityInsert) {
                currentIdentityPkCol = null; // insert source IDs directly via batch
                currentInsertCols = table.directInsertColumns(true);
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
            } else {
                currentIdentityPkCol = identityPk;
                boolean omitIdentity = (currentIdentityPkCol != null);
                currentInsertCols = table.directInsertColumns(!omitIdentity);
            }
            pendingInChunk = 0;

            boolean overrideSystemValue = explicitIdentityInsert && dialect.type() == DialectType.POSTGRESQL;
            String sql = buildInsertSql(table, currentInsertCols, overrideSystemValue);
            currentPs = currentIdentityPkCol == null ? connection.prepareStatement(sql)
                    : dialect.type() == DialectType.ORACLE ? connection.prepareStatement(sql, new String[]{dialect.quoteIdentifier(currentIdentityPkCol.name())})
                    : connection.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS);
        } catch (SQLException e) {
            throw new IllegalStateException("Failed preparing INSERT for " + table.id() + ": " + e.getMessage(), e);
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
                setTypedParameter(currentPs, i + 1, effectiveRow.get(col.name()), col);
            }

            if (currentIdentityPkCol != null) {
                currentPs.executeUpdate();
                Object syntheticId = row.get(currentIdentityPkCol.name());
                Object dbId = readGeneratedKey(currentPs, currentIdentityPkCol, syntheticId);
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
        if (table == null || pkValues.isEmpty() || fkUpdates.isEmpty()) return;

        List<String> setCols = new ArrayList<>(fkUpdates.keySet());
        List<String> pkCols = new ArrayList<>(pkValues.keySet());

        StringBuilder sql = new StringBuilder("UPDATE ")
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

        try (PreparedStatement ps = connection.prepareStatement(sql.toString())) {
            int idx = 1;
            for (String col : setCols) {
                Object val = remapSingleDeferredFkValue(table, col, fkUpdates.get(col));
                setTypedParameter(ps, idx++, val, table.findColumn(col).orElse(null));
            }
            for (String pkCol : pkCols) {
                Object pkVal = lookupRemappedValue(tableId, pkCol, pkValues.get(pkCol));
                setTypedParameter(ps, idx++, pkVal, table.findColumn(pkCol).orElse(null));
            }
            ps.executeUpdate();
            connection.commit();
        } catch (SQLException e) {
            rollbackQuietly();
            throw new IllegalStateException("Failed deferred FK update on " + tableId + ": " + e.getMessage(), e);
        }
    }

    @Override
    public void close() throws Exception {
        try {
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

        // 1. Physical + logical FKs (both single-column and composite FKs)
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

        // 2. Polymorphic FKs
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

    private ColumnDef findSingleIdentityPk(TableDef table) {
        if (table.primaryKeyColumns().size() != 1) return null;
        return table.findColumn(table.primaryKeyColumns().getFirst())
                .filter(ColumnDef::identity)
                .orElse(null);
    }

    private Object readGeneratedKey(PreparedStatement ps, ColumnDef idCol, Object fallback) throws SQLException {
        try (ResultSet keys = ps.getGeneratedKeys()) {
            if (keys.next()) {
                Object raw = keys.getObject(1);
                if (raw instanceof Number n) {
                    return switch (idCol.logicalType()) {
                        case INTEGER -> n.intValue();
                        case BIGINT -> n.longValue();
                        case DECIMAL -> new BigDecimal(n.toString());
                        default -> n;
                    };
                }
                return raw;
            }
        }
        return fallback;
    }

    private String buildInsertSql(TableDef table, List<ColumnDef> cols, boolean overridingSystemValue) {
        StringBuilder sb = new StringBuilder("INSERT INTO ")
                .append(dialect.formatTableName(table.id()))
                .append(" (");
        for (int i = 0; i < cols.size(); i++) {
            if (i > 0) sb.append(", ");
            sb.append(dialect.quoteIdentifier(cols.get(i).name()));
        }
        sb.append(overridingSystemValue ? ") OVERRIDING SYSTEM VALUE VALUES (" : ") VALUES (");
        for (int i = 0; i < cols.size(); i++) {
            if (i > 0) sb.append(", ");
            sb.append('?');
        }
        sb.append(')');
        return sb.toString();
    }

    private void setTypedParameter(PreparedStatement ps, int index, Object value, ColumnDef col) throws SQLException {
        if (value == null) {
            // DB2 JCC and Oracle reject Types.NULL (0) with SQLCODE -4228; pass the concrete JDBC SQL type.
            ps.setNull(index, jdbcSqlType(col));
            return;
        }
        // PostgreSQL requires Types.OTHER for custom ENUM types, UUID, and JSON/JSONB columns
        if (dialect.type() == dev.sdg.core.dialect.DialectType.POSTGRESQL && col != null && value instanceof String s) {
            if (col.logicalType() == LogicalType.UUID
                    || col.logicalType() == LogicalType.JSON
                    || isCustomPostgresEnum(col)) {
                ps.setObject(index, s, Types.OTHER);
                return;
            }
        }
        switch (value) {
            case LocalDate d -> ps.setDate(index, java.sql.Date.valueOf(d));
            case LocalTime t -> ps.setTime(index, java.sql.Time.valueOf(t));
            case LocalDateTime dt -> ps.setTimestamp(index, Timestamp.valueOf(dt));
            case BigDecimal bd -> ps.setBigDecimal(index, bd);
            case Integer i -> ps.setInt(index, i);
            case Long l -> ps.setLong(index, l);
            case Double d -> ps.setDouble(index, d);
            case Boolean b -> ps.setBoolean(index, b);
            default -> ps.setObject(index, value);
        }
    }

    private static int jdbcSqlType(ColumnDef col) {
        if (col == null || col.logicalType() == null) return Types.VARCHAR;
        return switch (col.logicalType()) {
            case INTEGER -> Types.INTEGER;
            case BIGINT -> Types.BIGINT;
            case DECIMAL -> Types.DECIMAL;
            case DOUBLE -> Types.DOUBLE;
            case BOOLEAN -> Types.BOOLEAN;
            case CHAR -> Types.CHAR;
            case STRING, UUID, JSON, XML -> Types.VARCHAR;
            case CLOB -> Types.CLOB;
            case BINARY -> Types.VARBINARY;
            case DATE -> Types.DATE;
            case TIME -> Types.TIME;
            case TIMESTAMP -> Types.TIMESTAMP;
        };
    }

    private static boolean isCustomPostgresEnum(ColumnDef col) {
        if (col.logicalType() != LogicalType.STRING || col.rawSqlType() == null) return false;
        String upper = col.rawSqlType().trim().toUpperCase(Locale.ROOT);
        return !(upper.startsWith("VARCHAR") || upper.startsWith("CHAR") || upper.equals("BPCHAR")
                || upper.equals("TEXT") || upper.equals("NAME") || upper.equals("CITEXT"));
    }

    private void rollbackQuietly() {
        try {
            connection.rollback();
        } catch (SQLException e) {
            log.debug("Failed to roll back JDBC transaction during cleanup: {}", e.getMessage());
        }
    }
}
