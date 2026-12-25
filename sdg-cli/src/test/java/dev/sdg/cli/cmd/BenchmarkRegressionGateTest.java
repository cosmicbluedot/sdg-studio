package dev.sdg.cli.cmd;

import dev.sdg.cli.CliContext;
import dev.sdg.cli.SdgCli;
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
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

class BenchmarkRegressionGateTest {

    private record ExecResult(int exitCode, String stdout, String stderr) {}

    @Test
    void passesWhenThroughputDropIsWithinTenPercentThreshold(@TempDir Path tempDir) throws Exception {
        Path baseline = writeBaseline(tempDir, """
                {
                  "generation": [
                    {"sink": "IN_MEMORY", "medianRowsPerSec": 100000},
                    {"sink": "PARQUET", "medianRowsPerSec": 50000}
                  ]
                }
                """);

        List<Map<String, Object>> current = List.of(
                Map.of("sink", "IN_MEMORY", "medianRowsPerSec", 92000L),
                Map.of("sink", "PARQUET", "medianRowsPerSec", 45000L)
        );

        BenchmarkRegressionGate.RegressionReport report =
                BenchmarkRegressionGate.evaluate(baseline, current, 10.0);

        assertThat(report.passed()).isTrue();
        assertThat(report.comparedFormats()).isEqualTo(2);
        assertThat(report.regressedFormats()).isZero();
        assertThat(report.comparisons()).hasSize(2);
        assertThat(report.comparisons().get(0).deltaPct()).isCloseTo(-8.0, within(0.01));
        assertThat(report.comparisons().get(0).regressed()).isFalse();
        assertThat(report.comparisons().get(1).deltaPct()).isCloseTo(-10.0, within(0.01));
        assertThat(report.comparisons().get(1).regressed()).isFalse();
    }

    @Test
    void failsWhenAnyMatchingFormatDropsBeyondThreshold(@TempDir Path tempDir) throws Exception {
        Path baseline = writeBaseline(tempDir, """
                {
                  "generation": [
                    {"sink": "IN_MEMORY", "medianRowsPerSec": 100000},
                    {"sink": "PARQUET", "medianRowsPerSec": 50000}
                  ]
                }
                """);

        List<Map<String, Object>> current = List.of(
                Map.of("sink", "IN_MEMORY", "medianRowsPerSec", 98000L),
                Map.of("sink", "PARQUET", "medianRowsPerSec", 42000L)
        );

        BenchmarkRegressionGate.RegressionReport report =
                BenchmarkRegressionGate.evaluate(baseline, current, 10.0);

        assertThat(report.passed()).isFalse();
        assertThat(report.comparedFormats()).isEqualTo(2);
        assertThat(report.regressedFormats()).isEqualTo(1);
        assertThat(report.comparisons().get(0).regressed()).isFalse();
        assertThat(report.comparisons().get(1).format()).isEqualTo("PARQUET");
        assertThat(report.comparisons().get(1).deltaPct()).isCloseTo(-16.0, within(0.01));
        assertThat(report.comparisons().get(1).regressed()).isTrue();

        Map<String, Object> serialized = report.toMap();
        assertThat(serialized.get("passed")).isEqualTo(false);
        assertThat(serialized.get("regressedFormats")).isEqualTo(1);
    }

    @Test
    void passesWhenThroughputImprovesByTwentyFivePercent(@TempDir Path tempDir) throws Exception {
        Path baseline = writeBaseline(tempDir, """
                {
                  "generation": [
                    {"sink": "IN_MEMORY", "medianRowsPerSec": 80000},
                    {"sink": "CSV", "medianRowsPerSec": 40000}
                  ]
                }
                """);

        List<Map<String, Object>> current = List.of(
                Map.of("sink", "IN_MEMORY", "medianRowsPerSec", 100000L),
                Map.of("sink", "CSV", "medianRowsPerSec", 50000L),
                Map.of("sink", "PARQUET", "medianRowsPerSec", 30000L)
        );

        BenchmarkRegressionGate.RegressionReport report =
                BenchmarkRegressionGate.evaluate(baseline, current, 10.0);

        assertThat(report.passed()).isTrue();
        assertThat(report.comparedFormats()).isEqualTo(2);
        assertThat(report.regressedFormats()).isZero();
        assertThat(report.comparisons()).allSatisfy(delta -> {
            assertThat(delta.deltaPct()).isCloseTo(25.0, within(0.01));
            assertThat(delta.regressed()).isFalse();
        });
    }

