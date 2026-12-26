package dev.sdg.core.generator;

import dev.sdg.core.config.*;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.packs.*;
import dev.sdg.core.parser.DdlSchemaParser;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.schema.TableId;
import dev.sdg.core.stats.HolidayCalendarBitset;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Thorough unit & branch coverage for v0.8 engines, validators, holiday bitsets,
 * dynamic date/COALESCE evaluators, chaos modes, multi-hop lookups, and domain packs.
 */
class V08BranchCoverageTest {

    private final DdlSchemaParser ddlParser = new DdlSchemaParser();
    private final ProjectConfigLoader loader = new ProjectConfigLoader();
    private final SyntheticDataGenerator generator = new SyntheticDataGenerator();

    @Test
    void coversAllHolidayPresetsWeekendObservanceSnappingAndOverflow() {
        assertThat(HolidayCalendarBitset.fromConfig(null)).isSameAs(HolidayCalendarBitset.EMPTY);
        HolidayCalendarConfig noneCfg = new HolidayCalendarConfig();
        noneCfg.setPresets(List.of(HolidayCalendarConfig.HolidayPreset.NONE));
        assertThat(HolidayCalendarBitset.fromConfig(noneCfg).isEmpty()).isTrue();

        HolidayCalendarConfig allCfg = new HolidayCalendarConfig();
        allCfg.setPresets(List.of(
                HolidayCalendarConfig.HolidayPreset.NYSE,
                HolidayCalendarConfig.HolidayPreset.TARGET2,
                HolidayCalendarConfig.HolidayPreset.US_FEDERAL,
                HolidayCalendarConfig.HolidayPreset.UK_BANK));
        allCfg.setCustomDates(List.of("1990-05-01", "2060-06-01", "invalid-date"));
        allCfg.setExcludeDates(List.of("1990-05-01", "2025-12-25"));
        HolidayCalendarBitset cal = HolidayCalendarBitset.fromConfig(allCfg);

        assertThat(cal.isEmpty()).isFalse();
        assertThat(cal.fingerprint()).isNotZero();
        assertThat(cal.isHoliday(LocalDate.of(2025, 12, 25))).isFalse(); // excluded
        assertThat(cal.isHoliday(LocalDate.of(2025, 12, 26))).isTrue();  // UK/TARGET2 Boxing Day
        assertThat(cal.isHoliday(LocalDate.of(2021, 7, 5))).isTrue();    // US Independence Day observed Mon
        assertThat(cal.isHoliday(LocalDate.of(2022, 12, 26))).isTrue();  // Christmas observed
        assertThat(cal.isHoliday(LocalDate.of(1990, 5, 1))).isFalse();   // overflow cleared
        assertThat(cal.isHoliday(LocalDate.of(2060, 6, 1))).isTrue();    // overflow set
        assertThat(cal.isHoliday(null)).isFalse();
        assertThat(cal.isBusinessDay(null)).isFalse();

        LocalDate snapped = cal.snapForwardToBusinessDay(LocalDate.of(2025, 12, 26));
        assertThat(snapped.getDayOfWeek()).isNotIn(DayOfWeek.SATURDAY, DayOfWeek.SUNDAY);
        assertThat(cal.isBusinessDay(snapped)).isTrue();
        assertThat(cal.snapToBusinessDay(LocalDate.of(2025, 12, 26),
                LocalDate.of(2025, 12, 20), LocalDate.of(2025, 12, 31))).isNotNull();
        assertThat(cal.hasAtLeastOneBusinessDay(LocalDate.of(2025, 12, 29), LocalDate.of(2025, 12, 31))).isTrue();
    }

