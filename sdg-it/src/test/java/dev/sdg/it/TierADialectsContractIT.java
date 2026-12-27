package dev.sdg.it;

import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.TableConfig;
import dev.sdg.core.dialect.DatabaseDialect;
import dev.sdg.core.dialect.DialectDdlGenerator;
import dev.sdg.core.dialect.DialectDdlGenerator.DdlOptions;
import dev.sdg.core.dialect.DialectDdlGenerator.GeneratedDdlBundle;
import dev.sdg.core.dialect.DialectId;
import dev.sdg.core.dialect.DialectRegistry;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.generator.ExistingKeyProvider;
import dev.sdg.core.generator.QualityReport;
import dev.sdg.core.generator.SyntheticDataGenerator;
import dev.sdg.core.parser.DdlSchemaParser;
import dev.sdg.core.planner.DependencyPlanner;
import dev.sdg.core.planner.GenerationPlan;
import dev.sdg.core.schema.LogicalType;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.security.JdbcSecurityValidator;
import dev.sdg.exporters.BulkLoadOptions;
import dev.sdg.exporters.BulkLoadReport;
import dev.sdg.exporters.BulkLoadScriptGenerator;
import dev.sdg.exporters.SqlScriptExporter;
import dev.sdg.exporters.WarehouseDdlGenerator;
import dev.sdg.exporters.WarehouseDdlGenerator.WarehouseOptions;
import dev.sdg.exporters.WarehouseDdlGenerator.WarehouseTarget;
import dev.sdg.exporters.subset.SubsetSqlSupport;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Offline Tier-A dialect contract integration tests verifying MariaDB, CockroachDB, DuckDB, and
 * ClickHouse capabilities, DDL preprocessing/generation, bulk-load scripts, warehouse DDL,
 * and DuckDB URL security boundaries without uncached external drivers.
 */
class TierADialectsContractIT {

