package dev.sdg.core.generator;

import dev.sdg.core.config.*;
import dev.sdg.core.planner.TablePlan;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.ForeignKeyDef;
import dev.sdg.core.schema.LogicalType;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.schema.TableId;
import dev.sdg.core.stats.DistributionFactory;
import dev.sdg.core.stats.StatisticalFidelityMonitor;
import dev.sdg.core.stats.UnivariateDistribution;

import java.math.BigDecimal;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.*;
import java.util.random.RandomGenerator;

/**
 * Unified, constructive {@code O(N)} row-assignment planner unifying:
 * <ul>
 *   <li>Ordered {@link LifecycleChainConfig} event chains &amp; per-parent sibling slot composition</li>
 *   <li>Conditional {@link ParentCardinalityRuleConfig} child counts &amp; subtype table routing</li>
 *   <li>Legacy uniform / Zipf {@code minPerParent..maxPerParent} cardinality</li>
 *   <li>Exact {@link SiblingSplitConfig} allocations ({@code PARTITION} &amp; {@code BALANCED_PAIRS})</li>
 * </ul>
 */
final class RowAssignmentPlanner {

    record RowAssignment(
            ForeignKeyDef drivingFk,
            Map<String, Object> drivingParentRow,
            Map<String, Object> prePopulatedValues,
            Map<String, ColumnRuleConfig> ruleOverrides,
            Map<String, Object> stepMetadata
    ) {
        static final RowAssignment UNASSIGNED = new RowAssignment(null, null, Map.of(), Map.of(), Map.of());
    }

    private RowAssignmentPlanner() {}

    static List<RowAssignment> plan(
            TablePlan tp,
            TableConfig tc,
            Map<TableId, List<Map<String, Object>>> parentPools,
            LocalDateTime runReferenceTime,
            RandomGenerator rng
    ) {
        return plan(tp, tc, parentPools, runReferenceTime, rng, null);
    }

    static List<RowAssignment> plan(
            TablePlan tp,
            TableConfig tc,
            Map<TableId, List<Map<String, Object>>> parentPools,
            LocalDateTime runReferenceTime,
            RandomGenerator rng,
            StatisticalFidelityMonitor monitor
    ) {
        TableDef table = tp.table();
        List<SiblingSplitConfig> splits = tc.getSiblingSplits();
        List<RowAssignment> result;

        // 1. Ordered Lifecycle / Event Chain & Per-Parent Slots
        if (tc.getLifecycleChain() != null && !tc.getLifecycleChain().getSteps().isEmpty()) {
            result = planLifecycleChain(tp, tc, tc.getLifecycleChain(), splits, parentPools, runReferenceTime, rng, monitor);
        } else if (tc.getStateMachine() != null && !tc.getStateMachine().getStates().isEmpty()) {
            // 1b. Branching State Machine (Weighted Markov Lifecycle)
            result = StateMachinePlanner.plan(tp, tc, tc.getStateMachine(), splits, parentPools, runReferenceTime, rng, monitor);
        } else if (!tc.getParentCardinalityRules().isEmpty()) {
            // 2. Conditional Parent Cardinality Rules
            result = planConditionalCardinality(tp, tc, splits, parentPools, rng, monitor);
        } else if (tc.getMinPerParent() != null && tc.getMaxPerParent() != null) {
            // 3. Standard minPerParent..maxPerParent Cardinality
            result = planUniformOrZipfCardinality(tp, tc, splits, parentPools, rng, monitor);
        } else {
            // 4. Independent row count (with optional siblingSplit grouping over driving FK)
            int targetRows = Math.max(0, tp.targetRows());
            if (!splits.isEmpty() && !tp.activeForeignKeys().isEmpty()) {
                result = planStandaloneWithSiblingSplits(tp, tc, splits, targetRows, parentPools, rng);
            } else {
                result = Collections.nCopies(targetRows, RowAssignment.UNASSIGNED);
            }
        }

        if (monitor != null && !splits.isEmpty() && !result.isEmpty()) {
            recordSiblingSplitSummary(table.id().qualifiedName(), splits, result, monitor);
        }
        return result;
    }

