package dev.sdg.core.generator;

import dev.sdg.core.config.*;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.parser.DdlSchemaParser;
import dev.sdg.core.planner.DependencyPlanner;
import dev.sdg.core.planner.GenerationPlan;
import dev.sdg.core.planner.ShardPlanner;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.schema.TableId;
import dev.sdg.core.stats.ConditionalGaussianCopula;
import dev.sdg.core.stats.UniformDistribution;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.InputStream;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.lang.classfile.MethodModel;
import java.lang.classfile.attribute.CodeAttribute;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Adversarial empirical probes for v0.8.0 multi-shard parity, ShardPlanner guards,
 * C2 fast-path bytecode/retry safety, and Constructive Universal Invariant edge cases.
 */
class V08AdversarialProbeTest {

    private final DdlSchemaParser ddlParser = new DdlSchemaParser();
    private final SyntheticDataGenerator generator = new SyntheticDataGenerator();

    // =========================================================================
    // 1. Multi-Shard S=1 == S=N Parity Probes (N = 2, 4, 7)
    // =========================================================================

    @ParameterizedTest
    @ValueSource(ints = {2, 4, 7})
    void rootRangeStateMachineSubtreeParityMatchesUnsharded(int shardCount) throws Exception {
        String ddl = """
                CREATE TABLE accounts (
                    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                    tier VARCHAR(12) NOT NULL
                );
                CREATE TABLE events (
                    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                    account_id BIGINT NOT NULL REFERENCES accounts(id),
                    state VARCHAR(20) NOT NULL,
                    seq_no INT NOT NULL,
                    event_date DATE NOT NULL,
                    amount DECIMAL(10, 2) NOT NULL
                );
                """;
        SchemaModel schema = ddlParser.parse(ddl, DialectType.POSTGRESQL);

        ProjectConfig base = buildStateMachineConfig();
        RowSink.InMemory unsharded = new RowSink.InMemory();
        generator.generate(schema, base, unsharded);
        Map<Object, List<Map<String, Object>>> expected = groupChildSubtrees(unsharded, "events", "account_id",
                List.of("state", "seq_no", "event_date", "amount"));

        Map<Object, List<Map<String, Object>>> actual = new LinkedHashMap<>();
        for (int s = 0; s < shardCount; s++) {
            ProjectConfig sc = buildStateMachineConfig();
            sc.setSharding(new ShardConfig(s, shardCount, ShardConfig.ShardMode.ROOT_RANGE, "accounts", ShardConfig.ShardPhase.ALL));
            RowSink.InMemory sink = new RowSink.InMemory();
            generator.generate(schema, sc, sink);
            actual.putAll(groupChildSubtrees(sink, "events", "account_id",
                    List.of("state", "seq_no", "event_date", "amount")));
        }
        assertThat(actual).isEqualTo(expected);
    }

    @ParameterizedTest
    @ValueSource(ints = {2, 4, 7})
    void rootRangeLifecycleBoundSiblingSplitsAndFxBalancedPairsParity(int shardCount) throws Exception {
        String ddl = """
                CREATE TABLE batches (
                    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                    is_active BOOLEAN NOT NULL,
                    target_total DECIMAL(12, 2) NOT NULL
                );
                CREATE TABLE postings (
                    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                    batch_id BIGINT NOT NULL REFERENCES batches(id),
                    seq_no INT NOT NULL,
                    posted_at DATE NOT NULL,
                    entry_side VARCHAR(4),
                    base_amount DECIMAL(12, 2),
                    foreign_amount DECIMAL(14, 2),
                    fx_rate DECIMAL(12, 6),
                    currency VARCHAR(4)
                );
                """;
        SchemaModel schema = ddlParser.parse(ddl, DialectType.POSTGRESQL);

        ProjectConfig base = buildLifecycleFxSplitConfig();
        RowSink.InMemory unsharded = new RowSink.InMemory();
        generator.generate(schema, base, unsharded);
        Map<Object, List<Map<String, Object>>> expected = groupChildSubtrees(unsharded, "postings", "batch_id",
                List.of("seq_no", "posted_at", "entry_side", "base_amount", "foreign_amount", "fx_rate", "currency"));

        Map<Object, List<Map<String, Object>>> actual = new LinkedHashMap<>();
        for (int s = 0; s < shardCount; s++) {
            ProjectConfig sc = buildLifecycleFxSplitConfig();
            sc.setSharding(new ShardConfig(s, shardCount, ShardConfig.ShardMode.ROOT_RANGE, "batches", ShardConfig.ShardPhase.ALL));
            RowSink.InMemory sink = new RowSink.InMemory();
            generator.generate(schema, sc, sink);
            actual.putAll(groupChildSubtrees(sink, "postings", "batch_id",
                    List.of("seq_no", "posted_at", "entry_side", "base_amount", "foreign_amount", "fx_rate", "currency")));
        }
        assertThat(actual).isEqualTo(expected);
    }

    @ParameterizedTest
    @ValueSource(ints = {2, 4, 7})
    void rootRangeStandaloneSiblingSplitsPreservesTotalRowsAndParentTotals(int shardCount) throws Exception {
        String ddl = """
                CREATE TABLE invoices (
                    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                    total_amt DECIMAL(10, 2) NOT NULL
                );
                CREATE TABLE invoice_lines (
                    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                    invoice_id BIGINT NOT NULL REFERENCES invoices(id),
                    line_amt DECIMAL(10, 2) NOT NULL
                );
                """;
        SchemaModel schema = ddlParser.parse(ddl, DialectType.POSTGRESQL);

        ProjectConfig base = new ProjectConfig();
        base.setSchemaVersion("0.8");
        base.setSeed(20260901L);
        base.setReferenceDate("2026-06-15");
        TableConfig invTc = new TableConfig();
        invTc.setRows(10);
        ColumnRuleConfig totRule = new ColumnRuleConfig();
        totRule.setType(GeneratorType.CONSTANT);
        totRule.setConstantValue(new BigDecimal("100.00"));
        invTc.getColumns().put("total_amt", totRule);
        base.getTables().put("invoices", invTc);

        TableConfig lineTc = new TableConfig();
        lineTc.setRows(40); // Standalone siblingSplits without minPerParent/maxPerParent!
        SiblingSplitConfig split = new SiblingSplitConfig();
        split.setName("line_split");
        split.setColumn("line_amt");
        split.setTargetTotalExpression("#parent['total_amt']");
        lineTc.setSiblingSplits(List.of(split));
        base.getTables().put("invoice_lines", lineTc);

        RowSink.InMemory unsharded = new RowSink.InMemory();
        generator.generate(schema, base, unsharded);
        int expectedLineCount = unsharded.rowsFor(TableId.of("public", "invoice_lines")).size();
        assertThat(expectedLineCount).isEqualTo(40);

        int actualLineCount = 0;
        for (int s = 0; s < shardCount; s++) {
            ProjectConfig sc = new ProjectConfigLoader().parseYaml(new ProjectConfigLoader().toYaml(base));
            sc.setSharding(new ShardConfig(s, shardCount, ShardConfig.ShardMode.ROOT_RANGE, "invoices", ShardConfig.ShardPhase.ALL));
            RowSink.InMemory sink = new RowSink.InMemory();
            generator.generate(schema, sc, sink);
            actualLineCount += sink.rowsFor(TableId.of("public", "invoice_lines")).size();
        }
        assertThat(actualLineCount).isEqualTo(expectedLineCount);
    }

