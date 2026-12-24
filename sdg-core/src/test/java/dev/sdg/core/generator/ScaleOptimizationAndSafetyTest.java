package dev.sdg.core.generator;

import dev.sdg.core.config.BusinessInvariantConfig;
import dev.sdg.core.config.ColumnRuleConfig;
import dev.sdg.core.config.GeneratorType;
import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.ScopedForeignKeyConfig;
import dev.sdg.core.config.TableConfig;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.planner.DependencyPlanner;
import dev.sdg.core.planner.GenerationPlan;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.ForeignKeyDef;
import dev.sdg.core.schema.LogicalType;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.schema.TableId;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Verifies core scalability optimizations and edge-case correctness:
 * fast-path read-only SpEL compilation, O(1) ProjectConfig/SchemaModel indexing,
 * programmatic PK uniqueness guarding, driving-parent-aligned SCD2 chains, and
 * component-grouped topological planning.
 */
class ScaleOptimizationAndSafetyTest {

    @Test
    void fastSpelCompilerEvaluatesPredicatesArithmeticAndConjunctionsWithLruEviction() {
        SpelExpressionEvaluator eval = new SpelExpressionEvaluator(4);
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("status", "ACTIVE");
        row.put("gross", new BigDecimal("100.50"));
        row.put("discount", new BigDecimal("20.25"));
        row.put("count", 10);
        row.put("big_count", 100L);
        row.put("ratio", 2.5d);
        row.put("start_date", LocalDate.of(2026, 1, 10));
        row.put("end_ts", LocalDateTime.of(2026, 1, 20, 12, 0));
        row.put("nullable_note", null);

        Map<String, Object> parent = Map.of("tier", "ENTERPRISE", "limit", 500);
        ParentContext pCtx = ParentContext.ofDrivingParent(parent);

        assertThat(eval.evaluate("#row['status']", row, pCtx)).isEqualTo("ACTIVE");
        assertThat(eval.evaluate("#parent['tier']", row, pCtx)).isEqualTo("ENTERPRISE");
        assertThat(eval.evaluateBoolean("#row['status'] == 'ACTIVE' && #parent['tier'] != 'SOLO'", row, pCtx)).isTrue();
        assertThat(eval.evaluateBoolean("#row['status'] == 'CLOSED' || #row['nullable_note'] == null", row, pCtx)).isTrue();
        assertThat(eval.evaluateBoolean("#row['nullable_note'] != null", row, pCtx)).isFalse();
        assertThat(eval.evaluateBoolean("#row['gross'] >= #row['discount'] && #row['discount'] < 50", row, pCtx)).isTrue();
        assertThat(eval.evaluateBoolean("#row['start_date'] <= #row['end_ts'] && #row['end_ts'] > #row['start_date']", row, pCtx)).isTrue();
        assertThat(eval.evaluate("#row['gross'] - #row['discount']", row, pCtx)).isEqualTo(new BigDecimal("80.25"));
        assertThat(eval.evaluate("#row['count'] + 5", row, pCtx)).isEqualTo(15);
        assertThat(eval.evaluate("#row['big_count'] * 2", row, pCtx)).isEqualTo(200L);
        assertThat(eval.evaluate("#row['ratio'] + 1.5", row, pCtx)).isEqualTo(4.0d);
        assertThat(eval.evaluate("#row['status'] + '_OK'", row, pCtx)).isEqualTo("ACTIVE_OK");
        assertThat(eval.cacheSize()).isLessThanOrEqualTo(4);

        assertThatThrownBy(() -> eval.evaluate("T(java.lang.Runtime).getRuntime()", row, pCtx))
                .isInstanceOf(SecurityException.class);
    }

    @Test
    void projectConfigTableIndexHandlesQualifiedFallbackAndInPlaceKeySwaps() {
        ProjectConfig cfg = new ProjectConfig();
        TableConfig tcPublic = new TableConfig();
        tcPublic.setRows(10);
        TableConfig tcDs = new TableConfig();
        tcDs.setRows(20);
        TableConfig tcBare = new TableConfig();
        tcBare.setRows(30);

        Map<String, TableConfig> map = new LinkedHashMap<>();
        map.put("public.orders", tcPublic);
        map.put("erp::billing.invoices", tcDs);
        map.put("accounts", tcBare);
        cfg.setTables(map);

        assertThat(cfg.findTableConfig(TableId.of("public", "orders"))).containsSame(tcPublic);
        assertThat(cfg.findTableConfig(TableId.of("erp", "billing", "invoices"))).containsSame(tcDs);
        assertThat(cfg.findTableConfig(TableId.of("other", "accounts"))).containsSame(tcBare);
        assertThat(cfg.findTableConfig(TableId.of("public", "missing"))).isEmpty();

        // Same-size key swap mutation guard
        map.remove("accounts");
        TableConfig tcSwapped = new TableConfig();
        tcSwapped.setRows(99);
        map.put("public.ledgers", tcSwapped);
        assertThat(cfg.findTableConfig(TableId.of("other", "accounts"))).isEmpty();
        assertThat(cfg.findTableConfig(TableId.of("public", "ledgers"))).containsSame(tcSwapped);
    }

