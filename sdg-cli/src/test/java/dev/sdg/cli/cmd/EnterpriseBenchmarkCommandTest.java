package dev.sdg.cli.cmd;

import dev.sdg.cli.SdgCli;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies the reproducible {@code sdg benchmark --profile enterprise} CLI command across
 * JSON output, console output, Markdown rendering, and all streaming export sinks.
 */
class EnterpriseBenchmarkCommandTest {

    @Test
    void enterpriseProfileRunsAllSinksWithJsonAndMarkdownReport(@TempDir Path tempDir) throws Exception {
        Path mdOut = tempDir.resolve("enterprise-report.md");
        ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
        PrintStream prevOut = System.out;
        try {
            System.setOut(new PrintStream(outBuf, true, StandardCharsets.UTF_8));
            int exit = new CommandLine(new SdgCli()).execute(
                    "--json",
                    "benchmark",
                    "--profile", "enterprise",
                    "--tables", "30",
                    "--rules-per-type", "2",
                    "--rows", "600",
                    "--formats", "IN_MEMORY,CSV,SQL,NDJSON,PARQUET",
                    "--dialect", "POSTGRESQL",
                    "--markdown", mdOut.toString()
            );
            assertThat(exit).isZero();
        } finally {
            System.setOut(prevOut);
        }

        String json = outBuf.toString(StandardCharsets.UTF_8);
        assertThat(json)
                .contains("\"profile\" : \"enterprise\"")
                .contains("\"tables\" : 30")
                .contains("\"invariantsFailed\" : 0")
                .contains("\"allInvariantsPassed\" : true")
                .contains("\"PARQUET\"");

        assertThat(mdOut).exists();
        String markdown = Files.readString(mdOut);
        assertThat(markdown)
                .contains("Enterprise Chaos Benchmark")
                .contains("IN_MEMORY")
                .contains("PARQUET");
    }

    @Test
    void enterpriseProfilePrintsHumanReadableSummary() {
        ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
        PrintStream prevOut = System.out;
        try {
            System.setOut(new PrintStream(outBuf, true, StandardCharsets.UTF_8));
            int exit = new CommandLine(new SdgCli()).execute(
                    "benchmark",
                    "--profile", "enterprise",
                    "--tables", "15",
                    "--rules-per-type", "1",
                    "--rows", "300",
                    "--formats", "IN_MEMORY",
                    "--dialect", "POSTGRESQL"
            );
            assertThat(exit).isZero();
        } finally {
            System.setOut(prevOut);
        }

        String text = outBuf.toString(StandardCharsets.UTF_8);
        assertThat(text)
                .contains("Enterprise Chaos Benchmark: 15 tables")
                .contains("[IN_MEMORY]")
                .contains("invariants=7/7 passed");
    }
}
