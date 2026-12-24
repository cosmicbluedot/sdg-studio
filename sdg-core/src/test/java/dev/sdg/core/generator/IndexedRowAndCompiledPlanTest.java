package dev.sdg.core.generator;

import dev.sdg.core.config.ColumnRuleConfig;
import dev.sdg.core.config.GeneratorType;
import dev.sdg.core.config.TableConfig;
import dev.sdg.core.schema.*;
import net.datafaker.Faker;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class IndexedRowAndCompiledPlanTest {

    @Test
    void indexedRowDistinguishesUnsetFromExplicitNullAndIsolatesFrozenSnapshots() {
        TableDef table = new TableDef(
                TableId.of("app", "orders"),
                List.of(
                        ColumnDef.builder("id", LogicalType.INTEGER).nullable(false).build(),
                        ColumnDef.builder("opt_fk", LogicalType.INTEGER).nullable(true).build(),
                        ColumnDef.builder("label", LogicalType.STRING).nullable(true).build()
                ),
                List.of("id"), List.of(), List.of(), List.of());

        TableColumnLayout layout = TableColumnLayout.forTable(table);
        IndexedRow row = new IndexedRow(layout);

        // Initially UNSET
        assertThat(row.isEmpty()).isTrue();
        assertThat(row.containsKey("opt_fk")).isFalse();
        assertThat(row.containsKeyIgnoreCase("OPT_FK")).isFalse();
        assertThat(row.get("opt_fk")).isNull();

        // Explicit null sets the slot (containsKey == true, value == null)
        row.put("id", 10);
        row.put("opt_fk", null);
        row.put("extra_col", "overflow-val");
        assertThat(row.size()).isEqualTo(3);
        assertThat(row.containsKey("opt_fk")).isTrue();
        assertThat(row.containsKeyIgnoreCase("OPT_FK")).isTrue();
        assertThat(row.get("opt_fk")).isNull();
        assertThat(row.getIgnoreCase("ID")).isEqualTo(10);
        assertThat(row.getIgnoreCase("EXTRA_COL")).isEqualTo("overflow-val");
        assertThat(row.containsKeyIgnoreCase("EXTRA_COL")).isTrue();

        // Freeze snapshot and mutate scratch row -> frozen snapshot MUST NOT change!
        FrozenIndexedRow frozen = row.freeze();
        row.clear();
        row.put("id", 99);
        row.put("opt_fk", 42);
        row.put("label", "mutated");

        assertThat(frozen.size()).isEqualTo(3);
        assertThat(frozen.get("id")).isEqualTo(10);
        assertThat(frozen.containsKey("opt_fk")).isTrue();
        assertThat(frozen.get("opt_fk")).isNull();
        assertThat(frozen.containsKey("label")).isFalse();
        assertThat(frozen.getIgnoreCase("EXTRA_COL")).isEqualTo("overflow-val");
        assertThat(frozen.containsKeyIgnoreCase("OPT_FK")).isTrue();
        assertThat(frozen.entrySet()).hasSize(3);

        // GeneratedRow zero-copy with FrozenIndexedRow and defensive copy with HashMap
        GeneratedRow genFrozen = new GeneratedRow(table.id(), 0, frozen, null);
        assertThat(genFrozen.values()).isSameAs(frozen);
        assertThat(genFrozen.get("ID")).isEqualTo(10);

        Map<String, Object> mutable = new LinkedHashMap<>();
        mutable.put("id", 7);
        GeneratedRow genMutable = new GeneratedRow(table.id(), 1, mutable, null);
        mutable.put("id", 8);
        assertThat(genMutable.get("id")).isEqualTo(7);

        // FrozenIndexedRow is strictly unmodifiable
        assertThatThrownBy(() -> frozen.put("id", 123)).isInstanceOf(UnsupportedOperationException.class);
        assertThat(row.remove("id")).isEqualTo(99);
        assertThat(row.containsKey("id")).isFalse();
    }

    @Test
    void ordinalSpelEvaluatorsAreStrictlyTableScopedWithZeroCrossTableLeakage() {
        TableDef tableA = new TableDef(
                TableId.of("s", "t_a"),
                List.of(
                        ColumnDef.builder("a", LogicalType.INTEGER).build(),
                        ColumnDef.builder("b", LogicalType.INTEGER).build()
                ),
                List.of(), List.of(), List.of(), List.of());
        TableDef tableB = new TableDef(
                TableId.of("s", "t_b"),
                List.of(
                        ColumnDef.builder("b", LogicalType.INTEGER).build(),
                        ColumnDef.builder("a", LogicalType.INTEGER).build()
                ),
                List.of(), List.of(), List.of(), List.of());

        String expr = "#row['a'] > #row['b']";
        FastSpelCompiler.FastEvaluator evalA = FastSpelCompiler.tryCompileForLayout(expr, TableColumnLayout.forTable(tableA));
        FastSpelCompiler.FastEvaluator evalB = FastSpelCompiler.tryCompileForLayout(expr, TableColumnLayout.forTable(tableB));

        IndexedRow rowA = new IndexedRow(TableColumnLayout.forTable(tableA));
        rowA.put("a", 10);
        rowA.put("b", 5);

        IndexedRow rowB = new IndexedRow(TableColumnLayout.forTable(tableB));
        rowB.put("a", 3);
        rowB.put("b", 9);

        assertThat(evalA.eval(rowA, ParentContext.EMPTY)).isEqualTo(Boolean.TRUE);
        assertThat(evalB.eval(rowB, ParentContext.EMPTY)).isEqualTo(Boolean.FALSE);
        assertThat(evalA.eval(rowA.freeze(), ParentContext.EMPTY)).isEqualTo(Boolean.TRUE);
        assertThat(evalB.eval(rowB.freeze(), ParentContext.EMPTY)).isEqualTo(Boolean.FALSE);
    }

    @Test
    void scenarioScheduleMapsLargeRowRangesInConstantMemory() {
        TableConfig.ScenarioConfig s1 = new TableConfig.ScenarioConfig();
        s1.setName("vip");
        s1.setCount(3);
        TableConfig.ScenarioConfig s2 = new TableConfig.ScenarioConfig();
        s2.setName("fraud");
        s2.setCount(2);

        TableGenerationPlanner.ScenarioSchedule sched =
                TableGenerationPlanner.buildScenarioSchedule(List.of(s1, s2), 1_000_000_000L);
        assertThat(sched.forRow(0)).isSameAs(s1);
        assertThat(sched.forRow(2)).isSameAs(s1);
        assertThat(sched.forRow(3)).isSameAs(s2);
        assertThat(sched.forRow(4)).isSameAs(s2);
        assertThat(sched.forRow(5)).isNull();
        assertThat(sched.forRow(999_999_999L)).isNull();
        assertThat(TableGenerationPlanner.ScenarioSchedule.EMPTY.forRow(0)).isNull();
    }

    @Test
    void compiledColumnPlanMatchesColumnValueGeneratorBitForBit() {
        TableDef table = new TableDef(
                TableId.of("sales", "orders"),
                List.of(
                        ColumnDef.builder("id", LogicalType.INTEGER).identity(true).nullable(false).build(),
                        ColumnDef.builder("status", LogicalType.STRING).length(16).nullable(false).build(),
                        ColumnDef.builder("code", LogicalType.STRING).length(12).nullable(false).build(),
                        ColumnDef.builder("amount", LogicalType.DECIMAL).precision(10).scale(2).nullable(false).build(),
                        ColumnDef.builder("score", LogicalType.DOUBLE).nullable(false).build(),
                        ColumnDef.builder("const_tag", LogicalType.STRING).length(10).nullable(false).build(),
                        ColumnDef.builder("rand_str", LogicalType.STRING).length(12).nullable(false).build(),
                        ColumnDef.builder("zip_code", LogicalType.STRING).length(10).nullable(false).build(),
                        ColumnDef.builder("total", LogicalType.DECIMAL).precision(12).scale(2).nullable(false).build()
                ),
                List.of("id"), List.of(), List.of(),
                List.of(new CheckConstraintDef("ck_score", "score BETWEEN 1 AND 10", "score", null, BigDecimal.ONE, BigDecimal.TEN)));

        TableColumnLayout layout = TableColumnLayout.forTable(table);
        ColumnValueGenerator gen = new ColumnValueGenerator();
        LocalDateTime refTime = LocalDateTime.of(2026, 6, 15, 12, 0, 0);

        ColumnRuleConfig seqRule = new ColumnRuleConfig();
        seqRule.setType(GeneratorType.SEQUENCE);
        seqRule.setStart(100L);
        seqRule.setStep(5L);

        ColumnRuleConfig codeSetRule = new ColumnRuleConfig();
        codeSetRule.setType(GeneratorType.CODE_SET);
        codeSetRule.setValues(List.of(
                new ColumnRuleConfig.WeightedValue("OPEN", 60),
                new ColumnRuleConfig.WeightedValue("CLOSED", 30),
                new ColumnRuleConfig.WeightedValue("HOLD", 10)));

        ColumnRuleConfig patRule = new ColumnRuleConfig();
        patRule.setType(GeneratorType.PATTERN);
        patRule.setMask("ORD-###-??");

        ColumnRuleConfig rangeRule = new ColumnRuleConfig();
        rangeRule.setType(GeneratorType.RANGE);
        rangeRule.setMin(BigDecimal.TEN);
        rangeRule.setMax(BigDecimal.valueOf(500));
        rangeRule.setDistribution("LOGNORMAL");

        ColumnRuleConfig constRule = new ColumnRuleConfig();
        constRule.setType(GeneratorType.CONSTANT);
        constRule.setConstantValue("LIVE");

        ColumnRuleConfig strRule = new ColumnRuleConfig();
        strRule.setType(GeneratorType.STRING);
        strRule.setMinLength(5);
        strRule.setMaxLength(10);
        strRule.setCharset("UPPER");

        ColumnRuleConfig compRule = new ColumnRuleConfig();
        compRule.setType(GeneratorType.COMPUTED);
        compRule.setExpression("#row['amount'] * 2");

        ColumnRuleConfig[] rules = {seqRule, codeSetRule, patRule, rangeRule, null, constRule, strRule, null, compRule};
        CompiledColumnPlan[] plans = new CompiledColumnPlan[table.columns().size()];
        for (int i = 0; i < plans.length; i++) {
            plans[i] = ColumnPlanCompiler.compile(table, layout, table.columns().get(i), rules[i], 0.0, refTime, gen);
        }

        IndexedRow compiledRow = new IndexedRow(layout);
        Map<String, Object> refRow = new LinkedHashMap<>();
        Faker fakerA = new Faker(Locale.US, new Random(77L));
        Faker fakerB = new Faker(Locale.US, new Random(77L));

        for (int r = 0; r < 50; r++) {
            compiledRow.clear();
            refRow.clear();
            SplittableRandom rngA = new SplittableRandom(1000L + r);
            SplittableRandom rngB = new SplittableRandom(1000L + r);
            for (int c = 0; c < plans.length; c++) {
                ColumnDef col = table.columns().get(c);
                plans[c].populateDirect(table, compiledRow, r, rngA, () -> fakerA, 0.0, refTime, ParentContext.EMPTY, false, gen);
                Object expected = gen.generate(table, col, rules[c], r, rngB, fakerB, refRow, 0.0, refTime, ParentContext.EMPTY, false).value();
                refRow.put(col.name(), expected);
                assertThat(compiledRow.getByIndex(c))
                        .as("Row %d col %s", r, col.name())
                        .isEqualTo(expected);
            }
        }
    }

    @Test
    void tableIdCachesCanonicalNamesAndHashes() {
        TableId a = TableId.of("ds1", "Core", "Member");
        TableId b = TableId.of("DS1", "core", "MEMBER");
        assertThat(a).isEqualTo(b);
        assertThat(a.hashCode()).isEqualTo(b.hashCode());
        assertThat(a.sqlName()).isEqualTo("Core.Member");
        assertThat(a.qualifiedName()).isEqualTo("ds1::Core.Member");
        assertThat(a.canonicalKey()).isEqualTo("DS1::CORE.MEMBER");
        assertThat(a.compareTo(b)).isZero();

        tools.jackson.databind.ObjectMapper mapper = new tools.jackson.databind.ObjectMapper();
        String json = mapper.writeValueAsString(a);
        assertThat(json).contains("\"dataSource\":\"ds1\"").contains("\"schema\":\"Core\"").contains("\"name\":\"Member\"");
        assertThat(json).doesNotContain("canonicalKey").doesNotContain("qualifiedName");
        TableId restored = mapper.readValue(json, TableId.class);
        assertThat(restored).isEqualTo(a);
        assertThat(restored.dataSource()).isEqualTo("ds1");
        assertThat(restored.schema()).isEqualTo("Core");
        assertThat(restored.name()).isEqualTo("Member");
    }
}
