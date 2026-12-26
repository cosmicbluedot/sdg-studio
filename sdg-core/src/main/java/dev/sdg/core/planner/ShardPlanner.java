package dev.sdg.core.planner;

import dev.sdg.core.config.*;
import dev.sdg.core.generator.PoolMemoryEstimator;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.ForeignKeyDef;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.schema.TableId;
import dev.sdg.core.schema.UniqueConstraintDef;

import java.util.*;

/**
 * Stateless horizontal shard planner &amp; fail-fast pre-flight validator computing each shard's
 * isolated {@link GenerationPlan} slice and per-table {@link TableShardSlice} index mapping for
 * {@link ShardConfig.ShardMode#COMPONENT}, {@link ShardConfig.ShardMode#FACT_RANGE}, and
 * Modular-Stride-Interleaved {@link ShardConfig.ShardMode#ROOT_RANGE}.
 */
public final class ShardPlanner {

    public record TableShardSlice(long globalStart, long globalStride, long localRowLimit, boolean suppressSink) {
        public static final TableShardSlice IDENTITY = new TableShardSlice(0L, 1L, -1L, false);

        public long toGlobalRowIndex(long localRowIndex) {
            return globalStart + (localRowIndex * globalStride);
        }
    }

    public record ShardPlan(GenerationPlan scopedPlan, Map<TableId, TableShardSlice> slicesByTable) {
        public TableShardSlice sliceFor(TableId tableId) {
            return slicesByTable.getOrDefault(tableId, TableShardSlice.IDENTITY);
        }
    }

    private ShardPlanner() {}

    public static ShardPlan planForShard(GenerationPlan fullPlan, ProjectConfig config) {
        ShardConfig sc = config != null ? config.getSharding() : null;
        if (sc == null || !sc.isActive()) return new ShardPlan(fullPlan, Map.of());
        int count = sc.getShardCount();
        int idx = sc.getShardIndex();
        if (count < 1) throw new IllegalArgumentException("shardCount must be >= 1 (got " + count + ")");
        if (idx < 0 || idx >= count) throw new IllegalArgumentException("shardIndex out of range: " + idx);
        if (config.getReferenceDate() == null || config.getReferenceDate().isBlank()) {
            throw new IllegalArgumentException("Horizontal sharding requires an explicit pinned referenceDate.");
        }
        return switch (sc.getMode()) {
            case COMPONENT -> planComponentMode(fullPlan, sc);
            case FACT_RANGE -> planFactRangeMode(fullPlan, config, sc);
            case ROOT_RANGE -> planRootRangeMode(fullPlan, config, sc);
        };
    }

    private static ShardPlan planComponentMode(GenerationPlan fullPlan, ShardConfig sc) {
        List<List<TablePlan>> components = fullPlan.components();
        int compCount = components.size();
        int shardCount = sc.getShardCount();
        int shardIndex = sc.getShardIndex();

        Integer[] order = new Integer[compCount];
        long[] compWeights = new long[compCount];
        for (int c = 0; c < compCount; c++) {
            order[c] = c;
            long w = 0L;
            for (TablePlan tp : components.get(c)) w += Math.max(1L, tp.targetRows());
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
                if (shardLoads[s] < shardLoads[bestShard]) bestShard = s;
            }
            shardLoads[bestShard] += compWeights[c];
            if (bestShard == shardIndex) owned[c] = true;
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
                .filter(fk -> ownedIds.contains(fk.sourceTable())).toList();
        return new ShardPlan(new GenerationPlan(ownedTables, GenerationPlan.reverseOf(ownedTables), ownedDeferred, ownedComponents), Map.of());
    }

