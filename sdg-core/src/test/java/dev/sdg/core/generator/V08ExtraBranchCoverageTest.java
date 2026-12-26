package dev.sdg.core.generator;

import dev.sdg.core.config.*;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.parser.DdlSchemaParser;
import dev.sdg.core.schema.SchemaModel;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Additional targeted branch coverage for cross-table/temporal copulas, validation conflicts,
 * BigDecimal-map/int/double ledger accumulators, state-machine/lifecycle overrides, and scoped FK fallbacks.
 */
class V08ExtraBranchCoverageTest {

    private final DdlSchemaParser ddlParser = new DdlSchemaParser();
    private final ProjectConfigLoader loader = new ProjectConfigLoader();
    private final SyntheticDataGenerator generator = new SyntheticDataGenerator();

    @Test
    void coversCrossTableTimestampOrderCopulaWithinParentAndCheckInference() throws Exception {
        String ddl = """
                CREATE TABLE cohorts (
                    id INT PRIMARY KEY,
                    base_score DOUBLE PRECISION,
                    ref_date DATE NOT NULL
                );
                CREATE TABLE events (
                    id INT PRIMARY KEY,
                    cohort_id INT NOT NULL REFERENCES cohorts(id),
                    t_start TIMESTAMP NOT NULL,
                    t_end TIMESTAMP NOT NULL,
                    d_lo DATE NOT NULL,
                    d_hi DATE NOT NULL,
                    val DOUBLE PRECISION NOT NULL,
                    CHECK (d_hi >= d_lo),
                    CHECK (t_start < t_end)
                );
                """;
        SchemaModel schema = ddlParser.parse(ddl, DialectType.POSTGRESQL);

        ProjectConfig cfg = new ProjectConfig();
        cfg.setSchemaVersion("0.8");
        cfg.setSeed(4242L);

        TableConfig cTc = new TableConfig();
        cTc.setRows(10);
        ColumnRuleConfig bsRule = new ColumnRuleConfig();
        bsRule.setType(GeneratorType.RANGE);
        bsRule.setMin(BigDecimal.valueOf(10));
        bsRule.setMax(BigDecimal.valueOf(100));
        bsRule.setNullRate(0.3);
        cTc.getColumns().put("base_score", bsRule);
        cfg.getTables().put("cohorts", cTc);

        TableConfig eTc = new TableConfig();
        eTc.setParentTable("cohorts");
        eTc.setMinPerParent(3);
        eTc.setMaxPerParent(3);
        ColumnRuleConfig valR = new ColumnRuleConfig();
        valR.setType(GeneratorType.RANGE);
        valR.setMin(BigDecimal.ZERO);
        valR.setMax(BigDecimal.valueOf(500));
        valR.setScale(2);
        eTc.getColumns().put("val", valR);

        LinkedColumnsConfig lg = new LinkedColumnsConfig();
        lg.setName("cross_temporal");
        lg.setColumns(List.of("val", "t_start", "t_end", "d_lo", "d_hi"));
        lg.setParentColumns(List.of("parent.base_score"));
        lg.setWithinParentConsistency(0.45);
        lg.setCorrelations(List.of(
                new LinkedColumnsConfig.CorrelationPair("parent.base_score", "val", 0.65),
                new LinkedColumnsConfig.CorrelationPair("d_lo", "d_hi", 0.7),
                new LinkedColumnsConfig.CorrelationPair("t_start", "t_end", 0.7)
        ));
        eTc.setLinkedColumns(List.of(lg));
        cfg.getTables().put("events", eTc);

        RowSink.InMemory sink = new RowSink.InMemory();
        generator.generate(schema, cfg, sink);
        List<GeneratedRow> rows = sink.rowsFor(schema.findTable("events").orElseThrow().id());
        assertThat(rows).hasSize(30);
        for (GeneratedRow row : rows) {
            LocalDate dLo = (LocalDate) row.get("d_lo");
            LocalDate dHi = (LocalDate) row.get("d_hi");
            LocalDateTime tS = (LocalDateTime) row.get("t_start");
            LocalDateTime tE = (LocalDateTime) row.get("t_end");
            assertThat(dHi).isAfterOrEqualTo(dLo);
            assertThat(tE).isAfterOrEqualTo(tS);
        }
    }