    @Test
    void coversDynamicDateAndDateTimeCoalesceEvaluations() {
        LocalDate ref = LocalDate.of(2025, 6, 15);
        LocalDateTime refDt = LocalDateTime.of(2025, 6, 15, 10, 30, 0);

        assertThat(DynamicDateParser.isValidDateExpressionOrRef(null)).isFalse();
        assertThat(DynamicDateParser.isValidDateExpressionOrRef("   ")).isFalse();
        assertThat(DynamicDateParser.isValidDateExpressionOrRef("parent.created_at")).isTrue();
        assertThat(DynamicDateParser.isValidDateExpressionOrRef("fk.org_id.closed_at")).isTrue();
        assertThat(DynamicDateParser.isValidDateExpressionOrRef("COALESCE(parent.closed_at, TODAY-10d)")).isTrue();
        assertThat(DynamicDateParser.isValidDateExpressionOrRef("COALESCE(parent.closed_at, invalid_tok)")).isFalse();
        assertThat(DynamicDateParser.isValidDateExpressionOrRef("not_a_date")).isFalse();

        ParentContext pCtx = ParentContext.ofDrivingParent(Map.of(
                "opened_at", LocalDate.of(2024, 3, 1),
                "closed_dt", LocalDateTime.of(2025, 1, 10, 14, 0, 0)));

        assertThat(DynamicDateParser.evaluateDateExpression("COALESCE(parent.missing, parent.opened_at, TODAY)", Map.of(), pCtx, ref))
                .isEqualTo(LocalDate.of(2024, 3, 1));
        assertThat(DynamicDateParser.evaluateDateExpression("COALESCE(parent.missing, TODAY-5d)", Map.of(), pCtx, ref))
                .isEqualTo(LocalDate.of(2025, 6, 10));
        assertThat(DynamicDateParser.evaluateDateTimeExpression("COALESCE(parent.missing, parent.closed_dt)", Map.of(), pCtx, refDt, java.time.LocalTime.MIDNIGHT))
                .isEqualTo(LocalDateTime.of(2025, 1, 10, 14, 0, 0));
        assertThat(DynamicDateParser.evaluateDateTimeExpression("NOW", Map.of(), pCtx, refDt, java.time.LocalTime.MIDNIGHT))
                .isEqualTo(refDt);
    }

    @Test
    void coversBigDecimalAndSpelLedgerAndMultiHopParentSyntax() throws Exception {
        String ddl = """
                CREATE TABLE orgs (id INT PRIMARY KEY, tier VARCHAR(10), org_tag INT);
                CREATE TABLE branches (id INT PRIMARY KEY, org_id INT NOT NULL REFERENCES orgs(id));
                CREATE TABLE accounts (
                    id INT PRIMARY KEY,
                    branch_id INT NOT NULL REFERENCES branches(id),
                    init_bal DECIMAL(24, 4) NOT NULL,
                    created_at DATE NOT NULL
                );
                CREATE TABLE postings (
                    id INT PRIMARY KEY,
                    account_id INT NOT NULL REFERENCES accounts(id),
                    delta DECIMAL(24, 4) NOT NULL,
                    balance_before DECIMAL(24, 4) NOT NULL,
                    balance_after DECIMAL(24, 4) NOT NULL,
                    posted_at DATE NOT NULL
                );
                """;
        SchemaModel schema = ddlParser.parse(ddl, DialectType.POSTGRESQL);

        ProjectConfig cfg = new ProjectConfig();
        cfg.setSchemaVersion("0.8");
        cfg.setSeed(321L);
        for (String t : List.of("orgs", "branches")) {
            TableConfig tc = new TableConfig();
            tc.setRows(5);
            cfg.getTables().put(t, tc);
        }
        TableConfig acctTc = new TableConfig();
        acctTc.setRows(8);
        ColumnRuleConfig initRule = new ColumnRuleConfig();
        initRule.setType(GeneratorType.CONSTANT);
        initRule.setConstantValue(new BigDecimal("200.0000"));
        ColumnRuleConfig cDate = new ColumnRuleConfig();
        cDate.setType(GeneratorType.CONSTANT);
        cDate.setConstantValue("2024-01-01");
        acctTc.setColumns(new LinkedHashMap<>(Map.of("init_bal", initRule, "created_at", cDate)));
        cfg.getTables().put("accounts", acctTc);

        TableConfig postTc = new TableConfig();
        postTc.setParentTable("accounts");
        postTc.setMinPerParent(6);
        postTc.setMaxPerParent(6);
        ColumnRuleConfig deltaRule = new ColumnRuleConfig();
        deltaRule.setType(GeneratorType.RANGE);
        deltaRule.setMin(new BigDecimal("-300.0000"));
        deltaRule.setMax(new BigDecimal("300.0000"));
        deltaRule.setScale(4);
        ColumnRuleConfig postedRule = new ColumnRuleConfig();
        postedRule.setType(GeneratorType.RANGE);
        postedRule.setStartDate("parent.created_at");
        postedRule.setEndDate("COALESCE(parent.branch_id.org_id.missing, TODAY)");
        postTc.setColumns(new LinkedHashMap<>(Map.of("delta", deltaRule, "posted_at", postedRule)));

        LedgerAccumulatorConfig la = new LedgerAccumulatorConfig();
        la.setName("bd_ordinal");
        la.setParentTable("accounts");
        la.setDeltaColumn("delta");
        la.setBalanceBeforeColumn("balance_before");
        la.setBalanceAfterColumn("balance_after");
        la.setInitialBalanceExpression("#parent['init_bal']");
        la.setMinBalance(BigDecimal.ZERO);
        la.setMaxBalance(new BigDecimal("500.0000"));
        la.setScale(4);
        postTc.setStateAccumulators(List.of(la));
        cfg.getTables().put("postings", postTc);

        RowSink.InMemory sink = new RowSink.InMemory();
        generator.generate(schema, cfg, sink);

        List<GeneratedRow> postings = sink.rowsFor(schema.findTable("postings").orElseThrow().id());
        assertThat(postings).hasSize(48);
        for (GeneratedRow row : postings) {
            BigDecimal before = (BigDecimal) row.get("balance_before");
            BigDecimal delta = (BigDecimal) row.get("delta");
            BigDecimal after = (BigDecimal) row.get("balance_after");
            assertThat(before.add(delta)).isEqualByComparingTo(after);
            assertThat(after).isBetween(BigDecimal.ZERO, new BigDecimal("500.0000"));
        }
    }

