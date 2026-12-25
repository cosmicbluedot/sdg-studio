package dev.sdg.core.generator;

import dev.sdg.core.benchmark.EnterpriseChaosSpec;
import dev.sdg.core.benchmark.EnterpriseChaosWorkloadBuilder;
import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.ShardConfig;
import dev.sdg.core.config.TableConfig;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.parser.DdlSchemaParser;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.schema.TableId;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class HorizontalShardingTest {

    private static final String HIERARCHICAL_DDL = """
            CREATE TABLE shop.products (
                id INT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                sku VARCHAR(16) NOT NULL,
                price DECIMAL(10, 2) NOT NULL
            );
            CREATE TABLE shop.orgs (
                id INT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                name VARCHAR(40) NOT NULL
            );
            CREATE TABLE shop.customers (
                id INT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                org_id INT NOT NULL REFERENCES shop.orgs(id),
                tier VARCHAR(16) NOT NULL CHECK (tier IN ('FREE', 'PRO', 'ENT'))
            );
            CREATE TABLE shop.orders (
                id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                customer_id INT NOT NULL REFERENCES shop.customers(id),
                product_id INT NOT NULL REFERENCES shop.products(id),
                amount DECIMAL(10, 2) NOT NULL
            );
            """;

    @ParameterizedTest
    @ValueSource(ints = {2, 4, 7})
    void componentShardingDisjointUnionEqualsUnshardedRun(int shardCount) throws Exception {
        EnterpriseChaosSpec.Options opts = new EnterpriseChaosSpec.Options(
                60, 4, 8_000L, DialectType.POSTGRESQL, 20260401L, true);
        EnterpriseChaosSpec.Workload base = EnterpriseChaosWorkloadBuilder.build(opts);
        base.config().setReferenceDate("2026-06-15");
        base.config().setWorkers(1);

        RowSink.InMemory unshardedSink = new RowSink.InMemory();
        QualityReport unshardedReport = new SyntheticDataGenerator().generate(base.schema(), base.config(), unshardedSink);

        Map<TableId, List<GeneratedRow>> mergedRows = new LinkedHashMap<>();
        long mergedTotal = 0L;
        for (int s = 0; s < shardCount; s++) {
            EnterpriseChaosSpec.Workload shardW = EnterpriseChaosWorkloadBuilder.build(opts);
            shardW.config().setReferenceDate("2026-06-15");
            shardW.config().setWorkers(1);
            shardW.config().setSharding(new ShardConfig(s, shardCount, ShardConfig.ShardMode.COMPONENT, null, ShardConfig.ShardPhase.ALL));
            RowSink.InMemory shardSink = new RowSink.InMemory();
            QualityReport qr = new SyntheticDataGenerator().generate(shardW.schema(), shardW.config(), shardSink);
            assertThat(qr.allAssertionsPassed()).isTrue();
            mergedTotal += qr.totalRowsGenerated();
            for (Map.Entry<TableId, List<GeneratedRow>> e : shardSink.allRows().entrySet()) {
                assertThat(mergedRows.containsKey(e.getKey()))
                        .as("Table %s must belong to exactly one shard", e.getKey())
                        .isFalse();
                mergedRows.put(e.getKey(), e.getValue());
            }
        }

        assertThat(mergedTotal).isEqualTo(unshardedReport.totalRowsGenerated());
        assertThat(mergedRows.keySet()).containsExactlyInAnyOrderElementsOf(unshardedSink.allRows().keySet());
        for (TableId tid : unshardedSink.allRows().keySet()) {
            assertThat(mergedRows.get(tid)).isEqualTo(unshardedSink.rowsFor(tid));
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {2, 4, 7})
    void factRangeShardingMatchesUnshardedBitForBitAndReplicatesDimensionsOnce(int shardCount) throws Exception {
        SchemaModel schema = new DdlSchemaParser().parse("""
                CREATE TABLE dw.dim_region (
                    id INT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                    code CHAR(3) NOT NULL
                );
                CREATE TABLE dw.fact_events (
                    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                    region_id INT NOT NULL REFERENCES dw.dim_region(id),
                    amount DECIMAL(10, 2) NOT NULL
                );
                """, DialectType.POSTGRESQL);

        ProjectConfig baseCfg = buildFactConfig();
        RowSink.InMemory unsharded = new RowSink.InMemory();
        new SyntheticDataGenerator().generate(schema, baseCfg, unsharded);

        List<GeneratedRow> mergedFacts = new ArrayList<>();
        List<GeneratedRow> mergedDims = new ArrayList<>();
        for (int s = 0; s < shardCount; s++) {
            ProjectConfig shardCfg = buildFactConfig();
            shardCfg.setSharding(new ShardConfig(s, shardCount, ShardConfig.ShardMode.FACT_RANGE, null, ShardConfig.ShardPhase.ALL));
            RowSink.InMemory shardSink = new RowSink.InMemory();
            new SyntheticDataGenerator().generate(schema, shardCfg, shardSink);
            mergedFacts.addAll(shardSink.rowsFor(TableId.of("dw", "fact_events")));
            mergedDims.addAll(shardSink.rowsFor(TableId.of("dw", "dim_region")));
        }

        assertThat(mergedDims).isEqualTo(unsharded.rowsFor(TableId.of("dw", "dim_region")));
        assertThat(mergedFacts).isEqualTo(unsharded.rowsFor(TableId.of("dw", "fact_events")));

        // Verify REPLICATED vs SHARDED phase separation
        ProjectConfig repCfg = buildFactConfig();
        repCfg.setSharding(new ShardConfig(0, shardCount, ShardConfig.ShardMode.FACT_RANGE, null, ShardConfig.ShardPhase.REPLICATED));
        RowSink.InMemory repSink = new RowSink.InMemory();
        new SyntheticDataGenerator().generate(schema, repCfg, repSink);
        assertThat(repSink.rowsFor(TableId.of("dw", "dim_region"))).hasSize(10);
        assertThat(repSink.rowsFor(TableId.of("dw", "fact_events"))).isEmpty();

        ProjectConfig shardedOnlyCfg = buildFactConfig();
        shardedOnlyCfg.setSharding(new ShardConfig(0, shardCount, ShardConfig.ShardMode.FACT_RANGE, null, ShardConfig.ShardPhase.SHARDED));
        RowSink.InMemory shardedOnlySink = new RowSink.InMemory();
        new SyntheticDataGenerator().generate(schema, shardedOnlyCfg, shardedOnlySink);
        assertThat(shardedOnlySink.rowsFor(TableId.of("dw", "dim_region"))).isEmpty();
        assertThat(shardedOnlySink.rowsFor(TableId.of("dw", "fact_events"))).isNotEmpty();
    }

    @ParameterizedTest
    @ValueSource(ints = {2, 4, 7})
    void rootRangeModularStrideInterleavingProducesBitExactRootsAndZeroDescendantCollisions(int shardCount)
            throws Exception {
        SchemaModel schema = new DdlSchemaParser().parse(HIERARCHICAL_DDL, DialectType.POSTGRESQL);

        ProjectConfig baseCfg = buildRootRangeConfig();
        RowSink.InMemory unsharded = new RowSink.InMemory();
        new SyntheticDataGenerator().generate(schema, baseCfg, unsharded);

        List<GeneratedRow> mergedProducts = new ArrayList<>();
        Map<Long, GeneratedRow> mergedOrgsByIdx = new TreeMap<>();
        Set<Object> allOrgIds = new HashSet<>();
        Set<Object> allCustomerIds = new HashSet<>();
        Set<Object> allOrderIds = new HashSet<>();
        int totalCustomers = 0;
        int totalOrders = 0;

        for (int s = 0; s < shardCount; s++) {
            ProjectConfig shardCfg = buildRootRangeConfig();
            shardCfg.setSharding(new ShardConfig(s, shardCount, ShardConfig.ShardMode.ROOT_RANGE, "shop.orgs", ShardConfig.ShardPhase.ALL));
            RowSink.InMemory shardSink = new RowSink.InMemory();
            new SyntheticDataGenerator().generate(schema, shardCfg, shardSink);

            mergedProducts.addAll(shardSink.rowsFor(TableId.of("shop", "products")));
            Set<Object> shardOrgIds = new HashSet<>();
            for (GeneratedRow org : shardSink.rowsFor(TableId.of("shop", "orgs"))) {
                assertThat(mergedOrgsByIdx.put(org.rowIndex(), org)).isNull();
                assertThat(allOrgIds.add(org.get("id"))).isTrue();
                shardOrgIds.add(org.get("id"));
            }
            Set<Object> shardCustIds = new HashSet<>();
            for (GeneratedRow cust : shardSink.rowsFor(TableId.of("shop", "customers"))) {
                totalCustomers++;
                assertThat(allCustomerIds.add(cust.get("id"))).as("Disjoint customer PK across shards").isTrue();
                assertThat(shardOrgIds).contains(cust.get("org_id"));
                shardCustIds.add(cust.get("id"));
            }
            Set<Object> productIds = new HashSet<>();
            for (GeneratedRow p : unsharded.rowsFor(TableId.of("shop", "products"))) {
                productIds.add(p.get("id"));
            }
            for (GeneratedRow ord : shardSink.rowsFor(TableId.of("shop", "orders"))) {
                totalOrders++;
                assertThat(allOrderIds.add(ord.get("id"))).as("Disjoint order PK across shards").isTrue();
                assertThat(shardCustIds).contains(ord.get("customer_id"));
                assertThat(productIds).contains(ord.get("product_id"));
            }
        }

        // Replicated products emitted once; root orgs disjoint union is 100% bit-identical to unsharded!
        assertThat(mergedProducts).isEqualTo(unsharded.rowsFor(TableId.of("shop", "products")));
        assertThat(new ArrayList<>(mergedOrgsByIdx.values())).isEqualTo(unsharded.rowsFor(TableId.of("shop", "orgs")));
        assertThat(totalCustomers).isGreaterThan(0).isEqualTo(allCustomerIds.size());
        assertThat(totalOrders).isGreaterThan(0).isEqualTo(allOrderIds.size());
    }

    @Test
    void shardingPreFlightValidatorFailsFastOnUnsafeOrInvalidConfigurations() {
        SchemaModel schema = new DdlSchemaParser().parse(HIERARCHICAL_DDL, DialectType.POSTGRESQL);
        SyntheticDataGenerator gen = new SyntheticDataGenerator();

        // 1. Missing pinned referenceDate
        ProjectConfig noRefDate = buildRootRangeConfig();
        noRefDate.setReferenceDate(null);
        noRefDate.setSharding(new ShardConfig(0, 2, ShardConfig.ShardMode.COMPONENT, null, ShardConfig.ShardPhase.ALL));
        assertThatThrownBy(() -> gen.generate(schema, noRefDate, new RowSink.InMemory()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("referenceDate");

        // 2. Out-of-range shardIndex
        ProjectConfig badIdx = buildRootRangeConfig();
        badIdx.setSharding(new ShardConfig(4, 4, ShardConfig.ShardMode.COMPONENT, null, ShardConfig.ShardPhase.ALL));
        assertThatThrownBy(() -> gen.generate(schema, badIdx, new RowSink.InMemory()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("shardIndex");

        // 3. ROOT_RANGE missing rootTable
        ProjectConfig noRoot = buildRootRangeConfig();
        noRoot.setSharding(new ShardConfig(0, 2, ShardConfig.ShardMode.ROOT_RANGE, null, ShardConfig.ShardPhase.ALL));
        assertThatThrownBy(() -> gen.generate(schema, noRoot, new RowSink.InMemory()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("rootTable");

        // 4. ROOT_RANGE unknown rootTable
        ProjectConfig unknownRoot = buildRootRangeConfig();
        unknownRoot.setSharding(new ShardConfig(0, 2, ShardConfig.ShardMode.ROOT_RANGE, "shop.missing", ShardConfig.ShardPhase.ALL));
        assertThatThrownBy(() -> gen.generate(schema, unknownRoot, new RowSink.InMemory()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("not found");
    }

    private static ProjectConfig buildFactConfig() {
        ProjectConfig cfg = new ProjectConfig();
        cfg.setSeed(2026L);
        cfg.setReferenceDate("2026-06-15");
        TableConfig dim = new TableConfig();
        dim.setRows(10);
        TableConfig fact = new TableConfig();
        fact.setRows(73);
        cfg.getTables().put("dw.dim_region", dim);
        cfg.getTables().put("dw.fact_events", fact);
        return cfg;
    }

    private static ProjectConfig buildRootRangeConfig() {
        ProjectConfig cfg = new ProjectConfig();
        cfg.setSeed(2026L);
        cfg.setReferenceDate("2026-06-15");
        TableConfig prod = new TableConfig();
        prod.setRows(15);
        TableConfig orgs = new TableConfig();
        orgs.setRows(29);
        TableConfig custs = new TableConfig();
        custs.setMinPerParent(1);
        custs.setMaxPerParent(3);
        TableConfig orders = new TableConfig();
        orders.setMinPerParent(1);
        orders.setMaxPerParent(2);
        cfg.getTables().put("shop.products", prod);
        cfg.getTables().put("shop.orgs", orgs);
        cfg.getTables().put("shop.customers", custs);
        cfg.getTables().put("shop.orders", orders);
        return cfg;
    }
}
