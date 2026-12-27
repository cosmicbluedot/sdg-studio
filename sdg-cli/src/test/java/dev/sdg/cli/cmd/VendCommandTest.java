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
import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThat;

class VendCommandTest {

    private record ExecResult(int exitCode, String stdout, String stderr) {}

    private static final String DDL = """
            CREATE TABLE customers (
                id BIGINT PRIMARY KEY,
                email VARCHAR(120) NOT NULL
            );
            CREATE TABLE orders (
                id BIGINT PRIMARY KEY,
                customer_id BIGINT NOT NULL REFERENCES customers(id),
                amount DECIMAL(10, 2) NOT NULL
            );
            """;

    private static final String YAML = """
            name: vend-cli-test
            dialect: POSTGRESQL
            seed: 42
            defaultRows: 3
            ddlFiles:
              - schema.sql
            """;

    @Test
    void executesOfflineLocalJsonSqlAndCsvUnder50MsWarm(@TempDir Path tempDir) throws Exception {
        VendCommand.clearLocalSnapshotCache();
        Files.writeString(tempDir.resolve("schema.sql"), DDL, StandardCharsets.UTF_8);
        Path yaml = tempDir.resolve("sdg-project.yaml");
        Files.writeString(yaml, YAML, StandardCharsets.UTF_8);

        // Warm up JIT and snapshot cache before measuring warm vend latency
        for (int i = 0; i < 6; i++) {
            ExecResult warmup = execCli("vend", "-p", yaml.toString(), "--rows", "3", "--seed", "100");
            assertThat(warmup.exitCode()).as("stderr=%s", warmup.stderr()).isZero();
        }

        // Measure 5 warm runs and assert median latency < 50 ms under CI load
        long[] warmSamplesMs = new long[5];
        ExecResult warm = null;
        for (int i = 0; i < warmSamplesMs.length; i++) {
            long startNs = System.nanoTime();
            warm = execCli("vend", "-p", yaml.toString(), "--rows", "4", "--seed", "100");
            warmSamplesMs[i] = (System.nanoTime() - startNs) / 1_000_000L;
            assertThat(warm.exitCode()).isZero();
        }
        Arrays.sort(warmSamplesMs);
        long medianWarmMs = warmSamplesMs[warmSamplesMs.length / 2];
        assertThat(medianWarmMs)
                .as("median warm vend latency (samples=%s)", Arrays.toString(warmSamplesMs))
                .isLessThan(50L);

        JsonNode json = CliContext.JSON.readTree(warm.stdout());
        assertThat(json.get("vendId").asString()).startsWith("local-");
        assertThat(json.get("seed").asLong()).isEqualTo(100L);
        assertThat(json.get("format").asString()).isEqualTo("JSON");
        assertThat(json.get("qualityPassed").asBoolean()).isTrue();
        assertThat(json.get("truncated").asBoolean()).isFalse();
        assertThat(json.get("rowCounts").get("public.customers").asInt()).isEqualTo(4);
        assertThat(json.get("rowCounts").get("public.orders").asInt()).isEqualTo(4);
        assertThat(json.has("columns")).isTrue();
        assertThat(json.has("tables")).isTrue();
        assertThat(json.has("formattedText")).isTrue();
        assertThat(json.has("formattedFiles")).isTrue();

        // SQL output mode
        ExecResult sqlRes = execCli("vend", "-p", yaml.toString(), "--rows", "2", "--format", "SQL", "--local");
        assertThat(sqlRes.exitCode()).isZero();
        assertThat(sqlRes.stdout()).contains("INSERT INTO").contains("customers").contains("orders");

        // CSV output mode + --json override
        ExecResult csvText = execCli("vend", "-p", yaml.toString(), "--rows", "2", "--format", "CSV");
        assertThat(csvText.exitCode()).isZero();
        assertThat(csvText.stdout()).contains("public.customers.csv").contains("public.orders.csv").contains("id,email");

        ExecResult csvJson = execCli("--json", "vend", "-p", yaml.toString(), "--rows", "2", "--format", "CSV",
                "--tables", "customers", "--no-include-children");
        assertThat(csvJson.exitCode()).isZero();
        JsonNode csvNode = CliContext.JSON.readTree(csvJson.stdout());
        assertThat(csvNode.get("format").asString()).isEqualTo("CSV");
        assertThat(csvNode.get("formattedFiles").has("public.customers.csv")).isTrue();
        assertThat(csvNode.get("formattedFiles").has("public.orders.csv")).isFalse();
    }

    @Test
    void rejectsMissingProjectInHttpModeAndDefaultsToLocalYamlWhenOmittedInOfflineMode() {
        // Explicit HTTP mode without -p must fail explicitly with non-zero exit
        ExecResult missingProjHttp = execCli("vend", "--server-url", "http://127.0.0.1:8080");
        assertThat(missingProjHttp.exitCode()).isNotZero();
        assertThat(missingProjHttp.stderr()).contains("-p/--project");

        // Offline mode without -p defaults to ./sdg-project.yaml (which fails cleanly if absent in repo root)
        ExecResult missingDefaultYaml = execCli("vend", "--local");
        assertThat(missingDefaultYaml.exitCode()).isNotZero();
        assertThat(missingDefaultYaml.stderr()).contains("sdg-project.yaml");

        // Invalid --rows <= 0 fails cleanly
        ExecResult badRows = execCli("vend", "--rows", "0");
        assertThat(badRows.exitCode()).isNotZero();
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
