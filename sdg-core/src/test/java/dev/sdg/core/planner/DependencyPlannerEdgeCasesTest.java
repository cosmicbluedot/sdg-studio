package dev.sdg.core.planner;

import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.SubsetConfig;
import dev.sdg.core.config.TableConfig;
import dev.sdg.core.config.TableMode;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.ForeignKeyDef;
import dev.sdg.core.schema.LogicalType;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.schema.TableId;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DependencyPlannerEdgeCasesTest {

    private static final TableId ROOT_A_ID = TableId.of("app", "root_a");
    private static final TableId ROOT_B_ID = TableId.of("app", "root_b");
    private static final TableId POLY_ROOT_ID = TableId.of("app", "poly_root");
    private static final TableId MID_ID = TableId.of("app", "mid");
    private static final TableId LEAF_ID = TableId.of("app", "leaf");
    private static final TableId MISSING_EXT_ID = TableId.of("app", "external_missing");

    private static SchemaModel buildHierarchySchema() {
        TableDef rootA = new TableDef(ROOT_A_ID, List.of(ColumnDef.builder("id", LogicalType.BIGINT).nullable(false).build()),
                List.of("id"), List.of(), List.of(), List.of());
        TableDef rootB = new TableDef(ROOT_B_ID, List.of(ColumnDef.builder("id", LogicalType.BIGINT).nullable(false).build()),
                List.of("id"), List.of(), List.of(), List.of());
        TableDef polyRoot = new TableDef(POLY_ROOT_ID, List.of(ColumnDef.builder("id", LogicalType.BIGINT).nullable(false).build()),
                List.of("id"), List.of(), List.of(), List.of());
        TableDef mid = new TableDef(
                MID_ID,
                List.of(
                        ColumnDef.builder("id", LogicalType.BIGINT).nullable(false).build(),
                        ColumnDef.builder("a_id", LogicalType.BIGINT).nullable(false).build(),
                        ColumnDef.builder("b_id", LogicalType.BIGINT).nullable(false).build(),
                        ColumnDef.builder("parent_mid_id", LogicalType.BIGINT).nullable(true).build(),
                        ColumnDef.builder("ext_id", LogicalType.BIGINT).nullable(true).build()
                ),
                List.of("id"),
                List.of(),
                List.of(
                        new ForeignKeyDef("fk_mid_a1", MID_ID, List.of("a_id"), ROOT_A_ID, List.of("id"), false),
                        new ForeignKeyDef("fk_mid_a2", MID_ID, List.of("a_id"), ROOT_A_ID, List.of("id"), false),
                        new ForeignKeyDef("fk_mid_b", MID_ID, List.of("b_id"), ROOT_B_ID, List.of("id"), false),
                        new ForeignKeyDef("fk_mid_self", MID_ID, List.of("parent_mid_id"), MID_ID, List.of("id"), false),
                        new ForeignKeyDef("fk_mid_ext", MID_ID, List.of("ext_id"), MISSING_EXT_ID, List.of("id"), false)
                ),
                List.of()
        );
        TableDef leaf = new TableDef(
                LEAF_ID,
                List.of(
                        ColumnDef.builder("id", LogicalType.BIGINT).nullable(false).build(),
                        ColumnDef.builder("mid_id", LogicalType.BIGINT).nullable(false).build(),
                        ColumnDef.builder("poly_type", LogicalType.STRING).nullable(false).build(),
                        ColumnDef.builder("poly_id", LogicalType.BIGINT).nullable(false).build()
                ),
                List.of("id"),
                List.of(),
                List.of(new ForeignKeyDef("fk_leaf_mid", LEAF_ID, List.of("mid_id"), MID_ID, List.of("id"), false)),
                List.of()
        );
        return new SchemaModel(DialectType.POSTGRESQL, List.of(rootA, rootB, polyRoot, mid, leaf));
    }

    // ---------------------------------------------------------------------
    // DependencyPlanner & GenerationPlan
    // ---------------------------------------------------------------------

    @Test
    void plansExecutionWavesWithPolymorphicSubsetTableModesAndMissingLogicalFkTargets() {
        SchemaModel schema = buildHierarchySchema();

        ProjectConfig cfg = new ProjectConfig();
        cfg.setDialect(DialectType.POSTGRESQL);
        cfg.setDefaultRows(50);
        cfg.setSubsetTables(List.of("app.mid", "app.mid"));
        cfg.setIncludeChildTables(true);

        TableConfig leafTc = new TableConfig();
        leafTc.setMode(TableMode.EXISTING_DB);
        TableConfig.PolymorphicForeignKeyConfig pfk = new TableConfig.PolymorphicForeignKeyConfig();
        pfk.setDiscriminatorColumn("poly_type");
        pfk.setTargetColumn("poly_id");
        pfk.setTargets(Map.of(
                "A", new TableConfig.PolymorphicTarget("app.root_a", "id"),
                "P", new TableConfig.PolymorphicTarget("app.poly_root", "id")
        ));
        leafTc.setPolymorphicForeignKeys(List.of(pfk));
        cfg.getTables().put("app.leaf", leafTc);

        TableConfig rootBTc = new TableConfig();
        rootBTc.setMode(TableMode.SEED_FILE);
        cfg.getTables().put("app.root_b", rootBTc);

        assertThat(DependencyPlanner.enrichWithLogicalForeignKeys(schema, null)).isSameAs(schema);
        ProjectConfig.LogicalForeignKeyConfig badLfk = new ProjectConfig.LogicalForeignKeyConfig();
        badLfk.setSourceTable("app.leaf");
        badLfk.setTargetTable("app.does_not_exist");
        cfg.setLogicalForeignKeys(List.of(badLfk));

        GenerationPlan plan = new DependencyPlanner().plan(schema, cfg);
        assertThat(plan.insertOrder()).hasSize(5);
        assertThat(plan.insertOrder().stream().filter(tp -> tp.table().id().equals(LEAF_ID)).findFirst().orElseThrow().targetRows())
                .isEqualTo(0);
        assertThat(plan.insertOrder().stream().filter(tp -> tp.table().id().equals(ROOT_B_ID)).findFirst().orElseThrow().targetRows())
                .isEqualTo(0);

        List<List<TablePlan>> waves = plan.executionWaves();
        assertThat(waves).hasSize(3);
        assertThat(waves.get(0)).extracting(tp -> tp.table().id()).containsExactlyInAnyOrder(ROOT_A_ID, ROOT_B_ID, POLY_ROOT_ID);
        assertThat(waves.get(1)).extracting(tp -> tp.table().id()).containsExactly(MID_ID);
        assertThat(waves.get(2)).extracting(tp -> tp.table().id()).containsExactly(LEAF_ID);

        assertThat(new GenerationPlan(List.of(), List.of(), List.of()).executionWaves()).isEmpty();
    }

    @Test
    void defersMultipleNullableForeignKeyEdgesInTwoTableCycle() {
        TableId cycAId = TableId.of("app", "cyc_a");
        TableId cycBId = TableId.of("app", "cyc_b");
        TableDef cycA = new TableDef(
                cycAId,
                List.of(
                        ColumnDef.builder("id", LogicalType.BIGINT).nullable(false).build(),
                        ColumnDef.builder("b1", LogicalType.BIGINT).nullable(true).build(),
                        ColumnDef.builder("b2", LogicalType.BIGINT).nullable(true).build()
                ),
                List.of("id"), List.of(),
                List.of(
                        new ForeignKeyDef("fk_a_b1", cycAId, List.of("b1"), cycBId, List.of("id"), false),
                        new ForeignKeyDef("fk_a_b2", cycAId, List.of("b2"), cycBId, List.of("id"), false)
                ),
                List.of()
        );
        TableDef cycB = new TableDef(
                cycBId,
                List.of(
                        ColumnDef.builder("id", LogicalType.BIGINT).nullable(false).build(),
                        ColumnDef.builder("a_id", LogicalType.BIGINT).nullable(false).build()
                ),
                List.of("id"), List.of(),
                List.of(new ForeignKeyDef("fk_b_a", cycBId, List.of("a_id"), cycAId, List.of("id"), false)),
                List.of()
        );

        GenerationPlan cycPlan = new DependencyPlanner().plan(
                new SchemaModel(DialectType.POSTGRESQL, List.of(cycA, cycB)), new ProjectConfig());
        assertThat(cycPlan.deferredCycleUpdates()).hasSize(2);
    }

    // ---------------------------------------------------------------------
    // SubsetGraphPlanner
    // ---------------------------------------------------------------------

    @Test
    void subsetGraphPlannerRejectsInvalidConfigAndFiltersMultiDataSourceSchemas() {
        SchemaModel schema = buildHierarchySchema();
        ProjectConfig cfg = new ProjectConfig();

        assertThatThrownBy(() -> SubsetGraphPlanner.plan(schema, cfg, null, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> SubsetGraphPlanner.plan(schema, cfg, new SubsetConfig(), null))
                .isInstanceOf(IllegalArgumentException.class);
        SubsetConfig unknownAnchor = new SubsetConfig();
        unknownAnchor.setAnchorTable("app.missing");
        assertThatThrownBy(() -> SubsetGraphPlanner.plan(schema, cfg, unknownAnchor, null))
                .isInstanceOf(IllegalArgumentException.class);

        TableDef rootA = schema.requireTable(ROOT_A_ID);
        SchemaModel multiDs = SchemaModel.merge(DialectType.POSTGRESQL, Map.of(
                "ds1", schema,
                "ds2", new SchemaModel(DialectType.MYSQL, List.of(rootA))
        ));
        SubsetConfig sc = new SubsetConfig();
        sc.setAnchorTable("mid");
        sc.setMode(SubsetConfig.SampleMode.ROW_COUNT);
        sc.setRowCount(25);
        sc.setWhereClause("id > 0");
        sc.setExcludedTables(List.of("mid", "unknown_excl"));
        sc.setFullCopyTables(List.of("root_b", "unknown_fc"));
        sc.setIncludeDownward(true);
        sc.setIncludeUpward(true);
        sc.setIncludeSelfRefAncestors(true);

        SubsetGraphPlanner.StaticSubsetPlan subPlan = SubsetGraphPlanner.plan(multiDs, null, sc, "ds1");
        assertThat(subPlan.anchorTable()).isEqualTo("ds1::app.mid");
        assertThat(subPlan.hasSelfReferences()).isTrue();
        assertThat(subPlan.tables()).allSatisfy(pt -> assertThat(pt.table()).startsWith("ds1::"));

        assertThat(SubsetGraphPlanner.findTable(schema.allTables(), null)).isNull();
        assertThat(SubsetGraphPlanner.findTable(schema.allTables(), "  ")).isNull();
    }

    @Test
    void subsetGraphPlannerHonorsWhereOnlyPercentAndSelfReferenceTraversalFlags() {
        SchemaModel schema = buildHierarchySchema();

        SubsetConfig scWhere = new SubsetConfig();
        scWhere.setAnchorTable("mid");
        scWhere.setMode(SubsetConfig.SampleMode.WHERE_ONLY);
        scWhere.setMaxAnchorRows(0);
        scWhere.setIncludeDownward(false);
        scWhere.setIncludeUpward(false);
        scWhere.setIncludeSelfRefAncestors(true);

        SubsetGraphPlanner.StaticSubsetPlan selfOnly = SubsetGraphPlanner.plan(schema, null, scWhere, null);
        assertThat(selfOnly.hasSelfReferences()).isTrue();
        assertThat(selfOnly.tables()).hasSize(1);

        SubsetConfig scPct = new SubsetConfig();
        scPct.setAnchorTable("mid");
        scPct.setMode(SubsetConfig.SampleMode.PERCENT);
        scPct.setWhereClause("a_id > 10");
        scPct.setIncludeDownward(false);
        scPct.setIncludeUpward(false);
        scPct.setIncludeSelfRefAncestors(false);

        SubsetGraphPlanner.StaticSubsetPlan pctPlan = SubsetGraphPlanner.plan(schema, null, scPct, null);
        assertThat(pctPlan.hasSelfReferences()).isFalse();
        assertThat(pctPlan.tables().getFirst().reason()).contains("filtered");
    }

    // ---------------------------------------------------------------------
    // CompositeKey
    // ---------------------------------------------------------------------

    @Test
    void compositeKeyNormalizesNumericAndWhitespaceEquality() {
        CompositeKey k1 = CompositeKey.of(List.of(1, "A"));
        CompositeKey k2 = CompositeKey.of(List.of(1L, " A "));
        CompositeKey k3 = CompositeKey.of(List.of(2L, "B"));

        assertThat(k1).isEqualTo(k2).isNotEqualTo(k3).isNotEqualTo("other");
    }

    @Test
    void dependencyPlannerHonorsProjectTablesAndBoundsChildExpansionToProjectScope() {
        String ddl = """
                CREATE TABLE tenants (tenant_id BIGINT PRIMARY KEY);
                CREATE TABLE customers (
                    customer_id BIGINT PRIMARY KEY,
                    tenant_id BIGINT NOT NULL REFERENCES tenants(tenant_id)
                );
                CREATE TABLE invoices (
                    invoice_id BIGINT PRIMARY KEY,
                    customer_id BIGINT NOT NULL REFERENCES customers(customer_id)
                );
                CREATE TABLE unscoped_audit_001 (
                    audit_id BIGINT PRIMARY KEY,
                    tenant_id BIGINT NOT NULL REFERENCES tenants(tenant_id)
                );
                """;
        SchemaModel schema = new dev.sdg.core.parser.DdlSchemaParser().parse(ddl, DialectType.POSTGRESQL);
        ProjectConfig cfg = new ProjectConfig();
        cfg.setDialect(DialectType.POSTGRESQL);
        cfg.setProjectTables(List.of("customers", "invoices"));

        GenerationPlan scopedPlan = new DependencyPlanner().plan(schema, cfg);
        assertThat(scopedPlan.insertOrder())
                .extracting(tp -> tp.table().id().name())
                .containsExactly("tenants", "customers", "invoices");

        cfg.setSubsetTables(List.of("tenants"));
        cfg.setIncludeChildTables(true);
        GenerationPlan childBoundedPlan = new DependencyPlanner().plan(schema, cfg);
        assertThat(childBoundedPlan.insertOrder())
                .extracting(tp -> tp.table().id().name())
                .containsExactly("tenants", "customers", "invoices");
    }
}