    @Test
    void coversBigDecimalMapIntDoubleLedgerAndOverridesWithScopedFallback() throws Exception {
        String ddl = """
                CREATE TABLE orgs (id INT PRIMARY KEY, org_key INT NOT NULL);
                CREATE TABLE accounts (
                    id INT PRIMARY KEY,
                    org_id INT NOT NULL REFERENCES orgs(id),
                    bucket VARCHAR(8) NOT NULL,
                    d_int INT NOT NULL,
                    a_int INT NOT NULL,
                    d_dbl DOUBLE PRECISION NOT NULL,
                    a_dbl DOUBLE PRECISION NOT NULL,
                    d_bd DECIMAL(24, 4) NOT NULL,
                    a_bd DECIMAL(24, 4) NOT NULL,
                    stage VARCHAR(12) NOT NULL,
                    seq_n INT NOT NULL,
                    evt_d DATE NOT NULL,
                    note VARCHAR(40)
                );
                CREATE TABLE targets (
                    id INT PRIMARY KEY,
                    org_key INT NOT NULL
                );
                CREATE TABLE child_scoped (
                    id INT PRIMARY KEY,
                    org_id INT NOT NULL REFERENCES orgs(id),
                    target_id INT REFERENCES targets(id)
                );
                """;
        SchemaModel schema = ddlParser.parse(ddl, DialectType.POSTGRESQL);

        ProjectConfig cfg = new ProjectConfig();
        cfg.setSchemaVersion("0.8");
        cfg.setSeed(5151L);

        TableConfig oTc = new TableConfig();
        oTc.setRows(4);
        ColumnRuleConfig okRule = new ColumnRuleConfig();
        okRule.setType(GeneratorType.RANGE);
        okRule.setMin(BigDecimal.ONE);
        okRule.setMax(BigDecimal.valueOf(2));
        oTc.getColumns().put("org_key", okRule);
        cfg.getTables().put("orgs", oTc);

        TableConfig tTc = new TableConfig();
        tTc.setRows(2);
        ColumnRuleConfig tokRule = new ColumnRuleConfig();
        tokRule.setType(GeneratorType.CONSTANT);
        tokRule.setConstantValue(999); // force fallback on child_scoped
        tTc.getColumns().put("org_key", tokRule);
        cfg.getTables().put("targets", tTc);

        TableConfig aTc = new TableConfig();
        aTc.setParentTable("orgs");
        aTc.setMinPerParent(4);
        aTc.setMaxPerParent(4);
        ColumnRuleConfig buckR = new ColumnRuleConfig();
        buckR.setType(GeneratorType.CONSTANT);
        buckR.setConstantValue("BK");
        aTc.getColumns().put("bucket", buckR);

        LedgerAccumulatorConfig laInt = new LedgerAccumulatorConfig();
        laInt.setName("int_acc");
        laInt.setDeltaColumn("d_int");
        laInt.setBalanceAfterColumn("a_int");
        laInt.setInitialBalance(BigDecimal.valueOf(50));
        laInt.setMinBalance(BigDecimal.ZERO);
        laInt.setMaxBalance(BigDecimal.valueOf(100));
        laInt.setDeltaMin(BigDecimal.valueOf(-20));
        laInt.setDeltaMax(BigDecimal.valueOf(20));

        LedgerAccumulatorConfig laDbl = new LedgerAccumulatorConfig();
        laDbl.setName("dbl_acc");
        laDbl.setDeltaColumn("d_dbl");
        laDbl.setBalanceAfterColumn("a_dbl");
        laDbl.setInitialBalance(BigDecimal.valueOf(10));
        laDbl.setMinBalance(BigDecimal.ZERO);
        laDbl.setMaxBalance(BigDecimal.valueOf(50));
        laDbl.setDeltaMin(BigDecimal.valueOf(-30));
        laDbl.setDeltaMax(BigDecimal.valueOf(30));

        LedgerAccumulatorConfig laBdMap = new LedgerAccumulatorConfig();
        laBdMap.setName("bd_map");
        laBdMap.setPartitionColumns(List.of("parent.org_key", "bucket"));
        laBdMap.setDeltaColumn("d_bd");
        laBdMap.setBalanceAfterColumn("a_bd");
        laBdMap.setInitialBalance(new BigDecimal("25.0000"));
        laBdMap.setMinBalance(BigDecimal.ZERO);
        // maxBalance intentionally null
        laBdMap.setScale(4);
        aTc.setStateAccumulators(List.of(laInt, laDbl, laBdMap));

        // StateMachine with columnOverrides exercising TableFeatureHelper.hasOverridesConfigured
        StateMachineConfig sm = new StateMachineConfig();
        sm.setStateColumn("stage");
        sm.setSequenceColumn("seq_n");
        sm.setDateColumn("evt_d");
        sm.setInitialState("NEW");
        StateMachineConfig.StateConfig stNew = new StateMachineConfig.StateConfig();
        stNew.setName("NEW");
        ColumnRuleConfig noteOv = new ColumnRuleConfig();
        noteOv.setType(GeneratorType.REGEX);
        noteOv.setRegex("NOTE-[0-9]{4}");
        stNew.setColumnOverrides(Map.of("note", noteOv));
        StateMachineConfig.TransitionConfig tr = new StateMachineConfig.TransitionConfig();
        tr.setTo("DONE");
        tr.setWeight(10);
        stNew.setTransitions(List.of(tr));
        StateMachineConfig.StateConfig stDone = new StateMachineConfig.StateConfig();
        stDone.setName("DONE");
        stDone.setTerminal(true);
        sm.setStates(List.of(stNew, stDone));
        aTc.setStateMachine(sm);
        cfg.getTables().put("accounts", aTc);

        TableConfig csTc = new TableConfig();
        csTc.setRows(6);
        ScopedForeignKeyConfig sfkNull = new ScopedForeignKeyConfig();
        sfkNull.setFkColumns(List.of("target_id"));
        sfkNull.setLocalColumn("parent.org_key");
        sfkNull.setMatchColumn("org_key");
        sfkNull.setFallbackPolicy(ScopedForeignKeyConfig.FallbackPolicy.NULL_IF_NULLABLE);
        csTc.setScopedForeignKeys(List.of(sfkNull));
        cfg.getTables().put("child_scoped", csTc);

        RowSink.InMemory sink = new RowSink.InMemory();
        generator.generate(schema, cfg, sink);
        List<GeneratedRow> csRows = sink.rowsFor(schema.findTable("child_scoped").orElseThrow().id());
        assertThat(csRows).hasSize(6);
        for (GeneratedRow row : csRows) {
            assertThat(row.get("target_id")).isNull();
        }
    }

