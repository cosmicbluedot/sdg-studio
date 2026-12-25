package dev.sdg.core.planner;

import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.ShardConfig;
import dev.sdg.core.config.TableConfig;
import dev.sdg.core.config.TableMode;
import dev.sdg.core.schema.ForeignKeyDef;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.schema.TableId;

import java.util.*;

/**
 * Stateless horizontal shard planner &amp; fail-fast pre-flight validator computing each shard's
 * isolated {@link GenerationPlan} slice and per-table {@link TableShardSlice} index mapping for
 * {@link ShardConfig.ShardMode#COMPONENT}, {@link ShardConfig.ShardMode#FACT_RANGE}, and
 * Modular-Stride-Interleaved {@link ShardConfig.ShardMode#ROOT_RANGE}.
 */
public final class ShardPlanner {

    /**
     * Per-table row-index transform for a single shard:
     * {@code globalRowIndex = globalStart + localRowIdx * globalStride}.
     */
    public record TableShardSlice(
            long globalStart,
            long globalStride,
            long localRowLimit, // >= 0 overrides independent targetRows; -1 preserves parent-driven count
            boolean suppressSink
    ) {
        public static final TableShardSlice IDENTITY = new TableShardSlice(0L, 1L, -1L, false);

        public long toGlobalRowIndex(long localRowIndex) {
            return globalStart + (localRowIndex * globalStride);
        }
    }

    public record ShardPlan(
            GenerationPlan scopedPlan,
            Map<TableId, TableShardSlice> slicesByTable
    ) {
        public TableShardSlice sliceFor(TableId tableId) {
            return slicesByTable.getOrDefault(tableId, TableShardSlice.IDENTITY);
        }
    }

    private ShardPlanner() {}

    public static ShardPlan planForShard(GenerationPlan fullPlan, ProjectConfig config) {
        ShardConfig sc = config != null ? config.getSharding() : null;
        if (sc == null || !sc.isActive()) {
            return new ShardPlan(fullPlan, Map.of());
        }
        validateUniversalPreconditions(sc, config);
        return switch (sc.getMode()) {
            case COMPONENT -> planComponentMode(fullPlan, sc);
            case FACT_RANGE -> planFactRangeMode(fullPlan, config, sc);
            case ROOT_RANGE -> planRootRangeMode(fullPlan, config, sc);
        };
    }

    private static void validateUniversalPreconditions(ShardConfig sc, ProjectConfig config) {
        int count = sc.getShardCount();
        int idx = sc.getShardIndex();
        if (count < 1) {
            throw new IllegalArgumentException("shardCount must be >= 1 (got " + count + ")");
        }
        if (idx < 0 || idx >= count) {
            throw new IllegalArgumentException(
                    "shardIndex must be in [0, " + (count - 1) + "] for shardCount=" + count + " (got " + idx + ")");
        }
        if (config.getReferenceDate() == null || config.getReferenceDate().isBlank()) {
            throw new IllegalArgumentException(
                    "Horizontal sharding requires an explicit pinned referenceDate (e.g. referenceDate: '2026-06-15') "
                            + "so all shards observe identical dates.");
        }
    }

    private static ShardPlan planComponentMode(GenerationPlan fullPlan, ShardConfig sc) {
        List<List<TablePlan>> components = fullPlan.components();
        int compCount = components.size();
        int shardCount = sc.getShardCount();
        int shardIndex = sc.getShardIndex();

        // LPT bin-packing: assign heaviest components first to least-loaded shard (deterministic tie-break)
        Integer[] order = new Integer[compCount];
        long[] compWeights = new long[compCount];
        for (int c = 0; c < compCount; c++) {
            order[c] = c;
            long w = 0L;
            for (TablePlan tp : components.get(c)) {
                w += Math.max(1L, tp.targetRows());
            }
            compWeights[c] = w;
        }
        Arrays.sort(order, (a, b) -> {
            int cmp = Long.compare(compWeights[b], compWeights[a]);
            return cmp != 0 ? cmp : Integer.compare(a, b);
        });

        long[] shardLoads = new long[shardCount];
        boolean[] owned = new boolean[compCount];
        for (int c : order) {
            int bestShard = 0;
            for (int s = 1; s < shardCount; s++) {
                if (shardLoads[s] < shardLoads[bestShard]) {
                    bestShard = s;
                }
            }
            shardLoads[bestShard] += compWeights[c];
            if (bestShard == shardIndex) {
                owned[c] = true;
            }
        }

        List<TablePlan> ownedTables = new ArrayList<>();
        List<List<TablePlan>> ownedComponents = new ArrayList<>();
        Set<TableId> ownedIds = new HashSet<>();
        for (int c = 0; c < compCount; c++) {
            if (!owned[c]) continue;
            List<TablePlan> comp = components.get(c);
            ownedComponents.add(comp);
            ownedTables.addAll(comp);
            for (TablePlan tp : comp) ownedIds.add(tp.table().id());
        }

        List<ForeignKeyDef> ownedDeferred = fullPlan.deferredCycleUpdates().stream()
                .filter(fk -> ownedIds.contains(fk.sourceTable()))
                .toList();
        GenerationPlan scoped = new GenerationPlan(
                ownedTables, GenerationPlan.reverseOf(ownedTables), ownedDeferred, ownedComponents);
        return new ShardPlan(scoped, Map.of());
    }