    private static ShardPlan planFactRangeMode(GenerationPlan fullPlan, ProjectConfig config, ShardConfig sc) {
        int shardCount = sc.getShardCount();
        int shardIndex = sc.getShardIndex();
        ShardConfig.ShardPhase phase = sc.getPhase();

        Set<TableId> referencedAsParent = collectParentTables(fullPlan, config);
        Map<TableId, TableShardSlice> slices = new LinkedHashMap<>();
        List<TablePlan> activeTables = new ArrayList<>();
        Set<TableId> activeIds = new HashSet<>();
        Set<TableId> replicatedIds = new HashSet<>();
        int shardedLeafCount = 0;

        for (TablePlan tp : fullPlan.insertOrder()) {
            if (tp.mode() == TableMode.SKIP) continue;
            TableId id = tp.table().id();
            TableConfig tc = config.findTableConfig(id).orElse(null);
            boolean isEligibleLeaf = tp.mode() == TableMode.GENERATE && !referencedAsParent.contains(id)
                    && tp.deferredForeignKeys().isEmpty() && tp.selfReferencingForeignKeys().isEmpty()
                    && isStatelessRangeEligible(tc);

            if (isEligibleLeaf) {
                validateUniqueKeys(tp.table(), tc, config, List.of(), "FACT_RANGE");
                shardedLeafCount++;
                if (phase == ShardConfig.ShardPhase.REPLICATED) continue;
                long total = Math.max(0L, tp.targetRows());
                long start = (total * shardIndex) / shardCount;
                long end = (total * (shardIndex + 1L)) / shardCount;
                slices.put(id, new TableShardSlice(start, 1L, Math.max(0L, end - start), false));
                activeTables.add(tp);
                activeIds.add(id);
            } else {
                replicatedIds.add(id);
                boolean suppress = (phase == ShardConfig.ShardPhase.SHARDED) || (shardIndex != 0);
                if (phase == ShardConfig.ShardPhase.REPLICATED && shardIndex != 0) continue;
                slices.put(id, new TableShardSlice(0L, 1L, -1L, suppress));
                activeTables.add(tp);
                activeIds.add(id);
            }
        }
        if (shardedLeafCount == 0) {
            throw new IllegalArgumentException("FACT_RANGE sharding found no eligible stateless leaf fact tables. Use COMPONENT or ROOT_RANGE mode.");
        }
        validateReplicatedPoolMemory(fullPlan, config, replicatedIds, "FACT_RANGE");

        List<ForeignKeyDef> activeDeferred = fullPlan.deferredCycleUpdates().stream()
                .filter(fk -> activeIds.contains(fk.sourceTable()) && activeIds.contains(fk.targetTable())).toList();
        return new ShardPlan(new GenerationPlan(activeTables, GenerationPlan.reverseOf(activeTables), activeDeferred), slices);
    }

