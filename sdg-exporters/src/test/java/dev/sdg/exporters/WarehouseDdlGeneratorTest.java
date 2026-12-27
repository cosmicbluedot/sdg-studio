package dev.sdg.exporters;

import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.ColumnTypeSpec;
import dev.sdg.core.schema.LogicalType;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.schema.TableId;
import dev.sdg.exporters.WarehouseDdlGenerator.WarehouseOptions;
import dev.sdg.exporters.WarehouseDdlGenerator.WarehouseScriptBundle;
import dev.sdg.exporters.WarehouseDdlGenerator.WarehouseTarget;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class WarehouseDdlGeneratorTest {

    private static List<TableDef> sampleTables() {
        ColumnTypeSpec vecSpec = ColumnTypeSpec.vector(64, "FLOAT");
        ColumnTypeSpec arrSpec = ColumnTypeSpec.array(ColumnTypeSpec.scalar(LogicalType.STRING));
        ColumnTypeSpec structSpec = ColumnTypeSpec.struct(List.of(
                new ColumnTypeSpec.StructField("code", ColumnTypeSpec.scalar(LogicalType.STRING), false),
                new ColumnTypeSpec.StructField("score", ColumnTypeSpec.scalar(LogicalType.INTEGER), true)
        ));
        TableDef items = new TableDef(
                TableId.of("analytics", "items"),
                List.of(
                        ColumnDef.builder("id", LogicalType.BIGINT).nullable(false).build(),
                        ColumnDef.builder("qty", LogicalType.INTEGER).nullable(false).build(),
                        ColumnDef.builder("score", LogicalType.DOUBLE).nullable(true).build(),
                        ColumnDef.builder("price", LogicalType.DECIMAL).precision(12).scale(2).nullable(false).build(),
                        ColumnDef.builder("active", LogicalType.BOOLEAN).nullable(false).build(),
                        ColumnDef.builder("created_date", LogicalType.DATE).nullable(true).build(),
                        ColumnDef.builder("created_time", LogicalType.TIME).nullable(true).build(),
                        ColumnDef.builder("updated_at", LogicalType.TIMESTAMP).nullable(true).build(),
                        ColumnDef.builder("payload_bin", LogicalType.BINARY).nullable(true).build(),
                        ColumnDef.builder("note", LogicalType.STRING).length(100).nullable(true).build(),
                        ColumnDef.builder("tags", LogicalType.ARRAY).typeSpec(arrSpec).build(),
                        ColumnDef.builder("meta", LogicalType.STRUCT).typeSpec(structSpec).build(),
                        ColumnDef.builder("empty_struct", LogicalType.STRUCT).typeSpec(ColumnTypeSpec.struct(List.of())).build(),
                        ColumnDef.builder("attrs", LogicalType.JSON).typeSpec(ColumnTypeSpec.jsonb()).build(),
                        ColumnDef.builder("raw_json", LogicalType.JSON).build(),
                        ColumnDef.builder("embedding", LogicalType.VECTOR).typeSpec(vecSpec).build()
                ),
                List.of("id"), List.of(), List.of(), List.of()
        );
        TableDef bare = new TableDef(
                TableId.of("ds1", null, "bare_tbl"),
                List.of(ColumnDef.builder("id", LogicalType.INTEGER).nullable(false).build()),
                List.of("id"), List.of(), List.of(), List.of()
        );
        return List.of(items, bare);
    }

    @Test
    void generatesSnowflakeBigQueryDatabricksAndRedshiftScripts(@TempDir Path tempDir) throws Exception {
        List<TableDef> tables = sampleTables();

        WarehouseScriptBundle sf = WarehouseDdlGenerator.generate(
                tables,
                WarehouseOptions.defaults(WarehouseTarget.SNOWFLAKE)
                        .withStage("@SDG_STAGE/")
                        .withUriPrefix("/run_01/"));
        assertThat(sf.fileName()).isEqualTo("load-snowflake.sql");
        assertThat(sf.statementsByTable()).hasSize(2);
        assertThat(sf.sqlScript())
                .contains("CREATE TABLE IF NOT EXISTS \"analytics\".\"items\"")
                .contains("VECTOR(FLOAT, 64)")
                .contains("COPY INTO \"analytics\".\"items\" FROM '@SDG_STAGE/run_01/analytics.items.parquet'")
                .contains("FILE_FORMAT = (TYPE = PARQUET) MATCH_BY_COLUMN_NAME = CASE_INSENSITIVE;");

        WarehouseScriptBundle bq = WarehouseDdlGenerator.generate(
                tables,
                WarehouseOptions.defaults(WarehouseTarget.BIGQUERY)
                        .withUriPrefix("my-bucket/prefix/"));
        assertThat(bq.sqlScript())
                .contains("CREATE TABLE IF NOT EXISTS `analytics.items`")
                .contains("ARRAY<FLOAT64>")
                .contains("STRUCT<`code` STRING, `score` INT64>")
                .contains("STRUCT<id INT64, label STRING>")
                .contains("LOAD DATA OVERWRITE `analytics.items` FROM FILES (format = 'PARQUET', uris = ['gs://my-bucket/prefix/analytics.items.parquet']);");

        WarehouseScriptBundle dbx = WarehouseDdlGenerator.generate(
                tables,
                new WarehouseOptions(WarehouseTarget.DATABRICKS, "prod_cat", "analytics",
                        null, "s3://delta-lake/v1", null, false));
        assertThat(dbx.sqlScript())
                .contains("CREATE TABLE IF NOT EXISTS `prod_cat`.`analytics`.`items` USING DELTA LOCATION 's3://delta-lake/v1/analytics.items';");

        WarehouseScriptBundle dbxCopy = WarehouseDdlGenerator.generate(
                tables,
                new WarehouseOptions(WarehouseTarget.DATABRICKS, "prod_cat", "analytics",
                        null, "s3://parquet-stage", null, true));
        assertThat(dbxCopy.sqlScript())
                .contains("STRUCT<id: BIGINT, label: STRING>")
                .contains("COPY INTO `prod_cat`.`analytics`.`items` FROM 's3://parquet-stage/analytics.items.parquet' FILEFORMAT = PARQUET;");

        WarehouseScriptBundle rs = WarehouseDdlGenerator.generate(
                tables,
                WarehouseOptions.defaults(WarehouseTarget.REDSHIFT)
                        .withUriPrefix("sdg-bucket/sub")
                        .withIamRole("arn:aws:iam::123456789012:role/RedshiftLoad"));
        assertThat(rs.sqlScript())
                .contains("CREATE TABLE IF NOT EXISTS \"analytics\".\"items\"")
                .contains("COPY \"analytics\".\"items\" FROM 's3://sdg-bucket/sub/analytics.items.parquet'")
                .contains("IAM_ROLE 'arn:aws:iam::123456789012:role/RedshiftLoad' FORMAT AS PARQUET;");

        Path written = WarehouseDdlGenerator.writeScript(tempDir, tables, WarehouseOptions.defaults(WarehouseTarget.SNOWFLAKE));
        assertThat(Files.readString(written, StandardCharsets.UTF_8)).contains("COPY INTO");
    }

    @Test
    void enforcesStrictIdentifierQuotingSingleQuoteEscapingAndControlCharRejection() {
        TableDef tricky = new TableDef(
                TableId.of("app\"schema", "orders\"tbl"),
                List.of(ColumnDef.builder("col\"1", LogicalType.STRING).length(40).nullable(false).build()),
                List.of("col\"1"), List.of(), List.of(), List.of()
        );
        String sfSql = WarehouseDdlGenerator.generateForTable(tricky,
                WarehouseOptions.defaults(WarehouseTarget.SNOWFLAKE).withStage("O'BrienStage"));
        assertThat(sfSql)
                .contains("\"app\"\"schema\".\"orders\"\"tbl\"")
                .contains("\"col\"\"1\"")
                .contains("'@O''BrienStage/app_schema.orders_tbl.parquet'");

        assertThatThrownBy(() -> WarehouseDdlGenerator.generateForTable(
                tricky, WarehouseOptions.defaults(WarehouseTarget.SNOWFLAKE).withStage("bad\u0000stage")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> WarehouseDdlGenerator.generateForTable(
                tricky, WarehouseOptions.defaults(WarehouseTarget.REDSHIFT).withIamRole("arn:bad\nrole")))
                .isInstanceOf(IllegalArgumentException.class);

        TableDef badIdent = new TableDef(
                TableId.of("bad`schema", "tbl"),
                List.of(ColumnDef.builder("id", LogicalType.INTEGER).build()),
                List.of("id"), List.of(), List.of(), List.of()
        );
        assertThatThrownBy(() -> WarehouseDdlGenerator.generateForTable(
                badIdent, WarehouseOptions.defaults(WarehouseTarget.BIGQUERY)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> WarehouseDdlGenerator.generateForTable(
                tricky, new WarehouseOptions(WarehouseTarget.DATABRICKS, "bad;cat", "s", null, null, null, false)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> WarehouseDdlGenerator.generateForTable(
                tricky, new WarehouseOptions(WarehouseTarget.SNOWFLAKE, null, "bad\rschema", null, null, null, false)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> WarehouseDdlGenerator.generateForTable(
                tricky, WarehouseOptions.defaults(WarehouseTarget.SNOWFLAKE).withUriPrefix("bad\u0000pref")))
                .isInstanceOf(IllegalArgumentException.class);

        WarehouseScriptBundle defaultsAll = WarehouseDdlGenerator.generate(
                sampleTables(), WarehouseOptions.defaults(WarehouseTarget.REDSHIFT));
        assertThat(defaultsAll.sqlScript()).contains("s3://sdg-staging/").contains("arn:aws:iam::000000000000");
    }
}
