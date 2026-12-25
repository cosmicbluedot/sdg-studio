package dev.sdg.core.generator;

import dev.sdg.core.config.BusinessInvariantConfig;
import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.StateMachineConfig;
import dev.sdg.core.config.TableConfig;
import dev.sdg.core.planner.GenerationPlan;
import dev.sdg.core.planner.TablePlan;
import dev.sdg.core.schema.ForeignKeyDef;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.schema.TableId;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;

/**
 * Streaming, low-memory cross-table &amp; row-level business invariant evaluator.
 * <p>
 * Observes rows as they stream through {@link SyntheticDataGenerator} without buffering entire tables,
 * maintaining only compact per-parent accumulators so 100k+ row datasets can be verified with
 * provable {@code 0 violations (100% legal)} assertions inside {@link QualityReport}.
 * <p>
 * Delegates concrete monitor implementations to {@link RowAndLifecycleInvariantEvaluator}
 * (row predicates, logical unique keys, exclusive groups, lifecycles, state machines) and
 * {@link RelationalAndRangeInvariantEvaluator} (parent-child cardinality, sibling sums,
 * scoped foreign keys, non-overlapping ranges).
 */
final class InvariantEvaluator {

    static final int MAX_SAMPLE_VIOLATIONS = 3;

    interface Monitor {
        void onRow(TableDef table, Map<String, Object> row, ParentContext parentCtx);
        default void onDeferredUpdate(TableId tableId, Map<String, Object> pkValues, Map<String, Object> updates) {}
        QualityReport.AssertionResult finish();
    }

    private record RegisteredMonitor(int slot, Monitor monitor, List<TableId> observedTables) {}

    private final List<Monitor> monitors = new ArrayList<>();
    private final List<QualityReport.AssertionResult> finalizedResults = new ArrayList<>();
    private final Map<TableId, List<Monitor>> monitorsByTable = new HashMap<>();
    private final Map<TableId, List<Monitor>> deferredMonitorsByTable = new HashMap<>();
    private final Map<Integer, List<RegisteredMonitor>> retireAtStep = new HashMap<>();
    private final Map<TableId, List<RegisteredMonitor>> retireOnDeferredParent = new HashMap<>();
    private final Map<String, Long> rowInvariantViolations = new LinkedHashMap<>();

    InvariantEvaluator(GenerationPlan plan, ProjectConfig config) {
        this(plan, config, config.getInvariants());
    }

