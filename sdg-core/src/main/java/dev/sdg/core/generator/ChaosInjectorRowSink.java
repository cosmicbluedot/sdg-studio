package dev.sdg.core.generator;

import dev.sdg.core.api.PublicApi;
import dev.sdg.core.config.ChaosConfig;
import dev.sdg.core.config.ChaosConfig.ChaosMode;
import dev.sdg.core.config.TableMode;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.ForeignKeyDef;
import dev.sdg.core.schema.LogicalType;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.schema.TableId;

import java.math.BigDecimal;
import java.util.*;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Deterministic outer-loop chaos fault-injection {@link RowSink} decorator using Vitter's
 * geometric skip-counter ({@code floor(ln(U) / ln(1 - p))}) so un-mutated rows pass through in
 * {@code O(1)} without touching {@link RowGenerationPipeline} or {@link QualityReport} clean stats.
 */
@PublicApi
public final class ChaosInjectorRowSink implements RowSink, AutoCloseable {

    private static final int MAX_LOGGED_RECORDS = 500;
    private static final List<ChaosMode> ALL_MODES = List.of(ChaosMode.values());

    private final RowSink delegate;
    private final SchemaModel schema;
    private final ChaosConfig config;
    private final long seed;
    private final double rate;
    private final List<ChaosMode> modes;
    private final Set<String> targetTablesUpper;
    private final int maxInjections;
    private final AtomicLong sharedInjections;
    private final CounterRng rng = new CounterRng();
    private final Map<Integer, ChaosInjectorRowSink> componentChildren = new ConcurrentSkipListMap<>();

    private final Map<String, Long> countsByMode = new LinkedHashMap<>();
    private final Map<String, Long> countsByTable = new LinkedHashMap<>();
    private final List<QualityReport.ChaosInjectionRecord> records = new ArrayList<>();
    private long totalRowsObserved;
    private long totalInjections;
    private long rowsUntilNext;
    private TableDef currentTable;
    private boolean currentTableTargeted;

    public ChaosInjectorRowSink(RowSink delegate, SchemaModel schema, ChaosConfig config, long projectSeed) {
        this(delegate, schema, config, projectSeed, new AtomicLong(0L));
    }

    private ChaosInjectorRowSink(
            RowSink delegate, SchemaModel schema, ChaosConfig config, long projectSeed, AtomicLong sharedInjections
    ) {
        this.delegate = Objects.requireNonNull(delegate, "delegate sink must not be null");
        this.schema = schema;
        this.config = Objects.requireNonNull(config, "chaos config must not be null");
        this.seed = config.getSeed() != null ? config.getSeed() : (projectSeed ^ 0xC4A051EED080L);
        this.rate = Math.clamp(Double.isFinite(config.getRate()) ? config.getRate() : 0.0, 0.0, 0.5);
        this.modes = (config.getModes() == null || config.getModes().isEmpty()) ? ALL_MODES : List.copyOf(config.getModes());
        this.maxInjections = config.getMaxInjections() != null ? Math.max(0, config.getMaxInjections()) : Integer.MAX_VALUE;
        this.sharedInjections = sharedInjections;
        Set<String> targets = new HashSet<>();
        for (String t : config.getTargetTables()) {
            if (t != null && !t.isBlank()) targets.add(t.trim().toUpperCase(Locale.ROOT));
        }
        this.targetTablesUpper = Set.copyOf(targets);
        this.rng.reseed(this.seed);
        this.rowsUntilNext = computeNextSkip();
    }

    @Override
    public synchronized void onTableStart(TableDef table, TableMode mode) {
        this.currentTable = table;
        this.currentTableTargeted = isTableTargeted(table);
        delegate.onTableStart(table, mode);
    }

    @Override
    public synchronized void onRow(GeneratedRow row) {
        totalRowsObserved++;
        if (!config.isEnabled() || rate <= 0.0 || !isRowTargeted(row.tableId())) {
            delegate.onRow(row);
            return;
        }
        if (rowsUntilNext > 0L) {
            rowsUntilNext--;
            delegate.onRow(row);
            return;
        }
        rowsUntilNext = computeNextSkip();
        if (sharedInjections.get() >= maxInjections) {
            delegate.onRow(row);
            return;
        }

        TableDef table = resolveTable(row.tableId());
        ChaosMode chosen = modes.get(rng.nextInt(modes.size()));
        if (chosen == ChaosMode.DUPLICATE_ROW) {
            if (!tryAcquireInjectionSlot()) {
                delegate.onRow(row);
                return;
            }
            delegate.onRow(row);
            delegate.onRow(row);
            recordInjection(row.tableId(), row.rowIndex(), "*", chosen, "1 row", "2 rows");
            return;
        }

        GeneratedRow mutated = mutateRow(row, table, chosen);
        delegate.onRow(mutated);
    }

