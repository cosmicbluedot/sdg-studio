package dev.sdg.core.generator;

import dev.sdg.core.config.TableConfig;
import dev.sdg.core.planner.TablePlan;
import dev.sdg.core.schema.ForeignKeyDef;
import dev.sdg.core.schema.TableId;
import dev.sdg.core.stats.DistributionFactory;
import dev.sdg.core.stats.StatisticalFidelityMonitor;
import dev.sdg.core.stats.UnivariateDistribution;

import java.time.LocalDateTime;
import java.util.*;
import java.util.random.RandomGenerator;

/**
 * Memory-bounded streaming row-assignment source eliminating multi-gigabyte {@code List<RowAssignment>}
 * materialization on 100M+ row tables while preserving 100% bit-exact RNG draw order.
 *
 * <p>Streams in O(1) memory for independent tables and {@code minPerParent..maxPerParent} child
 * tables (Uniform, Poisson, Negative Binomial), falling back cleanly to {@link RowAssignmentPlanner}
 * for complex multi-step rules (lifecycle chains, state machines, sibling splits, Zipf parent skew,
 * or SCD2).</p>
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
    private final RandomGenerator rng;
    private int parentCursor;
    private int currentParentRemaining;
    private RowAssignmentPlanner.RowAssignment currentParentAssignment;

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
            RandomGenerator rng,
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
        this.rng = rng;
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
        boolean hasScd2 = tc.getScd2() != null;
        boolean hasSplits = !tc.getSiblingSplits().isEmpty();
        boolean hasLifecycle = tc.getLifecycleChain() != null && !tc.getLifecycleChain().getSteps().isEmpty();
        boolean hasStateMachine = tc.getStateMachine() != null && !tc.getStateMachine().getStates().isEmpty();
        boolean hasCondCard = !tc.getParentCardinalityRules().isEmpty();
        boolean hasMinMax = tc.getMinPerParent() != null && tc.getMaxPerParent() != null;
        long effectiveTarget = targetRowsOverride >= 0L ? targetRowsOverride : Math.max(0L, tp.targetRows());

        // Fast path 1: Independent UNASSIGNED table (O(1) memory, supports > Integer.MAX_VALUE via long)
        if (!hasLifecycle && !hasStateMachine && !hasCondCard && !hasMinMax
                && (!hasSplits || tp.activeForeignKeys().isEmpty())) {
            return new RowAssignmentStream(
                    Kind.UNASSIGNED_FIXED, effectiveTarget, effectiveTarget,
                    null, null, 0, 0, null, null, null, null);
        }

        // Fast path 2: Streaming minPerParent..maxPerParent (Uniform / Poisson / NegBin) with no splits/Zipf/SCD2
        if (!hasLifecycle && !hasStateMachine && !hasCondCard && hasMinMax && !hasSplits && !hasScd2
                && !"ZIPF".equalsIgnoreCase(tc.getFkDistribution())) {
            ForeignKeyDef driverFk = ParentProjectionAnalyzer.resolveDrivingFk(tp, tc);
            if (driverFk == null) {
                return new RowAssignmentStream(
                        Kind.UNASSIGNED_FIXED, effectiveTarget, effectiveTarget,
                        null, null, 0, 0, null, null, null, null);
            }
            List<Map<String, Object>> eligible = RowAssignmentPlanner.filterParentPool(
                    driverFk, tc, parentPools.getOrDefault(driverFk.targetTable(), List.of()));
            if (eligible.isEmpty()) {
                return new RowAssignmentStream(
                        Kind.UNASSIGNED_FIXED, 0L, 0L,
                        null, null, 0, 0, null, null, null, null);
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
                    driverFk, eligible, min, max, countDist, handle, rng, null);
        }

        // General path: materialize via RowAssignmentPlanner (lifecycle, state machine, sibling splits, Zipf, SCD2)
        List<RowAssignmentPlanner.RowAssignment> materialized =
                RowAssignmentPlanner.plan(tp, tc, parentPools, runReferenceTime, rng, monitor);
        return new RowAssignmentStream(
                Kind.MATERIALIZED_LIST, materialized.size(), 0L,
                null, null, 0, 0, null, null, null, materialized);
    }

    /** Returns exact upfront row count when known, or {@code -1L} when lazily streaming variable cardinality. */
    long knownTotalRows() {
        return knownTotalRows;
    }

    /** Returns underlying list if materialized (e.g. for SCD2), or {@link List#of()} if streaming. */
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
                RowAssignmentPlanner.RowAssignment out = currentParentAssignment;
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
        currentParentAssignment = null;
        currentParentRemaining = 0;
        int totalParents = eligibleParents.size();
        while (parentCursor < totalParents) {
            int p = parentCursor++;
            int count;
            if (countDist != null) {
                count = Math.clamp((int) Math.round(countDist.sample(rng)), minPerParent, maxPerParent);
                if (countHandle != null) countHandle.record(count);
            } else {
                count = (minPerParent == maxPerParent) ? minPerParent : rng.nextInt(minPerParent, maxPerParent + 1);
            }
            if (count > 0) {
                Map<String, Object> parentRow = eligibleParents.get(p);
                currentParentAssignment = new RowAssignmentPlanner.RowAssignment(
                        drivingFk, parentRow, Map.of(), Map.of(), Map.of());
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