    private static void recordSiblingSplitSummary(
            String tableName,
            List<SiblingSplitConfig> splits,
            List<RowAssignment> assignments,
            StatisticalFidelityMonitor monitor
    ) {
        IdentityHashMap<Map<String, Object>, Integer> countsByParent = new IdentityHashMap<>();
        for (RowAssignment ra : assignments) {
            if (ra.drivingParentRow() != null) {
                countsByParent.merge(ra.drivingParentRow(), 1, Integer::sum);
            }
        }
        if (countsByParent.isEmpty()) return;
        long groups = countsByParent.size();
        long totalRows = 0;
        for (int c : countsByParent.values()) totalRows += c;
        double avg = (double) totalRows / groups;
        for (int i = 0; i < splits.size(); i++) {
            SiblingSplitConfig s = splits.get(i);
            String label = (s.getName() != null && !s.getName().isBlank()) ? s.getName() : "Exact Total #" + (i + 1);
            String target = "BALANCED_PAIRS".equalsIgnoreCase(s.getMode())
                    ? "Debits = Credits (" + s.getColumn() + ")"
                    : "SUM(" + s.getColumn() + ") = "
                            + (s.getTargetTotalExpression() != null && !s.getTargetTotalExpression().isBlank()
                            ? s.getTargetTotalExpression()
                            : (s.getTargetTotal() != null ? s.getTargetTotal() : "target"));
            String obs = String.format(Locale.ROOT, "%d groups · avg %.1f rows/group", groups, avg);
            monitor.addRuleFidelity(new StatisticalFidelityMonitor.RuleFidelity(
                    tableName, "SIBLING_SPLIT", label, target, obs, groups, null, "INFO"));
        }
    }

    private static String formatCountCurveTarget(int min, int max, String dist, UnivariateDistribution built) {
        if (built instanceof dev.sdg.core.stats.PoissonDistribution pd) {
            return String.format(Locale.ROOT, "Poisson μ=%.2f [%d..%d]", pd.lambda(), min, max);
        }
        if (built instanceof dev.sdg.core.stats.NegativeBinomialDistribution nb) {
            return String.format(Locale.ROOT, "Neg.Bin. μ=%.2f, r=%.2f [%d..%d]", nb.meanParam(), nb.dispersion(), min, max);
        }
        return String.format(Locale.ROOT, "%s [%d..%d]", DistributionFactory.normalizeName(dist), min, max);
    }

