package dev.sdg.core.generator;

import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.TableConfig;
import dev.sdg.core.planner.GenerationPlan;
import dev.sdg.core.planner.TablePlan;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.ForeignKeyDef;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.schema.TableId;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.*;

/**
 * Tracks cross-table parent aggregate rollups ({@code SUM}, {@code COUNT}, {@code MIN}, {@code MAX},
 * {@code AVG}, {@code FIRST}, {@code LAST}) with optional SpEL {@code where} filtering,
 * {@code orderByColumn} ordering, and bottom-up reverse-topological cascade across 3+ levels
 * (e.g. {@code invoice_items -> invoices.amount -> accounts.total_billed}).
 */
final class RollupTracker {

    private record ActiveRollup(
            TableId parentTable,
            TableDef parentDef,
            ColumnDef targetColumn,
            TableId childTable,
            String childColumn,
            String function,
            String wherePredicate,
            String orderByColumn,
            ForeignKeyDef childFk,
            boolean childColumnIsRollupTarget
    ) {}

    private final List<TableId> reverseTopoOrder;
    private final Map<TableId, List<ActiveRollup>> byChild = new HashMap<>();
    private final Map<TableId, List<ActiveRollup>> byParent = new LinkedHashMap<>();
    private final Map<TableId, Set<TableId>> pendingChildrenByParent = new HashMap<>();
    private final Map<TableId, Set<TableId>> parentsByChild = new HashMap<>();
    private final Map<TableId, Set<String>> neededMidLevelCols = new HashMap<>();
    private final Set<TableId> completedTables = new HashSet<>();
    private final Set<TableId> emittedParents = new HashSet<>();
    private final Map<TableId, Map<List<Object>, Map<String, Object>>> parentPkIndex = new HashMap<>();
    private final Map<TableId, Map<List<Object>, Map<String, Object>>> parentPkValues = new LinkedHashMap<>();
    private final Map<TableId, Map<List<Object>, Map<String, Accumulator>>> stats = new LinkedHashMap<>();
    // For multi-level cascading rollups: retain minimal projected row snapshots for mid-level rows whose rollup target feeds an ancestor
    private final Map<TableId, Map<List<Object>, Map<String, Object>>> cascadingMidLevelRows = new HashMap<>();

    RollupTracker(GenerationPlan plan, ProjectConfig config, Map<TableId, Set<String>> retainedColumnsByTable) {
        this.reverseTopoOrder = plan.deleteOrder();
        List<ActiveRollup> resolved = resolveActiveRollups(plan, config);
        for (ActiveRollup ar : resolved) {
            byChild.computeIfAbsent(ar.childTable(), _ -> new ArrayList<>()).add(ar);
            byParent.computeIfAbsent(ar.parentTable(), _ -> new ArrayList<>()).add(ar);
            pendingChildrenByParent.computeIfAbsent(ar.parentTable(), _ -> new HashSet<>()).add(ar.childTable());
            parentsByChild.computeIfAbsent(ar.childTable(), _ -> new LinkedHashSet<>()).add(ar.parentTable());
            if (ar.childColumnIsRollupTarget()) {
                Set<String> cols = neededMidLevelCols.computeIfAbsent(ar.childTable(), _ -> new LinkedHashSet<>());
                cols.addAll(ar.childFk().sourceColumns());
                if (ar.childColumn() != null) cols.add(ar.childColumn());
                if (ar.orderByColumn() != null && !ar.orderByColumn().isBlank()) cols.add(ar.orderByColumn());
                if (ar.wherePredicate() != null && !ar.wherePredicate().isBlank()) {
                    // Preserve full row only when a custom where predicate references arbitrary columns
                    cols.clear();
                }
            }
            retainedColumnsByTable.computeIfAbsent(ar.parentTable(), _ -> new HashSet<>())
                    .addAll(ar.parentDef().primaryKeyColumns());
            retainedColumnsByTable.computeIfAbsent(ar.parentTable(), _ -> new HashSet<>())
                    .addAll(ar.childFk().targetColumns());
        }
    }

