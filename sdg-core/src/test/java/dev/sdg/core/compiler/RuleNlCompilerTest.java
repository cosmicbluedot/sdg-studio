package dev.sdg.core.compiler;

import dev.sdg.core.config.BusinessInvariantConfig;
import dev.sdg.core.config.ChaosConfig;
import dev.sdg.core.config.GeneratorType;
import dev.sdg.core.config.HolidayCalendarConfig;
import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.parser.DdlSchemaParser;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.schema.TableId;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class RuleNlCompilerTest {

    private static final String DDL = """
            CREATE TABLE customers (
                id BIGINT PRIMARY KEY,
                tenant_id BIGINT NOT NULL,
                email VARCHAR(120),
                phone VARCHAR(30),
                tier VARCHAR(20) NOT NULL
            );
            CREATE TABLE orders (
                id BIGINT PRIMARY KEY,
                tenant_id BIGINT NOT NULL,
                customer_id BIGINT NOT NULL REFERENCES customers(id),
                status VARCHAR(20) NOT NULL,
                amount DECIMAL(10, 2) NOT NULL,
                order_date DATE NOT NULL,
                ship_date DATE NOT NULL,
                sku VARCHAR(32)
            );
            CREATE TABLE ledger_entries (
                id BIGINT PRIMARY KEY,
                account_id BIGINT NOT NULL,
                delta DECIMAL(10, 2) NOT NULL,
                balance_before DECIMAL(10, 2) NOT NULL,
                balance_after DECIMAL(10, 2) NOT NULL
            );
            CREATE TABLE bookings (
                id BIGINT PRIMARY KEY,
                room_id BIGINT NOT NULL,
                start_date DATE NOT NULL,
                end_date DATE NOT NULL
            );
            """;

    private final SchemaModel schema = new DdlSchemaParser().parse(DDL, DialectType.POSTGRESQL);
    private final RuleNlCompiler compiler = new RuleNlCompiler();

    @Test
    void compilesColumnRulesInvariantsAssertionsAndProjectSettingsDeterministically() {
        // 1. Numeric range + distribution
        var numRes = compiler.compile(schema, null, "Set orders amount between 10 and 500 with log_normal distribution", null);
        assertThat(numRes.matched()).isTrue();
        assertThat(numRes.ruleKind()).isEqualTo("ColumnRuleConfig");
        assertThat(numRes.targetTable()).isEqualTo("public.orders");
        assertThat(numRes.targetColumns()).containsExactly("amount");
        var amtRule = numRes.candidateConfig().findTableConfig(TableId.of("public", "orders")).orElseThrow().getColumns().get("amount");
        assertThat(amtRule.getType()).isEqualTo(GeneratorType.RANGE);
        assertThat(amtRule.getDistribution()).isEqualTo("LOG_NORMAL");
        assertThat(numRes.issues()).isEmpty();

        // 2. Weighted code set
        var codeRes = compiler.compile(schema, null, "status PAID (70%), PENDING (20%), CANCELLED (10%)", "orders");
        assertThat(codeRes.matched()).isTrue();
        var statusRule = codeRes.candidateConfig().findTableConfig(TableId.of("public", "orders")).orElseThrow().getColumns().get("status");
        assertThat(statusRule.getType()).isEqualTo(GeneratorType.CODE_SET);
        assertThat(statusRule.getValues()).hasSize(3);

        // 3. Relative date
        var relRes = compiler.compile(schema, null, "ship_date 1 to 7 days after order_date", "orders");
        assertThat(relRes.matched()).isTrue();
        var shipRule = relRes.candidateConfig().findTableConfig(TableId.of("public", "orders")).orElseThrow().getColumns().get("ship_date");
        assertThat(shipRule.getType()).isEqualTo(GeneratorType.RELATIVE_DATE);
        assertThat(shipRule.getAfterColumn()).isEqualTo("order_date");

        // 4. Pattern & null rate
        var patRes = compiler.compile(schema, null, "sku pattern 'SKU-####-??' with 10% null", "orders");
        assertThat(patRes.matched()).isTrue();
        var skuRule = patRes.candidateConfig().findTableConfig(TableId.of("public", "orders")).orElseThrow().getColumns().get("sku");
        assertThat(skuRule.getType()).isEqualTo(GeneratorType.PATTERN);
        assertThat(skuRule.getNullRate()).isEqualTo(0.1);

        // 5. Row predicate invariant
        var invRes = compiler.compile(schema, null, "Invariant: on orders ship_date >= order_date", null);
        assertThat(invRes.matched()).isTrue();
        assertThat(invRes.ruleKind()).isEqualTo("BusinessInvariantConfig");
        assertThat(invRes.candidateConfig().getInvariants().getFirst().getType())
                .isEqualTo(BusinessInvariantConfig.InvariantType.ROW_PREDICATE);
        assertThat(invRes.candidateConfig().getInvariants().getFirst().getExpression())
                .isEqualTo("#row['ship_date'] >= #row['order_date']");
        assertThat(invRes.issues()).isEmpty();

        // 6. Assertion
        var assertRes = compiler.compile(schema, null, "Assert at least 25 rows in orders", null);
        assertThat(assertRes.matched()).isTrue();
        assertThat(assertRes.ruleKind()).isEqualTo("AssertionConfig");
        assertThat(assertRes.candidateConfig().getAssertions().getFirst().getMinRows()).isEqualTo(25L);

        // 7. HolidayCalendarConfig & ChaosConfig & SubsetConfig
        var holRes = compiler.compile(schema, null, "Use NYSE holiday calendar excluding 2026-12-24", null);
        assertThat(holRes.matched()).isTrue();
        assertThat(holRes.candidateConfig().getHolidayCalendar().getPresets())
                .containsExactly(HolidayCalendarConfig.HolidayPreset.NYSE);

        var chaosRes = compiler.compile(schema, null, "Enable 5% chaos injection on orders with BAD_DATE_FORMAT", null);
        assertThat(chaosRes.matched()).isTrue();
        assertThat(chaosRes.candidateConfig().getChaos().getModes())
                .containsExactly(ChaosConfig.ChaosMode.BAD_DATE_FORMAT);

        var subRes = compiler.compile(schema, null, "Configure 15% subset anchored on customers", null);
        assertThat(subRes.matched()).isTrue();
        assertThat(subRes.candidateConfig().getMasking().getSubset().getAnchorTable()).isEqualTo("public.customers");
        assertThat(subRes.candidateConfig().getMasking().getSubset().getPercent()).isEqualTo(15.0);
    }

    @Test
    void compilesRelationalInvariantsSplitsAccumulatorsRangesAndStateMachines() {
        // Ledger accumulator
        var accRes = compiler.compile(schema, null,
                "Running balance ledger on ledger_entries with delta, balance_before, balance_after never go negative", null);
        assertThat(accRes.matched()).isTrue();
        assertThat(accRes.ruleKind()).isEqualTo("LedgerAccumulatorConfig");
        assertThat(accRes.issues()).isEmpty();

        // Non-overlapping range
        var nrRes = compiler.compile(schema, null,
                "Ensure non-overlapping start_date and end_date per room_id on bookings", null);
        assertThat(nrRes.matched()).isTrue();
        assertThat(nrRes.ruleKind()).isEqualTo("NonOverlappingRangeConfig");
        assertThat(nrRes.issues()).isEmpty();

        // Scoped FK
        var sfkRes = compiler.compile(schema, null,
                "Enforce same tenant_id scoped FK on orders", null);
        assertThat(sfkRes.matched()).isTrue();
        assertThat(sfkRes.ruleKind()).isEqualTo("ScopedForeignKeyConfig");
        assertThat(sfkRes.issues()).isEmpty();

        // Sibling split
        var splitRes = compiler.compile(schema, null,
                "Sibling split amount across siblings to 100.00 on orders", null);
        assertThat(splitRes.matched()).isTrue();
        assertThat(splitRes.ruleKind()).isEqualTo("SiblingSplitConfig");
        assertThat(splitRes.issues()).isEmpty();

        // State machine
        var smRes = compiler.compile(schema, null,
                "State machine for status: PENDING -> PAID -> SHIPPED on orders", null);
        assertThat(smRes.matched()).isTrue();
        assertThat(smRes.ruleKind()).isEqualTo("StateMachineConfig");
        assertThat(smRes.issues()).isEmpty();

        // Exclusive group & logical unique
        var xorRes = compiler.compile(schema, null,
                "email and phone are mutually exclusive on customers", null);
        assertThat(xorRes.matched()).isTrue();
        assertThat(xorRes.issues()).isEmpty();

        var lukRes = compiler.compile(schema, null,
                "tenant_id and email must be unique on customers", null);
        assertThat(lukRes.matched()).isTrue();
        assertThat(lukRes.issues()).isEmpty();

        // Blank or unmatched prompt returns matched=false cleanly
        ProjectConfig base = new ProjectConfig();
        var blankRes = compiler.compile(schema, base, "   ", null);
        assertThat(blankRes.matched()).isFalse();
        assertThat(blankRes.confidence()).isZero();
        var unknownRes = compiler.compile(schema, base, "totally unrelated prompt with no schema tokens", null);
        assertThat(unknownRes.matched()).isFalse();
        assertThat(unknownRes.warnings()).isNotEmpty();
    }

    @Test
    void compilesAdditionalAstAndRelationalBranches() {
        // Date range + businessDaysOnly
        var drRes = compiler.compile(schema, null,
                "order_date between 2025-01-01 and 2025-12-31 business day only", "orders");
        assertThat(drRes.matched()).isTrue();
        var ordRule = drRes.candidateConfig().findTableConfig(TableId.of("public", "orders")).orElseThrow().getColumns().get("order_date");
        assertThat(ordRule.getType()).isEqualTo(GeneratorType.RANGE);
        assertThat(ordRule.getBusinessDaysOnly()).isTrue();

        // Regex + unique
        var rxRes = compiler.compile(schema, null,
                "sku regex '[A-Z]{3}-\\d{4}' unique", "orders");
        assertThat(rxRes.matched()).isTrue();
        var skuRx = rxRes.candidateConfig().findTableConfig(TableId.of("public", "orders")).orElseThrow().getColumns().get("sku");
        assertThat(skuRx.getType()).isEqualTo(GeneratorType.REGEX);
        assertThat(skuRx.getUnique()).isTrue();

        // Null rate without explicit generator falls back to AUTO
        var nullRes = compiler.compile(schema, null, "email 15% null", "customers");
        assertThat(nullRes.matched()).isTrue();
        assertThat(nullRes.candidateConfig().findTableConfig(TableId.of("public", "customers")).orElseThrow()
                .getColumns().get("email").getNullRate()).isEqualTo(0.15);

        // Numeric distribution without explicit min/max
        var distRes = compiler.compile(schema, null, "amount with poisson distribution", "orders");
        assertThat(distRes.matched()).isTrue();

        // Assertions: maxRows, minDistinct, maxNullRate
        var assertMaxRes = compiler.compile(schema, null,
                "Assert at most 500 rows with at least 10 distinct and null rate <= 5% in orders.sku", "orders");
        assertThat(assertMaxRes.matched()).isTrue();
        var a = assertMaxRes.candidateConfig().getAssertions().getFirst();
        assertThat(a.getMaxRows()).isEqualTo(500L);
        assertThat(a.getMinDistinct()).isEqualTo(10L);
        assertThat(a.getMaxNullRate()).isEqualTo(0.05);

        // Holiday customDates & default preset
        var holCustom = compiler.compile(schema, null, "Apply holiday calendar with 2026-07-04", null);
        assertThat(holCustom.matched()).isTrue();
        assertThat(holCustom.candidateConfig().getHolidayCalendar().getCustomDates()).containsExactly("2026-07-04");
        var holDef = compiler.compile(schema, null, "Enable business holiday calendar", null);
        assertThat(holDef.matched()).isTrue();
        assertThat(holDef.candidateConfig().getHolidayCalendar().getPresets())
                .containsExactly(HolidayCalendarConfig.HolidayPreset.US_FEDERAL);

        // Subset by row count without children
        var subRow = compiler.compile(schema, null, "Subset anchor table customers 40 rows without children", null);
        assertThat(subRow.matched()).isTrue();
        assertThat(subRow.candidateConfig().getMasking().getSubset().isIncludeDownward()).isFalse();
        assertThat(subRow.candidateConfig().getMasking().getSubset().getRowCount()).isEqualTo(40);

        // Chaos disable + default rate
        var chaosOff = compiler.compile(schema, null, "Disable chaos fault injection", null);
        assertThat(chaosOff.matched()).isTrue();
        assertThat(chaosOff.candidateConfig().getChaos().isEnabled()).isFalse();

        // Parent-child cardinality invariants (between and at least)
        var cardBetween = compiler.compile(schema, null,
                "1 to 5 orders per customer", "orders");
        assertThat(cardBetween.matched()).isTrue();
        assertThat(cardBetween.candidateConfig().getInvariants().getFirst().getType())
                .isEqualTo(BusinessInvariantConfig.InvariantType.PARENT_CHILD_CARDINALITY);

        var cardMin = compiler.compile(schema, null,
                "customers must have at least 2 orders", "customers");
        assertThat(cardMin.matched()).isTrue();
        assertThat(cardMin.candidateConfig().getInvariants().getFirst().getMinCount()).isEqualTo(2);

        // SiblingSplit modes: FX_BALANCED_PAIRS, BALANCED_PAIRS, and #parent expression
        var fxSplit = compiler.compile(schema, null, "fx balanced sibling split amount on orders", "orders");
        assertThat(fxSplit.matched()).isTrue();
        var pairSplit = compiler.compile(schema, null, "double-entry balanced pair on orders amount status", "orders");
        assertThat(pairSplit.matched()).isTrue();
        var parentExprSplit = compiler.compile(schema, null, "sibling split amount sum to #parent['total'] on orders", "orders");
        assertThat(parentExprSplit.matched()).isTrue();

        // Lifecycle chain
        var lcRes = compiler.compile(schema, null,
                "Lifecycle on orders order_date with CREATED PAID SHIPPED", "orders");
        assertThat(lcRes.matched()).isTrue();
        assertThat(lcRes.ruleKind()).isEqualTo("LifecycleChainConfig");
        var lcDefault = compiler.compile(schema, null, "Lifecycle on orders", "orders");
        assertThat(lcDefault.matched()).isTrue();

        // Convenience overloads, single-table fallback, unique-column inference, holiday presets, and predicates
        assertThat(compiler.compile(schema, "Use TARGET2 and UK_BANK holiday calendar").matched()).isTrue();
        assertThat(compiler.compile(schema, new ProjectConfig(), "Enable US_FEDERAL holiday calendar").matched()).isTrue();
        assertThat(compiler.compile(schema, "status = 'PAID' must always hold").matched()).isTrue();
        assertThat(compiler.compile(schema, "ensure amount >= 25 on orders").matched()).isTrue();
        assertThat(compiler.compile(schema, "at most one of email or phone may be set on customers (mutually exclusive)").matched()).isTrue();
        assertThat(compiler.compile(schema, "room_id balance_after").matched()).isFalse();

        SchemaModel singleTable = new DdlSchemaParser().parse(
                "CREATE TABLE metrics (id INT PRIMARY KEY, score DECIMAL(6,2), observed_at DATE);",
                DialectType.POSTGRESQL
        );
        assertThat(compiler.compile(singleTable, "score between 0 and 100").matched()).isTrue();
        assertThat(compiler.compile(singleTable, "observed_at 0 to 2 days after observed_at").matched()).isTrue();

        // Exercise remaining negative/guard branches cleanly
        assertThat(compiler.compile(schema, null, "sibling split", null).matched()).isFalse();
        assertThat(compiler.compile(schema, null, "sibling split amount", "bookings").matched()).isTrue();
        assertThat(compiler.compile(schema, null, "running balance ledger", "customers").matched()).isFalse();
        assertThat(compiler.compile(schema, null, "no overlapping range", "customers").matched()).isFalse();
        assertThat(compiler.compile(schema, null, "same tenant scoped fk", "customers").matched()).isFalse();
        assertThat(compiler.compile(schema, null, "state machine transition", "orders").matched()).isFalse();
        assertThat(compiler.compile(schema, null, "state machine PENDING -> PENDING", "orders").matched()).isFalse();
        assertThat(compiler.compile(schema, null, "lifecycle", "customers").matched()).isTrue();
        assertThat(compiler.compile(schema, null, "invariant check bogus > 5", "orders").matched()).isFalse();
        assertThat(compiler.compile(schema, null, "subset anchor table missing", null).matched()).isFalse();
        assertThat(compiler.compile(schema, null, "assert", "orders").matched()).isFalse();

        // Exercise underscored column space matching, fallbacks, and multi-assertion without col
        assertThat(compiler.compile(schema, null, "Set order date between 2026-01-01 and 2026-06-30", "public.orders").matched()).isTrue();
        assertThat(compiler.compile(schema, null, "amount between -10.5 and 50.5 with negative binomial distribution", "orders").matched()).isTrue();
        assertThat(compiler.compile(schema, null, "assert at least 5 rows and at most 50 rows", "nonexistent").matched()).isFalse();
        assertThat(compiler.compile(schema, null, "running balance ledger on bookings", "bookings").matched()).isFalse();
        assertThat(compiler.compile(schema, null, "no overlapping double-book on bookings", "bookings").matched()).isTrue();
        assertThat(compiler.compile(schema, null, "same tenant scoped fk on orders", "orders").matched()).isTrue();
        assertThat(compiler.compile(schema, null, "balanced pair on bookings", "bookings").matched()).isTrue();

        // BaseConfig with existing bare table key, MaskingConfig, ledger without balance_before, and validation errors
        ProjectConfig populatedBase = new ProjectConfig();
        populatedBase.setDialect(DialectType.POSTGRESQL);
        populatedBase.setMasking(new dev.sdg.core.config.MaskingConfig());
        populatedBase.getTables().put("orders", new dev.sdg.core.config.TableConfig());
        assertThat(compiler.compile(schema, populatedBase, "Configure 10% subset anchored on customers", null).matched()).isTrue();
        assertThat(compiler.compile(schema, populatedBase, "amount between 5 and 20", "orders").targetTable()).isEqualTo("orders");
        assertThat(compiler.compile(schema, populatedBase, "running balance ledger delta balance_after", "ledger_entries").targetColumns())
                .containsExactly("delta", "balance_before", "balance_after");

        SchemaModel simpleLedger = new DdlSchemaParser().parse(
                "CREATE TABLE simple_ledger (id BIGINT PRIMARY KEY, delta DECIMAL(10,2), balance DECIMAL(10,2));",
                DialectType.POSTGRESQL
        );
        assertThat(compiler.compile(simpleLedger, "running balance ledger").targetColumns())
                .containsExactly("delta", "balance");
    }
}
