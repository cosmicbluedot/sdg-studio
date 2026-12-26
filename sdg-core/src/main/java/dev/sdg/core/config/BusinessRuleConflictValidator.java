package dev.sdg.core.config;

import dev.sdg.core.generator.SpelExpressionEvaluator;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.ForeignKeyDef;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.stats.DistributionFactory;

import java.util.*;

/**
 * Null-group ("Blank Together"), time-series drift, and categorical CPT static conflict validators
 * invoked by {@link RuleConflictAnalyzer}.
 */
final class BusinessRuleConflictValidator {

    private BusinessRuleConflictValidator() {}

    static void analyzeNullGroups(String tableLabel, TableDef table, TableConfig tc, List<ValidationIssue> issues) {
        List<NullGroupConfig> groups = tc.getNullGroups();
        if (groups.isEmpty()) return;

        Set<String> xorColsUpper = new HashSet<>();
        for (ExclusiveGroupConfig eg : tc.getExclusiveGroups()) {
            for (String c : eg.getColumns()) xorColsUpper.add(c.toUpperCase(Locale.ROOT));
        }
        Map<String, Integer> ownerByColUpper = new HashMap<>();

        for (int i = 0; i < groups.size(); i++) {
            NullGroupConfig ng = groups.get(i);
            String label = (ng.getName() != null && !ng.getName().isBlank()) ? ng.getName() : "Blank Together #" + (i + 1);
            List<String> cols = ng.getColumns();
            boolean hasWhen = ng.getWhen() != null && !ng.getWhen().isBlank();
            int minCols = hasWhen ? 1 : 2;
            if (cols.size() < minCols) {
                issues.add(ValidationIssue.error(
                        "NULL_GROUP_TOO_FEW_COLS", tableLabel, null, "NULL_GROUP",
                        "Blank Together rule '" + label + "' on " + tableLabel + " requires at least " + minCols + " nullable column(s)."
                ));
            }
            if (ng.getNullRate() != null && (!Double.isFinite(ng.getNullRate()) || ng.getNullRate() < 0.0 || ng.getNullRate() > 1.0)) {
                issues.add(ValidationIssue.error(
                        "NULL_GROUP_INVALID_RATE", tableLabel, null, "NULL_GROUP",
                        "Blank Together rule '" + label + "' nullRate must be between 0.0 and 1.0."
                ));
            }
            if (ng.getWhen() != null && !ng.getWhen().isBlank()) {
                SpelExpressionEvaluator.SHARED.validateSyntax(ng.getWhen()).ifPresent(err ->
                        issues.add(ValidationIssue.error(
                                "NULL_GROUP_INVALID_WHEN", tableLabel, null, "NULL_GROUP",
                                "Blank Together rule '" + label + "' has invalid condition expression: " + err
                        )));
            }
            for (String rawCol : cols) {
                Optional<ColumnDef> maybeCol = table.findColumn(rawCol);
                if (maybeCol.isEmpty()) {
                    issues.add(ValidationIssue.error(
                            "NULL_GROUP_COL_NOT_FOUND", tableLabel, rawCol, "NULL_GROUP",
                            "Blank Together rule '" + label + "' references missing column " + tableLabel + "." + rawCol + "."
                    ));
                    continue;
                }
                ColumnDef col = maybeCol.get();
                if (!col.nullable()) {
                    issues.add(ValidationIssue.error(
                            "NULL_GROUP_NOT_NULL_COL", tableLabel, col.name(), "NULL_GROUP",
                            "Blank Together rule '" + label + "' includes NOT NULL column " + tableLabel + "." + col.name() + "."
                    ));
                }
                String upper = col.name().toUpperCase(Locale.ROOT);
                Integer prev = ownerByColUpper.putIfAbsent(upper, i);
                if (prev != null && prev != i) {
                    issues.add(ValidationIssue.error(
                            "NULL_GROUP_OVERLAP", tableLabel, col.name(), "NULL_GROUP",
                            "Column " + tableLabel + "." + col.name() + " appears in two Blank Together rules (#"
                                    + (prev + 1) + " and #" + (i + 1) + ")."
                    ));
                }
                if (xorColsUpper.contains(upper)) {
                    issues.add(ValidationIssue.error(
                            "NULL_GROUP_XOR_CONFLICT", tableLabel, col.name(), "NULL_GROUP",
                            "Column " + tableLabel + "." + col.name() + " cannot belong to both a Blank Together rule ('"
                                    + label + "') and an Either / Or (XOR) rule."
                    ));
                }
            }
        }
    }

