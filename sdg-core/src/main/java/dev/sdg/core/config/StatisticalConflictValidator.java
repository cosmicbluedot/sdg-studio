package dev.sdg.core.config;

import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.ForeignKeyDef;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.stats.ConditionalGaussianCopula;
import dev.sdg.core.stats.DistributionFactory;
import dev.sdg.core.stats.MatrixMath;

import java.util.*;

/**
 * Linked-column copula, cardinality distribution, and day-gap curve static conflict validators
 * invoked by {@link RuleConflictAnalyzer}.
 */
final class StatisticalConflictValidator {

    private StatisticalConflictValidator() {}

    static void analyzeLinkedColumns(
            String tableKey,
            String tableLabel,
            SchemaModel schema,
            ProjectConfig config,
            TableDef table,
            TableConfig tc,
            List<ForeignKeyDef> tableFks,
            Map<String, String> hardRuleOwners,
            List<ValidationIssue> issues
    ) {
        List<LinkedColumnsConfig> groups = tc.getLinkedColumns();
        if (groups.isEmpty()) return;

        Map<String, Integer> ownerGroupByColLower = new HashMap<>();
        ForeignKeyDef drivingFk = RuleConflictAnalyzer.resolveDrivingFk(table, tc, tableFks);

        for (int gi = 0; gi < groups.size(); gi++) {
            LinkedColumnsConfig g = groups.get(gi);
            String label = (g.getName() != null && !g.getName().isBlank()) ? g.getName() : "Linked Columns #" + (gi + 1);
            List<String> localCols = g.getColumns();
            List<String> parentCols = g.effectiveParentColumns();

            if (localCols.isEmpty()) {
                issues.add(ValidationIssue.error(
                        "LINKED_COLS_EMPTY", tableLabel, null, "LINKED_COLUMNS",
                        "Linked Columns rule '" + label + "' on " + tableLabel + " must include at least 1 local column."
                ));
                continue;
            }
            if (localCols.size() + parentCols.size() < 2
                    && (g.getWithinParentConsistency() == null || g.getWithinParentConsistency() <= 0.0)) {
                issues.add(ValidationIssue.error(
                        "LINKED_COLS_TOO_FEW", tableLabel, null, "LINKED_COLUMNS",
                        "Linked Columns rule '" + label + "' on " + tableLabel
                                + " needs at least 2 columns (or a parent column, or a sibling consistency > 0)."
                ));
            }
            if (g.getTailDegreesOfFreedom() != null) {
                double df = g.getTailDegreesOfFreedom();
                if (!Double.isFinite(df) || df <= 2.0) {
                    issues.add(ValidationIssue.error(
                            "LINKED_INVALID_TAIL_DF", tableLabel, null, "LINKED_COLUMNS",
                            "Linked Columns '" + label + "' tailDegreesOfFreedom must be > 2.0 (e.g. 3 for heavy crash tails, 6 for moderate)."
                    ));
                }
            }
            if (g.getWithinParentConsistency() != null) {
                double rho = g.getWithinParentConsistency();
                if (!Double.isFinite(rho) || rho < 0.0 || rho > 0.99) {
                    issues.add(ValidationIssue.error(
                            "INVALID_SIBLING_CONSISTENCY", tableLabel, null, "LINKED_COLUMNS",
                            "Linked Columns '" + label + "' withinParentConsistency must be in [0.0, 0.99]."
                    ));
                }
            }

            Set<String> validVarsLower = new LinkedHashSet<>();
            List<String> orderedVars = new ArrayList<>();
            for (String colName : localCols) {
                Optional<ColumnDef> maybeCol = table.findColumn(colName);
                if (maybeCol.isEmpty()) {
                    issues.add(ValidationIssue.error(
                            "LINKED_COL_NOT_FOUND", tableLabel, colName, "LINKED_COLUMNS",
                            "Linked Columns '" + label + "' references missing column " + tableLabel + "." + colName + "."
                    ));
                    continue;
                }
                ColumnDef col = maybeCol.get();
                if (!DistributionFactory.isCopulaEligible(col.logicalType())) {
                    issues.add(ValidationIssue.error(
                            "LINKED_COL_WRONG_TYPE", tableLabel, col.name(), "LINKED_COLUMNS",
                            "Linked Columns '" + label + "' column " + tableLabel + "." + col.name()
                                    + " has type " + col.logicalType() + " — only numeric and date/timestamp columns can be correlated."
                    ));
                }
                String lower = col.name().toLowerCase(Locale.ROOT);
                Integer prevGroup = ownerGroupByColLower.putIfAbsent(lower, gi);
                if (prevGroup != null && prevGroup != gi) {
                    issues.add(ValidationIssue.error(
                            "LINKED_COL_DUPLICATE_GROUP", tableLabel, col.name(), "LINKED_COLUMNS",
                            "Column " + tableLabel + "." + col.name() + " is controlled by two separate Linked Columns rules (#"
                                    + (prevGroup + 1) + " and #" + (gi + 1) + ").",
                            new ValidationIssue.QuickFix(
                                    "MERGE_LINKED_COLUMNS",
                                    "Merge into one group",
                                    "Combines the two overlapping Linked Columns rules into a single joint correlation group.",
                                    Map.of("tableKey", tableKey, "primaryIndex", prevGroup, "secondaryIndex", gi)
                            )
                    ));
                }
                String hardOwner = hardRuleOwners.get(col.name().toUpperCase(Locale.ROOT));
                if (hardOwner != null) {
                    issues.add(ValidationIssue.warning(
                            "LINKED_COL_OVERRIDDEN_BY_HARD_RULE", tableLabel, col.name(), "LINKED_COLUMNS",
                            "Linked column " + tableLabel + "." + col.name() + " in '" + label + "' overlaps with " + hardOwner + ".",
                            hardOwner + " takes precedence over the Linked Columns correlation for " + col.name() + ".",
                            null
                    ));
                }
                if (validVarsLower.add(lower)) orderedVars.add(col.name());
            }

            // Validate parent conditioning columns
            for (String pRef : parentCols) {
                Optional<ColumnDef> resolved = RuleConflictAnalyzer.resolveParentColumn(
                        schema, config, table, tableFks, drivingFk, pRef);
                if (resolved.isEmpty()) {
                    issues.add(ValidationIssue.error(
                            "LINKED_PARENT_COL_NOT_FOUND", tableLabel, pRef, "LINKED_COLUMNS",
                            "Linked Columns '" + label + "' references parent column '" + pRef
                                    + "', which could not be resolved through an active FK (or its parent table is SKIPped)."
                    ));
                } else if (!DistributionFactory.isCopulaEligible(resolved.get().logicalType())) {
                    issues.add(ValidationIssue.error(
                            "LINKED_PARENT_COL_WRONG_TYPE", tableLabel, pRef, "LINKED_COLUMNS",
                            "Linked Columns '" + label + "' parent column '" + pRef + "' has type "
                                    + resolved.get().logicalType() + " — only numeric and date/timestamp columns can be correlated."
                    ));
                }
                String lower = pRef.trim().toLowerCase(Locale.ROOT);
                if (validVarsLower.add(lower)) orderedVars.add(pRef.trim());
            }

            // Validate correlation pairs
            Set<String> seenPairs = new HashSet<>();
            boolean hasPairError = false;
            for (LinkedColumnsConfig.CorrelationPair pair : g.getCorrelations()) {
                if (pair == null) continue;
                String a = pair.getColumnA() == null ? "" : pair.getColumnA().trim();
                String b = pair.getColumnB() == null ? "" : pair.getColumnB().trim();
                String al = a.toLowerCase(Locale.ROOT);
                String bl = b.toLowerCase(Locale.ROOT);
                if (al.isEmpty() || bl.isEmpty() || al.equals(bl)) {
                    issues.add(ValidationIssue.error(
                            "LINKED_SELF_OR_BLANK_PAIR", tableLabel, a, "LINKED_COLUMNS",
                            "Linked Columns '" + label + "' contains a blank or self-correlation pair (" + a + " ↔ " + b + ")."
                    ));
                    hasPairError = true;
                    continue;
                }
                if (!validVarsLower.contains(al) || !validVarsLower.contains(bl)) {
                    issues.add(ValidationIssue.error(
                            "LINKED_PAIR_UNKNOWN_VAR", tableLabel, a, "LINKED_COLUMNS",
                            "Linked Columns '" + label + "' pair (" + a + " ↔ " + b
                                    + ") references a column not listed in this rule's columns or parentColumns."
                    ));
                    hasPairError = true;
                    continue;
                }
                if (!Double.isFinite(pair.getR()) || pair.getR() < -1.0 || pair.getR() > 1.0) {
                    issues.add(ValidationIssue.error(
                            "LINKED_INVALID_R", tableLabel, a, "LINKED_COLUMNS",
                            "Linked Columns '" + label + "' correlation (" + a + " ↔ " + b
                                    + ") must be between -1.0 and +1.0 (got " + pair.getR() + ")."
                    ));
                    hasPairError = true;
                    continue;
                }
                String edgeKey = al.compareTo(bl) <= 0 ? al + "::" + bl : bl + "::" + al;
                if (!seenPairs.add(edgeKey)) {
                    issues.add(ValidationIssue.warning(
                            "LINKED_DUPLICATE_PAIR", tableLabel, a, "LINKED_COLUMNS",
                            "Linked Columns '" + label + "' defines the pair (" + a + " ↔ " + b + ") more than once.",
                            "The last correlation value listed for this pair is used.",
                            null
                    ));
                }
            }

            // Validate orderConstraints (truncated-copula lower <= upper inequalities)
            List<LinkedColumnsConfig.OrderConstraint> orderConstraints = g.getOrderConstraints();
            if (!orderConstraints.isEmpty()) {
                Set<String> localVarsLower = new HashSet<>();
                for (String c : localCols) {
                    if (c != null && !c.isBlank()) localVarsLower.add(c.trim().toLowerCase(Locale.ROOT));
                }
                Map<String, List<String>> adj = new HashMap<>();
                Map<String, Integer> indeg = new HashMap<>();
                boolean orderStructError = false;
                for (LinkedColumnsConfig.OrderConstraint oc : orderConstraints) {
                    if (oc == null) continue;
                    String lo = oc.getLowerColumn() == null ? "" : oc.getLowerColumn().trim();
                    String hi = oc.getUpperColumn() == null ? "" : oc.getUpperColumn().trim();
                    String loL = lo.toLowerCase(Locale.ROOT);
                    String hiL = hi.toLowerCase(Locale.ROOT);
                    if (loL.isEmpty() || hiL.isEmpty() || loL.equals(hiL)
                            || !localVarsLower.contains(loL) || !localVarsLower.contains(hiL)) {
                        issues.add(ValidationIssue.error(
                                "LINKED_ORDER_INVALID_COL", tableLabel, lo, "LINKED_COLUMNS",
                                "Linked Columns '" + label + "' orderConstraint (" + lo + " <= " + hi
                                        + ") must reference two distinct local columns in this group."
                        ));
                        orderStructError = true;
                        continue;
                    }
                    adj.computeIfAbsent(loL, _ -> new ArrayList<>()).add(hiL);
                    indeg.putIfAbsent(loL, 0);
                    indeg.merge(hiL, 1, Integer::sum);
                }
                if (!orderStructError && !indeg.isEmpty()) {
                    Deque<String> q = new ArrayDeque<>();
                    for (Map.Entry<String, Integer> e : indeg.entrySet()) {
                        if (e.getValue() == 0) q.add(e.getKey());
                    }
                    int visited = 0;
                    while (!q.isEmpty()) {
                        String u = q.poll();
                        visited++;
                        for (String v : adj.getOrDefault(u, List.of())) {
                            int next = indeg.get(v) - 1;
                            indeg.put(v, next);
                            if (next == 0) q.add(v);
                        }
                    }
                    if (visited < indeg.size()) {
                        issues.add(ValidationIssue.error(
                                "LINKED_ORDER_CYCLE", tableLabel, null, "LINKED_COLUMNS",
                                "Linked Columns '" + label + "' orderConstraints contain a contradictory cycle."
                        ));
                    }
                }
            }

            // PSD check on correlation matrix
            if (!hasPairError && orderedVars.size() >= 3 && !g.getCorrelations().isEmpty()) {
                double[][] raw = ConditionalGaussianCopula.buildRawMatrix(orderedVars, g.getCorrelations());
                MatrixMath.RepairResult repair = MatrixMath.nearestCorrelationMatrix(raw);
                if (repair.wasModified()) {
                    String previewChanges = formatMatrixChanges(orderedVars, raw, repair.repaired());
                    ValidationIssue.QuickFix fix = new ValidationIssue.QuickFix(
                            "REPAIR_CORRELATION_MATRIX",
                            "Adjust to nearest valid matrix",
                            "Projects conflicting correlations onto the nearest valid mathematical matrix (" + previewChanges + ").",
                            Map.of("tableKey", tableKey, "groupIndex", gi, "maxDelta", round3(repair.maxDelta()))
                    );
                    if (Boolean.TRUE.equals(g.getAutoRepairMatrix())) {
                        issues.add(ValidationIssue.warning(
                                "LINKED_MATRIX_AUTO_REPAIRED", tableLabel, null, "LINKED_COLUMNS",
                                "Linked Columns '" + label + "' has mathematically conflicting correlations (" + previewChanges + ").",
                                "autoRepairMatrix is enabled — SDG will use the nearest valid matrix at generation time (max change ±"
                                        + round3(repair.maxDelta()) + ").",
                                fix
                        ));
                    } else {
                        issues.add(ValidationIssue.error(
                                "LINKED_MATRIX_NOT_PSD", tableLabel, null, "LINKED_COLUMNS",
                                "Linked Columns '" + label + "' has mathematically conflicting correlations (e.g. " + previewChanges
                                        + "). Click 'Adjust to nearest valid matrix' or relax one slider.",
                                fix
                        ));
                    }
                }
            }
        }
    }

