package dev.sdg.core.generator;

import dev.sdg.core.config.*;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.generator.InMemoryPreviewRunner.ColumnRuleHighlight;
import dev.sdg.core.generator.InMemoryPreviewRunner.PreviewOptions;
import dev.sdg.core.generator.InMemoryPreviewRunner.PreviewResult;
import dev.sdg.core.generator.InMemoryPreviewRunner.TablePreviewData;
import dev.sdg.core.parser.DdlSchemaParser;
import dev.sdg.core.schema.SchemaModel;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class InMemoryPreviewRunnerTest {

    private static final String MULTI_TABLE_DDL = """
            CREATE TABLE sales.regions (
                id INT PRIMARY KEY,
                code CHAR(4) NOT NULL,
                name VARCHAR(60) NOT NULL
            );
            CREATE TABLE sales.customers (
                id INT PRIMARY KEY,
                region_id INT NOT NULL REFERENCES sales.regions(id),
                email VARCHAR(120) NOT NULL,
                ssn VARCHAR(20) NOT NULL,
                tier VARCHAR(16) NOT NULL CHECK (tier IN ('FREE', 'PRO', 'ENTERPRISE')),
                active BOOLEAN NOT NULL,
                avatar BYTEA NOT NULL,
                created_at TIMESTAMP NOT NULL
            );
            CREATE TABLE sales.orders (
                id INT PRIMARY KEY,
                customer_id INT NOT NULL REFERENCES sales.customers(id),
                order_date DATE NOT NULL,
                ship_date DATE NOT NULL CHECK (ship_date >= order_date),
                amount DECIMAL(10, 2) NOT NULL,
                rolled_total DECIMAL(12, 2) NOT NULL,
                status VARCHAR(20) NOT NULL
            );
            CREATE TABLE sales.order_items (
                id INT PRIMARY KEY,
                order_id INT NOT NULL REFERENCES sales.orders(id),
                sku VARCHAR(32) NOT NULL,
                line_total DECIMAL(10, 2) NOT NULL
            );
            CREATE TABLE sales.audit_logs (
                id INT PRIMARY KEY,
                actor VARCHAR(60) NOT NULL,
                event_uuid UUID NOT NULL
            );
            """;

    private final DdlSchemaParser parser = new DdlSchemaParser();
    private final ProjectConfigLoader configLoader = new ProjectConfigLoader();
    private final InMemoryPreviewRunner runner = new InMemoryPreviewRunner();

    @Test
    void producesDeterministicJsonSafeMultiTablePreviewWithValidForeignKeys() {
        SchemaModel schema = parser.parse(MULTI_TABLE_DDL, DialectType.POSTGRESQL);
        ProjectConfig cfg = new ProjectConfig();
        cfg.setDialect(DialectType.POSTGRESQL);
        cfg.setSeed(42L);
        cfg.setDefaultRows(10);

        PreviewOptions optsA = new PreviewOptions(null, 12_345L, 10, 5_000L);
        PreviewResult first = runner.preview(schema, cfg, optsA);
        PreviewResult second = runner.preview(schema, cfg, optsA, null);
        PreviewResult differentSeed = runner.preview(schema, cfg, new PreviewOptions(null, 99_999L, 10, 5_000L));

        assertThat(first.seed()).isEqualTo(12_345L);
        assertThat(first.timedOut()).isFalse();
        assertThat(first.warnings()).isEmpty();
        assertThat(first.tables()).hasSize(5);
        assertThat(first.tables()).isEqualTo(second.tables());
        assertThat(differentSeed.seed()).isEqualTo(99_999L);
        assertThat(differentSeed.tables()).isNotEqualTo(first.tables());

        // Referential integrity holds across previewed parent -> child tables
        TablePreviewData customers = findPreviewTable(first, "sales.customers");
        TablePreviewData orders = findPreviewTable(first, "sales.orders");
        Set<Object> customerIds = new HashSet<>();
        customers.rows().forEach(r -> customerIds.add(r.get("id")));
        assertThat(orders.rows()).hasSize(10);
        assertThat(orders.rows()).allSatisfy(r -> assertThat(customerIds).contains(r.get("customer_id")));

        // Dates, timestamps, UUIDs, and binary values are JSON-safe and serialize cleanly with Jackson 3
        ObjectMapper jsonMapper = JsonMapper.builder().build();
        String serialized = jsonMapper.writeValueAsString(first);
        assertThat(serialized).contains("sales.customers").contains("sales.orders");
        assertThat(orders.rows().getFirst().get("order_date")).isInstanceOf(String.class);
        assertThat(customers.rows().getFirst().get("created_at")).isInstanceOf(String.class);
        assertThat(customers.rows().getFirst().get("avatar")).isInstanceOf(String.class);
    }

    @Test
    void focusTableScopesToMandatoryAncestorsAndPlacesFocusTableFirst() {
        SchemaModel schema = parser.parse(MULTI_TABLE_DDL, DialectType.POSTGRESQL);
        ProjectConfig cfg = new ProjectConfig();
        cfg.setDialect(DialectType.POSTGRESQL);
        cfg.setDefaultRows(8);

        // Unrelated table assertions/invariants should be filtered out when focusing on orders
        ProjectConfig.AssertionConfig unrelatedAssertion = new ProjectConfig.AssertionConfig();
        unrelatedAssertion.setName("Audit logs present");
        unrelatedAssertion.setTable("sales.audit_logs");
        unrelatedAssertion.setMinRows(1L);
        cfg.setAssertions(List.of(unrelatedAssertion));

        BusinessInvariantConfig unrelatedInvariant = new BusinessInvariantConfig();
        unrelatedInvariant.setName("Item total positive");
        unrelatedInvariant.setType(BusinessInvariantConfig.InvariantType.ROW_PREDICATE);
        unrelatedInvariant.setTable("sales.order_items");
        unrelatedInvariant.setExpression("#row['line_total'] > 0");

        BusinessInvariantConfig childCardinalityInv = new BusinessInvariantConfig();
        childCardinalityInv.setName("Order has items");
        childCardinalityInv.setType(BusinessInvariantConfig.InvariantType.PARENT_CHILD_CARDINALITY);
        childCardinalityInv.setTable("sales.orders");
        childCardinalityInv.setChildTable("sales.order_items");
        childCardinalityInv.setMinCount(1);
        cfg.setInvariants(List.of(unrelatedInvariant, childCardinalityInv));

        // Match by bare table name ("orders")
        PreviewResult focused = runner.preview(schema, cfg, new PreviewOptions("orders", 77L, 8, 5_000L));
        List<String> tableNames = focused.tables().stream().map(TablePreviewData::table).toList();
        assertThat(tableNames).containsExactly("sales.orders", "sales.regions", "sales.customers");
        assertThat(focused.assertions()).isEmpty();
        assertThat(focused.totalInvariantsChecked()).isZero();

        // Match by schema.table name ("sales.customers")
        PreviewResult custFocused = runner.preview(schema, cfg, new PreviewOptions("sales.customers", 77L, 5, 5_000L));
        assertThat(custFocused.tables().stream().map(TablePreviewData::table).toList())
                .containsExactly("sales.customers", "sales.regions");

        // Unknown focus table throws IllegalArgumentException
        assertThatThrownBy(() -> runner.preview(schema, cfg, new PreviewOptions("nonexistent_tbl", null, 5, 5_000L)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Focus table not found");
    }

    @Test
    void clampsHugeRowCountsAndCardinalitiesFastWithoutMutatingBaseConfig() {
        SchemaModel schema = parser.parse("""
                CREATE TABLE parents (
                    id INT PRIMARY KEY,
                    code VARCHAR(20) NOT NULL
                );
                CREATE TABLE children (
                    id INT PRIMARY KEY,
                    parent_id INT NOT NULL REFERENCES parents(id),
                    label VARCHAR(30) NOT NULL
                );
                """, DialectType.POSTGRESQL);

        // Warm up Jackson / generator class loading before timing clamped execution
        runner.preview(schema, null, new PreviewOptions(null, 1L, 2, 5_000L));

        ProjectConfig baseConfig = new ProjectConfig();
        baseConfig.setName("large-prod-config");
        baseConfig.setDialect(DialectType.POSTGRESQL);
        baseConfig.setSeed(42L);
        baseConfig.setDefaultRows(100_000);

        TableConfig parentTc = new TableConfig();
        parentTc.setRows(100_000);
        baseConfig.getTables().put("parents", parentTc);

        TableConfig childTc = new TableConfig();
        childTc.setRows(100_000);
        childTc.setMinPerParent(5);
        childTc.setMaxPerParent(15);
        baseConfig.getTables().put("children", childTc);

        String yamlBefore = configLoader.toYaml(baseConfig);
        long t0 = System.nanoTime();
        PreviewResult result = runner.preview(schema, baseConfig, PreviewOptions.defaults());
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;

        assertThat(elapsedMs).isLessThan(500L);
        assertThat(result.timedOut()).isFalse();

        TablePreviewData parents = findPreviewTable(result, "public.parents");
        TablePreviewData children = findPreviewTable(result, "public.children");
        assertThat(parents.rows()).hasSize(25);
        assertThat(parents.totalGenerated()).isEqualTo(25L);
        assertThat(parents.truncated()).isFalse();

        // Clamped minPerParent=3, maxPerParent=3 => 25 * 3 = 75 generated, bounded to 25 preview rows
        assertThat(children.rows()).hasSize(25);
        assertThat(children.totalGenerated()).isEqualTo(75L);
        assertThat(children.truncated()).isTrue();

        // Caller's ProjectConfig MUST remain completely unmutated
        assertThat(configLoader.toYaml(baseConfig)).isEqualTo(yamlBefore);
        assertThat(baseConfig.getDefaultRows()).isEqualTo(100_000);
        assertThat(baseConfig.getTables().get("parents").getRows()).isEqualTo(100_000);
        assertThat(baseConfig.getTables().get("children").getMinPerParent()).isEqualTo(5);
        assertThat(baseConfig.getTables().get("children").getMaxPerParent()).isEqualTo(15);
    }

    @Test
    void clampsConditionalCardinalityLifecycleAndStateMachineConfigs() {
        SchemaModel schema = parser.parse("""
                CREATE TABLE accounts (
                    id INT PRIMARY KEY,
                    tier VARCHAR(16) NOT NULL
                );
                CREATE TABLE events (
                    id INT PRIMARY KEY,
                    account_id INT NOT NULL REFERENCES accounts(id),
                    seq INT NOT NULL,
                    event_date DATE NOT NULL,
                    state VARCHAR(20) NOT NULL
                );
                """, DialectType.POSTGRESQL);

        ProjectConfig cfg = new ProjectConfig();
        cfg.setDialect(DialectType.POSTGRESQL);
        cfg.setDefaultRows(5);

        TableConfig eventsTc = new TableConfig();
        eventsTc.setParentCardinalityRules(List.of(ParentCardinalityRuleConfig.of("heavy", null, 8, 20)));
        LifecycleChainConfig lc = new LifecycleChainConfig();
        lc.setSequenceColumn("seq");
        lc.setDateColumn("event_date");
        lc.setSteps(List.of(LifecycleChainConfig.LifecycleStepConfig.of("emit", 6, 12)));
        eventsTc.setLifecycleChain(lc);
        cfg.getTables().put("events", eventsTc);

        PreviewResult result = runner.preview(schema, cfg, new PreviewOptions(null, 19L, 5, 5_000L));
        TablePreviewData events = findPreviewTable(result, "public.events");
        // Clamped step count=3 per parent * 5 parents = 15 generated, bounded to 5 rows
        assertThat(events.rows()).hasSize(5);
        assertThat(events.totalGenerated()).isEqualTo(15L);
        assertThat(events.truncated()).isTrue();
    }

    @Test
    void convertsExistingDbTablesToInMemorySynthesisWithClearWarning() {
        SchemaModel schema = parser.parse("""
                CREATE TABLE ref_countries (
                    code CHAR(2) PRIMARY KEY,
                    name VARCHAR(40) NOT NULL
                );
                CREATE TABLE accounts (
                    id INT PRIMARY KEY,
                    country_code CHAR(2) NOT NULL REFERENCES ref_countries(code),
                    balance DECIMAL(10, 2) NOT NULL
                );
                """, DialectType.POSTGRESQL);

        ProjectConfig cfg = new ProjectConfig();
        cfg.setDialect(DialectType.POSTGRESQL);
        cfg.setDefaultRows(10);

        TableConfig refTc = new TableConfig();
        refTc.setMode(TableMode.EXISTING_DB);
        refTc.setRows(0);
        cfg.getTables().put("ref_countries", refTc);

        PreviewResult result = runner.preview(schema, cfg, new PreviewOptions(null, 55L, 10, 5_000L));
        assertThat(result.timedOut()).isFalse();
        assertThat(result.warnings())
                .anySatisfy(w -> assertThat(w)
                        .contains("ref_countries")
                        .contains("EXISTING_DB")
                        .contains("synthesized placeholder parent keys in memory"));

        TablePreviewData countries = findPreviewTable(result, "public.ref_countries");
        TablePreviewData accounts = findPreviewTable(result, "public.accounts");
        assertThat(countries.mode()).isEqualTo("GENERATE");
        assertThat(countries.rows()).hasSize(10);

        Set<Object> countryCodes = new HashSet<>();
        countries.rows().forEach(r -> countryCodes.add(r.get("code")));
        assertThat(accounts.rows()).hasSize(10);
        assertThat(accounts.rows()).allSatisfy(r -> assertThat(countryCodes).contains(r.get("country_code")));

        // Original config still has EXISTING_DB untouched
        assertThat(cfg.getTables().get("ref_countries").getMode()).isEqualTo(TableMode.EXISTING_DB);
    }

    @Test
    void scalesScenarioCountsProportionallySoScenariosAppearInPreview() {
        SchemaModel schema = parser.parse("""
                CREATE TABLE txns (
                    id INT PRIMARY KEY,
                    tag VARCHAR(20) NOT NULL,
                    amount DECIMAL(10, 2) NOT NULL
                );
                """, DialectType.POSTGRESQL);

        ProjectConfig cfg = new ProjectConfig();
        cfg.setDialect(DialectType.POSTGRESQL);
        TableConfig tc = new TableConfig();
        tc.setRows(10_000);
        tc.setScenarios(new ArrayList<>(List.of(
                scenario("fraud", 2_000, "FRAUD"),
                scenario("refund", 1_000, "REFUND"),
                scenario("rare_dispute", 50, "DISPUTE"),
                scenario("zero_count", 0, "IGNORED")
        )));
        ColumnRuleConfig normalTag = new ColumnRuleConfig();
        normalTag.setType(GeneratorType.CONSTANT);
        normalTag.setConstantValue("NORMAL");
        tc.getColumns().put("tag", normalTag);
        cfg.getTables().put("txns", tc);

        PreviewResult result = runner.preview(schema, cfg, new PreviewOptions(null, 101L, 25, 5_000L));
        TablePreviewData txns = findPreviewTable(result, "public.txns");
        assertThat(txns.rows()).hasSize(25);

        Map<Object, Long> tagCounts = new HashMap<>();
        txns.rows().forEach(r -> tagCounts.merge(r.get("tag"), 1L, Long::sum));
        assertThat(tagCounts.getOrDefault("FRAUD", 0L)).isGreaterThanOrEqualTo(4L);
        assertThat(tagCounts.getOrDefault("REFUND", 0L)).isGreaterThanOrEqualTo(2L);
        assertThat(tagCounts.getOrDefault("DISPUTE", 0L)).isGreaterThanOrEqualTo(1L);
        assertThat(tagCounts.getOrDefault("NORMAL", 0L)).isGreaterThanOrEqualTo(10L);

        // When previewRows < number of positive scenarios, total rows stay bounded to maxRowsPerTable
        PreviewResult tiny = runner.preview(schema, cfg, new PreviewOptions(null, 101L, 2, 5_000L));
        assertThat(findPreviewTable(tiny, "public.txns").rows()).hasSize(2);
    }

    @Test
    void populatesRuleHighlightsMaskingChecksAssertionsInvariantsAndRollupDeferredUpdates() {
        SchemaModel schema = parser.parse(MULTI_TABLE_DDL, DialectType.POSTGRESQL);
        ProjectConfig cfg = new ProjectConfig();
        cfg.setDialect(DialectType.POSTGRESQL);
        cfg.setDefaultRows(10);

        TableConfig custTc = new TableConfig();
        ColumnRuleConfig emailRule = new ColumnRuleConfig();
        emailRule.setType(GeneratorType.FAKER);
        emailRule.setProvider("internet.emailAddress");
        custTc.getColumns().put("email", emailRule);
        cfg.getTables().put("sales.customers", custTc);

        TableConfig ordTc = new TableConfig();
        ColumnRuleConfig amtRule = new ColumnRuleConfig();
        amtRule.setType(GeneratorType.RANGE);
        amtRule.setMin(new BigDecimal("10.00"));
        amtRule.setMax(new BigDecimal("500.00"));
        ordTc.getColumns().put("amount", amtRule);
        ordTc.getRollups().add(new TableConfig.RollupRuleConfig("rolled_total", "sales.order_items", "line_total", "SUM"));
        cfg.getTables().put("sales.orders", ordTc);

        TableConfig skipTc = new TableConfig();
        skipTc.setMode(TableMode.SKIP);
        cfg.getTables().put("sales.audit_logs", skipTc);

        // Masking policy via both standard table masks and FPE options
        MaskingConfig masking = new MaskingConfig();
        masking.getTables().put("sales.customers", Map.of("email", DataMasker.MaskStrategy.EMAIL));
        masking.getFpeOptions().put("customers", Map.of("ssn", FpeColumnConfig.of("ssn-tweak", 0, 4)));
        cfg.setMasking(masking);

        // Quality assertions (1 passing, 1 failing)
        ProjectConfig.AssertionConfig passAssert = new ProjectConfig.AssertionConfig();
        passAssert.setName("Order amount populated");
        passAssert.setTable("sales.orders");
        passAssert.setColumn("amount");
        passAssert.setMaxNullRate(0.0);
        passAssert.setMinRows(1L);

        ProjectConfig.AssertionConfig failAssert = new ProjectConfig.AssertionConfig();
        failAssert.setName("Impossible min rows");
        failAssert.setTable("sales.orders");
        failAssert.setColumn("amount");
        failAssert.setMinRows(999L);
        cfg.setAssertions(List.of(passAssert, failAssert));

        // Business invariants (passing + failing)
        BusinessInvariantConfig passInv = new BusinessInvariantConfig();
        passInv.setName("Non-negative order amount");
        passInv.setType(BusinessInvariantConfig.InvariantType.ROW_PREDICATE);
        passInv.setTable("sales.orders");
        passInv.setExpression("#row['amount'] >= 10");

        BusinessInvariantConfig failInv = new BusinessInvariantConfig();
        failInv.setName("Unrealistic order amount");
        failInv.setType(BusinessInvariantConfig.InvariantType.ROW_PREDICATE);
        failInv.setTable("sales.orders");
        failInv.setExpression("#row['amount'] > 999999");

        BusinessInvariantConfig uniqueInv = new BusinessInvariantConfig();
        uniqueInv.setName("Unique customer id");
        uniqueInv.setType(BusinessInvariantConfig.InvariantType.LOGICAL_UNIQUE);
        uniqueInv.setTable("sales.customers");
        uniqueInv.setColumns(List.of("id"));
        cfg.setInvariants(List.of(passInv, failInv, uniqueInv));

        PreviewResult result = runner.preview(schema, cfg, new PreviewOptions(null, 42L, 10, 5_000L));
        TablePreviewData customers = findPreviewTable(result, "sales.customers");
        TablePreviewData orders = findPreviewTable(result, "sales.orders");
        TablePreviewData auditLogs = findPreviewTable(result, "sales.audit_logs");

        assertThat(auditLogs.mode()).isEqualTo("SKIP");
        assertThat(auditLogs.rows()).isEmpty();

        Map<String, ColumnRuleHighlight> custHl = indexHighlights(customers);
        assertThat(custHl.get("id").primaryKey()).isTrue();
        assertThat(custHl.get("id").foreignKey()).isFalse();
        assertThat(custHl.get("region_id").foreignKey()).isTrue();
        assertThat(custHl.get("email").generatorType()).isEqualTo("FAKER");
        assertThat(custHl.get("email").hasMask()).isTrue();
        assertThat(custHl.get("ssn").hasMask()).isTrue();
        assertThat(custHl.get("tier").hasCheckConstraint()).isTrue();

        Map<String, ColumnRuleHighlight> ordHl = indexHighlights(orders);
        assertThat(ordHl.get("customer_id").foreignKey()).isTrue();
        assertThat(ordHl.get("amount").generatorType()).isEqualTo("RANGE");
        assertThat(ordHl.get("ship_date").hasCheckConstraint()).isTrue();
        assertThat(ordHl.get("order_date").hasCheckConstraint()).isTrue();

        // Assertions & invariants reporting
        assertThat(result.assertions()).hasSize(5);
        assertThat(result.assertions())
                .anyMatch(a -> a.name().equals("Order amount populated") && "amount".equals(a.column()) && a.passed())
                .anyMatch(a -> a.name().equals("Impossible min rows") && "amount".equals(a.column()) && !a.passed())
                .anyMatch(a -> a.name().equals("Non-negative order amount") && a.passed())
                .anyMatch(a -> a.name().equals("Unrealistic order amount") && !a.passed())
                .anyMatch(a -> a.name().equals("Unique customer id") && "id".equals(a.column()) && a.passed());

        assertThat(result.totalInvariantsChecked()).isEqualTo(3);
        assertThat(result.totalInvariantViolations()).isEqualTo(10L);
    }

    @Test
    void enforcesOptionClampingNullDefaultsAndReturnsPartialRowsGracefullyOnTimeout() {
        PreviewOptions low = new PreviewOptions("  ", null, 0, 0L);
        assertThat(low.focusTable()).isNull();
        assertThat(low.maxRowsPerTable()).isEqualTo(25);
        assertThat(low.timeoutMillis()).isEqualTo(5_000L);

        PreviewOptions clampedLow = new PreviewOptions("orders", 1L, -10, 100L);
        assertThat(clampedLow.maxRowsPerTable()).isEqualTo(25);
        assertThat(clampedLow.timeoutMillis()).isEqualTo(500L);

        PreviewOptions clampedHigh = new PreviewOptions("orders", 1L, 500, 90_000L);
        assertThat(clampedHigh.maxRowsPerTable()).isEqualTo(50);
        assertThat(clampedHigh.timeoutMillis()).isEqualTo(15_000L);

        // Record null-safety defaults
        TablePreviewData emptyTbl = new TablePreviewData("t", "GENERATE", null, null, null, 0, false);
        assertThat(emptyTbl.columns()).isEmpty();
        assertThat(emptyTbl.columnHighlights()).isEmpty();
        assertThat(emptyTbl.rows()).isEmpty();
        PreviewResult emptyRes = new PreviewResult(1L, 1L, false, null, null, null, 0, 0L);
        assertThat(emptyRes.warnings()).isEmpty();
        assertThat(emptyRes.tables()).isEmpty();
        assertThat(emptyRes.assertions()).isEmpty();

        // Single-parent sequential chain guarantees rows stream directly into BoundedPreviewSink before timeout
        SchemaModel chainSchema = parser.parse("""
                CREATE TABLE parents (
                    id INT PRIMARY KEY,
                    name VARCHAR(40) NOT NULL
                );
                CREATE TABLE children (
                    id INT PRIMARY KEY,
                    parent_id INT NOT NULL REFERENCES parents(id),
                    note VARCHAR(40) NOT NULL
                );
                """, DialectType.POSTGRESQL);

        // Null baseConfig and null options work seamlessly
        PreviewResult defaultRun = runner.preview(chainSchema, null, null);
        assertThat(defaultRun.timedOut()).isFalse();
        assertThat(defaultRun.tables()).hasSize(2);

        ProjectConfig cfg = new ProjectConfig();
        cfg.setDialect(DialectType.POSTGRESQL);
        cfg.setDefaultRows(25);

        AtomicInteger checks = new AtomicInteger(0);
        PreviewResult partial = runner.previewInternal(
                chainSchema, cfg, new PreviewOptions(null, 42L, 25, 5_000L), null,
                () -> checks.incrementAndGet() > 15);

        assertThat(partial.timedOut()).isTrue();
        assertThat(partial.warnings()).anyMatch(w -> w.contains("timed out"));
        assertThat(partial.tables()).isNotEmpty();
        assertThat(partial.tables().getFirst().rows()).isNotEmpty();
        assertThat(partial.tables().getFirst().rows().size()).isLessThan(25);
        assertThat(partial.assertions()).isEmpty();
        assertThat(partial.totalInvariantsChecked()).isZero();
    }

    @Test
    void scopesPreviewToExplicitSubsetSliceWithOptionalChildExpansionAndTopologicalOrder() {
        SchemaModel schema = parser.parse("""
                CREATE TABLE customers (id INT PRIMARY KEY, name VARCHAR(40) NOT NULL);
                CREATE TABLE orders (id INT PRIMARY KEY, customer_id INT NOT NULL REFERENCES customers(id));
                CREATE TABLE standalone_audit (id INT PRIMARY KEY, note VARCHAR(40) NOT NULL);
                """, DialectType.POSTGRESQL);

        ProjectConfig cfg = new ProjectConfig();
        cfg.setDialect(DialectType.POSTGRESQL);
        cfg.setDefaultRows(5);

        // Slice on parent without children => only customers (excludes orders and standalone_audit)
        PreviewResult parentOnly = runner.preview(
                schema, cfg, new PreviewOptions(null, 42L, 5, 5_000L, List.of("customers"), false));
        assertThat(parentOnly.tables()).extracting(TablePreviewData::table).containsExactly("public.customers");

        // Slice on parent WITH includeChildTables=true => topological Parent -> Child order
        PreviewResult withChildren = runner.preview(
                schema, cfg, new PreviewOptions(null, 42L, 5, 5_000L, List.of("customers"), true));
        assertThat(withChildren.tables()).extracting(TablePreviewData::table)
                .containsExactly("public.customers", "public.orders");

        // Unknown table in subsetTables fails fast with clear IllegalArgumentException
        assertThatThrownBy(() -> runner.preview(
                schema, cfg, new PreviewOptions(null, 42L, 5, 5_000L, List.of("no_such_table"), false)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Subset table not found");
    }

    private static TableConfig.ScenarioConfig scenario(String name, int count, String tagValue) {
        TableConfig.ScenarioConfig sc = new TableConfig.ScenarioConfig();
        sc.setName(name);
        sc.setCount(count);
        ColumnRuleConfig override = new ColumnRuleConfig();
        override.setType(GeneratorType.CONSTANT);
        override.setConstantValue(tagValue);
        sc.getColumnOverrides().put("tag", override);
        return sc;
    }

    private static TablePreviewData findPreviewTable(PreviewResult result, String name) {
        return result.tables().stream()
                .filter(t -> t.table().equalsIgnoreCase(name))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Missing table in preview: " + name));
    }

    private static Map<String, ColumnRuleHighlight> indexHighlights(TablePreviewData table) {
        Map<String, ColumnRuleHighlight> map = new LinkedHashMap<>();
        for (ColumnRuleHighlight h : table.columnHighlights()) {
            map.put(h.column(), h);
        }
        return map;
    }
}