    @Test
    void uniqueConstraintGuardEnforcesProgrammaticCompositePrimaryKeysWithoutUniqueConstraints() {
        TableDef table = new TableDef(
                TableId.of("app", "invoices"),
                List.of(
                        ColumnDef.builder("org_id", LogicalType.BIGINT).nullable(false).build(),
                        ColumnDef.builder("inv_no", LogicalType.STRING).length(16).nullable(false).build()
                ),
                List.of("org_id", "inv_no"),
                List.of(), // intentionally empty uniqueConstraints
                List.of(),
                List.of()
        );

        UniqueConstraintGuard guard = new UniqueConstraintGuard(table);
        Map<String, Object> first = new LinkedHashMap<>(Map.of("org_id", 1L, "inv_no", "INV-01"));
        Map<String, Object> duplicate = new LinkedHashMap<>(Map.of("org_id", 1L, "inv_no", "INV-01"));

        assertThat(guard.allSatisfied(first)).isTrue();
        guard.record(first);
        assertThat(guard.allSatisfied(duplicate)).isFalse();
        guard.applyFallback(table, duplicate, 1);
        assertThat(guard.allSatisfied(duplicate)).isTrue();
    }

    @Test
    void scd2WithParentTablePreservesDrivingParentBoundariesAndScopedFkIsolation() throws Exception {
        TableId orgId = TableId.of("app", "orgs");
        TableId acctId = TableId.of("app", "bank_accounts");
        TableId settleId = TableId.of("app", "settlements");

        TableDef org = new TableDef(orgId, List.of(
                ColumnDef.builder("org_id", LogicalType.BIGINT).nullable(false).build()
        ), List.of("org_id"), List.of(), List.of(), List.of());

        TableDef acct = new TableDef(acctId, List.of(
                ColumnDef.builder("acct_id", LogicalType.BIGINT).nullable(false).build(),
                ColumnDef.builder("org_id", LogicalType.BIGINT).nullable(false).build(),
                ColumnDef.builder("eff_date", LogicalType.DATE).nullable(false).build(),
                ColumnDef.builder("exp_date", LogicalType.DATE).nullable(false).build(),
                ColumnDef.builder("is_current", LogicalType.CHAR).length(1).nullable(false).build()
        ), List.of("acct_id"), List.of(), List.of(
                new ForeignKeyDef("fk_acct_org", acctId, List.of("org_id"), orgId, List.of("org_id"), false)
        ), List.of());

        TableDef settle = new TableDef(settleId, List.of(
                ColumnDef.builder("settle_id", LogicalType.BIGINT).nullable(false).build(),
                ColumnDef.builder("org_id", LogicalType.BIGINT).nullable(false).build(),
                ColumnDef.builder("acct_id", LogicalType.BIGINT).nullable(false).build()
        ), List.of("settle_id"), List.of(), List.of(
                new ForeignKeyDef("fk_s_org", settleId, List.of("org_id"), orgId, List.of("org_id"), false),
                new ForeignKeyDef("fk_s_acct", settleId, List.of("acct_id"), acctId, List.of("acct_id"), false)
        ), List.of());

        ProjectConfig cfg = new ProjectConfig();
        cfg.setDialect(DialectType.POSTGRESQL);
        cfg.setSeed(77L);
        cfg.setReferenceDate("2026-06-15");

        TableConfig orgCfg = new TableConfig();
        orgCfg.setRows(12);
        ColumnRuleConfig seq = new ColumnRuleConfig();
        seq.setType(GeneratorType.SEQUENCE);
        seq.setStart(1L);
        orgCfg.setColumns(Map.of("org_id", seq));

        TableConfig acctCfg = new TableConfig();
        acctCfg.setParentTable("app.orgs");
        acctCfg.setMinPerParent(2);
        acctCfg.setMaxPerParent(3);
        acctCfg.setColumns(Map.of("acct_id", seq));
        TableConfig.Scd2Config scd2 = new TableConfig.Scd2Config();
        scd2.setEffectiveDateColumn("eff_date");
        scd2.setExpirationDateColumn("exp_date");
        scd2.setCurrentFlagColumn("is_current");
        scd2.setMinVersions(2);
        scd2.setMaxVersions(3);
        acctCfg.setScd2(scd2);

        TableConfig settleCfg = new TableConfig();
        settleCfg.setParentTable("app.orgs");
        settleCfg.setMinPerParent(2);
        settleCfg.setMaxPerParent(2);
        settleCfg.setColumns(Map.of("settle_id", seq));
        ScopedForeignKeyConfig sfk = new ScopedForeignKeyConfig();
        sfk.setName("same-org-acct");
        sfk.setFkColumns(List.of("acct_id"));
        sfk.setLocalColumn("org_id");
        sfk.setMatchColumn("org_id");
        settleCfg.setScopedForeignKeys(List.of(sfk));

        BusinessInvariantConfig inv = new BusinessInvariantConfig();
        inv.setName("scoped-isolation");
        inv.setType(BusinessInvariantConfig.InvariantType.SCOPED_FK);
        inv.setTable("app.settlements");
        inv.setFkColumns(List.of("acct_id"));
        inv.setLocalColumn("org_id");
        inv.setMatchColumn("org_id");
        cfg.setInvariants(List.of(inv));
        cfg.setTables(Map.of("app.orgs", orgCfg, "app.bank_accounts", acctCfg, "app.settlements", settleCfg));

        SchemaModel schema = new SchemaModel(DialectType.POSTGRESQL, List.of(org, acct, settle));
        RowSink.InMemory sink = new RowSink.InMemory();
        QualityReport report = new SyntheticDataGenerator().generate(schema, cfg, sink);

        assertThat(report.allAssertionsPassed()).isTrue();
        // Every org must have at least 2 bank accounts (SCD2 never crossed parent boundaries)
        long distinctOrgsWithAccts = sink.rowsFor(acctId).stream()
                .map(r -> r.values().get("org_id"))
                .distinct()
                .count();
        assertThat(distinctOrgsWithAccts).isEqualTo(12L);
    }