    static void analyzeCardinalityAndDayGaps(String tableLabel, TableConfig tc, List<ValidationIssue> issues) {
        validateCountDistribution(tableLabel, tableLabel,
                tc.getCardinalityDistribution(), tc.getCardinalityMean(), tc.getCardinalityDispersion(), issues);
        List<ParentCardinalityRuleConfig> pcrRules = tc.getParentCardinalityRules();
        for (int i = 0; i < pcrRules.size(); i++) {
            ParentCardinalityRuleConfig r = pcrRules.get(i);
            if (r == null) continue;
            String lbl = "Conditional Child Count '" + (r.getName() != null && !r.getName().isBlank() ? r.getName() : "#" + (i + 1)) + "' on " + tableLabel;
            validateCountDistribution(tableLabel, lbl,
                    r.getCardinalityDistribution(), r.getCardinalityMean(), r.getCardinalityDispersion(), issues);
        }
        if (tc.getLifecycleChain() != null) {
            List<LifecycleChainConfig.LifecycleStepConfig> steps = tc.getLifecycleChain().getSteps();
            for (int i = 0; i < steps.size(); i++) {
                var st = steps.get(i);
                if (st.getDayGapDistribution() != null && !st.getDayGapDistribution().isBlank()) {
                    String lbl = "Lifecycle step '" + (st.getName() != null ? st.getName() : "#" + (i + 1)) + "'";
                    validateDayGapCurve(tableLabel, tc.getLifecycleChain().getDateColumn(), lbl,
                            Math.max(0, st.getDayGapMin()), Math.max(Math.max(0, st.getDayGapMin()), st.getDayGapMax()),
                            st.getDayGapDistribution(), st.getDayGapMedian(), st.getDayGapP90(), issues);
                }
            }
        }
        if (tc.getStateMachine() != null) {
            List<StateMachineConfig.StateConfig> states = tc.getStateMachine().getStates();
            for (int i = 0; i < states.size(); i++) {
                var st = states.get(i);
                if (st.getDayGapDistribution() != null && !st.getDayGapDistribution().isBlank()) {
                    String lbl = "State '" + (st.getName() != null ? st.getName() : "#" + (i + 1)) + "'";
                    validateDayGapCurve(tableLabel, tc.getStateMachine().getDateColumn(), lbl,
                            st.getDayGapMin(), Math.max(st.getDayGapMin(), st.getDayGapMax()),
                            st.getDayGapDistribution(), st.getDayGapMedian(), st.getDayGapP90(), issues);
                }
            }
        }
    }