    @Test
    void rootRangeStandaloneSiblingSplitsPreservesParityWhenRootsNotDivisibleOrFewerThanShards() throws Exception {
        String ddl = """
                CREATE TABLE invoices (
                    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                    total_amt DECIMAL(10, 2) NOT NULL
                );
                CREATE TABLE invoice_lines (
                    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                    invoice_id BIGINT NOT NULL REFERENCES invoices(id),
                    line_amt DECIMAL(10, 2) NOT NULL
                );
                """;
        SchemaModel schema = ddlParser.parse(ddl, DialectType.POSTGRESQL);

        // Case A: roots (3) < shardCount (4), targetRows = 9 -> Shard 3 has 0 roots and must not drop rows
        ProjectConfig fewerCfg = buildStandaloneSplitConfig(3, 9);
        RowSink.InMemory unshardedA = new RowSink.InMemory();
        generator.generate(schema, fewerCfg, unshardedA);
        Map<Object, List<Map<String, Object>>> expectedA = groupChildSubtrees(
                unshardedA, "invoice_lines", "invoice_id", List.of("line_amt"));
        Map<Object, List<Map<String, Object>>> actualA = new LinkedHashMap<>();
        int totalA = 0;
        for (int s = 0; s < 4; s++) {
            ProjectConfig sc = new ProjectConfigLoader().parseYaml(new ProjectConfigLoader().toYaml(fewerCfg));
            sc.setSharding(new ShardConfig(s, 4, ShardConfig.ShardMode.ROOT_RANGE, "invoices", ShardConfig.ShardPhase.ALL));
            RowSink.InMemory sink = new RowSink.InMemory();
            generator.generate(schema, sc, sink);
            totalA += sink.rowsFor(TableId.of("public", "invoice_lines")).size();
            actualA.putAll(groupChildSubtrees(sink, "invoice_lines", "invoice_id", List.of("line_amt")));
        }
        assertThat(totalA).as("Total rows must not drop when roots < shardCount").isEqualTo(9);
        assertThat(actualA).as("Per-parent subtrees must match S=1 when roots < shardCount").isEqualTo(expectedA);

        // Case B: roots (5) not divisible by shardCount (4), targetRows = 10 -> S=1 == S=4 per-parent parity
        ProjectConfig unevenCfg = buildStandaloneSplitConfig(5, 10);
        RowSink.InMemory unshardedB = new RowSink.InMemory();
        generator.generate(schema, unevenCfg, unshardedB);
        Map<Object, List<Map<String, Object>>> expectedB = groupChildSubtrees(
                unshardedB, "invoice_lines", "invoice_id", List.of("line_amt"));
        Map<Object, List<Map<String, Object>>> actualB = new LinkedHashMap<>();
        int totalB = 0;
        for (int s = 0; s < 4; s++) {
            ProjectConfig sc = new ProjectConfigLoader().parseYaml(new ProjectConfigLoader().toYaml(unevenCfg));
            sc.setSharding(new ShardConfig(s, 4, ShardConfig.ShardMode.ROOT_RANGE, "invoices", ShardConfig.ShardPhase.ALL));
            RowSink.InMemory sink = new RowSink.InMemory();
            generator.generate(schema, sc, sink);
            totalB += sink.rowsFor(TableId.of("public", "invoice_lines")).size();
            actualB.putAll(groupChildSubtrees(sink, "invoice_lines", "invoice_id", List.of("line_amt")));
        }
        assertThat(totalB).isEqualTo(10);
        assertThat(actualB).as("Per-parent subtrees must match S=1 when roots % shardCount != 0").isEqualTo(expectedB);
    }

    private static ProjectConfig buildStandaloneSplitConfig(int roots, int lines) {
        ProjectConfig cfg = new ProjectConfig();
        cfg.setSchemaVersion("0.8");
        cfg.setSeed(20260901L);
        cfg.setReferenceDate("2026-06-15");
        TableConfig invTc = new TableConfig();
        invTc.setRows(roots);
        ColumnRuleConfig totRule = new ColumnRuleConfig();
        totRule.setType(GeneratorType.CONSTANT);
        totRule.setConstantValue(new BigDecimal("100.00"));
        invTc.getColumns().put("total_amt", totRule);
        cfg.getTables().put("invoices", invTc);

        TableConfig lineTc = new TableConfig();
        lineTc.setRows(lines);
        SiblingSplitConfig split = new SiblingSplitConfig();
        split.setName("line_split");
        split.setColumn("line_amt");
        split.setTargetTotalExpression("#parent['total_amt']");
        lineTc.setSiblingSplits(List.of(split));
        cfg.getTables().put("invoice_lines", lineTc);
        return cfg;
    }

    @ParameterizedTest
    @ValueSource(ints = {2, 4, 7})
    void rootRangeZipfCardinalitySubtreeParityMatchesUnsharded(int shardCount) throws Exception {
        String ddl = """
                CREATE TABLE orgs (
                    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY
                );
                CREATE TABLE tickets (
                    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                    org_id BIGINT NOT NULL REFERENCES orgs(id),
                    priority INT NOT NULL
                );
                """;
        SchemaModel schema = ddlParser.parse(ddl, DialectType.POSTGRESQL);

        ProjectConfig base = new ProjectConfig();
        base.setSchemaVersion("0.8");
        base.setSeed(20260902L);
        base.setReferenceDate("2026-06-15");
        TableConfig oTc = new TableConfig();
        oTc.setRows(14);
        base.getTables().put("orgs", oTc);
        TableConfig tTc = new TableConfig();
        tTc.setParentTable("orgs");
        tTc.setMinPerParent(1);
        tTc.setMaxPerParent(5);
        tTc.setFkDistribution("ZIPF");
        base.getTables().put("tickets", tTc);

        RowSink.InMemory unsharded = new RowSink.InMemory();
        generator.generate(schema, base, unsharded);
        Map<Object, List<Map<String, Object>>> expected = groupChildSubtrees(unsharded, "tickets", "org_id", List.of("priority"));

        Map<Object, List<Map<String, Object>>> actual = new LinkedHashMap<>();
        for (int s = 0; s < shardCount; s++) {
            ProjectConfig sc = new ProjectConfigLoader().parseYaml(new ProjectConfigLoader().toYaml(base));
            sc.setSharding(new ShardConfig(s, shardCount, ShardConfig.ShardMode.ROOT_RANGE, "orgs", ShardConfig.ShardPhase.ALL));
            RowSink.InMemory sink = new RowSink.InMemory();
            generator.generate(schema, sc, sink);
            actual.putAll(groupChildSubtrees(sink, "tickets", "org_id", List.of("priority")));
        }
        assertThat(actual).isEqualTo(expected);
    }

    @ParameterizedTest
    @ValueSource(ints = {2, 4, 7})
    void rootRangeAndComponentParityAcrossMultiHopScopedFkRunningBalanceTieredBracketAndHolidays(int shardCount)
            throws Exception {
        String ddl = """
                CREATE TABLE orgs (
                    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY
                );
                CREATE TABLE depts (
                    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                    org_id BIGINT NOT NULL REFERENCES orgs(id)
                );
                CREATE TABLE teams (
                    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                    dept_id BIGINT NOT NULL REFERENCES depts(id)
                );
                CREATE TABLE projects (
                    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                    org_id BIGINT NOT NULL REFERENCES orgs(id)
                );
                CREATE TABLE work_items (
                    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                    project_id BIGINT NOT NULL REFERENCES projects(id),
                    team_id BIGINT NOT NULL REFERENCES teams(id),
                    due_date DATE NOT NULL,
                    gross_amt DECIMAL(10, 2) NOT NULL,
                    fee_amt DECIMAL(10, 2) NOT NULL,
                    delta DECIMAL(10, 2) NOT NULL,
                    bal_before DECIMAL(10, 2) NOT NULL,
                    bal_after DECIMAL(10, 2) NOT NULL
                );
                """;
        SchemaModel schema = ddlParser.parse(ddl, DialectType.POSTGRESQL);

        ProjectConfig base = buildComprehensiveInvariantsConfig();
        RowSink.InMemory unsharded = new RowSink.InMemory();
        generator.generate(schema, base, unsharded);

        // COMPONENT sharding parity
        Map<TableId, List<GeneratedRow>> compMerged = new LinkedHashMap<>();
        for (int s = 0; s < shardCount; s++) {
            ProjectConfig sc = buildComprehensiveInvariantsConfig();
            sc.setSharding(new ShardConfig(s, shardCount, ShardConfig.ShardMode.COMPONENT, null, ShardConfig.ShardPhase.ALL));
            RowSink.InMemory sink = new RowSink.InMemory();
            generator.generate(schema, sc, sink);
            compMerged.putAll(sink.allRows());
        }
        assertThat(compMerged).isEqualTo(unsharded.allRows());

        // ROOT_RANGE sharding parity (grouped by root org_id via projects -> org_id!)
        Map<Object, List<Map<String, Object>>> expectedByOrg = groupWorkItemsByRootOrg(unsharded);
        Map<Object, List<Map<String, Object>>> actualByOrg = new LinkedHashMap<>();
        for (int s = 0; s < shardCount; s++) {
            ProjectConfig sc = buildComprehensiveInvariantsConfig();
            sc.setSharding(new ShardConfig(s, shardCount, ShardConfig.ShardMode.ROOT_RANGE, "orgs", ShardConfig.ShardPhase.ALL));
            RowSink.InMemory sink = new RowSink.InMemory();
            generator.generate(schema, sc, sink);
            actualByOrg.putAll(groupWorkItemsByRootOrg(sink));
        }
        assertThat(actualByOrg).isEqualTo(expectedByOrg);
    }