    @Test
    void dependencyPlannerGroupsIndependentComponentsContiguouslyAndBreaksDisjointCycles() {
        TableId a1 = TableId.of("s1", "a1");
        TableId b1 = TableId.of("s1", "b1");
        TableId a2 = TableId.of("s2", "a2");
        TableId b2 = TableId.of("s2", "b2");

        TableDef ta1 = new TableDef(a1, List.of(
                ColumnDef.builder("id", LogicalType.BIGINT).nullable(false).build(),
                ColumnDef.builder("b_id", LogicalType.BIGINT).nullable(true).build()
        ), List.of("id"), List.of(), List.of(
                new ForeignKeyDef("fk_a1_b1", a1, List.of("b_id"), b1, List.of("id"), false)
        ), List.of());
        TableDef tb1 = new TableDef(b1, List.of(
                ColumnDef.builder("id", LogicalType.BIGINT).nullable(false).build(),
                ColumnDef.builder("a_id", LogicalType.BIGINT).nullable(false).build()
        ), List.of("id"), List.of(), List.of(
                new ForeignKeyDef("fk_b1_a1", b1, List.of("a_id"), a1, List.of("id"), false)
        ), List.of());
        TableDef ta2 = new TableDef(a2, List.of(
                ColumnDef.builder("id", LogicalType.BIGINT).nullable(false).build(),
                ColumnDef.builder("b_id", LogicalType.BIGINT).nullable(true).build()
        ), List.of("id"), List.of(), List.of(
                new ForeignKeyDef("fk_a2_b2", a2, List.of("b_id"), b2, List.of("id"), false)
        ), List.of());
        TableDef tb2 = new TableDef(b2, List.of(
                ColumnDef.builder("id", LogicalType.BIGINT).nullable(false).build(),
                ColumnDef.builder("a_id", LogicalType.BIGINT).nullable(false).build()
        ), List.of("id"), List.of(), List.of(
                new ForeignKeyDef("fk_b2_a2", b2, List.of("a_id"), a2, List.of("id"), false)
        ), List.of());

        SchemaModel schema = new SchemaModel(DialectType.POSTGRESQL, List.of(ta1, tb1, ta2, tb2));
        GenerationPlan plan = new DependencyPlanner().plan(schema, new ProjectConfig());

        assertThat(plan.deferredCycleUpdates()).hasSize(2);
        List<TableId> order = plan.insertOrder().stream().map(tp -> tp.table().id()).toList();
        // Component s1 (a1, b1) completes contiguously before s2 (a2, b2)
        assertThat(order).containsExactly(a1, b1, a2, b2);
    }
}
