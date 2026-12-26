package dev.sdg.core.generator;

import dev.sdg.core.config.ColumnRuleConfig;
import dev.sdg.core.config.SiblingSplitConfig;
import dev.sdg.core.config.StateMachineConfig;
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
import java.util.random.RandomGenerator;

/**
 * Constructive {@code O(N)} planner for weighted branching Finite State Machines (Markov lifecycles).
 * <p>
 * Precompiles states into an {@code O(1)} lookup map and performs deterministic weighted random walks
 * per parent row, evaluating optional {@code #parent} / {@code #step} transition guards and enforcing
 * {@code maxVisitsPerState} and {@code maxTransitions} loop bounds so every walk converges cleanly.
 */
final class StateMachinePlanner {

    private StateMachinePlanner() {}

    static List<RowAssignmentPlanner.RowAssignment> plan(
            TablePlan tp,
            TableConfig tc,
            StateMachineConfig sm,
            List<SiblingSplitConfig> splits,
            Map<TableId, List<Map<String, Object>>> parentPools,
            LocalDateTime runReferenceTime,
            RandomGenerator rng
    ) {
        return plan(tp, tc, sm, splits, parentPools, runReferenceTime, rng, null);
    }

    static List<RowAssignmentPlanner.RowAssignment> plan(
            TablePlan tp,
            TableConfig tc,
            StateMachineConfig sm,
            List<SiblingSplitConfig> splits,
            Map<TableId, List<Map<String, Object>>> parentPools,
            LocalDateTime runReferenceTime,
            RandomGenerator rng,
            StatisticalFidelityMonitor monitor
    ) {
        return plan(tp, tc, sm, splits, parentPools, runReferenceTime, rng, monitor, HolidayCalendarBitset.EMPTY);
    }

    static List<RowAssignmentPlanner.RowAssignment> plan(
            TablePlan tp,
            TableConfig tc,
            StateMachineConfig sm,
            List<SiblingSplitConfig> splits,
            Map<TableId, List<Map<String, Object>>> parentPools,
            LocalDateTime runReferenceTime,
            RandomGenerator rng,
            StatisticalFidelityMonitor monitor,
            HolidayCalendarBitset holidayCalendar
    ) {
        long fallbackSeed = TableGenerationPlanner.deriveSeed(0L, tp.table().id().canonicalKey());
        return plan(tp, tc, sm, splits, parentPools, runReferenceTime, fallbackSeed, monitor, holidayCalendar);
    }

    static List<RowAssignmentPlanner.RowAssignment> plan(
            TablePlan tp,
            TableConfig tc,
            StateMachineConfig sm,
            List<SiblingSplitConfig> splits,
            Map<TableId, List<Map<String, Object>>> parentPools,
            LocalDateTime runReferenceTime,
            long tableSeed,
            StatisticalFidelityMonitor monitor,
            HolidayCalendarBitset holidayCalendar
    ) {
        TableDef table = tp.table();
        ForeignKeyDef driverFk = ParentProjectionAnalyzer.resolveDrivingFk(tp, sm.getParentTable(), tc.getParentTable());
        if (driverFk == null) {
            return Collections.nCopies(Math.max(0, tp.targetRows()), RowAssignmentPlanner.RowAssignment.UNASSIGNED);
        }

        List<Map<String, Object>> eligibleParents = RowAssignmentPlanner.filterParentPool(
                driverFk, tc, parentPools.getOrDefault(driverFk.targetTable(), List.of()));
        if (eligibleParents.isEmpty()) {
            return List.of();
        }

        // Precompile state lookup in O(1)
        Map<String, StateMachineConfig.StateConfig> stateByName = new LinkedHashMap<>();
        for (StateMachineConfig.StateConfig st : sm.getStates()) {
            if (st.getName() != null && !st.getName().isBlank()) {
                stateByName.put(st.getName(), st);
            }
        }
        StateMachineConfig.StateConfig initial = stateByName.get(sm.getInitialState());
        if (initial == null) {
            return List.of();
        }

        ColumnDef stateCol = table.findColumn(sm.getStateColumn()).orElse(null);
        ColumnDef seqCol = (sm.getSequenceColumn() != null && !sm.getSequenceColumn().isBlank())
                ? table.findColumn(sm.getSequenceColumn()).orElse(null) : null;
        ColumnDef dateCol = (sm.getDateColumn() != null && !sm.getDateColumn().isBlank())
                ? table.findColumn(sm.getDateColumn()).orElse(null) : null;
        boolean bizDays = Boolean.TRUE.equals(sm.getBusinessDaysOnly());
        int maxSteps = sm.getMaxTransitions();
        int maxVisits = sm.getMaxVisitsPerState();

        String tableName = table.id().qualifiedName();
        Map<String, StatisticalFidelityMonitor.DayLagHandle> lagByState = new HashMap<>();
        if (monitor != null) {
            for (StateMachineConfig.StateConfig st : sm.getStates()) {
                int gMin = st.getDayGapMin();
                int gMax = Math.max(gMin, st.getDayGapMax());
                String d = DistributionFactory.normalizeName(st.getDayGapDistribution());
                if (gMin < gMax && !"UNIFORM".equals(d)) {
                    lagByState.put(st.getName(), monitor.registerDayLag(
                            tableName, "State: " + st.getName(), gMin, gMax, d, st.getDayGapMedian(), st.getDayGapP90()));
                }
            }
        }
        Map<String, Long> endStateCounts = new LinkedHashMap<>();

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
                    sm.getAnchorDateExpression(), parentCtx, runReferenceTime.toLocalDate());