    @ParameterizedTest
    @ValueSource(ints = {2, 4, 7})
    void factRangeParityForTieredBracketAndHolidayCalendarBitset(int shardCount) throws Exception {
        String ddl = """
                CREATE TABLE dim_tiers (id INT GENERATED ALWAYS AS IDENTITY PRIMARY KEY);
                CREATE TABLE fact_usage (
                    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                    tier_id INT NOT NULL REFERENCES dim_tiers(id),
                    bill_date DATE NOT NULL,
                    usage_amt DECIMAL(10, 2) NOT NULL,
                    fee_amt DECIMAL(10, 2) NOT NULL
                );
                """;
        SchemaModel schema = ddlParser.parse(ddl, DialectType.POSTGRESQL);

        ProjectConfig base = buildFactTieredHolidayConfig();
        RowSink.InMemory unsharded = new RowSink.InMemory();
        generator.generate(schema, base, unsharded);

        List<GeneratedRow> merged = new ArrayList<>();
        for (int s = 0; s < shardCount; s++) {
            ProjectConfig sc = buildFactTieredHolidayConfig();
            sc.setSharding(new ShardConfig(s, shardCount, ShardConfig.ShardMode.FACT_RANGE, null, ShardConfig.ShardPhase.ALL));
            RowSink.InMemory sink = new RowSink.InMemory();
            generator.generate(schema, sc, sink);
            merged.addAll(sink.rowsFor(TableId.of("public", "fact_usage")));
        }
        assertThat(merged).isEqualTo(unsharded.rowsFor(TableId.of("public", "fact_usage")));
    }

    // =========================================================================
    // 2. ShardPlanner Guard #3 Probes (stateAccumulators & dagEdges)
    // =========================================================================

    @Test
    void shardPlannerGuard3RejectsStateAccumulatorsAndDagEdgesInFactRangeAndMisalignedInRootRange() {
        SchemaModel schema = ddlParser.parse("""
                CREATE TABLE rooms (id INT PRIMARY KEY);
                CREATE TABLE accounts (id INT GENERATED ALWAYS AS IDENTITY PRIMARY KEY);
                CREATE TABLE ledger_entries (
                    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                    account_id INT NOT NULL REFERENCES accounts(id),
                    room_id INT NOT NULL REFERENCES rooms(id),
                    delta DECIMAL(10, 2) NOT NULL,
                    bal_after DECIMAL(10, 2) NOT NULL
                );
                CREATE TABLE dag_links (
                    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                    src_id INT NOT NULL REFERENCES accounts(id),
                    dst_id INT NOT NULL REFERENCES accounts(id)
                );
                """, DialectType.POSTGRESQL);

        // 1. FACT_RANGE must NOT shard a leaf table that has stateAccumulators!
        ProjectConfig factLedgerCfg = new ProjectConfig();
        factLedgerCfg.setReferenceDate("2026-06-15");
        factLedgerCfg.setDefaultRows(10);
        TableConfig leTc = new TableConfig();
        LedgerAccumulatorConfig la = new LedgerAccumulatorConfig();
        la.setName("bal");
        la.setDeltaColumn("delta");
        la.setBalanceAfterColumn("bal_after");
        leTc.setStateAccumulators(List.of(la));
        factLedgerCfg.getTables().put("ledger_entries", leTc);
        // Disable dag_links so only ledger_entries would be considered a leaf
        TableConfig dagSkip = new TableConfig();
        dagSkip.setMode(TableMode.SKIP);
        factLedgerCfg.getTables().put("dag_links", dagSkip);
        factLedgerCfg.setSharding(new ShardConfig(0, 2, ShardConfig.ShardMode.FACT_RANGE, null, ShardConfig.ShardPhase.ALL));

        assertThatThrownBy(() -> ShardPlanner.planForShard(new DependencyPlanner().plan(schema, factLedgerCfg), factLedgerCfg))
                .as("FACT_RANGE must reject stateful stateAccumulators leaf table")
                .isInstanceOf(IllegalArgumentException.class);

        // 2. FACT_RANGE must NOT shard a leaf table that has dagEdges!
        ProjectConfig factDagCfg = new ProjectConfig();
        factDagCfg.setReferenceDate("2026-06-15");
        factDagCfg.setDefaultRows(10);
        TableConfig leSkip = new TableConfig();
        leSkip.setMode(TableMode.SKIP);
        factDagCfg.getTables().put("ledger_entries", leSkip);
        TableConfig dagTc = new TableConfig();
        DagEdgeConfig deg = new DagEdgeConfig();
        deg.setSourceColumn("src_id");
        deg.setTargetColumn("dst_id");
        dagTc.setDagEdges(List.of(deg));
        factDagCfg.getTables().put("dag_links", dagTc);
        factDagCfg.setSharding(new ShardConfig(0, 2, ShardConfig.ShardMode.FACT_RANGE, null, ShardConfig.ShardPhase.ALL));

        assertThatThrownBy(() -> ShardPlanner.planForShard(new DependencyPlanner().plan(schema, factDagCfg), factDagCfg))
                .as("FACT_RANGE must reject stateful dagEdges leaf table")
                .isInstanceOf(IllegalArgumentException.class);

        // 3. ROOT_RANGE must reject dagEdges inside shardedSubgraph (direct to COMPONENT)!
        ProjectConfig rootDagCfg = new ProjectConfig();
        rootDagCfg.setReferenceDate("2026-06-15");
        rootDagCfg.setDefaultRows(10);
        rootDagCfg.getTables().put("ledger_entries", leSkip);
        TableConfig scopedDagTc = new TableConfig();
        scopedDagTc.setParentTable("accounts");
        scopedDagTc.setDagEdges(List.of(deg));
        scopedDagTc.setScopedForeignKeys(List.of(
                ScopedForeignKeyConfig.of("same_acct", List.of("dst_id"), "id", "fk.src_id.id")));
        rootDagCfg.getTables().put("dag_links", scopedDagTc);
        rootDagCfg.setSharding(new ShardConfig(0, 2, ShardConfig.ShardMode.ROOT_RANGE, "accounts", ShardConfig.ShardPhase.ALL));

        assertThatThrownBy(() -> ShardPlanner.planForShard(new DependencyPlanner().plan(schema, rootDagCfg), rootDagCfg))
                .as("ROOT_RANGE must reject dagEdges inside shardedSubgraph")
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("dagEdges");

        // 4. ROOT_RANGE must reject stateAccumulators partitioned by a replicated column (room_id)!
        ProjectConfig rootBadLedgerCfg = new ProjectConfig();
        rootBadLedgerCfg.setReferenceDate("2026-06-15");
        rootBadLedgerCfg.setDefaultRows(10);
        rootBadLedgerCfg.getTables().put("dag_links", dagSkip);
        TableConfig badLeTc = new TableConfig();
        LedgerAccumulatorConfig badLa = new LedgerAccumulatorConfig();
        badLa.setName("room_bal");
        badLa.setDeltaColumn("delta");
        badLa.setBalanceAfterColumn("bal_after");
        badLa.setPartitionColumns(List.of("room_id")); // replicated table key!
        badLeTc.setStateAccumulators(List.of(badLa));
        rootBadLedgerCfg.getTables().put("ledger_entries", badLeTc);
        rootBadLedgerCfg.setSharding(new ShardConfig(0, 2, ShardConfig.ShardMode.ROOT_RANGE, "accounts", ShardConfig.ShardPhase.ALL));

        assertThatThrownBy(() -> ShardPlanner.planForShard(new DependencyPlanner().plan(schema, rootBadLedgerCfg), rootBadLedgerCfg))
                .as("ROOT_RANGE must reject stateAccumulators partitioned by replicated room_id")
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("stateAccumulators");
    }