    private static List<RowAssignment> planLifecycleChain(
            TablePlan tp,
            TableConfig tc,
            LifecycleChainConfig lc,
            List<SiblingSplitConfig> splits,
            Map<TableId, List<Map<String, Object>>> parentPools,
            LocalDateTime runReferenceTime,
            RandomGenerator rng,
            StatisticalFidelityMonitor monitor
    ) {
        TableDef table = tp.table();
        ForeignKeyDef driverFk = ParentProjectionAnalyzer.resolveDrivingFk(tp, lc.getParentTable(), tc.getParentTable());
        if (driverFk == null) {
            return Collections.nCopies(Math.max(0, tp.targetRows()), RowAssignment.UNASSIGNED);
        }

        List<Map<String, Object>> eligibleParents = filterParentPool(
                driverFk, tc, parentPools.getOrDefault(driverFk.targetTable(), List.of()));
        if (eligibleParents.isEmpty()) {
            return List.of();
        }

        ColumnDef seqCol = (lc.getSequenceColumn() != null && !lc.getSequenceColumn().isBlank())
                ? table.findColumn(lc.getSequenceColumn()).orElse(null) : null;
        ColumnDef dateCol = (lc.getDateColumn() != null && !lc.getDateColumn().isBlank())
                ? table.findColumn(lc.getDateColumn()).orElse(null) : null;
        boolean bizDays = Boolean.TRUE.equals(lc.getBusinessDaysOnly());
        String tableName = table.id().qualifiedName();
        int stepCount = lc.getSteps().size();
        long[] stepTotals = new long[stepCount];
        StatisticalFidelityMonitor.DayLagHandle[] lagHandles = new StatisticalFidelityMonitor.DayLagHandle[stepCount];
        if (monitor != null) {
            for (int i = 0; i < stepCount; i++) {
                var st = lc.getSteps().get(i);
                int gMin = Math.max(0, st.getDayGapMin());
                int gMax = Math.max(gMin, st.getDayGapMax());
                String d = DistributionFactory.normalizeName(st.getDayGapDistribution());
                if (gMin < gMax && !"UNIFORM".equals(d)) {
                    String sLbl = (st.getName() != null && !st.getName().isBlank()) ? st.getName() : "Step " + (i + 1);
                    lagHandles[i] = monitor.registerDayLag(
                            tableName, "Lifecycle: " + sLbl, gMin, gMax, d, st.getDayGapMedian(), st.getDayGapP90());
                }
            }
        }

        List<RowAssignment> all = new ArrayList<>();
        for (Map<String, Object> parentRow : eligibleParents) {
            ParentContext parentCtx = ParentContext.ofDrivingParent(parentRow);
            LocalDate cursorDate = resolveAnchorDate(lc.getAnchorDateExpression(), parentCtx, runReferenceTime.toLocalDate());

            List<MutableRowAssignment> parentGroup = new ArrayList<>();
            int seq = 0;
            String lastStepName = null;

            for (int stepIdx = 0; stepIdx < lc.getSteps().size(); stepIdx++) {
                LifecycleChainConfig.LifecycleStepConfig step = lc.getSteps().get(stepIdx);
                Map<String, Object> guardMeta = Map.of(
                        "stepIndex", stepIdx,
                        "emittedCount", seq,
                        "lastStepName", lastStepName == null ? "" : lastStepName
                );
                ParentContext stepGuardCtx = ParentContext.builder()
                        .drivingParent(parentRow)
                        .stepMetadata(guardMeta)
                        .build();

                if (step.getWhen() != null && !step.getWhen().isBlank()
                        && !SpelExpressionEvaluator.SHARED.evaluateBoolean(step.getWhen(), Map.of(), stepGuardCtx)) {
                    continue;
                }

                int count = sampleStepCount(step, rng);
                for (int c = 0; c < count; c++) {
                    seq++;
                    int gapMin = Math.max(0, step.getDayGapMin());
                    int gapMax = Math.max(gapMin, step.getDayGapMax());
                    int gap = (gapMin == gapMax) ? gapMin : DistributionFactory.sampleDayGap(
                            gapMin, gapMax, step.getDayGapDistribution(), step.getDayGapMedian(), step.getDayGapP90(), rng);
                    if (lagHandles[stepIdx] != null) lagHandles[stepIdx].record(gap);
                    stepTotals[stepIdx]++;
                    if (seq > 1 || gap > 0) {
                        cursorDate = cursorDate.plusDays(gap);
                    }
                    if (bizDays) {
                        cursorDate = snapForwardToBusinessDay(cursorDate);
                    }

                    Map<String, Object> preVals = new LinkedHashMap<>();
                    if (seqCol != null) {
                        preVals.put(seqCol.name(), coerceSequence(seq, seqCol));
                    }
                    if (dateCol != null) {
                        preVals.put(dateCol.name(), coerceDateOrTimestamp(cursorDate, dateCol, rng));
                    }

                    Map<String, Object> stepMeta = new LinkedHashMap<>();
                    stepMeta.put("name", step.getName() != null ? step.getName() : "step-" + (stepIdx + 1));
                    stepMeta.put("stepIndex", stepIdx);
                    stepMeta.put("sequence", seq);
                    stepMeta.put("anchorDate", cursorDate);

                    parentGroup.add(new MutableRowAssignment(
                            driverFk, parentRow, preVals, step.getColumnOverrides(), stepMeta));
                    lastStepName = step.getName();
                }
            }

            applySiblingSplitsToGroup(table, parentRow, parentGroup, splits, tc, rng);
            for (MutableRowAssignment m : parentGroup) {
                all.add(m.toImmutable());
            }
        }
        if (monitor != null) {
            int parents = eligibleParents.size();
            double avg = (double) all.size() / parents;
            StringBuilder breakdown = new StringBuilder();
            for (int i = 0; i < Math.min(3, stepCount); i++) {
                if (i > 0) breakdown.append(", ");
                String sLbl = lc.getSteps().get(i).getName();
                breakdown.append(sLbl != null && !sLbl.isBlank() ? sLbl : "step " + (i + 1)).append(": ").append(stepTotals[i]);
            }
            if (stepCount > 3) breakdown.append(", …");
            String obs = String.format(Locale.ROOT, "%d parents · avg %.1f events (%s)", parents, avg, breakdown);
            monitor.addRuleFidelity(new StatisticalFidelityMonitor.RuleFidelity(
                    tableName, "LIFECYCLE", "Step-by-Step History", stepCount + " ordered steps", obs, parents, null, "INFO"));
        }
        return all;
    }