    @Test
    void rejectsMissingEmptyMalformedAndThresholdInvalidInputs(@TempDir Path tempDir) throws Exception {
        Path missing = tempDir.resolve("does-not-exist.json");
        assertThatThrownBy(() -> BenchmarkRegressionGate.loadBaseline(missing))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("not found");

        assertThatThrownBy(() -> BenchmarkRegressionGate.loadBaseline(null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("not found");

        Path empty = writeBaseline(tempDir, "   \n");
        assertThatThrownBy(() -> BenchmarkRegressionGate.loadBaseline(empty))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("empty");

        Path invalidJson = writeBaseline(tempDir, "{not-valid-json");
        assertThatThrownBy(() -> BenchmarkRegressionGate.loadBaseline(invalidJson))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Invalid JSON");

        Path noGen = writeBaseline(tempDir, "{\"environment\": {}}");
        assertThatThrownBy(() -> BenchmarkRegressionGate.loadBaseline(noGen))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("no 'generation' entries");

        Path zeroRps = writeBaseline(tempDir, "{\"generation\": [{\"sink\": \"CSV\", \"medianRowsPerSec\": 0}]}");
        assertThatThrownBy(() -> BenchmarkRegressionGate.loadBaseline(zeroRps))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("no valid format throughput entries");

        Path valid = writeBaseline(tempDir, "{\"generation\": [{\"sink\": \"CSV\", \"medianRowsPerSec\": 1000}]}");
        assertThatThrownBy(() -> BenchmarkRegressionGate.evaluate(valid, List.of(), -1.0))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("maxRegressionPct");
    }

    @Test
    void handlesUnmatchedFormatsAndTextRenderingGracefully(@TempDir Path tempDir) throws Exception {
        Path baseline = writeBaseline(tempDir, """
                {
                  "generation": [
                    {"format": "SQL", "rowsPerSec": 10000}
                  ]
                }
                """);

        BenchmarkRegressionGate.RegressionReport unmatched = BenchmarkRegressionGate.evaluate(
                baseline, List.of(Map.of("sink", "PARQUET", "rowsPerSec", 9000L)), 10.0);
        assertThat(unmatched.passed()).isTrue();
        assertThat(unmatched.comparedFormats()).isZero();

        CliContext ctx = new CliContext();
        ctx.noColor = true;
        String output = captureStdout(() -> BenchmarkRegressionGate.printReport(ctx, unmatched));
        assertThat(output).contains("Throughput Regression Gate").contains("No matching formats found in baseline.");
    }

    @Test
    void cliBenchmarkCompareBaselinePassesAndFailsInJsonAndTextModes(@TempDir Path tempDir) throws Exception {
        // 1. Passing baseline (very low baseline throughput so current run clearly passes)
        Path passingBaseline = writeBaseline(tempDir.resolve("pass-base.json"), """
                {
                  "generation": [
                    {"sink": "IN_MEMORY", "medianRowsPerSec": 100}
                  ]
                }
                """);

        ExecResult jsonPass = execCli(
                "--json",
                "benchmark",
                "--rows", "200",
                "--formats", "IN_MEMORY",
                "--warmup", "0",
                "--iterations", "1",
                "--fpe-ops", "0",
                "--compare-baseline", passingBaseline.toString(),
                "--max-regression-pct", "10.0"
        );
        assertThat(jsonPass.exitCode()).as("stderr=%s", jsonPass.stderr()).isZero();
        JsonNode passRoot = CliContext.JSON.readTree(jsonPass.stdout());
        JsonNode passReg = passRoot.get("regression");
        assertThat(passReg).isNotNull();
        assertThat(passReg.get("passed").asBoolean()).isTrue();
        assertThat(passReg.get("comparedFormats").asInt()).isEqualTo(1);
        assertThat(passReg.get("comparisons").get(0).get("format").asString()).isEqualTo("IN_MEMORY");
        assertThat(passReg.get("comparisons").get(0).get("deltaPct").asDouble()).isGreaterThan(0.0);

        // 2. Failing baseline (impossibly high baseline throughput so current run regresses > 10%)
        Path failingBaseline = writeBaseline(tempDir.resolve("fail-base.json"), """
                {
                  "generation": [
                    {"sink": "IN_MEMORY", "medianRowsPerSec": 999999999999}
                  ]
                }
                """);

        ExecResult textFail = execCli(
                "--no-color",
                "benchmark",
                "--rows", "200",
                "--formats", "IN_MEMORY",
                "--warmup", "0",
                "--iterations", "1",
                "--fpe-ops", "0",
                "--compare-baseline", failingBaseline.toString(),
                "--max-regression-pct", "10.0"
        );
        assertThat(textFail.exitCode()).isEqualTo(1);
        assertThat(textFail.stdout())
                .contains("Throughput Regression Gate")
                .contains("IN_MEMORY")
                .contains("REGRESSED");
        assertThat(textFail.stderr()).contains("FAIL");

        ExecResult jsonFail = execCli(
                "--json",
                "benchmark",
                "--rows", "200",
                "--formats", "IN_MEMORY",
                "--warmup", "0",
                "--iterations", "1",
                "--fpe-ops", "0",
                "--compare-baseline", failingBaseline.toString(),
                "--max-regression-pct", "10.0"
        );
        assertThat(jsonFail.exitCode()).isEqualTo(1);
        JsonNode failRoot = CliContext.JSON.readTree(jsonFail.stdout());
        assertThat(failRoot.get("regression").get("passed").asBoolean()).isFalse();
        assertThat(failRoot.get("regression").get("regressedFormats").asInt()).isEqualTo(1);

        // 3. Passing text mode + missing baseline error path
        ExecResult textPass = execCli(
                "--no-color",
                "benchmark",
                "--rows", "200",
                "--formats", "IN_MEMORY",
                "--warmup", "0",
                "--iterations", "1",
                "--fpe-ops", "0",
                "--compare-baseline", passingBaseline.toString()
        );
        assertThat(textPass.exitCode()).isZero();
        assertThat(textPass.stdout()).contains("Throughput Regression Gate").contains("PASS");

        ExecResult missingRes = execCli(
                "benchmark",
                "--rows", "200",
                "--formats", "IN_MEMORY",
                "--warmup", "0",
                "--iterations", "1",
                "--fpe-ops", "0",
                "--compare-baseline", tempDir.resolve("missing.json").toString()
        );
        assertThat(missingRes.exitCode()).isEqualTo(1);
    }

    private static Path writeBaseline(Path dir, String content) throws IOException {
        Path path = Files.isDirectory(dir) ? dir.resolve("baseline-" + System.nanoTime() + ".json") : dir;
        Files.writeString(path, content, StandardCharsets.UTF_8);
        return path;
    }

    private static String captureStdout(Runnable action) {
        PrintStream orig = System.out;
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        System.setOut(new PrintStream(buf, true, StandardCharsets.UTF_8));
        try {
            action.run();
        } finally {
            System.setOut(orig);
        }
        return buf.toString(StandardCharsets.UTF_8);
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
