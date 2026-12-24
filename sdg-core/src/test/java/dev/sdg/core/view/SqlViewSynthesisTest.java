package dev.sdg.core.view;

import dev.sdg.core.api.PublicApi;
import dev.sdg.core.config.*;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.generator.GeneratedRow;
import dev.sdg.core.generator.RowSink;
import dev.sdg.core.generator.SyntheticDataGenerator;
import dev.sdg.core.parser.DdlSchemaParser;
import dev.sdg.core.planner.DependencyPlanner;
import dev.sdg.core.planner.GenerationPlan;
import dev.sdg.core.planner.TablePlan;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.view.ViewSynthesisModels.*;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.Date;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * End-to-end tests for SQL View-Driven Data Synthesis ({@link SqlViewAnalyzer},
 * {@link ViewConstraintCompiler}, and {@link ViewSynthesisModels}), including real in-memory
 * H2 SQL view execution proofs.
 */
class SqlViewSynthesisTest {

    private static final String CORE_DDL = """
            CREATE TABLE regions (
                id INT PRIMARY KEY,
                code VARCHAR(10) NOT NULL
            );

            CREATE TABLE customers (
                id INT PRIMARY KEY,
                region_id INT NOT NULL REFERENCES regions(id),
                customer_code VARCHAR(24) NOT NULL,
                tier VARCHAR(16) NOT NULL CHECK (tier IN ('BRONZE', 'SILVER', 'GOLD', 'PLATINUM')),
                country VARCHAR(8) NOT NULL,
                active BOOLEAN NOT NULL,
                notes VARCHAR(64)
            );

            CREATE TABLE orders (
                id INT PRIMARY KEY,
                customer_id INT NOT NULL REFERENCES customers(id),
                status VARCHAR(16) NOT NULL CHECK (status IN ('DRAFT', 'PAID', 'SHIPPED', 'CANCELLED')),
                amount DECIMAL(10, 2) NOT NULL CHECK (amount >= 0),
                ordered_at DATE NOT NULL,
                shipped_at DATE,
                coupon_code VARCHAR(24)
            );
            """;

    private final DdlSchemaParser ddlParser = new DdlSchemaParser();
    private final SqlViewAnalyzer analyzer = new SqlViewAnalyzer();
    private final ViewConstraintCompiler compiler = new ViewConstraintCompiler();
    private final SyntheticDataGenerator generator = new SyntheticDataGenerator();

    private SchemaModel coreSchema() {
        return ddlParser.parse(CORE_DDL, DialectType.GENERIC);
    }

    @Test
    void publicApiAnnotationPresentAndOptionsDefaultsNormalized() {
        assertThat(SqlViewAnalyzer.class.isAnnotationPresent(PublicApi.class)).isTrue();
        assertThat(ViewConstraintCompiler.class.isAnnotationPresent(PublicApi.class)).isTrue();
        assertThat(ViewSynthesisModels.class.isAnnotationPresent(PublicApi.class)).isTrue();

        ViewSynthesisOptions defaults = ViewSynthesisOptions.defaults();
        assertThat(defaults.applyMode()).isEqualTo(ApplyMode.MERGE_PROJECT_RULES);
        assertThat(defaults.scenarioCount()).isEqualTo(20);
        assertThat(defaults.previewRows()).isEqualTo(20);
        assertThat(defaults.seed()).isEqualTo(42L);
        assertThat(defaults.effectiveScenarioName("sales.v_vip-orders")).isEqualTo("view_sales_v_vip_orders");
        assertThat(defaults.effectiveScenarioName("   ")).isEqualTo("view_ad_hoc_view");

        ViewSynthesisOptions clamped = new ViewSynthesisOptions(null, "  custom_sc  ", -5, 999, 7L);
        assertThat(clamped.applyMode()).isEqualTo(ApplyMode.MERGE_PROJECT_RULES);
        assertThat(clamped.scenarioCount()).isEqualTo(20);
        assertThat(clamped.previewRows()).isEqualTo(200);
        assertThat(clamped.effectiveScenarioName("ignored")).isEqualTo("custom_sc");
    }

