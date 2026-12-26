package dev.sdg.core.generator;

import dev.sdg.core.config.*;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.parser.DdlSchemaParser;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.schema.TableId;
import net.jqwik.api.*;
import net.jqwik.api.constraints.IntRange;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * End-to-end & property verification for Constructive Universal Invariants 1..6:
 * temporal FK containment + COALESCE + maxEndDateExpression, RunningBalance stateAccumulators,
 * dotted m-hop scoped FKs + Postgres EXCLUDE USING gist, 40-country LOCALE_IDENTITY CFDs,
 * FX_BALANCED_PAIRS + conditional when splits, and TIERED_BRACKET.
 */
class UniversalInvariantsPartOneTest {

    private final DdlSchemaParser ddlParser = new DdlSchemaParser();
    private final SyntheticDataGenerator generator = new SyntheticDataGenerator();

    @Test
    void temporalFkContainmentCoalesceAndOpenEndClamping() throws Exception {
        String ddl = """
                CREATE TABLE orgs (
                    id INT PRIMARY KEY,
                    created_at DATE NOT NULL,
                    closed_at DATE
                );
                CREATE TABLE contracts (
                    id INT PRIMARY KEY,
                    org_id INT NOT NULL REFERENCES orgs(id),
                    start_date DATE NOT NULL,
                    end_date DATE NOT NULL
                );
                CREATE TABLE schedules (
                    id INT PRIMARY KEY,
                    org_id INT NOT NULL REFERENCES orgs(id),
                    slot_start DATE NOT NULL,
                    slot_end DATE NOT NULL
                );
                """;
        SchemaModel schema = ddlParser.parse(ddl, DialectType.POSTGRESQL);

        ProjectConfig cfg = new ProjectConfig();
        cfg.setSchemaVersion("0.8");
        cfg.setSeed(777L);
        cfg.setReferenceDate("2025-06-15");

        TableConfig orgTc = new TableConfig();
        orgTc.setRows(20);
        ColumnRuleConfig orgCreated = new ColumnRuleConfig();
        orgCreated.setType(GeneratorType.RANGE);
        orgCreated.setStartDate("2023-01-01");
        orgCreated.setEndDate("2024-06-01");
        ColumnRuleConfig orgClosed = new ColumnRuleConfig();
        orgClosed.setType(GeneratorType.RANGE);
        orgClosed.setStartDate("2024-07-01");
        orgClosed.setEndDate("2025-05-01");
        orgClosed.setNullRate(0.5);
        orgTc.setColumns(new LinkedHashMap<>(Map.of("created_at", orgCreated, "closed_at", orgClosed)));
        cfg.getTables().put("orgs", orgTc);

        TableConfig contractTc = new TableConfig();
        contractTc.setParentTable("orgs");
        contractTc.setMinPerParent(3);
        contractTc.setMaxPerParent(3);
        ColumnRuleConfig cStart = new ColumnRuleConfig();
        cStart.setType(GeneratorType.RANGE);
        cStart.setStartDate("parent.created_at");
        cStart.setEndDate("COALESCE(parent.closed_at, 9999-12-31)");
        ColumnRuleConfig cEnd = new ColumnRuleConfig();
        cEnd.setType(GeneratorType.RANGE);
        cEnd.setStartDate("2026-01-01");
        cEnd.setEndDate("COALESCE(parent.closed_at, TODAY)");
        contractTc.setColumns(new LinkedHashMap<>(Map.of("start_date", cStart, "end_date", cEnd)));
        cfg.getTables().put("contracts", contractTc);

        TableConfig schedTc = new TableConfig();
        schedTc.setParentTable("orgs");
        schedTc.setMinPerParent(4);
        schedTc.setMaxPerParent(4);
        NonOverlappingRangeConfig nr = new NonOverlappingRangeConfig();
        nr.setName("org_slots");
        nr.setPartitionColumns(List.of("org_id"));
        nr.setStartColumn("slot_start");
        nr.setEndColumn("slot_end");
        nr.setAnchorDateExpression("parent.created_at");
        nr.setMaxEndDateExpression("COALESCE(parent.closed_at, TODAY)");
        nr.setMinDurationDays(10);
        nr.setMaxDurationDays(20);
        schedTc.setNonOverlappingRanges(List.of(nr));
        cfg.getTables().put("schedules", schedTc);

        RowSink.InMemory sink = new RowSink.InMemory();
        generator.generate(schema, cfg, sink);

        Map<Integer, Map<String, Object>> orgById = new HashMap<>();
        List<GeneratedRow> orgRows = sink.rowsFor(schema.findTable("orgs").orElseThrow().id());
        assertThat(orgRows).hasSize(20);
        for (GeneratedRow row : orgRows) {
            orgById.put(((Number) row.get("id")).intValue(), row.values());
        }
        LocalDate ref = LocalDate.of(2025, 6, 15);
        List<GeneratedRow> contractRows = sink.rowsFor(schema.findTable("contracts").orElseThrow().id());
        assertThat(contractRows).hasSize(60);
        for (GeneratedRow row : contractRows) {
            Map<String, Object> parent = orgById.get(((Number) row.get("org_id")).intValue());
            LocalDate pCreated = (LocalDate) parent.get("created_at");
            LocalDate pClosed = (LocalDate) parent.get("closed_at");
            LocalDate cs = (LocalDate) row.get("start_date");
            LocalDate ce = (LocalDate) row.get("end_date");
            LocalDate expectedMax = pClosed != null ? pClosed : ref;
            assertThat(cs).isAfterOrEqualTo(pCreated);
            assertThat(cs.isAfter(expectedMax) && pClosed != null).isFalse();
            assertThat(ce).isNotNull();
            assertThat(ce.getYear()).isLessThan(9999);
            if (pClosed != null) {
                assertThat(cs).isBeforeOrEqualTo(pClosed);
            }
        }
        List<GeneratedRow> schedRows = sink.rowsFor(schema.findTable("schedules").orElseThrow().id());
        assertThat(schedRows).hasSize(80);
        for (GeneratedRow row : schedRows) {
            Map<String, Object> parent = orgById.get(((Number) row.get("org_id")).intValue());
            LocalDate pClosed = (LocalDate) parent.get("closed_at");
            LocalDate ss = (LocalDate) row.get("slot_start");
            LocalDate se = (LocalDate) row.get("slot_end");
            if (ss != null && se != null) {
                assertThat(se).isAfterOrEqualTo(ss);
                if (pClosed != null) {
                    assertThat(ss).isBeforeOrEqualTo(pClosed);
                }
            }
        }
    }

