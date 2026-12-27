package dev.sdg.exporters;

import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.parser.DdlSchemaParser;
import dev.sdg.core.planner.DependencyPlanner;
import dev.sdg.core.planner.GenerationPlan;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.vending.LocalSliceVendor;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class LocalSliceFormatterTest {

    private static final String DDL = """
            CREATE TABLE customers (
                id BIGINT PRIMARY KEY,
                name VARCHAR(60) NOT NULL
            );
            CREATE TABLE orders (
                id BIGINT PRIMARY KEY,
                customer_id BIGINT NOT NULL REFERENCES customers(id),
                amount DECIMAL(10, 2) NOT NULL
            );
            """;

    @Test
    void formatsSqlCsvAndJsonWithoutDiskWrites() throws Exception {
        SchemaModel schema = new DdlSchemaParser().parse(DDL, DialectType.POSTGRESQL);
        ProjectConfig cfg = new ProjectConfig();
        cfg.setName("fmt-test");
        cfg.setDialect(DialectType.POSTGRESQL);

        LocalSliceVendor vendor = new LocalSliceVendor();
        ProjectConfig vendCfg = vendor.prepareVendingConfig(cfg, schema, 42L, 3, List.of(), true);
        LocalSliceVendor.VendSliceResult payload = vendor.generatePayload(schema, vendCfg, null, 42L);
        GenerationPlan plan = new DependencyPlanner().plan(schema, vendCfg);

        LocalSliceFormatter.FormattedSlice json = LocalSliceFormatter.format(
                schema, vendCfg, plan, payload, LocalSliceFormatter.SliceFormat.JSON);
        assertThat(json.formattedText()).isNull();
        assertThat(json.formattedFiles()).isEmpty();

        LocalSliceFormatter.FormattedSlice sql = LocalSliceFormatter.format(
                schema, vendCfg, plan, payload, "sql");
        assertThat(sql.formattedText())
                .contains("INSERT INTO")
                .contains("customers")
                .contains("orders");
        assertThat(sql.formattedFiles()).containsKey("seed.sql");

        LocalSliceFormatter.FormattedSlice csv = LocalSliceFormatter.format(
                schema, vendCfg, plan, payload, LocalSliceFormatter.SliceFormat.CSV);
        assertThat(csv.formattedText()).isNull();
        assertThat(csv.formattedFiles()).containsKeys("public.customers.csv", "public.orders.csv");
        assertThat(csv.formattedFiles().get("public.orders.csv")).contains("id,customer_id,amount");
    }
}
