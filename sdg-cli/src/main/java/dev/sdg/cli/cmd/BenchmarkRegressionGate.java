package dev.sdg.cli.cmd;

import dev.sdg.cli.CliContext;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Evaluates A/B benchmark throughput regressions against a previously recorded
 * {@code sdg benchmark --json} baseline file.
 */
public final class BenchmarkRegressionGate {

    private static final double EPSILON = 1e-9;

    private BenchmarkRegressionGate() {}

    public record FormatDelta(
            String format,
            long baselineRowsPerSec,
            long currentRowsPerSec,
            double deltaPct,
            boolean regressed
    ) {
        public Map<String, Object> toMap() {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("format", format);
            map.put("baselineRowsPerSec", baselineRowsPerSec);
            map.put("currentRowsPerSec", currentRowsPerSec);
            map.put("deltaPct", deltaPct);
            map.put("status", regressed ? "REGRESSED" : "PASS");
            map.put("regressed", regressed);
            return map;
        }
    }

    public record RegressionReport(
            String baselinePath,
            double maxRegressionPct,
            boolean passed,
            int comparedFormats,
            int regressedFormats,
            List<FormatDelta> comparisons
    ) {
        public RegressionReport {
            comparisons = List.copyOf(comparisons);
        }

        public Map<String, Object> toMap() {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("baselinePath", baselinePath);
            map.put("maxRegressionPct", maxRegressionPct);
            map.put("passed", passed);
            map.put("comparedFormats", comparedFormats);
            map.put("regressedFormats", regressedFormats);
            map.put("comparisons", comparisons.stream().map(FormatDelta::toMap).toList());
            return map;
        }
    }

    public static Map<String, Double> loadBaseline(Path baselinePath) throws IOException {
        if (baselinePath == null || !Files.exists(baselinePath) || !Files.isRegularFile(baselinePath)) {
            throw new IllegalArgumentException("Benchmark baseline file not found: " + baselinePath);
        }
        String raw = Files.readString(baselinePath, StandardCharsets.UTF_8);
        if (raw.isBlank()) {
            throw new IllegalArgumentException("Benchmark baseline file is empty: " + baselinePath);
        }
        JsonNode root;
        try {
            root = CliContext.JSON.readTree(raw);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException(
                    "Invalid JSON in benchmark baseline file: " + baselinePath + " (" + e.getMessage() + ")", e);
        }
        JsonNode generation = root != null ? root.get("generation") : null;
        if (generation == null || !generation.isArray() || generation.isEmpty()) {
            throw new IllegalArgumentException(
                    "Benchmark baseline file contains no 'generation' entries: " + baselinePath);
        }

        Map<String, List<Double>> samplesByFormat = new LinkedHashMap<>();
        for (JsonNode entry : generation) {
            JsonNode sinkNode = entry.get("sink");
            if (sinkNode == null || sinkNode.isNull()) {
                sinkNode = entry.get("format");
            }
            JsonNode rpsNode = entry.get("medianRowsPerSec");
            if (rpsNode == null || rpsNode.isNull()) {
                rpsNode = entry.get("rowsPerSec");
            }
            if (sinkNode == null || sinkNode.isNull() || rpsNode == null || !rpsNode.isNumber()) {
                continue;
            }
            String format = normalizeFormat(sinkNode.asString());
            double rps = rpsNode.asDouble();
            if (!format.isEmpty() && rps > 0.0) {
                samplesByFormat.computeIfAbsent(format, k -> new ArrayList<>()).add(rps);
            }
        }
        if (samplesByFormat.isEmpty()) {
            throw new IllegalArgumentException(
                    "Benchmark baseline file contains no valid format throughput entries: " + baselinePath);
        }

        Map<String, Double> baselineByFormat = new LinkedHashMap<>();
        for (Map.Entry<String, List<Double>> e : samplesByFormat.entrySet()) {
            baselineByFormat.put(e.getKey(), StandardBenchmarkSuite.medianDouble(e.getValue()));
        }
        return baselineByFormat;
    }

    public static RegressionReport evaluate(
            Path baselinePath,
            List<Map<String, Object>> currentGenerationResults,
            double maxRegressionPct
    ) throws IOException {
        Map<String, Double> baseline = loadBaseline(baselinePath);
        return evaluate(baselinePath, baseline, currentGenerationResults, maxRegressionPct);
    }