    private static List<RowAssignment> planConditionalCardinality(
            TablePlan tp,
            TableConfig tc,
            List<SiblingSplitConfig> splits,
            Map<TableId, List<Map<String, Object>>> parentPools,
            RandomGenerator rng,
            StatisticalFidelityMonitor monitor
    ) {
        TableDef table = tp.table();
        ForeignKeyDef driverFk = ParentProjectionAnalyzer.resolveDrivingFk(tp, tc);
        if (driverFk == null) {
            return Collections.nCopies(Math.max(0, tp.targetRows()), RowAssignment.UNASSIGNED);
        }

        List<Map<String, Object>> eligibleParents = filterParentPool(
                driverFk, tc, parentPools.getOrDefault(driverFk.targetTable(), List.of()));
        if (eligibleParents.isEmpty()) {
            return List.of();
        }

        String tableName = table.id().qualifiedName();
        List<ParentCardinalityRuleConfig> rules = tc.getParentCardinalityRules();
        int rc = rules.size();
        UnivariateDistribution[] ruleDists = new UnivariateDistribution[rc];
        StatisticalFidelityMonitor.CountCurveHandle[] curveHandles = new StatisticalFidelityMonitor.CountCurveHandle[rc];
        long[] matchedCounts = new long[rc];
        long[] rowSums = new long[rc];
        int[] obsMin = new int[rc];
        int[] obsMax = new int[rc];
        Arrays.fill(obsMin, Integer.MAX_VALUE);
        Arrays.fill(obsMax, Integer.MIN_VALUE);

        for (int i = 0; i < rc; i++) {
            ParentCardinalityRuleConfig r = rules.get(i);
            int lo = Math.max(0, r.getMinPerParent());
            int hi = Math.max(lo, r.getMaxPerParent());
            UnivariateDistribution d = DistributionFactory.buildCountDistribution(
                    lo, hi, r.getCardinalityDistribution(), r.getCardinalityMean(), r.getCardinalityDispersion());
            ruleDists[i] = d;
            if (d != null && monitor != null) {
                String lbl = (r.getName() != null && !r.getName().isBlank()) ? r.getName() : "Child Count #" + (i + 1);
                curveHandles[i] = monitor.registerCountCurve(
                        tableName, lbl, formatCountCurveTarget(lo, hi, r.getCardinalityDistribution(), d), d);
            }
        }

        UnivariateDistribution fallbackDist = (tc.getMinPerParent() != null && tc.getMaxPerParent() != null)
                ? DistributionFactory.buildCountDistribution(
                        Math.max(0, tc.getMinPerParent()),
                        Math.max(Math.max(0, tc.getMinPerParent()), tc.getMaxPerParent()),
                        tc.getCardinalityDistribution(), tc.getCardinalityMean(), tc.getCardinalityDispersion())
                : null;

        List<RowAssignment> all = new ArrayList<>();
        for (Map<String, Object> parentRow : eligibleParents) {
            ParentContext parentCtx = ParentContext.ofDrivingParent(parentRow);
            int matchedIdx = -1;
            for (int i = 0; i < rc; i++) {
                ParentCardinalityRuleConfig rule = rules.get(i);
                if (rule.getWhen() == null || rule.getWhen().isBlank()
                        || SpelExpressionEvaluator.SHARED.evaluateBoolean(rule.getWhen(), Map.of(), parentCtx)) {
                    matchedIdx = i;
                    break;
                }
            }

            int min;
            int max;
            UnivariateDistribution activeDist;
            Map<String, ColumnRuleConfig> overrides;
            if (matchedIdx >= 0) {
                ParentCardinalityRuleConfig matched = rules.get(matchedIdx);
                min = Math.max(0, matched.getMinPerParent());
                max = Math.max(min, matched.getMaxPerParent());
                activeDist = ruleDists[matchedIdx];
                overrides = matched.getColumnOverrides();
            } else if (tc.getMinPerParent() != null && tc.getMaxPerParent() != null) {
                min = Math.max(0, tc.getMinPerParent());
                max = Math.max(min, tc.getMaxPerParent());
                activeDist = fallbackDist;
                overrides = Map.of();
            } else {
                // Subtype table semantics: unmatched parents receive 0 child rows
                continue;
            }

            int count = (min == max)
                    ? min
                    : (activeDist != null ? Math.clamp((int) Math.round(activeDist.sample(rng)), min, max) : rng.nextInt(min, max + 1));

            if (matchedIdx >= 0) {
                matchedCounts[matchedIdx]++;
                rowSums[matchedIdx] += count;
                if (count < obsMin[matchedIdx]) obsMin[matchedIdx] = count;
                if (count > obsMax[matchedIdx]) obsMax[matchedIdx] = count;
                if (curveHandles[matchedIdx] != null) curveHandles[matchedIdx].record(count);
            }
            if (count == 0) continue;

            List<MutableRowAssignment> parentGroup = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                parentGroup.add(new MutableRowAssignment(
                        driverFk, parentRow, new LinkedHashMap<>(), overrides, Map.of()));
            }
            applySiblingSplitsToGroup(table, parentRow, parentGroup, splits, tc, rng);
            for (MutableRowAssignment m : parentGroup) {
                all.add(m.toImmutable());
            }
        }