    @Test
    void coversRuleConflictAnalyzerAndStatisticalValidatorDetailBranches() {
        String ddl = """
                CREATE TABLE roots (id INT PRIMARY KEY, grp VARCHAR(10), deleted_at DATE);
                CREATE TABLE mids (id INT PRIMARY KEY, root_id INT REFERENCES roots(id), created_at DATE);
                CREATE TABLE leaves (
                    id INT PRIMARY KEY,
                    mid_id INT REFERENCES mids(id),
                    a INT NOT NULL,
                    b INT NOT NULL,
                    c INT NOT NULL,
                    del DATE,
                    fa DECIMAL(10, 2),
                    fx DECIMAL(10, 6),
                    cur VARCHAR(4),
                    dc VARCHAR(4)
                );
                """;
        SchemaModel schema = ddlParser.parse(ddl, DialectType.POSTGRESQL);

        ProjectConfig cfg = new ProjectConfig();
        cfg.setSchemaVersion("0.8");
        TableConfig rTc = new TableConfig();
        rTc.setMode(TableMode.SKIP);
        cfg.getTables().put("roots", rTc);

        TableConfig lTc = new TableConfig();
        SiblingSplitConfig sp = new SiblingSplitConfig();
        sp.setMode("FX_BALANCED_PAIRS");
        sp.setColumn("a");
        sp.setDebitCreditColumn("dc");
        sp.setForeignAmountColumn("fa");
        sp.setFxRateColumn("fx");
        sp.setCurrencyColumn("cur");
        lTc.setSiblingSplits(List.of(sp));

        LinkedColumnsConfig lg = new LinkedColumnsConfig();
        lg.setName("non_psd_and_orders");
        lg.setColumns(List.of("a", "b", "c"));
        lg.setParentColumns(List.of("parent.root_id.grp", "fk.mid_id.root_id.grp", "fk.missing.x", "parent.missing"));
        lg.setCorrelations(List.of(
                new LinkedColumnsConfig.CorrelationPair("a", "b", 0.95),
                new LinkedColumnsConfig.CorrelationPair("b", "c", 0.95),
                new LinkedColumnsConfig.CorrelationPair("a", "c", -0.95),
                new LinkedColumnsConfig.CorrelationPair("a", "b", 0.90) // duplicate pair
        ));
        lg.setAutoRepairMatrix(true);
        lg.setTailDegreesOfFreedom(1.5); // invalid <= 2.0
        lg.setOrderConstraints(List.of(
                new LinkedColumnsConfig.OrderConstraint("a", "a", false),
                new LinkedColumnsConfig.OrderConstraint("a", "b", false)));
        lTc.setLinkedColumns(List.of(lg));
        cfg.getTables().put("leaves", lTc);

        List<ValidationIssue> issues = loader.validateDetailed(schema, cfg);
        assertThat(issues).anyMatch(i -> "LINKED_COL_OVERRIDDEN_BY_HARD_RULE".equals(i.code()));
        assertThat(issues).anyMatch(i -> "LINKED_MATRIX_AUTO_REPAIRED".equals(i.code()));
        assertThat(issues).anyMatch(i -> "LINKED_INVALID_TAIL_DF".equals(i.code()));
        assertThat(issues).anyMatch(i -> "LINKED_DUPLICATE_PAIR".equals(i.code()));
        assertThat(issues).anyMatch(i -> "LINKED_ORDER_INVALID_COL".equals(i.code()));
    }

