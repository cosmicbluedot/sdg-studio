package dev.sdg.core.generator;

import dev.sdg.core.config.TableConfig;
import dev.sdg.core.planner.TablePlan;
import dev.sdg.core.schema.ForeignKeyDef;
import dev.sdg.core.schema.TableId;
import dev.sdg.core.stats.DistributionFactory;
import dev.sdg.core.stats.HolidayCalendarBitset;
import dev.sdg.core.stats.StatisticalFidelityMonitor;
import dev.sdg.core.stats.UnivariateDistribution;

import java.time.LocalDateTime;
import java.util.*;
import java.util.random.RandomGenerator;

/**
 * Memory-bounded streaming row-assignment source eliminating multi-gigabyte {@code List<RowAssignment>}
 * materialization on 100M+ row tables while preserving 100% bit-exact per-parent {@code lineageUid}
 * determinism across {@code S=1} and {@code S=N} shards.
 */
final class RowAssignmentStream {

    private enum Kind {
        UNASSIGNED_FIXED,
        STREAMING_PARENT_CARDINALITY,
        MATERIALIZED_LIST
    }

    private final Kind kind;
    private final long knownTotalRows; // >= 0 when known upfront, -1 when streaming unknown total

    // UNASSIGNED_FIXED state
    private long unassignedRemaining;

    // STREAMING_PARENT_CARDINALITY state
    private final ForeignKeyDef drivingFk;
    private final List<Map<String, Object>> eligibleParents;
    private final int minPerParent;
    private final int maxPerParent;
    private final UnivariateDistribution countDist;
    private final StatisticalFidelityMonitor.CountCurveHandle countHandle;
    private final long tableSeed;
    private final CounterRng parentRng = new CounterRng();
    private int parentCursor;
    private int currentParentOrdinal;
    private long currentParentUid;
    private Map<String, Object> currentParentRow;
    private int currentChildSeq;
    private int currentParentRemaining;

    // MATERIALIZED_LIST state
    private final List<RowAssignmentPlanner.RowAssignment> list;
    private int listCursor;

    private RowAssignmentStream(
            Kind kind,
            long knownTotalRows,
            long unassignedRemaining,
            ForeignKeyDef drivingFk,
            List<Map<String, Object>> eligibleParents,
            int minPerParent,
            int maxPerParent,
            UnivariateDistribution countDist,
            StatisticalFidelityMonitor.CountCurveHandle countHandle,
            long tableSeed,
            List<RowAssignmentPlanner.RowAssignment> list
    ) {
        this.kind = kind;
        this.knownTotalRows = knownTotalRows;
        this.unassignedRemaining = unassignedRemaining;
        this.drivingFk = drivingFk;
        this.eligibleParents = eligibleParents;
        this.minPerParent = minPerParent;
        this.maxPerParent = maxPerParent;
        this.countDist = countDist;
        this.countHandle = countHandle;
        this.tableSeed = tableSeed;
        this.list = list;
        if (kind == Kind.STREAMING_PARENT_CARDINALITY) {
            advanceToNextParentWithRows();
        }
    }

    static RowAssignmentStream create(
            TablePlan tp,
            TableConfig tc,
            Map<TableId, List<Map<String, Object>>> parentPools,
            LocalDateTime runReferenceTime,
            RandomGenerator rng,
            StatisticalFidelityMonitor monitor,
            long targetRowsOverride
    ) {
        long fallbackSeed = TableGenerationPlanner.deriveSeed(0L, tp.table().id().canonicalKey());
        return create(tp, tc, parentPools, runReferenceTime, rng, monitor, targetRowsOverride, fallbackSeed);
    }

    static RowAssignmentStream create(
            TablePlan tp,
            TableConfig tc,
            Map<TableId, List<Map<String, Object>>> parentPools,
            LocalDateTime runReferenceTime,
            RandomGenerator rng,
            StatisticalFidelityMonitor monitor,
            long targetRowsOverride,
            long tableSeed
    ) {
        return create(tp, tc, parentPools, runReferenceTime, rng, monitor,
                targetRowsOverride, tableSeed, HolidayCalendarBitset.EMPTY);
    }