        if (monitor != null) {
            for (int i = 0; i < rc; i++) {
                if (matchedCounts[i] == 0 || curveHandles[i] != null) continue;
                ParentCardinalityRuleConfig r = rules.get(i);
                String lbl = (r.getName() != null && !r.getName().isBlank()) ? r.getName() : "Child Count #" + (i + 1);
                String target = r.getMinPerParent() + "–" + r.getMaxPerParent() + " rows / parent";
                double avg = (double) rowSums[i] / matchedCounts[i];
                String obs = String.format(Locale.ROOT, "%d parents · avg %.1f (%d–%d)",
                        matchedCounts[i], avg, obsMin[i], obsMax[i]);
                monitor.addRuleFidelity(new StatisticalFidelityMonitor.RuleFidelity(
                        tableName, "COND_CARDINALITY", lbl, target, obs, matchedCounts[i], null, "INFO"));
            }
        }
        return all;
    }

    private static List<RowAssignment> planUniformOrZipfCardinality(
            TablePlan tp,
            TableConfig tc,
            List<SiblingSplitConfig> splits,
            Map<TableId, List<Map<String, Object>>> parentPools,
            RandomGenerator rng,
            StatisticalFidelityMonitor monitor
    ) {
        TableDef table = tp.table();
        ForeignKeyDef driverFk = ParentProjectionAnalyzer.resolveDrivingFk(tp, tc);
        if (driverFk == null) {
            return Collections.nCopies(Math.max(0, tp.targetRows()), RowAssignment.UNASSIGNED);
        }

        List<Map<String, Object>> eligibleParents = filterParentPool(
                driverFk, tc, parentPools.getOrDefault(driverFk.targetTable(), List.of()));
        if (eligibleParents.isEmpty()) {
            return List.of();
        }

        int min = Math.max(0, tc.getMinPerParent());
        int max = Math.max(min, tc.getMaxPerParent());
        int[] countsPerParent = new int[eligibleParents.size()];

        UnivariateDistribution countDist = DistributionFactory.buildCountDistribution(
                min, max, tc.getCardinalityDistribution(), tc.getCardinalityMean(), tc.getCardinalityDispersion());
        if (countDist != null) {
            StatisticalFidelityMonitor.CountCurveHandle handle = monitor != null
                    ? monitor.registerCountCurve(
                            table.id().qualifiedName(),
                            "Rows per parent",
                            formatCountCurveTarget(min, max, tc.getCardinalityDistribution(), countDist),
                            countDist)
                    : null;
            for (int i = 0; i < eligibleParents.size(); i++) {
                int c = Math.clamp((int) Math.round(countDist.sample(rng)), min, max);
                countsPerParent[i] = c;
                if (handle != null) handle.record(c);
            }
        } else if ("ZIPF".equalsIgnoreCase(tc.getFkDistribution()) && eligibleParents.size() > 1) {
            Arrays.fill(countsPerParent, min);
            int extraTotal = (int) Math.round(eligibleParents.size() * ((max - min) / 2.0));
            for (int i = 0; i < extraTotal; i++) {
                int idx = Math.min(eligibleParents.size() - 1,
                        (int) Math.floor(Math.pow(rng.nextDouble(), 2.2) * eligibleParents.size()));
                countsPerParent[idx]++;
            }
        } else {
            for (int i = 0; i < eligibleParents.size(); i++) {
                countsPerParent[i] = (min == max) ? min : rng.nextInt(min, max + 1);
            }
        }

        List<RowAssignment> all = new ArrayList<>();
        for (int p = 0; p < eligibleParents.size(); p++) {
            int count = countsPerParent[p];
            if (count == 0) continue;
            Map<String, Object> parentRow = eligibleParents.get(p);
            List<MutableRowAssignment> group = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                group.add(new MutableRowAssignment(driverFk, parentRow, new LinkedHashMap<>(), Map.of(), Map.of()));
            }
            applySiblingSplitsToGroup(table, parentRow, group, splits, tc, rng);
            for (MutableRowAssignment m : group) {
                all.add(m.toImmutable());
            }
        }
        return all;
    }

    private static List<RowAssignment> planStandaloneWithSiblingSplits(
            TablePlan tp,
            TableConfig tc,
            List<SiblingSplitConfig> splits,
            int targetRows,
            Map<TableId, List<Map<String, Object>>> parentPools,
            RandomGenerator rng
    ) {
        TableDef table = tp.table();
        ForeignKeyDef driverFk = ParentProjectionAnalyzer.resolveDrivingFk(
                tp, splits.getFirst().getParentTable(), tc.getParentTable());
        if (driverFk == null || targetRows == 0) {
            return Collections.nCopies(targetRows, RowAssignment.UNASSIGNED);
        }
        List<Map<String, Object>> eligibleParents = filterParentPool(
                driverFk, tc, parentPools.getOrDefault(driverFk.targetTable(), List.of()));
        if (eligibleParents.isEmpty()) {
            return Collections.nCopies(targetRows, RowAssignment.UNASSIGNED);
        }

        Map<Integer, List<MutableRowAssignment>> grouped = new LinkedHashMap<>();
        for (int i = 0; i < targetRows; i++) {
            int pIdx = rng.nextInt(eligibleParents.size());
            grouped.computeIfAbsent(pIdx, _ -> new ArrayList<>())
                    .add(new MutableRowAssignment(driverFk, eligibleParents.get(pIdx), new LinkedHashMap<>(), Map.of(), Map.of()));
        }

        List<RowAssignment> all = new ArrayList<>(targetRows);
        for (Map.Entry<Integer, List<MutableRowAssignment>> entry : grouped.entrySet()) {
            Map<String, Object> parentRow = eligibleParents.get(entry.getKey());
            List<MutableRowAssignment> group = entry.getValue();
            applySiblingSplitsToGroup(table, parentRow, group, splits, tc, rng);
            for (MutableRowAssignment m : group) {
                all.add(m.toImmutable());
            }
        }
        return all;
    }

    static void applySiblingSplitsToGroup(
            TableDef table,
            Map<String, Object> parentRow,
            List<MutableRowAssignment> group,
            List<SiblingSplitConfig> splits,
            RandomGenerator rng
    ) {
        applySiblingSplitsToGroup(table, parentRow, group, splits, null, rng);
    }

    static void applySiblingSplitsToGroup(
            TableDef table,
            Map<String, Object> parentRow,
            List<MutableRowAssignment> group,
            List<SiblingSplitConfig> splits,
            TableConfig tc,
            RandomGenerator rng
    ) {
        if (splits == null || splits.isEmpty() || group.isEmpty()) return;
        ParentContext parentCtx = ParentContext.ofDrivingParent(parentRow);

        for (SiblingSplitConfig split : splits) {
            ColumnDef targetCol = table.findColumn(split.getColumn()).orElse(null);
            if (targetCol == null) continue;
            int scale = SiblingSplitPlanner.resolveScale(targetCol, split.getScale());
            BigDecimal targetTotal = resolveSplitTotal(split, parentCtx);

            if ("BALANCED_PAIRS".equalsIgnoreCase(split.getMode())) {
                ColumnDef dcCol = (split.getDebitCreditColumn() != null && !split.getDebitCreditColumn().isBlank())
                        ? table.findColumn(split.getDebitCreditColumn()).orElse(null) : null;
                boolean useSigned = (dcCol == null);
                List<SiblingSplitPlanner.BalancedEntry> entries = SiblingSplitPlanner.balancedPairs(
                        targetTotal, group.size(), scale, split.getMinShare(), useSigned, targetCol, rng);
                for (int i = 0; i < group.size(); i++) {
                    SiblingSplitPlanner.BalancedEntry e = entries.get(i);
                    group.get(i).prePopulatedValues.put(targetCol.name(), e.amount());
                    if (dcCol != null) {
                        group.get(i).prePopulatedValues.put(dcCol.name(),
                                e.isDebit() ? split.getDebitValue() : split.getCreditValue());
                    }
                }
            } else {
                if (targetTotal == null) continue;
                java.util.function.DoubleSupplier weightSupplier = buildCurveWeightSupplier(table, targetCol, tc, rng);
                List<BigDecimal> shares = SiblingSplitPlanner.partitionExact(
                        targetTotal, group.size(), scale, split.getMinShare(), weightSupplier, rng);
                for (int i = 0; i < group.size(); i++) {
                    group.get(i).prePopulatedValues.put(
                            targetCol.name(), SiblingSplitPlanner.coerceNumeric(shares.get(i), targetCol));
                }
            }
        }
    }

    private static java.util.function.DoubleSupplier buildCurveWeightSupplier(
            TableDef table, ColumnDef targetCol, TableConfig tc, RandomGenerator rng
    ) {
        if (tc == null || tc.getColumns() == null) return null;
        ColumnRuleConfig rule = null;
        for (Map.Entry<String, ColumnRuleConfig> e : tc.getColumns().entrySet()) {
            if (e.getKey().equalsIgnoreCase(targetCol.name())) {
                rule = e.getValue();
                break;
            }
        }
        if (rule == null || !DistributionFactory.isStatisticalNumericCurve(rule)) return null;
        double[] bounds = DistributionFactory.resolveEffectiveNumericBounds(table, targetCol, rule);
        UnivariateDistribution dist = DistributionFactory.fromRule(rule, bounds[0], bounds[1]);
        return () -> dist.sample(rng);
    }

    private static BigDecimal resolveSplitTotal(SiblingSplitConfig split, ParentContext parentCtx) {
        if (split.getTargetTotalExpression() != null && !split.getTargetTotalExpression().isBlank()) {
            Object raw = SpelExpressionEvaluator.SHARED.evaluate(split.getTargetTotalExpression(), Map.of(), parentCtx);
            if (raw instanceof BigDecimal bd) return bd;
            if (raw instanceof Number n) return BigDecimal.valueOf(n.doubleValue());
            if (raw != null) {
                try { return new BigDecimal(raw.toString().trim()); } catch (NumberFormatException ignored) {}
            }
        }
        return split.getTargetTotal();
    }

    private static int sampleStepCount(LifecycleChainConfig.LifecycleStepConfig step, RandomGenerator rng) {
        int min = Math.max(0, step.getMinCount());
        int max = Math.max(min, step.getMaxCount());
        if (min == 0 && step.getProbability() != null) {
            if (rng.nextDouble() >= Math.clamp(step.getProbability(), 0.0, 1.0)) {
                return 0;
            }
            int effMin = Math.min(1, max);
            return (effMin == max) ? effMin : rng.nextInt(effMin, max + 1);
        }
        return (min == max) ? min : rng.nextInt(min, max + 1);
    }

    static LocalDate resolveAnchorDate(String expr, ParentContext parentCtx, LocalDate fallback) {
        if (expr == null || expr.isBlank()) return fallback;
        if (SpelExpressionEvaluator.looksLikeSpel(expr)) {
            Object raw = SpelExpressionEvaluator.SHARED.evaluate(expr, Map.of(), parentCtx);
            LocalDate parsed = toLocalDate(raw);
            if (parsed != null) return parsed;
            return fallback;
        }
        if (DynamicDateParser.isValid(expr)) {
            return DynamicDateParser.parseDate(expr, fallback);
        }
        return fallback;
    }

    static LocalDate toLocalDate(Object raw) {
        if (raw == null) return null;
        if (raw instanceof LocalDate ld) return ld;
        if (raw instanceof LocalDateTime ldt) return ldt.toLocalDate();
        String s = raw.toString().trim();
        if (s.length() >= 10) {
            try { return LocalDate.parse(s.substring(0, 10)); } catch (Exception ignored) {}
        }
        return null;
    }

    static LocalDate snapForwardToBusinessDay(LocalDate d) {
        while (d.getDayOfWeek() == DayOfWeek.SATURDAY || d.getDayOfWeek() == DayOfWeek.SUNDAY) {
            d = d.plusDays(1);
        }
        return d;
    }

    static Object coerceSequence(int seq, ColumnDef col) {
        return switch (col.logicalType()) {
            case INTEGER -> seq;
            case BIGINT -> (long) seq;
            case DECIMAL -> BigDecimal.valueOf(seq);
            default -> Integer.toString(seq);
        };
    }

    static Object coerceDateOrTimestamp(LocalDate date, ColumnDef col, RandomGenerator rng) {
        if (col.logicalType() == LogicalType.TIMESTAMP) {
            return LocalDateTime.of(date, LocalTime.of(rng.nextInt(8, 18), rng.nextInt(60), rng.nextInt(60)));
        }
        return date;
    }

    static List<Map<String, Object>> filterParentPool(
            ForeignKeyDef fk, TableConfig tc, List<Map<String, Object>> fullPool
    ) {
        if (tc == null || tc.getFilteredForeignKeys().isEmpty() || fullPool.isEmpty()) return fullPool;
        for (TableConfig.FilteredForeignKeyConfig ffk : tc.getFilteredForeignKeys()) {
            if (matchesColumns(fk.sourceColumns(), ffk.getFkColumns())) {
                Set<String> allowed = new HashSet<>();
                for (String v : ffk.getParentAllowedValues()) allowed.add(v.toUpperCase(Locale.ROOT));
                List<Map<String, Object>> filtered = fullPool.stream()
                        .filter(row -> {
                            Object val = CaseInsensitiveRowView.getCI(row, ffk.getParentFilterColumn());
                            return val != null && allowed.contains(val.toString().toUpperCase(Locale.ROOT));
                        })
                        .toList();
                if (!filtered.isEmpty()) return filtered;
            }
        }
        return fullPool;
    }

    private static boolean matchesColumns(List<String> a, List<String> b) {
        if (a.size() != b.size()) return false;
        for (int i = 0; i < a.size(); i++) {
            if (!a.get(i).equalsIgnoreCase(b.get(i))) return false;
        }
        return true;
    }

    static final class MutableRowAssignment {
        final ForeignKeyDef drivingFk;
        final Map<String, Object> drivingParentRow;
        final Map<String, Object> prePopulatedValues;
        final Map<String, ColumnRuleConfig> ruleOverrides;
        final Map<String, Object> stepMetadata;

        MutableRowAssignment(
                ForeignKeyDef drivingFk,
                Map<String, Object> drivingParentRow,
                Map<String, Object> prePopulatedValues,
                Map<String, ColumnRuleConfig> ruleOverrides,
                Map<String, Object> stepMetadata
        ) {
            this.drivingFk = drivingFk;
            this.drivingParentRow = drivingParentRow;
            this.prePopulatedValues = prePopulatedValues;
            this.ruleOverrides = ruleOverrides == null ? Map.of() : ruleOverrides;
            this.stepMetadata = stepMetadata == null ? Map.of() : stepMetadata;
        }

        RowAssignment toImmutable() {
            return new RowAssignment(
                    drivingFk,
                    drivingParentRow,
                    prePopulatedValues.isEmpty() ? Map.of() : Map.copyOf(prePopulatedValues),
                    ruleOverrides,
                    stepMetadata
            );
        }
    }
}