    @Test
    void compilesMultiTableVipViewAndProvesRealH2Execution() throws Exception {
        SchemaModel schema = coreSchema();
        String viewSql = """
                -- High-value VIP orders view
                CREATE VIEW v_vip_orders AS
                SELECT c.id AS customer_id,
                       c.customer_code,
                       c.tier,
                       o.id AS order_id,
                       o.status,
                       o.amount,
                       o.ordered_at,
                       o.shipped_at,
                       o.coupon_code
                FROM customers c
                INNER JOIN orders o ON o.customer_id = c.id
                WHERE c.tier = 'GOLD'
                  AND c.country IN ('US', 'CA')
                  AND c.customer_code LIKE 'VIP-%'
                  AND o.status IN ('PAID', 'SHIPPED')
                  AND o.amount BETWEEN 500 AND 2000
                  AND o.ordered_at >= DATE '2025-01-01'
                  AND o.shipped_at >= o.ordered_at
                  AND o.coupon_code IS NOT NULL
                """;

        ProjectConfig baseConfig = new ProjectConfig();
        baseConfig.setDefaultRows(15);
        baseConfig.setProjectTables(new ArrayList<>(List.of("customers")));
        TableConfig skippedOrders = new TableConfig();
        skippedOrders.setMode(TableMode.SKIP);
        baseConfig.getTables().put("orders", skippedOrders);

        ViewSynthesisPlan plan = compiler.compile(viewSql, schema, baseConfig, ViewSynthesisOptions.defaults());

        // Caller's base config must never be mutated
        assertThat(baseConfig.getTables().get("orders").getMode()).isEqualTo(TableMode.SKIP);
        assertThat(baseConfig.getSubsetTables()).isEmpty();

        assertThat(plan.viewName()).isEqualTo("v_vip_orders");
        assertThat(plan.applyMode()).isEqualTo(ApplyMode.MERGE_PROJECT_RULES);
        assertThat(plan.baseTables()).containsExactly("customers", "orders");
        assertThat(plan.requiredParentTables()).containsExactly("regions");
        assertThat(plan.validationIssues()).isEmpty();
        assertThat(plan.appliedRuleSummaries()).isNotEmpty();

        // All extracted predicates must be ENFORCED
        assertThat(plan.analysis().predicates()).isNotEmpty();
        assertThat(plan.analysis().predicates()).allSatisfy(p ->
                assertThat(p.status()).isEqualTo(PredicateStatus.ENFORCED));

        // Compiled config checks
        ProjectConfig compiled = plan.compiledConfig();
        assertThat(compiled.getTables().get("orders").getMode()).isEqualTo(TableMode.GENERATE);
        assertThat(compiled.getTables().get("orders").getMinPerParent()).isGreaterThanOrEqualTo(1);
        assertThat(compiled.getTables().get("orders").getRowInvariants()).isNotEmpty();
        assertThat(compiled.getProjectTables()).contains("customers", "orders", "regions");

        ColumnRuleConfig codeRule = compiled.getTables().get("customers").getColumns().get("customer_code");
        assertThat(codeRule.getType()).isEqualTo(GeneratorType.PATTERN);
        assertThat(codeRule.getMask()).startsWith("VIP-");

        ColumnRuleConfig amountRule = compiled.getTables().get("orders").getColumns().get("amount");
        assertThat(amountRule.getType()).isEqualTo(GeneratorType.RANGE);
        assertThat(amountRule.getMin()).isEqualByComparingTo("500");
        assertThat(amountRule.getMax()).isEqualByComparingTo("2000");

        // In-memory preview checks
        assertThat(plan.previewColumns()).containsExactly(
                "customer_id", "customer_code", "tier", "order_id",
                "status", "amount", "ordered_at", "shipped_at", "coupon_code");
        assertThat(plan.previewViewRows()).isNotEmpty();
        assertThat(plan.matchedRows()).isGreaterThan(0);
        assertThat(plan.evaluatedRows()).isGreaterThanOrEqualTo(plan.matchedRows());
        assertThat(plan.previewBaseTableRows()).containsKeys("customers", "orders");

        // Real H2 SQL execution proof
        List<Map<String, Object>> h2Rows = executeViewInH2(schema, compiled, viewSql, "v_vip_orders");
        assertThat(h2Rows).isNotEmpty();
        for (Map<String, Object> row : h2Rows) {
            assertThat(row.get("TIER")).isEqualTo("GOLD");
            assertThat((String) row.get("CUSTOMER_CODE")).startsWith("VIP-");
            assertThat(row.get("STATUS")).isIn("PAID", "SHIPPED");
            BigDecimal amt = (BigDecimal) row.get("AMOUNT");
            assertThat(amt).isBetween(new BigDecimal("500.00"), new BigDecimal("2000.00"));
            LocalDate orderedAt = ((Date) row.get("ORDERED_AT")).toLocalDate();
            LocalDate shippedAt = ((Date) row.get("SHIPPED_AT")).toLocalDate();
            assertThat(orderedAt).isAfterOrEqualTo(LocalDate.of(2025, 1, 1));
            assertThat(shippedAt).isAfterOrEqualTo(orderedAt);
            assertThat(row.get("COUPON_CODE")).isNotNull();
        }
    }