    private static ShardPlan planFactRangeMode(GenerationPlan fullPlan, ProjectConfig config, ShardConfig sc) {
        int shardCount = sc.getShardCount();
        int shardIndex = sc.getShardIndex();
        ShardConfig.ShardPhase phase = sc.getPhase();

        Set<TableId> referencedAsParent = collectParentTables(fullPlan, config);
        Map<TableId, TableShardSlice> slices = new LinkedHashMap<>();
        List<TablePlan> activeTables = new ArrayList<>();
        Set<TableId> activeIds = new HashSet<>();
        int shardedLeafCount = 0;

        for (TablePlan tp : fullPlan.insertOrder()) {
            TableId id = tp.table().id();
            TableConfig tc = config.findTableConfig(id).orElse(null);
            boolean isEligibleLeaf = tp.mode() == TableMode.GENERATE
                    && !referencedAsParent.contains(id)
                    && tp.deferredForeignKeys().isEmpty()
                    && tp.selfReferencingForeignKeys().isEmpty()
                    && isStatelessRangeEligible(tc);

            if (isEligibleLeaf) {
                shardedLeafCount++;
                if (phase == ShardConfig.ShardPhase.REPLICATED) {
                    continue; // Skip sharded leaf tables during replicated-only phase
                }
                long total = Math.max(0L, tp.targetRows());
                long start = (total * shardIndex) / shardCount;
                long end = (total * (shardIndex + 1L)) / shardCount;
                long localCount = Math.max(0L, end - start);
                slices.put(id, new TableShardSlice(start, 1L, localCount, false));
                activeTables.add(tp);
                activeIds.add(id);
            } else {
                // Replicated dimension/parent table: every shard generates it in memory; only shard 0 writes it
                boolean suppress = (phase == ShardConfig.ShardPhase.SHARDED) || (shardIndex != 0);
                if (phase == ShardConfig.ShardPhase.REPLICATED && shardIndex != 0) {
                    continue;
                }
                slices.put(id, new TableShardSlice(0L, 1L, -1L, suppress));
                activeTables.add(tp);
                activeIds.add(id);
            }
        }

        if (shardedLeafCount == 0) {
            throw new IllegalArgumentException(
                    "FACT_RANGE sharding found no eligible stateless leaf fact tables. "
                            + "Use COMPONENT or ROOT_RANGE mode for schemas without independent leaf fact tables.");
        }

        List<ForeignKeyDef> activeDeferred = fullPlan.deferredCycleUpdates().stream()
                .filter(fk -> activeIds.contains(fk.sourceTable()) && activeIds.contains(fk.targetTable()))
                .toList();
        GenerationPlan scoped = new GenerationPlan(
                activeTables, GenerationPlan.reverseOf(activeTables), activeDeferred);
        return new ShardPlan(scoped, slices);
    }