    static void analyzeTimeSeriesDrifts(
            String tableLabel, SchemaModel schema, ProjectConfig config, TableDef table, TableConfig tc,
            List<ForeignKeyDef> tableFks, Map<String, String> hardRuleOwners, List<ValidationIssue> issues
    ) {
        List<TimeSeriesDriftConfig> drifts = tc.getTimeSeriesDrifts();
        if (drifts.isEmpty()) return;
        ForeignKeyDef drivingFk = RuleConflictAnalyzer.resolveDrivingFk(table, tc, tableFks);
        Map<String, Integer> ownerByColUpper = new HashMap<>();

        for (int i = 0; i < drifts.size(); i++) {
            TimeSeriesDriftConfig ts = drifts.get(i);
            String label = (ts.getName() != null && !ts.getName().isBlank()) ? ts.getName() : "Time-Series Drift #" + (i + 1);
            if (ts.getColumn() == null || ts.getColumn().isBlank()) {
                issues.add(ValidationIssue.error(
                        "TS_DRIFT_MISSING_COL", tableLabel, null, "TIME_SERIES",
                        "Time-Series Drift '" + label + "' on " + tableLabel + " must select a numeric column."
                ));
                continue;
            }
            Optional<ColumnDef> maybeCol = table.findColumn(ts.getColumn());
            if (maybeCol.isEmpty()) {
                issues.add(ValidationIssue.error(
                        "TS_DRIFT_COL_NOT_FOUND", tableLabel, ts.getColumn(), "TIME_SERIES",
                        "Time-Series Drift '" + label + "' references missing column " + tableLabel + "." + ts.getColumn() + "."
                ));
            } else {
                ColumnDef col = maybeCol.get();
                if (!DistributionFactory.isNumericType(col.logicalType())) {
                    issues.add(ValidationIssue.error(
                            "TS_DRIFT_WRONG_TYPE", tableLabel, col.name(), "TIME_SERIES",
                            "Time-Series Drift '" + label + "' target " + tableLabel + "." + col.name()
                                    + " has type " + col.logicalType() + " — only numeric columns are supported."
                    ));
                }
                String upper = col.name().toUpperCase(Locale.ROOT);
                Integer prev = ownerByColUpper.putIfAbsent(upper, i);
                if (prev != null && prev != i) {
                    issues.add(ValidationIssue.error(
                            "TS_DRIFT_DUPLICATE_COL", tableLabel, col.name(), "TIME_SERIES",
                            "Column " + tableLabel + "." + col.name() + " is targeted by multiple Time-Series Drift rules."
                    ));
                }
                String hardOwner = hardRuleOwners.get(upper);
                if (hardOwner != null && !hardOwner.startsWith("Time-Series Drift")) {
                    issues.add(ValidationIssue.warning(
                            "TS_DRIFT_OVERRIDDEN", tableLabel, col.name(), "TIME_SERIES",
                            "Time-Series Drift '" + label + "' on " + tableLabel + "." + col.name() + " overlaps with " + hardOwner + ".",
                            hardOwner + " takes precedence over Time-Series Drift.",
                            null
                    ));
                }
            }
            double phi = ts.getAutocorrelation();
            if (!Double.isFinite(phi) || phi < -0.99 || phi > 1.0) {
                issues.add(ValidationIssue.error(
                        "TS_DRIFT_INVALID_PHI", tableLabel, ts.getColumn(), "TIME_SERIES",
                        "Time-Series Drift '" + label + "' autocorrelation must be in [-0.99, 1.0]."
                ));
            }
            if (ts.getShockStdDev() != null && (!Double.isFinite(ts.getShockStdDev()) || ts.getShockStdDev() <= 0.0)) {
                issues.add(ValidationIssue.error(
                        "TS_DRIFT_INVALID_SHOCK", tableLabel, ts.getColumn(), "TIME_SERIES",
                        "Time-Series Drift '" + label + "' shockStdDev must be > 0."
                ));
            }
            if (ts.getMin() != null && ts.getMax() != null && ts.getMin() > ts.getMax()) {
                issues.add(ValidationIssue.error(
                        "TS_DRIFT_INVALID_BOUNDS", tableLabel, ts.getColumn(), "TIME_SERIES",
                        "Time-Series Drift '" + label + "' min (" + ts.getMin() + ") exceeds max (" + ts.getMax() + ")."
                ));
            }
            if (ts.getInitialExpression() != null && !ts.getInitialExpression().isBlank()) {
                SpelExpressionEvaluator.SHARED.validateSyntax(ts.getInitialExpression()).ifPresent(err ->
                        issues.add(ValidationIssue.error(
                                "TS_DRIFT_INVALID_INIT_EXPR", tableLabel, ts.getColumn(), "TIME_SERIES",
                                "Time-Series Drift '" + label + "' has invalid initialExpression: " + err
                        )));
            }
            if (ts.getPartitionBy() != null && !ts.getPartitionBy().isBlank()) {
                String pb = ts.getPartitionBy().trim();
                boolean isParentRef = pb.toLowerCase(Locale.ROOT).startsWith("parent.") || pb.toLowerCase(Locale.ROOT).startsWith("fk.");
                boolean ok = isParentRef
                        ? RuleConflictAnalyzer.resolveParentColumn(schema, config, table, tableFks, drivingFk, pb).isPresent()
                        : table.findColumn(pb).isPresent();
                if (!ok) {
                    issues.add(ValidationIssue.error(
                            "TS_DRIFT_INVALID_PARTITION", tableLabel, pb, "TIME_SERIES",
                            "Time-Series Drift '" + label + "' partitionBy column '" + pb + "' was not found."
                    ));
                }
            }
        }
    }