    private static ShardPlan planRootRangeMode(GenerationPlan fullPlan, ProjectConfig config, ShardConfig sc) {
        if (sc.getRootTable() == null || sc.getRootTable().isBlank()) {
            throw new IllegalArgumentException("ROOT_RANGE sharding requires --shard-root / rootTable to be specified.");
        }
        int shardCount = sc.getShardCount();
        int shardIndex = sc.getShardIndex();
        ShardConfig.ShardPhase phase = sc.getPhase();

        TablePlan rootPlan = findTablePlan(fullPlan, sc.getRootTable());
        if (rootPlan == null) throw new IllegalArgumentException("ROOT_RANGE root table not found in plan: " + sc.getRootTable());
        TableId rootId = rootPlan.table().id();
        TableConfig rootTc = config.findTableConfig(rootId).orElse(null);
        if (rootPlan.mode() != TableMode.GENERATE || rootPlan.targetRows() <= 0) {
            throw new IllegalArgumentException("ROOT_RANGE root table " + rootId + " must have mode GENERATE and rows > 0.");
        }
        if (!rootPlan.selfReferencingForeignKeys().isEmpty() || !rootPlan.deferredForeignKeys().isEmpty() || hasRootIncompatibleRules(rootTc)) {
            throw new IllegalArgumentException("ROOT_RANGE root table " + rootId + " has stateful or self-referencing rules incompatible with root partitioning.");
        }

        Set<TableId> shardedSubgraph = computeDescendants(fullPlan, config, rootId);
        for (ForeignKeyDef defFk : fullPlan.deferredCycleUpdates()) {
            if (shardedSubgraph.contains(defFk.sourceTable()) != shardedSubgraph.contains(defFk.targetTable())) {
                throw new IllegalArgumentException(
                        "ROOT_RANGE sharding cannot partition across deferred cycle FK " + defFk.name()
                                + " crossing replicated/sharded boundary (" + defFk.sourceTable() + " -> " + defFk.targetTable() + ").");
            }
        }

        Set<TableId> replicatedIds = new HashSet<>();
        for (TablePlan tp : fullPlan.insertOrder()) {
            if (tp.mode() == TableMode.SKIP) continue;
            TableId id = tp.table().id();
            TableConfig tc = config.findTableConfig(id).orElse(null);
            if (id.equals(rootId) || shardedSubgraph.contains(id)) {
                validateUniqueKeys(tp.table(), tc, config, validRootRangeKeys(tp, rootId, shardedSubgraph), "ROOT_RANGE");
                if (!id.equals(rootId)) validateSingleRootLineage(fullPlan, tp, tc, shardedSubgraph);
                validateStatefulRulePartitionAlignment(tp, tc, rootId, shardedSubgraph);
            } else {
                replicatedIds.add(id);
            }
        }
        validateReplicatedPoolMemory(fullPlan, config, replicatedIds, "ROOT_RANGE");

        Map<TableId, TableShardSlice> slices = new LinkedHashMap<>();
        List<TablePlan> activeTables = new ArrayList<>();
        Set<TableId> activeIds = new HashSet<>();
        for (TablePlan tp : fullPlan.insertOrder()) {
            TableId id = tp.table().id();
            if (id.equals(rootId) || shardedSubgraph.contains(id)) {
                if (phase == ShardConfig.ShardPhase.REPLICATED) continue;
                TableConfig tc = config.findTableConfig(id).orElse(null);
                long localLimit = computeRootRangeLocalLimit(fullPlan, config, tp, tc, rootId, shardIndex, shardCount);
                slices.put(id, new TableShardSlice(shardIndex, shardCount, localLimit, false));
                activeTables.add(tp);
                activeIds.add(id);
            } else {
                if (phase == ShardConfig.ShardPhase.REPLICATED && shardIndex != 0) continue;
                slices.put(id, new TableShardSlice(0L, 1L, -1L, (phase == ShardConfig.ShardPhase.SHARDED) || (shardIndex != 0)));
                activeTables.add(tp);
                activeIds.add(id);
            }
        }

        List<ForeignKeyDef> activeDeferred = fullPlan.deferredCycleUpdates().stream()
                .filter(fk -> activeIds.contains(fk.sourceTable()) && activeIds.contains(fk.targetTable())).toList();
        return new ShardPlan(new GenerationPlan(activeTables, GenerationPlan.reverseOf(activeTables), activeDeferred), slices);
    }

    private static List<Set<String>> validRootRangeKeys(TablePlan tp, TableId rootId, Set<TableId> shardedSubgraph) {
        List<Set<String>> keys = new ArrayList<>();
        if (tp.table().id().equals(rootId)) {
            if (!tp.table().primaryKeyColumns().isEmpty()) keys.add(toUpperSet(tp.table().primaryKeyColumns()));
        } else {
            for (ForeignKeyDef fk : tp.activeForeignKeys()) {
                if (shardedSubgraph.contains(fk.targetTable())) keys.add(toUpperSet(fk.sourceColumns()));
            }
        }
        return keys;
    }

    private static void validateUniqueKeys(TableDef table, TableConfig tc, ProjectConfig config, List<Set<String>> validKeySets, String mode) {
        for (UniqueConstraintDef uk : table.uniqueConstraints()) {
            if (!uk.primaryKey() && !isUniqueKeySafe(table, config, uk.columns(), validKeySets)) {
                throw new IllegalArgumentException(mode + " sharding cannot guarantee cross-shard uniqueness for UNIQUE '"
                        + uk.name() + "' on " + table.id().qualifiedName() + " (" + String.join(", ", uk.columns()) + "). Use COMPONENT sharding or SEQUENCE.");
            }
        }
        if (tc != null) {
            for (LogicalUniqueKeyConfig luk : tc.getLogicalUniqueKeys()) {
                if (luk != null && !luk.getColumns().isEmpty() && !isUniqueKeySafe(table, config, luk.getColumns(), validKeySets)) {
                    throw new IllegalArgumentException(mode + " sharding cannot guarantee cross-shard uniqueness for logicalUniqueKeys on "
                            + table.id().qualifiedName() + " (" + String.join(", ", luk.getColumns()) + "). Use COMPONENT sharding or SEQUENCE.");
                }
            }
        }
    }

    private static boolean isUniqueKeySafe(TableDef table, ProjectConfig config, List<String> cols, List<Set<String>> validKeySets) {
        if (isSequenceOrIdentityBacked(table, config, cols)) return true;
        Set<String> uUpper = toUpperSet(cols);
        for (Set<String> kSet : validKeySets) if (uUpper.containsAll(kSet)) return true;
        return false;
    }

