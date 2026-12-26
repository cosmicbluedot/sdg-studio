package dev.sdg.server.api;

import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.ShardConfig;
import dev.sdg.core.config.TableConfig;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.parser.DdlSchemaParser;
import dev.sdg.core.planner.DependencyPlanner;
import dev.sdg.core.schema.SchemaModel;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Deterministic Gate 2 regression test for {@link ShardPlanHelper} in {@code ROOT_RANGE}
 * + {@code REPLICATED} phase when non-descendant replicated tables exist.
 */
class Gate2ShardPlanRegressionTest {

    @Test
    void rootRangeReplicatedPhaseCountsReplicatedTableRowsOnShardZero() {
        DdlSchemaParser parser = new DdlSchemaParser();
        SchemaModel schema = parser.parse("""
                CREATE TABLE regions (
                    id INT PRIMARY KEY,
                    name VARCHAR(40) NOT NULL
                );
                CREATE TABLE customers (
                    id INT PRIMARY KEY,
                    region_id INT NOT NULL REFERENCES regions(id),
                    tier VARCHAR(20) NOT NULL
                );
                CREATE TABLE orders (
                    id INT PRIMARY KEY,
                    customer_id INT NOT NULL REFERENCES customers(id),
                    amount DECIMAL(10, 2) NOT NULL
                );
                CREATE TABLE audit_logs (
                    id INT PRIMARY KEY,
                    msg VARCHAR(50) NOT NULL
                );
                """, DialectType.POSTGRESQL);

        ProjectConfig cfg = new ProjectConfig();
        cfg.setDialect(DialectType.POSTGRESQL);
        cfg.setDefaultRows(100);
        TableConfig regionCfg = new TableConfig();
        regionCfg.setRows(25);
        cfg.getTables().put("regions", regionCfg);
        TableConfig auditCfg = new TableConfig();
        auditCfg.setRows(50);
        cfg.getTables().put("audit_logs", auditCfg);

        var req = new StudioFeaturesDtos.PlanShardsRequest(
                ShardConfig.ShardMode.ROOT_RANGE,
                4,
                "customers",
                ShardConfig.ShardPhase.REPLICATED,
                "2026-06-15",
                null
        );

        var resp = ShardPlanHelper.plan(schema, cfg, req, new DependencyPlanner());
        assertThat(resp.shards()).hasSize(4);
        assertThat(resp.shards().get(0).assignedTables())
                .containsExactlyInAnyOrder("public.regions", "public.audit_logs");
        assertThat(resp.shards().get(0).estimatedRows()).isEqualTo(75L);
        assertThat(resp.totalEstimatedRows()).isEqualTo(75L);
        assertThat(resp.shards().get(0).weightPct()).isEqualTo(100.0);
        for (int i = 1; i < 4; i++) {
            assertThat(resp.shards().get(i).estimatedRows()).isZero();
        }
    }
}
