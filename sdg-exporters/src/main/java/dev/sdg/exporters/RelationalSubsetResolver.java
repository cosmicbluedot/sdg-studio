package dev.sdg.exporters;

import com.fasterxml.jackson.annotation.JsonInclude;
import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.SubsetConfig;
import dev.sdg.core.config.SubsetConfig.SubsetExecutionMode;
import dev.sdg.core.dialect.DatabaseDialect;
import dev.sdg.core.dialect.DialectId;
import dev.sdg.core.dialect.DialectRegistry;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.planner.CompositeKey;
import dev.sdg.core.planner.DependencyPlanner;
import dev.sdg.core.planner.SubsetGraphPlanner;
import dev.sdg.core.planner.SubsetGraphPlanner.PlannedTable;
import dev.sdg.core.planner.SubsetGraphPlanner.StaticSubsetPlan;
import dev.sdg.core.schema.*;
import dev.sdg.exporters.subset.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.*;

/**
 * Dual-mode live JDBC implementation of two-phase Smart Relational Subsetting:
 * <ul>
 *   <li><b>Mode A ({@code TEMP_TABLE})</b>: writable session temporary tables and SQL semi-joins.</li>
 *   <li><b>Mode B ({@code OUT_OF_CORE})</b>: keyset-cursor pagination backed by {@link Roaring64Bitmap}
 *       and disk-spillable {@link SpillableKeySet}s (safe for read-only standby replicas).</li>
 * </ul>
 */
public final class RelationalSubsetResolver {

    private static final Logger log = LoggerFactory.getLogger(RelationalSubsetResolver.class);

    static final int SINGLE_KEY_BATCH = SubsetSqlSupport.SINGLE_KEY_BATCH;

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record SubsetEstimate(
            String anchorTable, SubsetConfig.SampleMode mode, List<PlannedTable> tables,
            Map<String, Long> sourceRowCounts, Map<String, Long> selectedRowCounts,
            long totalSourceRows, long totalSelectedRows, double reductionPct,
            List<String> truncatedTables, List<String> warnings,
            boolean hasCycles, boolean hasSelfReferences, boolean zeroOrphanGuaranteed
    ) {}

    public record ResolvedSubset(
            StaticSubsetPlan staticPlan,
            Map<TableId, Set<CompositeKey>> selectedKeys,
            Set<TableId> fullCopyTables,
            Set<TableId> noPkTables,
            Map<String, Long> sourceRowCounts,
            Map<String, Long> selectedRowCounts,
            long totalSourceRows,
            long totalSelectedRows,
            double reductionPct,
            List<String> truncatedTables,
            List<String> warnings,
            boolean zeroOrphanGuaranteed
    ) implements AutoCloseable {
        /** Returns a JSON-safe summary containing zero raw primary-key values. */
        public SubsetEstimate toEstimate() {
            return new SubsetEstimate(
                    staticPlan.anchorTable(), staticPlan.mode(), staticPlan.tables(),
                    sourceRowCounts, selectedRowCounts, totalSourceRows, totalSelectedRows,
                    reductionPct, truncatedTables, warnings,
                    staticPlan.hasCycles(), staticPlan.hasSelfReferences(), zeroOrphanGuaranteed);
        }

        @Override
        public void close() {
            if (selectedKeys == null) return;
            for (Set<CompositeKey> keys : selectedKeys.values()) {
                if (keys instanceof AutoCloseable ac) {
                    try { ac.close(); } catch (Exception ignored) {}
                }
            }
        }
    }

    public ResolvedSubset resolve(
            Connection connection, DialectType dialectType, SchemaModel rawSchema,
            ProjectConfig config, SubsetConfig subset, String dataSourceFilter, long defaultSeed
    ) throws SQLException {
        return resolveForDialect(connection, dialectType != null ? DialectId.from(dialectType) : null,
                rawSchema, config, subset, dataSourceFilter, defaultSeed);
    }