    @Test
    void coversChaosModesTargetFilteringAndDagRelaxedOptions() throws Exception {
        String ddl = """
                CREATE TABLE parents (
                    id INT PRIMARY KEY,
                    name VARCHAR(12) NOT NULL
                );
                CREATE TABLE children (
                    id INT PRIMARY KEY,
                    parent_id INT NOT NULL REFERENCES parents(id),
                    code VARCHAR(8) NOT NULL,
                    str_fk_id VARCHAR(16),
                    uuid_fk UUID,
                    created_at TIMESTAMP NOT NULL
                );
                CREATE TABLE edges_free (
                    id INT PRIMARY KEY,
                    u_id INT NOT NULL REFERENCES parents(id),
                    v_id INT NOT NULL REFERENCES parents(id)
                );
                """;
        SchemaModel schema = ddlParser.parse(ddl, DialectType.POSTGRESQL);

        // Chaos unit checks covering edge paths
        RowSink.InMemory baseSink = new RowSink.InMemory();
        ChaosConfig chCfg = new ChaosConfig();
        chCfg.setEnabled(true);
        chCfg.setRate(0.5);
        chCfg.setTargetTables(List.of("children"));
        chCfg.setMaxInjections(100);
        try (ChaosInjectorRowSink chaosSink = new ChaosInjectorRowSink(baseSink, schema, chCfg, 42L)) {
            assertThat(chaosSink.supportsParallelComponents()).isFalse();
            TableDef pDef = schema.findTable("parents").orElseThrow();
            TableDef cDef = schema.findTable("children").orElseThrow();
            chaosSink.onTableStart(pDef, TableMode.GENERATE);
            chaosSink.onRow(new GeneratedRow(pDef.id(), 0L, Map.of("id", 1, "name", "alice"), null));
            chaosSink.onTableStart(cDef, TableMode.GENERATE);
            for (int i = 0; i < 40; i++) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", i + 1);
                m.put("parent_id", 1);
                m.put("code", "ABCD1234");
                m.put("str_fk_id", "KEY1");
                m.put("uuid_fk", UUID.randomUUID());
                m.put("created_at", LocalDateTime.of(2025, 1, 1, 12, 0));
                chaosSink.onRow(new GeneratedRow(cDef.id(), i, m, null));
            }
            chaosSink.onTableEnd(cDef, 40);
            chaosSink.flush();
            QualityReport.ChaosManifest manifest = chaosSink.buildManifest();
            assertThat(manifest.totalInjections()).isGreaterThan(0);
            assertThat(manifest.countsByTable()).doesNotContainKey(pDef.id().qualifiedName());
        }