    @Test
    void runningBalanceStateAccumulatorsOrdinalAndBigDecimalPathsAndValidation() throws Exception {
        String ddl = """
                CREATE TABLE accounts (
                    id INT PRIMARY KEY
                );
                CREATE TABLE ledger (
                    id INT PRIMARY KEY,
                    account_id INT NOT NULL REFERENCES accounts(id),
                    delta DECIMAL(12, 2) NOT NULL,
                    balance_before DECIMAL(12, 2) NOT NULL,
                    balance_after DECIMAL(12, 2) NOT NULL
                );
                CREATE TABLE partitioned_ledger (
                    id INT PRIMARY KEY,
                    account_id INT NOT NULL REFERENCES accounts(id),
                    sub_bucket VARCHAR(8) NOT NULL,
                    delta DECIMAL(24, 4) NOT NULL,
                    balance_after DECIMAL(24, 4) NOT NULL
                );
                """;
        SchemaModel schema = ddlParser.parse(ddl, DialectType.POSTGRESQL);

        ProjectConfig cfg = new ProjectConfig();
        cfg.setSchemaVersion("0.8");
        cfg.setSeed(101L);

        TableConfig acctTc = new TableConfig();
        acctTc.setRows(10);
        cfg.getTables().put("accounts", acctTc);

        TableConfig ledgerTc = new TableConfig();
        ledgerTc.setParentTable("accounts");
        ledgerTc.setMinPerParent(8);
        ledgerTc.setMaxPerParent(8);
        LedgerAccumulatorConfig acc1 = new LedgerAccumulatorConfig();
        acc1.setName("acct_bal");
        acc1.setParentTable("accounts");
        acc1.setDeltaColumn("delta");
        acc1.setBalanceBeforeColumn("balance_before");
        acc1.setBalanceAfterColumn("balance_after");
        acc1.setInitialBalance(new BigDecimal("100.00"));
        acc1.setMinBalance(new BigDecimal("0.00"));
        acc1.setMaxBalance(new BigDecimal("350.00"));
        acc1.setDeltaMin(new BigDecimal("-80.00"));
        acc1.setDeltaMax(new BigDecimal("90.00"));
        acc1.setScale(2);
        ledgerTc.setStateAccumulators(List.of(acc1));
        cfg.getTables().put("ledger", ledgerTc);

        TableConfig partTc = new TableConfig();
        partTc.setParentTable("accounts");
        partTc.setMinPerParent(4);
        partTc.setMaxPerParent(4);
        ColumnRuleConfig bucketRule = new ColumnRuleConfig();
        bucketRule.setType(GeneratorType.CODE_SET);
        bucketRule.setValues(List.of(
                new ColumnRuleConfig.WeightedValue("A", 1),
                new ColumnRuleConfig.WeightedValue("B", 1)));
        partTc.getColumns().put("sub_bucket", bucketRule);
        LedgerAccumulatorConfig acc2 = new LedgerAccumulatorConfig();
        acc2.setName("big_bal");
        acc2.setParentTable("accounts");
        acc2.setPartitionColumns(List.of("account_id", "sub_bucket"));
        acc2.setDeltaColumn("delta");
        acc2.setBalanceAfterColumn("balance_after");
        acc2.setInitialBalance(new BigDecimal("500.0000"));
        acc2.setMinBalance(new BigDecimal("0.0000"));
        acc2.setMaxBalance(new BigDecimal("1000.0000"));
        acc2.setScale(4);
        partTc.setStateAccumulators(List.of(acc2));
        cfg.getTables().put("partitioned_ledger", partTc);

        RowSink.InMemory sink = new RowSink.InMemory();
        generator.generate(schema, cfg, sink);

        Map<Integer, BigDecimal> expectedPrev = new HashMap<>();
        List<GeneratedRow> ledgerRows = sink.rowsFor(schema.findTable("ledger").orElseThrow().id());
        assertThat(ledgerRows).hasSize(80);
        for (GeneratedRow row : ledgerRows) {
            int acctId = ((Number) row.get("account_id")).intValue();
            BigDecimal before = (BigDecimal) row.get("balance_before");
            BigDecimal delta = (BigDecimal) row.get("delta");
            BigDecimal after = (BigDecimal) row.get("balance_after");
            BigDecimal prev = expectedPrev.getOrDefault(acctId, new BigDecimal("100.00"));
            assertThat(before).isEqualByComparingTo(prev);
            assertThat(before.add(delta)).isEqualByComparingTo(after);
            assertThat(after).isBetween(new BigDecimal("0.00"), new BigDecimal("350.00"));
            expectedPrev.put(acctId, after);
        }

        List<GeneratedRow> partLedgerRows = sink.rowsFor(schema.findTable("partitioned_ledger").orElseThrow().id());
        assertThat(partLedgerRows).hasSize(40);
        for (GeneratedRow row : partLedgerRows) {
            BigDecimal after = (BigDecimal) row.get("balance_after");
            assertThat(after).isBetween(new BigDecimal("0.0000"), new BigDecimal("1000.0000"));
        }

        // Validation check: initialBalance < minBalance must fail fast
        acc1.setInitialBalance(new BigDecimal("-10.00"));
        assertThatThrownBy(() -> generator.generate(schema, cfg, new RowSink.InMemory()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("initialBalance < minBalance");
    }

    @Property(tries = 12)
    void runningBalanceNeverExitsBoundsAcrossArbitrarySteps(
            @ForAll @IntRange(min = 50, max = 500) int minCents,
            @ForAll @IntRange(min = 1000, max = 5000) int maxCents,
            @ForAll("seedGen") long seed
    ) throws Exception {
        String ddl = """
                CREATE TABLE wallets (id INT PRIMARY KEY);
                CREATE TABLE tx (
                    id INT PRIMARY KEY,
                    wallet_id INT NOT NULL REFERENCES wallets(id),
                    delta DECIMAL(10, 2) NOT NULL,
                    balance_before DECIMAL(10, 2) NOT NULL,
                    balance_after DECIMAL(10, 2) NOT NULL
                );
                """;
        SchemaModel schema = ddlParser.parse(ddl, DialectType.POSTGRESQL);
        BigDecimal min = BigDecimal.valueOf(minCents, 2);
        BigDecimal max = BigDecimal.valueOf(maxCents, 2);
        BigDecimal init = min.add(max).divide(BigDecimal.valueOf(2), 2, RoundingMode.HALF_UP);

        ProjectConfig cfg = new ProjectConfig();
        cfg.setSchemaVersion("0.8");
        cfg.setSeed(seed);
        TableConfig wTc = new TableConfig();
        wTc.setRows(4);
        cfg.getTables().put("wallets", wTc);

        TableConfig tTc = new TableConfig();
        tTc.setParentTable("wallets");
        tTc.setMinPerParent(15);
        tTc.setMaxPerParent(15);
        LedgerAccumulatorConfig la = new LedgerAccumulatorConfig();
        la.setName("w_bal");
        la.setParentTable("wallets");
        la.setDeltaColumn("delta");
        la.setBalanceBeforeColumn("balance_before");
        la.setBalanceAfterColumn("balance_after");
        la.setInitialBalance(init);
        la.setMinBalance(min);
        la.setMaxBalance(max);
        la.setDeltaMin(new BigDecimal("-40.00"));
        la.setDeltaMax(new BigDecimal("40.00"));
        la.setScale(2);
        tTc.setStateAccumulators(List.of(la));
        cfg.getTables().put("tx", tTc);

        RowSink.InMemory sink = new RowSink.InMemory();
        generator.generate(schema, cfg, sink);
        List<GeneratedRow> txRows = sink.rowsFor(schema.findTable("tx").orElseThrow().id());
        assertThat(txRows).hasSize(60);
        for (GeneratedRow row : txRows) {
            BigDecimal b = (BigDecimal) row.get("balance_before");
            BigDecimal d = (BigDecimal) row.get("delta");
            BigDecimal a = (BigDecimal) row.get("balance_after");
            assertThat(b.add(d)).isEqualByComparingTo(a);
            assertThat(a).isBetween(min, max);
        }
    }

    @Provide
    Arbitrary<Long> seedGen() {
        return Arbitraries.longs().between(1L, 100_000L);
    }

    @Test
    void multiHopScopedFkAndExcludeUsingGistAcrossAlterAndWithAdditionalFk() throws Exception {
        String ddl = """
                CREATE TABLE orgs (id INT PRIMARY KEY);
                CREATE TABLE depts (id INT PRIMARY KEY, org_id INT NOT NULL REFERENCES orgs(id));
                CREATE TABLE teams (id INT PRIMARY KEY, dept_id INT NOT NULL REFERENCES depts(id));
                CREATE TABLE projects (id INT PRIMARY KEY, org_id INT NOT NULL REFERENCES orgs(id));
                CREATE TABLE tasks (
                    id INT PRIMARY KEY,
                    project_id INT NOT NULL REFERENCES projects(id),
                    team_id INT NOT NULL REFERENCES teams(id),
                    start_dt DATE NOT NULL,
                    end_dt DATE NOT NULL,
                    room_id INT NOT NULL,
                    EXCLUDE USING gist (room_id WITH =, daterange(start_dt, end_dt) WITH &&)
                );
                CREATE TABLE bookings (
                    id INT PRIMARY KEY,
                    room_id INT NOT NULL,
                    checkin TIMESTAMP NOT NULL,
                    checkout TIMESTAMP NOT NULL
                );
                ALTER TABLE bookings ADD CONSTRAINT no_overlap_booking
                    EXCLUDE USING gist (room_id WITH =, tstzrange(checkin, checkout, '[)') WITH &&);
                """;
        SchemaModel schema = ddlParser.parse(ddl, DialectType.POSTGRESQL);

        TableDef tasks = schema.findTable("tasks").orElseThrow();
        assertThat(tasks.exclusionConstraints()).hasSize(1);
        assertThat(tasks.exclusionConstraints().getFirst().partitionColumns()).containsExactly("room_id");
        // Verify TableDef.withAdditionalForeignKey preserves exclusionConstraints
        TableDef copyWithFk = tasks.withAdditionalForeignKey(tasks.foreignKeys().getFirst());
        assertThat(copyWithFk.exclusionConstraints()).hasSize(1);

        TableDef bookings = schema.findTable("bookings").orElseThrow();
        assertThat(bookings.exclusionConstraints()).hasSize(1);
        assertThat(bookings.exclusionConstraints().getFirst().name()).isEqualTo("no_overlap_booking");

        // Verify SmartRuleSuggester emits NonOverlappingRangeConfig(maxConcurrent = 1)
        SmartRuleSuggester.SuggestionResult suggested = new SmartRuleSuggester().suggest(schema, new ProjectConfig());
        assertThat(suggested.suggestedConfig().findTableConfig(tasks.id()).orElseThrow().getNonOverlappingRanges())
                .anySatisfy(nr -> {
                    assertThat(nr.getStartColumn()).isEqualTo("start_dt");
                    assertThat(nr.getEndColumn()).isEqualTo("end_dt");
                    assertThat(nr.getMaxConcurrent()).isEqualTo(1);
                });

        // Multi-hop ScopedForeignKeyConfig: team_id -> depts -> orgs == fk.project_id.org_id
        ProjectConfig cfg = new ProjectConfig();
        cfg.setSchemaVersion("0.8");
        cfg.setSeed(303L);
        for (String root : List.of("orgs", "depts", "teams", "projects")) {
            TableConfig tc = new TableConfig();
            tc.setRows(root.equals("orgs") ? 5 : 20);
            cfg.getTables().put(root, tc);
        }
        TableConfig tasksTc = new TableConfig();
        tasksTc.setRows(30);
        ColumnRuleConfig roomRule = new ColumnRuleConfig();
        roomRule.setType(GeneratorType.RANGE);
        roomRule.setMin(BigDecimal.ONE);
        roomRule.setMax(BigDecimal.valueOf(3));
        tasksTc.getColumns().put("room_id", roomRule);
        ScopedForeignKeyConfig sfk = new ScopedForeignKeyConfig();
        sfk.setName("same_org_via_team");
        sfk.setFkColumns(List.of("team_id"));
        sfk.setLocalColumn("fk.project_id.org_id");
        sfk.setMatchColumn("dept_id.org_id");
        tasksTc.setScopedForeignKeys(List.of(sfk));
        cfg.getTables().put("tasks", tasksTc);

        TableConfig bookingsTc = new TableConfig();
        bookingsTc.setRows(10);
        ColumnRuleConfig bRoom = new ColumnRuleConfig();
        bRoom.setType(GeneratorType.CONSTANT);
        bRoom.setConstantValue(1);
        bookingsTc.getColumns().put("room_id", bRoom);
        cfg.getTables().put("bookings", bookingsTc);

        RowSink.InMemory sink = new RowSink.InMemory();
        generator.generate(schema, cfg, sink);

        Map<Integer, Integer> deptToOrg = new HashMap<>();
        for (GeneratedRow r : sink.rowsFor(schema.findTable("depts").orElseThrow().id())) {
            deptToOrg.put(((Number) r.get("id")).intValue(), ((Number) r.get("org_id")).intValue());
        }
        Map<Integer, Integer> teamToOrg = new HashMap<>();
        for (GeneratedRow r : sink.rowsFor(schema.findTable("teams").orElseThrow().id())) {
            teamToOrg.put(((Number) r.get("id")).intValue(), deptToOrg.get(((Number) r.get("dept_id")).intValue()));
        }
        Map<Integer, Integer> projToOrg = new HashMap<>();
        for (GeneratedRow r : sink.rowsFor(schema.findTable("projects").orElseThrow().id())) {
            projToOrg.put(((Number) r.get("id")).intValue(), ((Number) r.get("org_id")).intValue());
        }
        List<GeneratedRow> taskRows = sink.rowsFor(schema.findTable("tasks").orElseThrow().id());
        assertThat(taskRows).hasSize(30);
        for (GeneratedRow r : taskRows) {
            int teamOrg = teamToOrg.get(((Number) r.get("team_id")).intValue());
            int projOrg = projToOrg.get(((Number) r.get("project_id")).intValue());
            assertThat(teamOrg).isEqualTo(projOrg);
        }
    }

    @Test
    void localeIdentity40CountriesMod97IbanNonIbanGuardsAndSmartSuggestion() throws Exception {
        assertThat(LocaleIdentityCatalog.allCountries()).hasSize(40);
        for (LocaleIdentityCatalog.CountryIdentity id : LocaleIdentityCatalog.allCountries()) {
            assertThat(id.countryCode()).hasSize(2);
            assertThat(id.currency()).hasSize(3);
            assertThat(id.timezone()).contains("/");
            if (id.supportsIban()) {
                String iban = LocaleIdentityCatalog.generateIban(id, new Random(42));
                assertThat(iban).startsWith(id.ibanCountryCode());
                assertThat(iban).hasSize(id.ibanLength());
                assertThat(LocaleIdentityCatalog.isValidIban(iban)).isTrue();
            } else {
                assertThat(Set.of("US", "CA", "JP", "AU", "IN", "CN", "MX", "SG", "HK", "KR", "NZ", "AR", "CL", "CO", "ZA"))
                        .contains(id.countryCode());
                assertThat(LocaleIdentityCatalog.generateIban(id, new Random(42))).isNull();
            }
        }

        String ddl = """
                CREATE TABLE kyc_profiles (
                    id INT PRIMARY KEY,
                    country VARCHAR(4) NOT NULL,
                    currency VARCHAR(4) NOT NULL,
                    phone VARCHAR(32) NOT NULL,
                    postal_code VARCHAR(16) NOT NULL,
                    timezone VARCHAR(64) NOT NULL,
                    iban VARCHAR(40)
                );
                """;
        SchemaModel schema = ddlParser.parse(ddl, DialectType.POSTGRESQL);

        SmartRuleSuggester.SuggestionResult suggested = new SmartRuleSuggester().suggest(schema, new ProjectConfig());
        TableId kycId = schema.findTable("kyc_profiles").orElseThrow().id();
        TableConfig suggestedTc = suggested.suggestedConfig().findTableConfig(kycId).orElseThrow();
        assertThat(suggestedTc.getCorrelatedGroups())
                .anyMatch(g -> "LOCALE_IDENTITY".equalsIgnoreCase(g.getType()));

        // Force explicit country CODE_SET covering US (non-IBAN) and DE (IBAN)
        ProjectConfig cfg = new ProjectConfig();
        cfg.setSchemaVersion("0.8");
        cfg.setSeed(99L);
        TableConfig tc = new TableConfig();
        tc.setRows(20);
        ColumnRuleConfig countryRule = new ColumnRuleConfig();
        countryRule.setType(GeneratorType.CODE_SET);
        countryRule.setValues(List.of(
                new ColumnRuleConfig.WeightedValue("US", 1),
                new ColumnRuleConfig.WeightedValue("DE", 1)));
        tc.getColumns().put("country", countryRule);
        TableConfig.CorrelatedGroupConfig grp = new TableConfig.CorrelatedGroupConfig();
        grp.setType("LOCALE_IDENTITY");
        grp.setColumns(Map.of(
                "country", "country", "currency", "currency", "phone", "phone",
                "postalCode", "postal_code", "timezone", "timezone", "iban", "iban"));
        tc.setCorrelatedGroups(List.of(grp));
        cfg.getTables().put("kyc_profiles", tc);

        RowSink.InMemory sink = new RowSink.InMemory();
        generator.generate(schema, cfg, sink);

        List<GeneratedRow> kycRows = sink.rowsFor(kycId);
        assertThat(kycRows).hasSize(20);
        for (GeneratedRow row : kycRows) {
            String c = (String) row.get("country");
            if ("US".equals(c)) {
                assertThat(row.get("currency")).isEqualTo("USD");
                assertThat((String) row.get("phone")).startsWith("+1-");
                assertThat(row.get("iban")).isNull();
            } else {
                assertThat(c).isEqualTo("DE");
                assertThat(row.get("currency")).isEqualTo("EUR");
                String iban = (String) row.get("iban");
                assertThat(iban).startsWith("DE");
                assertThat(LocaleIdentityCatalog.isValidIban(iban)).isTrue();
            }
        }
    }

    @Test
    void fxBalancedPairsConditionalWhenAndTieredBracketDependencyOrdering() throws Exception {
        String ddl = """
                CREATE TABLE batches (
                    id INT PRIMARY KEY,
                    is_active BOOLEAN NOT NULL
                );
                CREATE TABLE entries (
                    id INT PRIMARY KEY,
                    batch_id INT NOT NULL REFERENCES batches(id),
                    entry_side VARCHAR(4),
                    base_amount DECIMAL(12, 2),
                    foreign_amount DECIMAL(14, 2),
                    fx_rate DECIMAL(12, 6),
                    currency VARCHAR(4),
                    gross_amt DECIMAL(10, 2) NOT NULL,
                    fee_amt DECIMAL(10, 2) NOT NULL
                );
                """;
        SchemaModel schema = ddlParser.parse(ddl, DialectType.POSTGRESQL);

        ProjectConfig cfg = new ProjectConfig();
        cfg.setSchemaVersion("0.8");
        cfg.setSeed(505L);

        TableConfig bTc = new TableConfig();
        bTc.setRows(10);
        ColumnRuleConfig activeRule = new ColumnRuleConfig();
        activeRule.setType(GeneratorType.CODE_SET);
        activeRule.setValues(List.of(
                new ColumnRuleConfig.WeightedValue("true", 8),
                new ColumnRuleConfig.WeightedValue("false", 2)));
        bTc.getColumns().put("is_active", activeRule);
        cfg.getTables().put("batches", bTc);

        TableConfig eTc = new TableConfig();
        eTc.setParentTable("batches");
        eTc.setMinPerParent(4);
        eTc.setMaxPerParent(4);
        SiblingSplitConfig split = new SiblingSplitConfig();
        split.setName("fx_pairs");
        split.setMode("FX_BALANCED_PAIRS");
        split.setColumn("base_amount");
        split.setDebitCreditColumn("entry_side");
        split.setForeignAmountColumn("foreign_amount");
        split.setFxRateColumn("fx_rate");
        split.setCurrencyColumn("currency");
        split.setBaseCurrency("USD");
        split.setWhen("#parent['is_active'] == true");
        eTc.setSiblingSplits(List.of(split));

        // COMPUTED gross_amt -> TIERED_BRACKET fee_amt (depends on COMPUTED column!)
        ColumnRuleConfig grossRule = new ColumnRuleConfig();
        grossRule.setType(GeneratorType.COMPUTED);
        grossRule.setExpression("#row['id'] * 100");
        ColumnRuleConfig feeRule = new ColumnRuleConfig();
        feeRule.setType(GeneratorType.TIERED_BRACKET);
        feeRule.setInputColumn("gross_amt");
        feeRule.setScale(2);
        feeRule.setBrackets(List.of(
                ColumnRuleConfig.BracketTier.of(new BigDecimal("1000"), new BigDecimal("0.10"), BigDecimal.ZERO),
                ColumnRuleConfig.BracketTier.of(new BigDecimal("3000"), new BigDecimal("0.05"), new BigDecimal("25.00")),
                ColumnRuleConfig.BracketTier.of(null, new BigDecimal("0.02"), BigDecimal.ZERO)
        ));
        eTc.setColumns(new LinkedHashMap<>(Map.of("gross_amt", grossRule, "fee_amt", feeRule)));
        cfg.getTables().put("entries", eTc);

        RowSink.InMemory sink = new RowSink.InMemory();
        generator.generate(schema, cfg, sink);

        Map<Integer, Boolean> batchActive = new HashMap<>();
        for (GeneratedRow row : sink.rowsFor(schema.findTable("batches").orElseThrow().id())) {
            batchActive.put(((Number) row.get("id")).intValue(), Boolean.TRUE.equals(row.get("is_active")));
        }

        Map<Integer, BigDecimal> drSumByBatch = new HashMap<>();
        Map<Integer, BigDecimal> crSumByBatch = new HashMap<>();
        List<GeneratedRow> entryRows = sink.rowsFor(schema.findTable("entries").orElseThrow().id());
        assertThat(entryRows).hasSize(40);
        for (GeneratedRow row : entryRows) {
            int bid = ((Number) row.get("batch_id")).intValue();
            if (Boolean.TRUE.equals(batchActive.get(bid))) {
                BigDecimal base = (BigDecimal) row.get("base_amount");
                BigDecimal foreign = (BigDecimal) row.get("foreign_amount");
                BigDecimal rate = (BigDecimal) row.get("fx_rate");
                assertThat(foreign.multiply(rate).setScale(2, RoundingMode.HALF_UP)).isEqualByComparingTo(base);
                if ("DR".equals(row.get("entry_side"))) {
                    drSumByBatch.merge(bid, base, BigDecimal::add);
                } else {
                    crSumByBatch.merge(bid, base, BigDecimal::add);
                }
            }
            // Verify ColumnValueGenerator fallback TIERED_BRACKET matches CompiledColumnPlan
            TableDef entriesDef = schema.findTable("entries").orElseThrow();
            BigDecimal directFee = (BigDecimal) new ColumnValueGenerator()
                    .generate(entriesDef, entriesDef.findColumn("fee_amt").orElseThrow(), feeRule, 0L,
                            new CounterRng(1L), null, row.values(), 0.0).value();
            assertThat((BigDecimal) row.get("fee_amt")).isEqualByComparingTo(directFee);
        }

        for (Integer bid : drSumByBatch.keySet()) {
            assertThat(drSumByBatch.get(bid)).isEqualByComparingTo(crSumByBatch.get(bid));
        }
    }
}
