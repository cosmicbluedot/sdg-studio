package dev.sdg.cli.cmd;

import dev.sdg.cli.CliContext;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Formats benchmark results for console summaries, structured JSON payloads, and Markdown report files.
 */
final class BenchmarkReportFormatter {

    private BenchmarkReportFormatter() {}

    static Map<String, Object> buildGenerationEntry(
            String fmt,
            int totalRows,
            long actualRows,
            long medianMs,
            double medianRps,
            double peakRps,
            long outputBytes
    ) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("sink", fmt);
        row.put("targetRows", totalRows);
        row.put("actualRows", actualRows);
        row.put("medianDurationMs", medianMs);
        row.put("medianRowsPerSec", Math.round(medianRps));
        row.put("peakRowsPerSec", Math.round(peakRps));
        row.put("outputMb", Math.round((outputBytes / (1024.0 * 1024.0)) * 100.0) / 100.0);
        return row;
    }

    static void printGenerationRow(
            CliContext ctx, String fmt, long actualRows, long medianMs, double medianRps, double peakRps
    ) {
        if (!ctx.json) {
            ctx.info(String.format("  [%-9s] %,9d rows -> median %,7d ms | %,9d rows/sec (peak %,9d/s)",
                    fmt, actualRows, medianMs, Math.round(medianRps), Math.round(peakRps)));
        }
    }

    static void printFpeResults(CliContext ctx, List<Map<String, Object>> fpeResults) {
        if (!ctx.json) {
            for (Map<String, Object> f : fpeResults) {
                ctx.info(String.format("  [%-30s] %,8d ops -> %,6d ms | %,10d ops/sec",
                        f.get("cipher"), f.get("operations"), f.get("durationMs"), f.get("opsPerSec")));
            }
        }
    }

    static void printJdbcResults(CliContext ctx, List<Map<String, Object>> jdbcResults) {
        if (!ctx.json) {
            for (Map<String, Object> j : jdbcResults) {
                ctx.info(String.format("  [JDBC %-11s] %,8d rows (%s) -> %,6d ms | %,9d rows/sec",
                        j.get("mode"), j.get("rowsLoaded"), j.get("loader"), j.get("durationMs"), j.get("rowsPerSec")));
            }
        }
    }

    static Map<String, Object> buildEnvironment(long seed, int warmupRuns, int measuredRuns) {
        Map<String, Object> env = new LinkedHashMap<>();
        env.put("timestampUtc", Instant.now().toString());
        env.put("os", System.getProperty("os.name") + " " + System.getProperty("os.version")
                + " (" + System.getProperty("os.arch") + ")");
        env.put("runtime", System.getProperty("java.vm.name") + " " + System.getProperty("java.version"));
        env.put("availableProcessors", Runtime.getRuntime().availableProcessors());
        env.put("maxMemoryMb", Math.round(Runtime.getRuntime().maxMemory() / (1024.0 * 1024.0)));
        env.put("seed", seed);
        env.put("warmupIterations", warmupRuns);
        env.put("measuredIterations", measuredRuns);
        return env;
    }

    static Map<String, Object> buildPayload(
            Map<String, Object> env,
            List<Map<String, Object>> generationResults,
            List<Map<String, Object>> fpeResults,
            List<Map<String, Object>> jdbcResults
    ) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("environment", env);
        payload.put("generation", generationResults);
        payload.put("fpe", fpeResults);
        if (!jdbcResults.isEmpty()) {
            payload.put("jdbcBulkLoad", jdbcResults);
        }
        return payload;
    }

    static void writeMarkdownIfRequested(
            CliContext ctx,
            Path markdownOut,
            Map<String, Object> env,
            List<Map<String, Object>> generationResults,
            List<Map<String, Object>> fpeResults,
            List<Map<String, Object>> jdbcResults
    ) throws IOException {
        if (markdownOut != null) {
            Path parentDir = markdownOut.getParent();
            if (parentDir != null) Files.createDirectories(parentDir);
            String markdown = BenchmarkMarkdownRenderer.renderStandardMarkdown(
                    env, generationResults, fpeResults, jdbcResults);
            Files.writeString(markdownOut, markdown);
            if (!ctx.json) ctx.info("Wrote Markdown benchmark report to " + markdownOut);
        }
    }
}