    static RowAssignmentStream create(
            TablePlan tp,
            TableConfig tc,
            Map<TableId, List<Map<String, Object>>> parentPools,
            LocalDateTime runReferenceTime,
            RandomGenerator rng,
            StatisticalFidelityMonitor monitor,
            long targetRowsOverride,
            long tableSeed,
            HolidayCalendarBitset holidayCalendar
    ) {
        boolean hasScd2 = tc.getScd2() != null;
        boolean hasSplits = !tc.getSiblingSplits().isEmpty();
        boolean hasLifecycle = tc.getLifecycleChain() != null && !tc.getLifecycleChain().getSteps().isEmpty();
        boolean hasStateMachine = tc.getStateMachine() != null && !tc.getStateMachine().getStates().isEmpty();
        boolean hasCondCard = !tc.getParentCardinalityRules().isEmpty();
        boolean hasMinMax = tc.getMinPerParent() != null && tc.getMaxPerParent() != null;
        long effectiveTarget = targetRowsOverride >= 0L ? targetRowsOverride : Math.max(0L, tp.targetRows());

        if (!hasLifecycle && !hasStateMachine && !hasCondCard && !hasMinMax
                && (!hasSplits || tp.activeForeignKeys().isEmpty())) {
            return new RowAssignmentStream(
                    Kind.UNASSIGNED_FIXED, effectiveTarget, effectiveTarget,
                    null, null, 0, 0, null, null, tableSeed, null);
        }

        if (!hasLifecycle && !hasStateMachine && !hasCondCard && hasMinMax && !hasSplits && !hasScd2
                && !"ZIPF".equalsIgnoreCase(tc.getFkDistribution())) {
            ForeignKeyDef driverFk = ParentProjectionAnalyzer.resolveDrivingFk(tp, tc);
            if (driverFk == null) {
                return new RowAssignmentStream(
                        Kind.UNASSIGNED_FIXED, effectiveTarget, effectiveTarget,
                        null, null, 0, 0, null, null, tableSeed, null);
            }
            List<Map<String, Object>> eligible = RowAssignmentPlanner.filterParentPool(
                    driverFk, tc, parentPools.getOrDefault(driverFk.targetTable(), List.of()));
            if (eligible.isEmpty()) {
                return new RowAssignmentStream(
                        Kind.UNASSIGNED_FIXED, 0L, 0L,
                        null, null, 0, 0, null, null, tableSeed, null);
            }
            int min = Math.max(0, tc.getMinPerParent());
            int max = Math.max(min, tc.getMaxPerParent());
            UnivariateDistribution countDist = DistributionFactory.buildCountDistribution(
                    min, max, tc.getCardinalityDistribution(), tc.getCardinalityMean(), tc.getCardinalityDispersion());
            StatisticalFidelityMonitor.CountCurveHandle handle = (countDist != null && monitor != null)
                    ? monitor.registerCountCurve(
                            tp.table().id().qualifiedName(),
                            "Rows per parent",
                            formatCountTarget(min, max, tc.getCardinalityDistribution(), countDist),
                            countDist)
                    : null;
            long known = (countDist == null && min == max) ? (long) eligible.size() * min : -1L;
            return new RowAssignmentStream(
                    Kind.STREAMING_PARENT_CARDINALITY, known, 0L,
                    driverFk, eligible, min, max, countDist, handle, tableSeed, null);
        }

        List<RowAssignmentPlanner.RowAssignment> materialized = RowAssignmentPlanner.plan(
                tp, tc, parentPools, runReferenceTime, rng, monitor, tableSeed, holidayCalendar, targetRowsOverride);
        return new RowAssignmentStream(
                Kind.MATERIALIZED_LIST, materialized.size(), 0L,
                null, null, 0, 0, null, null, tableSeed, materialized);
    }

    long knownTotalRows() {
        return knownTotalRows;
    }

    List<RowAssignmentPlanner.RowAssignment> materializedOrEmpty() {
        return list != null ? list : List.of();
    }

    boolean hasNext() {
        return switch (kind) {
            case UNASSIGNED_FIXED -> unassignedRemaining > 0L;
            case STREAMING_PARENT_CARDINALITY -> currentParentRemaining > 0;
            case MATERIALIZED_LIST -> listCursor < list.size();
        };
    }

    RowAssignmentPlanner.RowAssignment next() {
        return switch (kind) {
            case UNASSIGNED_FIXED -> {
                if (unassignedRemaining <= 0L) throw new NoSuchElementException();
                unassignedRemaining--;
                yield RowAssignmentPlanner.RowAssignment.UNASSIGNED;
            }
            case STREAMING_PARENT_CARDINALITY -> {
                if (currentParentRemaining <= 0) throw new NoSuchElementException();
                long childSeq = currentChildSeq++;
                long childUid = RowAssignmentPlanner.childLineageUid(currentParentUid, childSeq);
                RowAssignmentPlanner.RowAssignment out = new RowAssignmentPlanner.RowAssignment(
                        drivingFk, currentParentRow, currentParentOrdinal, childUid,
                        Map.of(), Map.of(), Map.of());
                currentParentRemaining--;
                if (currentParentRemaining == 0) {
                    advanceToNextParentWithRows();
                }
                yield out;
            }
            case MATERIALIZED_LIST -> {
                if (listCursor >= list.size()) throw new NoSuchElementException();
                yield list.get(listCursor++);
            }
        };
    }

    private void advanceToNextParentWithRows() {
        currentParentRow = null;
        currentParentRemaining = 0;
        currentChildSeq = 0;
        int totalParents = eligibleParents.size();
        while (parentCursor < totalParents) {
            int p = parentCursor++;
            long parentUid = RowAssignmentPlanner.parentLineageUid(eligibleParents, p);
            parentRng.reseed(tableSeed, parentUid, 0L, 0);
            int count;
            if (countDist != null) {
                count = Math.clamp(
                        (int) Math.round(countDist.sampleFromUniform(parentRng.nextDouble())),
                        minPerParent, maxPerParent);
                if (countHandle != null) countHandle.record(count);
            } else {
                count = (minPerParent == maxPerParent) ? minPerParent : parentRng.nextInt(minPerParent, maxPerParent + 1);
            }
            if (count > 0) {
                currentParentOrdinal = RowAssignmentPlanner.originalOrdinal(eligibleParents, p);
                currentParentUid = parentUid;
                currentParentRow = eligibleParents.get(p);
                currentParentRemaining = count;
                return;
            }
        }
    }

    private static String formatCountTarget(int min, int max, String dist, UnivariateDistribution built) {
        if (built instanceof dev.sdg.core.stats.PoissonDistribution pd) {
            return String.format(Locale.ROOT, "Poisson μ=%.2f [%d..%d]", pd.lambda(), min, max);
        }
        if (built instanceof dev.sdg.core.stats.NegativeBinomialDistribution nb) {
            return String.format(Locale.ROOT, "Neg.Bin. μ=%.2f, r=%.2f [%d..%d]", nb.meanParam(), nb.dispersion(), min, max);
        }
        return String.format(Locale.ROOT, "%s [%d..%d]", DistributionFactory.normalizeName(dist), min, max);
    }
}