    public ResolvedSubset resolveForDialect(
            Connection connection, DialectId dialectId, SchemaModel rawSchema,
            ProjectConfig config, SubsetConfig subset, String dataSourceFilter, long defaultSeed
    ) throws SQLException {
        Objects.requireNonNull(connection, "connection must not be null");
        Objects.requireNonNull(rawSchema, "schema must not be null");
        Objects.requireNonNull(subset, "subset must not be null");

        DatabaseDialect dialect = DialectRegistry.get(dialectId != null ? dialectId : rawSchema.dialectId());
        SchemaModel schema = DependencyPlanner.enrichWithLogicalForeignKeys(rawSchema, config);
        StaticSubsetPlan staticPlan = SubsetGraphPlanner.plan(schema, config, subset, dataSourceFilter);

        Map<TableId, TableDef> byId = new LinkedHashMap<>();
        String dsFilter = (dataSourceFilter != null && !dataSourceFilter.isBlank()) ? dataSourceFilter.trim() : null;
        for (TableDef t : schema.allTables()) {
            if (dsFilter != null && t.id().dataSource() != null && !t.id().dataSource().equalsIgnoreCase(dsFilter)) continue;
            byId.put(t.id(), t);
        }

        TableDef anchor = SubsetGraphPlanner.findTable(byId.values(), staticPlan.anchorTable());
        if (anchor == null) throw new IllegalArgumentException("Anchor table not found: " + staticPlan.anchorTable());
        if (anchor.primaryKeyColumns().isEmpty()) {
            throw new IllegalArgumentException(
                    "Anchor table " + anchor.id().qualifiedName() + " must declare a PRIMARY KEY for smart relational subsetting.");
        }

        Set<TableId> excluded = new HashSet<>();
        for (String name : subset.getExcludedTables()) {
            TableDef t = SubsetGraphPlanner.findTable(byId.values(), name);
            if (t != null && !t.id().equals(anchor.id())) excluded.add(t.id());
        }
        Set<TableId> fullCopy = new LinkedHashSet<>();
        for (String name : subset.getFullCopyTables()) {
            TableDef t = SubsetGraphPlanner.findTable(byId.values(), name);
            if (t != null && !excluded.contains(t.id()) && !t.id().equals(anchor.id())) fullCopy.add(t.id());
        }

        Map<TableId, List<ForeignKeyDef>> incoming = new HashMap<>();
        for (TableDef t : byId.values()) {
            for (ForeignKeyDef fk : t.foreignKeys()) {
                if (!fk.isSelfReference() && byId.containsKey(fk.targetTable())) {
                    incoming.computeIfAbsent(fk.targetTable(), _ -> new ArrayList<>()).add(fk);
                }
            }
        }

        long seed = subset.getSeed() != null ? subset.getSeed() : defaultSeed;
        int maxPerTable = subset.effectiveMaxRowsPerTable();
        int spillThreshold = subset.effectiveSpillThresholdKeys();
        List<String> warnings = new ArrayList<>(staticPlan.warnings());

        TempTableSubsetExecutor.TempExecutionResult exec = executeDualMode(
                connection, dialect, staticPlan, byId, anchor, excluded, fullCopy,
                incoming, subset, seed, warnings);

        try {
            for (Map.Entry<TableId, Set<CompositeKey>> entry : exec.selectedKeys().entrySet()) {
                TableDef table = byId.get(entry.getKey());
                if (table == null || entry.getValue().size() <= 1) continue;
                Optional<ForeignKeyDef> selfFk = table.foreignKeys().stream()
                        .filter(ForeignKeyDef::isSelfReference).findFirst();
                if (selfFk.isPresent()) {
                    Set<CompositeKey> previous = entry.getValue();
                    Set<CompositeKey> ordered = SubsetSqlSupport.orderSelfReferencingRootFirst(
                            connection, dialect, table, selfFk.get(), previous, warnings, spillThreshold);
                    entry.setValue(ordered);
                    if (previous != ordered && previous instanceof AutoCloseable ac) {
                        try { ac.close(); } catch (Exception ignored) {}
                    }
                }
            }

            Map<String, Long> sourceCounts = new LinkedHashMap<>();
            Map<String, Long> selectedCounts = new LinkedHashMap<>();
            long totalSrc = 0L;
            long totalSel = 0L;
            for (PlannedTable pt : staticPlan.tables()) {
                TableDef t = SubsetGraphPlanner.findTable(byId.values(), pt.table());
                if (t == null) continue;
                long src = SubsetSqlSupport.estimateTableRows(connection, dialect, t, subset.isUseCatalogRowEstimates());
                long sel = fullCopy.contains(t.id()) ? src
                        : exec.selectedKeys().containsKey(t.id())
                            ? (exec.selectedKeys().get(t.id()) instanceof SpillableKeySet sks
                                ? sks.sizeLong() : exec.selectedKeys().get(t.id()).size())
                            : -1L;
                sourceCounts.put(pt.table(), src);
                selectedCounts.put(pt.table(), sel);
                totalSrc += src;
                if (sel >= 0) totalSel += sel;
            }
            double reduction = totalSrc > 0 ? Math.round((1.0 - (double) totalSel / totalSrc) * 1000.0) / 10.0 : 0.0;
            if (!exec.truncatedTables().isEmpty()) {
                warnings.add("Hit maxRowsPerTable (" + maxPerTable + ") cap on: " + String.join(", ", exec.truncatedTables()));
            }

            return new ResolvedSubset(
                    staticPlan, exec.selectedKeys(), fullCopy, exec.noPkTables(),
                    sourceCounts, selectedCounts, totalSrc, totalSel,
                    Math.clamp(reduction, 0.0, 100.0),
                    List.copyOf(exec.truncatedTables()), List.copyOf(warnings), exec.zeroOrphanGuaranteed());
        } catch (Throwable t) {
            for (Set<CompositeKey> keys : exec.selectedKeys().values()) {
                if (keys instanceof AutoCloseable ac) {
                    try { ac.close(); } catch (Exception ignored) {}
                }
            }
            throw t;
        }
    }

