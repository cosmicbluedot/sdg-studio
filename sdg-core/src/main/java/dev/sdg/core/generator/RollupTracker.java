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
 * Tracks cross-table parent aggregate rollups (SUM, COUNT, MIN, MAX, AVG) across generated child rows
 * and emits deferred parent updates after child tables finish streaming.
 */
final class RollupTracker {

    private record ActiveRollup(
            TableId parentTable,
            TableDef parentDef,
            ColumnDef targetColumn,
            TableId childTable,
            String childColumn,
            String function,
            ForeignKeyDef childFk
    ) {}

    private final Map<TableId, List<ActiveRollup>> byChild = new HashMap<>();
    private final Map<TableId, List<ActiveRollup>> byParent = new LinkedHashMap<>();
    private final Map<TableId, Map<List<Object>, Map<String, Object>>> parentPkIndex = new HashMap<>();
    private final Map<TableId, Map<List<Object>, Map<String, Object>>> parentPkValues = new LinkedHashMap<>();
    private final Map<TableId, Map<List<Object>, Map<String, Accumulator>>> stats = new LinkedHashMap<>();

    RollupTracker(GenerationPlan plan, ProjectConfig config, Map<TableId, Set<String>> retainedColumnsByTable) {
        for (ActiveRollup ar : resolveActiveRollups(plan, config)) {
            byChild.computeIfAbsent(ar.childTable(), _ -> new ArrayList<>()).add(ar);
            byParent.computeIfAbsent(ar.parentTable(), _ -> new ArrayList<>()).add(ar);
            retainedColumnsByTable.computeIfAbsent(ar.parentTable(), _ -> new HashSet<>())
                    .addAll(ar.parentDef().primaryKeyColumns());
            retainedColumnsByTable.computeIfAbsent(ar.parentTable(), _ -> new HashSet<>())
                    .addAll(ar.childFk().targetColumns());
        }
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
            for (ActiveRollup ar : childRollups) {
                List<Object> childFkTuple = extractKeyTuple(rowValues, ar.childFk().sourceColumns());
                Map<String, Object> parentPkMap = parentPkIndex.getOrDefault(ar.parentTable(), Map.of()).get(childFkTuple);
                if (parentPkMap == null) continue;
                List<Object> pkKey = extractKeyTuple(parentPkMap, ar.parentDef().primaryKeyColumns());
                Accumulator bucket = stats
                        .getOrDefault(ar.parentTable(), Map.of())
                        .getOrDefault(pkKey, Map.of())
                        .get(ar.targetColumn().name());
                if (bucket != null) {
                    Object childVal = (ar.childColumn() != null) ? lookupCI(rowValues, ar.childColumn()) : null;
                    bucket.accept(childVal);
                }
            }
        }
    }

    void emitDeferredUpdates(RowSink sink, Map<TableId, QualityReport.Accumulator> reportAccumulators) {
        for (Map.Entry<TableId, List<ActiveRollup>> entry : byParent.entrySet()) {
            TableId parentId = entry.getKey();
            List<ActiveRollup> parentRollups = entry.getValue();
            Map<List<Object>, Map<String, Object>> pkMapByKey = parentPkValues.getOrDefault(parentId, Map.of());
            Map<List<Object>, Map<String, Accumulator>> statsByPk = stats.getOrDefault(parentId, Map.of());
            QualityReport.Accumulator acc = reportAccumulators.get(parentId);

            for (Map.Entry<List<Object>, Map<String, Object>> pkEntry : pkMapByKey.entrySet()) {
                Map<String, Accumulator> colBuckets = statsByPk.getOrDefault(pkEntry.getKey(), Map.of());
                Map<String, Object> rollupUpdates = new LinkedHashMap<>();
                for (ActiveRollup ar : parentRollups) {
                    Accumulator bucket = colBuckets.get(ar.targetColumn().name());
                    if (bucket == null) continue;
                    Object aggVal = bucket.compute(ar.function(), ar.targetColumn());
                    if (aggVal != null || ar.targetColumn().nullable()) {
                        rollupUpdates.put(ar.targetColumn().name(), aggVal);
                    }
                }
                if (!rollupUpdates.isEmpty()) {
                    sink.onDeferredUpdate(parentId, pkEntry.getValue(), rollupUpdates);
                    if (acc != null) acc.incrementDeferredUpdates();
                }
            }
        }
    }

    private static List<ActiveRollup> resolveActiveRollups(GenerationPlan plan, ProjectConfig config) {
        Map<TableId, TablePlan> planByTable = new LinkedHashMap<>();
        for (TablePlan tp : plan.insertOrder()) {
            planByTable.put(tp.table().id(), tp);
        }
        List<ActiveRollup> resolved = new ArrayList<>();
        for (TablePlan parentPlan : plan.insertOrder()) {
            TableDef parentDef = parentPlan.table();
            TableConfig tc = config.findTableConfig(parentDef.id()).orElse(null);
            if (tc == null || tc.getRollups().isEmpty()) continue;

            for (TableConfig.RollupRuleConfig r : tc.getRollups()) {
                if (r.getTargetColumn() == null || r.getChildTable() == null) continue;
                ColumnDef targetCol = parentDef.findColumn(r.getTargetColumn()).orElse(null);
                if (targetCol == null) continue;

                TablePlan childPlan = planByTable.values().stream()
                        .filter(tp -> tp.table().id().qualifiedName().equalsIgnoreCase(r.getChildTable())
                                || tp.table().id().sqlName().equalsIgnoreCase(r.getChildTable())
                                || tp.table().id().name().equalsIgnoreCase(r.getChildTable()))
                        .findFirst()
                        .orElse(null);
                if (childPlan == null) continue;

                ForeignKeyDef fk = childPlan.table().foreignKeys().stream()
                        .filter(f -> f.targetTable().equals(parentDef.id()))
                        .filter(f -> r.getChildFkColumns() == null || r.getChildFkColumns().isEmpty()
                                || matchesColumns(f.sourceColumns(), r.getChildFkColumns()))
                        .findFirst()
                        .orElse(null);
                if (fk == null && r.getChildFkColumns() != null && !r.getChildFkColumns().isEmpty()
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

                resolved.add(new ActiveRollup(
                        parentDef.id(), parentDef, targetCol, childPlan.table().id(),
                        r.getChildColumn(), r.getFunction().trim().toUpperCase(Locale.ROOT), fk
                ));
            }
        }
        return resolved;
    }

    private static Map<String, Object> projectColumns(Map<String, Object> row, List<String> cols) {
        Map<String, Object> projected = new LinkedHashMap<>();
        for (String col : cols) projected.put(col, lookupCI(row, col));
        return projected;
    }

    private static List<Object> extractKeyTuple(Map<String, Object> row, List<String> cols) {
        List<Object> tuple = new ArrayList<>(cols.size());
        for (String c : cols) tuple.add(lookupCI(row, c));
        return tuple;
    }

    private static Object lookupCI(Map<String, Object> map, String key) {
        if (map.containsKey(key)) return map.get(key);
        for (Map.Entry<String, Object> e : map.entrySet()) {
            if (e.getKey().equalsIgnoreCase(key)) return e.getValue();
        }
        return null;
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
        BigDecimal sum = BigDecimal.ZERO;
        BigDecimal min = null;
        BigDecimal max = null;

        void accept(Object rawVal) {
            count++;
            if (rawVal == null) return;
            BigDecimal num = toBigDecimal(rawVal);
            if (num == null) return;
            sum = sum.add(num);
            if (min == null || num.compareTo(min) < 0) min = num;
            if (max == null || num.compareTo(max) > 0) max = num;
        }

        Object compute(String function, ColumnDef targetCol) {
            BigDecimal result = switch (function) {
                case "COUNT" -> BigDecimal.valueOf(count);
                case "SUM" -> sum;
                case "MIN" -> min != null ? min : BigDecimal.ZERO;
                case "MAX" -> max != null ? max : BigDecimal.ZERO;
                case "AVG" -> count > 0
                        ? sum.divide(BigDecimal.valueOf(count), targetCol.scale() != null ? targetCol.scale() : 2, RoundingMode.HALF_UP)
                        : BigDecimal.ZERO;
                default -> sum;
            };
            return switch (targetCol.logicalType()) {
                case INTEGER -> result.setScale(0, RoundingMode.HALF_UP).intValue();
                case BIGINT -> result.setScale(0, RoundingMode.HALF_UP).longValue();
                case DOUBLE -> result.doubleValue();
                case DECIMAL -> result.setScale(targetCol.scale() != null ? targetCol.scale() : 2, RoundingMode.HALF_UP);
                default -> result.toPlainString();
            };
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