    boolean isInvolved(TableId tableId) {
        return byParent.containsKey(tableId) || byChild.containsKey(tableId);
    }

    void recordRow(TableDef table, Map<String, Object> rowValues) {
        List<ActiveRollup> parentRollups = byParent.get(table.id());
        if (parentRollups != null && !table.primaryKeyColumns().isEmpty()) {
            Map<String, Object> pkSnapshot = projectColumns(rowValues, table.primaryKeyColumns());
            List<Object> pkKey = extractKeyTuple(pkSnapshot, table.primaryKeyColumns());
            parentPkValues.computeIfAbsent(table.id(), _ -> new LinkedHashMap<>()).put(pkKey, pkSnapshot);
            Map<String, Accumulator> perCol = stats
                    .computeIfAbsent(table.id(), _ -> new LinkedHashMap<>())
                    .computeIfAbsent(pkKey, _ -> new LinkedHashMap<>());
            for (ActiveRollup ar : parentRollups) {
                perCol.computeIfAbsent(ar.targetColumn().name(), _ -> new Accumulator());
                List<Object> fkTargetTuple = extractKeyTuple(rowValues, ar.childFk().targetColumns());
                parentPkIndex.computeIfAbsent(table.id(), _ -> new HashMap<>()).put(fkTargetTuple, pkSnapshot);
            }
        }

        List<ActiveRollup> childRollups = byChild.get(table.id());
        if (childRollups != null) {
            boolean needsMidLevelCascade = false;
            for (ActiveRollup ar : childRollups) {
                if (ar.childColumnIsRollupTarget()) {
                    needsMidLevelCascade = true;
                    continue; // Will be fed after this mid-level table's own rollups are computed
                }
                feedChildIntoParent(ar, rowValues);
            }
            if (needsMidLevelCascade && !table.primaryKeyColumns().isEmpty()) {
                List<Object> pkKey = extractKeyTuple(rowValues, table.primaryKeyColumns());
                Set<String> colsToProject = neededMidLevelCols.get(table.id());
                Map<String, Object> snapshot = (colsToProject != null && !colsToProject.isEmpty())
                        ? projectColumns(rowValues, new ArrayList<>(colsToProject))
                        : new LinkedHashMap<>(rowValues);
                cascadingMidLevelRows
                        .computeIfAbsent(table.id(), _ -> new LinkedHashMap<>())
                        .put(pkKey, snapshot);
            }
        }
    }

    /**
     * Incrementally flushes and frees any parent table rollups whose feeding child tables have all
     * completed, cascading upward to grandparents immediately so rollup state stays O(1) across pods.
     */
    void onTableComplete(
            TableId tableId,
            RowSink sink,
            Map<TableId, QualityReport.Accumulator> reportAccumulators,
            InvariantEvaluator invariantEvaluator
    ) {
        completedTables.add(tableId);
        if (byParent.isEmpty()) return;

        // If this table is itself a rollup parent with no pending children remaining, flush it
        tryFlushParentAndCascade(tableId, sink, reportAccumulators, invariantEvaluator);

        // Notify any parent waiting on this completed child table
        Set<TableId> waitingParents = parentsByChild.get(tableId);
        if (waitingParents != null) {
            for (TableId parentId : waitingParents) {
                Set<TableId> pending = pendingChildrenByParent.get(parentId);
                if (pending != null) {
                    // Only remove leaf/non-cascading child on table completion; cascading children
                    // release their parent when the cascading child itself flushes its own rollups.
                    boolean hasCascadingEdge = false;
                    for (ActiveRollup ar : byChild.getOrDefault(tableId, List.of())) {
                        if (ar.parentTable().equals(parentId) && ar.childColumnIsRollupTarget()) {
                            hasCascadingEdge = true;
                            break;
                        }
                    }
                    if (!hasCascadingEdge) {
                        pending.remove(tableId);
                        tryFlushParentAndCascade(parentId, sink, reportAccumulators, invariantEvaluator);
                    }
                }
            }
        }
    }

