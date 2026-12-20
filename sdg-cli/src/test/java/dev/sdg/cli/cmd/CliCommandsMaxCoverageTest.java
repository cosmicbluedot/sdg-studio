package dev.sdg.cli.cmd;

import com.sun.net.httpserver.HttpServer;
import dev.sdg.cli.CliContext;
import dev.sdg.cli.SdgCli;
import dev.sdg.cli.SecretResolver;
import dev.sdg.core.config.ColumnRuleConfig;
import dev.sdg.core.config.GeneratorType;
import dev.sdg.core.config.ParentCardinalityRuleConfig;
import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.ProjectConfigLoader;
import dev.sdg.core.config.TableConfig;
import dev.sdg.core.config.TableMode;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.generator.GeneratedRow;
import dev.sdg.core.generator.RowSink;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.LogicalType;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.schema.TableId;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;
import tools.jackson.databind.JsonNode;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.reflect.Constructor;
import java.net.InetSocketAddress;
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
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.logging.Logger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CliCommandsMaxCoverageTest {

    private static final String DB_USER = "sa";
    private static final String DB_PASS = "testpass";
    private static final String BRIDGE_PREFIX = "jdbc:db2://127.0.0.1:50000/h2insp_";
    private static Driver bridgeDriver;

    private record ExecResult(int exitCode, String stdout, String stderr) {}

    @BeforeAll
    static void registerH2InspectBridgeDriver() throws Exception {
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
                return DriverManager.getConnection(
                        "jdbc:h2:mem:h2insp_" + dbName + ";DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE",
                        DB_USER, DB_PASS);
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
    static void deregisterH2InspectBridgeDriver() throws Exception {
        if (bridgeDriver != null) {
            DriverManager.deregisterDriver(bridgeDriver);
        }
    }

    // -------------------------------------------------------------------------
    // 1. BenchmarkCommand: text + --json, all formats, warmup/iterations,
    //    FPE ops (on & 0), live JDBC bulk comparison, markdown, unsupported format
    // -------------------------------------------------------------------------

    @Test
    void benchmarkCommandCoversTextJsonAllFormatsWarmupFpeLiveJdbcAndErrors(@TempDir Path tempDir) throws Exception {
        String benchUrl = BRIDGE_PREFIX + "bench_" + shortId();
        Path mdOut = tempDir.resolve("nested/bench-report.md");

        // 1. Text mode covering SQL, NDJSON, JSON, PARQUET, empty format token, warmup=1, iterations=2, FPE, and live JDBC
        ExecResult textRun = execCli(
                "--no-color",
                "benchmark",
                "--rows", "200",
                "--formats", "SQL,,NDJSON,JSON,PARQUET",
                "--warmup", "1",
                "--iterations", "2",
                "--fpe-ops", "40",
                "--jdbc-url", benchUrl,
                "--user", DB_USER,
                "--password", DB_PASS,
                "--jdbc-rows", "200",
                "--markdown", mdOut.toString()
        );
        assertThat(textRun.exitCode()).as("stderr=%s", textRun.stderr()).isZero();
        assertThat(textRun.stdout())
                .contains("SQL")
                .contains("NDJSON")
                .contains("JSON")
                .contains("PARQUET")
                .contains("FPE_CREDIT_CARD")
                .contains("JDBC JDBC_BATCH")
                .contains("JDBC AUTO")
                .contains("Wrote Markdown benchmark report");
        assertThat(mdOut).exists();
        assertThat(Files.readString(mdOut, StandardCharsets.UTF_8))
                .contains("Live Database Ingestion")
                .contains("JDBC_BATCH")
                .contains("PARQUET");

        // 2. --json mode with --fpe-ops 0 and live JDBC comparison
        ExecResult jsonRun = execCli(
                "--json",
                "benchmark",
                "--rows", "200",
                "--formats", "IN_MEMORY",
                "--warmup", "0",
                "--iterations", "1",
                "--fpe-ops", "0",
                "--jdbc-url", benchUrl,
                "--user", DB_USER,
                "--password", DB_PASS,
                "--jdbc-rows", "200"
        );
        assertThat(jsonRun.exitCode()).as("stderr=%s", jsonRun.stderr()).isZero();
        JsonNode root = CliContext.JSON.readTree(jsonRun.stdout());
        assertThat(root.get("fpe")).isEmpty();
        assertThat(root.get("jdbcBulkLoad")).hasSize(2);

        // 3. Unsupported format fails cleanly
        ExecResult badFmt = execCli(
                "benchmark",
                "--rows", "200",
                "--formats", "UNKNOWN_FMT",
                "--warmup", "0",
                "--iterations", "1",
                "--fpe-ops", "0"
        );
        assertThat(badFmt.exitCode()).isNotZero();
    }

    // -------------------------------------------------------------------------
    // 2. DiffCommand: no drift, breaking & non-breaking drift, impacted rules,
    //    text + --json, --fail-on-breaking exit 2, and live DB comparison
    // -------------------------------------------------------------------------

    @Test
    void diffCommandCoversNoDriftBreakingAndNonBreakingTextJsonImpactsAndLiveDb(@TempDir Path tempDir) throws Exception {
        Path baseDdl = tempDir.resolve("base.sql");
        Path curDdl = tempDir.resolve("current.sql");
        Path nonBreakingDdl = tempDir.resolve("nonbreaking.sql");

        Files.writeString(baseDdl, """
                CREATE TABLE customers (
                    id INT PRIMARY KEY,
                    code VARCHAR(20) NOT NULL,
                    nickname VARCHAR(50),
                    legacy_col VARCHAR(20),
                    status VARCHAR(16) NOT NULL CHECK (status IN ('ACTIVE', 'CLOSED'))
                );
                CREATE TABLE obsolete_tbl (
                    id INT PRIMARY KEY
                );
                """, StandardCharsets.UTF_8);

        Files.writeString(nonBreakingDdl, """
                CREATE TABLE customers (
                    id INT PRIMARY KEY,
                    code VARCHAR(40) NOT NULL,
                    nickname VARCHAR(50),
                    legacy_col VARCHAR(20),
                    status VARCHAR(16) NOT NULL CHECK (status IN ('ACTIVE', 'CLOSED')),
                    optional_note VARCHAR(80)
                );
                CREATE TABLE obsolete_tbl (
                    id INT PRIMARY KEY
                );
                CREATE TABLE brand_new_tbl (
                    id INT PRIMARY KEY
                );
                """, StandardCharsets.UTF_8);

        Files.writeString(curDdl, """
                CREATE TABLE customers (
                    id INT PRIMARY KEY,
                    code VARCHAR(10) NOT NULL,
                    nickname VARCHAR(50) NOT NULL,
                    status VARCHAR(16) NOT NULL CHECK (status IN ('ACTIVE', 'SUSPENDED')),
                    extra_col VARCHAR(30)
                );
                CREATE TABLE added_tbl (
                    id INT PRIMARY KEY,
                    cust_id INT NOT NULL REFERENCES customers(id)
                );
                """, StandardCharsets.UTF_8);

        ProjectConfig cfg = new ProjectConfig();
        cfg.setName("diff-proj");
        cfg.setDialect(DialectType.POSTGRESQL);
        cfg.setDdlFiles(List.of("base.sql"));
        TableConfig custCfg = new TableConfig();
        ColumnRuleConfig legacyRule = new ColumnRuleConfig();
        legacyRule.setType(GeneratorType.CONSTANT);
        legacyRule.setConstantValue("OLD");
        custCfg.getColumns().put("legacy_col", legacyRule);
        ColumnRuleConfig codeRule = new ColumnRuleConfig();
        codeRule.setType(GeneratorType.PATTERN);
        codeRule.setMask("CUST-##########");
        custCfg.getColumns().put("code", codeRule);
        cfg.getTables().put("customers", custCfg);
        Path projYaml = tempDir.resolve("sdg-project.yaml");
        new ProjectConfigLoader().save(cfg, projYaml);

        // 1. No drift -> exit 0 ("No schema drift detected.")
        ExecResult noDrift = execCli(
                "--no-color", "diff",
                "--baseline", baseDdl.toString(),
                "--current", baseDdl.toString(),
                "--dialect", "POSTGRESQL"
        );
        assertThat(noDrift.exitCode()).as("stderr=%s", noDrift.stderr()).isZero();
        assertThat(noDrift.stdout()).contains("No schema drift detected.");

        // 2. Non-breaking drift with --fail-on-breaking -> exit 0 (text and --json)
        ExecResult nonBreakText = execCli(
                "--no-color", "diff",
                "--baseline", baseDdl.toString(),
                "--current", nonBreakingDdl.toString(),
                "--dialect", "POSTGRESQL",
                "--fail-on-breaking"
        );
        assertThat(nonBreakText.exitCode()).isZero();
        assertThat(nonBreakText.stdout()).contains("Added tables:").contains("brand_new_tbl");

        ExecResult nonBreakJson = execCli(
                "--json", "diff",
                "--baseline", baseDdl.toString(),
                "--current", nonBreakingDdl.toString(),
                "--dialect", "POSTGRESQL",
                "--fail-on-breaking"
        );
        assertThat(nonBreakJson.exitCode()).isZero();
        assertThat(CliContext.JSON.readTree(nonBreakJson.stdout()).get("hasBreakingChanges").asBoolean()).isFalse();

        // 3. Breaking drift with impacted rules: text (no fail -> 0), text (--fail-on-breaking -> 2), --json (--fail-on-breaking -> 2)
        ExecResult breakTextOk = execCli(
                "--no-color", "diff",
                "--baseline", baseDdl.toString(),
                "--current", curDdl.toString(),
                "-p", projYaml.toString(),
                "--dialect", "POSTGRESQL"
        );
        assertThat(breakTextOk.exitCode()).isZero();
        assertThat(breakTextOk.stdout())
                .contains("Added tables:")
                .contains("Removed tables:")
                .contains("BREAKING:")
                .contains("Impacted project rules");

        ExecResult breakTextFail = execCli(
                "--no-color", "diff",
                "--baseline", baseDdl.toString(),
                "--current", curDdl.toString(),
                "-p", projYaml.toString(),
                "--dialect", "POSTGRESQL",
                "--fail-on-breaking"
        );
        assertThat(breakTextFail.exitCode()).isEqualTo(2);

        ExecResult breakJsonFail = execCli(
                "--json", "diff",
                "--baseline", baseDdl.toString(),
                "--current", curDdl.toString(),
                "-p", projYaml.toString(),
                "--dialect", "POSTGRESQL",
                "--fail-on-breaking"
        );
        assertThat(breakJsonFail.exitCode()).isEqualTo(2);
        JsonNode diffJson = CliContext.JSON.readTree(breakJsonFail.stdout());
        assertThat(diffJson.get("hasChanges").asBoolean()).isTrue();
        assertThat(diffJson.get("hasBreakingChanges").asBoolean()).isTrue();
        assertThat(diffJson.get("impactedRules").size()).isGreaterThan(0);

        // 4. Diff against live H2 DB via bridge URL
        String diffUrl = BRIDGE_PREFIX + "diff_" + shortId();
        try (Connection conn = DriverManager.getConnection(diffUrl, DB_USER, DB_PASS);
             Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE customers (id INT PRIMARY KEY, code VARCHAR(20) NOT NULL)");
        }
        ExecResult liveDiff = execCli(
                "--json", "diff",
                "--baseline", baseDdl.toString(),
                "--jdbc-url", diffUrl,
                "--user", DB_USER,
                "--password", DB_PASS
        );
        assertThat(liveDiff.exitCode()).as("stderr=%s", liveDiff.stderr()).isZero();
        assertThat(CliContext.JSON.readTree(liveDiff.stdout()).get("hasChanges").asBoolean()).isTrue();
    }

    // -------------------------------------------------------------------------
    // 3. InspectCommand: DDL text, project --json, and live H2 via driver bridge
    // -------------------------------------------------------------------------

    @Test
    void inspectCommandCoversDdlTextProjectJsonAndLiveH2Bridge(@TempDir Path tempDir) throws Exception {
        Path ddl = tempDir.resolve("schema.sql");
        Files.writeString(ddl, """
                CREATE TABLE accounts (
                    account_id INT PRIMARY KEY,
                    status VARCHAR(16) NOT NULL CHECK (status IN ('OPEN', 'CLOSED'))
                );
                CREATE TABLE ledger (
                    entry_id INT PRIMARY KEY,
                    account_id INT NOT NULL REFERENCES accounts(account_id),
                    amount DECIMAL(10, 2) NOT NULL
                );
                """, StandardCharsets.UTF_8);

        ProjectConfig cfg = new ProjectConfig();
        cfg.setName("insp-proj");
        cfg.setDialect(DialectType.POSTGRESQL);
        cfg.setDdlFiles(List.of("schema.sql"));
        Path yaml = tempDir.resolve("sdg-project.yaml");
        new ProjectConfigLoader().save(cfg, yaml);

        // 1. Plain-text DDL inspect
        ExecResult textRes = execCli("--no-color", "inspect", "-d", ddl.toString(), "--dialect", "POSTGRESQL");
        assertThat(textRes.exitCode()).as("stderr=%s", textRes.stderr()).isZero();
        assertThat(textRes.stdout()).contains("Schema (POSTGRESQL): 2 tables").contains("accounts").contains("ledger");

        // 2. JSON project inspect
        ExecResult jsonRes = execCli("--json", "inspect", "-p", yaml.toString());
        assertThat(jsonRes.exitCode()).as("stderr=%s", jsonRes.stderr()).isZero();
        JsonNode jsonNode = CliContext.JSON.readTree(jsonRes.stdout());
        assertThat(jsonNode.get("tableCount").asInt()).isEqualTo(2);
        assertThat(jsonNode.get("tables")).hasSize(2);

        // 3. Live H2 DB via test-scoped jdbc:db2://127.0.0.1:50000/h2insp_... bridge + --drivers-dir
        String inspUrl = BRIDGE_PREFIX + "live_" + shortId();
        Path emptyDrivers = tempDir.resolve("drivers");
        Files.createDirectories(emptyDrivers);
        try (Connection conn = DriverManager.getConnection(inspUrl, DB_USER, DB_PASS);
             Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE live_users (id INT PRIMARY KEY, email VARCHAR(100) NOT NULL)");
            st.execute("CREATE TABLE live_orders (order_id INT PRIMARY KEY, user_id INT NOT NULL REFERENCES live_users(id))");
        }

        ExecResult liveRes = execCli(
                "--json", "inspect",
                "--jdbc-url", inspUrl,
                "--user", DB_USER,
                "--password", DB_PASS,
                "--drivers-dir", emptyDrivers.toString()
        );
        assertThat(liveRes.exitCode()).as("stderr=%s", liveRes.stderr()).isZero();
        JsonNode liveJson = CliContext.JSON.readTree(liveRes.stdout());
        assertThat(liveJson.get("tableCount").asInt()).isEqualTo(2);

        // Also cover ProfileCommand --jdbc-url live path against the same H2 bridge
        try (Connection conn = DriverManager.getConnection(inspUrl, DB_USER, DB_PASS);
             Statement st = conn.createStatement()) {
            st.execute("INSERT INTO live_users VALUES (1, 'a@example.com'), (2, 'b@example.com')");
            st.execute("INSERT INTO live_orders VALUES (10, 1), (11, 2)");
        }
        Path jdbcProfileOut = tempDir.resolve("jdbc-profile.json");
        ExecResult profRes = execCli(
                "--no-color", "profile",
                "--jdbc-url", inspUrl,
                "--user", DB_USER,
                "--password", DB_PASS,
                "--drivers-dir", emptyDrivers.toString(),
                "-o", jdbcProfileOut.toString()
        );
        assertThat(profRes.exitCode()).as("stderr=%s", profRes.stderr()).isZero();
        assertThat(jdbcProfileOut).exists();
    }

    // -------------------------------------------------------------------------
    // 4. ValidateCommand (warnings, --strict, --fix, --json) & PlanCommand (--json)
    //    & ApplyProfileCommand remaining-errors warning
    // -------------------------------------------------------------------------

    @Test
    void validatePlanAndApplyProfileCoverWarningsStrictFixJsonAndRemainingErrors(@TempDir Path tempDir) throws Exception {
        Path ddl = tempDir.resolve("schema.sql");
        Files.writeString(ddl, """
                CREATE TABLE customers (
                    id INT PRIMARY KEY,
                    status VARCHAR(20) NOT NULL
                );
                CREATE TABLE orders (
                    order_id INT PRIMARY KEY,
                    customer_id INT NOT NULL REFERENCES customers(id),
                    amount DECIMAL(10, 2) NOT NULL
                );
                """, StandardCharsets.UTF_8);

        // Duplicate parentCardinalityRules produces WARNING with precedenceNote + QuickFix (0 ERRORs)
        ProjectConfig warnCfg = new ProjectConfig();
        warnCfg.setName("warn-proj");
        warnCfg.setDialect(DialectType.POSTGRESQL);
        warnCfg.setDdlFiles(List.of("schema.sql"));
        TableConfig custCfg = new TableConfig();
        custCfg.setRows(5);
        TableConfig ordCfg = new TableConfig();
        ordCfg.setParentTable("customers");
        ordCfg.getParentCardinalityRules().add(ParentCardinalityRuleConfig.of("r1", "#parent['status'] == 'ACTIVE'", 1, 2));
        ordCfg.getParentCardinalityRules().add(ParentCardinalityRuleConfig.of("r2", "#parent['status'] == 'ACTIVE'", 2, 3));
        warnCfg.getTables().put("customers", custCfg);
        warnCfg.getTables().put("orders", ordCfg);
        Path warnYaml = tempDir.resolve("warn-project.yaml");
        new ProjectConfigLoader().save(warnCfg, warnYaml);

        // 1. Validate text without --strict -> exit 0 ("VALID WITH WARNINGS", prints note & help)
        ExecResult warnOk = execCli("--no-color", "validate", "-p", warnYaml.toString());
        assertThat(warnOk.exitCode()).as("stderr=%s", warnOk.stderr()).isZero();
        assertThat(warnOk.stdout()).contains("VALID WITH WARNINGS").contains("note:").contains("help:");

        // 2. Validate with --strict -> exit 1 (text & --json)
        ExecResult warnStrict = execCli("--no-color", "validate", "-p", warnYaml.toString(), "--strict");
        assertThat(warnStrict.exitCode()).isEqualTo(1);
        assertThat(warnStrict.stderr()).contains("INVALID");

        ExecResult warnStrictJson = execCli("--json", "validate", "-p", warnYaml.toString(), "--strict");
        assertThat(warnStrictJson.exitCode()).isEqualTo(1);
        assertThat(CliContext.JSON.readTree(warnStrictJson.stdout()).get("valid").asBoolean()).isFalse();

        // 3. Validate with --fix -> fixes warning and saves YAML; second --fix sees 0 fixable issues
        ExecResult fixed = execCli("--no-color", "validate", "-p", warnYaml.toString(), "--fix");
        assertThat(fixed.exitCode()).isZero();
        assertThat(fixed.stdout()).contains("Fixed 1 issue(s)").contains("VALID");

        ExecResult fixAgain = execCli("--json", "validate", "-p", warnYaml.toString(), "--fix");
        assertThat(fixAgain.exitCode()).isZero();
        assertThat(CliContext.JSON.readTree(fixAgain.stdout()).get("appliedFixes")).isEmpty();

        // 4. PlanCommand with --json (previously uncovered lines 33-44)
        ExecResult planJson = execCli("--json", "plan", "-p", warnYaml.toString());
        assertThat(planJson.exitCode()).as("stderr=%s", planJson.stderr()).isZero();
        JsonNode planNode = CliContext.JSON.readTree(planJson.stdout());
        assertThat(planNode.get("insertOrder")).hasSize(2);
        assertThat(planNode.get("deleteOrder")).hasSize(2);

        // 5. ApplyProfileCommand when remaining validation errors exist (covers line 53)
        ProjectConfig errCfg = new ProjectConfig();
        errCfg.setName("err-proj");
        errCfg.setDialect(DialectType.POSTGRESQL);
        errCfg.setDdlFiles(List.of("schema.sql"));
        TableConfig badTableCfg = new TableConfig();
        ColumnRuleConfig badColRule = new ColumnRuleConfig();
        badColRule.setNullRate(2.5); // invalid nullRate (> 1.0) -> ERROR
        badTableCfg.getColumns().put("status", badColRule);
        errCfg.getTables().put("customers", badTableCfg);
        Path errYaml = tempDir.resolve("err-project.yaml");
        new ProjectConfigLoader().save(errCfg, errYaml);

        Path csv = tempDir.resolve("customers.csv");
        Files.writeString(csv, "id,status\n1,ACTIVE\n2,ACTIVE\n3,CLOSED\n", StandardCharsets.UTF_8);
        Path profJson = tempDir.resolve("prof.json");
        assertThat(execCli("profile", "--csv", "customers=" + csv, "-d", ddl.toString(), "-o", profJson.toString()).exitCode())
                .isZero();

        ExecResult applyWithErr = execCli(
                "--no-color", "apply-profile",
                "-p", errYaml.toString(),
                "--profile", profJson.toString()
        );
        assertThat(applyWithErr.exitCode()).isZero();
        assertThat(applyWithErr.stderr()).contains("validation error(s) remain");
    }

    // -------------------------------------------------------------------------
    // 5. RollbackCommand: text & --json against live H2 bridge
    // -------------------------------------------------------------------------

    @Test
    void rollbackCommandSurgicallyDeletesSeededRowsInTextAndJsonModes(@TempDir Path tempDir) throws Exception {
        String rbUrl = BRIDGE_PREFIX + "rb_" + shortId();
        Path ddl = tempDir.resolve("rb.sql");
        Files.writeString(ddl, "CREATE TABLE items (id INT PRIMARY KEY, label VARCHAR(40) NOT NULL);", StandardCharsets.UTF_8);

        try (Connection conn = DriverManager.getConnection(rbUrl, DB_USER, DB_PASS);
             Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE items (id INT PRIMARY KEY, label VARCHAR(40) NOT NULL)");
        }

        ProjectConfig cfg = new ProjectConfig();
        cfg.setName("rb-proj");
        cfg.setDialect(DialectType.DB2_LUW);
        cfg.setDdlFiles(List.of("rb.sql"));
        TableConfig tc = new TableConfig();
        tc.setRows(5);
        cfg.getTables().put("items", tc);
        Path yaml = tempDir.resolve("sdg-project.yaml");
        new ProjectConfigLoader().save(cfg, yaml);

        Path manifests = tempDir.resolve("manifests");
        Path emptyDrivers = tempDir.resolve("drivers");
        Files.createDirectories(emptyDrivers);

        // Run 1: seed via generate, then rollback in plain-text mode with --drivers-dir
        ExecResult gen1 = execCli(
                "--json", "generate", "-p", yaml.toString(), "-f", "JDBC",
                "--jdbc-url", rbUrl, "--user", DB_USER, "--password", DB_PASS,
                "--bulk-mode", "JDBC_BATCH", "--manifest-dir", manifests.toString()
        );
        assertThat(gen1.exitCode()).as("stderr=%s", gen1.stderr()).isZero();
        String manifest1 = CliContext.JSON.readTree(gen1.stdout()).get("manifestPath").asString();
        assertThat(countRows(rbUrl, "SELECT COUNT(*) FROM items")).isEqualTo(5);

        ExecResult rbText = execCli(
                "--no-color", "rollback",
                "--manifest", manifest1,
                "--jdbc-url", rbUrl,
                "--user", DB_USER,
                "--password", DB_PASS,
                "--drivers-dir", emptyDrivers.toString(),
                "--chunk-size", "2"
        );
        assertThat(rbText.exitCode()).as("stderr=%s", rbText.stderr()).isZero();
        assertThat(rbText.stdout()).contains("Rolled back").contains("deleted 5 rows");
        assertThat(countRows(rbUrl, "SELECT COUNT(*) FROM items")).isZero();

        // Run 2: seed again, then rollback in --json mode
        ExecResult gen2 = execCli(
                "--json", "generate", "-p", yaml.toString(), "-f", "JDBC",
                "--jdbc-url", rbUrl, "--user", DB_USER, "--password", DB_PASS,
                "--bulk-mode", "JDBC_BATCH", "--manifest-dir", manifests.toString()
        );
        assertThat(gen2.exitCode()).isZero();
        String manifest2 = CliContext.JSON.readTree(gen2.stdout()).get("manifestPath").asString();

        ExecResult rbJson = execCli(
                "--json", "rollback",
                "--manifest", manifest2,
                "--jdbc-url", rbUrl,
                "--user", DB_USER,
                "--password", DB_PASS
        );
        assertThat(rbJson.exitCode()).as("stderr=%s", rbJson.stderr()).isZero();
        assertThat(CliContext.JSON.readTree(rbJson.stdout()).get("totalDeleted").asLong()).isEqualTo(5L);
        assertThat(countRows(rbUrl, "SELECT COUNT(*) FROM items")).isZero();
    }

    // -------------------------------------------------------------------------
    // 6. CliContext$ProgressBarSink (table progress, updates, long name, completion, non-TTY)
    // -------------------------------------------------------------------------

    @Test
    void progressBarSinkRendersTableStartPeriodicUpdatesLongNamesAndCompletion() throws Exception {
        CliContext ctx = new CliContext();
        // In non-TTY headless test execution, colorEnabled() is false so progressSink returns null
        assertThat(ctx.progressSink(500)).isNull();
        ctx.noColor = true;
        assertThat(ctx.progressSink(500)).isNull();

        Class<?> sinkClass = Class.forName("dev.sdg.cli.CliContext$ProgressBarSink");
        Constructor<?> ctor = sinkClass.getDeclaredConstructor(long.class);
        ctor.setAccessible(true);
        RowSink barSink = (RowSink) ctor.newInstance(600L);

        TableId shortId = TableId.of("app", "orders");
        TableDef shortTable = new TableDef(shortId,
                List.of(ColumnDef.builder("id", LogicalType.INTEGER).nullable(false).build()),
                List.of("id"), List.of(), List.of(), List.of());

        TableId longId = TableId.of("enterprise_core", "very_long_table_name_exceeding_twenty_eight_chars");
        TableDef longTable = new TableDef(longId,
                List.of(ColumnDef.builder("id", LogicalType.INTEGER).nullable(false).build()),
                List.of("id"), List.of(), List.of(), List.of());

        PrintStream origErr = System.err;
        ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
        try {
            System.setErr(new PrintStream(errBuf, true, StandardCharsets.UTF_8));
            barSink.onTableStart(shortTable, TableMode.GENERATE);
            for (int i = 0; i < 255; i++) {
                barSink.onRow(new GeneratedRow(shortId, i, Map.of("id", i), null));
            }
            // Wait > 80ms so the 256th row triggers the throttled progress redraw
            Thread.sleep(90);
            barSink.onRow(new GeneratedRow(shortId, 255, Map.of("id", 255), null));
            // Immediate next 256 rows hit the throttled (not-redrawn) branch at count=512
            for (int i = 256; i < 512; i++) {
                barSink.onRow(new GeneratedRow(shortId, i, Map.of("id", i), null));
            }
            // End first table while emitted (512) < total (600) -> done=false
            barSink.onTableEnd(shortTable, 512);

            // Second table with name > 28 chars reaches total (600) -> done=true with trailing newline
            barSink.onTableStart(longTable, TableMode.GENERATE);
            for (int i = 0; i < 88; i++) {
                barSink.onRow(new GeneratedRow(longId, i, Map.of("id", i), null));
            }
            barSink.onTableEnd(longTable, 88);
        } finally {
            System.setErr(origErr);
        }

        String output = errBuf.toString(StandardCharsets.UTF_8);
        assertThat(output)
                .contains("app.orders")
                .contains("enterprise_core.very_long_ta") // truncated to 28 chars
                .contains("100%")
                .contains("█")
                .endsWith("\n");
    }

    // -------------------------------------------------------------------------
    // 7. DoctorCommand, InitCommand, VendCommand, SecretResolver, SdgCli.run()
    // -------------------------------------------------------------------------

    @Test
    void doctorInitVendSecretResolverAndRootUsageCoverRemainingCliPaths(@TempDir Path tempDir) throws Exception {
        // SdgCli.run() prints usage
        PrintStream origOut = System.out;
        ByteArrayOutputStream usageBuf = new ByteArrayOutputStream();
        try {
            System.setOut(new PrintStream(usageBuf, true, StandardCharsets.UTF_8));
            new SdgCli().run();
        } finally {
            System.setOut(origOut);
        }
        assertThat(usageBuf.toString(StandardCharsets.UTF_8)).contains("Usage: sdg");

        // InitCommand: --json, existing-file collision error, and --force overwrite
        Path initDir = tempDir.resolve("new-proj");
        ExecResult initJson = execCli("--json", "init", initDir.toString(), "--name", "demo-init", "--dialect", "MYSQL");
        assertThat(initJson.exitCode()).as("stderr=%s", initJson.stderr()).isZero();
        assertThat(CliContext.JSON.readTree(initJson.stdout()).get("project").asString()).isEqualTo("demo-init");

        ExecResult initExists = execCli("init", initDir.toString());
        assertThat(initExists.exitCode()).isNotZero();

        ExecResult initForce = execCli("--no-color", "init", initDir.toString(), "--force");
        assertThat(initForce.exitCode()).isZero();
        assertThat(initForce.stdout()).contains("Initialized");

        // DoctorCommand + VendCommand with local HttpServer
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int[] healthCode = {200};
        int[] vendCode = {200};
        server.createContext("/actuator/health/readiness", ex -> {
            byte[] body = "{\"status\":\"UP\"}".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(healthCode[0], body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        server.createContext("/api/v1/projects/demo/vend", ex -> {
            byte[] body = "{\"rows\":1,\"formattedText\":\"INSERT INTO t VALUES (1);\"}".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(vendCode[0], body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        server.start();
        try {
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/";
            Path driversDir = tempDir.resolve("doc-drivers");
            Files.createDirectories(driversDir);

            // DoctorCommand: text + healthy 200
            ExecResult docOk = execCli("--no-color", "doctor", "--drivers-dir", driversDir.toString(), "--server-url", baseUrl);
            assertThat(docOk.exitCode()).isZero();
            assertThat(docOk.stdout()).contains("SDG Doctor").contains("server.readiness").contains("HTTP 200");

            // DoctorCommand: unhealthy 503 -> exit 1
            healthCode[0] = 503;
            ExecResult doc503 = execCli("--json", "doctor", "--server-url", baseUrl);
            assertThat(doc503.exitCode()).isEqualTo(1);
            assertThat(CliContext.JSON.readTree(doc503.stdout()).get("ok").asBoolean()).isFalse();

            // DoctorCommand: unreachable server -> catch branch -> exit 1
            ExecResult docDown = execCli("--no-color", "doctor", "--server-url", "http://127.0.0.1:1");
            assertThat(docDown.exitCode()).isEqualTo(1);

            // VendCommand: JSON output (line 85), HTTP 500 error (line 47), and missing --server-url (lines 27-29)
            ExecResult vendJson = execCli("vend", "-p", "demo", "--format", "JSON", "--server-url", baseUrl);
            assertThat(vendJson.exitCode()).isZero();
            assertThat(vendJson.stdout()).contains("\"rows\":1");

            vendCode[0] = 500;
            ExecResult vendErr = execCli("vend", "-p", "demo", "--server-url", baseUrl);
            assertThat(vendErr.exitCode()).isNotZero();

            ExecResult vendNoUrl = execCli("vend", "-p", "demo");
            assertThat(vendNoUrl.exitCode()).isNotZero();
        } finally {
            server.stop(0);
        }

        // SecretResolver edge & error paths
        assertThat(SecretResolver.resolve(null, null, true, null,
                new ByteArrayInputStream("my-pass\r\n".getBytes(StandardCharsets.UTF_8)))).isEqualTo("my-pass");
        assertThat(SecretResolver.resolve(null, null, true, null,
                new ByteArrayInputStream(new byte[0]))).isEmpty();
        assertThat(SecretResolver.lookupVar("   ", null)).isNull();
        assertThatThrownBy(() -> SecretResolver.resolve(null, "SDG_DEFINITELY_MISSING_VAR_999", false, tempDir))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("is not set");
        assertThatThrownBy(() -> SecretResolver.resolve("env:SDG_DEFINITELY_MISSING_VAR_999", null, false, tempDir))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Referenced secret");
        assertThatThrownBy(() -> SecretResolver.resolve("file:nonexistent_cli_secret_xyz", null, false, tempDir))
                .isInstanceOf(Exception.class);

        Path dotEnvDir = tempDir.resolve("dotenv");
        Files.createDirectories(dotEnvDir);
        Files.writeString(dotEnvDir.resolve(".env"), """
                # comment line
                
                MALFORMED_LINE_WITHOUT_EQUALS
                export SINGLE_Q='hello-single'
                DOUBLE_Q="hello-double"
                PLAIN_K=plain-val
                """, StandardCharsets.UTF_8);
        assertThat(SecretResolver.lookupVar("SINGLE_Q", dotEnvDir)).isEqualTo("hello-single");
        assertThat(SecretResolver.lookupVar("DOUBLE_Q", dotEnvDir)).isEqualTo("hello-double");
        assertThat(SecretResolver.lookupVar("PLAIN_K", dotEnvDir)).isEqualTo("plain-val");
    }

    private static String shortId() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 8);
    }

    private static int countRows(String jdbcUrl, String sql) throws Exception {
        try (Connection conn = DriverManager.getConnection(jdbcUrl, DB_USER, DB_PASS);
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            rs.next();
            return rs.getInt(1);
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
}
