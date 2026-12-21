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

    private final List<Monitor> monitors = new ArrayList<>();
    private final Map<String, Long> rowInvariantViolations = new LinkedHashMap<>();

    InvariantEvaluator(GenerationPlan plan, ProjectConfig config) {
        if (config.getInvariants().isEmpty()) return;

        Map<TableId, TablePlan> byId = new LinkedHashMap<>();
        for (TablePlan tp : plan.insertOrder()) {
            byId.put(tp.table().id(), tp);
        }

        for (BusinessInvariantConfig inv : config.getInvariants()) {
            TablePlan primaryTp = findTablePlan(plan.insertOrder(), inv.getTable());
            if (primaryTp == null) {
                monitors.add(new MissingTableMonitor(inv));
                continue;
            }
            switch (inv.getType()) {
                case ROW_PREDICATE -> monitors.add(
                        RowAndLifecycleInvariantEvaluator.rowPredicate(inv, primaryTp.table()));
                case PARENT_CHILD_CARDINALITY -> {
                    TablePlan childTp = findTablePlan(plan.insertOrder(), inv.getChildTable());
                    if (childTp == null) {
                        monitors.add(new MissingTableMonitor(inv));
                    } else {
                        ForeignKeyDef fk = resolveFk(childTp.table(), primaryTp.table().id(), inv.getFkColumns());
                        monitors.add(RelationalAndRangeInvariantEvaluator.parentChildCardinality(
                                inv, primaryTp.table(), childTp.table(), fk));
                    }
                }
                case LIFECYCLE_ORDER -> {
                    ForeignKeyDef fk = resolveChildDrivingFk(primaryTp, inv.getFkColumns());
                    monitors.add(RowAndLifecycleInvariantEvaluator.lifecycleOrder(inv, primaryTp.table(), fk));
                }
                case SIBLING_SUM -> {
                    ForeignKeyDef fk = resolveChildDrivingFk(primaryTp, inv.getFkColumns());
                    TableDef parentDef = (fk != null && byId.containsKey(fk.targetTable()))
                            ? byId.get(fk.targetTable()).table() : null;
                    monitors.add(RelationalAndRangeInvariantEvaluator.siblingSum(
                            inv, primaryTp.table(), parentDef, fk));
                }
                case LOGICAL_UNIQUE -> monitors.add(
                        RowAndLifecycleInvariantEvaluator.logicalUnique(inv, primaryTp.table()));
                case EXCLUSIVE_GROUP -> monitors.add(
                        RowAndLifecycleInvariantEvaluator.exclusiveGroup(inv, primaryTp.table()));
                case SCOPED_FK -> {
                    ForeignKeyDef fk = resolveChildDrivingFk(primaryTp, inv.getFkColumns());
                    monitors.add(RelationalAndRangeInvariantEvaluator.scopedFk(inv, primaryTp.table(), fk));
                }
                case STATE_MACHINE -> {
                    ForeignKeyDef fk = resolveChildDrivingFk(primaryTp, inv.getFkColumns());
                    StateMachineConfig sm = config.findTableConfig(primaryTp.table().id())
                            .map(TableConfig::getStateMachine)
                            .orElse(null);
                    monitors.add(RowAndLifecycleInvariantEvaluator.stateMachine(inv, primaryTp.table(), fk, sm));
                }
                case NON_OVERLAPPING_RANGE -> {
                    ForeignKeyDef fk = resolveChildDrivingFk(primaryTp, inv.getFkColumns());
                    monitors.add(RelationalAndRangeInvariantEvaluator.nonOverlappingRange(inv, primaryTp.table(), fk));
                }
            }
        }
    }

    void recordRow(TableDef table, Map<String, Object> row, ParentContext parentCtx) {
        for (Monitor m : monitors) {
            m.onRow(table, row, parentCtx);
        }
    }

    void recordDeferredUpdate(TableId tableId, Map<String, Object> pkValues, Map<String, Object> updates) {
        for (Monitor m : monitors) {
            m.onDeferredUpdate(tableId, pkValues, updates);
        }
    }

    void recordRowInvariantExhausted(TableId tableId, String invariantName) {
        String key = tableId.qualifiedName() + " :: " + invariantName;
        rowInvariantViolations.merge(key, 1L, Long::sum);
    }

    List<QualityReport.AssertionResult> evaluate() {
        List<QualityReport.AssertionResult> results = new ArrayList<>(monitors.size() + rowInvariantViolations.size());
        for (Monitor m : monitors) {
            results.add(m.finish());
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

    private static TablePlan findTablePlan(List<TablePlan> order, String name) {
        if (name == null || name.isBlank()) return null;
        for (TablePlan tp : order) {
            if (tp.table().id().qualifiedName().equalsIgnoreCase(name)
                    || tp.table().id().sqlName().equalsIgnoreCase(name)
                    || tp.table().id().name().equalsIgnoreCase(name)) {
                return tp;
            }
        }
        return null;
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
