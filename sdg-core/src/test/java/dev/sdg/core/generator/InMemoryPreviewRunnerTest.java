package dev.sdg.core.generator;

import dev.sdg.core.config.*;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.generator.InMemoryPreviewRunner.ColumnRuleHighlight;
import dev.sdg.core.generator.InMemoryPreviewRunner.MicroPreviewOptions;
import dev.sdg.core.generator.InMemoryPreviewRunner.MicroPreviewResult;
import dev.sdg.core.generator.InMemoryPreviewRunner.PreviewOptions;
import dev.sdg.core.generator.InMemoryPreviewRunner.PreviewResult;
import dev.sdg.core.generator.InMemoryPreviewRunner.PreviewViolation;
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

    @Test
    void microPreviewComputesChangedColumnsAndBeforeAfterCellsWithoutMutatingConfig() {
        SchemaModel schema = parser.parse("""
                CREATE TABLE customers (id INT PRIMARY KEY, tier VARCHAR(20) NOT NULL);
                CREATE TABLE orders (
                    id INT PRIMARY KEY,
                    customer_id INT NOT NULL REFERENCES customers(id),
                    amount DECIMAL(10, 2) NOT NULL,
                    note VARCHAR(40) NOT NULL
                );
                CREATE TABLE unrelated (id INT PRIMARY KEY, code VARCHAR(10) NOT NULL);
                """, DialectType.POSTGRESQL);

        ProjectConfig cfg = new ProjectConfig();
        cfg.setDialect(DialectType.POSTGRESQL);
        cfg.setDefaultRows(500);

        TableConfig ordersCfg = new TableConfig();
        ColumnRuleConfig amtRule = new ColumnRuleConfig();
        amtRule.setType(GeneratorType.RANGE);
        amtRule.setMin(BigDecimal.valueOf(10));
        amtRule.setMax(BigDecimal.valueOf(50));
        ordersCfg.getColumns().put("amount", amtRule);
        cfg.getTables().put("orders", ordersCfg);

        TableConfig overrideTable = new TableConfig();
        overrideTable.getColumns().put("amount", amtRule);
        ColumnRuleConfig override = new ColumnRuleConfig();
        override.setType(GeneratorType.CONSTANT);
        override.setConstantValue("OVERRIDE_VAL");
        overrideTable.getColumns().put("note", override);
        MicroPreviewOptions opts = new MicroPreviewOptions(
                "orders", overrideTable, true, 12345L, 5, 2_000L);

        MicroPreviewResult micro = runner.microPreview(schema, cfg, opts, null);

        assertThat(micro.focusTable()).isEqualTo("public.orders");
        assertThat(micro.beforeRows()).isNotEmpty().hasSizeLessThanOrEqualTo(5);
        assertThat(micro.afterRows()).isNotEmpty().hasSizeLessThanOrEqualTo(5);
        assertThat(micro.changedColumns()).containsExactly("note");
        assertThat(micro.durationMs()).isLessThan(2_000L);
        assertThat(micro.afterRows().getFirst().get("note")).isEqualTo("OVERRIDE_VAL");
        assertThat(cfg.getDefaultRows()).isEqualTo(500);
        assertThat(ordersCfg.getColumns()).doesNotContainKey("note");
    }

    @Test
    void inspectsViolationsAcrossChecksRowInvariantsInvariantsWithFkParentAndAssertions() {
        SchemaModel schema = parser.parse("""
                CREATE TABLE parents (
                    id INT PRIMARY KEY,
                    tier VARCHAR(16) NOT NULL
                );
                CREATE TABLE children (
                    id INT PRIMARY KEY,
                    parent_id INT NOT NULL REFERENCES parents(id),
                    amount INT NOT NULL CHECK (amount >= 10),
                    code VARCHAR(16),
                    alt_code VARCHAR(16),
                    start_dt DATE,
                    end_dt DATE,
                    seq INT,
                    state VARCHAR(16)
                );
                """, DialectType.POSTGRESQL);

        ProjectConfig cfg = new ProjectConfig();
        cfg.setDialect(DialectType.POSTGRESQL);
        cfg.setDefaultRows(6);

        TableConfig parentCfg = new TableConfig();
        ColumnRuleConfig pTier = new ColumnRuleConfig();
        pTier.setType(GeneratorType.CONSTANT);
        pTier.setConstantValue("BRONZE");
        parentCfg.getColumns().put("tier", pTier);
        cfg.getTables().put("parents", parentCfg);

        TableConfig childCfg = new TableConfig();
        ColumnRuleConfig amtRule = new ColumnRuleConfig();
        amtRule.setType(GeneratorType.CONSTANT);
        amtRule.setConstantValue("5");
        childCfg.getColumns().put("amount", amtRule);

        RowInvariantConfig rowInv = new RowInvariantConfig();
        rowInv.setName("high_amount");
        rowInv.setExpression("#row['amount'] > 20");
        childCfg.getRowInvariants().add(rowInv);
        cfg.getTables().put("children", childCfg);

        BusinessInvariantConfig predInv = new BusinessInvariantConfig();
        predInv.setName("gold_only");
        predInv.setTable("children");
        predInv.setType(BusinessInvariantConfig.InvariantType.ROW_PREDICATE);
        predInv.setExpression("#parent['tier'] == 'GOLD'");
        cfg.getInvariants().add(predInv);

        BusinessInvariantConfig uniqInv = new BusinessInvariantConfig();
        uniqInv.setName("uniq_amt");
        uniqInv.setTable("children");
        uniqInv.setType(BusinessInvariantConfig.InvariantType.LOGICAL_UNIQUE);
        uniqInv.setColumns(List.of("amount"));
        cfg.getInvariants().add(uniqInv);

        BusinessInvariantConfig xorInv = new BusinessInvariantConfig();
        xorInv.setName("xor_codes");
        xorInv.setTable("children");
        xorInv.setType(BusinessInvariantConfig.InvariantType.EXCLUSIVE_GROUP);
        xorInv.setColumns(List.of("code", "alt_code"));
        cfg.getInvariants().add(xorInv);

        BusinessInvariantConfig scopedInv = new BusinessInvariantConfig();
        scopedInv.setName("scoped_tier");
        scopedInv.setTable("children");
        scopedInv.setType(BusinessInvariantConfig.InvariantType.SCOPED_FK);
        scopedInv.setFkColumns(List.of("parent_id"));
        scopedInv.setLocalColumn("state");
        scopedInv.setMatchColumn("tier");
        cfg.getInvariants().add(scopedInv);

        ProjectConfig.AssertionConfig minRowsAssert = new ProjectConfig.AssertionConfig();
        minRowsAssert.setName("need_100_parents");
        minRowsAssert.setTable("parents");
        minRowsAssert.setMinRows(100L);
        cfg.getAssertions().add(minRowsAssert);

        ProjectConfig.AssertionConfig minDistinctAssert = new ProjectConfig.AssertionConfig();
        minDistinctAssert.setName("distinct_amounts");
        minDistinctAssert.setTable("children");
        minDistinctAssert.setColumn("amount");
        minDistinctAssert.setMinDistinct(3L);
        cfg.getAssertions().add(minDistinctAssert);

        PreviewResult res = runner.preview(schema, cfg, new PreviewOptions(null, 42L, 6, 5_000L));
        List<PreviewViolation> violations = res.violations();

        assertThat(violations).extracting(PreviewViolation::ruleKind)
                .contains("CHECK_CONSTRAINT", "ROW_INVARIANT", "INVARIANT", "ASSERTION");
        assertThat(violations).anySatisfy(v -> {
            assertThat(v.table()).isEqualTo("public.children");
            assertThat(v.ruleKind()).isEqualTo("INVARIANT");
            assertThat(v.ruleId()).isEqualTo("gold_only");
            assertThat(v.fkParentTable()).isEqualTo("public.parents");
            assertThat(v.fkParentRowIndex()).isNotNull();
        });
    }

    @Test
    void inspectsCardinalitySiblingSumLifecycleStateMachineAndNonOverlappingViolations() {
        SchemaModel schema = parser.parse("""
                CREATE TABLE accounts (id INT PRIMARY KEY, budget INT NOT NULL);
                CREATE TABLE entries (
                    id INT PRIMARY KEY,
                    account_id INT NOT NULL REFERENCES accounts(id),
                    amount INT NOT NULL,
                    seq INT NOT NULL,
                    status VARCHAR(16) NOT NULL,
                    ev_date DATE NOT NULL,
                    start_dt DATE NOT NULL,
                    end_dt DATE NOT NULL
                );
                """, DialectType.POSTGRESQL);

        ProjectConfig cfg = new ProjectConfig();
        cfg.setDialect(DialectType.POSTGRESQL);
        cfg.setDefaultRows(6);
        MaskingConfig masking = new MaskingConfig();
        masking.getIncludedTables().add("entries");
        cfg.setMasking(masking);

        TableConfig acctCfg = new TableConfig();
        acctCfg.setParentTable(null);
        acctCfg.setParentCardinalityRules(List.of(new ParentCardinalityRuleConfig()));
        ColumnRuleConfig bRule = new ColumnRuleConfig();
        bRule.setType(GeneratorType.CONSTANT);
        bRule.setConstantValue("100");
        acctCfg.getColumns().put("budget", bRule);
        cfg.getTables().put("accounts", acctCfg);

        TableConfig entCfg = new TableConfig();
        entCfg.setParentTable("accounts");
        LifecycleChainConfig lc = new LifecycleChainConfig();
        lc.setParentTable("accounts");
        lc.setSequenceColumn("seq");
        lc.setDateColumn("ev_date");
        LifecycleChainConfig.LifecycleStepConfig step = new LifecycleChainConfig.LifecycleStepConfig();
        step.setName("INIT");
        step.setMinCount(1);
        step.setMaxCount(1);
        lc.setSteps(List.of(step));
        entCfg.setLifecycleChain(lc);

        ColumnRuleConfig stRule = new ColumnRuleConfig();
        stRule.setType(GeneratorType.CONSTANT);
        stRule.setConstantValue("OPEN");
        entCfg.getColumns().put("status", stRule);
        ColumnRuleConfig seqRule = new ColumnRuleConfig();
        seqRule.setType(GeneratorType.SEQUENCE);
        entCfg.getColumns().put("seq", seqRule);
        ColumnRuleConfig startRule = new ColumnRuleConfig();
        startRule.setType(GeneratorType.CONSTANT);
        startRule.setConstantValue("2026-05-10");
        entCfg.getColumns().put("start_dt", startRule);
        ColumnRuleConfig endRule = new ColumnRuleConfig();
        endRule.setType(GeneratorType.CONSTANT);
        endRule.setConstantValue("2026-05-01"); // end < start!
        entCfg.getColumns().put("end_dt", endRule);
        ColumnRuleConfig evRule = new ColumnRuleConfig();
        evRule.setType(GeneratorType.CONSTANT);
        evRule.setConstantValue("2026-05-01");
        entCfg.getColumns().put("ev_date", evRule);
        ColumnRuleConfig amtRule = new ColumnRuleConfig();
        amtRule.setType(GeneratorType.CONSTANT);
        amtRule.setConstantValue("10");
        entCfg.getColumns().put("amount", amtRule);
        cfg.getTables().put("entries", entCfg);

        BusinessInvariantConfig cardInv = new BusinessInvariantConfig();
        cardInv.setName("max_zero_children");
        cardInv.setTable("accounts");
        cardInv.setType(BusinessInvariantConfig.InvariantType.PARENT_CHILD_CARDINALITY);
        cardInv.setChildTable("entries");
        cardInv.setMinCount(99);
        cardInv.setMaxCount(0);
        cfg.getInvariants().add(cardInv);

        BusinessInvariantConfig sumInv = new BusinessInvariantConfig();
        sumInv.setName("sum_budget");
        sumInv.setTable("entries");
        sumInv.setType(BusinessInvariantConfig.InvariantType.SIBLING_SUM);
        sumInv.setFkColumns(List.of("account_id"));
        sumInv.setSumColumn("amount");
        sumInv.setExpectedTotalExpression("#row['budget']");
        cfg.getInvariants().add(sumInv);

        BusinessInvariantConfig lcInv = new BusinessInvariantConfig();
        lcInv.setName("lc_check");
        lcInv.setTable("entries");
        lcInv.setType(BusinessInvariantConfig.InvariantType.LIFECYCLE_ORDER);
        lcInv.setFkColumns(List.of("account_id"));
        lcInv.setOrderByColumn("seq");
        lcInv.setFirstMatchExpression("#row['seq'] == -1");
        lcInv.setLastMatchExpression("#row['seq'] == -2");
        lcInv.setMonotonicDateColumn("ev_date");
        cfg.getInvariants().add(lcInv);

        BusinessInvariantConfig smInv = new BusinessInvariantConfig();
        smInv.setName("sm_check");
        smInv.setTable("entries");
        smInv.setType(BusinessInvariantConfig.InvariantType.STATE_MACHINE);
        smInv.setFkColumns(List.of("account_id"));
        smInv.setStateColumn("status");
        smInv.setInitialState("CLOSED");
        smInv.setTerminalStates(List.of("DONE"));
        smInv.setAllowedTransitions(Map.of("OPEN", List.of("DONE")));
        cfg.getInvariants().add(smInv);

        BusinessInvariantConfig overlapInv = new BusinessInvariantConfig();
        overlapInv.setName("no_overlap");
        overlapInv.setTable("entries");
        overlapInv.setType(BusinessInvariantConfig.InvariantType.NON_OVERLAPPING_RANGE);
        overlapInv.setColumns(List.of("account_id"));
        overlapInv.setStartColumn("start_dt");
        overlapInv.setEndColumn("end_dt");
        overlapInv.setMaxConcurrent(1);
        cfg.getInvariants().add(overlapInv);

        ProjectConfig.AssertionConfig maxRowsAssert = new ProjectConfig.AssertionConfig();
        maxRowsAssert.setName("max_one_entry");
        maxRowsAssert.setTable("entries");
        maxRowsAssert.setMaxRows(1L);
        cfg.getAssertions().add(maxRowsAssert);

        ProjectConfig.AssertionConfig nullRateAssert = new ProjectConfig.AssertionConfig();
        nullRateAssert.setName("strict_null");
        nullRateAssert.setTable("entries");
        nullRateAssert.setColumn("status");
        nullRateAssert.setMaxNullRate(0.0);
        cfg.getAssertions().add(nullRateAssert);

        PreviewResult res = runner.preview(schema, cfg, new PreviewOptions("entries", 99L, 6, 5_000L));
        assertThat(res.violations()).extracting(PreviewViolation::ruleId)
                .contains("max_zero_children", "sum_budget", "lc_check", "no_overlap", "max_one_entry");

        // Second pass for STATE_MACHINE + PreviewConfigCloner stateMachine clone branch
        entCfg.setLifecycleChain(null);
        StateMachineConfig sm = new StateMachineConfig();
        sm.setParentTable("accounts");
        sm.setStateColumn("status");
        sm.setSequenceColumn("seq");
        sm.setDateColumn("ev_date");
        sm.setInitialState("CLOSED");
        StateMachineConfig.StateConfig sClosed = new StateMachineConfig.StateConfig();
        sClosed.setName("CLOSED");
        StateMachineConfig.StateConfig sOpen = new StateMachineConfig.StateConfig();
        sOpen.setName("OPEN");
        StateMachineConfig.TransitionConfig tr = new StateMachineConfig.TransitionConfig();
        tr.setTo("CLOSED");
        sOpen.getTransitions().add(tr);
        sm.setStates(List.of(sClosed, sOpen));
        entCfg.setStateMachine(sm);
        cfg.getInvariants().remove(lcInv);
        PreviewResult smRes = runner.preview(schema, cfg, new PreviewOptions("entries", 99L, 6, 5_000L));
        assertThat(smRes.violations()).extracting(PreviewViolation::ruleId).contains("sm_check");
    }

    @Test
    void exercisesCheckOperatorsValidOverlapsDeferredUpdatesAndConfigClonerBranches() {
        SchemaModel schema = parser.parse("""
                CREATE TABLE hubs (id INT PRIMARY KEY, tag VARCHAR(16));
                CREATE TABLE events (
                    id INT PRIMARY KEY,
                    hub_id INT NOT NULL REFERENCES hubs(id),
                    a INT NOT NULL CHECK (a <= 5),
                    b INT NOT NULL CHECK (b > 10),
                    c INT NOT NULL CHECK (c < 3),
                    d INT NOT NULL CHECK (d = 7),
                    s VARCHAR(16) NOT NULL CHECK (s IN ('X', 'Y')),
                    start_dt DATE NOT NULL,
                    end_dt DATE NOT NULL
                );
                CREATE TABLE isolated (id INT PRIMARY KEY, note VARCHAR(16));
                """, DialectType.POSTGRESQL);

        ProjectConfig cfg = new ProjectConfig();
        cfg.setDialect(DialectType.POSTGRESQL);
        cfg.setDefaultRows(5);
        cfg.setDataSources(List.of(new DataSourceConfig()));
        TableConfig isoCfg = new TableConfig();
        isoCfg.setMode(TableMode.EXISTING_DB);
        cfg.getTables().put("isolated", isoCfg);

        TableConfig evCfg = new TableConfig();
        ColumnRuleConfig rTen = new ColumnRuleConfig();
        rTen.setType(GeneratorType.CONSTANT);
        rTen.setConstantValue("10");
        evCfg.getColumns().put("a", rTen);
        evCfg.getColumns().put("b", rTen);
        evCfg.getColumns().put("c", rTen);
        evCfg.getColumns().put("d", rTen);
        ColumnRuleConfig rBadS = new ColumnRuleConfig();
        rBadS.setType(GeneratorType.CONSTANT);
        rBadS.setConstantValue("Z");
        evCfg.getColumns().put("s", rBadS);
        ColumnRuleConfig rStart = new ColumnRuleConfig();
        rStart.setType(GeneratorType.CONSTANT);
        rStart.setConstantValue("2026-01-01");
        evCfg.getColumns().put("start_dt", rStart);
        ColumnRuleConfig rEnd = new ColumnRuleConfig();
        rEnd.setType(GeneratorType.CONSTANT);
        rEnd.setConstantValue("2026-01-10");
        evCfg.getColumns().put("end_dt", rEnd);
        RowInvariantConfig dotExpr = new RowInvariantConfig();
        dotExpr.setName("dot_check");
        dotExpr.setExpression("#row['a'] < 5");
        evCfg.getRowInvariants().add(dotExpr);
        cfg.getTables().put("events", evCfg);

        BusinessInvariantConfig overlap = new BusinessInvariantConfig();
        overlap.setName("overlap_pq");
        overlap.setTable("events");
        overlap.setType(BusinessInvariantConfig.InvariantType.NON_OVERLAPPING_RANGE);
        overlap.setColumns(List.of());
        overlap.setStartColumn("start_dt");
        overlap.setEndColumn("end_dt");
        overlap.setWhen("#row['a'] > 0");
        overlap.setMaxConcurrent(1);
        cfg.getInvariants().add(overlap);

        PreviewResult res = runner.preview(schema, cfg, new PreviewOptions(null, 55L, 5, 5_000L));
        assertThat(res.violations()).extracting(PreviewViolation::ruleId).contains("dot_check", "overlap_pq");

        // Micro-preview without saved baseline & null override
        MicroPreviewResult noBase = runner.microPreview(schema, cfg,
                new MicroPreviewOptions("events", null, false, 55L, 3, 5_000L), null);
        assertThat(noBase.beforeRows()).isEmpty();
        assertThat(noBase.afterRows()).hasSize(3);

        // Explicit null polymorphicForeignKeys / null targets from JSON override must not throw NPE
        TableConfig nullPfkOverride = new TableConfig();
        nullPfkOverride.setPolymorphicForeignKeys(null);
        var pfkWithNullTargets = new TableConfig.PolymorphicForeignKeyConfig();
        pfkWithNullTargets.setTargets(null);
        assertThat(runner.microPreview(schema, cfg,
                new MicroPreviewOptions("events", nullPfkOverride, false, 55L, 2, 5_000L), null).afterRows()).hasSize(2);
        nullPfkOverride.setPolymorphicForeignKeys(List.of(pfkWithNullTargets));
        assertThat(runner.microPreview(schema, cfg,
                new MicroPreviewOptions("events", nullPfkOverride, false, 55L, 2, 5_000L), null).afterRows()).hasSize(2);

        // Verify BoundedPreviewSink onDeferredUpdate mutates raw & display rows
        BoundedPreviewSink sink = new BoundedPreviewSink(5);
        dev.sdg.core.schema.TableDef eventsTbl = schema.findTable("events").orElseThrow();
        sink.onTableStart(eventsTbl, TableMode.GENERATE);
        sink.onRow(new GeneratedRow(eventsTbl.id(), 0, new LinkedHashMap<>(Map.of("id", 1, "a", 1)), null));
        sink.onDeferredUpdate(eventsTbl.id(), Map.of("id", 1), new LinkedHashMap<>(Map.of("a", 99)));
        assertThat(sink.bucketFor(eventsTbl.id()).rawRows.getFirst().get("a")).isEqualTo(99);

        // Cover FOREIGN_KEY missing-parent check, comparison ops, empty/null inputs & MicroPreviewResult null guards
        dev.sdg.core.schema.TableDef pTbl = schema.findTable("hubs").orElseThrow();
        sink.onTableStart(pTbl, TableMode.GENERATE);
        sink.onRow(new GeneratedRow(pTbl.id(), 0, new LinkedHashMap<>(Map.of("id", 1)), null));
        sink.onRow(new GeneratedRow(eventsTbl.id(), 1, new LinkedHashMap<>(Map.of("id", 2, "hub_id", 999)), null));
        var plan = new dev.sdg.core.planner.DependencyPlanner().plan(schema, cfg);
        var fkViolations = PreviewViolationInspector.inspect(schema, cfg, plan.insertOrder(), sink);
        assertThat(fkViolations).extracting(PreviewViolation::ruleKind).contains("FOREIGN_KEY");
        assertThat(PreviewViolationInspector.inspect(schema, null, List.of(), sink)).isEmpty();

        var microDefaults = new MicroPreviewOptions("  events ", null, true, null, -1, -1);
        assertThat(microDefaults.rows()).isEqualTo(5);
        var microNulls = new MicroPreviewResult("events", 1L, 0L, null, null, null, null, null, null, null, null);
        assertThat(microNulls.columns()).isEmpty();
        assertThat(microNulls.warnings()).isEmpty();

        // CheckConstraintDef null / != / == / unknown op direct coverage
        ProjectConfig ckCfg = new ProjectConfig();
        var ckTable = new dev.sdg.core.schema.TableDef(
                dev.sdg.core.schema.TableId.of("ck_t"),
                List.of(dev.sdg.core.schema.ColumnDef.builder("x", dev.sdg.core.schema.LogicalType.INTEGER).build(),
                        dev.sdg.core.schema.ColumnDef.builder("y", dev.sdg.core.schema.LogicalType.INTEGER).build()),
                List.of("x"), List.of(), List.of(),
                List.of(
                        new dev.sdg.core.schema.CheckConstraintDef("ck_null", "x > 0", null, List.of(), null, null),
                        new dev.sdg.core.schema.CheckConstraintDef("ck_ne", "x != y", "x", List.of(), null, null, "y", "!="),
                        new dev.sdg.core.schema.CheckConstraintDef("ck_eq", "x = y", "x", List.of(), null, null, "y", "="),
                        new dev.sdg.core.schema.CheckConstraintDef("ck_unk", "x ~ y", "x", List.of(), null, null, "y", "~")
                ));
        BoundedPreviewSink ckSink = new BoundedPreviewSink(5);
        ckSink.onTableStart(ckTable, TableMode.GENERATE);
        ckSink.onRow(new GeneratedRow(ckTable.id(), 0, new LinkedHashMap<>(Map.of("x", 5, "y", 5)), null));
        ckSink.onRow(new GeneratedRow(ckTable.id(), 1, new LinkedHashMap<>(), null));
        SchemaModel ckSchema = new SchemaModel(DialectType.POSTGRESQL, List.of(ckTable));
        var ckPlan = new dev.sdg.core.planner.DependencyPlanner().plan(ckSchema, ckCfg);
        assertThat(PreviewViolationInspector.inspect(ckSchema, ckCfg, ckPlan.insertOrder(), ckSink))
                .extracting(PreviewViolation::ruleId).contains("ck_ne");

        // Cover additional CheckConstraintDef operators & PreviewConfigCloner scoped invariant/assertion filters
        var extraChecks = List.of(
                new dev.sdg.core.schema.CheckConstraintDef("ck_ge", "x >= y", "x", List.of(), null, null, "y", ">="),
                new dev.sdg.core.schema.CheckConstraintDef("ck_le", "x <= y", "x", List.of(), null, null, "y", "<="),
                new dev.sdg.core.schema.CheckConstraintDef("ck_gt", "x > y", "x", List.of(), null, null, "y", ">"),
                new dev.sdg.core.schema.CheckConstraintDef("ck_lt", "x < y", "x", List.of(), null, null, "y", "<"),
                new dev.sdg.core.schema.CheckConstraintDef("ck_neq", "x <> y", "x", List.of(), null, null, "y", "<>")
        );
        var ckTable2 = new dev.sdg.core.schema.TableDef(
                dev.sdg.core.schema.TableId.of("ck_t"),
                List.of(dev.sdg.core.schema.ColumnDef.builder("x", dev.sdg.core.schema.LogicalType.INTEGER).build(),
                        dev.sdg.core.schema.ColumnDef.builder("y", dev.sdg.core.schema.LogicalType.INTEGER).build()),
                List.of("x"), List.of(), List.of(), extraChecks);
        BoundedPreviewSink ckSink2 = new BoundedPreviewSink(5);
        ckSink2.onTableStart(ckTable2, TableMode.GENERATE);
        ckSink2.onRow(new GeneratedRow(ckTable2.id(), 0, new LinkedHashMap<>(Map.of("x", 5, "y", 5)), null));
        ckSink2.onRow(new GeneratedRow(ckTable2.id(), 1, new LinkedHashMap<>(Map.of("x", 2, "y", 9)), null));
        assertThat(PreviewViolationInspector.inspect(new SchemaModel(DialectType.POSTGRESQL, List.of(ckTable2)),
                ckCfg, List.of(new dev.sdg.core.planner.TablePlan(ckTable2, TableMode.GENERATE, 2, List.of(), List.of(), List.of())), ckSink2))
                .extracting(PreviewViolation::ruleId).contains("ck_ge", "ck_gt", "ck_lt");

        ProjectConfig cloneSrc = new ProjectConfig();
        cloneSrc.setDialect(DialectType.POSTGRESQL);
        TableConfig tSub = new TableConfig();
        tSub.setScenarios(List.of(scenario("s1", 2, "A")));
        cloneSrc.getTables().put("events", tSub);
        var aKeep = new ProjectConfig.AssertionConfig();
        aKeep.setTable("events");
        var aDrop = new ProjectConfig.AssertionConfig();
        aDrop.setTable("other_tbl");
        cloneSrc.setAssertions(List.of(aKeep, aDrop));
        var iDrop = new BusinessInvariantConfig();
        iDrop.setTable("other_tbl");
        var iKeepDropChild = new BusinessInvariantConfig();
        iKeepDropChild.setTable("hubs");
        iKeepDropChild.setChildTable("other_tbl");
        cloneSrc.setInvariants(List.of(iDrop, iKeepDropChild));
        ProjectConfig cloned = PreviewConfigCloner.shallowCloneForSubgraph(
                schema, cloneSrc, Set.of(pTbl.id(), eventsTbl.id()));
        assertThat(cloned.getAssertions()).hasSize(1);
        assertThat(cloned.getInvariants()).isEmpty();

        assertThat(PreviewConfigCloner.extractSubgraphTableIds(schema, cloneSrc, null, false)).isEmpty();
        assertThat(PreviewConfigCloner.extractSubgraphTableIds(schema, cloneSrc, Set.of(pTbl.id()), true))
                .contains(pTbl.id(), eventsTbl.id());
        TableConfig sfkTable = new TableConfig();
        ScopedForeignKeyConfig sfk = ScopedForeignKeyConfig.of("sfk", List.of("hub_id"), "id", "hub_id");
        sfkTable.setScopedForeignKeys(List.of(sfk));
        TableConfig.PolymorphicForeignKeyConfig pfk = new TableConfig.PolymorphicForeignKeyConfig();
        TableConfig.PolymorphicTarget pt = new TableConfig.PolymorphicTarget();
        pt.setTable("hubs");
        pfk.setTargets(Map.of("HUB", pt));
        sfkTable.setPolymorphicForeignKeys(List.of(pfk));
        sfkTable.setSelfRefHierarchy(new SelfRefHierarchyConfig());
        sfkTable.setSiblingSplits(List.of(new SiblingSplitConfig()));
        sfkTable.setLogicalUniqueKeys(List.of(new LogicalUniqueKeyConfig()));
        sfkTable.setNullGroups(List.of(new NullGroupConfig()));
        sfkTable.setTimeSeriesDrifts(List.of(new TimeSeriesDriftConfig()));
        sfkTable.setCategoricalDependencies(List.of(new CategoricalDependencyConfig()));
        sfkTable.setParentCardinalityRules(List.of(new ParentCardinalityRuleConfig()));
        cloneSrc.getTables().put("events", sfkTable);
        cloneSrc.setMasking(new MaskingConfig());
        assertThat(PreviewConfigCloner.extractSubgraphTableIds(schema, cloneSrc, Set.of(eventsTbl.id()), false))
                .contains(pTbl.id(), eventsTbl.id());
        ProjectConfig clonedRich = PreviewConfigCloner.shallowCloneForSubgraph(schema, cloneSrc, Set.of());
        assertThat(clonedRich.getMasking()).isNotNull();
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