    @Test
    void poolMemoryEstimatorSaturatesWithoutOverflowAndHandlesBillionRowVirtualPool() {
        SchemaModel schema = ddlParser.parse("""
                CREATE TABLE dim_virt (id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY);
                CREATE TABLE dim_wide (id INT PRIMARY KEY, payload VARCHAR(200) NOT NULL);
                CREATE TABLE fact (
                    id BIGINT PRIMARY KEY,
                    v_id BIGINT NOT NULL REFERENCES dim_virt(id),
                    w_id INT NOT NULL REFERENCES dim_wide(id),
                    note VARCHAR(200) NOT NULL
                );
                """, DialectType.POSTGRESQL);

        ProjectConfig cfg = new ProjectConfig();
        cfg.setReferenceDate("2026-06-15");
        TableConfig vTc = new TableConfig();
        vTc.setRows(1_000_000_000); // 1 billion rows -> VirtualSequencePool stays 64 bytes!
        TableConfig wTc = new TableConfig();
        wTc.setRows(100);
        TableConfig fTc = new TableConfig();
        fTc.setRows(10);
        ColumnRuleConfig noteRule = new ColumnRuleConfig();
        noteRule.setType(GeneratorType.COMPUTED);
        noteRule.setExpression("#fk['w_id']['payload']");
        fTc.getColumns().put("note", noteRule);
        cfg.getTables().put("dim_virt", vTc);
        cfg.getTables().put("dim_wide", wTc);
        cfg.getTables().put("fact", fTc);

        GenerationPlan plan = new DependencyPlanner().plan(schema, cfg);
        long bytes = PoolMemoryEstimator.estimateReplicatedPoolBytes(plan, cfg);
        assertThat(bytes).isPositive().isLessThan(100_000L);
    }

    // =========================================================================
    // 3. C2 Fast-Path Bytecode & RowStageExecutor Retry Rollback / Scoped DAG
    // =========================================================================

    @Test
    void generateStatelessRowBytecodeIsUnder200AndRetriesDoNotLeakState() throws Exception {
        byte[] classBytes;
        try (InputStream is = RowGenerationPipeline.class.getResourceAsStream("RowGenerationPipeline.class")) {
            assertThat(is).isNotNull();
            classBytes = is.readAllBytes();
        }
        ClassModel cm = ClassFile.of().parse(classBytes);
        MethodModel target = cm.methods().stream()
                .filter(m -> m.methodName().equalsString("generateStatelessRow"))
                .findFirst()
                .orElseThrow();
        int len = target.code().map(CodeAttribute.class::cast).orElseThrow().codeLength();
        assertThat(len).isLessThan(200);

        // Retry rollback check for LedgerAccumulatorEngine + IntervalSchedulePlanner
        SchemaModel schema = ddlParser.parse("""
                CREATE TABLE accts (id INT PRIMARY KEY);
                CREATE TABLE txns (
                    id INT PRIMARY KEY,
                    acct_id INT NOT NULL REFERENCES accts(id),
                    tag INT NOT NULL,
                    delta DECIMAL(10, 2) NOT NULL,
                    bal_before DECIMAL(10, 2) NOT NULL,
                    bal_after DECIMAL(10, 2) NOT NULL
                );
                """, DialectType.POSTGRESQL);
        ProjectConfig cfg = new ProjectConfig();
        cfg.setSchemaVersion("0.8");
        cfg.setSeed(31415L);
        TableConfig aTc = new TableConfig();
        aTc.setRows(2);
        cfg.getTables().put("accts", aTc);

        TableConfig tTc = new TableConfig();
        tTc.setParentTable("accts");
        tTc.setMinPerParent(10);
        tTc.setMaxPerParent(10);
        ColumnRuleConfig tagRule = new ColumnRuleConfig();
        tagRule.setType(GeneratorType.RANGE);
        tagRule.setMin(BigDecimal.ONE);
        tagRule.setMax(BigDecimal.TEN);
        tTc.getColumns().put("tag", tagRule);
        RowInvariantConfig ri = new RowInvariantConfig();
        ri.setName("tag_gt_5");
        ri.setExpression("#row['tag'] > 5");
        tTc.setRowInvariants(List.of(ri));
        LedgerAccumulatorConfig la = new LedgerAccumulatorConfig();
        la.setName("bal");
        la.setParentTable("accts");
        la.setDeltaColumn("delta");
        la.setBalanceBeforeColumn("bal_before");
        la.setBalanceAfterColumn("bal_after");
        la.setInitialBalance(new BigDecimal("100.00"));
        la.setMinBalance(BigDecimal.ZERO);
        la.setMaxBalance(new BigDecimal("500.00"));
        tTc.setStateAccumulators(List.of(la));
        cfg.getTables().put("txns", tTc);

        RowSink.InMemory sink = new RowSink.InMemory();
        generator.generate(schema, cfg, sink);

        Map<Integer, BigDecimal> prevByAcct = new HashMap<>();
        for (GeneratedRow r : sink.rowsFor(TableId.of("public", "txns"))) {
            int aid = ((Number) r.get("acct_id")).intValue();
            BigDecimal b = (BigDecimal) r.get("bal_before");
            BigDecimal d = (BigDecimal) r.get("delta");
            BigDecimal a = (BigDecimal) r.get("bal_after");
            assertThat(b).isEqualByComparingTo(prevByAcct.getOrDefault(aid, new BigDecimal("100.00")));
            assertThat(b.add(d)).isEqualByComparingTo(a);
            prevByAcct.put(aid, a);
        }
    }

    // =========================================================================
    // 4. Universal Invariant Edge Cases
    // =========================================================================

