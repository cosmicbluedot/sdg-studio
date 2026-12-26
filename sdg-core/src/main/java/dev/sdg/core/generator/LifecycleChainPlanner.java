package dev.sdg.core.generator;

import dev.sdg.core.config.LifecycleChainConfig;
import dev.sdg.core.config.SiblingSplitConfig;
import dev.sdg.core.config.TableConfig;
import dev.sdg.core.planner.TablePlan;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.ForeignKeyDef;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.schema.TableId;
import dev.sdg.core.stats.DistributionFactory;
import dev.sdg.core.stats.HolidayCalendarBitset;
import dev.sdg.core.stats.StatisticalFidelityMonitor;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;

/**
 * Constructive {@code O(N)} planner for ordered {@link LifecycleChainConfig} event chains per
 * parent entity, using per-parent {@link CounterRng} reseeding for {@code S=1 == S=N} parity.
 */
final class LifecycleChainPlanner {

    private LifecycleChainPlanner() {}

    static List<RowAssignmentPlanner.RowAssignment> plan(
            TablePlan tp,
            TableConfig tc,
            LifecycleChainConfig lc,
            List<SiblingSplitConfig> splits,
            Map<TableId, List<Map<String, Object>>> parentPools,
            LocalDateTime runReferenceTime,
            long tableSeed,
            StatisticalFidelityMonitor monitor
    ) {
        return plan(tp, tc, lc, splits, parentPools, runReferenceTime, tableSeed, monitor, HolidayCalendarBitset.EMPTY);
    }

    static List<RowAssignmentPlanner.RowAssignment> plan(
            TablePlan tp,
            TableConfig tc,
            LifecycleChainConfig lc,
            List<SiblingSplitConfig> splits,
            Map<TableId, List<Map<String, Object>>> parentPools,
            LocalDateTime runReferenceTime,
            long tableSeed,
            StatisticalFidelityMonitor monitor,
            HolidayCalendarBitset holidayCalendar
    ) {
        TableDef table = tp.table();
        ForeignKeyDef driverFk = ParentProjectionAnalyzer.resolveDrivingFk(tp, lc.getParentTable(), tc.getParentTable());
        if (driverFk == null) {
            return Collections.nCopies(Math.max(0, tp.targetRows()), RowAssignmentPlanner.RowAssignment.UNASSIGNED);
        }

        List<Map<String, Object>> eligibleParents = RowAssignmentPlanner.filterParentPool(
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

        CounterRng parentRng = new CounterRng();
        List<RowAssignmentPlanner.RowAssignment> all = new ArrayList<>();
        int totalParents = eligibleParents.size();
        for (int p = 0; p < totalParents; p++) {
            Map<String, Object> parentRow = eligibleParents.get(p);
            int parentOrdinal = RowAssignmentPlanner.originalOrdinal(eligibleParents, p);
            long parentUid = RowAssignmentPlanner.parentLineageUid(eligibleParents, p);
            parentRng.reseed(tableSeed, parentUid, 0L, 0);

            ParentContext parentCtx = ParentContext.ofDrivingParent(parentRow);
            LocalDate cursorDate = RowAssignmentPlanner.resolveAnchorDate(
                    lc.getAnchorDateExpression(), parentCtx, runReferenceTime.toLocalDate());

            List<RowAssignmentPlanner.MutableRowAssignment> parentGroup = new ArrayList<>();
            int seq = 0;
            String lastStepName = null;

            for (int stepIdx = 0; stepIdx < stepCount; stepIdx++) {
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

                int count = sampleStepCount(step, parentRng);
                for (int c = 0; c < count; c++) {
                    seq++;
                    int gapMin = Math.max(0, step.getDayGapMin());
                    int gapMax = Math.max(gapMin, step.getDayGapMax());
                    int gap = (gapMin == gapMax) ? gapMin : DistributionFactory.sampleDayGap(
                            gapMin, gapMax, step.getDayGapDistribution(), step.getDayGapMedian(), step.getDayGapP90(), parentRng);
                    if (lagHandles[stepIdx] != null) lagHandles[stepIdx].record(gap);
                    stepTotals[stepIdx]++;
                    if (seq > 1 || gap > 0) {
                        cursorDate = cursorDate.plusDays(gap);
                    }
                    if (bizDays) {
                        cursorDate = RowAssignmentPlanner.snapForwardToBusinessDay(cursorDate, holidayCalendar);
                    }

                    Map<String, Object> preVals = new LinkedHashMap<>();
                    if (seqCol != null) {
                        preVals.put(seqCol.name(), RowAssignmentPlanner.coerceSequence(seq, seqCol));
                    }
                    if (dateCol != null) {
                        preVals.put(dateCol.name(), RowAssignmentPlanner.coerceDateOrTimestamp(cursorDate, dateCol, parentRng));
                    }

                    Map<String, Object> stepMeta = new LinkedHashMap<>();
                    stepMeta.put("name", step.getName() != null ? step.getName() : "step-" + (stepIdx + 1));
                    stepMeta.put("stepIndex", stepIdx);
                    stepMeta.put("sequence", seq);
                    stepMeta.put("anchorDate", cursorDate);

                    long childUid = RowAssignmentPlanner.childLineageUid(parentUid, parentGroup.size());
                    parentGroup.add(new RowAssignmentPlanner.MutableRowAssignment(
                            driverFk, parentRow, parentOrdinal, childUid, preVals, step.getColumnOverrides(), stepMeta));
                    lastStepName = step.getName();
                }
            }

            SiblingSplitApplier.applyToGroup(table, parentRow, parentGroup, splits, tc, parentRng);
            for (RowAssignmentPlanner.MutableRowAssignment m : parentGroup) {
                all.add(m.toImmutable());
            }
        }
        if (monitor != null) {
            double avg = (double) all.size() / totalParents;
            StringBuilder breakdown = new StringBuilder();
            for (int i = 0; i < Math.min(3, stepCount); i++) {
                if (i > 0) breakdown.append(", ");
                String sLbl = lc.getSteps().get(i).getName();
                breakdown.append(sLbl != null && !sLbl.isBlank() ? sLbl : "step " + (i + 1)).append(": ").append(stepTotals[i]);
            }
            if (stepCount > 3) breakdown.append(", …");
            String obs = String.format(Locale.ROOT, "%d parents · avg %.1f events (%s)", totalParents, avg, breakdown);
            monitor.addRuleFidelity(new StatisticalFidelityMonitor.RuleFidelity(
                    tableName, "LIFECYCLE", "Step-by-Step History", stepCount + " ordered steps", obs, totalParents, null, "INFO"));
        }
        return all;
    }

    private static int sampleStepCount(LifecycleChainConfig.LifecycleStepConfig step, CounterRng rng) {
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
}