            List<RowAssignmentPlanner.MutableRowAssignment> parentGroup = new ArrayList<>();
            Map<String, Integer> visitCounts = new HashMap<>();
            StateMachineConfig.StateConfig current = initial;
            String previousStateName = "";
            int seq = 0;

            while (current != null && seq < maxSteps) {
                seq++;
                int visits = visitCounts.merge(current.getName(), 1, Integer::sum);

                int gapMin = current.getDayGapMin();
                int gapMax = current.getDayGapMax();
                int gap = (gapMin == gapMax) ? gapMin : DistributionFactory.sampleDayGap(
                        gapMin, gapMax, current.getDayGapDistribution(), current.getDayGapMedian(), current.getDayGapP90(), parentRng);
                StatisticalFidelityMonitor.DayLagHandle lagH = lagByState.get(current.getName());
                if (lagH != null) lagH.record(gap);
                if (seq > 1 || gap > 0) {
                    cursorDate = cursorDate.plusDays(gap);
                }
                if (bizDays) {
                    cursorDate = RowAssignmentPlanner.snapForwardToBusinessDay(cursorDate, holidayCalendar);
                }

                Map<String, Object> preVals = new LinkedHashMap<>();
                if (stateCol != null) {
                    preVals.put(stateCol.name(), current.getName());
                }
                if (seqCol != null) {
                    preVals.put(seqCol.name(), RowAssignmentPlanner.coerceSequence(seq, seqCol));
                }
                if (dateCol != null) {
                    preVals.put(dateCol.name(), RowAssignmentPlanner.coerceDateOrTimestamp(cursorDate, dateCol, parentRng));
                }

                Map<String, Object> stepMeta = new LinkedHashMap<>();
                stepMeta.put("state", current.getName());
                stepMeta.put("previousState", previousStateName);
                stepMeta.put("sequence", seq);
                stepMeta.put("visitCount", visits);
                stepMeta.put("anchorDate", cursorDate);

                parentGroup.add(new RowAssignmentPlanner.MutableRowAssignment(
                        driverFk, parentRow, parentOrdinal, RowAssignmentPlanner.childLineageUid(parentUid, seq - 1),
                        preVals, current.getColumnOverrides(), stepMeta));

                if (current.isTerminal() || current.getTransitions().isEmpty() || seq >= maxSteps) {
                    endStateCounts.merge(current.getName(), 1L, Long::sum);
                    break;
                }

                // Filter eligible transitions (respecting SpEL guards and maxVisitsPerState loop safety)
                ParentContext guardCtx = ParentContext.builder()
                        .drivingParent(parentRow)
                        .stepMetadata(stepMeta)
                        .build();

                List<StateMachineConfig.TransitionConfig> eligible = new ArrayList<>();
                int totalWeight = 0;
                for (StateMachineConfig.TransitionConfig tr : current.getTransitions()) {
                    StateMachineConfig.StateConfig target = stateByName.get(tr.getTo());
                    if (target == null) continue;
                    if (visitCounts.getOrDefault(target.getName(), 0) >= maxVisits) continue;
                    if (tr.getWhen() != null && !tr.getWhen().isBlank()
                            && !SpelExpressionEvaluator.SHARED.evaluateBoolean(tr.getWhen(), preVals, guardCtx)) {
                        continue;
                    }
                    eligible.add(tr);
                    totalWeight += tr.getWeight();
                }

                if (eligible.isEmpty() || totalWeight <= 0) {
                    endStateCounts.merge(current.getName(), 1L, Long::sum);
                    break;
                }

                // Weighted selection in O(k)
                int pick = parentRng.nextInt(totalWeight);
                int running = 0;
                StateMachineConfig.StateConfig nextState = null;
                for (StateMachineConfig.TransitionConfig tr : eligible) {
                    running += tr.getWeight();
                    if (pick < running) {
                        nextState = stateByName.get(tr.getTo());
                        break;
                    }
                }

                previousStateName = current.getName();
                current = nextState;
            }

            SiblingSplitApplier.applyToGroup(table, parentRow, parentGroup, splits, tc, parentRng);
            for (RowAssignmentPlanner.MutableRowAssignment m : parentGroup) {
                all.add(m.toImmutable());
            }
        }
        if (monitor != null) {
            int parents = eligibleParents.size();
            double avg = (double) all.size() / parents;
            String label = (sm.getName() != null && !sm.getName().isBlank()) ? sm.getName() : "Branching Flow";
            String topEnd = endStateCounts.entrySet().stream()
                    .max(Map.Entry.comparingByValue())
                    .map(e -> String.format(Locale.ROOT, " · ends in %s %d%%", e.getKey(), Math.round((e.getValue() * 100.0) / parents)))
                    .orElse("");
            String obs = String.format(Locale.ROOT, "%d parents · avg %.1f states%s", parents, avg, topEnd);
            monitor.addRuleFidelity(new StatisticalFidelityMonitor.RuleFidelity(
                    tableName, "STATE_MACHINE", label, sm.getStates().size() + " states", obs, parents, null, "INFO"));
        }
        return all;
    }
}
