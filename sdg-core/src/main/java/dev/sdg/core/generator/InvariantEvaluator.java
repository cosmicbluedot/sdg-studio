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
 */
final class InvariantEvaluator {

    private static final int MAX_SAMPLE_VIOLATIONS = 3;

    private interface Monitor {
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
                case ROW_PREDICATE -> monitors.add(new RowPredicateMonitor(inv, primaryTp.table()));
                case PARENT_CHILD_CARDINALITY -> {
                    TablePlan childTp = findTablePlan(plan.insertOrder(), inv.getChildTable());
                    if (childTp == null) {
                        monitors.add(new MissingTableMonitor(inv));
                    } else {
                        ForeignKeyDef fk = resolveFk(childTp.table(), primaryTp.table().id(), inv.getFkColumns());
                        monitors.add(new ParentChildCardinalityMonitor(inv, primaryTp.table(), childTp.table(), fk));
                    }
                }
                case LIFECYCLE_ORDER -> {
                    ForeignKeyDef fk = resolveChildDrivingFk(primaryTp, inv.getFkColumns());
                    monitors.add(new LifecycleOrderMonitor(inv, primaryTp.table(), fk));
                }
                case SIBLING_SUM -> {
                    ForeignKeyDef fk = resolveChildDrivingFk(primaryTp, inv.getFkColumns());
                    TableDef parentDef = (fk != null && byId.containsKey(fk.targetTable()))
                            ? byId.get(fk.targetTable()).table() : null;
                    monitors.add(new SiblingSumMonitor(inv, primaryTp.table(), parentDef, fk));
                }
                case LOGICAL_UNIQUE -> monitors.add(new LogicalUniqueMonitor(inv, primaryTp.table()));
                case EXCLUSIVE_GROUP -> monitors.add(new ExclusiveGroupMonitor(inv, primaryTp.table()));
                case SCOPED_FK -> {
                    ForeignKeyDef fk = resolveChildDrivingFk(primaryTp, inv.getFkColumns());
                    monitors.add(new ScopedFkMonitor(inv, primaryTp.table(), fk));
                }
                case STATE_MACHINE -> {
                    ForeignKeyDef fk = resolveChildDrivingFk(primaryTp, inv.getFkColumns());
                    StateMachineConfig sm = config.findTableConfig(primaryTp.table().id())
                            .map(TableConfig::getStateMachine)
                            .orElse(null);
                    monitors.add(new StateMachineMonitor(inv, primaryTp.table(), fk, sm));
                }
                case NON_OVERLAPPING_RANGE -> {
                    ForeignKeyDef fk = resolveChildDrivingFk(primaryTp, inv.getFkColumns());
                    monitors.add(new NonOverlappingRangeMonitor(inv, primaryTp.table(), fk));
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

    private static final class RowPredicateMonitor implements Monitor {
        private final BusinessInvariantConfig inv;
        private final TableId targetId;
        private long checked = 0;
        private long violations = 0;

        RowPredicateMonitor(BusinessInvariantConfig inv, TableDef table) {
            this.inv = inv;
            this.targetId = table.id();
        }

        @Override
        public void onRow(TableDef table, Map<String, Object> row, ParentContext parentCtx) {
            if (!table.id().equals(targetId)) return;
            if (inv.getWhen() != null && !inv.getWhen().isBlank()
                    && !SpelExpressionEvaluator.SHARED.evaluateBoolean(inv.getWhen(), row, parentCtx)) {
                return;
            }
            checked++;
            if (!SpelExpressionEvaluator.SHARED.evaluateBoolean(inv.getExpression(), row, parentCtx)) {
                violations++;
            }
        }

        @Override
        public QualityReport.AssertionResult finish() {
            boolean pass = violations == 0;
            String details = pass
                    ? "0 violations across " + checked + " rows (100% legal)"
                    : violations + " violation(s) out of " + checked + " rows failed '" + inv.getExpression() + "'";
            return new QualityReport.AssertionResult(labelOf(inv), targetId.qualifiedName(), pass, details);
        }
    }

    private static final class ParentChildCardinalityMonitor implements Monitor {
        private final BusinessInvariantConfig inv;
        private final TableDef parentDef;
        private final TableDef childDef;
        private final ForeignKeyDef fk;
        private final Map<List<Object>, Integer> matchingParentChildCounts = new LinkedHashMap<>();

        ParentChildCardinalityMonitor(BusinessInvariantConfig inv, TableDef parentDef, TableDef childDef, ForeignKeyDef fk) {
            this.inv = inv;
            this.parentDef = parentDef;
            this.childDef = childDef;
            this.fk = fk;
        }

        @Override
        public void onRow(TableDef table, Map<String, Object> row, ParentContext parentCtx) {
            if (fk == null) return;
            if (table.id().equals(parentDef.id())) {
                if (inv.getWhen() == null || inv.getWhen().isBlank()
                        || SpelExpressionEvaluator.SHARED.evaluateBoolean(inv.getWhen(), row, ParentContext.EMPTY)) {
                    List<Object> key = extractTuple(row, fk.targetColumns());
                    matchingParentChildCounts.putIfAbsent(key, 0);
                }
            } else if (table.id().equals(childDef.id())) {
                List<Object> fkKey = extractTuple(row, fk.sourceColumns());
                if (matchingParentChildCounts.containsKey(fkKey)) {
                    matchingParentChildCounts.merge(fkKey, 1, Integer::sum);
                }
            }
        }

        @Override
        public QualityReport.AssertionResult finish() {
            if (fk == null) {
                return new QualityReport.AssertionResult(labelOf(inv), parentDef.id().qualifiedName(), false,
                        "No foreign key found linking " + childDef.id() + " -> " + parentDef.id());
            }
            long violations = 0;
            List<String> samples = new ArrayList<>();
            for (Map.Entry<List<Object>, Integer> e : matchingParentChildCounts.entrySet()) {
                int cnt = e.getValue();
                boolean badMin = inv.getMinCount() != null && cnt < inv.getMinCount();
                boolean badMax = inv.getMaxCount() != null && cnt > inv.getMaxCount();
                if (badMin || badMax) {
                    violations++;
                    if (samples.size() < MAX_SAMPLE_VIOLATIONS) {
                        samples.add("parent=" + e.getKey() + " had " + cnt + " children");
                    }
                }
            }
            boolean pass = violations == 0;
            String details = pass
                    ? "0 violations across " + matchingParentChildCounts.size() + " matching parents (100% legal)"
                    : violations + " violation(s) out of " + matchingParentChildCounts.size()
                            + " matching parents (" + String.join(", ", samples) + ")";
            return new QualityReport.AssertionResult(labelOf(inv), parentDef.id().qualifiedName(), pass, details);
        }
    }

    private static final class LifecycleOrderMonitor implements Monitor {
        private record EventPoint(Object orderKey, long arrival, Object dateVal, boolean firstMatch, boolean lastMatch) {}

        private final BusinessInvariantConfig inv;
        private final TableDef childDef;
        private final ForeignKeyDef fk;
        private final Map<List<Object>, List<EventPoint>> eventsByParent = new LinkedHashMap<>();
        private long arrivalSeq = 0;

        LifecycleOrderMonitor(BusinessInvariantConfig inv, TableDef childDef, ForeignKeyDef fk) {
            this.inv = inv;
            this.childDef = childDef;
            this.fk = fk;
        }

        @Override
        public void onRow(TableDef table, Map<String, Object> row, ParentContext parentCtx) {
            if (!table.id().equals(childDef.id()) || fk == null) return;
            List<Object> key = extractTuple(row, fk.sourceColumns());
            Object orderKey = (inv.getOrderByColumn() != null && !inv.getOrderByColumn().isBlank())
                    ? CaseInsensitiveRowView.getCI(row, inv.getOrderByColumn()) : null;
            Object dateVal = (inv.getMonotonicDateColumn() != null && !inv.getMonotonicDateColumn().isBlank())
                    ? CaseInsensitiveRowView.getCI(row, inv.getMonotonicDateColumn()) : null;
            boolean firstOk = inv.getFirstMatchExpression() == null || inv.getFirstMatchExpression().isBlank()
                    || SpelExpressionEvaluator.SHARED.evaluateBoolean(inv.getFirstMatchExpression(), row, parentCtx);
            boolean lastOk = inv.getLastMatchExpression() == null || inv.getLastMatchExpression().isBlank()
                    || SpelExpressionEvaluator.SHARED.evaluateBoolean(inv.getLastMatchExpression(), row, parentCtx);
            eventsByParent.computeIfAbsent(key, _ -> new ArrayList<>())
                    .add(new EventPoint(orderKey, arrivalSeq++, dateVal, firstOk, lastOk));
        }

        @Override
        public QualityReport.AssertionResult finish() {
            if (fk == null) {
                return new QualityReport.AssertionResult(labelOf(inv), childDef.id().qualifiedName(), false,
                        "No foreign key found on " + childDef.id() + " to group lifecycle chains");
            }
            long violations = 0;
            List<String> samples = new ArrayList<>();
            for (Map.Entry<List<Object>, List<EventPoint>> e : eventsByParent.entrySet()) {
                List<EventPoint> pts = e.getValue();
                if (pts.isEmpty()) continue;
                pts.sort((a, b) -> {
                    if (a.orderKey() != null && b.orderKey() != null) {
                        int cmp = compareFlexible(a.orderKey(), b.orderKey());
                        if (cmp != 0) return cmp;
                    }
                    return Long.compare(a.arrival(), b.arrival());
                });

                boolean bad = false;
                String reason = null;
                if (inv.getFirstMatchExpression() != null && !inv.getFirstMatchExpression().isBlank()
                        && !pts.getFirst().firstMatch()) {
                    bad = true;
                    reason = "first event failed '" + inv.getFirstMatchExpression() + "'";
                }
                if (!bad && inv.getLastMatchExpression() != null && !inv.getLastMatchExpression().isBlank()
                        && !pts.getLast().lastMatch()) {
                    bad = true;
                    reason = "last event failed '" + inv.getLastMatchExpression() + "'";
                }
                if (!bad && inv.getMonotonicDateColumn() != null && !inv.getMonotonicDateColumn().isBlank()) {
                    Object prevDate = null;
                    for (EventPoint p : pts) {
                        if (prevDate != null && p.dateVal() != null && compareFlexible(p.dateVal(), prevDate) < 0) {
                            bad = true;
                            reason = "non-monotonic " + inv.getMonotonicDateColumn() + " (" + p.dateVal() + " < " + prevDate + ")";
                            break;
                        }
                        if (p.dateVal() != null) prevDate = p.dateVal();
                    }
                }
                if (bad) {
                    violations++;
                    if (samples.size() < MAX_SAMPLE_VIOLATIONS) {
                        samples.add("parent=" + e.getKey() + ": " + reason);
                    }
                }
            }
            boolean pass = violations == 0;
            String details = pass
                    ? "0 violations across " + eventsByParent.size() + " lifecycle chains (100% legal)"
                    : violations + " violation(s) out of " + eventsByParent.size()
                            + " lifecycle chains (" + String.join("; ", samples) + ")";
            return new QualityReport.AssertionResult(labelOf(inv), childDef.id().qualifiedName(), pass, details);
        }
    }

    private static final class SiblingSumMonitor implements Monitor {
        private final BusinessInvariantConfig inv;
        private final TableDef childDef;
        private final TableDef parentDef;
        private final ForeignKeyDef fk;
        private final Map<List<Object>, BigDecimal> actualSums = new LinkedHashMap<>();
        private final Map<List<Object>, BigDecimal> expectedTotals = new HashMap<>();

        SiblingSumMonitor(BusinessInvariantConfig inv, TableDef childDef, TableDef parentDef, ForeignKeyDef fk) {
            this.inv = inv;
            this.childDef = childDef;
            this.parentDef = parentDef;
            this.fk = fk;
        }

        @Override
        public void onRow(TableDef table, Map<String, Object> row, ParentContext parentCtx) {
            if (fk == null) return;
            if (parentDef != null && table.id().equals(parentDef.id())
                    && inv.getExpectedTotalExpression() != null && !inv.getExpectedTotalExpression().isBlank()) {
                List<Object> key = extractTuple(row, fk.targetColumns());
                Object val = SpelExpressionEvaluator.SHARED.evaluate(
                        inv.getExpectedTotalExpression(), row, ParentContext.ofDrivingParent(row));
                BigDecimal bd = toBigDecimal(val);
                if (bd != null) expectedTotals.put(key, bd);
            } else if (table.id().equals(childDef.id())) {
                if (inv.getWhen() != null && !inv.getWhen().isBlank()
                        && !SpelExpressionEvaluator.SHARED.evaluateBoolean(inv.getWhen(), row, parentCtx)) {
                    return;
                }
                List<Object> key = extractTuple(row, fk.sourceColumns());
                BigDecimal val = toBigDecimal(CaseInsensitiveRowView.getCI(row, inv.getSumColumn()));
                actualSums.merge(key, val != null ? val : BigDecimal.ZERO, BigDecimal::add);
            }
        }

        @Override
        public void onDeferredUpdate(TableId tableId, Map<String, Object> pkValues, Map<String, Object> updates) {
            if (fk == null || parentDef == null || !tableId.equals(parentDef.id())) return;
            if (inv.getExpectedTotalExpression() == null || inv.getExpectedTotalExpression().isBlank()) return;
            Map<String, Object> merged = new LinkedHashMap<>(pkValues);
            merged.putAll(updates);
            List<Object> key = extractTuple(merged, fk.targetColumns());
            Object val = SpelExpressionEvaluator.SHARED.evaluate(
                    inv.getExpectedTotalExpression(), merged, ParentContext.ofDrivingParent(merged));
            BigDecimal bd = toBigDecimal(val);
            if (bd != null) expectedTotals.put(key, bd);
        }

        @Override
        public QualityReport.AssertionResult finish() {
            if (fk == null) {
                return new QualityReport.AssertionResult(labelOf(inv), childDef.id().qualifiedName(), false,
                        "No foreign key found on " + childDef.id() + " to group sibling sums");
            }
            BigDecimal tol = inv.getTolerance() != null ? inv.getTolerance().abs() : new BigDecimal("0.0001");
            long violations = 0;
            List<String> samples = new ArrayList<>();
            for (Map.Entry<List<Object>, BigDecimal> e : actualSums.entrySet()) {
                BigDecimal expected = expectedTotals.getOrDefault(e.getKey(), inv.getExpectedTotal());
                if (expected == null) continue;
                BigDecimal diff = e.getValue().subtract(expected).abs();
                if (diff.compareTo(tol) > 0) {
                    violations++;
                    if (samples.size() < MAX_SAMPLE_VIOLATIONS) {
                        samples.add("parent=" + e.getKey() + " sum=" + e.getValue() + " expected=" + expected);
                    }
                }
            }
            boolean pass = violations == 0;
            String details = pass
                    ? "0 violations across " + actualSums.size() + " sibling groups (100% exact)"
                    : violations + " violation(s) out of " + actualSums.size()
                            + " sibling groups (" + String.join("; ", samples) + ")";
            return new QualityReport.AssertionResult(labelOf(inv), childDef.id().qualifiedName(), pass, details);
        }
    }

    private static final class LogicalUniqueMonitor implements Monitor {
        private final BusinessInvariantConfig inv;
        private final TableId targetId;
        private final Set<List<Object>> seen = new HashSet<>();
        private long checked = 0;
        private long duplicates = 0;

        LogicalUniqueMonitor(BusinessInvariantConfig inv, TableDef table) {
            this.inv = inv;
            this.targetId = table.id();
        }

        @Override
        public void onRow(TableDef table, Map<String, Object> row, ParentContext parentCtx) {
            if (!table.id().equals(targetId)) return;
            if (inv.getWhen() != null && !inv.getWhen().isBlank()
                    && !SpelExpressionEvaluator.SHARED.evaluateBoolean(inv.getWhen(), row, parentCtx)) {
                return;
            }
            checked++;
            List<Object> key = extractTuple(row, inv.getColumns());
            if (!seen.add(key)) duplicates++;
        }

        @Override
        public QualityReport.AssertionResult finish() {
            boolean pass = duplicates == 0;
            String details = pass
                    ? "0 duplicates across " + checked + " rows (100% unique)"
                    : duplicates + " duplicate key(s) out of " + checked + " rows on " + inv.getColumns();
            return new QualityReport.AssertionResult(labelOf(inv), targetId.qualifiedName(), pass, details);
        }
    }

    private static final class ExclusiveGroupMonitor implements Monitor {
        private final BusinessInvariantConfig inv;
        private final TableId targetId;
        private final boolean required;
        private long checked = 0;
        private long violations = 0;

        ExclusiveGroupMonitor(BusinessInvariantConfig inv, TableDef table) {
            this.inv = inv;
            this.targetId = table.id();
            this.required = inv.getRequired() == null || inv.getRequired();
        }

        @Override
        public void onRow(TableDef table, Map<String, Object> row, ParentContext parentCtx) {
            if (!table.id().equals(targetId)) return;
            if (inv.getWhen() != null && !inv.getWhen().isBlank()
                    && !SpelExpressionEvaluator.SHARED.evaluateBoolean(inv.getWhen(), row, parentCtx)) {
                return;
            }
            checked++;
            int nonNull = 0;
            for (String col : inv.getColumns()) {
                if (CaseInsensitiveRowView.getCI(row, col) != null) nonNull++;
            }
            boolean ok = required ? (nonNull == 1) : (nonNull <= 1);
            if (!ok) violations++;
        }

        @Override
        public QualityReport.AssertionResult finish() {
            boolean pass = violations == 0;
            String details = pass
                    ? "0 XOR violations across " + checked + " rows (100% legal)"
                    : violations + " row(s) out of " + checked + " violated XOR group " + inv.getColumns();
            return new QualityReport.AssertionResult(labelOf(inv), targetId.qualifiedName(), pass, details);
        }
    }

    private static final class ScopedFkMonitor implements Monitor {
        private final BusinessInvariantConfig inv;
        private final TableDef childDef;
        private final ForeignKeyDef fk;
        private long checked = 0;
        private long violations = 0;
        private final List<String> samples = new ArrayList<>();

        ScopedFkMonitor(BusinessInvariantConfig inv, TableDef childDef, ForeignKeyDef fk) {
            this.inv = inv;
            this.childDef = childDef;
            this.fk = fk;
        }

        @Override
        public void onRow(TableDef table, Map<String, Object> row, ParentContext parentCtx) {
            if (!table.id().equals(childDef.id()) || fk == null) return;
            if (inv.getWhen() != null && !inv.getWhen().isBlank()
                    && !SpelExpressionEvaluator.SHARED.evaluateBoolean(inv.getWhen(), row, parentCtx)) {
                return;
            }
            boolean fkPopulated = false;
            for (String srcCol : fk.sourceColumns()) {
                if (CaseInsensitiveRowView.getCI(row, srcCol) != null) {
                    fkPopulated = true;
                    break;
                }
            }
            if (!fkPopulated) return;

            checked++;
            Object localVal = CaseInsensitiveRowView.getCI(row, inv.getLocalColumn());
            Map<String, Object> targetParent = parentCtx.fkParentRow(fk.sourceColumns().getFirst());
            Object parentMatchVal = targetParent != null
                    ? CaseInsensitiveRowView.getCI(targetParent, inv.getMatchColumn())
                    : null;

            boolean matches = localVal != null && parentMatchVal != null
                    && ScopedForeignKeyIndex.normalizeKey(localVal)
                            .equals(ScopedForeignKeyIndex.normalizeKey(parentMatchVal));
            if (!matches) {
                violations++;
                if (samples.size() < MAX_SAMPLE_VIOLATIONS) {
                    samples.add(inv.getLocalColumn() + "=" + localVal + " != "
                            + fk.targetTable().name() + "." + inv.getMatchColumn() + "=" + parentMatchVal);
                }
            }
        }

        @Override
        public QualityReport.AssertionResult finish() {
            if (fk == null) {
                return new QualityReport.AssertionResult(labelOf(inv), childDef.id().qualifiedName(), false,
                        "No matching foreign key found on " + childDef.id() + " for columns " + inv.getFkColumns());
            }
            boolean pass = violations == 0;
            String details = pass
                    ? "0 cross-owner leaks across " + checked + " rows (100% tenant-isolated)"
                    : violations + " cross-owner leak(s) out of " + checked + " rows (" + String.join("; ", samples) + ")";
            return new QualityReport.AssertionResult(labelOf(inv), childDef.id().qualifiedName(), pass, details);
        }
    }

    private static final class StateMachineMonitor implements Monitor {
        private record StateEvent(Object orderKey, long arrival, String state, Object dateVal) {}

        private final BusinessInvariantConfig inv;
        private final TableDef childDef;
        private final ForeignKeyDef fk;
        private final String stateCol;
        private final String orderCol;
        private final String dateCol;
        private final String initialState;
        private final Set<String> explicitTerminalStates;
        private final Map<String, Set<String>> allowedUpper;
        private final Map<List<Object>, List<StateEvent>> eventsByParent = new LinkedHashMap<>();
        private long arrivalSeq = 0;

        StateMachineMonitor(
                BusinessInvariantConfig inv,
                TableDef childDef,
                ForeignKeyDef fk,
                StateMachineConfig fallbackSm
        ) {
            this.inv = inv;
            this.childDef = childDef;
            this.fk = fk;
            this.stateCol = firstNonBlank(inv.getStateColumn(), fallbackSm != null ? fallbackSm.getStateColumn() : null);
            this.orderCol = firstNonBlank(inv.getOrderByColumn(), fallbackSm != null ? fallbackSm.getSequenceColumn() : null);
            this.dateCol = firstNonBlank(inv.getMonotonicDateColumn(), fallbackSm != null ? fallbackSm.getDateColumn() : null);
            this.initialState = firstNonBlank(inv.getInitialState(), fallbackSm != null ? fallbackSm.getInitialState() : null);

            Set<String> terms = new HashSet<>();
            for (String t : inv.getTerminalStates()) {
                if (t != null && !t.isBlank()) terms.add(t.trim().toUpperCase(Locale.ROOT));
            }
            this.explicitTerminalStates = terms;

            Map<String, Set<String>> allowed = new HashMap<>();
            if (!inv.getAllowedTransitions().isEmpty()) {
                for (Map.Entry<String, List<String>> e : inv.getAllowedTransitions().entrySet()) {
                    Set<String> targets = new HashSet<>();
                    if (e.getValue() != null) {
                        for (String to : e.getValue()) {
                            if (to != null && !to.isBlank()) targets.add(to.trim().toUpperCase(Locale.ROOT));
                        }
                    }
                    allowed.put(e.getKey().trim().toUpperCase(Locale.ROOT), targets);
                }
            } else if (fallbackSm != null) {
                for (StateMachineConfig.StateConfig st : fallbackSm.getStates()) {
                    if (st.getName() == null || st.getName().isBlank()) continue;
                    Set<String> targets = new HashSet<>();
                    for (StateMachineConfig.TransitionConfig tr : st.getTransitions()) {
                        if (tr.getTo() != null && !tr.getTo().isBlank()) {
                            targets.add(tr.getTo().trim().toUpperCase(Locale.ROOT));
                        }
                    }
                    allowed.put(st.getName().trim().toUpperCase(Locale.ROOT), targets);
                }
            }
            this.allowedUpper = allowed;
        }

        @Override
        public void onRow(TableDef table, Map<String, Object> row, ParentContext parentCtx) {
            if (!table.id().equals(childDef.id()) || fk == null || stateCol == null) return;
            List<Object> key = extractTuple(row, fk.sourceColumns());
            Object rawState = CaseInsensitiveRowView.getCI(row, stateCol);
            String state = rawState != null ? rawState.toString().trim() : "";
            Object orderKey = orderCol != null ? CaseInsensitiveRowView.getCI(row, orderCol) : null;
            Object dateVal = dateCol != null ? CaseInsensitiveRowView.getCI(row, dateCol) : null;
            eventsByParent.computeIfAbsent(key, _ -> new ArrayList<>())
                    .add(new StateEvent(orderKey, arrivalSeq++, state, dateVal));
        }

        @Override
        public QualityReport.AssertionResult finish() {
            if (fk == null || stateCol == null) {
                return new QualityReport.AssertionResult(labelOf(inv), childDef.id().qualifiedName(), false,
                        "StateMachine invariant requires a foreign key and stateColumn on " + childDef.id());
            }
            long violations = 0;
            List<String> samples = new ArrayList<>();
            for (Map.Entry<List<Object>, List<StateEvent>> e : eventsByParent.entrySet()) {
                List<StateEvent> events = e.getValue();
                if (events.isEmpty()) continue;
                events.sort((a, b) -> {
                    if (a.orderKey() != null && b.orderKey() != null) {
                        int cmp = compareFlexible(a.orderKey(), b.orderKey());
                        if (cmp != 0) return cmp;
                    }
                    return Long.compare(a.arrival(), b.arrival());
                });

                String reason = null;
                if (initialState != null && !events.getFirst().state().equalsIgnoreCase(initialState)) {
                    reason = "started in '" + events.getFirst().state() + "' instead of '" + initialState + "'";
                }
                if (reason == null && !allowedUpper.isEmpty()) {
                    for (int i = 1; i < events.size(); i++) {
                        String from = events.get(i - 1).state().toUpperCase(Locale.ROOT);
                        String to = events.get(i).state().toUpperCase(Locale.ROOT);
                        Set<String> validTargets = allowedUpper.getOrDefault(from, Set.of());
                        if (!validTargets.contains(to)) {
                            reason = "illegal transition " + events.get(i - 1).state() + " -> " + events.get(i).state();
                            break;
                        }
                    }
                }
                if (reason == null && dateCol != null) {
                    Object prevDate = null;
                    for (StateEvent ev : events) {
                        if (prevDate != null && ev.dateVal() != null && compareFlexible(ev.dateVal(), prevDate) < 0) {
                            reason = "non-monotonic " + dateCol + " (" + ev.dateVal() + " < " + prevDate + ")";
                            break;
                        }
                        if (ev.dateVal() != null) prevDate = ev.dateVal();
                    }
                }
                if (reason == null && !explicitTerminalStates.isEmpty()
                        && !explicitTerminalStates.contains(events.getLast().state().toUpperCase(Locale.ROOT))) {
                    reason = "ended in non-terminal state '" + events.getLast().state() + "'";
                }
                if (reason != null) {
                    violations++;
                    if (samples.size() < MAX_SAMPLE_VIOLATIONS) {
                        samples.add("parent=" + e.getKey() + ": " + reason);
                    }
                }
            }
            boolean pass = violations == 0;
            String details = pass
                    ? "0 illegal transitions across " + eventsByParent.size() + " state-machine walks (100% valid)"
                    : violations + " invalid walk(s) out of " + eventsByParent.size()
                            + " (" + String.join("; ", samples) + ")";
            return new QualityReport.AssertionResult(labelOf(inv), childDef.id().qualifiedName(), pass, details);
        }

        private static String firstNonBlank(String a, String b) {
            if (a != null && !a.isBlank()) return a;
            if (b != null && !b.isBlank()) return b;
            return null;
        }
    }

    private static final class NonOverlappingRangeMonitor implements Monitor {
        private record Interval(LocalDate start, LocalDate end) {}

        private final BusinessInvariantConfig inv;
        private final TableDef targetDef;
        private final List<String> partitionCols;
        private final int maxConcurrent;
        private final Map<List<Object>, List<Interval>> intervalsByPartition = new LinkedHashMap<>();
        private long totalIntervals = 0;
        private long invalidOrderCount = 0;

        NonOverlappingRangeMonitor(BusinessInvariantConfig inv, TableDef targetDef, ForeignKeyDef fallbackFk) {
            this.inv = inv;
            this.targetDef = targetDef;
            if (!inv.getColumns().isEmpty()) {
                this.partitionCols = inv.getColumns();
            } else if (!inv.getFkColumns().isEmpty()) {
                this.partitionCols = inv.getFkColumns();
            } else if (fallbackFk != null) {
                this.partitionCols = fallbackFk.sourceColumns();
            } else {
                this.partitionCols = List.of();
            }
            this.maxConcurrent = inv.getMaxConcurrent() != null ? Math.max(1, inv.getMaxConcurrent()) : 1;
        }

        @Override
        public void onRow(TableDef table, Map<String, Object> row, ParentContext parentCtx) {
            if (!table.id().equals(targetDef.id())) return;
            if (inv.getWhen() != null && !inv.getWhen().isBlank()
                    && !SpelExpressionEvaluator.SHARED.evaluateBoolean(inv.getWhen(), row, parentCtx)) {
                return;
            }
            LocalDate start = RowAssignmentPlanner.toLocalDate(CaseInsensitiveRowView.getCI(row, inv.getStartColumn()));
            LocalDate end = RowAssignmentPlanner.toLocalDate(CaseInsensitiveRowView.getCI(row, inv.getEndColumn()));
            if (start == null || end == null) return;
            totalIntervals++;
            if (end.isBefore(start)) {
                invalidOrderCount++;
                return;
            }
            List<Object> partKey = partitionCols.isEmpty()
                    ? List.of("__GLOBAL__")
                    : extractTuple(row, partitionCols);
            intervalsByPartition.computeIfAbsent(partKey, _ -> new ArrayList<>()).add(new Interval(start, end));
        }

        @Override
        public QualityReport.AssertionResult finish() {
            long overlaps = invalidOrderCount;
            List<String> samples = new ArrayList<>();
            if (invalidOrderCount > 0) {
                samples.add(invalidOrderCount + " row(s) had " + inv.getEndColumn() + " < " + inv.getStartColumn());
            }

            for (Map.Entry<List<Object>, List<Interval>> e : intervalsByPartition.entrySet()) {
                List<Interval> list = e.getValue();
                list.sort(Comparator.comparing(Interval::start).thenComparing(Interval::end));
                PriorityQueue<LocalDate> activeEnds = new PriorityQueue<>();
                for (Interval iv : list) {
                    while (!activeEnds.isEmpty() && activeEnds.peek().isBefore(iv.start())) {
                        activeEnds.poll();
                    }
                    activeEnds.offer(iv.end());
                    if (activeEnds.size() > maxConcurrent) {
                        overlaps++;
                        if (samples.size() < MAX_SAMPLE_VIOLATIONS) {
                            samples.add("partition=" + e.getKey() + " conflict at ["
                                    + iv.start() + ".." + iv.end() + "] (" + activeEnds.size()
                                    + " active > max " + maxConcurrent + ")");
                        }
                    }
                }
            }
            boolean pass = overlaps == 0;
            String details = pass
                    ? "0 overlaps across " + totalIntervals + " intervals in "
                            + intervalsByPartition.size() + " partition(s) (100% conflict-free)"
                    : overlaps + " overlap violation(s) across " + totalIntervals
                            + " intervals (" + String.join("; ", samples) + ")";
            return new QualityReport.AssertionResult(labelOf(inv), targetDef.id().qualifiedName(), pass, details);
        }
    }

    private static String labelOf(BusinessInvariantConfig inv) {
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

    private static List<Object> extractTuple(Map<String, Object> row, List<String> cols) {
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

    private static BigDecimal toBigDecimal(Object val) {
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
    private static int compareFlexible(Object a, Object b) {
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