    static void validateDayGapCurve(
            String tableLabel, String colName, String label, int minDays, int maxDays,
            String rawDist, Double median, Double p90, List<ValidationIssue> issues
    ) {
        String d = DistributionFactory.normalizeName(rawDist);
        if (!"UNIFORM".equals(d) && !"EXPONENTIAL".equals(d) && !"LOG_NORMAL".equals(d) && !"NORMAL".equals(d)) {
            issues.add(ValidationIssue.error(
                    "INVALID_DAY_GAP_DISTRIBUTION", tableLabel, colName, "SEASONAL_CURVE",
                    label + " on " + tableLabel + " has unsupported day-gap curve '" + rawDist
                            + "' (use UNIFORM, EXPONENTIAL, LOG_NORMAL, or NORMAL)."
            ));
        }
        if (median != null && (!Double.isFinite(median) || median < minDays || median > maxDays)) {
            issues.add(ValidationIssue.error(
                    "INVALID_DAY_GAP_MEDIAN", tableLabel, colName, "SEASONAL_CURVE",
                    label + " on " + tableLabel + " has day-gap median (" + median
                            + ") outside [" + minDays + ", " + maxDays + "]."
            ));
        }
        if (p90 != null && (!Double.isFinite(p90) || p90 < minDays || p90 > maxDays)) {
            issues.add(ValidationIssue.error(
                    "INVALID_DAY_GAP_P90", tableLabel, colName, "SEASONAL_CURVE",
                    label + " on " + tableLabel + " has day-gap P90 (" + p90
                            + ") outside [" + minDays + ", " + maxDays + "]."
            ));
        }
        if (median != null && p90 != null && p90 < median) {
            issues.add(ValidationIssue.error(
                    "INVALID_DAY_GAP_ORDER", tableLabel, colName, "SEASONAL_CURVE",
                    label + " on " + tableLabel + " has day-gap P90 (" + p90 + ") below median (" + median + ")."
            ));
        }
    }

