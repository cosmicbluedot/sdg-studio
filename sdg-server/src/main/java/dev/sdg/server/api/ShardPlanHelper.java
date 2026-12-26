package dev.sdg.server.api;

import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.ShardConfig;
import dev.sdg.core.config.ShardConfig.ShardMode;
import dev.sdg.core.config.ShardConfig.ShardPhase;
import dev.sdg.core.config.TableMode;
import dev.sdg.core.planner.DependencyPlanner;
import dev.sdg.core.planner.GenerationPlan;
import dev.sdg.core.planner.ShardPlanner;
import dev.sdg.core.planner.ShardPlanner.ShardPlan;
import dev.sdg.core.planner.ShardPlanner.TableShardSlice;
import dev.sdg.core.planner.TablePlan;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.schema.TableId;
import dev.sdg.server.api.StudioFeaturesDtos.PlanShardsRequest;
import dev.sdg.server.api.StudioFeaturesDtos.ShardAllocation;
import dev.sdg.server.api.StudioFeaturesDtos.ShardPlanResponse;

import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;

/**
 * Package-private planner helper backing {@code POST /api/v1/projects/{project}/runs/plan-shards}.
 */
final class ShardPlanHelper {

    private ShardPlanHelper() {}

    static ShardPlanResponse plan(
            SchemaModel schema,
            ProjectConfig effectiveConfig,
            PlanShardsRequest req,
            DependencyPlanner dependencyPlanner
    ) {
        ShardMode mode = req != null && req.mode() != null ? req.mode() : ShardMode.COMPONENT;
        int shardCount = req != null && req.shardCount() != null ? Math.clamp(req.shardCount(), 1, 256) : 4;
        ShardPhase phase = req != null && req.phase() != null ? req.phase() : ShardPhase.ALL;
        String rootTable = req != null && req.rootTable() != null && !req.rootTable().isBlank()
                ? req.rootTable().trim()
                : (effectiveConfig.getSharding() != null ? effectiveConfig.getSharding().getRootTable() : null);

        List<String> warnings = new ArrayList<>();
        String refDate = req != null && req.referenceDate() != null && !req.referenceDate().isBlank()
                ? req.referenceDate().trim()
                : effectiveConfig.getReferenceDate();
        if (refDate == null || refDate.isBlank()) {
            refDate = LocalDate.now(ZoneOffset.UTC).toString();
            warnings.add("Project has no pinned referenceDate; ephemerally pinned '" + refDate + "' for shard planning.");
        }

        ProjectConfig ephemeral = shallowCopyForShardPlan(effectiveConfig, refDate);
        GenerationPlan fullPlan = dependencyPlanner.plan(schema, ephemeral);

        TablePlan rootPlan = resolveRootPlan(fullPlan, rootTable);
        TableId rootTableId = rootPlan != null ? rootPlan.table().id() : null;
        long rootGlobalRows = rootPlan != null ? Math.max(1L, rootPlan.targetRows()) : 1L;

        record RawShard(int index, List<String> tables, long estRows) {}
        List<RawShard> rawShards = new ArrayList<>(shardCount);
        long totalEstimatedRows = 0L;
        long maxShardRows = 0L;

        for (int idx = 0; idx < shardCount; idx++) {
            ephemeral.setSharding(new ShardConfig(idx, shardCount, mode, rootTable, phase));
            ShardPlan sp = ShardPlanner.planForShard(fullPlan, ephemeral);
            long rootLocalRows = 0L;
            if (mode == ShardMode.ROOT_RANGE && rootTableId != null) {
                TableShardSlice rootSlice = sp.sliceFor(rootTableId);
                rootLocalRows = rootSlice.localRowLimit() >= 0L ? rootSlice.localRowLimit() : 0L;
            }
            List<String> assigned = new ArrayList<>();
            long shardRows = 0L;
            for (TablePlan tp : sp.scopedPlan().insertOrder()) {
                if (tp.mode() == TableMode.SKIP || tp.mode() == TableMode.EXISTING_DB) {
                    continue;
                }
                TableShardSlice slice = sp.sliceFor(tp.table().id());
                long est;
                if (slice.suppressSink()) {
                    est = 0L;
                } else {
                    assigned.add(tp.table().id().qualifiedName());
                    if (slice.localRowLimit() >= 0L) {
                        est = slice.localRowLimit();
                    } else if (mode == ShardMode.ROOT_RANGE && slice.globalStride() > 1L) {
                        est = Math.round(tp.targetRows() * ((double) rootLocalRows / (double) Math.max(1L, rootGlobalRows)));
                    } else {
                        est = Math.max(0L, tp.targetRows());
                    }
                }
                shardRows += Math.max(0L, est);
            }
            rawShards.add(new RawShard(idx, List.copyOf(assigned), shardRows));
            totalEstimatedRows += shardRows;
            if (shardRows > maxShardRows) {
                maxShardRows = shardRows;
            }
        }

        List<ShardAllocation> allocations = new ArrayList<>(shardCount);
        for (RawShard r : rawShards) {
            double weightPct = totalEstimatedRows == 0L
                    ? 0.0
                    : Math.round((r.estRows() * 10_000.0) / totalEstimatedRows) / 100.0;
            allocations.add(new ShardAllocation(r.index(), r.tables().size(), r.estRows(), weightPct, r.tables()));
        }

        double avg = totalEstimatedRows / (double) Math.max(1, shardCount);
        double skewRatio = (totalEstimatedRows == 0L || avg <= 0.0)
                ? 1.0
                : Math.round((maxShardRows / avg) * 1_000.0) / 1_000.0;

        String helmYaml = buildHelmValuesYaml(shardCount, mode, rootTable, phase);
        return new ShardPlanResponse(
                mode.name(),
                shardCount,
                phase.name(),
                rootTable,
                totalEstimatedRows,
                skewRatio,
                List.copyOf(allocations),
                helmYaml,
                List.copyOf(warnings)
        );
    }

