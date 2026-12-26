package dev.sdg.core.generator;

import dev.sdg.core.config.*;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.parser.DdlSchemaParser;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.schema.TableId;
import dev.sdg.core.stats.HolidayCalendarBitset;
import dev.sdg.core.stats.SeasonalTemporalDistribution;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * End-to-end verification for Constructive Universal Invariants 7..12:
 * HolidayCalendarBitset + SEASONAL_CACHE fingerprint isolation, outer-loop ChaosInjectorRowSink,
 * {{#repeat split=...}} JSON payloads, acyclic retry-safe dagEdges, soft-delete cascades, and
 * weighted + tenant-scoped polymorphic FKs.
 */
class UniversalInvariantsPartTwoTest {

    private final DdlSchemaParser ddlParser = new DdlSchemaParser();
    private final SyntheticDataGenerator generator = new SyntheticDataGenerator();

    @Test
    void holidayCalendarBitsetSeasonalZeroingAndCacheFingerprintIsolation() throws Exception {
        HolidayCalendarConfig calCfg = new HolidayCalendarConfig();
        calCfg.setPresets(List.of(HolidayCalendarConfig.HolidayPreset.NYSE, HolidayCalendarConfig.HolidayPreset.US_FEDERAL));
        calCfg.setCustomDates(List.of("2025-07-07", "2055-01-15")); // inside & overflow outside 1995..2049
        calCfg.setExcludeDates(List.of("2025-07-04"));

        HolidayCalendarBitset bitset = HolidayCalendarBitset.fromConfig(calCfg);
        assertThat(bitset.bitsetByteSize()).isEqualTo(2512); // ~2.4 KB (314 longs)
        assertThat(bitset.isHoliday(LocalDate.of(2025, 12, 25))).isTrue();
        assertThat(bitset.isHoliday(LocalDate.of(2025, 4, 18))).isTrue(); // Good Friday NYSE
        assertThat(bitset.isHoliday(LocalDate.of(2025, 7, 7))).isTrue();  // custom
        assertThat(bitset.isHoliday(LocalDate.of(2055, 1, 15))).isTrue(); // overflow
        assertThat(bitset.isHoliday(LocalDate.of(2025, 7, 4))).isFalse(); // excluded
        assertThat(bitset.isBusinessDay(LocalDate.of(2025, 12, 25))).isFalse();

        // Zero business days throws cleanly
        HolidayCalendarConfig allHolidays = new HolidayCalendarConfig();
        allHolidays.setCustomDates(List.of("2025-03-03", "2025-03-04"));
        HolidayCalendarBitset tiny = HolidayCalendarBitset.fromConfig(allHolidays);
        SeasonalPatternConfig pat = new SeasonalPatternConfig();
        pat.setPreset("BUSINESS_HOURS");
        assertThatThrownBy(() -> SeasonalTemporalDistribution.create(
                LocalDate.of(2025, 3, 3), LocalDate.of(2025, 3, 4), pat, true, LocalDate.of(2025, 3, 1), tiny))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("No business days available");

        // Cache key isolation: same date range, different holidayCalendar must never collide
        String ddl = "CREATE TABLE settlements (id INT PRIMARY KEY, settle_date DATE NOT NULL);";
        SchemaModel schema = ddlParser.parse(ddl, DialectType.POSTGRESQL);

        ProjectConfig cfg = new ProjectConfig();
        cfg.setSchemaVersion("0.8");
        cfg.setSeed(17L);
        HolidayCalendarConfig singleMonth = new HolidayCalendarConfig();
        singleMonth.setPresets(List.of(HolidayCalendarConfig.HolidayPreset.NYSE));
        singleMonth.setCustomDates(List.of("2025-12-26", "2025-12-29", "2025-12-30", "2025-12-31"));
        cfg.setHolidayCalendar(singleMonth);

        TableConfig tc = new TableConfig();
        tc.setRows(60);
        ColumnRuleConfig r = new ColumnRuleConfig();
        r.setType(GeneratorType.RANGE);
        r.setStartDate("2025-12-24");
        r.setEndDate("2025-12-31");
        r.setBusinessDaysOnly(true);
        r.setDistribution("SEASONAL");
        r.setSeasonalPattern(pat);
        tc.getColumns().put("settle_date", r);
        cfg.getTables().put("settlements", tc);

        RowSink.InMemory sink = new RowSink.InMemory();
        generator.generate(schema, cfg, sink);
        HolidayCalendarBitset effBitset = HolidayCalendarBitset.fromConfig(singleMonth);
        List<GeneratedRow> settleRows = sink.rowsFor(schema.findTable("settlements").orElseThrow().id());
        assertThat(settleRows).hasSize(60);
        for (GeneratedRow row : settleRows) {
            LocalDate d = (LocalDate) row.get("settle_date");
            assertThat(d.getDayOfWeek()).isNotIn(DayOfWeek.SATURDAY, DayOfWeek.SUNDAY);
            assertThat(effBitset.isHoliday(d)).isFalse();
        }
    }

    @Test
    void chaosInjectorRowSinkParallelComponentsAndManifest() throws Exception {
        String ddl = """
                CREATE TABLE comp_a (
                    id INT PRIMARY KEY,
                    amount DECIMAL(10, 2) NOT NULL,
                    code VARCHAR(10) NOT NULL,
                    created_at DATE NOT NULL
                );
                CREATE TABLE comp_b (
                    id INT PRIMARY KEY,
                    ref_id INT REFERENCES comp_a(id),
                    note VARCHAR(20) NOT NULL
                );
                CREATE TABLE comp_isolated (
                    id INT PRIMARY KEY,
                    label VARCHAR(12) NOT NULL
                );
                """;
        SchemaModel schema = ddlParser.parse(ddl, DialectType.POSTGRESQL);

        ProjectConfig cfg = new ProjectConfig();
        cfg.setSchemaVersion("0.8");
        cfg.setSeed(888L);
        cfg.setWorkers(2); // triggers ComponentParallelExecutor across 2 disjoint components!
        ChaosConfig chaos = new ChaosConfig();
        chaos.setEnabled(true);
        chaos.setRate(0.25);
        chaos.setMaxInjections(30);
        chaos.setModes(List.of(
                ChaosConfig.ChaosMode.NULL_NON_NULLABLE,
                ChaosConfig.ChaosMode.NUMERIC_OUTLIER,
                ChaosConfig.ChaosMode.STRING_TRUNCATE_OVERFLOW,
                ChaosConfig.ChaosMode.BAD_DATE_FORMAT,
                ChaosConfig.ChaosMode.DUPLICATE_ROW,
                ChaosConfig.ChaosMode.FK_ORPHAN));
        cfg.setChaos(chaos);
        for (String t : List.of("comp_a", "comp_b", "comp_isolated")) {
            TableConfig tc = new TableConfig();
            tc.setRows(40);
            cfg.getTables().put(t, tc);
        }

        RowSink.InMemory sink = new RowSink.InMemory();
        List<RowSink.InMemory> forks = Collections.synchronizedList(new ArrayList<>());
        RowSink parallelSink = new RowSink() {
            @Override public void onTableStart(dev.sdg.core.schema.TableDef t, TableMode m) { sink.onTableStart(t, m); }
            @Override public void onRow(GeneratedRow row) { sink.onRow(row); }
            @Override public void onDeferredUpdate(TableId id, Map<String, Object> pk, Map<String, Object> fk) { sink.onDeferredUpdate(id, pk, fk); }
            @Override public void onTableEnd(dev.sdg.core.schema.TableDef t, long count) { sink.onTableEnd(t, count); }
            @Override public void flush() { sink.flush(); }
            @Override public boolean supportsParallelComponents() { return true; }
            @Override public RowSink forkForComponent(int componentIndex) {
                RowSink.InMemory f = new RowSink.InMemory();
                forks.add(f);
                return f;
            }
        };
        QualityReport report = generator.generate(schema, cfg, parallelSink);

        assertThat(forks).hasSize(2);
        assertThat(report.chaosManifest()).isNotNull();
        assertThat(report.chaosManifest().enabled()).isTrue();
        assertThat(report.chaosManifest().totalRowsObserved()).isGreaterThanOrEqualTo(120L);
        assertThat(report.chaosManifest().totalInjections()).isBetween(1L, 30L);
        assertThat(report.chaosManifest().countsByMode()).isNotEmpty();
        assertThat(report.chaosManifest().injections()).isNotEmpty();
    }

    @Test
    void repeatSplitJsonPayloadMatchesExactRowTotal() throws Exception {
        String ddl = """
                CREATE TABLE invoices (
                    id INT PRIMARY KEY,
                    total_amt DECIMAL(10, 2) NOT NULL,
                    items_json JSON NOT NULL
                );
                """;
        SchemaModel schema = ddlParser.parse(ddl, DialectType.POSTGRESQL);

        ProjectConfig cfg = new ProjectConfig();
        cfg.setSchemaVersion("0.8");
        cfg.setSeed(2025L);
        TableConfig tc = new TableConfig();
        tc.setRows(15);
        ColumnRuleConfig tot = new ColumnRuleConfig();
        tot.setType(GeneratorType.RANGE);
        tot.setMin(new BigDecimal("25.00"));
        tot.setMax(new BigDecimal("400.00"));
        tot.setScale(2);
        ColumnRuleConfig json = new ColumnRuleConfig();
        json.setType(GeneratorType.PAYLOAD);
        json.setPayloadFormat("JSON");
        json.setPayloadTemplate("{\"total\":{{row.total_amt}},\"lines\":[{{#repeat count=2..4 split=row.total_amt as=it scale=2 sep=,}}{\"idx\":{{it.index}},\"amt\":{{it.amount}}}{{/repeat}}]}");
        tc.setColumns(new LinkedHashMap<>(Map.of("total_amt", tot, "items_json", json)));
        cfg.getTables().put("invoices", tc);

        RowSink.InMemory sink = new RowSink.InMemory();
        generator.generate(schema, cfg, sink);

        JsonMapper mapper = JsonMapper.builder().build();
        List<GeneratedRow> invRows = sink.rowsFor(schema.findTable("invoices").orElseThrow().id());
        assertThat(invRows).hasSize(15);
        for (GeneratedRow row : invRows) {
            BigDecimal expected = (BigDecimal) row.get("total_amt");
            JsonNode tree = mapper.readTree((String) row.get("items_json"));
            JsonNode lines = tree.get("lines");
            assertThat(lines.size()).isBetween(2, 4);
            BigDecimal sum = BigDecimal.ZERO;
            for (JsonNode n : lines) {
                sum = sum.add(n.get("amt").decimalValue());
            }
            assertThat(sum).isEqualByComparingTo(expected);
        }
    }

    @Test
    void acyclicDagEdgesStayCycleFreeAndRetrySafe() throws Exception {
        String ddl = """
                CREATE TABLE nodes (id INT PRIMARY KEY);
                CREATE TABLE edges (
                    id INT PRIMARY KEY,
                    src_id INT NOT NULL REFERENCES nodes(id),
                    dst_id INT NOT NULL REFERENCES nodes(id),
                    tag INT NOT NULL
                );
                """;
        SchemaModel schema = ddlParser.parse(ddl, DialectType.POSTGRESQL);

        ProjectConfig cfg = new ProjectConfig();
        cfg.setSchemaVersion("0.8");
        cfg.setSeed(909L);
        TableConfig nTc = new TableConfig();
        nTc.setRows(20);
        cfg.getTables().put("nodes", nTc);

        TableConfig eTc = new TableConfig();
        eTc.setRows(35);
        DagEdgeConfig deg = new DagEdgeConfig();
        deg.setName("dag_order");
        deg.setSourceColumn("src_id");
        deg.setTargetColumn("dst_id");
        deg.setEnforceAcyclic(true);
        deg.setAllowDuplicateEdges(false);
        deg.setMaxOutDegree(4);
        deg.setMaxInDegree(4);
        eTc.setDagEdges(List.of(deg));
        // Add a row invariant that triggers occasional retries so preview/commit rollback is exercised
        ColumnRuleConfig tagRule = new ColumnRuleConfig();
        tagRule.setType(GeneratorType.RANGE);
        tagRule.setMin(BigDecimal.ONE);
        tagRule.setMax(BigDecimal.TEN);
        eTc.getColumns().put("tag", tagRule);
        RowInvariantConfig ri = new RowInvariantConfig();
        ri.setName("tag_gt_2");
        ri.setExpression("#row['tag'] > 2");
        eTc.setRowInvariants(List.of(ri));
        cfg.getTables().put("edges", eTc);

        RowSink.InMemory sink = new RowSink.InMemory();
        generator.generate(schema, cfg, sink);

        Map<Integer, Integer> nodeIdToOrd = new HashMap<>();
        List<GeneratedRow> nodeRows = sink.rowsFor(schema.findTable("nodes").orElseThrow().id());
        assertThat(nodeRows).hasSize(20);
        for (int i = 0; i < nodeRows.size(); i++) {
            nodeIdToOrd.put(((Number) nodeRows.get(i).get("id")).intValue(), i);
        }
        Set<String> uniquePairs = new HashSet<>();
        Map<Integer, Integer> outDeg = new HashMap<>();
        Map<Integer, Integer> inDeg = new HashMap<>();
        Map<Integer, List<Integer>> adj = new HashMap<>();
        List<GeneratedRow> edgeRows = sink.rowsFor(schema.findTable("edges").orElseThrow().id());
        assertThat(edgeRows).hasSize(35);
        for (GeneratedRow row : edgeRows) {
            int u = ((Number) row.get("src_id")).intValue();
            int v = ((Number) row.get("dst_id")).intValue();
            assertThat(nodeIdToOrd.get(u)).isLessThan(nodeIdToOrd.get(v));
            assertThat(uniquePairs.add(u + "->" + v)).isTrue();
            assertThat(outDeg.merge(u, 1, Integer::sum)).isLessThanOrEqualTo(4);
            assertThat(inDeg.merge(v, 1, Integer::sum)).isLessThanOrEqualTo(4);
            adj.computeIfAbsent(u, _ -> new ArrayList<>()).add(v);
        }
        assertThat(hasCycle(adj)).isFalse();
    }

    @Test
    void softDeleteCascadeAndWeightedTenantScopedPolymorphicFks() throws Exception {
        String ddl = """
                CREATE TABLE tenants (id INT PRIMARY KEY);
                CREATE TABLE users (
                    id INT PRIMARY KEY,
                    tenant_id INT NOT NULL REFERENCES tenants(id),
                    created_at DATE NOT NULL,
                    deleted_at DATE
                );
                CREATE TABLE user_tokens (
                    id INT PRIMARY KEY,
                    user_id INT NOT NULL REFERENCES users(id),
                    deleted_at DATE
                );
                CREATE TABLE card_accounts (
                    id INT PRIMARY KEY,
                    tenant_id INT NOT NULL REFERENCES tenants(id)
                );
                CREATE TABLE bank_accounts (
                    id INT PRIMARY KEY,
                    tenant_id INT NOT NULL REFERENCES tenants(id)
                );
                CREATE TABLE payments (
                    id INT PRIMARY KEY,
                    user_id INT NOT NULL REFERENCES users(id),
                    method_type VARCHAR(16) NOT NULL,
                    instrument_id INT NOT NULL
                );
                """;
        SchemaModel schema = ddlParser.parse(ddl, DialectType.POSTGRESQL);

        // 1. Soft-delete cascade suggestion & generation
        SmartRuleSuggester.SuggestionResult suggested = new SmartRuleSuggester().suggest(schema, new ProjectConfig());
        TableId userTokensId = schema.findTable("user_tokens").orElseThrow().id();
        TableConfig tokSug = suggested.suggestedConfig().findTableConfig(userTokensId).orElseThrow();
        assertThat(tokSug.getNullGroups()).anyMatch(ng -> ng.getColumns().equals(List.of("deleted_at")));

        ProjectConfig cfg = new ProjectConfig();
        cfg.setSchemaVersion("0.8");
        cfg.setSeed(414L);
        cfg.setReferenceDate("2025-12-01");
        TableConfig tenTc = new TableConfig();
        tenTc.setRows(4);
        cfg.getTables().put("tenants", tenTc);

        TableConfig usrTc = new TableConfig();
        usrTc.setRows(24);
        ColumnRuleConfig uCreated = new ColumnRuleConfig();
        uCreated.setType(GeneratorType.RANGE);
        uCreated.setStartDate("2023-01-01");
        uCreated.setEndDate("2024-06-01");
        ColumnRuleConfig uDel = new ColumnRuleConfig();
        uDel.setType(GeneratorType.RANGE);
        uDel.setStartDate("2024-07-01");
        uDel.setEndDate("2025-10-01");
        uDel.setNullRate(0.5);
        usrTc.setColumns(new LinkedHashMap<>(Map.of("created_at", uCreated, "deleted_at", uDel)));
        cfg.getTables().put("users", usrTc);

        TableConfig tokTc = new TableConfig();
        tokTc.setParentTable("users");
        tokTc.setMinPerParent(2);
        tokTc.setMaxPerParent(2);
        tokTc.getColumns().put("deleted_at", tokSug.getColumns().get("deleted_at"));
        tokTc.setNullGroups(tokSug.getNullGroups());
        cfg.getTables().put("user_tokens", tokTc);

        TableConfig caTc = new TableConfig();
        caTc.setRows(16);
        cfg.getTables().put("card_accounts", caTc);
        TableConfig baTc = new TableConfig();
        baTc.setRows(16);
        cfg.getTables().put("bank_accounts", baTc);

        TableConfig payTc = new TableConfig();
        payTc.setRows(40);
        ColumnRuleConfig methodRule = new ColumnRuleConfig();
        methodRule.setType(GeneratorType.CODE_SET);
        methodRule.setValues(List.of(
                new ColumnRuleConfig.WeightedValue("CARD", 80),
                new ColumnRuleConfig.WeightedValue("BANK", 20)));
        payTc.getColumns().put("method_type", methodRule);

        TableConfig.PolymorphicForeignKeyConfig pfk = new TableConfig.PolymorphicForeignKeyConfig();
        pfk.setDiscriminatorColumn("method_type");
        pfk.setTargetColumn("instrument_id");
        pfk.setLocalColumn("fk.user_id.tenant_id");
        pfk.setMatchColumn("tenant_id");
        pfk.setWeights(Map.of("CARD", 80, "BANK", 20));
        TableConfig.PolymorphicTarget tCard = new TableConfig.PolymorphicTarget();
        tCard.setTable("card_accounts");
        tCard.setColumn("id");
        TableConfig.PolymorphicTarget tBank = new TableConfig.PolymorphicTarget();
        tBank.setTable("bank_accounts");
        tBank.setColumn("id");
        pfk.setTargets(Map.of("CARD", tCard, "BANK", tBank));
        payTc.setPolymorphicForeignKeys(List.of(pfk));
        cfg.getTables().put("payments", payTc);

        RowSink.InMemory sink = new RowSink.InMemory();
        generator.generate(schema, cfg, sink);

        Map<Integer, Map<String, Object>> users = new HashMap<>();
        for (GeneratedRow r : sink.rowsFor(schema.findTable("users").orElseThrow().id())) {
            users.put(((Number) r.get("id")).intValue(), r.values());
        }
        List<GeneratedRow> tokenRows = sink.rowsFor(userTokensId);
        assertThat(tokenRows).hasSize(48);
        for (GeneratedRow r : tokenRows) {
            Map<String, Object> u = users.get(((Number) r.get("user_id")).intValue());
            LocalDate uDeleted = (LocalDate) u.get("deleted_at");
            LocalDate tDeleted = (LocalDate) r.get("deleted_at");
            if (uDeleted != null) {
                assertThat(tDeleted).isNotNull().isBeforeOrEqualTo(uDeleted);
            }
        }

        Map<Integer, Integer> cardTenants = new HashMap<>();
        for (GeneratedRow r : sink.rowsFor(schema.findTable("card_accounts").orElseThrow().id())) {
            cardTenants.put(((Number) r.get("id")).intValue(), ((Number) r.get("tenant_id")).intValue());
        }
        Map<Integer, Integer> bankTenants = new HashMap<>();
        for (GeneratedRow r : sink.rowsFor(schema.findTable("bank_accounts").orElseThrow().id())) {
            bankTenants.put(((Number) r.get("id")).intValue(), ((Number) r.get("tenant_id")).intValue());
        }
        int cardCount = 0;
        List<GeneratedRow> paymentRows = sink.rowsFor(schema.findTable("payments").orElseThrow().id());
        assertThat(paymentRows).hasSize(40);
        for (GeneratedRow r : paymentRows) {
            int userTenant = ((Number) users.get(((Number) r.get("user_id")).intValue()).get("tenant_id")).intValue();
            int instrId = ((Number) r.get("instrument_id")).intValue();
            String disc = (String) r.get("method_type");
            if ("CARD".equals(disc)) {
                cardCount++;
                assertThat(cardTenants.get(instrId)).isEqualTo(userTenant);
            } else {
                assertThat(bankTenants.get(instrId)).isEqualTo(userTenant);
            }
        }
        assertThat(cardCount).isGreaterThan(20);
    }

    private static boolean hasCycle(Map<Integer, List<Integer>> adj) {
        Set<Integer> visiting = new HashSet<>();
        Set<Integer> visited = new HashSet<>();
        for (Integer node : adj.keySet()) {
            if (dfsCycle(node, adj, visiting, visited)) return true;
        }
        return false;
    }

    private static boolean dfsCycle(
            int u, Map<Integer, List<Integer>> adj, Set<Integer> visiting, Set<Integer> visited
    ) {
        if (visited.contains(u)) return false;
        if (!visiting.add(u)) return true;
        for (int v : adj.getOrDefault(u, List.of())) {
            if (dfsCycle(v, adj, visiting, visited)) return true;
        }
        visiting.remove(u);
        visited.add(u);
        return false;
    }
}