    private static void validateCountDistribution(
            String tableLabel, String subject, String rawDist, Double mean, Double dispersion, List<ValidationIssue> issues
    ) {
        if (rawDist == null || rawDist.isBlank()) return;
        String cd = DistributionFactory.normalizeName(rawDist);
        if (!"UNIFORM".equals(cd) && !"POISSON".equals(cd) && !"NEGATIVE_BINOMIAL".equals(cd)) {
            issues.add(ValidationIssue.error(
                    "INVALID_CARDINALITY_DISTRIBUTION", tableLabel, null, "CARDINALITY",
                    "cardinalityDistribution for " + subject + " must be UNIFORM, POISSON, or NEGATIVE_BINOMIAL (got '"
                            + rawDist + "')."
            ));
        }
        if (mean != null && (!Double.isFinite(mean) || mean <= 0.0)) {
            issues.add(ValidationIssue.error(
                    "INVALID_CARDINALITY_MEAN", tableLabel, null, "CARDINALITY",
                    "cardinalityMean for " + subject + " must be > 0."
            ));
        }
        if (dispersion != null && (!Double.isFinite(dispersion) || dispersion <= 0.05)) {
            issues.add(ValidationIssue.error(
                    "INVALID_CARDINALITY_DISPERSION", tableLabel, null, "CARDINALITY",
                    "cardinalityDispersion for " + subject + " must be > 0.05."
            ));
        }
    }

    private static String formatMatrixChanges(List<String> vars, double[][] before, double[][] after) {
        List<String> parts = new ArrayList<>();
        for (int i = 0; i < vars.size() && parts.size() < 4; i++) {
            for (int j = i + 1; j < vars.size() && parts.size() < 4; j++) {
                if (Math.abs(after[i][j] - before[i][j]) >= 0.01) {
                    parts.add(String.format(Locale.ROOT, "%s↔%s: %.2f → %.2f",
                            vars.get(i), vars.get(j), before[i][j], after[i][j]));
                }
            }
        }
        return parts.isEmpty() ? "minor rounding adjustment" : String.join(", ", parts);
    }

    private static double round3(double v) {
        return Math.round(v * 1000.0) / 1000.0;
    }
}