    @Test
    void dynamicDateBoundsWithNullParentQuotedCoalesceAndInvertedIntervals() throws Exception {
        // Quoted literal in COALESCE must be accepted by DynamicDateParser.isValidDateExpressionOrRef
        assertThat(DynamicDateParser.isValidDateExpressionOrRef("COALESCE(parent.closed_at, '2026-12-31')")).isTrue();

        // Inverted maxEndDateExpression (anchor > maxEndDate) with nullable vs non-nullable columns
        String ddl = """
                CREATE TABLE parents (
                    id INT PRIMARY KEY,
                    closed_at DATE
                );
                CREATE TABLE nullable_slots (
                    id INT PRIMARY KEY,
                    parent_id INT NOT NULL REFERENCES parents(id),
                    s_dt DATE,
                    e_dt DATE
                );
                CREATE TABLE non_null_slots (
                    id INT PRIMARY KEY,
                    parent_id INT NOT NULL REFERENCES parents(id),
                    s_dt DATE NOT NULL,
                    e_dt DATE NOT NULL
                );
                """;
        SchemaModel schema = ddlParser.parse(ddl, DialectType.POSTGRESQL);
        ProjectConfig cfg = new ProjectConfig();
        cfg.setSchemaVersion("0.8");
        cfg.setSeed(999L);
        cfg.setReferenceDate("2025-06-15");

        TableConfig pTc = new TableConfig();
        pTc.setRows(4);
        ColumnRuleConfig closedRule = new ColumnRuleConfig();
        closedRule.setType(GeneratorType.CONSTANT);
        closedRule.setConstantValue("2020-01-01"); // strictly BEFORE anchor 2024-01-01!
        pTc.getColumns().put("closed_at", closedRule);
        cfg.getTables().put("parents", pTc);

        for (String tbl : List.of("nullable_slots", "non_null_slots")) {
            TableConfig tc = new TableConfig();
            tc.setParentTable("parents");
            tc.setMinPerParent(2);
            tc.setMaxPerParent(2);
            NonOverlappingRangeConfig nr = new NonOverlappingRangeConfig();
            nr.setName("inv_" + tbl);
            nr.setPartitionColumns(List.of("parent_id"));
            nr.setStartColumn("s_dt");
            nr.setEndColumn("e_dt");
            nr.setAnchorDateExpression("2024-01-01");
            nr.setMaxEndDateExpression("parent.closed_at");
            tc.setNonOverlappingRanges(List.of(nr));
            cfg.getTables().put(tbl, tc);
        }

        RowSink.InMemory sink = new RowSink.InMemory();
        generator.generate(schema, cfg, sink);

        for (GeneratedRow r : sink.rowsFor(TableId.of("public", "nullable_slots"))) {
            assertThat(r.get("s_dt")).isNull();
            assertThat(r.get("e_dt")).isNull();
        }
        for (GeneratedRow r : sink.rowsFor(TableId.of("public", "non_null_slots"))) {
            LocalDate s = (LocalDate) r.get("s_dt");
            LocalDate e = (LocalDate) r.get("e_dt");
            assertThat(s).isNotNull();
            assertThat(e).isAfterOrEqualTo(s);
        }
    }

    @Test
    void runningBalanceHandlesOver18DigitsBigDecimalAndNullableDeltaColumn() throws Exception {
        String ddl = """
                CREATE TABLE vaults (id INT PRIMARY KEY);
                CREATE TABLE big_ledger (
                    id INT PRIMARY KEY,
                    vault_id INT NOT NULL REFERENCES vaults(id),
                    delta DECIMAL(28, 6),
                    bal_before DECIMAL(28, 6) NOT NULL,
                    bal_after DECIMAL(28, 6) NOT NULL
                );
                """;
        SchemaModel schema = ddlParser.parse(ddl, DialectType.POSTGRESQL);
        ProjectConfig cfg = new ProjectConfig();
        cfg.setSchemaVersion("0.8");
        cfg.setSeed(1234L);

        TableConfig vTc = new TableConfig();
        vTc.setRows(2);
        cfg.getTables().put("vaults", vTc);

        TableConfig lTc = new TableConfig();
        lTc.setParentTable("vaults");
        lTc.setMinPerParent(5);
        lTc.setMaxPerParent(5);
        ColumnRuleConfig dRule = new ColumnRuleConfig();
        dRule.setType(GeneratorType.RANGE);
        dRule.setMin(new BigDecimal("-100.000000"));
        dRule.setMax(new BigDecimal("100.000000"));
        dRule.setNullRate(0.5); // nullable delta with nullRate > 0!
        lTc.getColumns().put("delta", dRule);

        LedgerAccumulatorConfig la = new LedgerAccumulatorConfig();
        la.setName("huge_bal");
        la.setParentTable("vaults");
        la.setDeltaColumn("delta");
        la.setBalanceBeforeColumn("bal_before");
        la.setBalanceAfterColumn("bal_after");
        la.setInitialBalance(new BigDecimal("10000000000000000000.123456")); // 26 significant digits > 18!
        la.setMinBalance(new BigDecimal("10000000000000000000.000000"));
        la.setMaxBalance(new BigDecimal("20000000000000000000.000000"));
        la.setScale(6);
        lTc.setStateAccumulators(List.of(la));
        cfg.getTables().put("big_ledger", lTc);

        RowSink.InMemory sink = new RowSink.InMemory();
        generator.generate(schema, cfg, sink);
        List<GeneratedRow> rows = sink.rowsFor(TableId.of("public", "big_ledger"));
        assertThat(rows).hasSize(10);
        for (GeneratedRow r : rows) {
            BigDecimal b = (BigDecimal) r.get("bal_before");
            BigDecimal d = (BigDecimal) r.get("delta");
            BigDecimal a = (BigDecimal) r.get("bal_after");
            assertThat(d).isNotNull();
            assertThat(b.add(d)).isEqualByComparingTo(a);
            assertThat(a).isBetween(new BigDecimal("10000000000000000000.000000"),
                    new BigDecimal("20000000000000000000.000000"));
        }
    }

    @Test
    void exclusionConstraintExtractorHandlesWherePredicateQuotedIdsAndNonPostgresDialects() {
        String pgDdl = """
                CREATE TABLE "bookings" (
                    "id" INT PRIMARY KEY,
                    "room_id" INT NOT NULL,
                    "start_dt" DATE NOT NULL,
                    "end_dt" DATE NOT NULL,
                    "status" VARCHAR(16) NOT NULL,
                    EXCLUDE USING gist ("room_id" WITH =, daterange("start_dt", "end_dt", '[]') WITH &&) WHERE ("status" = 'ACTIVE')
                );
                """;
        SchemaModel pg = ddlParser.parse(pgDdl, DialectType.POSTGRESQL);
        TableDef pgTbl = pg.findTable("bookings").orElseThrow();
        assertThat(pgTbl.exclusionConstraints()).hasSize(1);
        assertThat(pgTbl.exclusionConstraints().getFirst().partitionColumns()).containsExactly("room_id");
        assertThat(pgTbl.exclusionConstraints().getFirst().startColumn()).isEqualTo("start_dt");
        assertThat(pgTbl.exclusionConstraints().getFirst().endColumn()).isEqualTo("end_dt");

        // MySQL & Oracle standard DDLs (including a column named exclude_flag) parse cleanly without false positives
        String mysqlDdl = """
                CREATE TABLE `reservations` (
                    `id` INT PRIMARY KEY,
                    `exclude_flag` BOOLEAN NOT NULL,
                    `start_dt` DATE NOT NULL,
                    `end_dt` DATE NOT NULL
                );
                """;
        SchemaModel mysql = ddlParser.parse(mysqlDdl, DialectType.MYSQL);
        assertThat(mysql.findTable("reservations").orElseThrow().exclusionConstraints()).isEmpty();

        String oracleDdl = """
                CREATE TABLE RESERVATIONS (
                    ID NUMBER(10) PRIMARY KEY,
                    EXCLUDE_FLAG NUMBER(1) NOT NULL,
                    START_DT DATE NOT NULL,
                    END_DT DATE NOT NULL
                );
                """;
        SchemaModel oracle = ddlParser.parse(oracleDdl, DialectType.ORACLE);
        assertThat(oracle.findTable("RESERVATIONS").orElseThrow().exclusionConstraints()).isEmpty();
    }

