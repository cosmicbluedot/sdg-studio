package dev.sdg.cli.cmd;

import dev.sdg.cli.CliContext;
import dev.sdg.cli.SdgCli;
import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.ProjectConfigLoader;
import dev.sdg.core.packs.DomainPackId;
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

import static org.assertj.core.api.Assertions.assertThat;

class PackAndChaosCliTest {

    private record ExecResult(int exitCode, String stdout, String stderr) {}

    @Test
    void initWithPackScaffoldsValidatableAndGeneratableProjectForAllFivePacks(@TempDir Path tempDir) throws Exception {
        for (DomainPackId id : DomainPackId.values()) {
            Path projDir = tempDir.resolve(id.slug());
            ExecResult initRes = execCli("--json", "init", projDir.toString(), "--pack", id.name());
            assertThat(initRes.exitCode()).as("init --pack %s stderr=%s", id, initRes.stderr()).isZero();
            JsonNode initJson = CliContext.JSON.readTree(initRes.stdout());
            assertThat(initJson.get("pack").asString()).isEqualTo(id.name());

            Path yamlPath = projDir.resolve("sdg-project.yaml");
            assertThat(yamlPath).exists();
            assertThat(projDir.resolve("schema.sql")).exists();

            ExecResult valRes = execCli("validate", "-p", yamlPath.toString(), "--strict", "--no-color");
            assertThat(valRes.exitCode())
                    .as("validate --strict for pack %s stdout=%s stderr=%s", id, valRes.stdout(), valRes.stderr())
                    .isZero();

            Path outDir = projDir.resolve("out");
            ExecResult genRes = execCli("generate", "-p", yamlPath.toString(), "-f", "SQL,CSV", "-o", outDir.toString(), "--no-color");
            assertThat(genRes.exitCode())
                    .as("generate for pack %s stderr=%s", id, genRes.stderr())
                    .isZero();
            assertThat(outDir.resolve("sql").resolve("seed.sql")).exists();
        }
    }

    @Test
    void applyPackSupportsDryRunWriteAndOverwrite(@TempDir Path tempDir) throws Exception {
        Path projDir = tempDir.resolve("proj");
        assertThat(execCli("init", projDir.toString(), "--no-color").exitCode()).isZero();
        Path yamlPath = projDir.resolve("sdg-project.yaml");
        String originalYaml = Files.readString(yamlPath, StandardCharsets.UTF_8);

        // Dry-run does not modify file on disk
        ExecResult dryRes = execCli("--json", "apply-pack", "-p", yamlPath.toString(), "--pack", "banking-ledger");
        assertThat(dryRes.exitCode()).as("stderr=%s", dryRes.stderr()).isZero();
        JsonNode dryJson = CliContext.JSON.readTree(dryRes.stdout());
        assertThat(dryJson.get("pack").asString()).isEqualTo("BANKING_LEDGER");
        assertThat(dryJson.get("written").asBoolean()).isFalse();
        assertThat(dryJson.get("dryRun").asBoolean()).isTrue();
        assertThat(Files.readString(yamlPath, StandardCharsets.UTF_8)).isEqualTo(originalYaml);

        // Write updates schemaVersion and applies holidayCalendar
        ExecResult writeRes = execCli("--json", "apply-pack", "-p", yamlPath.toString(), "--pack", "BANKING_LEDGER", "--write");
        assertThat(writeRes.exitCode()).as("stderr=%s", writeRes.stderr()).isZero();
        JsonNode writeJson = CliContext.JSON.readTree(writeRes.stdout());
        assertThat(writeJson.get("written").asBoolean()).isTrue();

        ProjectConfig updated = new ProjectConfigLoader().load(yamlPath);
        assertThat(updated.getSchemaVersion()).isEqualTo("0.8");
        assertThat(updated.getHolidayCalendar()).isNotNull();

        // Overwrite works cleanly
        ExecResult overwriteRes = execCli("--json", "apply-pack", "-p", yamlPath.toString(),
                "--pack", "telco-cdr", "--write", "--overwrite");
        assertThat(overwriteRes.exitCode()).as("stderr=%s", overwriteRes.stderr()).isZero();
    }

    @Test
    void generateSupportsChaosFlagsForFileExportsAndBlocksUnsafeJdbcChaos(@TempDir Path tempDir) throws Exception {
        Path projDir = tempDir.resolve("chaos-proj");
        assertThat(execCli("init", projDir.toString(), "--no-color").exitCode()).isZero();
        Path yamlPath = projDir.resolve("sdg-project.yaml");
        Path outDir = tempDir.resolve("chaos-out");
        Path reportJson = tempDir.resolve("report.json");

        ExecResult fileRes = execCli(
                "generate",
                "-p", yamlPath.toString(),
                "-f", "SQL,PARQUET",
                "--parquet-logical-types",
                "--chaos-rate", "0.5",
                "--chaos-mode", "BAD_DATE_FORMAT",
                "-o", outDir.toString(),
                "--report-json", reportJson.toString(),
                "--no-color"
        );
        assertThat(fileRes.exitCode()).as("stderr=%s", fileRes.stderr()).isZero();
        assertThat(outDir.resolve("sql").resolve("seed.sql")).exists();
        assertThat(outDir.resolve("parquet").resolve("public.customers.parquet")).exists();

        JsonNode reportNode = CliContext.JSON.readTree(Files.readString(reportJson, StandardCharsets.UTF_8));
        assertThat(reportNode.path("chaosManifest").path("enabled").asBoolean()).isTrue();
        assertThat(reportNode.path("chaosManifest").path("totalInjections").asLong()).isGreaterThan(0L);

        // JDBC export with chaos enabled and without --allow-constraint-violations is rejected by JdbcChaosGuard
        ExecResult jdbcBlocked = execCli(
                "generate",
                "-p", yamlPath.toString(),
                "-f", "JDBC",
                "--jdbc-url", "jdbc:h2:mem:chaos_guard_cli;DB_CLOSE_DELAY=-1",
                "--chaos-rate", "0.2",
                "--no-color"
        );
        assertThat(jdbcBlocked.exitCode()).isEqualTo(1);
        assertThat(jdbcBlocked.stderr()).contains("allowConstraintViolations");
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
        return new ExecResult(
                exitCode,
                outBuf.toString(StandardCharsets.UTF_8) + picoOut,
                errBuf.toString(StandardCharsets.UTF_8) + picoErr
        );
    }
}
