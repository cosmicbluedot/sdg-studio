package dev.sdg.core.schema;

import dev.sdg.core.config.ColumnRuleConfig;
import dev.sdg.core.config.GeneratorType;
import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.ProjectConfigLoader;
import dev.sdg.core.config.TableConfig;
import dev.sdg.core.dialect.DialectType;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class SchemaDriftHealerTest {

    @Test
    void generatesUnifiedDiffPatchOnHealAndEmptyDiffWhenClean() {
        SchemaModel current = new SchemaModel(DialectType.POSTGRESQL, List.of(
                new TableDef(TableId.of("public", "orders"), List.of(
                        ColumnDef.builder("id", LogicalType.BIGINT).nullable(false).build(),
                        ColumnDef.builder("status", LogicalType.STRING).length(20).nullable(false).build()
                ), List.of("id"), List.of(), List.of(), List.of())
        ));

        ProjectConfig clean = new ProjectConfig();
        clean.setName("demo");
        clean.setDialect(DialectType.POSTGRESQL);
        String cleanYaml = new ProjectConfigLoader().toYaml(clean);

        SchemaDriftHealer.HealWithPatchResult noOp = SchemaDriftHealer.autoHealWithPatch(
                current, clean, cleanYaml, "sdg-project.yaml");
        assertThat(noOp.healResult().actionsTaken()).isEmpty();
        assertThat(noOp.diffPatch()).isEmpty();
        assertThat(noOp.healedYaml()).isEqualTo(cleanYaml);

        ProjectConfig broken = new ProjectConfig();
        broken.setName("demo");
        broken.setDialect(DialectType.POSTGRESQL);
        TableConfig tc = new TableConfig();
        ColumnRuleConfig goneCol = new ColumnRuleConfig();
        goneCol.setType(GeneratorType.STRING);
        tc.getColumns().put("deleted_col", goneCol);
        ColumnRuleConfig notNullRate = new ColumnRuleConfig();
        notNullRate.setType(GeneratorType.STRING);
        notNullRate.setNullRate(0.2);
        tc.getColumns().put("status", notNullRate);
        broken.getTables().put("public.orders", tc);
        String brokenYaml = new ProjectConfigLoader().toYaml(broken);

        SchemaDriftHealer.HealWithPatchResult fixed = SchemaDriftHealer.autoHealWithPatch(
                current, broken, brokenYaml, "sdg-project.yaml");
        assertThat(fixed.healResult().actionsTaken()).hasSize(2);
        assertThat(fixed.diffPatch())
                .contains("--- a/sdg-project.yaml")
                .contains("+++ b/sdg-project.yaml")
                .contains("-      deleted_col:")
                .contains("-        nullRate: 0.2")
                .contains("+        nullRate: 0.0");

        // Verify empty autoHeal with deleted table and logical FK cleanup
        ProjectConfig staleTable = new ProjectConfig();
        staleTable.setName("demo");
        staleTable.setDialect(DialectType.POSTGRESQL);
        staleTable.getTables().put("public.ghost_table", new TableConfig());
        ProjectConfig.LogicalForeignKeyConfig staleFk = new ProjectConfig.LogicalForeignKeyConfig();
        staleFk.setSourceTable("public.ghost_table");
        staleFk.setSourceColumns(List.of("c_id"));
        staleFk.setTargetTable("public.orders");
        staleFk.setTargetColumns(List.of("id"));
        staleTable.setLogicalForeignKeys(List.of(staleFk));
        String staleYaml = new ProjectConfigLoader().toYaml(staleTable);

        SchemaDriftHealer.HealWithPatchResult healed = SchemaDriftHealer.autoHealWithPatch(
                current, staleTable, staleYaml, "sdg-project.yaml");
        assertThat(healed.healResult().actionsTaken()).isNotEmpty();
        assertThat(healed.diffPatch()).contains("ghost_table");
    }
}