    @Test
    void saveScenarioModePreservesBaseRulesAndProducesMatchingH2Rows() throws Exception {
        SchemaModel schema = coreSchema();
        ProjectConfig baseConfig = new ProjectConfig();
        baseConfig.setDefaultRows(10);

        TableConfig custTc = new TableConfig();
        ColumnRuleConfig baseTier = new ColumnRuleConfig();
        baseTier.setType(GeneratorType.CONSTANT);
        baseTier.setConstantValue("BRONZE");
        custTc.getColumns().put("tier", baseTier);
        baseConfig.getTables().put("customers", custTc);

        TableConfig ordTc = new TableConfig();
        ColumnRuleConfig baseStatus = new ColumnRuleConfig();
        baseStatus.setType(GeneratorType.CONSTANT);
        baseStatus.setConstantValue("DRAFT");
        ordTc.getColumns().put("status", baseStatus);
        baseConfig.getTables().put("orders", ordTc);

        String viewSql = """
                CREATE VIEW v_gold_paid_orders AS
                SELECT c.id AS customer_id, c.tier, o.id AS order_id, o.status, o.amount
                FROM customers c
                JOIN orders o ON o.customer_id = c.id
                WHERE c.tier = 'GOLD'
                  AND o.status = 'PAID'
                  AND o.amount >= 750
                """;

        ViewSynthesisOptions opts = new ViewSynthesisOptions(ApplyMode.SAVE_SCENARIO, "qa_gold_paid", 12, 15, 99L);
        ViewSynthesisPlan plan = compiler.compile(viewSql, schema, baseConfig, opts);

        assertThat(plan.validationIssues()).isEmpty();
        assertThat(plan.applyMode()).isEqualTo(ApplyMode.SAVE_SCENARIO);
        ProjectConfig compiled = plan.compiledConfig();

        // Base rules MUST remain completely untouched
        assertThat(compiled.getTables().get("customers").getColumns().get("tier").getConstantValue())
                .isEqualTo("BRONZE");
        assertThat(compiled.getTables().get("orders").getColumns().get("status").getConstantValue())
                .isEqualTo("DRAFT");

        // Named scenarios added with rows >= scenarioCount + 10
        assertThat(compiled.getTables().get("customers").getRows()).isGreaterThanOrEqualTo(22);
        assertThat(compiled.getTables().get("customers").getScenarios())
                .anySatisfy(sc -> {
                    assertThat(sc.getName()).isEqualTo("qa_gold_paid");
                    assertThat(sc.getCount()).isEqualTo(12);
                    assertThat(sc.getColumnOverrides()).containsKey("tier");
                });
        assertThat(compiled.getTables().get("orders").getScenarios())
                .anySatisfy(sc -> {
                    assertThat(sc.getName()).isEqualTo("qa_gold_paid");
                    assertThat(sc.getCount()).isEqualTo(12);
                    assertThat(sc.getColumnOverrides()).containsKeys("status", "amount");
                });

        // Re-applying same scenario name replaces in-place instead of duplicating
        ViewSynthesisPlan reapplied = compiler.compile(viewSql, schema, compiled, opts);
        assertThat(reapplied.compiledConfig().getTables().get("customers").getScenarios()).hasSize(1);

        assertThat(plan.previewViewRows()).isNotEmpty();

        // Real H2 SQL execution proof
        List<Map<String, Object>> h2Rows = executeViewInH2(schema, compiled, viewSql, "v_gold_paid_orders");
        assertThat(h2Rows).hasSizeGreaterThanOrEqualTo(10);
        for (Map<String, Object> row : h2Rows) {
            assertThat(row.get("TIER")).isEqualTo("GOLD");
            assertThat(row.get("STATUS")).isEqualTo("PAID");
            assertThat((BigDecimal) row.get("AMOUNT")).isGreaterThanOrEqualTo(new BigDecimal("750.00"));
        }
    }

    @Test
    void detectsAntiJoinAndProducesMatchingOrphanRowsInH2() throws Exception {
        SchemaModel schema = coreSchema();
        String viewSql = """
                CREATE VIEW v_customers_without_orders AS
                SELECT c.id AS customer_id, c.tier, c.country
                FROM customers c
                LEFT JOIN orders o ON o.customer_id = c.id
                WHERE o.id IS NULL
                  AND c.tier = 'SILVER'
                """;

        ViewSynthesisPlan plan = compiler.compile(viewSql, schema, new ProjectConfig(), ViewSynthesisOptions.defaults());
        assertThat(plan.validationIssues()).isEmpty();
        assertThat(plan.analysis().joins()).singleElement().satisfies(edge -> {
            assertThat(edge.kind()).isEqualTo(ViewJoinKind.ANTI_LEFT);
            assertThat(edge.leftTable()).isEqualTo("customers");
            assertThat(edge.rightTable()).isEqualTo("orders");
        });
        assertThat(plan.analysis().predicates()).anySatisfy(p -> {
            assertThat(p.operator()).isEqualTo("ANTI_JOIN_IS_NULL");
            assertThat(p.status()).isEqualTo(PredicateStatus.ENFORCED);
        });

        TableConfig ordersTc = plan.compiledConfig().getTables().get("orders");
        assertThat(ordersTc.getMinPerParent()).isEqualTo(0);
        assertThat(ordersTc.getMaxPerParent()).isEqualTo(0);
        assertThat(plan.previewViewRows()).isNotEmpty();

        // Real H2 SQL execution proof
        List<Map<String, Object>> h2Rows = executeViewInH2(schema, plan.compiledConfig(), viewSql, "v_customers_without_orders");
        assertThat(h2Rows).isNotEmpty();
        assertThat(h2Rows).allSatisfy(row -> assertThat(row.get("TIER")).isEqualTo("SILVER"));
    }