    static void analyzeCategoricalDependencies(
            String tableLabel, SchemaModel schema, ProjectConfig config, TableDef table, TableConfig tc,
            List<ForeignKeyDef> tableFks, List<ValidationIssue> issues
    ) {
        List<CategoricalDependencyConfig> deps = tc.getCategoricalDependencies();
        if (deps.isEmpty()) return;
        ForeignKeyDef drivingFk = RuleConflictAnalyzer.resolveDrivingFk(table, tc, tableFks);
        Map<String, Integer> ownerByTargetUpper = new HashMap<>();
        Map<String, Set<String>> localAdj = new HashMap<>(); // givenUpper -> targetUppers

        for (int i = 0; i < deps.size(); i++) {
            CategoricalDependencyConfig cd = deps.get(i);
            String label = (cd.getName() != null && !cd.getName().isBlank()) ? cd.getName() : "Conditional Category #" + (i + 1);
            String target = cd.getTargetColumn();
            String targetUpper = null;
            if (target == null || target.isBlank()) {
                issues.add(ValidationIssue.error(
                        "CAT_DEP_MISSING_TARGET", tableLabel, null, "CATEGORICAL_DEP",
                        "Conditional Category '" + label + "' on " + tableLabel + " must pick a target column."
                ));
            } else if (table.findColumn(target).isEmpty()) {
                issues.add(ValidationIssue.error(
                        "CAT_DEP_TARGET_NOT_FOUND", tableLabel, target, "CATEGORICAL_DEP",
                        "Conditional Category '" + label + "' target column " + tableLabel + "." + target + " does not exist."
                ));
            } else {
                targetUpper = table.findColumn(target).get().name().toUpperCase(Locale.ROOT);
                Integer prev = ownerByTargetUpper.putIfAbsent(targetUpper, i);
                if (prev != null && prev != i) {
                    issues.add(ValidationIssue.error(
                            "CAT_DEP_DUPLICATE_TARGET", tableLabel, target, "CATEGORICAL_DEP",
                            "Column " + tableLabel + "." + target + " is targeted by multiple Conditional Category rules."
                    ));
                }
            }

            List<String> givens = cd.getGivenColumns();
            if (givens.isEmpty()) {
                issues.add(ValidationIssue.error(
                        "CAT_DEP_NO_GIVENS", tableLabel, target, "CATEGORICAL_DEP",
                        "Conditional Category '" + label + "' must specify at least one conditioning ('given') column."
                ));
            } else {
                for (String g : givens) {
                    if (g == null || g.isBlank()) continue;
                    String trimmed = g.trim();
                    String lower = trimmed.toLowerCase(Locale.ROOT);
                    if (lower.startsWith("parent.") || lower.startsWith("fk.")) {
                        if (RuleConflictAnalyzer.resolveParentColumn(schema, config, table, tableFks, drivingFk, trimmed).isEmpty()) {
                            issues.add(ValidationIssue.error(
                                    "CAT_DEP_GIVEN_NOT_FOUND", tableLabel, trimmed, "CATEGORICAL_DEP",
                                    "Conditional Category '" + label + "' conditioning column '" + trimmed + "' could not be resolved."
                            ));
                        }
                    } else {
                        Optional<ColumnDef> maybeG = table.findColumn(trimmed);
                        if (maybeG.isEmpty()) {
                            issues.add(ValidationIssue.error(
                                    "CAT_DEP_GIVEN_NOT_FOUND", tableLabel, trimmed, "CATEGORICAL_DEP",
                                    "Conditional Category '" + label + "' conditioning column " + tableLabel + "." + trimmed + " does not exist."
                            ));
                        } else {
                            String gUpper = maybeG.get().name().toUpperCase(Locale.ROOT);
                            if (gUpper.equals(targetUpper)) {
                                issues.add(ValidationIssue.error(
                                        "CAT_DEP_SELF_REF", tableLabel, target, "CATEGORICAL_DEP",
                                        "Conditional Category '" + label + "' cannot condition " + target + " on itself."
                                ));
                            } else if (targetUpper != null) {
                                localAdj.computeIfAbsent(gUpper, _ -> new HashSet<>()).add(targetUpper);
                            }
                        }
                    }
                }
            }

            Map<String, List<ColumnRuleConfig.WeightedValue>> dists = cd.getDistributions();
            if (dists.isEmpty()) {
                issues.add(ValidationIssue.error(
                        "CAT_DEP_EMPTY_DISTRIBUTIONS", tableLabel, target, "CATEGORICAL_DEP",
                        "Conditional Category '" + label + "' must define at least one outcome row in distributions."
                ));
            } else {
                for (var e : dists.entrySet()) {
                    List<ColumnRuleConfig.WeightedValue> list = e.getValue();
                    int sum = 0;
                    if (list != null) {
                        for (var wv : list) {
                            if (wv != null && wv.getWeight() > 0) sum += wv.getWeight();
                        }
                    }
                    if (sum <= 0) {
                        issues.add(ValidationIssue.error(
                                "CAT_DEP_ZERO_WEIGHT", tableLabel, target, "CATEGORICAL_DEP",
                                "Conditional Category '" + label + "' key '" + e.getKey() + "' has no positive-weight outcomes."
                        ));
                    }
                }
            }
        }

        // Cycle detection across local given -> target dependencies via 3-color DFS
        if (!localAdj.isEmpty()) {
            Map<String, Integer> color = new HashMap<>(); // 1=visiting, 2=done
            for (String node : localAdj.keySet()) {
                if (color.getOrDefault(node, 0) == 0 && hasCycle(node, localAdj, color)) {
                    issues.add(ValidationIssue.error(
                            "CAT_DEP_CYCLE", tableLabel, null, "CATEGORICAL_DEP",
                            "Conditional Category rules on " + tableLabel + " contain a circular dependency involving " + node + "."
                    ));
                    break;
                }
            }
        }
    }

    private static boolean hasCycle(String node, Map<String, Set<String>> adj, Map<String, Integer> color) {
        color.put(node, 1);
        for (String next : adj.getOrDefault(node, Set.of())) {
            int c = color.getOrDefault(next, 0);
            if (c == 1) return true;
            if (c == 0 && hasCycle(next, adj, color)) return true;
        }
        color.put(node, 2);
        return false;
    }
}