    private void tryFlushParentAndCascade(
            TableId parentId,
            RowSink sink,
            Map<TableId, QualityReport.Accumulator> reportAccumulators,
            InvariantEvaluator invariantEvaluator
    ) {
        if (emittedParents.contains(parentId) || !completedTables.contains(parentId)) return;
        if (!byParent.containsKey(parentId)) return;
        Set<TableId> pending = pendingChildrenByParent.get(parentId);
        if (pending != null && !pending.isEmpty()) return;

        emitParentRollups(parentId, sink, reportAccumulators, invariantEvaluator);

        // Release any grandparent waiting on this mid-level cascading table
        Set<TableId> grandparents = parentsByChild.get(parentId);
        if (grandparents != null) {
            for (TableId gp : grandparents) {
                Set<TableId> gpPending = pendingChildrenByParent.get(gp);
                if (gpPending != null) {
                    gpPending.remove(parentId);
                    tryFlushParentAndCascade(gp, sink, reportAccumulators, invariantEvaluator);
                }
            }
        }
    }

    void emitDeferredUpdates(
            RowSink sink,
            Map<TableId, QualityReport.Accumulator> reportAccumulators,
            InvariantEvaluator invariantEvaluator
    ) {
        if (byParent.isEmpty()) return;

        // Safety sweep in reverse topological order for any parent not already flushed incrementally
        for (TableId parentId : reverseTopoOrder) {
            if (!emittedParents.contains(parentId) && byParent.containsKey(parentId)) {
                emitParentRollups(parentId, sink, reportAccumulators, invariantEvaluator);
            }
        }
    }

    private void emitParentRollups(
            TableId parentId,
            RowSink sink,
            Map<TableId, QualityReport.Accumulator> reportAccumulators,
            InvariantEvaluator invariantEvaluator
    ) {
        emittedParents.add(parentId);
        List<ActiveRollup> parentRollups = byParent.get(parentId);
        Map<List<Object>, Map<String, Object>> pkMapByKey = parentPkValues.remove(parentId);
        Map<List<Object>, Map<String, Accumulator>> statsByPk = stats.remove(parentId);
        parentPkIndex.remove(parentId);
        Map<List<Object>, Map<String, Object>> midRows = cascadingMidLevelRows.remove(parentId);
        if (parentRollups == null || parentRollups.isEmpty() || pkMapByKey == null || pkMapByKey.isEmpty()) {
            if (invariantEvaluator != null) {
                invariantEvaluator.onDeferredParentFlushed(parentId);
            }
            return;
        }
        if (statsByPk == null) statsByPk = Map.of();
        QualityReport.Accumulator acc = reportAccumulators.get(parentId);
        List<ActiveRollup> upwardRollups = byChild.get(parentId);

        for (Map.Entry<List<Object>, Map<String, Object>> pkEntry : pkMapByKey.entrySet()) {
            List<Object> pkKey = pkEntry.getKey();
            Map<String, Accumulator> colBuckets = statsByPk.getOrDefault(pkKey, Map.of());
            Map<String, Object> rollupUpdates = new LinkedHashMap<>();

            for (ActiveRollup ar : parentRollups) {
                Accumulator bucket = colBuckets.get(ar.targetColumn().name());
                if (bucket == null) continue;
                Object aggVal = bucket.compute(ar.function(), ar.targetColumn());
                if (aggVal != null) {
                    rollupUpdates.put(ar.targetColumn().name(), aggVal);
                }
            }

            if (!rollupUpdates.isEmpty()) {
                sink.onDeferredUpdate(parentId, pkEntry.getValue(), rollupUpdates);
                if (acc != null) acc.incrementDeferredUpdates();
                if (invariantEvaluator != null) {
                    invariantEvaluator.recordDeferredUpdate(parentId, pkEntry.getValue(), rollupUpdates);
                }
            }

            // Cascade updated mid-level row upward into any grandparent rollups
            if (midRows != null && upwardRollups != null) {
                Map<String, Object> midRow = midRows.get(pkKey);
                if (midRow != null) {
                    midRow.putAll(rollupUpdates);
                    for (ActiveRollup up : upwardRollups) {
                        if (up.childColumnIsRollupTarget()) {
                            feedChildIntoParent(up, midRow);
                        }
                    }
                }
            }
        }
        if (invariantEvaluator != null) {
            invariantEvaluator.onDeferredParentFlushed(parentId);
        }
    }

