package dev.sdg.core.generator;

import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.ShardConfig;
import dev.sdg.core.config.TableConfig;
import dev.sdg.core.config.TableMode;
import dev.sdg.core.planner.GenerationPlan;
import dev.sdg.core.planner.TablePlan;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.ForeignKeyDef;
import dev.sdg.core.schema.LogicalType;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.schema.TableId;

import java.util.*;

/**
 * Estimates peak heap consumption of replicated parent pools ({@link ColumnarRowPool} and
 * {@link VirtualSequencePool}) prior to {@code FACT_RANGE} or {@code ROOT_RANGE} shard execution.
 */
public final class PoolMemoryEstimator {

    public static final long MAX_REPLICATED_POOL_BYTES = 2_147_483_648L; // 2 GB

    public record PoolEstimate(TableId tableId, long estimatedBytes, long targetRows, boolean virtualSequence) {}

    public record ReplicatedPoolReport(long totalBytes, List<PoolEstimate> largestPools) {}

    private PoolMemoryEstimator() {}

    public static long estimateReplicatedPoolBytes(GenerationPlan fullPlan, ProjectConfig config) {
        if (fullPlan == null || config == null) {
            return 0L;
        }
        ShardConfig sc = config.getSharding();
        Set<TableId> replicatedIds = null;
        if (sc != null && sc.isActive()) {
            if (sc.getMode() == ShardConfig.ShardMode.COMPONENT) {
                return 0L;
            }
            replicatedIds = inferReplicatedTableIds(fullPlan, config, sc);
        }
        return estimateReplicatedPools(fullPlan, config, replicatedIds).totalBytes();
    }

    public static ReplicatedPoolReport estimateReplicatedPools(
            GenerationPlan fullPlan,
            ProjectConfig config,
            Set<TableId> replicatedTableIds
    ) {
        if (fullPlan == null || config == null) {
            return new ReplicatedPoolReport(0L, List.of());
        }
        ParentProjectionAnalyzer.ProjectionPlan projectionPlan = ParentProjectionAnalyzer.analyze(fullPlan, config);
        List<PoolEstimate> estimates = new ArrayList<>();
        long total = 0L;

        for (TablePlan tp : fullPlan.insertOrder()) {
            if (tp.mode() == TableMode.SKIP) continue;
            TableDef table = tp.table();
            TableId id = table.id();
            if (replicatedTableIds != null && !replicatedTableIds.contains(id)) {
                continue;
            }
            Set<String> retained = projectionPlan.retainedColumns(id);
            boolean hasSelfRef = !tp.selfReferencingForeignKeys().isEmpty();
            if (retained.isEmpty() && !hasSelfRef) {
                continue;
            }
            Set<String> colsToKeep = new LinkedHashSet<>(retained);
            for (ForeignKeyDef selfFk : tp.selfReferencingForeignKeys()) {
                colsToKeep.addAll(selfFk.targetColumns());
            }
            boolean virtual = VirtualSequencePool.isEligible(table, colsToKeep, hasSelfRef);
            long rows = Math.max(0L, tp.targetRows());
            long bytes;
            if (virtual) {
                bytes = 64L;
            } else {
                long rowBytes = 4L; // null-bitset overhead
                for (String colName : colsToKeep) {
                    rowBytes = saturatingAdd(rowBytes, columnWidthBytes(table.findColumn(colName).orElse(null)));
                }
                bytes = saturatingMultiply(rowBytes, rows);
            }
            total = saturatingAdd(total, bytes);
            estimates.add(new PoolEstimate(id, bytes, rows, virtual));
        }
        estimates.sort(Comparator.comparingLong(PoolEstimate::estimatedBytes).reversed());
        return new ReplicatedPoolReport(total, List.copyOf(estimates));
    }