    InvariantEvaluator(GenerationPlan plan, ProjectConfig config, List<BusinessInvariantConfig> invariants) {
        if (invariants == null || invariants.isEmpty()) return;

        List<TablePlan> insertOrder = plan.insertOrder();
        Map<TableId, TablePlan> byId = new HashMap<>(insertOrder.size() * 2);
        Map<TableId, Integer> stepById = new HashMap<>(insertOrder.size() * 2);
        Map<String, TablePlan> byNameUpper = new HashMap<>(insertOrder.size() * 4);
        for (int i = 0; i < insertOrder.size(); i++) {
            TablePlan tp = insertOrder.get(i);
            TableId id = tp.table().id();
            byId.put(id, tp);
            stepById.put(id, i);
            byNameUpper.putIfAbsent(id.qualifiedName().toUpperCase(Locale.ROOT), tp);
            byNameUpper.putIfAbsent(id.sqlName().toUpperCase(Locale.ROOT), tp);
            byNameUpper.putIfAbsent(id.name().toUpperCase(Locale.ROOT), tp);
        }

        for (BusinessInvariantConfig inv : invariants) {
            TablePlan primaryTp = lookupTablePlan(byNameUpper, inv.getTable());
            if (primaryTp == null) {
                addStaticMonitor(new MissingTableMonitor(inv));
                continue;
            }
            TableId primaryId = primaryTp.table().id();
            switch (inv.getType()) {
                case ROW_PREDICATE -> registerMonitor(
                        RowAndLifecycleInvariantEvaluator.rowPredicate(inv, primaryTp.table()),
                        stepById, false, primaryId);
                case PARENT_CHILD_CARDINALITY -> {
                    TablePlan childTp = lookupTablePlan(byNameUpper, inv.getChildTable());
                    if (childTp == null) {
                        addStaticMonitor(new MissingTableMonitor(inv));
                    } else {
                        ForeignKeyDef fk = resolveFk(childTp.table(), primaryId, inv.getFkColumns());
                        Monitor m = RelationalAndRangeInvariantEvaluator.parentChildCardinality(
                                inv, primaryTp.table(), childTp.table(), fk);
                        if (childTp.table().id().equals(primaryId)) {
                            registerMonitor(m, stepById, false, primaryId);
                        } else {
                            registerMonitor(m, stepById, false, primaryId, childTp.table().id());
                        }
                    }
                }
                case LIFECYCLE_ORDER -> {
                    ForeignKeyDef fk = resolveChildDrivingFk(primaryTp, inv.getFkColumns());
                    registerMonitor(RowAndLifecycleInvariantEvaluator.lifecycleOrder(inv, primaryTp.table(), fk),
                            stepById, false, primaryId);
                }
                case SIBLING_SUM -> {
                    ForeignKeyDef fk = resolveChildDrivingFk(primaryTp, inv.getFkColumns());
                    TableDef parentDef = (fk != null && byId.containsKey(fk.targetTable()))
                            ? byId.get(fk.targetTable()).table() : null;
                    Monitor m = RelationalAndRangeInvariantEvaluator.siblingSum(
                            inv, primaryTp.table(), parentDef, fk);
                    boolean needsDeferred = parentDef != null
                            && inv.getExpectedTotalExpression() != null
                            && !inv.getExpectedTotalExpression().isBlank();
                    if (parentDef != null && !parentDef.id().equals(primaryId)) {
                        RegisteredMonitor rm = registerMonitor(m, stepById, needsDeferred, primaryId, parentDef.id());
                        if (needsDeferred) {
                            deferredMonitorsByTable.computeIfAbsent(parentDef.id(), _ -> new ArrayList<>(2)).add(m);
                            retireOnDeferredParent.computeIfAbsent(parentDef.id(), _ -> new ArrayList<>(2)).add(rm);
                        }
                    } else {
                        RegisteredMonitor rm = registerMonitor(m, stepById, needsDeferred, primaryId);
                        if (needsDeferred) {
                            deferredMonitorsByTable.computeIfAbsent(parentDef.id(), _ -> new ArrayList<>(2)).add(m);
                            retireOnDeferredParent.computeIfAbsent(parentDef.id(), _ -> new ArrayList<>(2)).add(rm);
                        }
                    }
                }
                case LOGICAL_UNIQUE -> registerMonitor(
                        RowAndLifecycleInvariantEvaluator.logicalUnique(inv, primaryTp.table()),
                        stepById, false, primaryId);
                case EXCLUSIVE_GROUP -> registerMonitor(
                        RowAndLifecycleInvariantEvaluator.exclusiveGroup(inv, primaryTp.table()),
                        stepById, false, primaryId);
                case SCOPED_FK -> {
                    ForeignKeyDef fk = resolveChildDrivingFk(primaryTp, inv.getFkColumns());
                    registerMonitor(RelationalAndRangeInvariantEvaluator.scopedFk(inv, primaryTp.table(), fk),
                            stepById, false, primaryId);
                }
                case STATE_MACHINE -> {
                    ForeignKeyDef fk = resolveChildDrivingFk(primaryTp, inv.getFkColumns());
                    StateMachineConfig sm = config.findTableConfig(primaryId)
                            .map(TableConfig::getStateMachine)
                            .orElse(null);
                    registerMonitor(RowAndLifecycleInvariantEvaluator.stateMachine(inv, primaryTp.table(), fk, sm),
                            stepById, false, primaryId);
                }
                case NON_OVERLAPPING_RANGE -> {
                    ForeignKeyDef fk = resolveChildDrivingFk(primaryTp, inv.getFkColumns());
                    registerMonitor(RelationalAndRangeInvariantEvaluator.nonOverlappingRange(inv, primaryTp.table(), fk),
                            stepById, false, primaryId);
                }
            }
        }
    }