    @Test
    void supportsCteOrCollapsingGroupByHavingCountAndSumInH2() throws Exception {
        SchemaModel schema = coreSchema();
        String viewSql = """
                CREATE VIEW v_high_value_cte AS
                WITH qualified_orders AS (
                    SELECT o.id AS order_id, o.customer_id, o.amount, o.status
                    FROM orders o
                    WHERE o.status = 'PAID' OR o.status = 'SHIPPED'
                )
                SELECT c.id AS customer_id,
                       c.tier,
                       COUNT(*) AS order_count,
                       SUM(qo.amount) AS total_spend
                FROM customers c
                JOIN qualified_orders qo ON qo.customer_id = c.id
                WHERE c.tier = 'GOLD'
                GROUP BY c.id, c.tier
                HAVING COUNT(*) >= 2 AND SUM(qo.amount) >= 500
                """;

        ViewSynthesisPlan plan = compiler.compile(viewSql, schema, new ProjectConfig(), ViewSynthesisOptions.defaults());
        assertThat(plan.validationIssues()).isEmpty();
        assertThat(plan.baseTables()).containsExactlyInAnyOrder("customers", "orders");
        assertThat(plan.analysis().groupByColumns()).containsExactly("customers.id", "customers.tier");

        // Collapsed OR equality becomes ENFORCED IN
        assertThat(plan.analysis().predicates()).anySatisfy(p -> {
            assertThat(p.targetTable()).isEqualTo("orders");
            assertThat(p.targetColumn()).isEqualTo("status");
            assertThat(p.operator()).isEqualTo("IN");
            assertThat(p.literalValues()).containsExactly("PAID", "SHIPPED");
            assertThat(p.status()).isEqualTo(PredicateStatus.ENFORCED);
        });
        // HAVING COUNT & HAVING SUM become APPROXIMATED
        assertThat(plan.analysis().predicates()).anySatisfy(p -> {
            assertThat(p.operator()).isEqualTo("HAVING_COUNT");
            assertThat(p.status()).isEqualTo(PredicateStatus.APPROXIMATED);
        });
        assertThat(plan.analysis().predicates()).anySatisfy(p -> {
            assertThat(p.operator()).isEqualTo("HAVING_SUM");
            assertThat(p.status()).isEqualTo(PredicateStatus.APPROXIMATED);
        });

        assertThat(plan.compiledConfig().getTables().get("orders").getMinPerParent()).isGreaterThanOrEqualTo(2);
        assertThat(plan.previewViewRows()).isNotEmpty();
        assertThat(plan.previewViewRows()).allSatisfy(row -> {
            assertThat((Integer) row.get("order_count")).isGreaterThanOrEqualTo(2);
            assertThat((BigDecimal) row.get("total_spend")).isGreaterThanOrEqualTo(new BigDecimal("500"));
        });

        // Real H2 SQL execution proof
        List<Map<String, Object>> h2Rows = executeViewInH2(schema, plan.compiledConfig(), viewSql, "v_high_value_cte");
        assertThat(h2Rows).isNotEmpty();
        for (Map<String, Object> row : h2Rows) {
            assertThat(row.get("TIER")).isEqualTo("GOLD");
            assertThat(((Number) row.get("ORDER_COUNT")).longValue()).isGreaterThanOrEqualTo(2L);
            assertThat((BigDecimal) row.get("TOTAL_SPEND")).isGreaterThanOrEqualTo(new BigDecimal("500.00"));
        }
    }