    private static ShardPlan planRootRangeMode(GenerationPlan fullPlan, ProjectConfig config, ShardConfig sc) {
        if (sc.getRootTable() == null || sc.getRootTable().isBlank()) {
            throw new IllegalArgumentException("ROOT_RANGE sharding requires --shard-root / rootTable to be specified.");
        }
        int shardCount = sc.getShardCount();
        int shardIndex = sc.getShardIndex();
        ShardConfig.ShardPhase phase = sc.getPhase();

        TablePlan rootPlan = findTablePlan(fullPlan, sc.getRootTable());
        if (rootPlan == null) {
            throw new IllegalArgumentException("ROOT_RANGE root table not found in plan: " + sc.getRootTable());
        }
        TableId rootId = rootPlan.table().id();
        TableConfig rootTc = config.findTableConfig(rootId).orElse(null);
        if (rootPlan.mode() != TableMode.GENERATE || rootPlan.targetRows() <= 0) {
            throw new IllegalArgumentException("ROOT_RANGE root table " + rootId + " must have mode GENERATE and rows > 0.");
        }
        if (!rootPlan.selfReferencingForeignKeys().isEmpty() || !rootPlan.deferredForeignKeys().isEmpty()
                || !isStatelessRangeEligible(rootTc)) {
            throw new IllegalArgumentException(
                    "ROOT_RANGE root table " + rootId + " has stateful or self-referencing rules incompatible with root partitioning.");
        }

        // Compute transitive descendant closure of rootTable (FKs, polymorphic FKs, rollups)
        Set<TableId> shardedSubgraph = computeDescendants(fullPlan, config, rootId);

        // Fail fast if any deferred cycle crosses the replicated/sharded boundary
        for (ForeignKeyDef defFk : fullPlan.deferredCycleUpdates()) {
            boolean srcIn = shardedSubgraph.contains(defFk.sourceTable());
            boolean tgtIn = shardedSubgraph.contains(defFk.targetTable());
            if (srcIn != tgtIn) {
                throw new IllegalArgumentException(
                        "ROOT_RANGE sharding cannot partition across deferred cycle FK " + defFk.name()
                                + " crossing replicated/sharded boundary (" + defFk.sourceTable() + " -> " + defFk.targetTable() + ").");
            }
        }

        // Validate descendant tables in shardedSubgraph are parent-driven or sliceable
        for (TablePlan tp : fullPlan.insertOrder()) {
            TableId id = tp.table().id();
            if (!shardedSubgraph.contains(id) || id.equals(rootId)) continue;
            TableConfig tc = config.findTableConfig(id).orElse(null);
            boolean parentDriven = tc != null && (
                    (tc.getMinPerParent() != null && tc.getMaxPerParent() != null)
                            || !tc.getParentCardinalityRules().isEmpty()
                            || (tc.getLifecycleChain() != null && !tc.getLifecycleChain().getSteps().isEmpty())
                            || (tc.getStateMachine() != null && !tc.getStateMachine().getStates().isEmpty()));
            if (!parentDriven && tp.mode() == TableMode.GENERATE && tp.targetRows() > 0) {
                // Independent row-count child inside root subgraph: slice its target rows evenly too
                // using modular stride so union == N and keys remain disjoint across shards.
            }
        }

        Map<TableId, TableShardSlice> slices = new LinkedHashMap<>();
        List<TablePlan> activeTables = new ArrayList<>();
        Set<TableId> activeIds = new HashSet<>();

        for (TablePlan tp : fullPlan.insertOrder()) {
            TableId id = tp.table().id();
            if (id.equals(rootId)) {
                if (phase == ShardConfig.ShardPhase.REPLICATED) continue;
                long total = tp.targetRows();
                long localCount = total > shardIndex ? ((total - 1L - shardIndex) / shardCount) + 1L : 0L;
                // Modular-stride-interleaved: globalRowIndex = localRowIdx * shardCount + shardIndex
                slices.put(id, new TableShardSlice(shardIndex, shardCount, localCount, false));
                activeTables.add(tp);
                activeIds.add(id);
            } else if (shardedSubgraph.contains(id)) {
                if (phase == ShardConfig.ShardPhase.REPLICATED) continue;
                TableConfig tc = config.findTableConfig(id).orElse(null);
                boolean parentDriven = tc != null && (
                        (tc.getMinPerParent() != null && tc.getMaxPerParent() != null)
                                || !tc.getParentCardinalityRules().isEmpty()
                                || (tc.getLifecycleChain() != null && !tc.getLifecycleChain().getSteps().isEmpty())
                                || (tc.getStateMachine() != null && !tc.getStateMachine().getStates().isEmpty()));
                long localLimit = -1L;
                if (!parentDriven && tp.mode() == TableMode.GENERATE) {
                    long total = Math.max(0L, tp.targetRows());
                    localLimit = total > shardIndex ? ((total - 1L - shardIndex) / shardCount) + 1L : 0L;
                }
                // Modular stride guarantees mathematically disjoint SEQUENCE & AUTO identity keys across all shards!
                slices.put(id, new TableShardSlice(shardIndex, shardCount, localLimit, false));
                activeTables.add(tp);
                activeIds.add(id);
            } else {
                if (phase == ShardConfig.ShardPhase.REPLICATED && shardIndex != 0) continue;
                boolean suppress = (phase == ShardConfig.ShardPhase.SHARDED) || (shardIndex != 0);
                slices.put(id, new TableShardSlice(0L, 1L, -1L, suppress));
                activeTables.add(tp);
                activeIds.add(id);
            }
        }

        List<ForeignKeyDef> activeDeferred = fullPlan.deferredCycleUpdates().stream()
                .filter(fk -> activeIds.contains(fk.sourceTable()) && activeIds.contains(fk.targetTable()))
                .toList();
        GenerationPlan scoped = new GenerationPlan(
                activeTables, GenerationPlan.reverseOf(activeTables), activeDeferred);
        return new ShardPlan(scoped, slices);
    }

