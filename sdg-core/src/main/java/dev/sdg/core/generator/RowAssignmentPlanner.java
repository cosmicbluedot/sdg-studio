package dev.sdg.core.generator;

import dev.sdg.core.config.*;
import dev.sdg.core.planner.TablePlan;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.ForeignKeyDef;
import dev.sdg.core.schema.LogicalType;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.schema.TableId;
import dev.sdg.core.stats.DistributionFactory;
import dev.sdg.core.stats.HolidayCalendarBitset;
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
 * Unified, constructive {@code O(N)} row-assignment planner unifying conditional parent
 * cardinality, uniform/Zipf cardinality, sibling splits, and delegating ordered lifecycle
 * chains to {@link LifecycleChainPlanner} and state machines to {@link StateMachinePlanner}.
 */
final class RowAssignmentPlanner {

    record RowAssignment(
            ForeignKeyDef drivingFk,
            Map<String, Object> drivingParentRow,
            int drivingParentOrdinal,
            long lineageUid,
            Map<String, Object> prePopulatedValues,
            Map<String, ColumnRuleConfig> ruleOverrides,
            Map<String, Object> stepMetadata
    ) {
        static final RowAssignment UNASSIGNED = new RowAssignment(null, null, -1, 0L, Map.of(), Map.of(), Map.of());

        RowAssignment(ForeignKeyDef drivingFk, Map<String, Object> drivingParentRow,
                Map<String, Object> prePopulatedValues, Map<String, ColumnRuleConfig> ruleOverrides,
                Map<String, Object> stepMetadata) {
            this(drivingFk, drivingParentRow, -1, 0L, prePopulatedValues, ruleOverrides, stepMetadata);
        }
    }

    private RowAssignmentPlanner() {}

    static List<RowAssignment> plan(TablePlan tp, TableConfig tc, Map<TableId, List<Map<String, Object>>> parentPools,
            LocalDateTime runReferenceTime, RandomGenerator rng) {
        return plan(tp, tc, parentPools, runReferenceTime, rng, null);
    }

    static List<RowAssignment> plan(TablePlan tp, TableConfig tc, Map<TableId, List<Map<String, Object>>> parentPools,
            LocalDateTime runReferenceTime, RandomGenerator rng, StatisticalFidelityMonitor monitor) {
        return plan(tp, tc, parentPools, runReferenceTime, rng, monitor,
                TableGenerationPlanner.deriveSeed(0L, tp.table().id().canonicalKey()));
    }

    static List<RowAssignment> plan(TablePlan tp, TableConfig tc, Map<TableId, List<Map<String, Object>>> parentPools,
            LocalDateTime runReferenceTime, RandomGenerator rng, StatisticalFidelityMonitor monitor, long tableSeed) {
        return plan(tp, tc, parentPools, runReferenceTime, rng, monitor, tableSeed, HolidayCalendarBitset.EMPTY, -1L);
    }

    static List<RowAssignment> plan(TablePlan tp, TableConfig tc, Map<TableId, List<Map<String, Object>>> parentPools,
            LocalDateTime runReferenceTime, RandomGenerator rng, StatisticalFidelityMonitor monitor,
            long tableSeed, HolidayCalendarBitset holidayCalendar) {
        return plan(tp, tc, parentPools, runReferenceTime, rng, monitor, tableSeed, holidayCalendar, -1L);
    }

