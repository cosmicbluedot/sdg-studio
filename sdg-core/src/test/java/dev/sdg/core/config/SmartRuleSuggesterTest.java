package dev.sdg.core.config;

import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.schema.CheckConstraintDef;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.ForeignKeyDef;
import dev.sdg.core.schema.LogicalType;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.schema.TableId;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class SmartRuleSuggesterTest {

    @Test
    void suggestsCodeAndIdentifierPatternMasksWithLengthTruncation() {
        SmartRuleSuggester.SuggestionResult res = suggestOnOrdersSchema();
        TableConfig suggestedOrd = res.suggestedConfig().getTables().get("ORDERS");

        assertThat(suggestedOrd.getColumns().get("sku_code").getMask()).isEqualTo("SKU-####-??");
        assertThat(suggestedOrd.getColumns().get("tracking_no").getMask()).isEqualTo("######"); // truncated to length 6
        assertThat(suggestedOrd.getColumns().get("invoice_no").getMask()).isEqualTo("INV-####-????");
        assertThat(suggestedOrd.getColumns().get("order_no").getMask()).isEqualTo("ORD-######-??");
        assertThat(suggestedOrd.getColumns().get("contract_no").getMask()).isEqualTo("CTR-######-??");
        assertThat(suggestedOrd.getColumns().get("warehouse_code").getMask()).isEqualTo("WH-###");
        assertThat(suggestedOrd.getColumns().get("customer_code").getMask()).isEqualTo("CUST-#####");
        assertThat(suggestedOrd.getColumns().get("member_no").getMask()).isEqualTo("#########");
        assertThat(suggestedOrd.getColumns().get("account_no").getMask()).isEqualTo("ACC-####");
        assertThat(suggestedOrd.getColumns().get("project_code").getMask()).isEqualTo("PRJ-####-??");
        assertThat(suggestedOrd.getColumns().get("dept_code").getMask()).isEqualTo("DPT###");
        assertThat(suggestedOrd.getColumns().get("phone_num").getMask()).isEqualTo("###-###-####");
        assertThat(suggestedOrd.getColumns().get("short_code").getMask()).isEqualTo("########");
    }

    @Test
    void suggestsFakerProvidersForTextualBusinessColumns() {
        SmartRuleSuggester.SuggestionResult res = suggestOnOrdersSchema();
        TableConfig suggestedOrd = res.suggestedConfig().getTables().get("ORDERS");

        assertThat(suggestedOrd.getColumns().get("company_name").getProvider()).isEqualTo("company.name");
        assertThat(suggestedOrd.getColumns().get("product_name").getProvider()).isEqualTo("commerce.productName");
        assertThat(suggestedOrd.getColumns().get("notes").getProvider()).isEqualTo("lorem.sentence");
        assertThat(suggestedOrd.getColumns().get("city").getProvider()).isEqualTo("address.city");
    }

    @Test
    void suggestsRelativeDatesFromCheckConstraintsAndPreservesCorrelatedGroupsAndSkipMode() {
        SmartRuleSuggester.SuggestionResult res = suggestOnOrdersSchema();
        TableConfig suggestedOrd = res.suggestedConfig().getTables().get("ORDERS");

        assertThat(suggestedOrd.getColumns().get("custom_ship_dt").getType()).isEqualTo(GeneratorType.RELATIVE_DATE);
        assertThat(suggestedOrd.getColumns().get("custom_ship_dt").getAfterColumn()).isEqualTo("order_date");
        assertThat(suggestedOrd.getCorrelatedGroups()).hasSize(1);
        assertThat(res.suggestedConfig().getTables().get("AUDIT_SKIP").getMode()).isEqualTo(TableMode.SKIP);
    }

    @Test
    void suggestsComputedLineTotalParentRollupAndChildCardinality() {
        SmartRuleSuggester.SuggestionResult res = suggestOnOrdersSchema();
        TableConfig suggestedOrd = res.suggestedConfig().getTables().get("ORDERS");
        TableConfig suggestedLines = res.suggestedConfig().getTables().get("SALES.ORDER_LINES");

        assertThat(suggestedOrd.getRollups()).hasSize(1);
        assertThat(suggestedOrd.getRollups().getFirst().getTargetColumn()).isEqualTo("total_amount");

        assertThat(suggestedLines.getColumns().get("line_total").getType()).isEqualTo(GeneratorType.COMPUTED);
        assertThat(suggestedLines.getMinPerParent()).isEqualTo(1);
        assertThat(suggestedLines.getMaxPerParent()).isEqualTo(3);
    }

    @Test
    void resolvesWildcardTemplatePatternsAndConfigHelperModels() {
        TableId orderId = TableId.of("SALES", "ORDERS");
        ProjectConfig pc = new ProjectConfig();
        ColumnRuleConfig idTpl = new ColumnRuleConfig();
        idTpl.setType(GeneratorType.PATTERN);
        idTpl.setMask("ID-######");
        pc.getTemplates().put("id_tpl", idTpl);
        pc.getTemplateColumnPatterns().put("*_member_?d*", "id_tpl");
        assertThat(pc.resolveColumnRule(orderId, "primary_member_id_v1")).isPresent();
        assertThat(pc.resolveColumnRule(orderId, "unrelated_col")).isEmpty();

        DataSourceConfig ds1 = new DataSourceConfig();
        ds1.setId("core-pg");
        ds1.setName("");
        ds1.setDialect(null);
        ds1.setJdbcUrl("jdbc:postgresql://localhost/core");
        ds1.setSchemas(List.of("public"));
        ds1.setIncludeTables(List.of("orders"));
        assertThat(ds1.getName()).isEqualTo("core-pg");
        assertThat(ds1.getDialect()).isEqualTo(DialectType.GENERIC);
        assertThat(ds1.getJdbcUrl()).contains("postgresql");
        assertThat(ds1.getSchemas()).containsExactly("public");
        assertThat(ds1.getIncludeTables()).containsExactly("orders");

        DataSourceConfig ds2 = new DataSourceConfig("dw", "Warehouse", DialectType.MYSQL);
        pc.setDataSources(List.of(ds1, ds2));
        assertThat(pc.isMultiDataSource()).isTrue();
        assertThat(pc.findDataSource("CORE-PG")).isPresent();
        assertThat(pc.findDataSource(null)).isEmpty();

        ProjectConfig.AssertionConfig ac = new ProjectConfig.AssertionConfig();
        ac.setName("a1");
        ac.setTable("ORDERS");
        ac.setColumn("order_no");
        ac.setMinRows(1L);
        ac.setMaxRows(100L);
        ac.setMaxNullRate(0.05);
        ac.setMinDistinct(5L);
        assertThat(ac.getColumn()).isEqualTo("order_no");
        assertThat(ac.getMaxRows()).isEqualTo(100L);
        assertThat(ac.getMaxNullRate()).isEqualTo(0.05);
        assertThat(ac.getMinDistinct()).isEqualTo(5L);

        TableConfig.PolymorphicTarget pt = new TableConfig.PolymorphicTarget();
        pt.setTable("ORDERS");
        pt.setColumn("id");
        assertThat(pt.getTable()).isEqualTo("ORDERS");
        assertThat(pt.getColumn()).isEqualTo("id");
    }

    // -------------------------------------------------------------------------
    // Shared fixture
    // -------------------------------------------------------------------------

    private static SmartRuleSuggester.SuggestionResult suggestOnOrdersSchema() {
        TableId orderId = TableId.of("SALES", "ORDERS");
        TableId lineId = TableId.of("SALES", "ORDER_LINES");
        TableId skipId = TableId.of("SALES", "AUDIT_SKIP");

        TableDef orders = new TableDef(
                orderId,
                List.of(
                        ColumnDef.builder("id", LogicalType.BIGINT).identity(true).nullable(false).build(),
                        ColumnDef.builder("order_no", LogicalType.STRING).length(20).build(),
                        ColumnDef.builder("invoice_no", LogicalType.STRING).length(20).build(),
                        ColumnDef.builder("contract_no", LogicalType.STRING).length(20).build(),
                        ColumnDef.builder("warehouse_code", LogicalType.STRING).length(10).build(),
                        ColumnDef.builder("customer_code", LogicalType.STRING).length(15).build(),
                        ColumnDef.builder("member_no", LogicalType.STRING).length(12).build(),
                        ColumnDef.builder("account_no", LogicalType.STRING).length(12).build(),
                        ColumnDef.builder("project_code", LogicalType.STRING).length(15).build(),
                        ColumnDef.builder("dept_code", LogicalType.STRING).length(10).build(),
                        ColumnDef.builder("phone_num", LogicalType.STRING).length(20).build(),
                        ColumnDef.builder("tracking_no", LogicalType.STRING).length(6).build(),
                        ColumnDef.builder("short_code", LogicalType.STRING).length(8).build(),
                        ColumnDef.builder("sku_code", LogicalType.STRING).length(15).build(),
                        ColumnDef.builder("company_name", LogicalType.STRING).length(60).build(),
                        ColumnDef.builder("product_name", LogicalType.STRING).length(60).build(),
                        ColumnDef.builder("notes", LogicalType.STRING).length(100).build(),
                        ColumnDef.builder("city", LogicalType.STRING).length(40).build(),
                        ColumnDef.builder("order_date", LogicalType.DATE).build(),
                        ColumnDef.builder("custom_ship_dt", LogicalType.DATE).build(),
                        ColumnDef.builder("total_amount", LogicalType.DECIMAL).precision(12).scale(2).build(),
                        ColumnDef.builder("first_name", LogicalType.STRING).length(30).build(),
                        ColumnDef.builder("last_name", LogicalType.STRING).length(30).build()
                ),
                List.of("id"),
                List.of(),
                List.of(),
                List.of(new CheckConstraintDef("CK_SHIP", "custom_ship_dt >= order_date", "custom_ship_dt",
                        List.of(), null, null, "order_date", ">="))
        );

        TableDef lines = new TableDef(
                lineId,
                List.of(
                        ColumnDef.builder("id", LogicalType.BIGINT).identity(true).nullable(false).build(),
                        ColumnDef.builder("order_id", LogicalType.BIGINT).nullable(false).build(),
                        ColumnDef.builder("quantity", LogicalType.INTEGER).build(),
                        ColumnDef.builder("unit_price", LogicalType.DECIMAL).precision(10).scale(2).build(),
                        ColumnDef.builder("line_total", LogicalType.DECIMAL).precision(12).scale(2).build()
                ),
                List.of("id"),
                List.of(),
                List.of(new ForeignKeyDef("FK_LINE_ORD", lineId, List.of("order_id"), orderId, List.of("id"), false)),
                List.of()
        );

        TableDef skipTbl = new TableDef(
                skipId,
                List.of(ColumnDef.builder("id", LogicalType.BIGINT).build()),
                List.of("id"), List.of(), List.of(), List.of()
        );

        SchemaModel schema = new SchemaModel(DialectType.POSTGRESQL, List.of(orders, lines, skipTbl));

        ProjectConfig existing = new ProjectConfig();
        TableConfig skipTc = new TableConfig();
        skipTc.setMode(TableMode.SKIP);
        existing.getTables().put("AUDIT_SKIP", skipTc);

        TableConfig ordTc = new TableConfig();
        TableConfig.CorrelatedGroupConfig existingGrp = new TableConfig.CorrelatedGroupConfig();
        existingGrp.setType("PERSON_EMAIL");
        existingGrp.setColumns(Map.of("firstName", "first_name", "lastName", "last_name"));
        ordTc.setCorrelatedGroups(new ArrayList<>(List.of(existingGrp)));
        existing.getTables().put("ORDERS", ordTc);

        return new SmartRuleSuggester().suggest(schema, existing);
    }
}