    private static void validateSingleRootLineage(GenerationPlan fullPlan, TablePlan tp, TableConfig tc, Set<TableId> shardedSubgraph) {
        List<ForeignKeyDef> shardedFks = new ArrayList<>();
        for (ForeignKeyDef fk : tp.activeForeignKeys()) if (shardedSubgraph.contains(fk.targetTable())) shardedFks.add(fk);
        int shardedPoly = 0;
        if (tc != null) {
            for (TableConfig.PolymorphicForeignKeyConfig pfk : tc.getPolymorphicForeignKeys()) {
                for (TableConfig.PolymorphicTarget pt : pfk.getTargets().values()) {
                    TablePlan p = findTablePlan(fullPlan, pt.getTable());
                    if (p != null && shardedSubgraph.contains(p.table().id())) { shardedPoly++; break; }
                }
            }
        }
        if (shardedFks.size() + shardedPoly < 2) return;
        if (shardedPoly > 0) throw new IllegalArgumentException("ROOT_RANGE sharding does not support multi-root polymorphic FKs on " + tp.table().id().qualifiedName() + ". Use COMPONENT sharding.");
        ForeignKeyDef drivingFk = resolveDrivingFk(tp, tc != null ? tc.getParentTable() : null, null);
        if (drivingFk == null || !shardedSubgraph.contains(drivingFk.targetTable())) {
            throw new IllegalArgumentException("ROOT_RANGE table " + tp.table().id().qualifiedName() + " has multiple FKs into the sharded subgraph without a sharded driving FK. Use COMPONENT sharding.");
        }
        List<ScopedForeignKeyConfig> sfks = tc != null ? tc.getScopedForeignKeys() : List.of();
        for (ForeignKeyDef fk : shardedFks) {
            if (fk.equals(drivingFk)) continue;
            boolean scoped = sfks.stream().anyMatch(sfk -> matchesColumns(fk.sourceColumns(), sfk.getFkColumns())
                    && sfk.getMatchColumn() != null && !sfk.getMatchColumn().isBlank() && sfk.getLocalColumn() != null && !sfk.getLocalColumn().isBlank());
            if (!scoped) throw new IllegalArgumentException("ROOT_RANGE table " + tp.table().id().qualifiedName() + " has secondary sharded FK '" + fk.name() + "' without a ScopedForeignKeyConfig binding it to the driving FK's root. Use COMPONENT sharding.");
        }
    }

