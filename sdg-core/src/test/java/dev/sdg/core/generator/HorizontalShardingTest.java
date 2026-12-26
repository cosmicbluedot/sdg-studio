package dev.sdg.core.generator;

import dev.sdg.core.benchmark.EnterpriseChaosSpec;
import dev.sdg.core.benchmark.EnterpriseChaosWorkloadBuilder;
import dev.sdg.core.config.*;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.parser.DdlSchemaParser;
import dev.sdg.core.planner.ShardPlanner;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.schema.TableId;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.math.BigDecimal;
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

    @ParameterizedTest
    @ValueSource(ints = {2, 4, 7})
    void factRangeFakerRegexCopulaAndRetryRowsAreByteIdenticalAcrossShards(int shardCount) throws Exception {
        SchemaModel schema = new DdlSchemaParser().parse("""
                CREATE TABLE app.dim_plans (
                    id INT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                    code VARCHAR(16) NOT NULL UNIQUE
                );
                CREATE TABLE app.fact_signups (
                    id BIGINT NOT NULL PRIMARY KEY,
                    plan_id INT NOT NULL REFERENCES app.dim_plans(id),
                    email VARCHAR(120) NOT NULL,
                    first_name VARCHAR(60) NOT NULL,
                    ref_code VARCHAR(24) NOT NULL,
                    score INT NOT NULL,
                    spend DECIMAL(10, 2) NOT NULL
                );
                """, DialectType.POSTGRESQL);

        ProjectConfig base = buildFakerCopulaFactConfig();
        RowSink.InMemory unsharded = new RowSink.InMemory();
        new SyntheticDataGenerator().generate(schema, base, unsharded);

        List<GeneratedRow> mergedFacts = new ArrayList<>();
        for (int s = 0; s < shardCount; s++) {
            ProjectConfig sc = buildFakerCopulaFactConfig();
            sc.setSharding(new ShardConfig(s, shardCount, ShardConfig.ShardMode.FACT_RANGE, null, ShardConfig.ShardPhase.ALL));
            RowSink.InMemory sink = new RowSink.InMemory();
            new SyntheticDataGenerator().generate(schema, sc, sink);
            mergedFacts.addAll(sink.rowsFor(TableId.of("app", "fact_signups")));
        }

        assertThat(mergedFacts).isEqualTo(unsharded.rowsFor(TableId.of("app", "fact_signups")));
    }

    @ParameterizedTest
    @ValueSource(ints = {2, 4, 7})
    void rootRangeSubtreesMatchUnshardedValueIdenticallyAcrossFakerRegexCopulaConsistencyAndRetries(int shardCount)
            throws Exception {
        SchemaModel schema = new DdlSchemaParser().parse("""
                CREATE TABLE orgs (
                    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                    name VARCHAR(40) NOT NULL
                );
                CREATE TABLE customers (
                    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                    org_id BIGINT NOT NULL REFERENCES orgs(id),
                    email VARCHAR(120) NOT NULL,
                    badge VARCHAR(20) NOT NULL
                );
                CREATE TABLE orders (
                    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                    customer_id BIGINT NOT NULL REFERENCES customers(id),
                    amount DECIMAL(10, 2) NOT NULL,
                    score INT NOT NULL
                );
                """, DialectType.POSTGRESQL);

        ProjectConfig base = buildRootRangeParityConfig();
        RowSink.InMemory unsharded = new RowSink.InMemory();
        new SyntheticDataGenerator().generate(schema, base, unsharded);

        Map<Object, List<Map<String, Object>>> expectedCustomersByOrg = groupCustomersByOrg(unsharded);
        Map<String, List<Map<String, Object>>> expectedOrdersByCustEmail = groupOrdersByCustomerEmail(unsharded);

        Map<Object, List<Map<String, Object>>> actualCustomersByOrg = new LinkedHashMap<>();
        Map<String, List<Map<String, Object>>> actualOrdersByCustEmail = new LinkedHashMap<>();
        for (int s = 0; s < shardCount; s++) {
            ProjectConfig sc = buildRootRangeParityConfig();
            sc.setSharding(new ShardConfig(s, shardCount, ShardConfig.ShardMode.ROOT_RANGE, "orgs", ShardConfig.ShardPhase.ALL));
            RowSink.InMemory sink = new RowSink.InMemory();
            new SyntheticDataGenerator().generate(schema, sc, sink);
            actualCustomersByOrg.putAll(groupCustomersByOrg(sink));
            actualOrdersByCustEmail.putAll(groupOrdersByCustomerEmail(sink));
        }

        assertThat(actualCustomersByOrg).isEqualTo(expectedCustomersByOrg);
        assertThat(actualOrdersByCustEmail).isEqualTo(expectedOrdersByCustEmail);
    }

    @Test
    void shardPlannerEnforcesUniqueFdLineageAlignmentAnd2GbMemoryGuards() {
        SyntheticDataGenerator gen = new SyntheticDataGenerator();

        // 1. Guard 1: FACT_RANGE rejects non-PK non-SEQUENCE UNIQUE on sharded leaf, allows on replicated dimension
        SchemaModel uniqueFactSchema = new DdlSchemaParser().parse("""
                CREATE TABLE dw.dim_cat (id INT PRIMARY KEY, code VARCHAR(16) NOT NULL UNIQUE);
                CREATE TABLE dw.fact_txns (id BIGINT PRIMARY KEY, cat_id INT NOT NULL REFERENCES dw.dim_cat(id), ext_ref VARCHAR(32) NOT NULL UNIQUE);
                """, DialectType.POSTGRESQL);
        ProjectConfig uniqueFactCfg = new ProjectConfig();
        uniqueFactCfg.setReferenceDate("2026-06-15");
        uniqueFactCfg.setDefaultRows(10);
        uniqueFactCfg.setSharding(new ShardConfig(0, 2, ShardConfig.ShardMode.FACT_RANGE, null, ShardConfig.ShardPhase.ALL));
        assertThatThrownBy(() -> gen.generate(uniqueFactSchema, uniqueFactCfg, new RowSink.InMemory()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("UNIQUE");

        // Guard 1b: ROOT_RANGE rejects non-root-aligned UNIQUE, allows UNIQUE(org_id, ext_ref)
        SchemaModel rootUniqueSchema = new DdlSchemaParser().parse("""
                CREATE TABLE orgs (id INT GENERATED ALWAYS AS IDENTITY PRIMARY KEY);
                CREATE TABLE users (id INT GENERATED ALWAYS AS IDENTITY PRIMARY KEY, org_id INT NOT NULL REFERENCES orgs(id), email VARCHAR(80) NOT NULL UNIQUE);
                """, DialectType.POSTGRESQL);
        ProjectConfig rootUniqueCfg = new ProjectConfig();
        rootUniqueCfg.setReferenceDate("2026-06-15");
        rootUniqueCfg.setDefaultRows(10);
        rootUniqueCfg.setSharding(new ShardConfig(0, 2, ShardConfig.ShardMode.ROOT_RANGE, "orgs", ShardConfig.ShardPhase.ALL));
        assertThatThrownBy(() -> gen.generate(rootUniqueSchema, rootUniqueCfg, new RowSink.InMemory()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("UNIQUE");

        // 2. Guard 2: ROOT_RANGE rejects unscoped multi-FK diamond, allows with ScopedForeignKeyConfig
        SchemaModel diamondSchema = new DdlSchemaParser().parse("""
                CREATE TABLE orgs (id INT GENERATED ALWAYS AS IDENTITY PRIMARY KEY);
                CREATE TABLE accounts (id INT GENERATED ALWAYS AS IDENTITY PRIMARY KEY, org_id INT NOT NULL REFERENCES orgs(id));
                CREATE TABLE transfers (
                    id INT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                    from_acct_id INT NOT NULL REFERENCES accounts(id),
                    to_acct_id INT NOT NULL REFERENCES accounts(id)
                );
                """, DialectType.POSTGRESQL);
        ProjectConfig diamondCfg = new ProjectConfig();
        diamondCfg.setReferenceDate("2026-06-15");
        diamondCfg.setDefaultRows(10);
        diamondCfg.setSharding(new ShardConfig(0, 2, ShardConfig.ShardMode.ROOT_RANGE, "orgs", ShardConfig.ShardPhase.ALL));
        assertThatThrownBy(() -> gen.generate(diamondSchema, diamondCfg, new RowSink.InMemory()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("ScopedForeignKeyConfig");

        TableConfig xferTc = new TableConfig();
        xferTc.setParentTable("accounts");
        xferTc.setScopedForeignKeys(List.of(ScopedForeignKeyConfig.of("same-org", List.of("to_acct_id"), "org_id", "fk.from_acct_id.org_id")));
        diamondCfg.getTables().put("transfers", xferTc);
        // Should pass pre-flight (note: runtime scoped FK resolution is tested separately; ShardPlanner passes)
        assertThat(ShardPlanner.planForShard(new dev.sdg.core.planner.DependencyPlanner().plan(diamondSchema, diamondCfg), diamondCfg)).isNotNull();

        // 3. Guard 3: ROOT_RANGE rejects stateful rules partitioned by replicated column
        SchemaModel hotelSchema = new DdlSchemaParser().parse("""
                CREATE TABLE rooms (id INT PRIMARY KEY);
                CREATE TABLE guests (id INT GENERATED ALWAYS AS IDENTITY PRIMARY KEY);
                CREATE TABLE bookings (
                    id INT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                    guest_id INT NOT NULL REFERENCES guests(id),
                    room_id INT NOT NULL REFERENCES rooms(id),
                    start_dt DATE NOT NULL,
                    end_dt DATE NOT NULL
                );
                """, DialectType.POSTGRESQL);
        ProjectConfig hotelCfg = new ProjectConfig();
        hotelCfg.setReferenceDate("2026-06-15");
        hotelCfg.setDefaultRows(10);
        TableConfig bookTc = new TableConfig();
        NonOverlappingRangeConfig nr = NonOverlappingRangeConfig.of("room-no-overlap", "start_dt", "end_dt", 1, 3, 1, 2);
        nr.setPartitionColumns(List.of("room_id"));
        bookTc.setNonOverlappingRanges(List.of(nr));
        hotelCfg.getTables().put("bookings", bookTc);
        hotelCfg.setSharding(new ShardConfig(0, 2, ShardConfig.ShardMode.ROOT_RANGE, "guests", ShardConfig.ShardPhase.ALL));
        assertThatThrownBy(() -> gen.generate(hotelSchema, hotelCfg, new RowSink.InMemory()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("nonOverlappingRanges");

        // 4. Guard 4: > 2 GB replicated pool guard (FACT_RANGE and ROOT_RANGE)
        SchemaModel bigPoolSchema = new DdlSchemaParser().parse("""
                CREATE TABLE dim_big (id INT PRIMARY KEY, label VARCHAR(120) NOT NULL);
                CREATE TABLE fact_small (id BIGINT PRIMARY KEY, big_id INT NOT NULL REFERENCES dim_big(id), note VARCHAR(120) NOT NULL);
                CREATE TABLE root_small (id INT GENERATED ALWAYS AS IDENTITY PRIMARY KEY);
                CREATE TABLE root_child (id INT GENERATED ALWAYS AS IDENTITY PRIMARY KEY, root_id INT NOT NULL REFERENCES root_small(id), big_id INT NOT NULL REFERENCES dim_big(id), note VARCHAR(120) NOT NULL);
                """, DialectType.POSTGRESQL);
        ProjectConfig bigPoolCfg = new ProjectConfig();
        bigPoolCfg.setReferenceDate("2026-06-15");
        TableConfig dimBigTc = new TableConfig();
        dimBigTc.setRows(20_000_000);
        TableConfig factSmallTc = new TableConfig();
        factSmallTc.setRows(100);
        ColumnRuleConfig noteRule = new ColumnRuleConfig();
        noteRule.setType(GeneratorType.COMPUTED);
        noteRule.setExpression("#parent['label']");
        factSmallTc.getColumns().put("note", noteRule);
        TableConfig rootChildTc = new TableConfig();
        rootChildTc.setRows(50);
        ColumnRuleConfig childNoteRule = new ColumnRuleConfig();
        childNoteRule.setType(GeneratorType.COMPUTED);
        childNoteRule.setExpression("#fk['big_id']['label']");
        rootChildTc.getColumns().put("note", childNoteRule);
        bigPoolCfg.getTables().put("dim_big", dimBigTc);
        bigPoolCfg.getTables().put("fact_small", factSmallTc);
        bigPoolCfg.getTables().put("root_small", new TableConfig());
        bigPoolCfg.getTables().put("root_child", rootChildTc);
        bigPoolCfg.setSharding(new ShardConfig(0, 2, ShardConfig.ShardMode.FACT_RANGE, null, ShardConfig.ShardPhase.ALL));
        assertThatThrownBy(() -> gen.generate(bigPoolSchema, bigPoolCfg, new RowSink.InMemory()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("2 GB");

        bigPoolCfg.setSharding(new ShardConfig(0, 2, ShardConfig.ShardMode.ROOT_RANGE, "root_small", ShardConfig.ShardPhase.ALL));
        assertThatThrownBy(() -> gen.generate(bigPoolSchema, bigPoolCfg, new RowSink.InMemory()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("2 GB");

        // Guard 3b: ROOT_RANGE scd2 and timeSeriesDrifts alignment checks
        SchemaModel statefulSchema = new DdlSchemaParser().parse("""
                CREATE TABLE dims (id INT PRIMARY KEY, label VARCHAR(16));
                CREATE TABLE roots (id INT GENERATED ALWAYS AS IDENTITY PRIMARY KEY, dim_id INT NOT NULL REFERENCES dims(id), val DECIMAL(10,2), eff DATE, exp DATE);
                CREATE TABLE children (id INT GENERATED ALWAYS AS IDENTITY PRIMARY KEY, root_id INT NOT NULL REFERENCES roots(id), dim_id INT NOT NULL REFERENCES dims(id), val DECIMAL(10,2), eff DATE, exp DATE);
                """, DialectType.POSTGRESQL);
        ProjectConfig badScd2 = new ProjectConfig();
        badScd2.setReferenceDate("2026-06-15");
        badScd2.setDefaultRows(10);
        TableConfig childScd2Tc = new TableConfig();
        TableConfig.Scd2Config scd2 = new TableConfig.Scd2Config();
        scd2.setEntityKeyColumn("dim_id"); // replicated dim_id -> reject
        scd2.setEffectiveDateColumn("eff");
        scd2.setExpirationDateColumn("exp");
        childScd2Tc.setScd2(scd2);
        badScd2.getTables().put("children", childScd2Tc);
        badScd2.setSharding(new ShardConfig(0, 2, ShardConfig.ShardMode.ROOT_RANGE, "roots", ShardConfig.ShardPhase.ALL));
        assertThatThrownBy(() -> gen.generate(statefulSchema, badScd2, new RowSink.InMemory()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("scd2");

        ProjectConfig badDrift = new ProjectConfig();
        badDrift.setReferenceDate("2026-06-15");
        badDrift.setDefaultRows(10);
        TableConfig rootDriftTc = new TableConfig();
        TimeSeriesDriftConfig ts = new TimeSeriesDriftConfig();
        ts.setColumn("val"); // blank partitionBy on root -> __GLOBAL__ -> reject
        rootDriftTc.setTimeSeriesDrifts(List.of(ts));
        badDrift.getTables().put("roots", rootDriftTc);
        badDrift.setSharding(new ShardConfig(0, 2, ShardConfig.ShardMode.ROOT_RANGE, "roots", ShardConfig.ShardPhase.ALL));
        assertThatThrownBy(() -> gen.generate(statefulSchema, badDrift, new RowSink.InMemory()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("timeSeriesDrifts");

        // Guard 1c: FACT_RANGE allows SEQUENCE-backed UNIQUE on leaf, rejects logicalUniqueKeys without SEQUENCE
        ProjectConfig seqFactCfg = new ProjectConfig();
        seqFactCfg.setReferenceDate("2026-06-15");
        seqFactCfg.setDefaultRows(10);
        TableConfig seqLeafTc = new TableConfig();
        ColumnRuleConfig extSeq = new ColumnRuleConfig();
        extSeq.setType(GeneratorType.SEQUENCE);
        seqLeafTc.getColumns().put("ext_ref", extSeq);
        seqFactCfg.getTables().put("dw.fact_txns", seqLeafTc);
        seqFactCfg.setSharding(new ShardConfig(0, 2, ShardConfig.ShardMode.FACT_RANGE, null, ShardConfig.ShardPhase.ALL));
        assertThat(ShardPlanner.planForShard(new dev.sdg.core.planner.DependencyPlanner().plan(uniqueFactSchema, seqFactCfg), seqFactCfg)).isNotNull();

        LogicalUniqueKeyConfig badLuk = new LogicalUniqueKeyConfig();
        badLuk.setColumns(List.of("cat_id"));
        seqLeafTc.setLogicalUniqueKeys(List.of(badLuk));
        assertThatThrownBy(() -> gen.generate(uniqueFactSchema, seqFactCfg, new RowSink.InMemory()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("logicalUniqueKeys");
    }

    @Test
    void shardPlannerAllowsAlignedStatefulRulesAndRejectsMisalignedDriftAndPolymorphicBranches() {
        SchemaModel schema = new DdlSchemaParser().parse("""
                CREATE TABLE dims (id INT PRIMARY KEY, code VARCHAR(16));
                CREATE TABLE roots (id INT GENERATED ALWAYS AS IDENTITY PRIMARY KEY, dim_id INT NOT NULL REFERENCES dims(id));
                CREATE TABLE children (
                    id INT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                    root_id INT NOT NULL REFERENCES roots(id),
                    dim_id INT NOT NULL REFERENCES dims(id),
                    email VARCHAR(80) NOT NULL,
                    val DECIMAL(10, 2) NOT NULL,
                    eff DATE NOT NULL,
                    exp DATE NOT NULL,
                    poly_type VARCHAR(16),
                    poly_id INT
                );
                """, DialectType.POSTGRESQL);

        // Aligned SCD2 + nonOverlappingRanges + timeSeriesDrifts (parent.id, fk.root_id.id, root_id) + composite UNIQUE(root_id, email)
        ProjectConfig validRootCfg = new ProjectConfig();
        validRootCfg.setReferenceDate("2026-06-15");
        validRootCfg.setDefaultRows(10);
        TableConfig childTc = new TableConfig();
        LogicalUniqueKeyConfig alignedLuk = new LogicalUniqueKeyConfig();
        alignedLuk.setColumns(List.of("root_id", "email"));
        childTc.setLogicalUniqueKeys(List.of(alignedLuk));
        TableConfig.Scd2Config scd2 = new TableConfig.Scd2Config();
        scd2.setEntityKeyColumn("root_id");
        scd2.setEffectiveDateColumn("eff");
        scd2.setExpirationDateColumn("exp");
        childTc.setScd2(scd2);
        NonOverlappingRangeConfig nrImplicit = NonOverlappingRangeConfig.of("root-nr", "eff", "exp", 1, 2, 1, 2);
        nrImplicit.setParentTable("roots");
        childTc.setNonOverlappingRanges(List.of(nrImplicit));
        TimeSeriesDriftConfig ts1 = new TimeSeriesDriftConfig();
        ts1.setColumn("val");
        ts1.setPartitionBy("parent.id");
        TimeSeriesDriftConfig ts2 = new TimeSeriesDriftConfig();
        ts2.setColumn("val");
        ts2.setPartitionBy("fk.root_id.id");
        TimeSeriesDriftConfig ts3 = new TimeSeriesDriftConfig();
        ts3.setColumn("val");
        ts3.setPartitionBy("root_id");
        TimeSeriesDriftConfig ts4 = new TimeSeriesDriftConfig();
        ts4.setColumn("val");
        childTc.setTimeSeriesDrifts(List.of(ts1, ts2, ts3, ts4));
        validRootCfg.getTables().put("children", childTc);
        validRootCfg.setSharding(new ShardConfig(0, 2, ShardConfig.ShardMode.ROOT_RANGE, "roots", ShardConfig.ShardPhase.ALL));

        var fullPlan = new dev.sdg.core.planner.DependencyPlanner().plan(schema, validRootCfg);
        assertThat(ShardPlanner.planForShard(fullPlan, validRootCfg)).isNotNull();

        // Misaligned parent.code, fk.dim_id.id, and dim_id drift partition keys fail fast
        for (String badPart : List.of("parent.code", "fk.dim_id.id", "dim_id")) {
            TimeSeriesDriftConfig badTs = new TimeSeriesDriftConfig();
            badTs.setColumn("val");
            badTs.setPartitionBy(badPart);
            childTc.setTimeSeriesDrifts(List.of(badTs));
            assertThatThrownBy(() -> ShardPlanner.planForShard(fullPlan, validRootCfg))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("timeSeriesDrifts");
        }
        childTc.setTimeSeriesDrifts(List.of());

        // Polymorphic FK into shardedSubgraph alongside active FK into shardedSubgraph fails fast
        TableConfig.PolymorphicForeignKeyConfig pfk = new TableConfig.PolymorphicForeignKeyConfig();
        pfk.setDiscriminatorColumn("poly_type");
        pfk.setTargetColumn("poly_id");
        pfk.setTargets(Map.of("R", new TableConfig.PolymorphicTarget("roots", "id")));
        childTc.setPolymorphicForeignKeys(List.of(pfk));
        assertThatThrownBy(() -> ShardPlanner.planForShard(fullPlan, validRootCfg))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("polymorphic");
    }

    private static ProjectConfig buildFakerCopulaFactConfig() {
        ProjectConfig cfg = new ProjectConfig();
        cfg.setSeed(20260801L);
        cfg.setReferenceDate("2026-06-15");
        TableConfig dim = new TableConfig();
        dim.setRows(8);
        TableConfig fact = new TableConfig();
        fact.setRows(49);
        ColumnRuleConfig idRule = new ColumnRuleConfig();
        idRule.setType(GeneratorType.SEQUENCE);
        idRule.setStart(1L);
        fact.getColumns().put("id", idRule);
        ColumnRuleConfig regRule = new ColumnRuleConfig();
        regRule.setType(GeneratorType.REGEX);
        regRule.setRegex("[A-Z]{4}-[0-9]{4}");
        fact.getColumns().put("ref_code", regRule);
        ColumnRuleConfig scoreRule = new ColumnRuleConfig();
        scoreRule.setType(GeneratorType.RANGE);
        scoreRule.setMin(BigDecimal.valueOf(300));
        scoreRule.setMax(BigDecimal.valueOf(850));
        fact.getColumns().put("score", scoreRule);
        ColumnRuleConfig spendRule = new ColumnRuleConfig();
        spendRule.setType(GeneratorType.RANGE);
        spendRule.setMin(BigDecimal.valueOf(10));
        spendRule.setMax(BigDecimal.valueOf(1000));
        fact.getColumns().put("spend", spendRule);
        LinkedColumnsConfig lc = new LinkedColumnsConfig();
        lc.setColumns(List.of("score", "spend"));
        lc.setCorrelations(List.of(new LinkedColumnsConfig.CorrelationPair("score", "spend", 0.75)));
        fact.setLinkedColumns(List.of(lc));
        RowInvariantConfig ri = new RowInvariantConfig();
        ri.setName("even_score_retry");
        ri.setExpression("#row['score'] >= 400");
        fact.setRowInvariants(List.of(ri));
        cfg.getTables().put("app.dim_plans", dim);
        cfg.getTables().put("app.fact_signups", fact);
        return cfg;
    }

    private static ProjectConfig buildRootRangeParityConfig() {
        ProjectConfig cfg = new ProjectConfig();
        cfg.setSeed(20260802L);
        cfg.setReferenceDate("2026-06-15");
        TableConfig orgs = new TableConfig();
        orgs.setRows(17);

        TableConfig custs = new TableConfig();
        custs.setMinPerParent(1);
        custs.setMaxPerParent(3);
        ColumnRuleConfig badgeRule = new ColumnRuleConfig();
        badgeRule.setType(GeneratorType.REGEX);
        badgeRule.setRegex("BDG-[0-9]{4}");
        custs.getColumns().put("badge", badgeRule);

        TableConfig orders = new TableConfig();
        orders.setMinPerParent(2);
        orders.setMaxPerParent(3);
        ColumnRuleConfig amtRule = new ColumnRuleConfig();
        amtRule.setType(GeneratorType.RANGE);
        amtRule.setMin(BigDecimal.valueOf(10));
        amtRule.setMax(BigDecimal.valueOf(500));
        orders.getColumns().put("amount", amtRule);
        ColumnRuleConfig scoreRule = new ColumnRuleConfig();
        scoreRule.setType(GeneratorType.RANGE);
        scoreRule.setMin(BigDecimal.ONE);
        scoreRule.setMax(BigDecimal.valueOf(100));
        orders.getColumns().put("score", scoreRule);
        LinkedColumnsConfig lc = new LinkedColumnsConfig();
        lc.setColumns(List.of("amount", "score"));
        lc.setWithinParentConsistency(0.6);
        lc.setCorrelations(List.of(new LinkedColumnsConfig.CorrelationPair("amount", "score", 0.7)));
        orders.setLinkedColumns(List.of(lc));
        RowInvariantConfig ri = new RowInvariantConfig();
        ri.setName("min_score_retry");
        ri.setExpression("#row['score'] >= 20");
        orders.setRowInvariants(List.of(ri));

        cfg.getTables().put("orgs", orgs);
        cfg.getTables().put("customers", custs);
        cfg.getTables().put("orders", orders);
        return cfg;
    }

    private static Map<Object, List<Map<String, Object>>> groupCustomersByOrg(RowSink.InMemory sink) {
        Map<Object, List<Map<String, Object>>> byOrg = new LinkedHashMap<>();
        for (GeneratedRow row : sink.rowsFor(TableId.of("public", "customers"))) {
            Map<String, Object> attrs = new LinkedHashMap<>();
            attrs.put("email", row.get("email"));
            attrs.put("badge", row.get("badge"));
            byOrg.computeIfAbsent(row.get("org_id"), _ -> new ArrayList<>()).add(attrs);
        }
        return byOrg;
    }

    private static Map<String, List<Map<String, Object>>> groupOrdersByCustomerEmail(RowSink.InMemory sink) {
        Map<Object, String> emailByCustId = new HashMap<>();
        for (GeneratedRow c : sink.rowsFor(TableId.of("public", "customers"))) {
            emailByCustId.put(c.get("id"), String.valueOf(c.get("email")));
        }
        Map<String, List<Map<String, Object>>> byEmail = new LinkedHashMap<>();
        for (GeneratedRow ord : sink.rowsFor(TableId.of("public", "orders"))) {
            String email = emailByCustId.get(ord.get("customer_id"));
            Map<String, Object> attrs = new LinkedHashMap<>();
            attrs.put("amount", ord.get("amount"));
            attrs.put("score", ord.get("score"));
            byEmail.computeIfAbsent(email, _ -> new ArrayList<>()).add(attrs);
        }
        return byEmail;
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
