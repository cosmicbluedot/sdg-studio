package dev.sdg.cli.cmd;

import dev.sdg.cli.CliContext;
import dev.sdg.cli.SdgCli;
import dev.sdg.core.config.ColumnRuleConfig;
import dev.sdg.core.config.GeneratorType;
import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.ProjectConfigLoader;
import dev.sdg.core.config.TableConfig;
import dev.sdg.core.dialect.DialectType;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;
import tools.jackson.databind.JsonNode;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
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
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;
import java.util.List;
import java.util.Properties;
import java.util.UUID;
import java.util.logging.Logger;

import static org.assertj.core.api.Assertions.assertThat;

class BenchmarkAndDiffCommandTest {

    private static final String DB_USER = "sa";
    private static final String DB_PASS = "testpass";
    private static final String BRIDGE_PREFIX = "jdbc:db2://127.0.0.1:50000/h2benchdiff_";
    private static Driver bridgeDriver;

    private record ExecResult(int exitCode, String stdout, String stderr) {}

    private static final String BASE_DDL = """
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
            """;

    private static final String NON_BREAKING_DDL = """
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
            """;

    private static final String BREAKING_DDL = """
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
            """;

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
                return DriverManager.getConnection(
                        "jdbc:h2:mem:h2benchdiff_" + dbName + ";DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE",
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
    static void deregisterBridgeDriver() throws Exception {
        if (bridgeDriver != null) {
            DriverManager.deregisterDriver(bridgeDriver);
            bridgeDriver = null;
        }
    }

    @Test
    void benchmarkTextModeRunsAllFormatsWarmupFpeLiveJdbcAndWritesMarkdown(@TempDir Path tempDir) throws Exception {
        String benchUrl = BRIDGE_PREFIX + "bench_txt_" + shortId();
        Path mdOut = tempDir.resolve("nested/bench-report.md");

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
    }

    @Test
    void benchmarkJsonModeSkipsFpeWhenZeroAndReportsLiveJdbcComparison() throws Exception {
        String benchUrl = BRIDGE_PREFIX + "bench_json_" + shortId();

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
    }

    @Test
    void benchmarkRejectsUnsupportedFormat() {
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

    @Test
    void diffReportsNoDriftForIdenticalSchemas(@TempDir Path tempDir) throws Exception {
        Path baseDdl = tempDir.resolve("base.sql");
        Files.writeString(baseDdl, BASE_DDL, StandardCharsets.UTF_8);

        ExecResult noDrift = execCli(
                "--no-color", "diff",
                "--baseline", baseDdl.toString(),
                "--current", baseDdl.toString(),
                "--dialect", "POSTGRESQL"
        );

        assertThat(noDrift.exitCode()).as("stderr=%s", noDrift.stderr()).isZero();
        assertThat(noDrift.stdout()).contains("No schema drift detected.");
    }

    @Test
    void diffAllowsNonBreakingChangesWithFailOnBreakingInTextAndJsonModes(@TempDir Path tempDir) throws Exception {
        Path baseDdl = tempDir.resolve("base.sql");
        Path nonBreakingDdl = tempDir.resolve("nonbreaking.sql");
        Files.writeString(baseDdl, BASE_DDL, StandardCharsets.UTF_8);
        Files.writeString(nonBreakingDdl, NON_BREAKING_DDL, StandardCharsets.UTF_8);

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
    }

    @Test
    void diffReportsBreakingDriftAndImpactedRulesAndExitsTwoWhenFailOnBreakingSet(@TempDir Path tempDir) throws Exception {
        Path baseDdl = tempDir.resolve("base.sql");
        Path curDdl = tempDir.resolve("current.sql");
        Files.writeString(baseDdl, BASE_DDL, StandardCharsets.UTF_8);
        Files.writeString(curDdl, BREAKING_DDL, StandardCharsets.UTF_8);
        Path projYaml = writeDiffProject(tempDir);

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
    }

    @Test
    void diffComparesBaselineDdlAgainstLiveJdbcDatabase(@TempDir Path tempDir) throws Exception {
        Path baseDdl = tempDir.resolve("base.sql");
        Files.writeString(baseDdl, BASE_DDL, StandardCharsets.UTF_8);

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

    private static Path writeDiffProject(Path dir) throws IOException {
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
        Path projYaml = dir.resolve("sdg-project.yaml");
        new ProjectConfigLoader().save(cfg, projYaml);
        return projYaml;
    }

    private static String shortId() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 8);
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