    @Test
    void coversPolymorphicEdgeCasesLegacyDatesCheckStrictAndSmartExtraBranches() throws Exception {
        String ddl = """
                CREATE TABLE parents_soft (
                    id INT PRIMARY KEY,
                    created_at DATE NOT NULL,
                    cancelled_at DATE
                );
                CREATE TABLE non_null_del (
                    id INT PRIMARY KEY,
                    p_id INT NOT NULL REFERENCES parents_soft(id),
                    cancelled_at DATE NOT NULL
                );
                CREATE TABLE sec_parent (
                    id INT PRIMARY KEY,
                    cancelled_at DATE
                );
                CREATE TABLE multi_fk_child (
                    id INT PRIMARY KEY,
                    p_id INT NOT NULL REFERENCES parents_soft(id),
                    sec_id INT NOT NULL REFERENCES sec_parent(id),
                    cancelled_at DATE
                );
                CREATE TABLE empty_target (
                    id INT PRIMARY KEY,
                    tenant_id INT NOT NULL
                );
                CREATE TABLE full_target (
                    id INT PRIMARY KEY,
                    tenant_id INT NOT NULL
                );
                CREATE TABLE wide_types (
                    id INT PRIMARY KEY,
                    p_id INT REFERENCES parents_soft(id),
                    disc VARCHAR(12) NOT NULL,
                    poly_id INT,
                    leg_dt INT NOT NULL,
                    pat_num INT NOT NULL,
                    lo_i INT NOT NULL,
                    hi_i INT NOT NULL,
                    first_name VARCHAR(30),
                    last_name VARCHAR(30),
                    email VARCHAR(60),
                    city VARCHAR(40),
                    state VARCHAR(12),
                    zip VARCHAR(12),
                    phone VARCHAR(24),
                    country VARCHAR(8),
                    currency VARCHAR(8),
                    CHECK (lo_i < hi_i),
                    CHECK (hi_i > 0)
                );
                """;
        SchemaModel schema = ddlParser.parse(ddl, DialectType.POSTGRESQL);

        // SmartRuleSuggester branches: non-nullable soft-delete skipped, non-driving FK (#fk[...])
        ProjectConfig baseCfg = new ProjectConfig();
        TableConfig mfcPre = new TableConfig();
        mfcPre.setParentTable("parents_soft"); // primary is parents_soft, sec_id uses #fk
        baseCfg.getTables().put("multi_fk_child", mfcPre);
        SmartRuleSuggester.SuggestionResult sug = new SmartRuleSuggester().suggest(schema, baseCfg);
        assertThat(sug.suggestedConfig().findTableConfig(schema.findTable("non_null_del").orElseThrow().id())
                .orElseThrow().getNullGroups()).isEmpty();
        // Run suggest a second time (idempotency when LOCALE_IDENTITY / ExclusionConstraint already present)
        SmartRuleSuggester.SuggestionResult sug2 = new SmartRuleSuggester().suggest(schema, sug.suggestedConfig());
        assertThat(sug2.suggestions()).isEmpty();

        ProjectConfig cfg = new ProjectConfig();
        cfg.setSchemaVersion("0.8");
        cfg.setSeed(8080L);

        TableConfig psTc = new TableConfig();
        psTc.setRows(5);
        cfg.getTables().put("parents_soft", psTc);
        TableConfig spTc = new TableConfig();
        spTc.setRows(5);
        cfg.getTables().put("sec_parent", spTc);
        TableConfig empTc = new TableConfig();
        empTc.setRows(0); // empty target pool branch in ForeignKeyRowPopulator
        cfg.getTables().put("empty_target", empTc);
        TableConfig fullTc = new TableConfig();
        fullTc.setRows(6);
        cfg.getTables().put("full_target", fullTc);

        TableConfig wtTc = new TableConfig();
        wtTc.setRows(20);
        ColumnRuleConfig legR = new ColumnRuleConfig();
        legR.setType(GeneratorType.LEGACY_DATE);
        legR.setStartDate("2024-01-01");
        legR.setEndDate("2025-01-01");
        legR.setAsNumber(true);
        ColumnRuleConfig patNumR = new ColumnRuleConfig();
        patNumR.setType(GeneratorType.PATTERN);
        patNumR.setMask("######"); // numeric coercion branch in CompiledColumnPlan
        ColumnRuleConfig discR = new ColumnRuleConfig();
        discR.setType(GeneratorType.CONSTANT);
        discR.setConstantValue("UNKNOWN_DISC"); // unrecognized disc -> falls back to weighted target
        ColumnRuleConfig loR = new ColumnRuleConfig();
        loR.setType(GeneratorType.RANGE);
        loR.setMin(BigDecimal.ONE);
        loR.setMax(BigDecimal.valueOf(50));
        ColumnRuleConfig hiR = new ColumnRuleConfig();
        hiR.setType(GeneratorType.RANGE);
        hiR.setMin(BigDecimal.valueOf(10));
        hiR.setMax(BigDecimal.valueOf(100));
        wtTc.setColumns(new LinkedHashMap<>(Map.of(
                "leg_dt", legR, "pat_num", patNumR, "disc", discR, "lo_i", loR, "hi_i", hiR)));

        TableConfig.PolymorphicForeignKeyConfig pfk = new TableConfig.PolymorphicForeignKeyConfig();
        pfk.setDiscriminatorColumn("disc");
        pfk.setTargetColumn("poly_id");
        pfk.setWeights(Map.of("EMPTY", 0, "FULL", 0)); // all-zero weights fallback
        TableConfig.PolymorphicTarget tEmpty = new TableConfig.PolymorphicTarget();
        tEmpty.setTable("empty_target");
        tEmpty.setColumn("id");
        TableConfig.PolymorphicTarget tFull = new TableConfig.PolymorphicTarget();
        tFull.setTable("full_target");
        tFull.setColumn("id");
        pfk.setTargets(Map.of("EMPTY", tEmpty, "FULL", tFull));
        wtTc.setPolymorphicForeignKeys(List.of(pfk));

        TableConfig.CorrelatedGroupConfig gUnknown = new TableConfig.CorrelatedGroupConfig();
        gUnknown.setType("UNKNOWN_TYPE");
        TableConfig.CorrelatedGroupConfig gPe = new TableConfig.CorrelatedGroupConfig();
        gPe.setType("PERSON_EMAIL");
        gPe.setColumns(Map.of("firstName", "first_name", "lastName", "last_name", "email", "email"));
        TableConfig.CorrelatedGroupConfig gUs = new TableConfig.CorrelatedGroupConfig();
        gUs.setType("US_ADDRESS");
        gUs.setColumns(Map.of("city", "city", "state", "state", "zip", "zip"));
        wtTc.setCorrelatedGroups(List.of(gUnknown, gPe, gUs));

        LinkedColumnsConfig lg = new LinkedColumnsConfig();
        lg.setColumns(List.of("lo_i", "hi_i"));
        lg.setCorrelations(List.of(new LinkedColumnsConfig.CorrelationPair("lo_i", "hi_i", 0.5)));
        wtTc.setLinkedColumns(List.of(lg));
        cfg.getTables().put("wide_types", wtTc);

        RowSink.InMemory sink = new RowSink.InMemory();
        generator.generate(schema, cfg, sink);
        List<GeneratedRow> outRows = sink.rowsFor(schema.findTable("wide_types").orElseThrow().id());
        assertThat(outRows).hasSize(20);
        for (GeneratedRow row : outRows) {
            assertThat(((Number) row.get("lo_i")).intValue())
                    .isLessThan(((Number) row.get("hi_i")).intValue());
            assertThat(row.get("disc")).isEqualTo("FULL");
        }
    }