    @Test
    void chaosMaxInjectionsZeroAndParallelComponentAggregateCeiling() throws Exception {
        SchemaModel schema = ddlParser.parse("""
                CREATE TABLE comp1 (id INT PRIMARY KEY, dt DATE NOT NULL);
                CREATE TABLE comp2 (id INT PRIMARY KEY, dt DATE NOT NULL);
                """, DialectType.POSTGRESQL);

        // 1. Direct ChaosInjectorRowSink with maxInjections=0 performs zero injections
        ChaosConfig zeroMax = new ChaosConfig();
        zeroMax.setEnabled(true);
        zeroMax.setRate(0.5);
        zeroMax.setMaxInjections(0);
        zeroMax.setModes(List.of(ChaosConfig.ChaosMode.BAD_DATE_FORMAT));

        RowSink.InMemory rawSink = new RowSink.InMemory();
        ChaosInjectorRowSink chaosSink = new ChaosInjectorRowSink(rawSink, schema, zeroMax, 42L);
        TableDef c1 = schema.findTable("comp1").orElseThrow();
        chaosSink.onTableStart(c1, TableMode.GENERATE);
        for (int i = 0; i < 20; i++) {
            chaosSink.onRow(new GeneratedRow(c1.id(), i, Map.of("id", i, "dt", LocalDate.of(2026, 1, 1)), null));
        }
        chaosSink.onTableEnd(c1, 20);
        assertThat(chaosSink.buildManifest().totalInjections()).isZero();

        // 2. ProjectConfigRuleValidator rejects maxInjections = 0
        ProjectConfig invalidCfg = new ProjectConfig();
        invalidCfg.setChaos(zeroMax);
        assertThat(new ProjectConfigLoader().validate(schema, invalidCfg))
                .anyMatch(msg -> msg.contains("maxInjections"));

        // 3. Parallel workers=2 with maxInjections=1 must NOT exceed 1 total injection across components
        ProjectConfig parCfg = new ProjectConfig();
        parCfg.setSchemaVersion("0.8");
        parCfg.setSeed(123L);
        parCfg.setWorkers(2);
        ChaosConfig maxOne = new ChaosConfig();
        maxOne.setEnabled(true);
        maxOne.setRate(0.5);
        maxOne.setMaxInjections(1);
        maxOne.setModes(List.of(ChaosConfig.ChaosMode.BAD_DATE_FORMAT));
        parCfg.setChaos(maxOne);
        for (String t : List.of("comp1", "comp2")) {
            TableConfig tc = new TableConfig();
            tc.setRows(30);
            parCfg.getTables().put(t, tc);
        }
        RowSink.InMemory parSink = new RowSink.InMemory();
        RowSink parallelWrapper = new RowSink() {
            @Override public void onTableStart(TableDef t, TableMode m) { parSink.onTableStart(t, m); }
            @Override public void onRow(GeneratedRow row) { parSink.onRow(row); }
            @Override public void onDeferredUpdate(TableId id, Map<String, Object> pk, Map<String, Object> fk) {}
            @Override public void onTableEnd(TableDef t, long count) {}
            @Override public void flush() {}
            @Override public boolean supportsParallelComponents() { return true; }
            @Override public RowSink forkForComponent(int idx) { return new RowSink.InMemory(); }
        };
        QualityReport qr = generator.generate(schema, parCfg, parallelWrapper);
        assertThat(qr.chaosManifest().totalInjections())
                .as("Global maxInjections=1 must bound aggregate parallel component injections")
                .isLessThanOrEqualTo(1L);
    }

    @Test
    void truncatedCopulaStrictOrderWithMixedNumericAndDecimalScales() throws Exception {
        // Test DOUBLE < INTEGER strict inequality and DECIMAL(10,4) < DECIMAL(10,2) strict inequality
        String ddl = """
                CREATE TABLE mixed_bounds (
                    id INT PRIMARY KEY,
                    dbl_low DOUBLE PRECISION NOT NULL,
                    int_high INT NOT NULL,
                    dec4_low DECIMAL(10, 4) NOT NULL,
                    dec2_high DECIMAL(10, 2) NOT NULL
                );
                """;
        SchemaModel schema = ddlParser.parse(ddl, DialectType.POSTGRESQL);
        ProjectConfig cfg = new ProjectConfig();
        cfg.setSchemaVersion("0.8");
        cfg.setSeed(404L);
        TableConfig tc = new TableConfig();
        tc.setRows(200);

        ColumnRuleConfig rDbl = new ColumnRuleConfig();
        rDbl.setType(GeneratorType.RANGE);
        rDbl.setMin(BigDecimal.valueOf(1));
        rDbl.setMax(BigDecimal.valueOf(10));
        ColumnRuleConfig rInt = new ColumnRuleConfig();
        rInt.setType(GeneratorType.RANGE);
        rInt.setMin(BigDecimal.valueOf(1));
        rInt.setMax(BigDecimal.valueOf(10));
        ColumnRuleConfig rDec4 = new ColumnRuleConfig();
        rDec4.setType(GeneratorType.RANGE);
        rDec4.setMin(new BigDecimal("1.0000"));
        rDec4.setMax(new BigDecimal("5.0000"));
        rDec4.setScale(4);
        ColumnRuleConfig rDec2 = new ColumnRuleConfig();
        rDec2.setType(GeneratorType.RANGE);
        rDec2.setMin(new BigDecimal("1.00"));
        rDec2.setMax(new BigDecimal("5.00"));
        rDec2.setScale(2);
        tc.setColumns(new LinkedHashMap<>(Map.of(
                "dbl_low", rDbl, "int_high", rInt, "dec4_low", rDec4, "dec2_high", rDec2)));

        LinkedColumnsConfig lc = new LinkedColumnsConfig();
        lc.setColumns(List.of("dbl_low", "int_high", "dec4_low", "dec2_high"));
        lc.setOrderConstraints(List.of(
                new LinkedColumnsConfig.OrderConstraint("dbl_low", "int_high", true),
                new LinkedColumnsConfig.OrderConstraint("dec4_low", "dec2_high", true)
        ));
        tc.setLinkedColumns(List.of(lc));
        cfg.getTables().put("mixed_bounds", tc);

        RowSink.InMemory sink = new RowSink.InMemory();
        generator.generate(schema, cfg, sink);
        for (GeneratedRow row : sink.rowsFor(TableId.of("public", "mixed_bounds"))) {
            double dblLow = ((Number) row.get("dbl_low")).doubleValue();
            int intHigh = ((Number) row.get("int_high")).intValue();
            BigDecimal dec4Low = (BigDecimal) row.get("dec4_low");
            BigDecimal dec2High = (BigDecimal) row.get("dec2_high");
            assertThat(dblLow).isLessThan(intHigh);
            assertThat(dec4Low).isLessThan(dec2High);
        }
    }

    @Test
    void relativeDateBusinessDaysOnlyHonorsProjectHolidayCalendarBitset() throws Exception {
        SchemaModel schema = ddlParser.parse("""
                CREATE TABLE trades (
                    id INT PRIMARY KEY,
                    trade_date DATE NOT NULL,
                    settle_date DATE NOT NULL
                );
                """, DialectType.POSTGRESQL);

        ProjectConfig cfg = new ProjectConfig();
        cfg.setSchemaVersion("0.8");
        cfg.setSeed(20260910L);
        HolidayCalendarConfig cal = new HolidayCalendarConfig();
        cal.setPresets(List.of(HolidayCalendarConfig.HolidayPreset.NYSE));
        cfg.setHolidayCalendar(cal);

        TableConfig tc = new TableConfig();
        tc.setRows(30);
        ColumnRuleConfig tradeRule = new ColumnRuleConfig();
        tradeRule.setType(GeneratorType.CONSTANT);
        tradeRule.setConstantValue("2025-12-24"); // Christmas Eve -> +1 day = 2025-12-25 (NYSE holiday!)
        ColumnRuleConfig settleRule = new ColumnRuleConfig();
        settleRule.setType(GeneratorType.RELATIVE_DATE);
        settleRule.setAfterColumn("trade_date");
        settleRule.setMinDays(1);
        settleRule.setMaxDays(1);
        settleRule.setBusinessDaysOnly(true);
        tc.setColumns(new LinkedHashMap<>(Map.of("trade_date", tradeRule, "settle_date", settleRule)));
        cfg.getTables().put("trades", tc);

        RowSink.InMemory sink = new RowSink.InMemory();
        generator.generate(schema, cfg, sink);

        for (GeneratedRow row : sink.rowsFor(TableId.of("public", "trades"))) {
            LocalDate settle = (LocalDate) row.get("settle_date");
            assertThat(settle)
                    .as("RELATIVE_DATE businessDaysOnly must skip NYSE Christmas 2025-12-25")
                    .isEqualTo(LocalDate.of(2025, 12, 26));
        }
    }