    private void feedChildIntoParent(ActiveRollup ar, Map<String, Object> childRow) {
        if (ar.wherePredicate() != null && !ar.wherePredicate().isBlank()) {
            if (!SpelExpressionEvaluator.SHARED.evaluateBoolean(ar.wherePredicate(), childRow, ParentContext.EMPTY)) {
                return;
            }
        }
        List<Object> childFkTuple = extractKeyTuple(childRow, ar.childFk().sourceColumns());
        Map<String, Object> parentPkMap = parentPkIndex.getOrDefault(ar.parentTable(), Map.of()).get(childFkTuple);
        if (parentPkMap == null) return;
        List<Object> pkKey = extractKeyTuple(parentPkMap, ar.parentDef().primaryKeyColumns());
        Accumulator bucket = stats
                .getOrDefault(ar.parentTable(), Map.of())
                .getOrDefault(pkKey, Map.of())
                .get(ar.targetColumn().name());
        if (bucket != null) {
            Object childVal = (ar.childColumn() != null) ? CaseInsensitiveRowView.getCI(childRow, ar.childColumn()) : null;
            Object orderVal = (ar.orderByColumn() != null && !ar.orderByColumn().isBlank())
                    ? CaseInsensitiveRowView.getCI(childRow, ar.orderByColumn()) : null;
            bucket.accept(childVal, orderVal);
        }
    }

