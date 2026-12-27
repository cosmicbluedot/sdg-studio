package dev.sdg.cli.cmd;

import dev.sdg.cli.CliContext;
import dev.sdg.cli.SdgCli;
import dev.sdg.core.config.DataSourceConfig;
import dev.sdg.core.config.MaskingConfig;
import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.ProjectConfigLoader;
import dev.sdg.core.config.SubsetConfig;
import dev.sdg.core.config.TableConfig;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.generator.DataMasker;
import dev.sdg.core.profiler.StatisticalProfile;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.schema.TableId;
import dev.sdg.exporters.BulkLoadMode;
import dev.sdg.exporters.BulkLoadReport;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;
import tools.jackson.databind.JsonNode;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.DriverManager;
import java.sql.DriverPropertyInfo;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;
import java.util.*;
import java.util.logging.Logger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CopyMaskAndProfileCommandTest {

    private static final String PG_USER = "sa";
    private static final String PG_PASS = "testpass";
    private static final String BRIDGE_PREFIX = "jdbc:db2://127.0.0.1:50000/h2cli_";
    private static Driver bridgeDriver;

    @BeforeAll
    static void registerBridgeDriver() throws Exception {
        bridgeDriver = new Driver() {
            @Override
            public boolean acceptsURL(String url) {
                return url != null && url.startsWith(BRIDGE_PREFIX);
            }

            @Override
            public Connection connect(String url, Properties info) throws SQLException {
                if (!acceptsURL(url)) return null;
                String dbName = url.substring(BRIDGE_PREFIX.length());
                int q = dbName.indexOf('?');
                if (q >= 0) dbName = dbName.substring(0, q);
                return DriverManager.getConnection("jdbc:h2:mem:h2cli_" + dbName + ";DB_CLOSE_DELAY=-1", PG_USER, PG_PASS);
            }

            @Override
            public DriverPropertyInfo[] getPropertyInfo(String url, Properties info) {
                return new DriverPropertyInfo[0];
            }

            @Override
            public int getMajorVersion() { return 1; }

            @Override
            public int getMinorVersion() { return 0; }

            @Override
            public boolean jdbcCompliant() { return false; }

            @Override
            public Logger getParentLogger() throws SQLFeatureNotSupportedException {
                throw new SQLFeatureNotSupportedException();
            }
        };
        DriverManager.registerDriver(bridgeDriver);
    }

    @AfterAll
    static void deregisterBridgeDriver() throws Exception {
        if (bridgeDriver != null) {
            DriverManager.deregisterDriver(bridgeDriver);
        }
    }

    private static final String APP_DDL = """
            CREATE TABLE "APP"."REF_STATUS" (
                "CODE" VARCHAR(20) PRIMARY KEY,
                "LABEL" VARCHAR(40) NOT NULL
            );
            CREATE TABLE "APP"."CUSTOMERS" (
                "ID" INT PRIMARY KEY,
                "FULL_NAME" VARCHAR(80) NOT NULL,
                "EMAIL" VARCHAR(100) NOT NULL,
                "STATUS" VARCHAR(20) NOT NULL,
                CONSTRAINT "FK_CUST_STATUS" FOREIGN KEY ("STATUS") REFERENCES "APP"."REF_STATUS" ("CODE")
            );
            CREATE TABLE "APP"."ORDERS" (
                "ORDER_ID" INT PRIMARY KEY,
                "CUSTOMER_ID" INT NOT NULL,
                "AMOUNT" DECIMAL(10, 2) NOT NULL,
                CONSTRAINT "FK_ORD_CUST" FOREIGN KEY ("CUSTOMER_ID") REFERENCES "APP"."CUSTOMERS" ("ID")
            );
            CREATE TABLE "APP"."AUDIT_LOG" (
                "LOG_ID" INT PRIMARY KEY,
                "NOTE" VARCHAR(80) NOT NULL
            );
            """;

    private record ExecResult(int exitCode, String stdout, String stderr) {}

    @Test
    void copyMaskCommandMasksTransfersSubsetsDryRunsAndValidatesErrorsAgainstLiveH2PgServer(
            @TempDir Path tempDir
    ) throws Exception {
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        String srcUrl = BRIDGE_PREFIX + "src_" + suffix;
        String tgtUrl = BRIDGE_PREFIX + "tgt_" + suffix;

        try {
            initAppDatabase(srcUrl, true);
            initAppDatabase(tgtUrl, false);

            Path wsDir = tempDir.resolve("ws");
            Files.createDirectories(wsDir);
            Files.writeString(wsDir.resolve("schema.sql"), APP_DDL);

            // Project with explicit masking policy
            ProjectConfig maskedCfg = new ProjectConfig();
            maskedCfg.setName("copymask-cli-test");
            maskedCfg.setDialect(DialectType.POSTGRESQL);
            maskedCfg.setDdlFiles(List.of("schema.sql"));
            MaskingConfig masking = new MaskingConfig();
            masking.setFkMode(MaskingConfig.FkHandlingMode.FK_COHERENT);
            masking.setSeed(77L);
            masking.setTables(Map.of(
                    "APP.CUSTOMERS", Map.of(
                            "FULL_NAME", DataMasker.MaskStrategy.FULL_NAME,
                            "EMAIL", DataMasker.MaskStrategy.EMAIL
                    )
            ));
            maskedCfg.setMasking(masking);
            Path maskedYaml = wsDir.resolve("masked-project.yaml");
            new ProjectConfigLoader().save(maskedCfg, maskedYaml);

            // 1. Live H2(src) -> H2(tgt) JDBC + SQL + CSV + JSON + NDJSON + bulk-scripts + --json
            Path outAll = tempDir.resolve("out-all");
            ExecResult fullRun = execCli(
                    "--json",
                    "copy-mask",
                    "-p", maskedYaml.toString(),
                    "--source-url", srcUrl,
                    "--source-user", PG_USER,
                    "--source-password", PG_PASS,
                    "--target-url", tgtUrl,
                    "--target-user", PG_USER,
                    "--target-password", PG_PASS,
                    "--format", "JDBC,SQL,CSV,JSON,NDJSON",
                    "--bulk-mode", "JDBC_BATCH",
                    "--bulk-scripts",
                    "--fk-mode", "FK_COHERENT",
                    "--max-rows", "50",
                    "--batch-size", "10",
                    "--parallelism", "2",
                    "--seed", "99",
                    "--mask-secret", "cli-test-secret",
                    "-o", outAll.toString()
            );
            assertThat(fullRun.exitCode()).as("stderr=%s", fullRun.stderr()).isZero();
            JsonNode summaryJson = CliContext.JSON.readTree(fullRun.stdout());
            assertThat(summaryJson.get("totalRowsCopied").asLong()).isEqualTo(11L);
            assertThat(summaryJson.get("totalValuesMasked").asLong()).isGreaterThanOrEqualTo(6L);
            assertThat(summaryJson.get("piiLeakChecksFailed").asLong()).isZero();

            // Verify masked rows landed in target DB without leaking original PII
            try (Connection tgtConn = DriverManager.getConnection(tgtUrl, PG_USER, PG_PASS);
                 Statement st = tgtConn.createStatement()) {
                assertThat(queryLong(st, "SELECT COUNT(*) FROM \"APP\".\"CUSTOMERS\"")).isEqualTo(3L);
                assertThat(queryLong(st, "SELECT COUNT(*) FROM \"APP\".\"ORDERS\"")).isEqualTo(4L);
                try (ResultSet rs = st.executeQuery("SELECT \"FULL_NAME\", \"EMAIL\" FROM \"APP\".\"CUSTOMERS\"")) {
                    while (rs.next()) {
                        assertThat(rs.getString(1)).doesNotContain("Real");
                        assertThat(rs.getString(2)).endsWith("@example.test").doesNotContain("corp.com");
                    }
                }
            }
            assertThat(outAll.resolve("sql/seed.sql")).exists();
            assertThat(outAll.resolve("csv/APP.CUSTOMERS.csv")).exists();
            assertThat(outAll.resolve("json/APP.CUSTOMERS.json")).exists();
            assertThat(outAll.resolve("ndjson/APP.CUSTOMERS.ndjson")).exists();
            assertThat(outAll.resolve("bulk-loaders")).exists();
            assertThat(outAll.resolve("manifests")).exists();

            // 2. Auto-detect masks (no masking: block in YAML) + plain-text output + --tables filter
            ProjectConfig bareCfg = new ProjectConfig();
            bareCfg.setName("bare-project");
            bareCfg.setDialect(DialectType.POSTGRESQL);
            bareCfg.setDdlFiles(List.of("schema.sql"));
            Path bareYaml = wsDir.resolve("bare-project.yaml");
            new ProjectConfigLoader().save(bareCfg, bareYaml);

            ExecResult autoMaskRun = execCli(
                    "--no-color",
                    "copy-mask",
                    "-p", bareYaml.toString(),
                    "--source-url", srcUrl,
                    "--source-user", PG_USER,
                    "--source-password", PG_PASS,
                    "--format", "SQL",
                    "--tables", "APP.CUSTOMERS,APP.ORDERS",
                    "-o", tempDir.resolve("out-auto").toString()
            );
            assertThat(autoMaskRun.exitCode()).as("stderr=%s", autoMaskRun.stderr()).isZero();
            assertThat(autoMaskRun.stdout()).contains("Copy & Mask complete");

            // 3. --subset-dry-run with CLI subset flags (plain text AND --json)
            ExecResult dryText = execCli(
                    "--no-color",
                    "copy-mask",
                    "-p", maskedYaml.toString(),
                    "--source-url", srcUrl,
                    "--source-user", PG_USER,
                    "--source-password", PG_PASS,
                    "--anchor-table", "APP.CUSTOMERS",
                    "--subset-mode", "ROW_COUNT",
                    "--subset-rows", "2",
                    "--subset-where", "\"STATUS\" = 'ACTIVE'",
                    "--full-copy-tables", "APP.REF_STATUS",
                    "--exclude-tables", "APP.AUDIT_LOG",
                    "--max-depth", "2",
                    "--max-children-per-parent", "5",
                    "--subset-dry-run"
            );
            assertThat(dryText.exitCode()).as("stderr=%s", dryText.stderr()).isZero();
            assertThat(dryText.stdout()).contains("Smart Subset Estimate").contains("APP.CUSTOMERS");

            ExecResult dryJson = execCli(
                    "--json",
                    "copy-mask",
                    "-p", maskedYaml.toString(),
                    "--source-url", srcUrl,
                    "--source-user", PG_USER,
                    "--source-password", PG_PASS,
                    "--anchor-table", "APP.CUSTOMERS",
                    "--subset-mode", "PERCENT",
                    "--subset-percent", "50",
                    "--no-downward",
                    "--no-upward",
                    "--subset-dry-run"
            );
            assertThat(dryJson.exitCode()).as("stderr=%s", dryJson.stderr()).isZero();
            JsonNode estNode = CliContext.JSON.readTree(dryJson.stdout());
            assertThat(estNode.get("anchorTable").asString()).isEqualTo("APP.CUSTOMERS");

            // 4. YAML-configured masking.subset without CLI overrides (exercises copySubset + default seed injection)
            SubsetConfig yamlSubset = new SubsetConfig();
            yamlSubset.setEnabled(true);
            yamlSubset.setAnchorTable("APP.CUSTOMERS");
            yamlSubset.setMode(SubsetConfig.SampleMode.WHERE_ONLY);
            yamlSubset.setWhereClause("\"STATUS\" = 'ACTIVE'");
            yamlSubset.setFullCopyTables(List.of("APP.REF_STATUS"));
            yamlSubset.setExcludedTables(List.of("APP.AUDIT_LOG"));
            maskedCfg.getMasking().setSubset(yamlSubset);
            Path subsetYaml = wsDir.resolve("subset-project.yaml");
            new ProjectConfigLoader().save(maskedCfg, subsetYaml);

            ExecResult yamlSubsetRun = execCli(
                    "--no-color",
                    "copy-mask",
                    "-p", subsetYaml.toString(),
                    "--source-url", srcUrl,
                    "--source-user", PG_USER,
                    "--source-password", PG_PASS,
                    "--format", "CSV",
                    "-o", tempDir.resolve("out-subset").toString()
            );
            assertThat(yamlSubsetRun.exitCode()).as("stderr=%s", yamlSubsetRun.stderr()).isZero();
            assertThat(tempDir.resolve("out-subset/csv/APP.CUSTOMERS.csv")).exists();

            // 5. Validation & safety error paths
            // 5a. Same source and target URL rejected without --allow-same-db
            ExecResult sameDbErr = execCli(
                    "copy-mask",
                    "-p", maskedYaml.toString(),
                    "--source-url", srcUrl,
                    "--target-url", srcUrl,
                    "--format", "JDBC"
            );
            assertThat(sameDbErr.exitCode()).isNotZero();

            // 5b. Disallowed JDBC scheme rejected by JdbcSecurityValidator
            ExecResult badUrlErr = execCli(
                    "copy-mask",
                    "-p", maskedYaml.toString(),
                    "--source-url", "jdbc:h2:mem:disallowed"
            );
            assertThat(badUrlErr.exitCode()).isNotZero();

            // 5c. Missing required arguments -> Picocli usage exit code 2
            ExecResult missingArgs = execCli("copy-mask", "-p", maskedYaml.toString());
            assertThat(missingArgs.exitCode()).isEqualTo(2);

            // 5d. --subset-dry-run without --anchor-table (and no YAML subset) -> error
            ExecResult missingAnchor = execCli(
                    "copy-mask",
                    "-p", bareYaml.toString(),
                    "--source-url", srcUrl,
                    "--subset-dry-run"
            );
            assertThat(missingAnchor.exitCode()).isNotZero();

            // 5e. DISABLE_TARGET_FKS on PostgreSQL wire H2 exercises TargetFkManager suspend + finally cleanup
            ExecResult disableFksErr = execCli(
                    "copy-mask",
                    "-p", maskedYaml.toString(),
                    "--source-url", srcUrl,
                    "--source-user", PG_USER,
                    "--source-password", PG_PASS,
                    "--target-url", tgtUrl,
                    "--target-user", PG_USER,
                    "--target-password", PG_PASS,
                    "--format", "JDBC",
                    "--bulk-mode", "JDBC_BATCH",
                    "--fk-mode", "DISABLE_TARGET_FKS",
                    "-o", tempDir.resolve("out-disable-fks").toString()
            );
            assertThat(disableFksErr.exitCode()).isNotZero();
        } finally {
            // In-memory H2 DBs are isolated per unique suffix
        }
    }

    @Test
    void profileAndApplyProfileCommandsProduceZeroPiiJsonAndUpdatedProjectYaml(@TempDir Path tempDir) throws Exception {
        Path ddlFile = tempDir.resolve("schema.sql");
        Files.writeString(ddlFile, """
                CREATE TABLE CUSTOMERS (
                    ID INT PRIMARY KEY,
                    EMAIL VARCHAR(100) NOT NULL,
                    STATUS VARCHAR(20) NOT NULL,
                    SCORE INT NOT NULL
                );
                CREATE TABLE ORDERS (
                    ORDER_ID INT PRIMARY KEY,
                    CUSTOMER_ID INT NOT NULL REFERENCES CUSTOMERS (ID),
                    AMOUNT DECIMAL(10, 2) NOT NULL
                );
                """);

        Path customersCsv = tempDir.resolve("customers_export.csv");
        Files.writeString(customersCsv, """
                ID,EMAIL,STATUS,SCORE
                1,alice@example.com,ACTIVE,720
                2,bob@example.com,ACTIVE,690
                3,carol@example.com,ACTIVE,750
                4,dave@example.com,ACTIVE,710
                5,erin@example.com,CLOSED,610
                6,frank@example.com,CLOSED,640
                """);

        Path ordersCsv = tempDir.resolve("orders.csv");
        Files.writeString(ordersCsv, """
                ORDER_ID,CUSTOMER_ID,AMOUNT
                101,1,49.99
                102,1,120.50
                103,2,19.00
                104,3,250.00
                105,4,89.75
                """);

        Path profileJson = tempDir.resolve("out/profile.json");
        Path profiledYaml = tempDir.resolve("out/profiled-project.yaml");

        // 1. profile with --csv table=file AND bare csv path, --ddl, --out-profile, -o yaml, --epsilon, --k-anonymity, --apply-masking, --json
        ExecResult res = execCli(
                "--json",
                "profile",
                "--csv", "CUSTOMERS=" + customersCsv,
                "--csv", ordersCsv.toString(),
                "-d", ddlFile.toString(),
                "--out-profile", profileJson.toString(),
                "-o", profiledYaml.toString(),
                "--epsilon", "2.0",
                "--k-anonymity", "2",
                "--max-rows", "500",
                "--seed", "123",
                "--apply-masking",
                "--overwrite"
        );
        assertThat(res.exitCode()).as("stderr=%s", res.stderr()).isZero();
        assertThat(profileJson).exists();
        assertThat(profiledYaml).exists();

        JsonNode jsonOut = CliContext.JSON.readTree(res.stdout());
        assertThat(jsonOut.get("tables").asInt()).isEqualTo(2);
        assertThat(jsonOut.get("piiFindings").asInt()).isGreaterThanOrEqualTo(1);
        assertThat(jsonOut.get("profilePath").asString()).contains("profile.json");
        assertThat(jsonOut.get("yamlPath").asString()).contains("profiled-project.yaml");

        StatisticalProfile loadedProfile = StatisticalProfile.fromJson(Files.readString(profileJson));
        assertThat(loadedProfile.tables()).hasSize(2);
        assertThat(loadedProfile.privacy().differentialPrivacyEnabled()).isTrue();

        // 2. profile writing directly to -o *.json (outputIsJson branch) + --no-pii + plain text output
        Path directJson = tempDir.resolve("direct-profile.json");
        ExecResult resDirectJson = execCli(
                "--no-color",
                "profile",
                "--csv", ordersCsv.toString(),
                "-o", directJson.toString(),
                "--no-pii"
        );
        assertThat(resDirectJson.exitCode()).as("stderr=%s", resDirectJson.stderr()).isZero();
        assertThat(directJson).exists();
        assertThat(resDirectJson.stdout()).contains("Wrote zero-PII profile");

        // 3. profile updating an EXISTING YAML file (-o profiledYaml) in plain text mode
        ExecResult resExistingYaml = execCli(
                "--no-color",
                "profile",
                "--csv", "CUSTOMERS=" + customersCsv,
                "-d", ddlFile.toString(),
                "-o", profiledYaml.toString(),
                "--overwrite"
        );
        assertThat(resExistingYaml.exitCode()).as("stderr=%s", resExistingYaml.stderr()).isZero();
        assertThat(resExistingYaml.stdout()).contains("Saved profiled project configuration");

        // 4. apply-profile (both plain text and --json)
        ProjectConfig baseCfg = new ProjectConfig();
        baseCfg.setName("apply-profile-proj");
        baseCfg.setDialect(DialectType.GENERIC);
        baseCfg.setDdlFiles(List.of("schema.sql"));
        Path baseYaml = tempDir.resolve("base-project.yaml");
        new ProjectConfigLoader().save(baseCfg, baseYaml);

        Path appliedYaml = tempDir.resolve("applied-project.yaml");
        ExecResult applyText = execCli(
                "--no-color",
                "apply-profile",
                "-p", baseYaml.toString(),
                "--profile", profileJson.toString(),
                "-o", appliedYaml.toString(),
                "--apply-masking",
                "--overwrite"
        );
        assertThat(applyText.exitCode()).as("stderr=%s", applyText.stderr()).isZero();
        assertThat(applyText.stdout()).contains("Applied profile.json");
        assertThat(appliedYaml).exists();

        ExecResult applyJson = execCli(
                "--json",
                "apply-profile",
                "-p", baseYaml.toString(),
                "--profile", profileJson.toString(),
                "-o", appliedYaml.toString(),
                "--overwrite"
        );
        assertThat(applyJson.exitCode()).as("stderr=%s", applyJson.stderr()).isZero();
        assertThat(CliContext.JSON.readTree(applyJson.stdout()).has("countsByKind")).isTrue();

        // 5. Validation error paths on profile command
        assertThat(execCli("profile", "-o", directJson.toString()).exitCode()).isNotZero();
        assertThat(execCli("profile", "--csv", ordersCsv.toString()).exitCode()).isNotZero();
        assertThat(execCli("profile", "--jdbc-url", "jdbc:h2:mem:blocked", "-o", directJson.toString()).exitCode())
                .isNotZero();
    }

    @Test
    void generateCommandCoversLiveJdbcLoadJsonBulkScriptsSeedAndAssertionFailure(@TempDir Path tempDir) throws Exception {
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        String genUrl = BRIDGE_PREFIX + "gen_" + suffix;

        try {
            initAppDatabase(genUrl, false);

            Path wsDir = tempDir.resolve("gen-ws");
            Files.createDirectories(wsDir);
            Files.writeString(wsDir.resolve("schema.sql"), APP_DDL);

            ProjectConfig cfg = new ProjectConfig();
            cfg.setName("gen-cli-test");
            cfg.setDialect(DialectType.POSTGRESQL);
            cfg.setSeed(42L);
            cfg.setDefaultRows(5);
            cfg.setDdlFiles(List.of("schema.sql"));

            TableConfig refCfg = new TableConfig();
            refCfg.setRows(3);
            cfg.getTables().put("APP.REF_STATUS", refCfg);

            TableConfig custCfg = new TableConfig();
            custCfg.setRows(6);
            cfg.getTables().put("APP.CUSTOMERS", custCfg);

            TableConfig ordCfg = new TableConfig();
            ordCfg.setRows(8);
            cfg.getTables().put("APP.ORDERS", ordCfg);

            TableConfig logCfg = new TableConfig();
            logCfg.setRows(2);
            cfg.getTables().put("APP.AUDIT_LOG", logCfg);

            Path projectYaml = wsDir.resolve("sdg-project.yaml");
            new ProjectConfigLoader().save(cfg, projectYaml);

            // 1. Live JDBC + SQL + CSV + JSON + NDJSON + --bulk-scripts + --seed + --json + reports
            Path outDir = tempDir.resolve("gen-out");
            Path manifestDir = tempDir.resolve("gen-manifests");
            Path reportJson = tempDir.resolve("gen-report.json");
            Path reportMd = tempDir.resolve("gen-report.md");

            ExecResult jsonGen = execCli(
                    "--json",
                    "generate",
                    "-p", projectYaml.toString(),
                    "-f", "JDBC,SQL,CSV,JSON,NDJSON",
                    "--jdbc-url", genUrl,
                    "--user", PG_USER,
                    "--password", PG_PASS,
                    "--bulk-mode", "JDBC_BATCH",
                    "--bulk-scripts",
                    "--seed", "1234",
                    "--manifest-dir", manifestDir.toString(),
                    "-o", outDir.toString(),
                    "--report-json", reportJson.toString(),
                    "--report-md", reportMd.toString()
            );
            assertThat(jsonGen.exitCode()).as("stderr=%s", jsonGen.stderr()).isZero();
            JsonNode outNode = CliContext.JSON.readTree(jsonGen.stdout());
            assertThat(outNode.get("rowsGenerated").asLong()).isEqualTo(19L);
            assertThat(outNode.get("seed").asLong()).isEqualTo(1234L);
            assertThat(outNode.get("allAssertionsPassed").asBoolean()).isTrue();
            assertThat(outNode.get("manifestPath").asString()).endsWith(".manifest.jsonl.gz");
            assertThat(outNode.has("bulkLoadReport")).isTrue();
            assertThat(outDir.resolve("json/APP.CUSTOMERS.json")).exists();
            assertThat(outDir.resolve("bulk-loaders")).exists();
            assertThat(reportJson).exists();
            assertThat(reportMd).exists();

            try (Connection conn = DriverManager.getConnection(genUrl, PG_USER, PG_PASS);
                 Statement st = conn.createStatement()) {
                assertThat(queryLong(st, "SELECT COUNT(*) FROM \"APP\".\"CUSTOMERS\"")).isEqualTo(6L);
                assertThat(queryLong(st, "SELECT COUNT(*) FROM \"APP\".\"ORDERS\"")).isEqualTo(8L);
            }

            // 2. Plain-text CLEAN_AND_LOAD run (exercises printBulkLoadSummary & rollback manifest line)
            ExecResult textGen = execCli(
                    "--no-color",
                    "generate",
                    "-p", projectYaml.toString(),
                    "-f", "JDBC",
                    "--load-mode", "CLEAN_AND_LOAD",
                    "--bulk-mode", "JDBC_BATCH",
                    "--jdbc-url", genUrl,
                    "--user", PG_USER,
                    "--password", PG_PASS,
                    "--manifest-dir", manifestDir.toString()
            );
            assertThat(textGen.exitCode()).as("stderr=%s", textGen.stderr()).isZero();
            assertThat(textGen.stdout()).contains("Bulk load").contains("Generated 19 rows").contains("Rollback manifest:");

            // 3. Quality-gate assertion failure -> exit code 2 and stderr failure summary
            ProjectConfig.AssertionConfig impossible = new ProjectConfig.AssertionConfig();
            impossible.setName("must-have-many-customers");
            impossible.setTable("APP.CUSTOMERS");
            impossible.setMinRows(99_999L);
            cfg.setAssertions(List.of(impossible));
            Path failYaml = wsDir.resolve("fail-assert.yaml");
            new ProjectConfigLoader().save(cfg, failYaml);

            ExecResult failedGate = execCli(
                    "--no-color",
                    "generate",
                    "-p", failYaml.toString(),
                    "-f", "CSV",
                    "-o", tempDir.resolve("gen-fail").toString()
            );
            assertThat(failedGate.exitCode()).isEqualTo(2);
            assertThat(failedGate.stderr()).contains("Quality-gate assertions FAILED").contains("[FAIL]");

            // 4. --format JDBC without --jdbc-url -> error
            ExecResult missingJdbc = execCli(
                    "generate",
                    "-p", projectYaml.toString(),
                    "-f", "JDBC"
            );
            assertThat(missingJdbc.exitCode()).isNotZero();
        } finally {
            // In-memory H2 DBs are isolated per unique suffix
        }
    }

    @Test
    void cliContextHelpersCoverFormattingBulkSummaryProgressSinkDotEnvAndSchemaLoading(@TempDir Path tempDir) throws Exception {
        CliContext ctx = new CliContext();
        ctx.noColor = true;
        assertThat(ctx.colorEnabled()).isFalse();
        assertThat(ctx.bold("b")).isEqualTo("b");
        assertThat(ctx.dim("d")).isEqualTo("d");
        assertThat(ctx.okTag("ok")).isEqualTo("ok");
        assertThat(ctx.warnTag("w")).isEqualTo("w");
        assertThat(ctx.errTag("e")).isEqualTo("e");
        assertThat(ctx.accent("a")).isEqualTo("a");
        assertThat(ctx.cyan("c")).isEqualTo("c");

        ctx.noColor = false;
        ctx.json = true;
        assertThat(ctx.colorEnabled()).isFalse();
        assertThat(ctx.progressSink(100)).isNull();

        ctx.json = false;
        ctx.quiet = true;
        assertThat(ctx.colorEnabled()).isFalse();
        assertThat(ctx.progressSink(100)).isNull();

        ctx.quiet = false;
        assertThat(ctx.progressSink(0)).isNull();

        // printBulkLoadSummary: null, empty, quiet/json suppressed, and active with/without fallbackReason
        BulkLoadReport emptyReport = BulkLoadReport.fromEntries(BulkLoadMode.AUTO, List.of(), 0L);
        BulkLoadReport richReport = BulkLoadReport.fromEntries(BulkLoadMode.AUTO, List.of(
                BulkLoadReport.TableLoadStats.of("APP.CUSTOMERS", BulkLoadReport.LOADER_JDBC_BATCH, 100, 20, null),
                BulkLoadReport.TableLoadStats.of("APP.ORDERS", BulkLoadReport.LOADER_JDBC_BATCH, 50, 10, "Fallback to JDBC")
        ), 30L);

        String bulkOut = captureStdout(() -> {
            ctx.printBulkLoadSummary(null);
            ctx.printBulkLoadSummary(emptyReport);
            ctx.quiet = true;
            ctx.printBulkLoadSummary(richReport);
            ctx.quiet = false;
            ctx.json = true;
            ctx.printBulkLoadSummary(richReport);
            ctx.info("suppressed-in-json");
            ctx.error("suppressed-err-in-json");
            ctx.json = false;
            ctx.printBulkLoadSummary(richReport);
        });
        assertThat(bulkOut)
                .contains("Bulk load")
                .contains("APP.CUSTOMERS")
                .contains("APP.ORDERS")
                .contains("Fallback to JDBC")
                .doesNotContain("suppressed-in-json");

        // resolveEnvOrDotEnv
        Files.writeString(tempDir.resolve(".env"), "CLI_CTX_TOKEN=abc123\n");
        assertThat(CliContext.resolveEnvOrDotEnv("CLI_CTX_TOKEN", tempDir)).isEqualTo("abc123");

        // loadSchema: explicit DDL, single-source project, multi-datasource project (with empty DS), and missing source error
        Path ddlA = tempDir.resolve("a.sql");
        Files.writeString(ddlA, "CREATE TABLE T_A (ID INT PRIMARY KEY);");
        SchemaModel fromDdl = CliContext.loadSchema(null, List.of(ddlA), DialectType.GENERIC, null, null, null, null, null);
        assertThat(fromDdl.allTables()).extracting(TableDef::id).containsExactly(TableId.of("T_A"));

        ProjectConfig singleCfg = new ProjectConfig();
        singleCfg.setDialect(DialectType.GENERIC);
        singleCfg.setDdlFiles(List.of("a.sql"));
        Path singleYaml = tempDir.resolve("single.yaml");
        new ProjectConfigLoader().save(singleCfg, singleYaml);
        SchemaModel fromSingle = CliContext.loadSchema(singleYaml, null, null, null, null, null, null, null);
        assertThat(fromSingle.allTables()).extracting(TableDef::id).containsExactly(TableId.of("T_A"));

        DataSourceConfig ds1 = new DataSourceConfig();
        ds1.setId("ds1");
        ds1.setDialect(DialectType.GENERIC);
        ds1.setDdlFiles(List.of("a.sql"));
        DataSourceConfig ds2 = new DataSourceConfig();
        ds2.setId("ds2");
        ds2.setDialect(DialectType.POSTGRESQL);
        ds2.setDdlFiles(List.of());
        ProjectConfig multiCfg = new ProjectConfig();
        multiCfg.setDialect(DialectType.GENERIC);
        multiCfg.setDataSources(List.of(ds1, ds2));
        Path multiYaml = tempDir.resolve("multi.yaml");
        new ProjectConfigLoader().save(multiCfg, multiYaml);

        SchemaModel fromMulti = CliContext.loadSchema(multiYaml, null, null, null, null, null, null, null);
        assertThat(fromMulti.allTables()).extracting(TableDef::id).containsExactly(TableId.of("ds1", null, "T_A"));

        assertThatThrownBy(() -> CliContext.loadSchema(null, null, null, null, null, null, null, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Specify either --ddl");
    }

    private static void initAppDatabase(String pgJdbcUrl, boolean seedData) throws Exception {
        try (Connection conn = DriverManager.getConnection(pgJdbcUrl, PG_USER, PG_PASS);
             Statement st = conn.createStatement()) {
            st.execute("CREATE SCHEMA \"APP\"");
            for (String stmt : APP_DDL.split(";")) {
                String trimmed = stmt.trim();
                if (!trimmed.isEmpty()) {
                    st.execute(trimmed);
                }
            }
            if (seedData) {
                st.execute("INSERT INTO \"APP\".\"REF_STATUS\" VALUES ('ACTIVE', 'Active'), ('CLOSED', 'Closed')");
                st.execute("INSERT INTO \"APP\".\"CUSTOMERS\" VALUES (1, 'Alice Real', 'alice@corp.com', 'ACTIVE')");
                st.execute("INSERT INTO \"APP\".\"CUSTOMERS\" VALUES (2, 'Bob Real', 'bob@corp.com', 'ACTIVE')");
                st.execute("INSERT INTO \"APP\".\"CUSTOMERS\" VALUES (3, 'Carol Real', 'carol@corp.com', 'CLOSED')");
                st.execute("INSERT INTO \"APP\".\"ORDERS\" VALUES (101, 1, 50.00)");
                st.execute("INSERT INTO \"APP\".\"ORDERS\" VALUES (102, 1, 75.50)");
                st.execute("INSERT INTO \"APP\".\"ORDERS\" VALUES (103, 2, 120.00)");
                st.execute("INSERT INTO \"APP\".\"ORDERS\" VALUES (104, 3, 15.00)");
                st.execute("INSERT INTO \"APP\".\"AUDIT_LOG\" VALUES (1, 'seed-entry-1'), (2, 'seed-entry-2')");
            }
        }
    }

    private static long queryLong(Statement st, String sql) throws Exception {
        try (ResultSet rs = st.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private static ExecResult execCli(String... args) {
        PrintStream origOut = System.out;
        PrintStream origErr = System.err;
        ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
        ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
        StringWriter picoOut = new StringWriter();
        StringWriter picoErr = new StringWriter();
        System.setOut(new PrintStream(outBuf, true, StandardCharsets.UTF_8));
        System.setErr(new PrintStream(errBuf, true, StandardCharsets.UTF_8));
        int exitCode;
        try {
            CommandLine cli = new CommandLine(new SdgCli());
            cli.setOut(new PrintWriter(picoOut, true));
            cli.setErr(new PrintWriter(picoErr, true));
            exitCode = cli.execute(args);
        } finally {
            System.setOut(origOut);
            System.setErr(origErr);
        }
        String stdout = outBuf.toString(StandardCharsets.UTF_8) + picoOut;
        String stderr = errBuf.toString(StandardCharsets.UTF_8) + picoErr;
        return new ExecResult(exitCode, stdout, stderr);
    }

    @Test
    void copyMaskExercisesV10CheckpointIncrementalAndOutOfCoreSubsetFlags(@TempDir Path tempDir) throws Exception {
        String dbId = UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        String srcUrl = BRIDGE_PREFIX + "v10_" + dbId;
        String ddl = "CREATE TABLE USERS (ID INT PRIMARY KEY, UPDATED_AT TIMESTAMP NOT NULL, EMAIL VARCHAR(80));";
        try (Connection c = DriverManager.getConnection(srcUrl, PG_USER, PG_PASS); Statement st = c.createStatement()) {
            st.execute(ddl);
            st.execute("INSERT INTO USERS VALUES (1, TIMESTAMP '2026-01-01 00:00:00', 'a@example.com')");
            st.execute("INSERT INTO USERS VALUES (2, TIMESTAMP '2026-02-01 00:00:00', 'b@example.com')");
        }
        Files.writeString(tempDir.resolve("schema.sql"), ddl);
        ProjectConfig cfg = new ProjectConfig();
        cfg.setName("cm-v10-cli");
        cfg.setDialect(DialectType.POSTGRESQL);
        cfg.setDdlFiles(List.of("schema.sql"));
        Path proj = tempDir.resolve("sdg-project.yaml");
        new ProjectConfigLoader().save(cfg, proj);

        Path cpDir = tempDir.resolve("cpdir");
        Path outDir = tempDir.resolve("out");
        ExecResult dryRes = execCli(
                "copy-mask",
                "-p", proj.toString(),
                "--source-url", srcUrl,
                "--source-user", PG_USER,
                "--source-password", PG_PASS,
                "--anchor-table", "USERS",
                "--subset-mode", "PERCENT",
                "--subset-percent", "100",
                "--execution-mode", "OUT_OF_CORE",
                "--subset-dry-run"
        );
        assertThat(dryRes.exitCode()).as("stderr=%s", dryRes.stderr()).isZero();
        assertThat(dryRes.stdout()).contains("Smart Subset Estimate");

        ExecResult res = execCli(
                "--json",
                "copy-mask",
                "-p", proj.toString(),
                "--source-url", srcUrl,
                "--source-user", PG_USER,
                "--source-password", PG_PASS,
                "-f", "CSV",
                "-o", outDir.toString(),
                "--checkpoint-dir", cpDir.toString(),
                "--incremental-column", "UPDATED_AT",
                "--since", "2026-01-15T00:00:00",
                "--query-timeout-seconds", "30",
                "--anchor-table", "USERS",
                "--subset-mode", "PERCENT",
                "--subset-percent", "100",
                "--execution-mode", "OUT_OF_CORE"
        );
        assertThat(res.exitCode()).as("stderr=%s", res.stderr()).isZero();
        assertThat(Files.isDirectory(cpDir)).isTrue();

        // --resume without --resume-run-id on empty checkpointDir must fail fast instead of silent FRESH_COPY
        Path emptyCp = tempDir.resolve("empty_cp");
        ExecResult missingResume = execCli(
                "copy-mask",
                "-p", proj.toString(),
                "--source-url", srcUrl,
                "--source-user", PG_USER,
                "--source-password", PG_PASS,
                "--checkpoint-dir", emptyCp.toString(),
                "--resume"
        );
        assertThat(missingResume.exitCode()).isNotZero();
        assertThat(missingResume.stderr()).contains("no checkpoint ledger");

        // Save IN_PROGRESS checkpoint in latestCpDir and run --resume WITHOUT --resume-run-id
        Path latestCp = tempDir.resolve("latest_cp");
        var cpStore = new dev.sdg.exporters.copymask.FileCheckpointStore(latestCp);
        var schema = dev.sdg.cli.CliContext.loadSchema(
                proj, null, dev.sdg.core.dialect.DialectRegistry.detectFromJdbcUrl(srcUrl), null, null, null, null, null);
        String fp = dev.sdg.exporters.copymask.CopyMaskCheckpointStore.computeSchemaFingerprint(
                schema.findTable("USERS").orElseThrow());
        cpStore.save(new dev.sdg.exporters.copymask.CopyMaskCheckpointStore.TableCheckpoint(
                "cm-prior-run", "USERS", dev.sdg.exporters.copymask.CopyMaskCheckpointStore.TableStatus.IN_PROGRESS,
                "[\"1\"]", null, 1L, fp, java.time.Instant.now()));

        Path resumedOut = tempDir.resolve("resumed_out");
        ExecResult resumedRes = execCli(
                "--json",
                "copy-mask",
                "-p", proj.toString(),
                "--source-url", srcUrl,
                "--source-user", PG_USER,
                "--source-password", PG_PASS,
                "-f", "CSV",
                "-o", resumedOut.toString(),
                "--checkpoint-dir", latestCp.toString(),
                "--resume"
        );
        assertThat(resumedRes.exitCode()).as("stderr=%s", resumedRes.stderr()).isZero();
        assertThat(Files.readAllLines(resumedOut.resolve("csv").resolve("USERS.csv")))
                .hasSize(2) // header + ID=2 only (ID=1 skipped by resumed cursor)
                .noneMatch(line -> line.startsWith("1,"));
    }

    private static String captureStdout(Runnable action) {
        PrintStream origOut = System.out;
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        System.setOut(new PrintStream(buf, true, StandardCharsets.UTF_8));
        try {
            action.run();
        } finally {
            System.setOut(origOut);
        }
        return buf.toString(StandardCharsets.UTF_8);
    }
}
