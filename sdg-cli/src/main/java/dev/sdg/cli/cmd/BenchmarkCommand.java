package dev.sdg.cli.cmd;

import dev.sdg.cli.CliContext;
import dev.sdg.cli.SdgCli;
import dev.sdg.cli.SecretResolver;
import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.security.JdbcSecurityValidator;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.ParentCommand;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Callable;

/**
 * Reproducible multi-scale benchmark suite measuring SDG Studio throughput across:
 * <ul>
 *   <li>Multi-table relational generation (FKs + statistical distributions + CHECK constraints)
 *       to {@code IN_MEMORY}, {@code CSV}, {@code SQL}, {@code NDJSON}, and {@code PARQUET}.</li>
 *   <li>Bijective Format-Preserving Encryption ({@code FPE_CREDIT_CARD}, {@code FPE_SSN},
 *       {@code FPE_IBAN}, {@code FPE_FORMAT}).</li>
 *   <li>Optional live database ingestion comparing native bulk loader ({@code COPY FROM STDIN})
 *       against standard {@code JDBC_BATCH}.</li>
 * </ul>
 */
@Command(name = "benchmark", aliases = {"bench"},
        description = "Run reproducible multi-scale throughput benchmarks (generation, FPE crypto, optional DB COPY vs JDBC batch).")
public final class BenchmarkCommand implements Callable<Integer> {

    @ParentCommand SdgCli parent;

    @Option(names = "--rows", split = ",", defaultValue = "100000",
            description = "Comma-separated total row counts to benchmark (default: 100000)")
    List<Integer> rowTiers;

    @Option(names = "--formats", split = ",", defaultValue = "IN_MEMORY,CSV,SQL,NDJSON,PARQUET",
            description = "Comma-separated sinks: IN_MEMORY, CSV, SQL, NDJSON, PARQUET")
    List<String> formats;

    @Option(names = "--iterations", defaultValue = "3",
            description = "Measured iterations per workload (reports median; default: 3)")
    int iterations;

    @Option(names = "--warmup", defaultValue = "1",
            description = "Warmup iterations before timing (default: 1)")
    int warmup;

    @Option(names = "--fpe-ops", defaultValue = "100000",
            description = "Operations per FPE cipher benchmark (0 to skip; default: 100000)")
    int fpeOps;

    @Option(names = "--seed", defaultValue = "20260401",
            description = "Deterministic seed (default: 20260401)")
    long seed;

    @Option(names = "--jdbc-url", description = "Optional target JDBC URL for Native COPY vs JDBC_BATCH benchmark")
    String jdbcUrl;

    @Option(names = "--user", description = "JDBC username")
    String user;

    @Option(names = "--password", description = "JDBC password (or env:VAR / file:PATH / vault:...)")
    String password;

    @Option(names = "--password-env", description = "Environment variable holding JDBC password")
    String passwordEnv;

    @Option(names = "--jdbc-rows", defaultValue = "100000",
            description = "Total rows for optional JDBC Native vs Batch comparison (default: 100000)")
    int jdbcRows;

    @Option(names = "--profile", defaultValue = "standard",
            description = "Benchmark profile: standard (2-table) or enterprise (multi-schema chaos estate; default: standard)")
    String profile;

    @Option(names = "--tables", defaultValue = "3000",
            description = "Enterprise profile: total table count across 12 schemas (default: 3000)")
    int enterpriseTables;

    @Option(names = "--rules-per-type", defaultValue = "100",
            description = "Enterprise profile: instances per business rule family (default: 100)")
    int rulesPerType;

    @Option(names = "--dialect", defaultValue = "POSTGRESQL", description = "Enterprise profile SQL dialect: POSTGRESQL, MYSQL, SQL_SERVER, ORACLE, DB2_LUW, DB2_ZOS") DialectType enterpriseDialect;
    @Option(names = "--workers", description = "Parallel worker threads for enterprise components (1 = single-threaded, 0 = auto)") Integer workers;
    @Option(names = "--markdown", description = "Optional path to write a Markdown benchmark report") Path markdownOut;

    @Option(names = "--compare-baseline",
            description = "JSON baseline file from a previous 'sdg benchmark --json' run for A/B throughput regression gating")
    Path compareBaseline;

    @Option(names = "--max-regression-pct", defaultValue = "10.0",
            description = "Maximum allowed median throughput drop percent vs baseline before failing with exit code 1 (default: 10.0)")
    double maxRegressionPct;