    private static List<ActiveRollup> resolveActiveRollups(GenerationPlan plan, ProjectConfig config) {
        List<TablePlan> order = plan.insertOrder();
        Map<String, TablePlan> planByName = new HashMap<>(order.size() * 4);
        for (TablePlan tp : order) {
            TableId id = tp.table().id();
            planByName.putIfAbsent(id.qualifiedName().toUpperCase(Locale.ROOT), tp);
            planByName.putIfAbsent(id.sqlName().toUpperCase(Locale.ROOT), tp);
            planByName.putIfAbsent(id.name().toUpperCase(Locale.ROOT), tp);
        }

        // First collect all (table, targetCol) pairs that are themselves rollup targets for cascade detection
        Set<String> rollupTargets = new HashSet<>();
        for (TablePlan parentPlan : order) {
            TableConfig tc = config.findTableConfig(parentPlan.table().id()).orElse(null);
            if (tc == null) continue;
            for (TableConfig.RollupRuleConfig r : tc.getRollups()) {
                if (r.getTargetColumn() != null) {
                    rollupTargets.add(parentPlan.table().id().canonicalKey() + "::" + r.getTargetColumn().toUpperCase(Locale.ROOT));
                }
            }
        }

        List<ActiveRollup> resolved = new ArrayList<>();
        for (TablePlan parentPlan : order) {
            TableDef parentDef = parentPlan.table();
            TableConfig tc = config.findTableConfig(parentDef.id()).orElse(null);
            if (tc == null || tc.getRollups().isEmpty()) continue;

            for (TableConfig.RollupRuleConfig r : tc.getRollups()) {
                if (r.getTargetColumn() == null || r.getChildTable() == null) continue;
                ColumnDef targetCol = parentDef.findColumn(r.getTargetColumn()).orElse(null);
                if (targetCol == null) continue;

                TablePlan childPlan = planByName.get(r.getChildTable().trim().toUpperCase(Locale.ROOT));
                if (childPlan == null) continue;

                ForeignKeyDef fk = childPlan.table().foreignKeys().stream()
                        .filter(f -> f.targetTable().equals(parentDef.id()))
                        .filter(f -> r.getChildFkColumns().isEmpty()
                                || matchesColumns(f.sourceColumns(), r.getChildFkColumns()))
                        .findFirst()
                        .orElse(null);
                if (fk == null && !r.getChildFkColumns().isEmpty()
                        && r.getChildFkColumns().size() == parentDef.primaryKeyColumns().size()) {
                    List<String> resolvedChildCols = new ArrayList<>();
                    for (String colName : r.getChildFkColumns()) {
                        childPlan.table().findColumn(colName).ifPresent(c -> resolvedChildCols.add(c.name()));
                    }
                    if (resolvedChildCols.size() == parentDef.primaryKeyColumns().size()) {
                        fk = new ForeignKeyDef(
                                "ROLLUP_" + childPlan.table().id().name() + "_TO_" + parentDef.id().name(),
                                childPlan.table().id(),
                                resolvedChildCols,
                                parentDef.id(),
                                parentDef.primaryKeyColumns(),
                                true
                        );
                    }
                }
                if (fk == null) continue;

                boolean cascadesFromChildRollup = r.getChildColumn() != null && rollupTargets.contains(
                        childPlan.table().id().canonicalKey() + "::" + r.getChildColumn().toUpperCase(Locale.ROOT));

                resolved.add(new ActiveRollup(
                        parentDef.id(), parentDef, targetCol, childPlan.table().id(),
                        r.getChildColumn(), r.getFunction().trim().toUpperCase(Locale.ROOT),
                        r.getWhere(), r.getOrderByColumn(), fk, cascadesFromChildRollup
                ));
            }
        }
        return resolved;
    }

    private static Map<String, Object> projectColumns(Map<String, Object> row, List<String> cols) {
        Map<String, Object> projected = new LinkedHashMap<>();
        for (String col : cols) projected.put(col, CaseInsensitiveRowView.getCI(row, col));
        return projected;
    }

