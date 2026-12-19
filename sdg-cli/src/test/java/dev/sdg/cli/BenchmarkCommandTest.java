package dev.sdg.cli;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

class BenchmarkCommandTest {

    @Test
    void runsDeterministicGenerationAndFpeBenchmarkWithJsonAndMarkdown(@TempDir Path tmp) throws Exception {
        Path mdReport = tmp.resolve("benchmarks.md");
        ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
        PrintStream prevOut = System.out;
        try {
            System.setOut(new PrintStream(outBuf, true, StandardCharsets.UTF_8));
            int exit = new CommandLine(new SdgCli()).execute(
                    "--json",
                    "benchmark",
                    "--rows", "2000",
                    "--formats", "IN_MEMORY,CSV",
                    "--warmup", "0",
                    "--iterations", "1",
                    "--fpe-ops", "1000",
                    "--markdown", mdReport.toString()
            );
            assertThat(exit).isZero();
        } finally {
            System.setOut(prevOut);
        }

        String json = outBuf.toString(StandardCharsets.UTF_8);
        assertThat(json).contains("\"generation\"").contains("\"IN_MEMORY\"").contains("\"CSV\"");
        assertThat(json).contains("\"fpe\"").contains("FPE_CREDIT_CARD").contains("FPE_IBAN");
        assertThat(mdReport).exists();
        assertThat(Files.readString(mdReport))
                .contains("SDG Studio — Reproducible Scale Benchmarks")
                .contains("IN_MEMORY")
                .contains("FPE_CREDIT_CARD");
    }
}