    @Test
    void dagEdgeEnforcerWithScopedForeignKeyPreservesBothScopeAndAcyclicity() throws Exception {
        SchemaModel schema = ddlParser.parse("""
                CREATE TABLE tenants (id INT PRIMARY KEY);
                CREATE TABLE nodes (
                    id INT PRIMARY KEY,
                    tenant_id INT NOT NULL REFERENCES tenants(id)
                );
                CREATE TABLE scoped_edges (
                    id INT PRIMARY KEY,
                    src_id INT NOT NULL REFERENCES nodes(id),
                    dst_id INT NOT NULL REFERENCES nodes(id)
                );
                """, DialectType.POSTGRESQL);

        ProjectConfig cfg = new ProjectConfig();
        cfg.setSchemaVersion("0.8");
        cfg.setSeed(20260911L);
        TableConfig tTc = new TableConfig();
        tTc.setRows(3);
        cfg.getTables().put("tenants", tTc);

        TableConfig nTc = new TableConfig();
        nTc.setRows(30);
        cfg.getTables().put("nodes", nTc);

        TableConfig eTc = new TableConfig();
        eTc.setRows(30);
        eTc.setScopedForeignKeys(List.of(
                ScopedForeignKeyConfig.of("same_tenant", List.of("dst_id"), "tenant_id", "fk.src_id.tenant_id")));
        DagEdgeConfig deg = new DagEdgeConfig();
        deg.setName("acyclic_scoped");
        deg.setSourceColumn("src_id");
        deg.setTargetColumn("dst_id");
        deg.setEnforceAcyclic(true);
        eTc.setDagEdges(List.of(deg));
        cfg.getTables().put("scoped_edges", eTc);

        RowSink.InMemory sink = new RowSink.InMemory();
        generator.generate(schema, cfg, sink);

        Map<Integer, Integer> nodeTenant = new HashMap<>();
        Map<Integer, Integer> nodeOrd = new HashMap<>();
        List<GeneratedRow> nodes = sink.rowsFor(TableId.of("public", "nodes"));
        for (int i = 0; i < nodes.size(); i++) {
            int id = ((Number) nodes.get(i).get("id")).intValue();
            nodeTenant.put(id, ((Number) nodes.get(i).get("tenant_id")).intValue());
            nodeOrd.put(id, i);
        }
        for (GeneratedRow row : sink.rowsFor(TableId.of("public", "scoped_edges"))) {
            int u = ((Number) row.get("src_id")).intValue();
            int v = ((Number) row.get("dst_id")).intValue();
            assertThat(nodeOrd.get(u)).isLessThan(nodeOrd.get(v));
            assertThat(nodeTenant.get(u)).as("Scoped FK tenant alignment on DAG edge").isEqualTo(nodeTenant.get(v));
        }
    }

    // =========================================================================
    // Helpers
    // =========================================================================

    private static ProjectConfig buildStateMachineConfig() {
        ProjectConfig cfg = new ProjectConfig();
        cfg.setSchemaVersion("0.8");
        cfg.setSeed(20260903L);
        cfg.setReferenceDate("2026-06-15");

        TableConfig aTc = new TableConfig();
        aTc.setRows(16);
        ColumnRuleConfig tierRule = new ColumnRuleConfig();
        tierRule.setType(GeneratorType.CODE_SET);
        tierRule.setValues(List.of(
                new ColumnRuleConfig.WeightedValue("GOLD", 1),
                new ColumnRuleConfig.WeightedValue("SILVER", 1)));
        aTc.getColumns().put("tier", tierRule);
        cfg.getTables().put("accounts", aTc);

        TableConfig eTc = new TableConfig();
        StateMachineConfig sm = new StateMachineConfig();
        sm.setParentTable("accounts");
        sm.setStateColumn("state");
        sm.setSequenceColumn("seq_no");
        sm.setDateColumn("event_date");
        sm.setInitialState("CREATED");
        sm.setMaxTransitions(6);
        sm.setMaxVisitsPerState(2);

        StateMachineConfig.StateConfig sCreated = new StateMachineConfig.StateConfig();
        sCreated.setName("CREATED");
        sCreated.setDayGapMin(0);
        sCreated.setDayGapMax(3);
        StateMachineConfig.TransitionConfig t1 = new StateMachineConfig.TransitionConfig();
        t1.setTo("REVIEW");
        t1.setWeight(60);
        StateMachineConfig.TransitionConfig t2 = new StateMachineConfig.TransitionConfig();
        t2.setTo("SETTLED");
        t2.setWeight(40);
        sCreated.setTransitions(List.of(t1, t2));

        StateMachineConfig.StateConfig sReview = new StateMachineConfig.StateConfig();
        sReview.setName("REVIEW");
        sReview.setDayGapMin(1);
        sReview.setDayGapMax(5);
        StateMachineConfig.TransitionConfig t3 = new StateMachineConfig.TransitionConfig();
        t3.setTo("SETTLED");
        t3.setWeight(100);
        sReview.setTransitions(List.of(t3));

        StateMachineConfig.StateConfig sSettled = new StateMachineConfig.StateConfig();
        sSettled.setName("SETTLED");
        sSettled.setTerminal(true);
        sSettled.setDayGapMin(1);
        sSettled.setDayGapMax(4);

        sm.setStates(List.of(sCreated, sReview, sSettled));
        eTc.setStateMachine(sm);

        ColumnRuleConfig amtRule = new ColumnRuleConfig();
        amtRule.setType(GeneratorType.RANGE);
        amtRule.setMin(BigDecimal.TEN);
        amtRule.setMax(BigDecimal.valueOf(500));
        eTc.getColumns().put("amount", amtRule);
        cfg.getTables().put("events", eTc);
        return cfg;
    }

    private static ProjectConfig buildLifecycleFxSplitConfig() {
        ProjectConfig cfg = new ProjectConfig();
        cfg.setSchemaVersion("0.8");
        cfg.setSeed(20260904L);
        cfg.setReferenceDate("2026-06-15");

        TableConfig bTc = new TableConfig();
        bTc.setRows(14);
        ColumnRuleConfig activeRule = new ColumnRuleConfig();
        activeRule.setType(GeneratorType.CODE_SET);
        activeRule.setValues(List.of(
                new ColumnRuleConfig.WeightedValue("true", 3),
                new ColumnRuleConfig.WeightedValue("false", 1)));
        ColumnRuleConfig totRule = new ColumnRuleConfig();
        totRule.setType(GeneratorType.RANGE);
        totRule.setMin(new BigDecimal("100.00"));
        totRule.setMax(new BigDecimal("500.00"));
        bTc.setColumns(new LinkedHashMap<>(Map.of("is_active", activeRule, "target_total", totRule)));
        cfg.getTables().put("batches", bTc);

        TableConfig pTc = new TableConfig();
        LifecycleChainConfig lc = new LifecycleChainConfig();
        lc.setParentTable("batches");
        lc.setSequenceColumn("seq_no");
        lc.setDateColumn("posted_at");
        LifecycleChainConfig.LifecycleStepConfig st1 = new LifecycleChainConfig.LifecycleStepConfig();
        st1.setName("leg");
        st1.setMinCount(2);
        st1.setMaxCount(4);
        st1.setDayGapMin(0);
        st1.setDayGapMax(3);
        lc.setSteps(List.of(st1));
        pTc.setLifecycleChain(lc);

        SiblingSplitConfig split = new SiblingSplitConfig();
        split.setName("fx_split");
        split.setMode("FX_BALANCED_PAIRS");
        split.setColumn("base_amount");
        split.setDebitCreditColumn("entry_side");
        split.setForeignAmountColumn("foreign_amount");
        split.setFxRateColumn("fx_rate");
        split.setCurrencyColumn("currency");
        split.setBaseCurrency("USD");
        split.setTargetTotalExpression("#parent['target_total']");
        split.setWhen("#parent['is_active'] == true");
        pTc.setSiblingSplits(List.of(split));
        cfg.getTables().put("postings", pTc);
        return cfg;
    }

