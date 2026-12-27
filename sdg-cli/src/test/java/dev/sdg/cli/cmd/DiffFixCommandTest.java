package dev.sdg.cli.cmd;

import dev.sdg.cli.CliContext;
import dev.sdg.cli.SdgCli;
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

class DiffFixCommandTest {

    private record ExecResult(int exitCode, String stdout, String stderr) {}

    private static final String BASELINE_DDL = """
            CREATE TABLE customers (
                id INT PRIMARY KEY,
                email VARCHAR(120) NOT NULL,
                legacy_col VARCHAR(20)
            );
            CREATE TABLE obsolete_tbl (
                id INT PRIMARY KEY
            );
            """;

    private static final String DRIFTED_DDL = """
            CREATE TABLE customers (
                id INT PRIMARY KEY,
                email VARCHAR(120) NOT NULL
            );
            """;

    private static final String PROJECT_YAML = """
            name: drift-fix-demo
            dialect: POSTGRESQL
            ddlFiles:
              - base.sql
            tables:
              customers:
                columns:
                  email:
                    type: FAKER
                    provider: internet.emailAddress
                    nullRate: 0.25
                  legacy_col:
                    type: CONSTANT
                    constantValue: OLD
              obsolete_tbl:
                rows: 5
            """;

    @Test
    void dryRunFixWriteAndPatchOutHealDriftedProjectWhilePreservingFailOnBreakingExitCode(@TempDir Path tempDir) throws Exception {
        Path baseDdl = tempDir.resolve("base.sql");
        Path curDdl = tempDir.resolve("current.sql");
        Path projYaml = tempDir.resolve("sdg-project.yaml");
        Path patchOut = tempDir.resolve("patches/drift.patch");

        Files.writeString(baseDdl, BASELINE_DDL, StandardCharsets.UTF_8);
        Files.writeString(curDdl, DRIFTED_DDL, StandardCharsets.UTF_8);
        Files.writeString(projYaml, PROJECT_YAML, StandardCharsets.UTF_8);

        // 1. Dry-run --fix --patch-out --json with --fail-on-breaking -> exit code 2, does not mutate YAML
        ExecResult dryRun = execCli(
                "--json", "diff",
                "--baseline", baseDdl.toString(),
                "--current", curDdl.toString(),
                "-p", projYaml.toString(),
                "--dialect", "POSTGRESQL",
                "--fail-on-breaking",
                "--fix",
                "--patch-out", patchOut.toString()
        );
        assertThat(dryRun.exitCode()).isEqualTo(2);
        JsonNode dryJson = CliContext.JSON.readTree(dryRun.stdout());
        assertThat(dryJson.get("hasBreakingChanges").asBoolean()).isTrue();
        assertThat(dryJson.get("wroteFile").asBoolean()).isFalse();
        assertThat(dryJson.get("healedActions").size()).isGreaterThanOrEqualTo(3);
        assertThat(dryJson.get("diffPatch").asString())
                .contains("--- a/sdg-project.yaml")
                .contains("+++ b/sdg-project.yaml")
                .contains("-      legacy_col:")
                .contains("-  obsolete_tbl:");
        assertThat(Files.readString(projYaml)).isEqualTo(PROJECT_YAML);
        assertThat(Files.readString(patchOut)).isEqualTo(dryJson.get("diffPatch").asString());

        // 2. Text mode --fix --write persists healed YAML to -p
        ExecResult writeRes = execCli(
                "--no-color", "diff",
                "--baseline", baseDdl.toString(),
                "--current", curDdl.toString(),
                "-p", projYaml.toString(),
                "--dialect", "POSTGRESQL",
                "--fix",
                "--write"
        );
        assertThat(writeRes.exitCode()).isZero();
        assertThat(writeRes.stdout())
                .contains("Healed project rules")
                .contains("Wrote healed configuration");
        String updatedYaml = Files.readString(projYaml);
        assertThat(updatedYaml).doesNotContain("legacy_col").doesNotContain("obsolete_tbl");

        // 3. Re-running --fix --write on already-healed YAML is a clean no-op
        ExecResult noopRes = execCli(
                "--json", "diff",
                "--baseline", curDdl.toString(),
                "--current", curDdl.toString(),
                "-p", projYaml.toString(),
                "--dialect", "POSTGRESQL",
                "--fix",
                "--write"
        );
        assertThat(noopRes.exitCode()).isZero();
        JsonNode noopJson = CliContext.JSON.readTree(noopRes.stdout());
        assertThat(noopJson.get("healedActions")).isEmpty();
        assertThat(noopJson.get("diffPatch").asString()).isEmpty();
        assertThat(noopJson.get("wroteFile").asBoolean()).isFalse();

        // 4. Text mode dry-run --fix --patch-out on clean project prints no-op + patch-out summary
        ExecResult textNoop = execCli(
                "--no-color", "diff",
                "--baseline", curDdl.toString(),
                "--current", curDdl.toString(),
                "-p", projYaml.toString(),
                "--dialect", "POSTGRESQL",
                "--fix",
                "--patch-out", tempDir.resolve("noop.patch").toString()
        );
        assertThat(textNoop.exitCode()).isZero();
        assertThat(textNoop.stdout())
                .contains("No schema drift detected.")
                .contains("No project rule fixes needed.")
                .contains("Wrote unified diff patch");

        // 5. Text mode dry-run --fix on drifted YAML prints dry-run hint
        Files.writeString(projYaml, PROJECT_YAML, StandardCharsets.UTF_8);
        ExecResult textDryFix = execCli(
                "--no-color", "diff",
                "--baseline", baseDdl.toString(),
                "--current", curDdl.toString(),
                "-p", projYaml.toString(),
                "--dialect", "POSTGRESQL",
                "--fix"
        );
        assertThat(textDryFix.exitCode()).isZero();
        assertThat(textDryFix.stdout()).contains("Dry-run: pass --write to persist healed configuration.");
    }

    @Test
    void rejectsFixWriteOrPatchOutWhenProjectFlagIsOmitted(@TempDir Path tempDir) throws Exception {
        Path baseDdl = tempDir.resolve("base.sql");
        Files.writeString(baseDdl, BASELINE_DDL, StandardCharsets.UTF_8);

        assertThat(execCli("diff", "--baseline", baseDdl.toString(), "--current", baseDdl.toString(), "--fix").exitCode())
                .isEqualTo(1);
        assertThat(execCli("diff", "--baseline", baseDdl.toString(), "--current", baseDdl.toString(), "--write").exitCode())
                .isEqualTo(1);
        assertThat(execCli("diff", "--baseline", baseDdl.toString(), "--current", baseDdl.toString(),
                "--patch-out", tempDir.resolve("p.patch").toString()).exitCode())
                .isEqualTo(1);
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