    @Override
    public void onDeferredUpdate(TableId tableId, Map<String, Object> pkValues, Map<String, Object> fkUpdates) {
        delegate.onDeferredUpdate(tableId, pkValues, fkUpdates);
    }

    @Override
    public void onTableEnd(TableDef table, long rowsEmitted) {
        delegate.onTableEnd(table, rowsEmitted);
    }

    @Override
    public void flush() {
        delegate.flush();
    }

    @Override
    public boolean supportsParallelComponents() {
        return delegate.supportsParallelComponents();
    }

    @Override
    public RowSink forkForComponent(int componentIndex) {
        RowSink forkedDelegate = delegate.forkForComponent(componentIndex);
        ChaosConfig childCfg = copyConfigWithSeed(config, seed ^ ((componentIndex + 1L) * CounterRng.GOLDEN_GAMMA));
        ChaosInjectorRowSink child = new ChaosInjectorRowSink(forkedDelegate, schema, childCfg, seed, sharedInjections);
        componentChildren.put(componentIndex, child);
        return child;
    }

    @Override
    public void close() throws Exception {
        if (delegate instanceof AutoCloseable ac) {
            ac.close();
        }
    }

    public synchronized QualityReport.ChaosManifest buildManifest() {
        long rows = this.totalRowsObserved;
        long inj = this.totalInjections;
        Map<String, Long> byMode = new LinkedHashMap<>(this.countsByMode);
        Map<String, Long> byTable = new LinkedHashMap<>(this.countsByTable);
        List<QualityReport.ChaosInjectionRecord> combined = new ArrayList<>(this.records);

        for (ChaosInjectorRowSink child : componentChildren.values()) {
            QualityReport.ChaosManifest cm = child.buildManifest();
            rows += cm.totalRowsObserved();
            inj += cm.totalInjections();
            cm.countsByMode().forEach((k, v) -> byMode.merge(k, v, Long::sum));
            cm.countsByTable().forEach((k, v) -> byTable.merge(k, v, Long::sum));
            for (QualityReport.ChaosInjectionRecord r : cm.injections()) {
                if (combined.size() < MAX_LOGGED_RECORDS) combined.add(r);
            }
        }
        return new QualityReport.ChaosManifest(
                config.isEnabled(), rate, rows, inj, byMode, byTable, combined);
    }

    private GeneratedRow mutateRow(GeneratedRow row, TableDef table, ChaosMode mode) {
        Map<String, Object> copy = new LinkedHashMap<>(row.values());
        switch (mode) {
            case NULL_NON_NULLABLE -> {
                ColumnDef target = pickColumn(table, copy, c -> !c.nullable());
                if (target != null) {
                    return applyMutation(row, copy, target.name(), copy.get(target.name()), null, mode);
                }
            }
            case NUMERIC_OUTLIER -> {
                ColumnDef target = pickColumn(table, copy,
                        c -> c.logicalType() == LogicalType.INTEGER || c.logicalType() == LogicalType.BIGINT
                                || c.logicalType() == LogicalType.DECIMAL || c.logicalType() == LogicalType.DOUBLE);
                if (target != null) {
                    Object outlier = switch (target.logicalType()) {
                        case INTEGER -> 999_999_999;
                        case BIGINT -> 99_999_999_999L;
                        case DOUBLE -> 9.99e11;
                        case DECIMAL -> new BigDecimal("999999999.99");
                        default -> 999_999;
                    };
                    return applyMutation(row, copy, target.name(), copy.get(target.name()), outlier, mode);
                }
            }
            case STRING_TRUNCATE_OVERFLOW -> {
                ColumnDef target = pickColumn(table, copy,
                        c -> c.logicalType() == LogicalType.STRING || c.logicalType() == LogicalType.CHAR);
                if (target != null) {
                    int maxLen = target.effectiveMaxLength(16);
                    String overflow = "CHAOS_" + "X".repeat(maxLen + 24);
                    return applyMutation(row, copy, target.name(), copy.get(target.name()), overflow, mode);
                }
            }
            case BAD_DATE_FORMAT -> {
                ColumnDef target = pickColumn(table, copy,
                        c -> c.logicalType() == LogicalType.DATE || c.logicalType() == LogicalType.TIMESTAMP
                                || c.logicalType() == LogicalType.TIME);
                if (target != null) {
                    return applyMutation(row, copy, target.name(), copy.get(target.name()), "99/99/INVALID", mode);
                }
            }
            case FK_ORPHAN -> {
                if (table != null && !table.foreignKeys().isEmpty()) {
                    ForeignKeyDef fk = table.foreignKeys().get(rng.nextInt(table.foreignKeys().size()));
                    String colName = fk.sourceColumns().getFirst();
                    ColumnDef col = table.findColumn(colName).orElse(null);
                    String actualKey = col != null ? col.name() : colName;
                    Object orphan = (col != null && (col.logicalType() == LogicalType.STRING || col.logicalType() == LogicalType.CHAR))
                            ? "ORPHAN_FK_999999"
                            : ((col != null && col.logicalType() == LogicalType.UUID)
                            ? "00000000-0000-0000-0000-000000000000"
                            : -999_999);
                    return applyMutation(row, copy, actualKey, copy.get(actualKey), orphan, mode);
                }
            }
            case DUPLICATE_ROW -> { }
        }
        return row;
    }