    private static void validateStatefulRulePartitionAlignment(TablePlan tp, TableConfig tc, TableId rootId, Set<TableId> shardedSubgraph) {
        if (tc == null) return;
        TableDef table = tp.table();
        String qName = table.id().qualifiedName();
        boolean isRoot = table.id().equals(rootId);
        Set<String> alignedCols = collectRootAlignedColumnsUpper(tp, rootId, shardedSubgraph);

        if (tc.getScd2() != null) {
            String ek = tc.getScd2().getEntityKeyColumn();
            if (ek == null || !alignedCols.contains(ek.trim().toUpperCase(Locale.ROOT))) {
                throw new IllegalArgumentException("ROOT_RANGE requires scd2.entityKeyColumn on " + qName + " to align with root " + rootId + ". Use COMPONENT sharding.");
            }
        }
        for (NonOverlappingRangeConfig nr : tc.getNonOverlappingRanges()) {
            boolean aligned = !nr.getPartitionColumns().isEmpty()
                    ? nr.getPartitionColumns().stream().anyMatch(c -> c != null && alignedCols.contains(c.trim().toUpperCase(Locale.ROOT)))
                    : (!isRoot && isShardedFk(resolveDrivingFk(tp, nr.getParentTable(), tc.getParentTable()), shardedSubgraph));
            if (!aligned) throw new IllegalArgumentException("ROOT_RANGE requires nonOverlappingRanges on " + qName + " to partition by a root-aligned key. Use COMPONENT sharding.");
        }
        for (TimeSeriesDriftConfig ts : tc.getTimeSeriesDrifts()) {
            String pb = ts.getPartitionBy() != null ? ts.getPartitionBy().trim() : "";
            ForeignKeyDef dFk = isRoot ? null : resolveDrivingFk(tp, tc.getParentTable(), null);
            boolean aligned = pb.isEmpty() ? isShardedFk(dFk, shardedSubgraph) : isPartitionRefRootAligned(tp, pb, dFk, alignedCols, shardedSubgraph);
            if (!aligned) throw new IllegalArgumentException("ROOT_RANGE requires timeSeriesDrifts partition key on " + qName + " to align with root " + rootId + ". Use COMPONENT sharding.");
        }
        if (!tc.getDagEdges().isEmpty()) {
            throw new IllegalArgumentException("ROOT_RANGE sharding does not support dagEdges on " + qName + ". Use COMPONENT sharding.");
        }
        for (LedgerAccumulatorConfig la : tc.getStateAccumulators()) {
            ForeignKeyDef dFk = isRoot ? null : resolveDrivingFk(tp, la.getParentTable(), tc.getParentTable());
            boolean aligned = !la.getPartitionColumns().isEmpty()
                    ? la.getPartitionColumns().stream().anyMatch(c -> isPartitionRefRootAligned(tp, c, dFk, alignedCols, shardedSubgraph))
                    : isShardedFk(dFk, shardedSubgraph);
            if (!aligned) throw new IllegalArgumentException("ROOT_RANGE requires stateAccumulators on " + qName + " to partition by a root-aligned key. Use COMPONENT sharding.");
        }
        for (SiblingSplitConfig sp : tc.getSiblingSplits()) {
            if (!isShardedFk(isRoot ? null : resolveDrivingFk(tp, sp.getParentTable(), tc.getParentTable()), shardedSubgraph)) {
                throw new IllegalArgumentException("ROOT_RANGE requires siblingSplits on " + qName + " to target a sharded parent table. Use COMPONENT sharding.");
            }
        }
    }

    private static boolean isPartitionRefRootAligned(TablePlan tp, String ref, ForeignKeyDef dFk, Set<String> alignedCols, Set<TableId> shardedSubgraph) {
        if (ref == null || ref.isBlank()) return false;
        String trimmed = ref.trim();
        String lower = trimmed.toLowerCase(Locale.ROOT);
        if (lower.startsWith("parent.")) return isShardedFk(dFk, shardedSubgraph) && containsIgnoreCase(dFk.targetColumns(), trimmed.substring(7).trim());
        return lower.startsWith("fk.") ? isFkDotPathRootAligned(tp, trimmed, shardedSubgraph) : alignedCols.contains(trimmed.toUpperCase(Locale.ROOT));
    }

    private static void validateReplicatedPoolMemory(GenerationPlan fullPlan, ProjectConfig config, Set<TableId> replicatedIds, String modeName) {
        PoolMemoryEstimator.ReplicatedPoolReport report = PoolMemoryEstimator.estimateReplicatedPools(fullPlan, config, replicatedIds);
        if (report.totalBytes() > PoolMemoryEstimator.MAX_REPLICATED_POOL_BYTES) {
            StringBuilder top = new StringBuilder();
            for (int i = 0; i < Math.min(3, report.largestPools().size()); i++) {
                PoolMemoryEstimator.PoolEstimate pe = report.largestPools().get(i);
                if (i > 0) top.append(", ");
                top.append(pe.tableId().qualifiedName()).append(" (~").append(pe.estimatedBytes() / (1024L * 1024L)).append(" MB)");
            }
            throw new IllegalArgumentException(modeName + " replicated parent pool memory ("
                    + (report.totalBytes() / (1024L * 1024L)) + " MB) exceeds the 2 GB limit. Largest pools: "
                    + top + ". Use COMPONENT sharding or reduce replicated columns/rows.");
        }
    }

    private static boolean isShardedFk(ForeignKeyDef fk, Set<TableId> shardedSubgraph) {
        return fk != null && shardedSubgraph.contains(fk.targetTable());
    }

    private static Set<String> collectRootAlignedColumnsUpper(TablePlan tp, TableId rootId, Set<TableId> shardedSubgraph) {
        Set<String> cols = new HashSet<>();
        if (tp.table().id().equals(rootId)) {
            for (String pk : tp.table().primaryKeyColumns()) cols.add(pk.toUpperCase(Locale.ROOT));
        } else {
            for (ForeignKeyDef fk : tp.activeForeignKeys()) {
                if (shardedSubgraph.contains(fk.targetTable())) {
                    for (String sc : fk.sourceColumns()) cols.add(sc.toUpperCase(Locale.ROOT));
                }
            }
        }
        return cols;
    }