        // Disabled / zero-rate chaos branch
        ChaosConfig off = new ChaosConfig();
        off.setEnabled(false);
        off.setRate(0.0);
        try (ChaosInjectorRowSink offSink = new ChaosInjectorRowSink(new RowSink.InMemory(), schema, off, 1L)) {
            TableDef pDef = schema.findTable("parents").orElseThrow();
            offSink.onTableStart(pDef, TableMode.GENERATE);
            offSink.onRow(new GeneratedRow(pDef.id(), 0L, Map.of("id", 1, "name", "ok"), null));
            assertThat(offSink.buildManifest().totalInjections()).isZero();
        }

        // Relaxed DAG edge (enforceAcyclic=false, allowDuplicateEdges=true)
        ProjectConfig cfg = new ProjectConfig();
        cfg.setSchemaVersion("0.8");
        cfg.setSeed(12L);
        TableConfig pTc = new TableConfig();
        pTc.setRows(6);
        cfg.getTables().put("parents", pTc);
        TableConfig efTc = new TableConfig();
        efTc.setRows(12);
        DagEdgeConfig deg = new DagEdgeConfig();
        deg.setName("free_graph");
        deg.setSourceColumn("u_id");
        deg.setTargetColumn("v_id");
        deg.setEnforceAcyclic(false);
        deg.setAllowDuplicateEdges(true);
        efTc.setDagEdges(List.of(deg));
        cfg.getTables().put("edges_free", efTc);
        RowSink.InMemory efSink = new RowSink.InMemory();
        generator.generate(schema, cfg, efSink);
        assertThat(efSink.rowsFor(schema.findTable("edges_free").orElseThrow().id())).hasSize(12);
    }

    @Test
    void coversAllValidatorErrorPathsAndDomainPackOverwrite() {
        String ddl = """
                CREATE TABLE items (
                    id INT PRIMARY KEY,
                    txt VARCHAR(20) NOT NULL,
                    delta INT NOT NULL,
                    bal_before INT,
                    bal_after INT NOT NULL,
                    s_col VARCHAR(10),
                    e_col VARCHAR(10),
                    d_col DATE NOT NULL,
                    t1_id INT,
                    t2_id INT
                );
                """;
        SchemaModel schema = ddlParser.parse(ddl, DialectType.POSTGRESQL);

        ProjectConfig bad = new ProjectConfig();
        bad.setSchemaVersion("0.8");
        HolidayCalendarConfig badCal = new HolidayCalendarConfig();
        badCal.setCustomDates(List.of("not-iso"));
        badCal.setExcludeDates(List.of("bad-iso"));
        bad.setHolidayCalendar(badCal);
        ChaosConfig badChaos = new ChaosConfig();
        badChaos.setRate(0.9);
        badChaos.setMaxInjections(0);
        bad.setChaos(badChaos);

        TableConfig tc = new TableConfig();
        ColumnRuleConfig badBracket = new ColumnRuleConfig();
        badBracket.setType(GeneratorType.TIERED_BRACKET);
        badBracket.setInputColumn("missing_col");
        badBracket.setBrackets(List.of(ColumnRuleConfig.BracketTier.of(new BigDecimal("-5"), BigDecimal.ONE, BigDecimal.ZERO)));
        tc.getColumns().put("delta", badBracket);

        SiblingSplitConfig badSplit = new SiblingSplitConfig();
        badSplit.setMode("FX_BALANCED_PAIRS");
        badSplit.setColumn("bal_after");
        badSplit.setWhen("#bad(");
        badSplit.setForeignAmountColumn("no_fa");
        badSplit.setFxRateColumn("no_fx");
        badSplit.setCurrencyColumn("no_cur");
        tc.setSiblingSplits(List.of(badSplit));

        LedgerAccumulatorConfig badAcc = new LedgerAccumulatorConfig();
        badAcc.setName("bad_acc");
        badAcc.setDeltaColumn("txt"); // non-numeric
        badAcc.setBalanceBeforeColumn("missing_before");
        badAcc.setBalanceAfterColumn("bal_after");
        badAcc.setMinBalance(new BigDecimal("100"));
        badAcc.setMaxBalance(new BigDecimal("50"));
        badAcc.setInitialBalance(new BigDecimal("200"));
        badAcc.setDeltaMin(new BigDecimal("10"));
        badAcc.setDeltaMax(new BigDecimal("1"));
        badAcc.setPartitionColumns(List.of("missing_part"));
        tc.setStateAccumulators(List.of(badAcc));

        DagEdgeConfig badDeg = new DagEdgeConfig();
        badDeg.setName("bad_deg");
        badDeg.setSourceColumn("t1_id");
        badDeg.setTargetColumn("t1_id");
        badDeg.setMaxInDegree(0);
        badDeg.setMaxOutDegree(0);
        tc.setDagEdges(List.of(badDeg));

        TableConfig.PolymorphicForeignKeyConfig badPfk = new TableConfig.PolymorphicForeignKeyConfig();
        badPfk.setDiscriminatorColumn("s_col");
        badPfk.setTargetColumn("t1_id");
        badPfk.setLocalColumn("missing_loc");
        badPfk.setWeights(Map.of("A", -1));
        tc.setPolymorphicForeignKeys(List.of(badPfk));

        NonOverlappingRangeConfig badNr = new NonOverlappingRangeConfig();
        badNr.setStartColumn("d_col");
        badNr.setEndColumn("d_col");
        badNr.setMaxEndDateExpression("bad_expr_tok");
        tc.setNonOverlappingRanges(List.of(badNr));

        LinkedColumnsConfig badLg = new LinkedColumnsConfig();
        badLg.setColumns(List.of("delta", "bal_after"));
        badLg.setOrderConstraints(List.of(new LinkedColumnsConfig.OrderConstraint("delta", "missing", false)));
        tc.setLinkedColumns(List.of(badLg));

        bad.getTables().put("items", tc);
        List<String> issues = loader.validate(schema, bad);
        assertThat(issues).anySatisfy(s -> assertThat(s).contains("chaos.rate"));
        assertThat(issues).anySatisfy(s -> assertThat(s).contains("TIERED_BRACKET"));
        assertThat(issues).anySatisfy(s -> assertThat(s).contains("stateAccumulators"));
        assertThat(issues).anySatisfy(s -> assertThat(s).contains("dagEdges"));
        assertThat(issues).anySatisfy(s -> assertThat(s).contains("polymorphicForeignKeys"));

        // DomainPackId & Registry lookups + overwriteExisting = true
        assertThat(DomainPackId.fromString("")).isEmpty();
        assertThat(DomainPackId.fromString("non-existent-pack")).isEmpty();
        assertThat(DomainPackId.fromString("banking_ledger")).contains(DomainPackId.BANKING_LEDGER);
        assertThatThrownBy(() -> DomainPackRegistry.getRequired("unknown"))
                .isInstanceOf(IllegalArgumentException.class);
        DomainPack hc = DomainPackRegistry.get(DomainPackId.HEALTHCARE_CLAIMS);
        DomainPackApplier.ApplyResult first = DomainPackApplier.apply(new ProjectConfig(), hc, false);
        DomainPackApplier.ApplyResult overwrite = DomainPackApplier.apply(first.config(), hc, true);
        assertThat(overwrite.rulesOverwritten()).isGreaterThan(0);
    }
}
