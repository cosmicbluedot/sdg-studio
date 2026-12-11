package dev.sdg.exporters;

import dev.sdg.core.config.DataSourceConfig;
import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.ProjectConfigLoader;
import dev.sdg.core.config.TableConfig;
import dev.sdg.core.config.TableMode;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.generator.SyntheticDataGenerator;
import dev.sdg.core.parser.DdlSchemaParser;
import dev.sdg.core.planner.DependencyPlanner;
import dev.sdg.core.planner.GenerationPlan;
import dev.sdg.core.schema.SchemaModel;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class ExportersAndRollbackTest {

    private final DdlSchemaParser parser = new DdlSchemaParser();
    private final SyntheticDataGenerator generator = new SyntheticDataGenerator();

    @Test
    void exportsSqlCsvJsonAndNdjsonInSinglePass(@TempDir Path tempDir) throws Exception {
        Path wsDir = Path.of("../examples/banking-db2-zos");
        ProjectConfig cfg = new ProjectConfigLoader().load(wsDir.resolve("sdg-project.yaml"));
        cfg.getTables().get("CORE.MEMBER").setRows(30);
        cfg.getTables().get("CORE.BRANCH").setRows(5);
        SchemaModel schema = parser.parseFiles(List.of(wsDir.resolve("schema.sql")), cfg.getDialect());

        Path sqlDir = tempDir.resolve("sql");
        Path csvDir = tempDir.resolve("csv");
        Path jsonDir = tempDir.resolve("json");
        Path ndjsonDir = tempDir.resolve("ndjson");

        try (CompositeRowSink composite = new CompositeRowSink(List.of(
                new SqlScriptExporter(sqlDir, cfg.getDialect(), true, 10),
                new CsvExporter(csvDir),
                new JsonExporter(jsonDir, false),
                new JsonExporter(ndjsonDir, true)
        ))) {
            generator.generate(schema, cfg, composite, wsDir, dev.sdg.core.generator.ExistingKeyProvider.EMPTY);
        }

        String seedSql = Files.readString(sqlDir.resolve("seed.sql"));
        assertThat(seedSql).contains("INSERT INTO \"CORE\".\"BRANCH\"", "INSERT INTO \"CORE\".\"MEMBER\"", "COMMIT;");

        List<String> memberCsvLines = Files.readAllLines(csvDir.resolve("CORE.MEMBER.csv"));
        assertThat(memberCsvLines).hasSize(31); // header + 30 rows

        String memberJson = Files.readString(jsonDir.resolve("CORE.MEMBER.json"));
        assertThat(memberJson).startsWith("[").endsWith("]");

        List<String> memberNdjson = Files.readAllLines(ndjsonDir.resolve("CORE.MEMBER.ndjson"));
        assertThat(memberNdjson).hasSize(30);
    }

    @Test
    void jdbcAppendRemapsIdentityKeysSupportsExistingDbAndRollsBackCleanly(@TempDir Path tempDir) throws Exception {
        String url = "jdbc:h2:mem:sdg_exp_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1";
        try (Connection conn = DriverManager.getConnection(url, "sa", "");
             Statement st = conn.createStatement()) {

            st.execute("CREATE SCHEMA APP");
            st.execute("""
                    CREATE TABLE APP.REF_STATUS (
                        CODE VARCHAR(10) PRIMARY KEY,
                        LABEL VARCHAR(30) NOT NULL
                    )
                    """);
            st.execute("""
                    CREATE TABLE APP.CUSTOMER (
                        CUST_ID BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                        CUST_CODE VARCHAR(9) NOT NULL UNIQUE,
                        STATUS_CODE VARCHAR(10) NOT NULL REFERENCES APP.REF_STATUS (CODE)
                    )
                    """);
            st.execute("""
                    CREATE TABLE APP.ORDERS (
                        ORDER_ID BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                        CUST_ID BIGINT NOT NULL REFERENCES APP.CUSTOMER (CUST_ID),
                        AMOUNT DECIMAL(10, 2) NOT NULL
                    )
                    """);

            // Pre-existing reference data + pre-existing teammate row (id = 1) that MUST survive rollback!
            st.execute("INSERT INTO APP.REF_STATUS VALUES ('ACT', 'Active'), ('PEN', 'Pending')");
            st.execute("INSERT INTO APP.CUSTOMER (CUST_CODE, STATUS_CODE) VALUES ('000000001', 'ACT')");
            st.execute("INSERT INTO APP.ORDERS (CUST_ID, AMOUNT) VALUES (1, 99.95)");

            String ddl = """
                    CREATE TABLE APP.REF_STATUS (
                        CODE VARCHAR(10) PRIMARY KEY,
                        LABEL VARCHAR(30) NOT NULL
                    );
                    CREATE TABLE APP.CUSTOMER (
                        CUST_ID BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                        CUST_CODE VARCHAR(9) NOT NULL UNIQUE,
                        STATUS_CODE VARCHAR(10) NOT NULL REFERENCES APP.REF_STATUS (CODE)
                    );
                    CREATE TABLE APP.ORDERS (
                        ORDER_ID BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                        CUST_ID BIGINT NOT NULL REFERENCES APP.CUSTOMER (CUST_ID),
                        AMOUNT DECIMAL(10, 2) NOT NULL
                    );
                    """;
            SchemaModel schema = parser.parse(ddl, DialectType.GENERIC);

            ProjectConfig cfg = new ProjectConfig();
            cfg.setDialect(DialectType.GENERIC);
            cfg.setSeed(77L);
            cfg.setChunkCommitSize(5);

            TableConfig refCfg = new TableConfig();
            refCfg.setMode(TableMode.EXISTING_DB);
            cfg.getTables().put("APP.REF_STATUS", refCfg);

            TableConfig custCfg = new TableConfig();
            custCfg.setRows(10);
            cfg.getTables().put("APP.CUSTOMER", custCfg);

            TableConfig ordCfg = new TableConfig();
            ordCfg.setMinPerParent(2);
            ordCfg.setMaxPerParent(2);
            ordCfg.setParentTable("APP.CUSTOMER");
            cfg.getTables().put("APP.ORDERS", ordCfg);

            GenerationPlan plan = new DependencyPlanner().plan(schema, cfg);
            Path manifestPath;
            try (JdbcBatchExporter exporter = new JdbcBatchExporter(
                    conn, url, cfg, plan, JdbcBatchExporter.LoadMode.APPEND, false, tempDir)) {
                generator.generate(schema, cfg, exporter, tempDir, new JdbcExistingKeyProvider(conn, DialectType.GENERIC));
                manifestPath = exporter.manifestPath();
            }

            // 1 teammate customer + 10 synthetic = 11; 1 teammate order + 20 synthetic = 21
            assertThat(countRows(conn, "APP.CUSTOMER")).isEqualTo(11);
            assertThat(countRows(conn, "APP.ORDERS")).isEqualTo(21);

            // Surgical rollback deletes ONLY the 10 synthetic customers & 20 synthetic orders
            JdbcRunRollback.RollbackResult rb = new JdbcRunRollback().rollback(conn, manifestPath, 5);
            assertThat(rb.totalDeleted()).isEqualTo(30);
            assertThat(countRows(conn, "APP.CUSTOMER")).isEqualTo(1);
            assertThat(countRows(conn, "APP.ORDERS")).isEqualTo(1);
            assertThat(countRows(conn, "APP.REF_STATUS")).isEqualTo(2);
        }
    }

    @Test
    void exportsSeparateDialectSqlFilesPerDataSource(@TempDir Path tempDir) throws Exception {
        Path wsDir = Path.of("../examples/enterprise-multi-db");
        ProjectConfig cfg = new ProjectConfigLoader().load(wsDir.resolve("sdg-project.yaml"));
        java.util.Map<String, SchemaModel> byDs = new java.util.LinkedHashMap<>();
        for (DataSourceConfig ds : cfg.getDataSources()) {
            List<Path> paths = ds.getDdlFiles().stream().map(wsDir::resolve).toList();
            byDs.put(ds.getId(), parser.parseFiles(paths, ds.getDialect()));
        }
        SchemaModel schema = SchemaModel.merge(cfg.getDialect(), byDs);

        Path sqlDir = tempDir.resolve("sql");
        Path csvDir = tempDir.resolve("csv");
        try (CompositeRowSink composite = new CompositeRowSink(List.of(
                new SqlScriptExporter(sqlDir, cfg.getDialect(), schema.dataSourceDialects(), true, 1000),
                new CsvExporter(csvDir)
        ))) {
            generator.generate(schema, cfg, composite, wsDir, dev.sdg.core.generator.ExistingKeyProvider.EMPTY);
        }

        // Separate SQL files per data source with each data source's own SQL dialect quoting & identity syntax!
        assertThat(sqlDir.resolve("core-db2.sql")).exists();
        assertThat(sqlDir.resolve("claims-mssql.sql")).exists();
        String db2Sql = Files.readString(sqlDir.resolve("core-db2.sql"));
        String mssqlSql = Files.readString(sqlDir.resolve("claims-mssql.sql"));
        assertThat(db2Sql).contains("INSERT INTO \"CORE\".\"MEMBER\"");
        assertThat(mssqlSql).contains(
                "SET IDENTITY_INSERT [dbo].[Claim] ON;",
                "BEGIN TRANSACTION;",
                "INSERT INTO [dbo].[Claim]",
                "COMMIT TRANSACTION;",
                "SET IDENTITY_INSERT [dbo].[Claim] OFF;",
                "INSERT INTO [dbo].[ClaimNote]"
        );

        // CSV files cleanly grouped under per-datasource folders
        assertThat(csvDir.resolve("core-db2/CORE.MEMBER.csv")).exists();
        assertThat(csvDir.resolve("claims-mssql/dbo.Claim.csv")).exists();
    }

    private long countRows(Connection conn, String table) throws Exception {
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + table)) {
            rs.next();
            return rs.getLong(1);
        }
    }
}