    private static boolean isFkDotPathRootAligned(TablePlan tp, String path, Set<TableId> shardedSubgraph) {
        String rest = path.substring(3);
        int dot = rest.indexOf('.');
        if (dot <= 0 || dot >= rest.length() - 1) return false;
        String fkKey = rest.substring(0, dot);
        String targetCol = rest.substring(dot + 1);
        for (ForeignKeyDef fk : tp.activeForeignKeys()) {
            boolean match = containsIgnoreCase(fk.sourceColumns(), fkKey)
                    || fk.targetTable().name().equalsIgnoreCase(fkKey)
                    || fk.targetTable().sqlName().equalsIgnoreCase(fkKey)
                    || fk.targetTable().qualifiedName().equalsIgnoreCase(fkKey);
            if (match && shardedSubgraph.contains(fk.targetTable()) && containsIgnoreCase(fk.targetColumns(), targetCol)) return true;
        }
        return false;
    }

    private static boolean isSequenceOrIdentityBacked(TableDef table, ProjectConfig config, List<String> cols) {
        for (String colName : cols) {
            if (colName == null) continue;
            Optional<ColumnRuleConfig> rule = config.resolveColumnRule(table.id(), colName);
            if (rule.isPresent() && rule.get().getType() == GeneratorType.SEQUENCE
                    && (rule.get().getStep() == null || rule.get().getStep() != 0L)) return true;
            if (table.findColumn(colName).map(ColumnDef::identity).orElse(false)) return true;
        }
        return false;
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
                    if (child != null) parents.add(child.table().id());
                }
            }
        }
        return parents;
    }

    private static Set<TableId> computeDescendants(GenerationPlan fullPlan, ProjectConfig config, TableId rootId) {
        Map<TableId, Set<TableId>> childrenByParent = new HashMap<>();
        for (TablePlan tp : fullPlan.insertOrder()) {
            if (tp.mode() == TableMode.SKIP) continue;
            TableId childId = tp.table().id();
            for (ForeignKeyDef fk : tp.activeForeignKeys()) {
                childrenByParent.computeIfAbsent(fk.targetTable(), _ -> new LinkedHashSet<>()).add(childId);
            }
            TableConfig tc = config.findTableConfig(childId).orElse(null);
            if (tc != null) {
                for (TableConfig.PolymorphicForeignKeyConfig pfk : tc.getPolymorphicForeignKeys()) {
                    for (TableConfig.PolymorphicTarget pt : pfk.getTargets().values()) {
                        TablePlan p = findTablePlan(fullPlan, pt.getTable());
                        if (p != null) childrenByParent.computeIfAbsent(p.table().id(), _ -> new LinkedHashSet<>()).add(childId);
                    }
                }
            }
        }
        Set<TableId> visited = new LinkedHashSet<>(List.of(rootId));
        Deque<TableId> q = new ArrayDeque<>(List.of(rootId));
        while (!q.isEmpty()) {
            for (TableId child : childrenByParent.getOrDefault(q.poll(), Set.of())) {
                if (visited.add(child)) q.add(child);
            }
        }
        return visited;
    }

    private static boolean hasRootIncompatibleRules(TableConfig tc) {
        return tc != null && (tc.getMinPerParent() != null || tc.getMaxPerParent() != null
                || !tc.getParentCardinalityRules().isEmpty()
                || (tc.getLifecycleChain() != null && !tc.getLifecycleChain().getSteps().isEmpty())
                || (tc.getStateMachine() != null && !tc.getStateMachine().getStates().isEmpty())
                || !tc.getSiblingSplits().isEmpty() || !tc.getStateAccumulators().isEmpty() || !tc.getDagEdges().isEmpty());
    }

    private static boolean isParentDriven(TableConfig tc) {
        return tc != null && ((tc.getMinPerParent() != null && tc.getMaxPerParent() != null)
                || !tc.getParentCardinalityRules().isEmpty()
                || (tc.getLifecycleChain() != null && !tc.getLifecycleChain().getSteps().isEmpty())
                || (tc.getStateMachine() != null && !tc.getStateMachine().getStates().isEmpty()));
    }

    private static boolean isStatelessRangeEligible(TableConfig tc) {
        return tc == null || (tc.getScd2() == null && !isParentDriven(tc) && tc.getSiblingSplits().isEmpty()
                && tc.getTimeSeriesDrifts().isEmpty() && tc.getNonOverlappingRanges().isEmpty()
                && tc.getStateAccumulators().isEmpty() && tc.getDagEdges().isEmpty());
    }

    private static ForeignKeyDef resolveDrivingFk(TablePlan tp, String preferredParent, String fallbackParent) {
        if (tp.activeForeignKeys().isEmpty()) return null;
        String wanted = (preferredParent != null && !preferredParent.isBlank()) ? preferredParent : fallbackParent;
        if (wanted != null && !wanted.isBlank()) {
            TableId tid = TableId.parse(wanted, tp.table().id().dataSource(), tp.table().id().schema());
            for (ForeignKeyDef fk : tp.activeForeignKeys()) {
                if (fk.targetTable().equals(tid) || fk.targetTable().qualifiedName().equalsIgnoreCase(wanted)
                        || fk.targetTable().sqlName().equalsIgnoreCase(wanted) || fk.targetTable().name().equalsIgnoreCase(wanted)) return fk;
            }
        }
        return tp.activeForeignKeys().getFirst();
    }

    private static long computeRootRangeLocalLimit(
            GenerationPlan fullPlan, ProjectConfig config, TablePlan tp, TableConfig tc,
            TableId rootId, int shardIndex, int shardCount
    ) {
        if (!tp.table().id().equals(rootId) && (isParentDriven(tc) || tp.mode() != TableMode.GENERATE)) return -1L;
        long target = Math.max(0L, tp.targetRows());
        if (!tp.table().id().equals(rootId) && tc != null && !tc.getSiblingSplits().isEmpty()) {
            ForeignKeyDef driverFk = resolveDrivingFk(tp, tc.getSiblingSplits().getFirst().getParentTable(), tc.getParentTable());
            TablePlan parentTp = driverFk != null ? findTablePlan(fullPlan, driverFk.targetTable()) : null;
            TableConfig parentTc = parentTp != null ? config.findTableConfig(parentTp.table().id()).orElse(null) : null;
            if (parentTp != null && parentTp.mode() == TableMode.GENERATE && !isParentDriven(parentTc)) {
                long totalParents = Math.max(0L, parentTp.targetRows());
                if (totalParents == 0L) return 0L;
                return (shardCountSlice(totalParents, shardIndex, shardCount) * (target / totalParents))
                        + shardCountSlice(target % totalParents, shardIndex, shardCount);
            }
        }
        return shardCountSlice(target, shardIndex, shardCount);
    }

    private static long shardCountSlice(long total, int shardIndex, int shardCount) {
        return total > shardIndex ? ((total - 1L - shardIndex) / shardCount) + 1L : 0L;
    }

    private static TablePlan findTablePlan(GenerationPlan plan, TableId targetId) {
        for (TablePlan tp : plan.insertOrder()) { if (tp.table().id().equals(targetId)) return tp; }
        return null;
    }

    private static TablePlan findTablePlan(GenerationPlan plan, String rawName) {
        if (rawName == null || rawName.isBlank()) return null;
        String needle = rawName.trim();
        for (TablePlan tp : plan.insertOrder()) {
            TableId id = tp.table().id();
            if (id.qualifiedName().equalsIgnoreCase(needle) || id.sqlName().equalsIgnoreCase(needle) || id.name().equalsIgnoreCase(needle)) return tp;
        }
        return null;
    }

    private static Set<String> toUpperSet(List<String> cols) {
        Set<String> set = HashSet.newHashSet(cols.size());
        for (String c : cols) { if (c != null) set.add(c.toUpperCase(Locale.ROOT)); }
        return set;
    }

    private static boolean containsIgnoreCase(List<String> list, String target) {
        for (String item : list) { if (item != null && item.equalsIgnoreCase(target)) return true; }
        return false;
    }

    private static boolean matchesColumns(List<String> a, List<String> b) {
        if (a.size() != b.size()) return false;
        for (int i = 0; i < a.size(); i++) { if (!a.get(i).equalsIgnoreCase(b.get(i))) return false; }
        return true;
    }
}