    private GeneratedRow applyMutation(
            GeneratedRow row, Map<String, Object> copy, String colName, Object orig, Object mutated, ChaosMode mode
    ) {
        if (!tryAcquireInjectionSlot()) {
            return row;
        }
        copy.put(colName, mutated);
        recordInjection(row.tableId(), row.rowIndex(), colName, mode, String.valueOf(orig), String.valueOf(mutated));
        return new GeneratedRow(row.tableId(), row.rowIndex(), copy, row.scenarioName());
    }

    private boolean tryAcquireInjectionSlot() {
        while (true) {
            long cur = sharedInjections.get();
            if (cur >= maxInjections) return false;
            if (sharedInjections.compareAndSet(cur, cur + 1L)) return true;
        }
    }

    private ColumnDef pickColumn(TableDef table, Map<String, Object> values, java.util.function.Predicate<ColumnDef> pred) {
        if (table == null) return null;
        List<ColumnDef> matches = new ArrayList<>();
        for (ColumnDef col : table.columns()) {
            if (values.containsKey(col.name()) && pred.test(col)) {
                matches.add(col);
            }
        }
        return matches.isEmpty() ? null : matches.get(rng.nextInt(matches.size()));
    }

    private void recordInjection(
            TableId tableId, long rowIndex, String column, ChaosMode mode, String origVal, String injVal
    ) {
        totalInjections++;
        countsByMode.merge(mode.name(), 1L, Long::sum);
        String tbl = tableId.qualifiedName();
        countsByTable.merge(tbl, 1L, Long::sum);
        if (records.size() < MAX_LOGGED_RECORDS) {
            records.add(new QualityReport.ChaosInjectionRecord(tbl, rowIndex, column, mode.name(), origVal, injVal));
        }
    }

    private long computeNextSkip() {
        if (rate <= 0.0) return Long.MAX_VALUE;
        if (rate >= 0.5) return rng.nextDouble() < rate ? 0L : 1L;
        double u = Math.max(1e-12, 1.0 - rng.nextDouble());
        return Math.max(0L, (long) Math.floor(Math.log(u) / Math.log(1.0 - rate)));
    }

    private boolean isRowTargeted(TableId id) {
        if (currentTable != null && currentTable.id().equals(id)) {
            return currentTableTargeted;
        }
        return targetTablesUpper.isEmpty()
                || targetTablesUpper.contains(id.qualifiedName().toUpperCase(Locale.ROOT))
                || targetTablesUpper.contains(id.sqlName().toUpperCase(Locale.ROOT))
                || targetTablesUpper.contains(id.name().toUpperCase(Locale.ROOT));
    }

    private boolean isTableTargeted(TableDef table) {
        if (table == null || targetTablesUpper.isEmpty()) return true;
        TableId id = table.id();
        return targetTablesUpper.contains(id.qualifiedName().toUpperCase(Locale.ROOT))
                || targetTablesUpper.contains(id.sqlName().toUpperCase(Locale.ROOT))
                || targetTablesUpper.contains(id.name().toUpperCase(Locale.ROOT));
    }

    private TableDef resolveTable(TableId id) {
        if (currentTable != null && currentTable.id().equals(id)) return currentTable;
        return schema != null ? schema.findTable(id).orElse(null) : null;
    }

    private static ChaosConfig copyConfigWithSeed(ChaosConfig src, long newSeed) {
        ChaosConfig c = new ChaosConfig();
        c.setEnabled(src.isEnabled());
        c.setRate(src.getRate());
        c.setModes(src.getModes());
        c.setTargetTables(src.getTargetTables());
        c.setAllowConstraintViolations(src.isAllowConstraintViolations());
        c.setMaxInjections(src.getMaxInjections());
        c.setSeed(newSeed);
        return c;
    }
}