    private TempTableSubsetExecutor.TempExecutionResult executeDualMode(
            Connection connection, DatabaseDialect dialect, StaticSubsetPlan staticPlan,
            Map<TableId, TableDef> byId, TableDef anchor, Set<TableId> excluded, Set<TableId> fullCopy,
            Map<TableId, List<ForeignKeyDef>> incoming, SubsetConfig subset, long seed, List<String> warnings
    ) throws SQLException {
        DatabaseDialect execDialect = isH2Connection(connection) ? DialectRegistry.get(DialectType.GENERIC) : dialect;
        SubsetExecutionMode requested = subset.getExecutionMode();
        if (requested == SubsetExecutionMode.TEMP_TABLE) {
            return new TempTableSubsetExecutor().execute(
                    connection, execDialect, staticPlan, byId, anchor, excluded, fullCopy,
                    incoming, subset, seed, warnings);
        }
        if (requested == SubsetExecutionMode.AUTO
                && !StandbyReplicaDetector.isReadOnlyOrStandby(connection, execDialect.type())) {
            try {
                return new TempTableSubsetExecutor().execute(
                        connection, execDialect, staticPlan, byId, anchor, excluded, fullCopy,
                        incoming, subset, seed, warnings);
            } catch (TempTableSubsetExecutor.TempTableFallbackException fallback) {
                log.info("Falling back to OUT_OF_CORE subsetting: {}", fallback.getMessage());
                warnings.add("Temp-table subsetting unavailable; fell back to OUT_OF_CORE mode.");
            }
        } else if (requested == SubsetExecutionMode.AUTO) {
            warnings.add("Read-only or standby source detected; executing OUT_OF_CORE keyset subsetting.");
        }

        CopyMaskSqlSupport.enforceReadOnlyBestEffort(connection);
        return new OutOfCoreSubsetExecutor().execute(
                connection, execDialect, staticPlan, byId, anchor, excluded, fullCopy,
                incoming, subset, seed, warnings);
    }

    private static boolean isH2Connection(Connection connection) {
        try {
            var meta = connection.getMetaData();
            String product = meta != null ? meta.getDatabaseProductName() : null;
            return product != null && product.equalsIgnoreCase("H2");
        } catch (SQLException ignored) {
            return false;
        }
    }

    @FunctionalInterface
    interface RowConsumer {
        void accept(ResultSet rs) throws SQLException;
    }

    static void forEachKeyBatch(
            Connection conn, DatabaseDialect dialect, TableDef table, List<ColumnDef> keyCols,
            Collection<CompositeKey> keys, String selectPrefix, String orderBySuffix, RowConsumer consumer
    ) throws SQLException {
        SubsetSqlSupport.forEachKeyBatch(conn, dialect, table, keyCols, keys, selectPrefix, orderBySuffix, consumer::accept);
    }

    static List<ColumnDef> resolveColumnDefs(TableDef table, List<String> colNames) {
        return SubsetSqlSupport.resolveColumnDefs(table, colNames);
    }

    static CompositeKey readKey(ResultSet rs, int startColIndex, List<ColumnDef> defs) throws SQLException {
        return SubsetSqlSupport.readKey(rs, startColIndex, defs);
    }
}