    @Test
    void coversSelfRefNullFkCopulaNullRateSameDayClampAndAutoHeuristics() throws Exception {
        String ddl = """
                CREATE TABLE skip_parents (id INT PRIMARY KEY);
                CREATE TABLE emp_tree (
                    id INT PRIMARY KEY,
                    skip_id INT REFERENCES skip_parents(id),
                    manager_id INT REFERENCES emp_tree(id),
                    first_name VARCHAR(30),
                    last_name VARCHAR(30),
                    full_name VARCHAR(60),
                    email VARCHAR(60),
                    city VARCHAR(40),
                    state VARCHAR(12),
                    zip VARCHAR(12),
                    phone VARCHAR(24),
                    n_nullable DECIMAL(10, 2),
                    t1 TIMESTAMP NOT NULL,
                    t2 TIMESTAMP NOT NULL,
                    t3 TIMESTAMP NOT NULL,
                    split_col DECIMAL(10, 2) NOT NULL
                );
                """;
        SchemaModel schema = ddlParser.parse(ddl, DialectType.POSTGRESQL);

        ProjectConfig cfg = new ProjectConfig();
        cfg.setSchemaVersion("0.8");
        cfg.setSeed(9090L);

        TableConfig skTc = new TableConfig();
        skTc.setMode(TableMode.SKIP);
        cfg.getTables().put("skip_parents", skTc);

        TableConfig etTc = new TableConfig();
        etTc.setRows(16);
        SelfRefHierarchyConfig sh = new SelfRefHierarchyConfig();
        sh.setMaxDepth(2);
        sh.setRootRate(0.3);
        etTc.setSelfRefHierarchy(sh);

        ColumnRuleConfig nNullR = new ColumnRuleConfig();
        nNullR.setType(GeneratorType.RANGE);
        nNullR.setMin(BigDecimal.ONE);
        nNullR.setMax(BigDecimal.valueOf(100));
        nNullR.setNullRate(0.4);
        ColumnRuleConfig t1R = new ColumnRuleConfig();
        t1R.setType(GeneratorType.RANGE);
        t1R.setStartDate("2025-06-01");
        t1R.setEndDate("2025-06-01"); // single day forces same-day timestamp clamping
        ColumnRuleConfig t2R = new ColumnRuleConfig();
        t2R.setType(GeneratorType.RANGE);
        t2R.setStartDate("2025-06-01");
        t2R.setEndDate("2025-06-01");
        ColumnRuleConfig t3R = new ColumnRuleConfig();
        t3R.setType(GeneratorType.RANGE);
        t3R.setStartDate("2025-06-01");
        t3R.setEndDate("2025-06-01");
        etTc.setColumns(new LinkedHashMap<>(Map.of(
                "n_nullable", nNullR, "t1", t1R, "t2", t2R, "t3", t3R)));

        SiblingSplitConfig split = new SiblingSplitConfig();
        split.setMode("PARTITION");
        split.setColumn("split_col");
        split.setTargetTotal(BigDecimal.valueOf(100));
        etTc.setSiblingSplits(List.of(split));

        LinkedColumnsConfig lg = new LinkedColumnsConfig();
        lg.setColumns(List.of("n_nullable", "t1", "t2", "t3", "split_col"));
        lg.setCorrelations(List.of(
                new LinkedColumnsConfig.CorrelationPair("t1", "t2", 0.8),
                new LinkedColumnsConfig.CorrelationPair("t2", "t3", 0.8),
                new LinkedColumnsConfig.CorrelationPair("t1", "t3", 0.7)
        ));
        lg.setOrderConstraints(List.of(
                new LinkedColumnsConfig.OrderConstraint("t1", "t2", true),
                new LinkedColumnsConfig.OrderConstraint("t2", "t3", false)
        ));
        etTc.setLinkedColumns(List.of(lg));
        cfg.getTables().put("emp_tree", etTc);

        RowSink.InMemory sink = new RowSink.InMemory();
        generator.generate(schema, cfg, sink);
        List<GeneratedRow> rows = sink.rowsFor(schema.findTable("emp_tree").orElseThrow().id());
        assertThat(rows).hasSize(16);
        for (GeneratedRow row : rows) {
            assertThat(row.get("skip_id")).isNull();
            LocalDateTime l1 = (LocalDateTime) row.get("t1");
            LocalDateTime l2 = (LocalDateTime) row.get("t2");
            LocalDateTime l3 = (LocalDateTime) row.get("t3");
            assertThat(l1).isBefore(l2);
            assertThat(l2).isBeforeOrEqualTo(l3);
        }
    }
}