    private static Set<TableId> collectParentTables(GenerationPlan fullPlan, ProjectConfig config) {
        Set<TableId> parents = new HashSet<>();
        for (TablePlan tp : fullPlan.insertOrder()) {
            for (ForeignKeyDef fk : tp.activeForeignKeys()) parents.add(fk.targetTable());
            for (ForeignKeyDef fk : tp.deferredForeignKeys()) parents.add(fk.targetTable());
            TableConfig tc = config.findTableConfig(tp.table().id()).orElse(null);
            if (tc != null) {
                for (TableConfig.PolymorphicForeignKeyConfig pfk : tc.getPolymorphicForeignKeys()) {
                    for (TableConfig.PolymorphicTarget pt : pfk.getTargets().values()) {
                        TablePlan p = findTablePlan(fullPlan, pt.getTable());
                        if (p != null) parents.add(p.table().id());
                    }
                }
                for (TableConfig.RollupRuleConfig r : tc.getRollups()) {
                    TablePlan child = findTablePlan(fullPlan, r.getChildTable());
                    if (child != null) parents.add(child.table().id()); // child feeds rollup -> not stateless leaf
                }
            }
        }
        return parents;
    }

    private static Set<TableId> computeDescendants(GenerationPlan fullPlan, ProjectConfig config, TableId rootId) {
        Map<TableId, Set<TableId>> childrenByParent = new HashMap<>();
        for (TablePlan tp : fullPlan.insertOrder()) {
            TableId childId = tp.table().id();
            for (ForeignKeyDef fk : tp.activeForeignKeys()) {
                childrenByParent.computeIfAbsent(fk.targetTable(), _ -> new LinkedHashSet<>()).add(childId);
            }
            TableConfig tc = config.findTableConfig(childId).orElse(null);
            if (tc != null) {
                for (TableConfig.PolymorphicForeignKeyConfig pfk : tc.getPolymorphicForeignKeys()) {
                    for (TableConfig.PolymorphicTarget pt : pfk.getTargets().values()) {
                        TablePlan p = findTablePlan(fullPlan, pt.getTable());
                        if (p != null) {
                            childrenByParent.computeIfAbsent(p.table().id(), _ -> new LinkedHashSet<>()).add(childId);
                        }
                    }
                }
            }
        }
        Set<TableId> visited = new LinkedHashSet<>();
        Deque<TableId> q = new ArrayDeque<>();
        visited.add(rootId);
        q.add(rootId);
        while (!q.isEmpty()) {
            TableId cur = q.poll();
            for (TableId child : childrenByParent.getOrDefault(cur, Set.of())) {
                if (visited.add(child)) q.add(child);
            }
        }
        return visited;
    }

    private static boolean isStatelessRangeEligible(TableConfig tc) {
        if (tc == null) return true;
        return tc.getScd2() == null
                && tc.getMinPerParent() == null
                && tc.getMaxPerParent() == null
                && tc.getParentCardinalityRules().isEmpty()
                && (tc.getLifecycleChain() == null || tc.getLifecycleChain().getSteps().isEmpty())
                && (tc.getStateMachine() == null || tc.getStateMachine().getStates().isEmpty())
                && tc.getSiblingSplits().isEmpty()
                && tc.getTimeSeriesDrifts().isEmpty()
                && tc.getNonOverlappingRanges().isEmpty();
    }

    private static TablePlan findTablePlan(GenerationPlan plan, String rawName) {
        if (rawName == null || rawName.isBlank()) return null;
        String needle = rawName.trim();
        for (TablePlan tp : plan.insertOrder()) {
            TableId id = tp.table().id();
            if (id.qualifiedName().equalsIgnoreCase(needle)
                    || id.sqlName().equalsIgnoreCase(needle)
                    || id.name().equalsIgnoreCase(needle)) {
                return tp;
            }
        }
        return null;
    }
}