    private static ProjectConfig buildComprehensiveInvariantsConfig() {
        ProjectConfig cfg = new ProjectConfig();
        cfg.setSchemaVersion("0.8");
        cfg.setSeed(20260905L);
        cfg.setReferenceDate("2026-06-15");
        HolidayCalendarConfig cal = new HolidayCalendarConfig();
        cal.setPresets(List.of(HolidayCalendarConfig.HolidayPreset.NYSE));
        cfg.setHolidayCalendar(cal);

        TableConfig orgTc = new TableConfig();
        orgTc.setRows(10);
        cfg.getTables().put("orgs", orgTc);

        TableConfig deptTc = new TableConfig();
        deptTc.setParentTable("orgs");
        deptTc.setMinPerParent(2);
        deptTc.setMaxPerParent(2);
        cfg.getTables().put("depts", deptTc);

        TableConfig teamTc = new TableConfig();
        teamTc.setParentTable("depts");
        teamTc.setMinPerParent(2);
        teamTc.setMaxPerParent(2);
        cfg.getTables().put("teams", teamTc);

        TableConfig projTc = new TableConfig();
        projTc.setParentTable("orgs");
        projTc.setMinPerParent(2);
        projTc.setMaxPerParent(2);
        cfg.getTables().put("projects", projTc);

        TableConfig wiTc = new TableConfig();
        wiTc.setParentTable("projects");
        wiTc.setMinPerParent(3);
        wiTc.setMaxPerParent(3);
        wiTc.setScopedForeignKeys(List.of(
                ScopedForeignKeyConfig.of("same_org_team", List.of("team_id"), "dept_id.org_id", "fk.project_id.org_id")));

        ColumnRuleConfig dueRule = new ColumnRuleConfig();
        dueRule.setType(GeneratorType.RANGE);
        dueRule.setStartDate("2025-01-01");
        dueRule.setEndDate("2025-12-31");
        dueRule.setBusinessDaysOnly(true);

        ColumnRuleConfig grossRule = new ColumnRuleConfig();
        grossRule.setType(GeneratorType.RANGE);
        grossRule.setMin(new BigDecimal("100.00"));
        grossRule.setMax(new BigDecimal("5000.00"));
        grossRule.setScale(2);

        ColumnRuleConfig feeRule = new ColumnRuleConfig();
        feeRule.setType(GeneratorType.TIERED_BRACKET);
        feeRule.setInputColumn("gross_amt");
        feeRule.setScale(2);
        feeRule.setBrackets(List.of(
                ColumnRuleConfig.BracketTier.of(new BigDecimal("1000"), new BigDecimal("0.05"), BigDecimal.ZERO),
                ColumnRuleConfig.BracketTier.of(null, new BigDecimal("0.02"), new BigDecimal("10.00"))
        ));
        wiTc.setColumns(new LinkedHashMap<>(Map.of("due_date", dueRule, "gross_amt", grossRule, "fee_amt", feeRule)));

        LedgerAccumulatorConfig la = new LedgerAccumulatorConfig();
        la.setName("proj_bal");
        la.setParentTable("projects");
        la.setDeltaColumn("delta");
        la.setBalanceBeforeColumn("bal_before");
        la.setBalanceAfterColumn("bal_after");
        la.setInitialBalance(new BigDecimal("500.00"));
        la.setMinBalance(BigDecimal.ZERO);
        la.setMaxBalance(new BigDecimal("2000.00"));
        wiTc.setStateAccumulators(List.of(la));
        cfg.getTables().put("work_items", wiTc);
        return cfg;
    }

    private static ProjectConfig buildFactTieredHolidayConfig() {
        ProjectConfig cfg = new ProjectConfig();
        cfg.setSchemaVersion("0.8");
        cfg.setSeed(20260906L);
        cfg.setReferenceDate("2026-06-15");
        HolidayCalendarConfig cal = new HolidayCalendarConfig();
        cal.setPresets(List.of(HolidayCalendarConfig.HolidayPreset.NYSE));
        cfg.setHolidayCalendar(cal);

        TableConfig dimTc = new TableConfig();
        dimTc.setRows(5);
        cfg.getTables().put("dim_tiers", dimTc);

        TableConfig factTc = new TableConfig();
        factTc.setRows(53);
        ColumnRuleConfig billDate = new ColumnRuleConfig();
        billDate.setType(GeneratorType.RANGE);
        billDate.setStartDate("2025-12-20");
        billDate.setEndDate("2026-01-10");
        billDate.setBusinessDaysOnly(true);
        ColumnRuleConfig usage = new ColumnRuleConfig();
        usage.setType(GeneratorType.RANGE);
        usage.setMin(new BigDecimal("50.00"));
        usage.setMax(new BigDecimal("2500.00"));
        usage.setScale(2);
        ColumnRuleConfig fee = new ColumnRuleConfig();
        fee.setType(GeneratorType.TIERED_BRACKET);
        fee.setInputColumn("usage_amt");
        fee.setScale(2);
        fee.setBrackets(List.of(
                ColumnRuleConfig.BracketTier.of(new BigDecimal("500"), new BigDecimal("0.10"), BigDecimal.ZERO),
                ColumnRuleConfig.BracketTier.of(null, new BigDecimal("0.04"), new BigDecimal("15.00"))
        ));
        factTc.setColumns(new LinkedHashMap<>(Map.of("bill_date", billDate, "usage_amt", usage, "fee_amt", fee)));
        cfg.getTables().put("fact_usage", factTc);
        return cfg;
    }

    private static Map<Object, List<Map<String, Object>>> groupWorkItemsByRootOrg(RowSink.InMemory sink) {
        Map<Object, Object> projToOrg = new HashMap<>();
        for (GeneratedRow p : sink.rowsFor(TableId.of("public", "projects"))) {
            projToOrg.put(p.get("id"), p.get("org_id"));
        }
        Map<Object, List<Map<String, Object>>> grouped = new LinkedHashMap<>();
        for (GeneratedRow row : sink.rowsFor(TableId.of("public", "work_items"))) {
            Object orgId = projToOrg.get(row.get("project_id"));
            Map<String, Object> attrs = new LinkedHashMap<>();
            for (String col : List.of("due_date", "gross_amt", "fee_amt", "delta", "bal_before", "bal_after")) {
                attrs.put(col, row.get(col));
            }
            grouped.computeIfAbsent(orgId, _ -> new ArrayList<>()).add(attrs);
        }
        return grouped;
    }

    private static Map<Object, List<Map<String, Object>>> groupChildSubtrees(
            RowSink.InMemory sink, String tableName, String fkCol, List<String> valueCols
    ) {
        Map<Object, List<Map<String, Object>>> grouped = new LinkedHashMap<>();
        for (GeneratedRow row : sink.rowsFor(TableId.of("public", tableName))) {
            Map<String, Object> attrs = new LinkedHashMap<>();
            for (String col : valueCols) {
                attrs.put(col, row.get(col));
            }
            grouped.computeIfAbsent(row.get(fkCol), _ -> new ArrayList<>()).add(attrs);
        }
        return grouped;
    }
}