    @Override
    public Integer call() throws Exception {
        CliContext ctx = parent.ctx;
        if ("enterprise".equalsIgnoreCase(profile)) {
            long targetRows = (rowTiers != null && !rowTiers.isEmpty())
                    ? rowTiers.getFirst().longValue() : 5_000_000L;
            String resolvedPass = SecretResolver.resolve(password, passwordEnv, false, Path.of("."));
            return EnterpriseBenchmarkRunner.run(
                    ctx, enterpriseTables, rulesPerType, targetRows, enterpriseDialect,
                    formats, seed, workers, jdbcUrl, user, resolvedPass, markdownOut);
        }
        Map<String, Double> baselineByFormat = null;
        if (compareBaseline != null) {
            if (Double.isNaN(maxRegressionPct) || Double.isInfinite(maxRegressionPct) || maxRegressionPct < 0.0) {
                throw new IllegalArgumentException(
                        "--max-regression-pct must be a finite number >= 0, got: " + maxRegressionPct);
            }
            baselineByFormat = BenchmarkRegressionGate.loadBaseline(compareBaseline);
        }
        int measuredRuns = Math.max(1, iterations);
        int warmupRuns = Math.max(0, warmup);

        SchemaModel schema = StandardBenchmarkSuite.parseSchema();
        List<Map<String, Object>> generationResults = new ArrayList<>();
        List<Map<String, Object>> fpeResults = new ArrayList<>();
        List<Map<String, Object>> jdbcResults = new ArrayList<>();

        Path tempRoot = Files.createTempDirectory("sdg-bench-");
        try {
            // 1. Multi-table relational generation benchmarks across tiers and sinks
            for (int totalRows : rowTiers) {
                int customerRows = Math.max(100, totalRows / 10);
                int txnRows = Math.max(100, totalRows - customerRows);
                ProjectConfig cfg = StandardBenchmarkSuite.buildBenchmarkConfig(customerRows, txnRows, seed);

                for (String rawFmt : formats) {
                    String fmt = rawFmt.trim().toUpperCase(Locale.ROOT);
                    if (fmt.isEmpty()) continue;

                    for (int w = 0; w < warmupRuns; w++) {
                        StandardBenchmarkSuite.runSingleGeneration(schema, cfg, fmt, tempRoot.resolve("warmup-" + fmt));
                    }

                    List<Long> durationsMs = new ArrayList<>();
                    List<Double> rates = new ArrayList<>();
                    long actualRows = 0;
                    long outputBytes = 0;

                    for (int i = 0; i < measuredRuns; i++) {
                        Path iterDir = tempRoot.resolve("iter-" + totalRows + "-" + fmt + "-" + i);
                        StandardBenchmarkSuite.SingleRunResult r =
                                StandardBenchmarkSuite.runSingleGeneration(schema, cfg, fmt, iterDir);
                        durationsMs.add(r.durationMs());
                        rates.add(r.rowsPerSecond());
                        actualRows = r.rowsGenerated();
                        outputBytes = r.outputBytes();
                        StandardBenchmarkSuite.deleteRecursively(iterDir);
                    }

                    long medianMs = StandardBenchmarkSuite.medianLong(durationsMs);
                    double medianRps = StandardBenchmarkSuite.medianDouble(rates);
                    double peakRps = rates.stream().mapToDouble(Double::doubleValue).max().orElse(medianRps);

                    generationResults.add(BenchmarkReportFormatter.buildGenerationEntry(
                            fmt, totalRows, actualRows, medianMs, medianRps, peakRps, outputBytes));
                    BenchmarkReportFormatter.printGenerationRow(ctx, fmt, actualRows, medianMs, medianRps, peakRps);
                }
            }

            // 2. Bijective Format-Preserving Encryption (FPE) throughput
            if (fpeOps > 0) {
                fpeResults.addAll(StandardBenchmarkSuite.runFpeSuite(seed, fpeOps, warmupRuns));
                BenchmarkReportFormatter.printFpeResults(ctx, fpeResults);
            }

            // 3. Optional live JDBC Native Bulk Loader vs JDBC_BATCH comparison
            if (jdbcUrl != null && !jdbcUrl.isBlank()) {
                JdbcSecurityValidator.validateJdbcUrl(jdbcUrl);
                String resolvedPass = SecretResolver.resolve(password, passwordEnv, false, Path.of("."));
                jdbcResults.addAll(StandardBenchmarkSuite.benchmarkJdbcBulkLoad(
                        schema, jdbcUrl, user, resolvedPass, jdbcRows, seed, tempRoot));
                BenchmarkReportFormatter.printJdbcResults(ctx, jdbcResults);
            }
        } finally {
            StandardBenchmarkSuite.deleteRecursively(tempRoot);
        }

        Map<String, Object> env = BenchmarkReportFormatter.buildEnvironment(seed, warmupRuns, measuredRuns);
        Map<String, Object> payload = BenchmarkReportFormatter.buildPayload(env, generationResults, fpeResults, jdbcResults);
        BenchmarkReportFormatter.writeMarkdownIfRequested(ctx, markdownOut, env, generationResults, fpeResults, jdbcResults);

        int exitCode = 0;
        if (baselineByFormat != null) {
            BenchmarkRegressionGate.RegressionReport regression = BenchmarkRegressionGate.evaluate(
                    compareBaseline, baselineByFormat, generationResults, maxRegressionPct);
            payload.put("regression", regression.toMap());
            BenchmarkRegressionGate.printReport(ctx, regression);
            if (!regression.passed()) {
                exitCode = 1;
            }
        }

        if (ctx.json) {
            ctx.printJson(payload);
        }
        return exitCode;
    }
}