    private static long columnWidthBytes(ColumnDef col) {
        if (col == null || col.logicalType() == null) {
            return 64L + 32L;
        }
        LogicalType lt = col.logicalType();
        return switch (lt) {
            case INTEGER, BOOLEAN -> 4L;
            case BIGINT, DOUBLE -> 8L;
            case DATE, TIME, TIMESTAMP -> 48L;
            case DECIMAL -> 64L;
            case STRING, CHAR, UUID, CLOB, JSON, XML, BINARY -> {
                int len = (col.length() != null && col.length() > 0)
                        ? col.length()
                        : (lt == LogicalType.UUID ? 36 : 32);
                yield 64L + Math.min(len, 128);
            }
            case ARRAY, STRUCT, VECTOR -> 256L;
        };
    }

    private static Set<TableId> inferReplicatedTableIds(
            GenerationPlan fullPlan, ProjectConfig config, ShardConfig sc
    ) {
        Set<TableId> replicated = new HashSet<>();
        if (sc.getMode() == ShardConfig.ShardMode.FACT_RANGE) {
            Set<TableId> parents = new HashSet<>();
            for (TablePlan tp : fullPlan.insertOrder()) {
                for (ForeignKeyDef fk : tp.activeForeignKeys()) parents.add(fk.targetTable());
                for (ForeignKeyDef fk : tp.deferredForeignKeys()) parents.add(fk.targetTable());
            }
            for (TablePlan tp : fullPlan.insertOrder()) {
                TableId id = tp.table().id();
                TableConfig tc = config.findTableConfig(id).orElse(null);
                boolean leaf = tp.mode() == TableMode.GENERATE
                        && !parents.contains(id)
                        && tp.deferredForeignKeys().isEmpty()
                        && tp.selfReferencingForeignKeys().isEmpty()
                        && isStatelessEligible(tc);
                if (!leaf) replicated.add(id);
            }
        } else if (sc.getMode() == ShardConfig.ShardMode.ROOT_RANGE && sc.getRootTable() != null) {
            TableId rootId = null;
            String needle = sc.getRootTable().trim();
            for (TablePlan tp : fullPlan.insertOrder()) {
                TableId id = tp.table().id();
                if (id.qualifiedName().equalsIgnoreCase(needle)
                        || id.sqlName().equalsIgnoreCase(needle)
                        || id.name().equalsIgnoreCase(needle)) {
                    rootId = id;
                    break;
                }
            }
            if (rootId == null) return null;
            Map<TableId, Set<TableId>> children = new HashMap<>();
            for (TablePlan tp : fullPlan.insertOrder()) {
                for (ForeignKeyDef fk : tp.activeForeignKeys()) {
                    children.computeIfAbsent(fk.targetTable(), _ -> new HashSet<>()).add(tp.table().id());
                }
            }
            Set<TableId> subgraph = new HashSet<>();
            Deque<TableId> q = new ArrayDeque<>();
            subgraph.add(rootId);
            q.add(rootId);
            while (!q.isEmpty()) {
                TableId cur = q.poll();
                for (TableId child : children.getOrDefault(cur, Set.of())) {
                    if (subgraph.add(child)) q.add(child);
                }
            }
            for (TablePlan tp : fullPlan.insertOrder()) {
                if (!subgraph.contains(tp.table().id())) {
                    replicated.add(tp.table().id());
                }
            }
        }
        return replicated;
    }

    private static boolean isStatelessEligible(TableConfig tc) {
        if (tc == null) return true;
        return tc.getScd2() == null
                && tc.getMinPerParent() == null
                && tc.getMaxPerParent() == null
                && tc.getParentCardinalityRules().isEmpty()
                && (tc.getLifecycleChain() == null || tc.getLifecycleChain().getSteps().isEmpty())
                && (tc.getStateMachine() == null || tc.getStateMachine().getStates().isEmpty())
                && tc.getSiblingSplits().isEmpty()
                && tc.getTimeSeriesDrifts().isEmpty()
                && tc.getNonOverlappingRanges().isEmpty()
                && tc.getStateAccumulators().isEmpty()
                && tc.getDagEdges().isEmpty();
    }

    private static long saturatingAdd(long a, long b) {
        if (a > Long.MAX_VALUE - b) return Long.MAX_VALUE;
        return a + b;
    }

    private static long saturatingMultiply(long a, long b) {
        if (a == 0L || b == 0L) return 0L;
        if (a > Long.MAX_VALUE / b) return Long.MAX_VALUE;
        return a * b;
    }
}