    private void addStaticMonitor(Monitor monitor) {
        monitors.add(monitor);
        finalizedResults.add(null);
    }

    private RegisteredMonitor registerMonitor(
            Monitor monitor,
            Map<TableId, Integer> stepById,
            boolean keepUntilDeferredUpdates,
            TableId... observedTables
    ) {
        int slot = monitors.size();
        monitors.add(monitor);
        finalizedResults.add(null);
        List<TableId> tableList = List.of(observedTables);
        RegisteredMonitor rm = new RegisteredMonitor(slot, monitor, tableList);
        int lastStep = -1;
        for (TableId id : tableList) {
            monitorsByTable.computeIfAbsent(id, _ -> new ArrayList<>(2)).add(monitor);
            Integer step = stepById.get(id);
            if (step != null && step > lastStep) {
                lastStep = step;
            }
        }
        if (!keepUntilDeferredUpdates && lastStep >= 0) {
            retireAtStep.computeIfAbsent(lastStep, _ -> new ArrayList<>(2)).add(rm);
        }
        return rm;
    }

    /**
     * Finalizes and releases monitors whose last observed table has completed, keeping heap bounded
     * across 3,000+ table runs with hundreds of streaming invariants.
     */
    void onStepComplete(int completedStepIdx) {
        retireAll(retireAtStep.remove(completedStepIdx));
    }

    /**
     * Finalizes and releases deferred-update monitors (e.g. rollup-backed {@code SIBLING_SUM})
     * as soon as their parent table's deferred updates have been emitted.
     */
    void onDeferredParentFlushed(TableId parentId) {
        List<RegisteredMonitor> retiring = retireOnDeferredParent.remove(parentId);
        if (retiring != null) {
            deferredMonitorsByTable.remove(parentId);
            retireAll(retiring);
        }
    }

    private void retireAll(List<RegisteredMonitor> retiring) {
        if (retiring == null) return;
        for (RegisteredMonitor rm : retiring) {
            if (monitors.get(rm.slot()) == null) continue;
            finalizedResults.set(rm.slot(), rm.monitor().finish());
            monitors.set(rm.slot(), null);
            for (TableId tid : rm.observedTables()) {
                List<Monitor> list = monitorsByTable.get(tid);
                if (list != null) {
                    list.remove(rm.monitor());
                    if (list.isEmpty()) monitorsByTable.remove(tid);
                }
            }
        }
    }

    boolean hasMonitorsForTable(TableId tableId) {
        List<Monitor> tableMonitors = monitorsByTable.get(tableId);
        return tableMonitors != null && !tableMonitors.isEmpty();
    }

    void recordRow(TableDef table, Map<String, Object> row, ParentContext parentCtx) {
        List<Monitor> tableMonitors = monitorsByTable.get(table.id());
        if (tableMonitors == null) return;
        for (int i = 0; i < tableMonitors.size(); i++) {
            tableMonitors.get(i).onRow(table, row, parentCtx);
        }
    }

    void recordDeferredUpdate(TableId tableId, Map<String, Object> pkValues, Map<String, Object> updates) {
        List<Monitor> tableMonitors = deferredMonitorsByTable.get(tableId);
        if (tableMonitors == null) return;
        for (int i = 0; i < tableMonitors.size(); i++) {
            tableMonitors.get(i).onDeferredUpdate(tableId, pkValues, updates);
        }
    }

    void recordRowInvariantExhausted(TableId tableId, String invariantName) {
        String key = tableId.qualifiedName() + " :: " + invariantName;
        rowInvariantViolations.merge(key, 1L, Long::sum);
    }