    private static TablePlan resolveRootPlan(GenerationPlan fullPlan, String rootTable) {
        if (rootTable != null && !rootTable.isBlank()) {
            String target = rootTable.trim();
            for (TablePlan tp : fullPlan.insertOrder()) {
                var id = tp.table().id();
                if (id.qualifiedName().equalsIgnoreCase(target)
                        || id.sqlName().equalsIgnoreCase(target)
                        || id.name().equalsIgnoreCase(target)) {
                    return tp;
                }
            }
        }
        return fullPlan.insertOrder().isEmpty() ? null : fullPlan.insertOrder().getFirst();
    }

    private static ProjectConfig shallowCopyForShardPlan(ProjectConfig src, String refDate) {
        ProjectConfig copy = new ProjectConfig();
        copy.setSchemaVersion(src.getSchemaVersion());
        copy.setName(src.getName());
        copy.setDialect(src.getDialect());
        copy.setDefaultRows(src.getDefaultRows());
        copy.setSeed(src.getSeed());
        copy.setWorkers(src.getWorkers());
        copy.setChunkCommitSize(src.getChunkCommitSize());
        copy.setReferenceDate(refDate);
        copy.setSubsetTables(List.copyOf(src.getSubsetTables()));
        copy.setIncludeChildTables(src.isIncludeChildTables());
        copy.setTables(src.getTables());
        copy.setInvariants(src.getInvariants());
        copy.setAssertions(src.getAssertions());
        return copy;
    }

    private static String buildHelmValuesYaml(
            int shardCount,
            ShardMode mode,
            String rootTable,
            ShardPhase phase
    ) {
        String escapedRoot = rootTable != null ? "\"" + rootTable.replace("\"", "\\\"") + "\"" : "\"\"";
        return "shardedJob:\n"
                + "  enabled: true\n"
                + "  shardCount: " + shardCount + "\n"
                + "  parallelism: " + shardCount + "\n"
                + "  mode: " + mode.name() + "\n"
                + "  rootTable: " + escapedRoot + "\n"
                + "  phase: " + phase.name() + "\n"
                + "  format: sql\n"
                + "  parquetCompression: snappy\n"
                + "  parquetLogicalTypes: NATIVE_LOGICAL\n";
    }
}
