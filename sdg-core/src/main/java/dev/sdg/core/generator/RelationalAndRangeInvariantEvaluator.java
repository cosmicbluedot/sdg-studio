package dev.sdg.core.generator;

import dev.sdg.core.config.BusinessInvariantConfig;
import dev.sdg.core.generator.InvariantEvaluator.Monitor;
import dev.sdg.core.schema.ForeignKeyDef;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.schema.TableId;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.*;

import static dev.sdg.core.generator.InvariantEvaluator.MAX_SAMPLE_VIOLATIONS;
import static dev.sdg.core.generator.InvariantEvaluator.extractTuple;
import static dev.sdg.core.generator.InvariantEvaluator.labelOf;
import static dev.sdg.core.generator.InvariantEvaluator.toBigDecimal;

/**
 * Package-private collaborator supplying cross-table, sibling-group, and interval monitors for
 * {@link InvariantEvaluator}: parent-child cardinality, sibling sums / rollups, tenant-scoped
 * foreign keys, and non-overlapping date ranges.
 */
final class RelationalAndRangeInvariantEvaluator {

    private RelationalAndRangeInvariantEvaluator() {}

    static Monitor parentChildCardinality(
            BusinessInvariantConfig inv,
            TableDef parentDef,
            TableDef childDef,
            ForeignKeyDef fk
    ) {
        return new ParentChildCardinalityMonitor(inv, parentDef, childDef, fk);
    }

    static Monitor siblingSum(
            BusinessInvariantConfig inv,
            TableDef childDef,
            TableDef parentDef,
            ForeignKeyDef fk
    ) {
        return new SiblingSumMonitor(inv, childDef, parentDef, fk);
    }

    static Monitor scopedFk(BusinessInvariantConfig inv, TableDef childDef, ForeignKeyDef fk) {
        return new ScopedFkMonitor(inv, childDef, fk);
    }

    static Monitor nonOverlappingRange(
            BusinessInvariantConfig inv,
            TableDef targetDef,
            ForeignKeyDef fallbackFk
    ) {
        return new NonOverlappingRangeMonitor(inv, targetDef, fallbackFk);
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
}