    List<QualityReport.AssertionResult> evaluate() {
        List<QualityReport.AssertionResult> results = new ArrayList<>(monitors.size() + rowInvariantViolations.size());
        for (int i = 0; i < monitors.size(); i++) {
            QualityReport.AssertionResult precomputed = finalizedResults.get(i);
            if (precomputed != null) {
                results.add(precomputed);
            } else {
                Monitor m = monitors.get(i);
                if (m != null) {
                    results.add(m.finish());
                }
            }
        }
        for (Map.Entry<String, Long> e : rowInvariantViolations.entrySet()) {
            String[] parts = e.getKey().split(" :: ", 2);
            results.add(new QualityReport.AssertionResult(
                    "Row Invariant: " + (parts.length > 1 ? parts[1] : e.getKey()),
                    parts[0],
                    false,
                    e.getValue() + " row(s) violated generation-time rowInvariant after max retries"
            ));
        }
        return List.copyOf(results);
    }

    private static final class MissingTableMonitor implements Monitor {
        private final BusinessInvariantConfig inv;

        MissingTableMonitor(BusinessInvariantConfig inv) { this.inv = inv; }

        @Override
        public void onRow(TableDef table, Map<String, Object> row, ParentContext parentCtx) {}

        @Override
        public QualityReport.AssertionResult finish() {
            return new QualityReport.AssertionResult(
                    labelOf(inv),
                    String.valueOf(inv.getTable()),
                    false,
                    "Target table not present in generated plan"
            );
        }
    }

    static String labelOf(BusinessInvariantConfig inv) {
        return (inv.getName() != null && !inv.getName().isBlank())
                ? inv.getName()
                : inv.getType() + " on " + inv.getTable();
    }

    private static TablePlan lookupTablePlan(Map<String, TablePlan> byNameUpper, String name) {
        if (name == null || name.isBlank()) return null;
        return byNameUpper.get(name.trim().toUpperCase(Locale.ROOT));
    }

    private static ForeignKeyDef resolveFk(TableDef child, TableId parentId, List<String> fkCols) {
        for (ForeignKeyDef fk : child.foreignKeys()) {
            if (!fk.targetTable().equals(parentId)) continue;
            if (fkCols == null || fkCols.isEmpty() || matchesColumns(fk.sourceColumns(), fkCols)) {
                return fk;
            }
        }
        return null;
    }

    private static ForeignKeyDef resolveChildDrivingFk(TablePlan childTp, List<String> fkCols) {
        if (childTp.activeForeignKeys().isEmpty()) return null;
        if (fkCols != null && !fkCols.isEmpty()) {
            for (ForeignKeyDef fk : childTp.activeForeignKeys()) {
                if (matchesColumns(fk.sourceColumns(), fkCols)) return fk;
            }
        }
        return childTp.activeForeignKeys().getFirst();
    }

    static List<Object> extractTuple(Map<String, Object> row, List<String> cols) {
        List<Object> tuple = new ArrayList<>(cols.size());
        for (String c : cols) tuple.add(CaseInsensitiveRowView.getCI(row, c));
        return tuple;
    }

    private static boolean matchesColumns(List<String> a, List<String> b) {
        if (a.size() != b.size()) return false;
        for (int i = 0; i < a.size(); i++) {
            if (!a.get(i).equalsIgnoreCase(b.get(i))) return false;
        }
        return true;
    }

    static BigDecimal toBigDecimal(Object val) {
        if (val == null) return null;
        if (val instanceof BigDecimal bd) return bd;
        if (val instanceof Integer i) return BigDecimal.valueOf(i);
        if (val instanceof Long l) return BigDecimal.valueOf(l);
        if (val instanceof Number n) return BigDecimal.valueOf(n.doubleValue());
        try {
            return new BigDecimal(val.toString().trim());
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    static int compareFlexible(Object a, Object b) {
        if (a == b) return 0;
        if (a == null) return -1;
        if (b == null) return 1;
        if (a instanceof LocalDate da && b instanceof LocalDateTime db) return da.compareTo(db.toLocalDate());
        if (a instanceof LocalDateTime da && b instanceof LocalDate db) return da.toLocalDate().compareTo(db);
        if (a instanceof Comparable<?> ca && a.getClass().isInstance(b)) {
            return ((Comparable<Object>) ca).compareTo(b);
        }
        BigDecimal na = toBigDecimal(a);
        BigDecimal nb = toBigDecimal(b);
        if (na != null && nb != null) return na.compareTo(nb);
        return a.toString().compareTo(b.toString());
    }
}