    public static RegressionReport evaluate(
            Path baselinePath,
            Map<String, Double> baselineByFormat,
            List<Map<String, Object>> currentGenerationResults,
            double maxRegressionPct
    ) {
        if (Double.isNaN(maxRegressionPct) || Double.isInfinite(maxRegressionPct) || maxRegressionPct < 0.0) {
            throw new IllegalArgumentException(
                    "maxRegressionPct must be a finite number >= 0, got: " + maxRegressionPct);
        }

        Map<String, List<Double>> currentSamples = new LinkedHashMap<>();
        if (currentGenerationResults != null) {
            for (Map<String, Object> row : currentGenerationResults) {
                Object rawSink = row.get("sink");
                Object rawRps = row.get("medianRowsPerSec");
                if (rawRps == null) {
                    rawRps = row.get("rowsPerSec");
                }
                if (!(rawSink instanceof String sinkStr) || !(rawRps instanceof Number rpsNum)) {
                    continue;
                }
                String format = normalizeFormat(sinkStr);
                double rps = rpsNum.doubleValue();
                if (!format.isEmpty() && rps >= 0.0) {
                    currentSamples.computeIfAbsent(format, k -> new ArrayList<>()).add(rps);
                }
            }
        }

        List<FormatDelta> comparisons = new ArrayList<>();
        int regressedCount = 0;
        for (Map.Entry<String, List<Double>> entry : currentSamples.entrySet()) {
            String format = entry.getKey();
            Double baselineRps = baselineByFormat.get(format);
            if (baselineRps == null || baselineRps <= 0.0) {
                continue;
            }
            double currentRps = StandardBenchmarkSuite.medianDouble(entry.getValue());
            double rawDeltaPct = ((currentRps - baselineRps) / baselineRps) * 100.0;
            double roundedDeltaPct = Math.round(rawDeltaPct * 100.0) / 100.0;
            boolean regressed = (-rawDeltaPct) > (maxRegressionPct + EPSILON);
            if (regressed) {
                regressedCount++;
            }
            comparisons.add(new FormatDelta(
                    format,
                    Math.round(baselineRps),
                    Math.round(currentRps),
                    roundedDeltaPct,
                    regressed
            ));
        }

        return new RegressionReport(
                baselinePath != null ? baselinePath.toString() : "",
                maxRegressionPct,
                regressedCount == 0,
                comparisons.size(),
                regressedCount,
                comparisons
        );
    }

    public static void printReport(CliContext ctx, RegressionReport report) {
        if (ctx.json || report == null) {
            return;
        }
        ctx.info("");
        ctx.info(ctx.bold("Throughput Regression Gate")
                + " (baseline: " + report.baselinePath()
                + ", max regression: " + String.format(Locale.ROOT, "%.1f%%", report.maxRegressionPct()) + ")");
        if (report.comparisons().isEmpty()) {
            ctx.info("  No matching formats found in baseline.");
            return;
        }
        ctx.info(String.format(Locale.ROOT, "  %-10s %14s %14s %10s  %s",
                "Format", "Baseline r/s", "Current r/s", "Delta", "Status"));
        ctx.info("  " + "-".repeat(62));
        for (FormatDelta d : report.comparisons()) {
            String deltaStr = String.format(Locale.ROOT, "%+.2f%%", d.deltaPct());
            String status = d.regressed() ? ctx.errTag("REGRESSED") : ctx.okTag("PASS");
            ctx.info(String.format(Locale.ROOT, "  %-10s %,14d %,14d %10s  %s",
                    d.format(), d.baselineRowsPerSec(), d.currentRowsPerSec(), deltaStr, status));
        }
        if (report.passed()) {
            ctx.info(ctx.okTag("PASS") + ": All " + report.comparedFormats()
                    + " matched format(s) within "
                    + String.format(Locale.ROOT, "%.1f%%", report.maxRegressionPct())
                    + " regression threshold.");
        } else {
            ctx.error(ctx.errTag("FAIL") + ": " + report.regressedFormats() + " of " + report.comparedFormats()
                    + " format(s) regressed beyond -"
                    + String.format(Locale.ROOT, "%.1f%%", report.maxRegressionPct()) + ".");
        }
    }

    private static String normalizeFormat(String raw) {
        return raw == null ? "" : raw.trim().toUpperCase(Locale.ROOT);
    }
}