    @Test
    void flagsUnsupportedClausesAndRejectsDangerousMutations() {
        SchemaModel schema = coreSchema();

        // 1. Window function + EXISTS + unmapped table
        String complexSql = """
                CREATE VIEW v_complex AS
                SELECT c.id,
                       ROW_NUMBER() OVER (PARTITION BY c.tier ORDER BY c.id) AS rn
                FROM customers c
                JOIN ghost_table g ON g.customer_id = c.id
                WHERE EXISTS (SELECT 1 FROM orders o WHERE o.customer_id = c.id)
                  AND c.tier NOT LIKE 'TEST%'
                """;
        ViewAnalysis complex = analyzer.analyze(complexSql, schema);
        assertThat(complex.unmappedTables()).containsExactly("ghost_table");
        assertThat(complex.warnings()).isNotEmpty();
        assertThat(complex.predicates()).anySatisfy(p -> {
            assertThat(p.operator()).isEqualTo("WINDOW");
            assertThat(p.status()).isEqualTo(PredicateStatus.UNSUPPORTED_MANUAL);
        });
        assertThat(complex.predicates()).anySatisfy(p -> {
            assertThat(p.operator()).isEqualTo("EXISTS");
            assertThat(p.status()).isEqualTo(PredicateStatus.UNSUPPORTED_MANUAL);
        });
        assertThat(complex.predicates()).anySatisfy(p -> {
            assertThat(p.operator()).isEqualTo("NOT LIKE");
            assertThat(p.status()).isEqualTo(PredicateStatus.UNSUPPORTED_MANUAL);
        });

        // 2. Recursive CTE
        String recursiveSql = """
                WITH RECURSIVE tree AS (
                    SELECT id, region_id FROM customers WHERE id = 1
                    UNION ALL
                    SELECT c.id, c.region_id FROM customers c JOIN tree t ON c.region_id = t.id
                )
                SELECT * FROM tree
                """;
        ViewAnalysis rec = analyzer.analyze(recursiveSql, schema);
        assertThat(rec.viewName()).isEqualTo("ad_hoc_view");
        assertThat(rec.predicates()).anySatisfy(p -> {
            assertThat(p.operator()).isEqualTo("WITH_RECURSIVE");
            assertThat(p.status()).isEqualTo(PredicateStatus.UNSUPPORTED_MANUAL);
        });

        // 3. Security rejections: DML / DDL / multi-statement / blank
        assertThatThrownBy(() -> analyzer.analyze("DROP TABLE customers", schema))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Only read-only SELECT or CREATE VIEW");
        assertThatThrownBy(() -> analyzer.analyze("DELETE FROM orders WHERE id = 1", schema))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> analyzer.analyze("INSERT INTO regions VALUES (1, 'US')", schema))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> analyzer.analyze("UPDATE customers SET tier = 'GOLD'", schema))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> analyzer.analyze("SELECT * FROM customers; DROP TABLE orders;", schema))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Multiple SQL statements");
        assertThatThrownBy(() -> analyzer.analyze("   ", schema))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void handlesExclusionsNegationsStrictBoundsRelativeDatesAndRegexLike() throws Exception {
        SchemaModel schema = coreSchema();
        String viewSql = """
                /* Dialect materialized view with comments and exclusions */
                CREATE OR REPLACE MATERIALIZED VIEW v_filtered_orders AS
                SELECT o.id, o.status, o.amount, o.ordered_at, o.coupon_code, c.active, c.notes
                FROM orders o, customers c
                WHERE o.customer_id = c.id
                  AND o.status != 'CANCELLED'
                  AND o.status NOT IN ('DRAFT')
                  AND 100 < o.amount
                  AND o.amount < 900
                  AND o.ordered_at >= CURRENT_DATE - INTERVAL '30' DAY
                  AND o.coupon_code LIKE 'alpha-%'
                  AND c.active IS TRUE
                  AND c.notes IS NULL
                WITH NO DATA;
                """;

        ProjectConfig baseCfg = new ProjectConfig();
        baseCfg.setDefaultRows(10);
        TableConfig regionTc = new TableConfig();
        regionTc.setMode(TableMode.EXISTING_DB);
        baseCfg.getTables().put("regions", regionTc);

        ViewSynthesisPlan plan = compiler.compile(viewSql, schema, baseCfg, ViewSynthesisOptions.defaults());
        assertThat(plan.viewName()).isEqualTo("v_filtered_orders");
        assertThat(plan.validationIssues()).isEmpty();

        // Implicit comma join became INNER join edge
        assertThat(plan.analysis().joins()).anySatisfy(e -> assertThat(e.kind()).isEqualTo(ViewJoinKind.INNER));

        // CHECK constraint on orders.status filtered out CANCELLED & DRAFT -> PAID, SHIPPED
        ColumnRuleConfig statusRule = plan.compiledConfig().getTables().get("orders").getColumns().get("status");
        assertThat(statusRule.getType()).isEqualTo(GeneratorType.CODE_SET);
        assertThat(statusRule.getValues()).extracting(ColumnRuleConfig.WeightedValue::getValue)
                .containsExactlyInAnyOrder("PAID", "SHIPPED");

        // Lowercase 'a' in LIKE 'alpha-%' switches cleanly to REGEX (avoiding PATTERN 'a' wildcard)
        ColumnRuleConfig couponRule = plan.compiledConfig().getTables().get("orders").getColumns().get("coupon_code");
        assertThat(couponRule.getType()).isEqualTo(GeneratorType.REGEX);
        assertThat(couponRule.getRegex()).startsWith("alpha-");

        // Strict bounds nudged inward for DECIMAL(10, 2)
        ColumnRuleConfig amtRule = plan.compiledConfig().getTables().get("orders").getColumns().get("amount");
        assertThat(amtRule.getMin()).isEqualByComparingTo("100.01");
        assertThat(amtRule.getMax()).isEqualByComparingTo("899.99");

        // Relative date bound compiled to DynamicDateParser syntax
        ColumnRuleConfig dateRule = plan.compiledConfig().getTables().get("orders").getColumns().get("ordered_at");
        assertThat(dateRule.getStartDate()).isEqualTo("TODAY-30d");

        // Nullable IS NULL -> nullRate 1.0
        assertThat(plan.compiledConfig().getTables().get("customers").getColumns().get("notes").getNullRate())
                .isEqualTo(1.0);

        // Preview succeeded even though regions was EXISTING_DB
        assertThat(plan.previewViewRows()).isNotEmpty();
        assertThat(plan.previewViewRows()).allSatisfy(r -> {
            assertThat((String) r.get("coupon_code")).startsWith("alpha-");
            assertThat(r.get("active")).isEqualTo(true);
            assertThat(r.get("notes")).isNull();
        });
    }

    @Test
    void coversOrApproximationSubqueriesSetOpsContradictionsAndJoinVariants() {
        SchemaModel schema = coreSchema();

        // Non-collapsible OR + contains LIKE + NOT expressions + subquery IN + complex HAVING
        String richSql = """
                SELECT c.id, c.country, AVG(o.amount) AS avg_amt, MIN(o.amount) AS min_amt, MAX(o.amount) AS max_amt
                FROM customers c
                LEFT JOIN orders o ON o.customer_id = c.id
                WHERE (c.tier = 'GOLD' OR o.amount > 1000)
                  AND c.customer_code LIKE '%MID%'
                  AND NOT (c.notes IS NULL)
                  AND NOT (o.amount > 5000)
                  AND o.id IN (SELECT id FROM orders)
                  AND o.amount NOT BETWEEN 1 AND 5
                GROUP BY c.id, c.country
                HAVING AVG(o.amount) > 200
                """;
        ViewAnalysis rich = analyzer.analyze(richSql, schema);
        assertThat(rich.predicates()).anySatisfy(p -> assertThat(p.status()).isEqualTo(PredicateStatus.APPROXIMATED));
        assertThat(rich.predicates()).anySatisfy(p -> {
            assertThat(p.operator()).isEqualTo("IN");
            assertThat(p.status()).isEqualTo(PredicateStatus.UNSUPPORTED_MANUAL);
        });
        assertThat(rich.predicates()).anySatisfy(p -> {
            assertThat(p.operator()).isEqualTo("NOT BETWEEN");
            assertThat(p.status()).isEqualTo(PredicateStatus.UNSUPPORTED_MANUAL);
        });
        assertThat(rich.predicates()).anySatisfy(p -> {
            assertThat(p.operator()).isEqualTo("HAVING");
            assertThat(p.status()).isEqualTo(PredicateStatus.UNSUPPORTED_MANUAL);
        });

        // Contradictory predicates & IS NULL on NOT NULL column surface in validationIssues
        String contradictorySql = """
                SELECT id FROM orders
                WHERE status = 'PAID' AND status = 'SHIPPED'
                  AND amount > 1000 AND amount < 100
                  AND id IS NULL
                """;
        ViewSynthesisPlan badPlan = compiler.compile(contradictorySql, schema, new ProjectConfig(), ViewSynthesisOptions.defaults());
        assertThat(badPlan.validationIssues()).hasSizeGreaterThanOrEqualTo(3);
        assertThat(badPlan.previewViewRows()).isEmpty();

        // Explicit view column aliases, SELECT *, UNION, RIGHT/FULL/CROSS joins, inline FROM subquery
        String aliasUnionSql = """
                CREATE VIEW v_aliased (cid, ccode) AS
                SELECT id, customer_code FROM customers WHERE country != 'ZZ' AND active != FALSE
                UNION ALL
                SELECT id, customer_code FROM customers
                """;
        ViewAnalysis aliasAnalysis = analyzer.analyze(aliasUnionSql, schema);
        assertThat(aliasAnalysis.projections()).extracting(ViewProjection::outputAlias).containsExactly("cid", "ccode");
        assertThat(aliasAnalysis.predicates()).anySatisfy(p -> assertThat(p.operator()).isEqualTo("SET_OP"));

        String inlineSubSql = """
                SELECT sub.*
                FROM (SELECT c.id, c.tier, c.country FROM customers c WHERE c.country != 'XX') sub
                CROSS JOIN regions r
                """;
        ViewSynthesisPlan inlinePlan = compiler.compile(inlineSubSql, schema, new ProjectConfig(),
                new ViewSynthesisOptions(ApplyMode.MERGE_PROJECT_RULES, null, 10, 10, 11L));
        assertThat(inlinePlan.validationIssues()).isEmpty();
        assertThat(inlinePlan.analysis().joins()).anySatisfy(j -> assertThat(j.kind()).isEqualTo(ViewJoinKind.CROSS));
        assertThat(inlinePlan.previewViewRows()).isNotEmpty();

        // Exclusion fallbacks on numeric, date, and base CODE_SET + exact LIKE + same-table equality
        String exclSql = """
                SELECT o.id, o.amount, o.ordered_at, o.shipped_at, o.coupon_code
                FROM orders o
                WHERE o.amount != 50
                  AND o.ordered_at != DATE '2024-01-01'
                  AND o.coupon_code LIKE 'EXACTCODE'
                  AND o.shipped_at = o.ordered_at
                """;
        ViewSynthesisPlan exclPlan = compiler.compile(exclSql, schema, new ProjectConfig(), ViewSynthesisOptions.defaults());
        assertThat(exclPlan.validationIssues()).isEmpty();
        assertThat(exclPlan.previewViewRows()).isNotEmpty();
        assertThat(exclPlan.previewViewRows()).allSatisfy(row -> {
            assertThat(row.get("coupon_code")).isEqualTo("EXACTCODE");
            assertThat(row.get("shipped_at")).isEqualTo(row.get("ordered_at"));
        });
    }

    @Test
    void coversPreAnalyzedCompileOverloadNegationsBaseCodeSetExclusionAndOuterJoins() {
        SchemaModel schema = coreSchema();

        ProjectConfig baseWithCodeSet = new ProjectConfig();
        baseWithCodeSet.setDefaultRows(8);
        TableConfig custTc = new TableConfig();
        ColumnRuleConfig countrySet = new ColumnRuleConfig();
        countrySet.setType(GeneratorType.CODE_SET);
        countrySet.setValues(List.of(
                new ColumnRuleConfig.WeightedValue("US", 1),
                new ColumnRuleConfig.WeightedValue("CA", 1),
                new ColumnRuleConfig.WeightedValue("XX", 1)
        ));
        custTc.getColumns().put("country", countrySet);
        baseWithCodeSet.getTables().put("customers", custTc);

        String negSql = """
                SELECT *
                FROM customers c
                RIGHT JOIN orders o ON o.customer_id = c.id
                WHERE NOT (c.country = 'XX')
                  AND NOT (c.tier != 'GOLD')
                  AND NOT (o.status IN ('CANCELLED', 'DRAFT'))
                  AND NOT (o.amount < 100)
                  AND NOT (o.amount >= 500)
                  AND NOT (o.amount <= 50)
                  AND o.ordered_at <= CURRENT_DATE
                """;
        ViewAnalysis preAnalyzed = analyzer.analyze(negSql, schema);
        assertThat(preAnalyzed.joins()).anySatisfy(j -> assertThat(j.kind()).isEqualTo(ViewJoinKind.RIGHT));

        ViewSynthesisPlan plan = compiler.compile(preAnalyzed, schema, baseWithCodeSet,
                new ViewSynthesisOptions(ApplyMode.MERGE_PROJECT_RULES, null, 10, 10, 123L));
        assertThat(plan.validationIssues()).isEmpty();
        ColumnRuleConfig compiledCountry = plan.compiledConfig().getTables().get("customers").getColumns().get("country");
        assertThat(compiledCountry.getType()).isEqualTo(GeneratorType.CODE_SET);
        assertThat(compiledCountry.getValues()).extracting(ColumnRuleConfig.WeightedValue::getValue)
                .containsExactlyInAnyOrder("US", "CA");
        assertThat(plan.previewViewRows()).isNotEmpty();

        // FULL JOIN + HAVING COUNT(col) > 1 + HAVING SUM > N
        String fullHavingSql = """
                SELECT c.id, COUNT(o.id) AS cnt, SUM(o.amount) AS total
                FROM customers c
                FULL JOIN orders o ON o.customer_id = c.id
                GROUP BY c.id
                HAVING COUNT(o.id) > 1 AND 300 < SUM(o.amount)
                """;
        ViewSynthesisPlan fullPlan = compiler.compile(fullHavingSql, schema, new ProjectConfig(),
                new ViewSynthesisOptions(ApplyMode.MERGE_PROJECT_RULES, null, 10, 10, 55L));
        assertThat(fullPlan.validationIssues()).isEmpty();
        assertThat(fullPlan.analysis().joins()).anySatisfy(j -> assertThat(j.kind()).isEqualTo(ViewJoinKind.FULL));
        assertThat(fullPlan.compiledConfig().getTables().get("orders").getMinPerParent()).isGreaterThanOrEqualTo(2);
    }

    private List<Map<String, Object>> executeViewInH2(
            SchemaModel schema, ProjectConfig config, String createViewSql, String viewName
    ) throws Exception {
        RowSink.InMemory sink = new RowSink.InMemory();
        generator.generate(schema, config, sink);
        GenerationPlan genPlan = new DependencyPlanner().plan(schema, config);

        String url = "jdbc:h2:mem:sdg_view_test_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1";
        try (Connection conn = DriverManager.getConnection(url, "sa", "");
             Statement stmt = conn.createStatement()) {
            for (String ddlStmt : CORE_DDL.split(";")) {
                if (!ddlStmt.isBlank()) stmt.execute(ddlStmt.trim());
            }
            stmt.execute(createViewSql);

            for (TablePlan tp : genPlan.insertOrder()) {
                TableDef td = tp.table();
                List<GeneratedRow> rows = sink.rowsFor(td.id());
                if (rows.isEmpty()) continue;
                List<ColumnDef> cols = td.generatableColumns();
                StringBuilder colList = new StringBuilder();
                StringBuilder placeholders = new StringBuilder();
                for (int i = 0; i < cols.size(); i++) {
                    if (i > 0) {
                        colList.append(", ");
                        placeholders.append(", ");
                    }
                    colList.append(cols.get(i).name());
                    placeholders.append('?');
                }
                String insertSql = "INSERT INTO " + td.id().name() + " (" + colList + ") VALUES (" + placeholders + ")";
                try (PreparedStatement ps = conn.prepareStatement(insertSql)) {
                    for (GeneratedRow row : rows) {
                        for (int i = 0; i < cols.size(); i++) {
                            Object val = row.get(cols.get(i).name());
                            if (val instanceof LocalDate ld) ps.setDate(i + 1, Date.valueOf(ld));
                            else if (val instanceof LocalDateTime ldt) ps.setTimestamp(i + 1, Timestamp.valueOf(ldt));
                            else ps.setObject(i + 1, val);
                        }
                        ps.addBatch();
                    }
                    ps.executeBatch();
                }
            }

            List<Map<String, Object>> results = new ArrayList<>();
            try (ResultSet rs = stmt.executeQuery("SELECT * FROM " + viewName)) {
                int colCount = rs.getMetaData().getColumnCount();
                while (rs.next()) {
                    Map<String, Object> row = new java.util.LinkedHashMap<>();
                    for (int i = 1; i <= colCount; i++) {
                        row.put(rs.getMetaData().getColumnLabel(i), rs.getObject(i));
                    }
                    results.add(row);
                }
            }
            return results;
        }
    }

    @Test
    void unwrapsParenthesizedJoinTreesFromLivePostgresAndMySqlViews() {
        String ddl = """
                CREATE TABLE erp_core.tenants (
                    tenant_id BIGINT PRIMARY KEY,
                    tenant_slug VARCHAR(64) NOT NULL
                );
                CREATE TABLE erp_billing.customers (
                    customer_id BIGINT PRIMARY KEY,
                    tenant_id BIGINT NOT NULL REFERENCES erp_core.tenants(tenant_id),
                    company_name VARCHAR(120) NOT NULL,
                    segment VARCHAR(20) NOT NULL
                );
                CREATE TABLE erp_billing.invoices (
                    invoice_id BIGINT PRIMARY KEY,
                    tenant_id BIGINT NOT NULL REFERENCES erp_core.tenants(tenant_id),
                    customer_id BIGINT NOT NULL REFERENCES erp_billing.customers(customer_id),
                    status VARCHAR(20) NOT NULL,
                    total_amount NUMERIC(15, 2) NOT NULL
                );
                """;
        SchemaModel schema = new DdlSchemaParser().parse(ddl, DialectType.POSTGRESQL);

        String pgCanonicalView = """
                CREATE VIEW erp_billing.v_active_vip_invoices AS
                SELECT t.tenant_slug, c.company_name, c.segment, i.status, i.total_amount
                FROM ((erp_billing.invoices i
                  JOIN erp_billing.customers c ON ((i.customer_id = c.customer_id)))
                  JOIN erp_core.tenants t ON ((i.tenant_id = t.tenant_id)))
                WHERE ((c.segment = 'VIP') AND (i.status = 'PAID') AND (i.total_amount >= 500));
                """;
        var analysis = analyzer.analyze(pgCanonicalView, schema);
        assertThat(analysis.warnings()).isEmpty();
        assertThat(analysis.referencedTables()).containsExactlyInAnyOrder(
                "erp_billing.invoices", "erp_billing.customers", "erp_core.tenants");
        assertThat(analysis.joins()).hasSize(2);

        ProjectConfig baseCfg = new ProjectConfig();
        baseCfg.setDialect(DialectType.POSTGRESQL);
        var plan = new ViewConstraintCompiler().compile(
                pgCanonicalView, schema, baseCfg, ViewSynthesisModels.ViewSynthesisOptions.defaults());
        assertThat(plan.matchedRows()).isPositive();

        String pgAntiJoinView = """
                CREATE VIEW erp_billing.v_customers_without_invoices AS
                SELECT c.customer_id, c.company_name
                FROM (erp_billing.customers c
                  LEFT JOIN erp_billing.invoices i ON ((c.customer_id = i.customer_id)))
                WHERE (i.invoice_id IS NULL);
                """;
        var antiAnalysis = analyzer.analyze(pgAntiJoinView, schema);
        assertThat(antiAnalysis.warnings()).isEmpty();
        assertThat(antiAnalysis.referencedTables()).containsExactlyInAnyOrder(
                "erp_billing.customers", "erp_billing.invoices");
    }
}
