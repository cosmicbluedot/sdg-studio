package dev.sdg.core.config;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * Stateless horizontal sharding configuration enabling linear scale-out across independent
 * CLI workers or Kubernetes {@code Indexed} Job pods with zero coordinator or cross-pod IPC.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class ShardConfig {

    public enum ShardMode {
        /** LPT bin-packs independent weakly-connected schema components across shards. */
        COMPONENT,
        /** Replicates non-leaf tables in memory and slices leaf fact tables into contiguous ranges. */
        FACT_RANGE,
        /** Modular-stride-interleaves an entity root table and its transitive descendants across shards. */
        ROOT_RANGE
    }

    public enum ShardPhase {
        /** Shard 0 emits replicated tables; every shard emits its owned sharded tables. */
        ALL,
        /** Emits only replicated reference/dimension tables (shard 0 only; other shards no-op). */
        REPLICATED,
        /** Suppresses replicated table sink output on every shard and emits only sharded tables. */
        SHARDED
    }

    private int shardIndex = 0;
    private int shardCount = 1;
    private ShardMode mode = ShardMode.COMPONENT;
    private String rootTable;
    private ShardPhase phase = ShardPhase.ALL;

    public ShardConfig() {}

    public ShardConfig(int shardIndex, int shardCount, ShardMode mode, String rootTable, ShardPhase phase) {
        this.shardIndex = shardIndex;
        this.shardCount = shardCount;
        this.mode = mode != null ? mode : ShardMode.COMPONENT;
        this.rootTable = rootTable;
        this.phase = phase != null ? phase : ShardPhase.ALL;
    }

    public boolean isActive() {
        return shardCount > 1;
    }

    public int getShardIndex() { return shardIndex; }
    public void setShardIndex(int shardIndex) { this.shardIndex = shardIndex; }
    public int getShardCount() { return shardCount; }
    public void setShardCount(int shardCount) { this.shardCount = shardCount; }
    public ShardMode getMode() { return mode == null ? ShardMode.COMPONENT : mode; }
    public void setMode(ShardMode mode) { this.mode = mode; }
    public String getRootTable() { return rootTable; }
    public void setRootTable(String rootTable) { this.rootTable = rootTable; }
    public ShardPhase getPhase() { return phase == null ? ShardPhase.ALL : phase; }
    public void setPhase(ShardPhase phase) { this.phase = phase; }
}