    private static List<Object> extractKeyTuple(Map<String, Object> row, List<String> cols) {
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

    private static final class Accumulator {
        long count = 0;
        long seqCounter = 0;
        BigDecimal sum = BigDecimal.ZERO;
        BigDecimal minNum = null;
        BigDecimal maxNum = null;
        Object minObj = null;
        Object maxObj = null;

        Object firstVal = null;
        Object firstOrderKey = null;
        long firstArrival = Long.MAX_VALUE;

        Object lastVal = null;
        Object lastOrderKey = null;
        long lastArrival = -1L;

        void accept(Object rawVal, Object orderKey) {
            count++;
            long arrival = seqCounter++;

            // Track FIRST / LAST ordered by orderKey (or arrival order when orderKey is null)
            if (firstArrival == Long.MAX_VALUE || compareOrder(orderKey, arrival, firstOrderKey, firstArrival) < 0) {
                firstOrderKey = orderKey;
                firstArrival = arrival;
                firstVal = rawVal;
            }
            if (lastArrival == -1L || compareOrder(orderKey, arrival, lastOrderKey, lastArrival) >= 0) {
                lastOrderKey = orderKey;
                lastArrival = arrival;
                lastVal = rawVal;
            }

            if (rawVal == null) return;
            if (minObj == null || compareValues(rawVal, minObj) < 0) minObj = rawVal;
            if (maxObj == null || compareValues(rawVal, maxObj) > 0) maxObj = rawVal;

            BigDecimal num = toBigDecimal(rawVal);
            if (num != null) {
                sum = sum.add(num);
                if (minNum == null || num.compareTo(minNum) < 0) minNum = num;
                if (maxNum == null || num.compareTo(maxNum) > 0) maxNum = num;
            }
        }

        Object compute(String function, ColumnDef targetCol) {
            return switch (function) {
                case "FIRST" -> count == 0 ? null : coerceGeneric(firstVal, targetCol);
                case "LAST" -> count == 0 ? null : coerceGeneric(lastVal, targetCol);
                case "MIN" -> {
                    if (count == 0) yield targetCol.nullable() ? null : coerceNumeric(BigDecimal.ZERO, targetCol);
                    yield minNum != null && isNumericColumn(targetCol)
                            ? coerceNumeric(minNum, targetCol)
                            : coerceGeneric(minObj, targetCol);
                }
                case "MAX" -> {
                    if (count == 0) yield targetCol.nullable() ? null : coerceNumeric(BigDecimal.ZERO, targetCol);
                    yield maxNum != null && isNumericColumn(targetCol)
                            ? coerceNumeric(maxNum, targetCol)
                            : coerceGeneric(maxObj, targetCol);
                }
                case "COUNT" -> coerceNumeric(BigDecimal.valueOf(count), targetCol);
                case "AVG" -> {
                    BigDecimal avg = count > 0
                            ? sum.divide(BigDecimal.valueOf(count),
                                    targetCol.scale() != null ? targetCol.scale() : 2, RoundingMode.HALF_UP)
                            : BigDecimal.ZERO;
                    yield coerceNumeric(avg, targetCol);
                }
                default -> coerceNumeric(sum, targetCol);
            };
        }

        private static boolean isNumericColumn(ColumnDef col) {
            return switch (col.logicalType()) {
                case INTEGER, BIGINT, DECIMAL, DOUBLE -> true;
                default -> false;
            };
        }

        private static Object coerceNumeric(BigDecimal result, ColumnDef targetCol) {
            return switch (targetCol.logicalType()) {
                case INTEGER -> result.setScale(0, RoundingMode.HALF_UP).intValue();
                case BIGINT -> result.setScale(0, RoundingMode.HALF_UP).longValue();
                case DOUBLE -> result.doubleValue();
                case DECIMAL -> result.setScale(targetCol.scale() != null ? targetCol.scale() : 2, RoundingMode.HALF_UP);
                default -> result.toPlainString();
            };
        }

        private static Object coerceGeneric(Object val, ColumnDef targetCol) {
            if (val == null) return null;
            return DistributionSampler.coerceValue(val, targetCol);
        }

        @SuppressWarnings("unchecked")
        private static int compareValues(Object a, Object b) {
            if (a == b) return 0;
            if (a == null) return -1;
            if (b == null) return 1;
            if (a instanceof Comparable<?> ca && a.getClass().isInstance(b)) {
                return ((Comparable<Object>) ca).compareTo(b);
            }
            BigDecimal na = toBigDecimal(a);
            BigDecimal nb = toBigDecimal(b);
            if (na != null && nb != null) return na.compareTo(nb);
            return a.toString().compareTo(b.toString());
        }

        private static int compareOrder(Object keyA, long arrA, Object keyB, long arrB) {
            if (keyA != null && keyB != null) {
                int cmp = compareValues(keyA, keyB);
                if (cmp != 0) return cmp;
            }
            return Long.compare(arrA, arrB);
        }

        private static BigDecimal toBigDecimal(Object val) {
            if (val instanceof BigDecimal bd) return bd;
            if (val instanceof Integer i) return BigDecimal.valueOf(i);
            if (val instanceof Long l) return BigDecimal.valueOf(l);
            if (val instanceof Number n) return BigDecimal.valueOf(n.doubleValue());
            try {
                return new BigDecimal(val.toString().trim());
            } catch (Exception ignored) {
                return null;
            }
        }
    }
}