    static List<RowAssignment> plan(
            TablePlan tp, TableConfig tc, Map<TableId, List<Map<String, Object>>> parentPools,
            LocalDateTime runReferenceTime, RandomGenerator rng, StatisticalFidelityMonitor monitor,
            long tableSeed, HolidayCalendarBitset holidayCalendar, long targetRowsOverride
    ) {
        TableDef table = tp.table();
        List<SiblingSplitConfig> splits = tc.getSiblingSplits();
        List<RowAssignment> result;

        if (tc.getLifecycleChain() != null && !tc.getLifecycleChain().getSteps().isEmpty()) {
            result = LifecycleChainPlanner.plan(
                    tp, tc, tc.getLifecycleChain(), splits, parentPools, runReferenceTime,
                    tableSeed, monitor, holidayCalendar);
        } else if (tc.getStateMachine() != null && !tc.getStateMachine().getStates().isEmpty()) {
            result = StateMachinePlanner.plan(
                    tp, tc, tc.getStateMachine(), splits, parentPools, runReferenceTime,
                    tableSeed, monitor, holidayCalendar);
        } else if (!tc.getParentCardinalityRules().isEmpty()) {
            result = planConditionalCardinality(tp, tc, splits, parentPools, tableSeed, monitor);
        } else if (tc.getMinPerParent() != null && tc.getMaxPerParent() != null) {
            result = planUniformOrZipfCardinality(tp, tc, splits, parentPools, tableSeed, monitor);
        } else {
            int targetRows = (int) Math.min(Integer.MAX_VALUE,
                    targetRowsOverride >= 0L ? targetRowsOverride : Math.max(0L, tp.targetRows()));
            if (!splits.isEmpty() && !tp.activeForeignKeys().isEmpty()) {
                result = planStandaloneWithSiblingSplits(
                        tp, tc, splits, targetRows, targetRowsOverride >= 0L, parentPools, tableSeed);
            } else {
                result = Collections.nCopies(targetRows, RowAssignment.UNASSIGNED);
            }
        }

        if (monitor != null && !splits.isEmpty() && !result.isEmpty()) {
            SiblingSplitApplier.recordSummary(table.id().qualifiedName(), splits, result, monitor);
        }
        return result;
    }