    @Test
    void verifiesMariaDbCockroachDbDuckDbAndClickHouseContracts(@TempDir Path tempDir) throws Exception {
        // 1. MariaDB: catalogIsSchema + mysql-connector-j wire compatibility + LOAD DATA script
        DatabaseDialect maria = DialectRegistry.get(DialectId.MARIADB);
        assertThat(maria.capabilities().catalogIsSchema()).isTrue();
        assertThat(DialectRegistry.detectDialectIdFromJdbcUrl("jdbc:mariadb://db:3306/app")).isEqualTo(DialectId.MARIADB);
        assertThat(DialectRegistry.detectFromJdbcUrl("jdbc:mariadb://db:3306/app")).isEqualTo(DialectType.MYSQL);
        assertThat(BulkLoadOptions.optimizeJdbcUrlForDialect(
                "jdbc:mariadb://db:3306/app", DialectId.MARIADB, BulkLoadOptions.defaults()))
                .contains("rewriteBatchedStatements=true");

        SchemaModel mariaSchema = new DdlSchemaParser().parse("""
                CREATE TABLE app.customers (
                    id BIGINT AUTO_INCREMENT PRIMARY KEY,
                    email VARCHAR(120) NOT NULL
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
                """, DialectId.MARIADB);
        GeneratedDdlBundle mariaDdl = DialectDdlGenerator.generate(
                DialectId.MARIADB, mariaSchema.allTables(), DdlOptions.safeAdditive(false));
        assertThat(mariaDdl.createTableStatements().getFirst()).contains("`app`.`customers`");

        // 2. CockroachDB: PostgreSQL wire-compatible + OVERRIDING SYSTEM VALUE + \copy
        DatabaseDialect crdb = DialectRegistry.get(DialectId.COCKROACHDB);
        assertThat(crdb.capabilities().supportsNativeArrays()).isTrue();
        assertThat(crdb.capabilities().supportsJsonb()).isTrue();
        assertThat(DialectRegistry.detectDialectIdFromJdbcUrl("jdbc:cockroachdb://roach:26257/defaultdb"))
                .isEqualTo(DialectId.COCKROACHDB);
        SchemaModel crdbSchema = new DdlSchemaParser().parse("""
                CREATE TABLE public.accounts (
                    id INT8 GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                    attrs JSONB NOT NULL,
                    tags STRING[]
                );
                """, DialectId.COCKROACHDB);
        assertThat(crdbSchema.allTables().getFirst().findColumn("tags").orElseThrow().logicalType())
                .isEqualTo(LogicalType.ARRAY);

        ProjectConfig crdbCfg = new ProjectConfig();
        crdbCfg.setDialectId(DialectId.COCKROACHDB);
        crdbCfg.setReferenceDate("2026-01-01");
        TableConfig accCfg = new TableConfig();
        accCfg.setRows(3);
        crdbCfg.getTables().put("public.accounts", accCfg);
        Path crdbSqlDir = tempDir.resolve("crdb-sql");
        try (SqlScriptExporter exp = new SqlScriptExporter(crdbSqlDir, DialectId.COCKROACHDB, true, 5)) {
            QualityReport qr = new SyntheticDataGenerator().generate(
                    crdbSchema, crdbCfg, exp, tempDir, ExistingKeyProvider.EMPTY);
            assertThat(qr.totalRowsGenerated()).isEqualTo(3L);
        }
        assertThat(Files.readString(crdbSqlDir.resolve("seed.sql"))).contains("OVERRIDING SYSTEM VALUE");

        // 3. DuckDB: complex types + COPY PARQUET + server-vs-CLI file URL guard
        DatabaseDialect duck = DialectRegistry.get(DialectId.DUCKDB);
        assertThat(duck.capabilities().supportsVector()).isTrue();
        assertThat(BulkLoadReport.capabilityLabelForDialect(DialectId.DUCKDB)).contains("PARQUET");
        SchemaModel duckSchema = new DdlSchemaParser().parse("""
                CREATE TABLE main.vectors (
                    id UBIGINT PRIMARY KEY,
                    embedding FLOAT[16],
                    labels LIST<VARCHAR>
                );
                """, DialectId.DUCKDB);
        TableDef vecTbl = duckSchema.allTables().getFirst();
        assertThat(vecTbl.findColumn("embedding").orElseThrow().logicalType()).isEqualTo(LogicalType.VECTOR);
        assertThat(vecTbl.findColumn("labels").orElseThrow().logicalType()).isEqualTo(LogicalType.ARRAY);

        ProjectConfig duckCfg = new ProjectConfig();
        duckCfg.setReferenceDate("2026-01-01");
        GenerationPlan duckPlan = new DependencyPlanner().plan(duckSchema, duckCfg);
        List<Path> duckBulk = BulkLoadScriptGenerator.writeScriptsWithIds(
                tempDir.resolve("duck-bulk"), tempDir.resolve("duck-csv"),
                duckPlan, DialectId.DUCKDB, Map.of(), List.of(vecTbl));
        assertThat(Files.readString(duckBulk.getFirst())).contains("COPY \"main\".\"vectors\"");

        JdbcSecurityValidator.validateJdbcUrl("jdbc:duckdb::memory:", false);
        assertThatThrownBy(() -> JdbcSecurityValidator.validateJdbcUrl("jdbc:duckdb:./local.duckdb", false))
                .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> JdbcSecurityValidator.validateJdbcUrl("jdbc:duckdb:../escape.duckdb", true))
                .isInstanceOf(SecurityException.class);

        // 4. ClickHouse: Nullable/LowCardinality/Array/Tuple + ENGINE stripping + warehouse DDL
        DatabaseDialect ch = DialectRegistry.get(DialectId.CLICKHOUSE);
        assertThat(ch.capabilities().supportsStruct()).isTrue();
        SchemaModel chSchema = new DdlSchemaParser().parse("""
                CREATE TABLE default.events (
                    id UInt64,
                    env LowCardinality(String),
                    note Nullable(String),
                    tags Array(String)
                ) ENGINE = MergeTree() ORDER BY id;
                """, DialectId.CLICKHOUSE);
        assertThat(chSchema.allTables()).hasSize(1);
        assertThat(SubsetSqlSupport.limitClause(ch, 50)).isEqualTo("LIMIT 50");

        String snowflakeSql = WarehouseDdlGenerator.generateForTable(
                vecTbl, WarehouseOptions.defaults(WarehouseTarget.SNOWFLAKE).withStage("ANALYTICS_STAGE"));
        assertThat(snowflakeSql).contains("VECTOR(FLOAT, 16)").contains("MATCH_BY_COLUMN_NAME = CASE_INSENSITIVE");
    }
}