    private static List<RowAssignment> planConditionalCardinality(
            TablePlan tp, TableConfig tc, List<SiblingSplitConfig> splits,
            Map<TableId, List<Map<String, Object>>> parentPools, long tableSeed, StatisticalFidelityMonitor monitor
    ) {
        TableDef table = tp.table();
        ForeignKeyDef driverFk = ParentProjectionAnalyzer.resolveDrivingFk(tp, tc);
        if (driverFk == null) {
            return Collections.nCopies(Math.max(0, tp.targetRows()), RowAssignment.UNASSIGNED);
        }
        List<Map<String, Object>> eligibleParents = filterParentPool(
                driverFk, tc, parentPools.getOrDefault(driverFk.targetTable(), List.of()));
        if (eligibleParents.isEmpty()) return List.of();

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

        CounterRng parentRng = new CounterRng();
        List<RowAssignment> all = new ArrayList<>();
        int totalParents = eligibleParents.size();
        for (int p = 0; p < totalParents; p++) {
            Map<String, Object> parentRow = eligibleParents.get(p);
            int parentOrdinal = originalOrdinal(eligibleParents, p);
            long parentUid = parentLineageUid(eligibleParents, p);
            parentRng.reseed(tableSeed, parentUid, 0L, 0);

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
                continue;
            }

            int count = (min == max) ? min : (activeDist != null
                    ? Math.clamp((int) Math.round(activeDist.sampleFromUniform(parentRng.nextDouble())), min, max)
                    : parentRng.nextInt(min, max + 1));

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
                        driverFk, parentRow, parentOrdinal, childLineageUid(parentUid, i),
                        new LinkedHashMap<>(), overrides, Map.of()));
            }
            SiblingSplitApplier.applyToGroup(table, parentRow, parentGroup, splits, tc, parentRng);
            for (MutableRowAssignment m : parentGroup) all.add(m.toImmutable());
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
            TablePlan tp, TableConfig tc, List<SiblingSplitConfig> splits,
            Map<TableId, List<Map<String, Object>>> parentPools, long tableSeed, StatisticalFidelityMonitor monitor
    ) {
        TableDef table = tp.table();
        ForeignKeyDef driverFk = ParentProjectionAnalyzer.resolveDrivingFk(tp, tc);
        if (driverFk == null) {
            return Collections.nCopies(Math.max(0, tp.targetRows()), RowAssignment.UNASSIGNED);
        }
        List<Map<String, Object>> eligibleParents = filterParentPool(
                driverFk, tc, parentPools.getOrDefault(driverFk.targetTable(), List.of()));
        if (eligibleParents.isEmpty()) return List.of();

        int min = Math.max(0, tc.getMinPerParent());
        int max = Math.max(min, tc.getMaxPerParent());
        int totalParents = eligibleParents.size();
        int[] countsPerParent = new int[totalParents];
        CounterRng parentRng = new CounterRng();

        UnivariateDistribution countDist = DistributionFactory.buildCountDistribution(
                min, max, tc.getCardinalityDistribution(), tc.getCardinalityMean(), tc.getCardinalityDispersion());
        if (countDist != null) {
            StatisticalFidelityMonitor.CountCurveHandle handle = monitor != null
                    ? monitor.registerCountCurve(
                            table.id().qualifiedName(), "Rows per parent",
                            formatCountCurveTarget(min, max, tc.getCardinalityDistribution(), countDist), countDist)
                    : null;
            for (int p = 0; p < totalParents; p++) {
                parentRng.reseed(tableSeed, parentLineageUid(eligibleParents, p), 0L, 0);
                int c = Math.clamp((int) Math.round(countDist.sampleFromUniform(parentRng.nextDouble())), min, max);
                countsPerParent[p] = c;
                if (handle != null) handle.record(c);
            }
        } else if ("ZIPF".equalsIgnoreCase(tc.getFkDistribution())) {
            int span = max - min + 1;
            for (int p = 0; p < totalParents; p++) {
                parentRng.reseed(tableSeed, parentLineageUid(eligibleParents, p), 0L, 0);
                int extra = (span <= 1) ? 0
                        : Math.min(span - 1, (int) Math.floor(Math.pow(parentRng.nextDouble(), 2.2) * span));
                countsPerParent[p] = min + extra;
            }
        } else {
            for (int p = 0; p < totalParents; p++) {
                parentRng.reseed(tableSeed, parentLineageUid(eligibleParents, p), 0L, 0);
                countsPerParent[p] = (min == max) ? min : parentRng.nextInt(min, max + 1);
            }
        }

        List<RowAssignment> all = new ArrayList<>();
        for (int p = 0; p < totalParents; p++) {
            int count = countsPerParent[p];
            if (count == 0) continue;
            Map<String, Object> parentRow = eligibleParents.get(p);
            int parentOrdinal = originalOrdinal(eligibleParents, p);
            long parentUid = parentLineageUid(eligibleParents, p);
            parentRng.reseed(tableSeed, parentUid, 0L, 0);

            List<MutableRowAssignment> group = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                group.add(new MutableRowAssignment(
                        driverFk, parentRow, parentOrdinal, childLineageUid(parentUid, i),
                        new LinkedHashMap<>(), Map.of(), Map.of()));
            }
            SiblingSplitApplier.applyToGroup(table, parentRow, group, splits, tc, parentRng);
            for (MutableRowAssignment m : group) all.add(m.toImmutable());
        }
        return all;
    }

    private static List<RowAssignment> planStandaloneWithSiblingSplits(
            TablePlan tp, TableConfig tc, List<SiblingSplitConfig> splits, int targetRows,
            boolean shardedSlice, Map<TableId, List<Map<String, Object>>> parentPools, long tableSeed
    ) {
        TableDef table = tp.table();
        ForeignKeyDef driverFk = ParentProjectionAnalyzer.resolveDrivingFk(
                tp, splits.getFirst().getParentTable(), tc.getParentTable());
        if (driverFk == null || targetRows <= 0) {
            return Collections.nCopies(Math.max(0, targetRows), RowAssignment.UNASSIGNED);
        }
        List<Map<String, Object>> eligibleParents = filterParentPool(
                driverFk, tc, parentPools.getOrDefault(driverFk.targetTable(), List.of()));
        if (eligibleParents.isEmpty()) {
            return shardedSlice ? List.of() : Collections.nCopies(targetRows, RowAssignment.UNASSIGNED);
        }

        int pCount = eligibleParents.size();
        int base = targetRows / pCount;
        int rem = targetRows % pCount;
        CounterRng parentRng = new CounterRng();
        List<RowAssignment> all = new ArrayList<>(targetRows);
        for (int p = 0; p < pCount; p++) {
            int count = base + (p < rem ? 1 : 0);
            if (count == 0) continue;
            Map<String, Object> parentRow = eligibleParents.get(p);
            int parentOrdinal = originalOrdinal(eligibleParents, p);
            long parentUid = parentLineageUid(eligibleParents, p);
            parentRng.reseed(tableSeed, parentUid, 0L, 0);

            List<MutableRowAssignment> group = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                group.add(new MutableRowAssignment(
                        driverFk, parentRow, parentOrdinal, childLineageUid(parentUid, i),
                        new LinkedHashMap<>(), Map.of(), Map.of()));
            }
            SiblingSplitApplier.applyToGroup(table, parentRow, group, splits, tc, parentRng);
            for (MutableRowAssignment m : group) all.add(m.toImmutable());
        }
        return all;
    }

    static long parentLineageUid(List<Map<String, Object>> parentPool, int p) {
        return (parentPool instanceof ParentRowPool prp) ? prp.getLineageUid(p) : CounterRng.mix64(p);
    }

    static int originalOrdinal(List<Map<String, Object>> parentPool, int p) {
        return ForeignKeyRowPopulator.originalOrdinal(parentPool, p);
    }

    static long childLineageUid(long parentUid, long childSeq) {
        return CounterRng.mix64(parentUid ^ ((childSeq + 1L) * CounterRng.GOLDEN_GAMMA));
    }

    static List<Map<String, Object>> filterParentPool(ForeignKeyDef fk, TableConfig tc, List<Map<String, Object>> fullPool) {
        return ForeignKeyRowPopulator.filterParentPool(fk, tc, fullPool);
    }

    static LocalDate resolveAnchorDate(String expr, ParentContext parentCtx, LocalDate fallback) {
        if (expr == null || expr.isBlank()) return fallback;
        if (SpelExpressionEvaluator.looksLikeSpel(expr)) {
            LocalDate parsed = toLocalDate(SpelExpressionEvaluator.SHARED.evaluate(expr, Map.of(), parentCtx));
            return parsed != null ? parsed : fallback;
        }
        return DynamicDateParser.isValid(expr) ? DynamicDateParser.parseDate(expr, fallback) : fallback;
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

    static LocalDate snapForwardToBusinessDay(LocalDate d) { return snapForwardToBusinessDay(d, HolidayCalendarBitset.EMPTY); }

    static LocalDate snapForwardToBusinessDay(LocalDate d, HolidayCalendarBitset holidays) {
        if (holidays != null && !holidays.isEmpty()) return holidays.snapForwardToBusinessDay(d);
        while (d.getDayOfWeek() == DayOfWeek.SATURDAY || d.getDayOfWeek() == DayOfWeek.SUNDAY) d = d.plusDays(1);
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
        return col.logicalType() == LogicalType.TIMESTAMP
                ? LocalDateTime.of(date, LocalTime.of(rng.nextInt(8, 18), rng.nextInt(60), rng.nextInt(60)))
                : date;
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

    static final class MutableRowAssignment {
        final ForeignKeyDef drivingFk;
        final Map<String, Object> drivingParentRow;
        int drivingParentOrdinal;
        long lineageUid;
        final Map<String, Object> prePopulatedValues;
        final Map<String, ColumnRuleConfig> ruleOverrides;
        final Map<String, Object> stepMetadata;

        MutableRowAssignment(ForeignKeyDef drivingFk, Map<String, Object> drivingParentRow,
                Map<String, Object> prePopulatedValues, Map<String, ColumnRuleConfig> ruleOverrides,
                Map<String, Object> stepMetadata) {
            this(drivingFk, drivingParentRow, -1, 0L, prePopulatedValues, ruleOverrides, stepMetadata);
        }

        MutableRowAssignment(ForeignKeyDef drivingFk, Map<String, Object> drivingParentRow,
                int drivingParentOrdinal, long lineageUid, Map<String, Object> prePopulatedValues,
                Map<String, ColumnRuleConfig> ruleOverrides, Map<String, Object> stepMetadata) {
            this.drivingFk = drivingFk;
            this.drivingParentRow = drivingParentRow;
            this.drivingParentOrdinal = drivingParentOrdinal;
            this.lineageUid = lineageUid;
            this.prePopulatedValues = prePopulatedValues;
            this.ruleOverrides = ruleOverrides == null ? Map.of() : ruleOverrides;
            this.stepMetadata = stepMetadata == null ? Map.of() : stepMetadata;
        }

        RowAssignment toImmutable() {
            return new RowAssignment(
                    drivingFk, drivingParentRow, drivingParentOrdinal, lineageUid,
                    prePopulatedValues.isEmpty() ? Map.of() : Map.copyOf(prePopulatedValues),
                    ruleOverrides, stepMetadata);
        }
    }
}
