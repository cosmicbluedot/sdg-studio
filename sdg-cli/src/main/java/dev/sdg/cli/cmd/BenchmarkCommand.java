package dev.sdg.cli.cmd;

import dev.sdg.cli.CliContext;
import dev.sdg.cli.SdgCli;
import dev.sdg.cli.SecretResolver;
import dev.sdg.core.config.ColumnRuleConfig;
import dev.sdg.core.config.FpeColumnConfig;
import dev.sdg.core.config.GeneratorType;
import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.TableConfig;
import dev.sdg.core.dialect.DialectRegistry;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.generator.ExistingKeyProvider;
import dev.sdg.core.generator.FormatPreservingCipher;
import dev.sdg.core.generator.GeneratedRow;
import dev.sdg.core.generator.QualityReport;
import dev.sdg.core.generator.RowSink;
import dev.sdg.core.generator.SyntheticDataGenerator;
import dev.sdg.core.parser.DdlSchemaParser;
import dev.sdg.core.planner.DependencyPlanner;
import dev.sdg.core.planner.GenerationPlan;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.security.JdbcSecurityValidator;
import dev.sdg.exporters.BulkLoadMode;
import dev.sdg.exporters.BulkLoadOptions;
import dev.sdg.exporters.BulkLoadReport;
import dev.sdg.exporters.CompositeRowSink;
import dev.sdg.exporters.CsvExporter;
import dev.sdg.exporters.JdbcBatchExporter;
import dev.sdg.exporters.JsonExporter;
import dev.sdg.exporters.SqlScriptExporter;
import dev.sdg.exporters.parquet.ParquetExporter;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.ParentCommand;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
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

    private static final String BENCH_DDL = """
            CREATE TABLE bench_customers (
                customer_id BIGINT NOT NULL PRIMARY KEY,
                tier VARCHAR(16) NOT NULL CHECK (tier IN ('STANDARD', 'GOLD', 'PLATINUM')),
                country_code CHAR(2) NOT NULL,
                risk_score INTEGER NOT NULL CHECK (risk_score BETWEEN 300 AND 850),
                created_on DATE NOT NULL
            );
            CREATE TABLE bench_transactions (
                txn_id BIGINT NOT NULL PRIMARY KEY,
                customer_id BIGINT NOT NULL REFERENCES bench_customers(customer_id),
                channel VARCHAR(12) NOT NULL CHECK (channel IN ('CARD', 'ACH', 'WIRE', 'MOBILE')),
                amount DECIMAL(12, 2) NOT NULL CHECK (amount > 0),
                currency CHAR(3) NOT NULL,
                txn_date DATE NOT NULL,
                merchant_ref VARCHAR(24) NOT NULL
            );
            """;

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

    @Option(names = "--markdown", description = "Optional path to write a Markdown benchmark report")
    Path markdownOut;

    @Override
    public Integer call() throws Exception {
        CliContext ctx = parent.ctx;
        int measuredRuns = Math.max(1, iterations);
        int warmupRuns = Math.max(0, warmup);

        SchemaModel schema = new DdlSchemaParser().parse(BENCH_DDL, DialectType.POSTGRESQL);
        List<Map<String, Object>> generationResults = new ArrayList<>();
        List<Map<String, Object>> fpeResults = new ArrayList<>();
        List<Map<String, Object>> jdbcResults = new ArrayList<>();

        Path tempRoot = Files.createTempDirectory("sdg-bench-");
        try {
            // 1. Multi-table relational generation benchmarks across tiers and sinks
            for (int totalRows : rowTiers) {
                int customerRows = Math.max(100, totalRows / 10);
                int txnRows = Math.max(100, totalRows - customerRows);
                ProjectConfig cfg = buildBenchmarkConfig(customerRows, txnRows, seed);

                for (String rawFmt : formats) {
                    String fmt = rawFmt.trim().toUpperCase(Locale.ROOT);
                    if (fmt.isEmpty()) continue;

                    for (int w = 0; w < warmupRuns; w++) {
                        runSingleGeneration(schema, cfg, fmt, tempRoot.resolve("warmup-" + fmt));
                    }

                    List<Long> durationsMs = new ArrayList<>();
                    List<Double> rates = new ArrayList<>();
                    long actualRows = 0;
                    long outputBytes = 0;

                    for (int i = 0; i < measuredRuns; i++) {
                        Path iterDir = tempRoot.resolve("iter-" + totalRows + "-" + fmt + "-" + i);
                        SingleRunResult r = runSingleGeneration(schema, cfg, fmt, iterDir);
                        durationsMs.add(r.durationMs);
                        rates.add(r.rowsPerSecond);
                        actualRows = r.rowsGenerated;
                        outputBytes = r.outputBytes;
                        deleteRecursively(iterDir);
                    }

                    long medianMs = medianLong(durationsMs);
                    double medianRps = medianDouble(rates);
                    double peakRps = rates.stream().mapToDouble(Double::doubleValue).max().orElse(medianRps);

                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("sink", fmt);
                    row.put("targetRows", totalRows);
                    row.put("actualRows", actualRows);
                    row.put("medianDurationMs", medianMs);
                    row.put("medianRowsPerSec", Math.round(medianRps));
                    row.put("peakRowsPerSec", Math.round(peakRps));
                    row.put("outputMb", Math.round((outputBytes / (1024.0 * 1024.0)) * 100.0) / 100.0);
                    generationResults.add(row);
                    if (!ctx.json) {
                        ctx.info(String.format("  [%-9s] %,9d rows -> median %,7d ms | %,9d rows/sec (peak %,9d/s)",
                                fmt, actualRows, medianMs, Math.round(medianRps), Math.round(peakRps)));
                    }
                }
            }

            // 2. Bijective Format-Preserving Encryption (FPE) throughput
            if (fpeOps > 0) {
                FormatPreservingCipher cipher = new FormatPreservingCipher(seed, "sdg-benchmark-salt");
                FpeColumnConfig ccCfg = new FpeColumnConfig();
                ccCfg.setPreservePrefix(6);
                ccCfg.setPreserveCheckDigit(true);
                FpeColumnConfig ibanCfg = new FpeColumnConfig();
                ibanCfg.setPreserveCheckDigit(true);

                fpeResults.add(benchmarkFpe("FPE_CREDIT_CARD (Luhn, BIN-6)", fpeOps, warmupRuns,
                        i -> cipher.encryptCreditCard("4532-1198-7654-3210", ccCfg, "pan:" + (i & 15))));
                fpeResults.add(benchmarkFpe("FPE_SSN (9-digit)", fpeOps, warmupRuns,
                        i -> cipher.encryptFormat("123-45-6789", "ssn:" + (i & 15), 0, 0)));
                fpeResults.add(benchmarkFpe("FPE_IBAN (ISO 7064 mod-97)", fpeOps, warmupRuns,
                        i -> cipher.encryptIban("DE89370400440532013000", ibanCfg, "iban:" + (i & 15))));
                fpeResults.add(benchmarkFpe("FPE_FORMAT (Alphanumeric SKU)", fpeOps, warmupRuns,
                        i -> cipher.encryptFormat("ACCT-8492-XK9Q", "sku:" + (i & 15), 4, 0)));

                if (!ctx.json) {
                    for (Map<String, Object> f : fpeResults) {
                        ctx.info(String.format("  [%-30s] %,8d ops -> %,6d ms | %,10d ops/sec",
                                f.get("cipher"), f.get("operations"), f.get("durationMs"), f.get("opsPerSec")));
                    }
                }
            }

            // 3. Optional live JDBC Native Bulk Loader vs JDBC_BATCH comparison
            if (jdbcUrl != null && !jdbcUrl.isBlank()) {
                JdbcSecurityValidator.validateJdbcUrl(jdbcUrl);
                String resolvedPass = SecretResolver.resolve(password, passwordEnv, false, Path.of("."));
                jdbcResults.addAll(benchmarkJdbcBulkLoad(schema, jdbcUrl, user, resolvedPass, jdbcRows, seed, tempRoot));
                if (!ctx.json) {
                    for (Map<String, Object> j : jdbcResults) {
                        ctx.info(String.format("  [JDBC %-11s] %,8d rows (%s) -> %,6d ms | %,9d rows/sec",
                                j.get("mode"), j.get("rowsLoaded"), j.get("loader"), j.get("durationMs"), j.get("rowsPerSec")));
                    }
                }
            }
        } finally {
            deleteRecursively(tempRoot);
        }

        Map<String, Object> env = new LinkedHashMap<>();
        env.put("timestampUtc", Instant.now().toString());
        env.put("os", System.getProperty("os.name") + " " + System.getProperty("os.version") + " (" + System.getProperty("os.arch") + ")");
        env.put("runtime", System.getProperty("java.vm.name") + " " + System.getProperty("java.version"));
        env.put("availableProcessors", Runtime.getRuntime().availableProcessors());
        env.put("maxMemoryMb", Math.round(Runtime.getRuntime().maxMemory() / (1024.0 * 1024.0)));
        env.put("seed", seed);
        env.put("warmupIterations", warmupRuns);
        env.put("measuredIterations", measuredRuns);

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("environment", env);
        payload.put("generation", generationResults);
        payload.put("fpe", fpeResults);
        if (!jdbcResults.isEmpty()) {
            payload.put("jdbcBulkLoad", jdbcResults);
        }

        if (markdownOut != null) {
            Path parentDir = markdownOut.getParent();
            if (parentDir != null) Files.createDirectories(parentDir);
            Files.writeString(markdownOut, renderMarkdown(env, generationResults, fpeResults, jdbcResults));
            if (!ctx.json) ctx.info("Wrote Markdown benchmark report to " + markdownOut);
        }

        if (ctx.json) {
            ctx.printJson(payload);
        }
        return 0;
    }

    private record SingleRunResult(long rowsGenerated, long durationMs, double rowsPerSecond, long outputBytes) {}

    private SingleRunResult runSingleGeneration(SchemaModel schema, ProjectConfig cfg, String fmt, Path dir) throws Exception {
        Files.createDirectories(dir);
        long startNanos = System.nanoTime();
        QualityReport report;
        RowSink sink = switch (fmt) {
            case "IN_MEMORY" -> new CountingRowSink();
            case "CSV" -> new CsvExporter(dir);
            case "SQL" -> new SqlScriptExporter(dir, DialectType.POSTGRESQL, Map.of(), true, cfg.getChunkCommitSize());
            case "NDJSON" -> new JsonExporter(dir, true);
            case "JSON" -> new JsonExporter(dir, false);
            case "PARQUET" -> new ParquetExporter(dir);
            default -> throw new IllegalArgumentException("Unsupported benchmark format: " + fmt);
        };
        try (CompositeRowSink composite = new CompositeRowSink(List.of(sink))) {
            report = new SyntheticDataGenerator().generate(schema, cfg, composite, dir, ExistingKeyProvider.EMPTY);
        }
        long elapsedMs = Math.max(1L, (System.nanoTime() - startNanos) / 1_000_000L);
        double rps = (report.totalRowsGenerated() * 1000.0) / elapsedMs;
        long bytes = computeDirectorySize(dir);
        return new SingleRunResult(report.totalRowsGenerated(), elapsedMs, rps, bytes);
    }

    private Map<String, Object> benchmarkFpe(
            String name, int ops, int warmupRuns, java.util.function.IntFunction<String> fn
    ) {
        int warmOps = warmupRuns > 0 ? Math.min(10_000, ops) : 0;
        int sinkHash = 0;
        for (int i = 0; i < warmOps; i++) {
            sinkHash ^= fn.apply(i).hashCode();
        }
        long start = System.nanoTime();
        for (int i = 0; i < ops; i++) {
            sinkHash ^= fn.apply(i).hashCode();
        }
        long elapsedMs = Math.max(1L, (System.nanoTime() - start) / 1_000_000L);
        long opsPerSec = Math.round((ops * 1000.0) / elapsedMs);

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("cipher", name);
        res.put("operations", ops);
        res.put("durationMs", elapsedMs);
        res.put("opsPerSec", opsPerSec);
        res.put("checksum", sinkHash);
        return res;
    }

    private List<Map<String, Object>> benchmarkJdbcBulkLoad(
            SchemaModel schema, String rawUrl, String dbUser, String dbPass, int totalRows, long seed, Path tempRoot
    ) throws Exception {
        DialectType dialect = DialectRegistry.detectFromJdbcUrl(rawUrl);
        int custRows = Math.max(100, totalRows / 10);
        int txnRows = Math.max(100, totalRows - custRows);
        ProjectConfig cfg = buildBenchmarkConfig(custRows, txnRows, seed);
        GenerationPlan plan = new DependencyPlanner().plan(schema, cfg);

        List<Map<String, Object>> results = new ArrayList<>();
        for (BulkLoadMode mode : List.of(BulkLoadMode.JDBC_BATCH, BulkLoadMode.AUTO)) {
            BulkLoadOptions opts = BulkLoadOptions.of(mode, cfg.getChunkCommitSize(), false, false);
            String optimizedUrl = BulkLoadOptions.optimizeJdbcUrl(rawUrl, dialect, opts);
            try (Connection conn = DriverManager.getConnection(optimizedUrl, dbUser, dbPass)) {
                prepareBenchmarkTables(conn);
                long start = System.nanoTime();
                BulkLoadReport bulkReport;
                try (JdbcBatchExporter exporter = new JdbcBatchExporter(
                        conn, optimizedUrl, cfg, plan, JdbcBatchExporter.LoadMode.APPEND, true, tempRoot.resolve("manifests-" + mode))) {
                    exporter.setBulkLoadOptions(opts);
                    new SyntheticDataGenerator().generate(schema, cfg, exporter, tempRoot, ExistingKeyProvider.EMPTY);
                    bulkReport = exporter.bulkLoadReport();
                }
                long elapsedMs = Math.max(1L, (System.nanoTime() - start) / 1_000_000L);
                String loaderName = bulkReport != null && !bulkReport.tables().isEmpty()
                        ? bulkReport.tables().getLast().loader()
                        : mode.name();
                long loaded = bulkReport != null ? bulkReport.totalRows() : (long) (custRows + txnRows);
                long rps = Math.round((loaded * 1000.0) / elapsedMs);

                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("mode", mode.name());
                entry.put("dialect", dialect.name());
                entry.put("loader", loaderName);
                entry.put("rowsLoaded", loaded);
                entry.put("durationMs", elapsedMs);
                entry.put("rowsPerSec", rps);
                results.add(entry);

                dropBenchmarkTables(conn);
            }
        }
        return results;
    }

    private static void prepareBenchmarkTables(Connection conn) throws Exception {
        dropBenchmarkTables(conn);
        try (Statement st = conn.createStatement()) {
            st.execute("""
                    CREATE TABLE bench_customers (
                        customer_id BIGINT NOT NULL PRIMARY KEY,
                        tier VARCHAR(16) NOT NULL,
                        country_code CHAR(2) NOT NULL,
                        risk_score INTEGER NOT NULL,
                        created_on DATE NOT NULL
                    )""");
            st.execute("""
                    CREATE TABLE bench_transactions (
                        txn_id BIGINT NOT NULL PRIMARY KEY,
                        customer_id BIGINT NOT NULL REFERENCES bench_customers(customer_id),
                        channel VARCHAR(12) NOT NULL,
                        amount DECIMAL(12, 2) NOT NULL,
                        currency CHAR(3) NOT NULL,
                        txn_date DATE NOT NULL,
                        merchant_ref VARCHAR(24) NOT NULL
                    )""");
        }
    }

    private static void dropBenchmarkTables(Connection conn) throws Exception {
        try (Statement st = conn.createStatement()) {
            st.execute("DROP TABLE IF EXISTS bench_transactions");
            st.execute("DROP TABLE IF EXISTS bench_customers");
        }
    }

    private static ProjectConfig buildBenchmarkConfig(int customerRows, int txnRows, long seed) {
        ProjectConfig cfg = new ProjectConfig();
        cfg.setName("sdg-scale-benchmark");
        cfg.setDialect(DialectType.POSTGRESQL);
        cfg.setSeed(seed);
        cfg.setDefaultRows(customerRows);
        cfg.setChunkCommitSize(5_000);
        cfg.setEdgeCaseRate(0.0);

        TableConfig cust = new TableConfig();
        cust.setRows(customerRows);
        Map<String, ColumnRuleConfig> custCols = new LinkedHashMap<>();

        ColumnRuleConfig custId = new ColumnRuleConfig();
        custId.setType(GeneratorType.SEQUENCE);
        custId.setStart(1L);
        custCols.put("customer_id", custId);

        ColumnRuleConfig country = new ColumnRuleConfig();
        country.setType(GeneratorType.CODE_SET);
        country.setValues(List.of(
                new ColumnRuleConfig.WeightedValue("US", 65),
                new ColumnRuleConfig.WeightedValue("GB", 15),
                new ColumnRuleConfig.WeightedValue("DE", 10),
                new ColumnRuleConfig.WeightedValue("CA", 10)));
        custCols.put("country_code", country);

        ColumnRuleConfig risk = new ColumnRuleConfig();
        risk.setType(GeneratorType.RANGE);
        risk.setMin(BigDecimal.valueOf(300));
        risk.setMax(BigDecimal.valueOf(850));
        risk.setDistribution("NORMAL");
        risk.setMean(BigDecimal.valueOf(680));
        risk.setStdDev(BigDecimal.valueOf(85));
        custCols.put("risk_score", risk);

        ColumnRuleConfig createdOn = new ColumnRuleConfig();
        createdOn.setType(GeneratorType.RANGE);
        createdOn.setStartDate("2022-01-01");
        createdOn.setEndDate("2025-12-31");
        custCols.put("created_on", createdOn);
        cust.setColumns(custCols);

        TableConfig txns = new TableConfig();
        txns.setRows(txnRows);
        Map<String, ColumnRuleConfig> txnCols = new LinkedHashMap<>();

        ColumnRuleConfig txnId = new ColumnRuleConfig();
        txnId.setType(GeneratorType.SEQUENCE);
        txnId.setStart(100_000L);
        txnCols.put("txn_id", txnId);

        ColumnRuleConfig amount = new ColumnRuleConfig();
        amount.setType(GeneratorType.RANGE);
        amount.setMin(BigDecimal.valueOf(1));
        amount.setMax(BigDecimal.valueOf(25_000));
        amount.setScale(2);
        amount.setDistribution("LOG_NORMAL");
        amount.setMedian(BigDecimal.valueOf(85));
        amount.setP90(BigDecimal.valueOf(450));
        txnCols.put("amount", amount);

        ColumnRuleConfig currency = new ColumnRuleConfig();
        currency.setType(GeneratorType.CODE_SET);
        currency.setValues(List.of(
                new ColumnRuleConfig.WeightedValue("USD", 75),
                new ColumnRuleConfig.WeightedValue("EUR", 15),
                new ColumnRuleConfig.WeightedValue("GBP", 10)));
        txnCols.put("currency", currency);

        ColumnRuleConfig txnDate = new ColumnRuleConfig();
        txnDate.setType(GeneratorType.RANGE);
        txnDate.setStartDate("2025-01-01");
        txnDate.setEndDate("2026-03-31");
        txnCols.put("txn_date", txnDate);

        ColumnRuleConfig merchant = new ColumnRuleConfig();
        merchant.setType(GeneratorType.PATTERN);
        merchant.setMask("MRC-######-??");
        txnCols.put("merchant_ref", merchant);
        txns.setColumns(txnCols);

        Map<String, TableConfig> tables = new LinkedHashMap<>();
        tables.put("bench_customers", cust);
        tables.put("bench_transactions", txns);
        cfg.setTables(tables);
        return cfg;
    }

    private static String renderMarkdown(
            Map<String, Object> env,
            List<Map<String, Object>> generation,
            List<Map<String, Object>> fpe,
            List<Map<String, Object>> jdbc
    ) {
        StringBuilder sb = new StringBuilder();
        sb.append("# SDG Studio — Reproducible Scale Benchmarks\n\n");
        sb.append("Measured directly by `sdg benchmark` (see `benchmarks/run-scale-benchmark.sh` to reproduce on your hardware).\n\n");
        sb.append("## Test Environment\n\n");
        sb.append("| Property | Value |\n|---|---|\n");
        sb.append("| **Timestamp (UTC)** | `").append(env.get("timestampUtc")).append("` |\n");
        sb.append("| **OS / Architecture** | `").append(env.get("os")).append("` |\n");
        sb.append("| **Runtime** | `").append(env.get("runtime")).append("` |\n");
        sb.append("| **CPU Cores** | `").append(env.get("availableProcessors")).append("` |\n");
        sb.append("| **Max JVM Heap** | `").append(env.get("maxMemoryMb")).append(" MB` |\n");
        sb.append("| **Seed / Warmup / Iterations** | `").append(env.get("seed")).append("` / `")
                .append(env.get("warmupIterations")).append("` / `").append(env.get("measuredIterations")).append("` |\n\n");

        sb.append("## 1. Multi-Table Relational Generation (FKs + Log-Normal/Normal Curves + CHECK Constraints)\n\n");
        sb.append("| Export Sink | Rows Generated | Median Duration | Median Throughput | Peak Throughput | Output Size |\n");
        sb.append("|---|---:|---:|---:|---:|---:|\n");
        for (Map<String, Object> r : generation) {
            sb.append(String.format("| `%s` | %,d | %,d ms | **%,d rows/s** | %,d rows/s | %.2f MB |%n",
                    r.get("sink"), ((Number) r.get("actualRows")).longValue(),
                    ((Number) r.get("medianDurationMs")).longValue(),
                    ((Number) r.get("medianRowsPerSec")).longValue(),
                    ((Number) r.get("peakRowsPerSec")).longValue(),
                    ((Number) r.get("outputMb")).doubleValue()));
        }

        if (!fpe.isEmpty()) {
            sb.append("\n## 2. Format-Preserving Encryption (Bijective HMAC-SHA256 Feistel Cipher)\n\n");
            sb.append("| Cipher Mode | Operations | Duration | Throughput |\n|---|---:|---:|---:|\n");
            for (Map<String, Object> f : fpe) {
                sb.append(String.format("| %s | %,d | %,d ms | **%,d ops/s** |%n",
                        f.get("cipher"), ((Number) f.get("operations")).longValue(),
                        ((Number) f.get("durationMs")).longValue(),
                        ((Number) f.get("opsPerSec")).longValue()));
            }
        }

        if (!jdbc.isEmpty()) {
            sb.append("\n## 3. Live Database Ingestion (Native Bulk Loader vs. JDBC Batch)\n\n");
            sb.append("| Mode | Dialect | Active Loader | Rows Loaded | Duration | Throughput |\n");
            sb.append("|---|---|---|---:|---:|---:|\n");
            for (Map<String, Object> j : jdbc) {
                sb.append(String.format("| `%s` | `%s` | `%s` | %,d | %,d ms | **%,d rows/s** |%n",
                        j.get("mode"), j.get("dialect"), j.get("loader"),
                        ((Number) j.get("rowsLoaded")).longValue(),
                        ((Number) j.get("durationMs")).longValue(),
                        ((Number) j.get("rowsPerSec")).longValue()));
            }
        }
        sb.append("\n## Reproduce Locally\n\n```bash\n./benchmarks/run-scale-benchmark.sh\n```\n");
        return sb.toString();
    }

    private static long medianLong(List<Long> values) {
        List<Long> sorted = values.stream().sorted().toList();
        return sorted.get(sorted.size() / 2);
    }

    private static double medianDouble(List<Double> values) {
        List<Double> sorted = values.stream().sorted().toList();
        return sorted.get(sorted.size() / 2);
    }

    private static long computeDirectorySize(Path dir) throws IOException {
        if (!Files.exists(dir)) return 0L;
        try (var stream = Files.walk(dir)) {
            return stream.filter(Files::isRegularFile)
                    .mapToLong(p -> {
                        try {
                            return Files.size(p);
                        } catch (IOException e) {
                            return 0L;
                        }
                    })
                    .sum();
        }
    }

    private static void deleteRecursively(Path dir) throws IOException {
        if (!Files.exists(dir)) return;
        try (var stream = Files.walk(dir)) {
            stream.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                }
            });
        }
    }

    private static final class CountingRowSink implements RowSink {
        long count = 0;

        @Override
        public void onRow(GeneratedRow row) {
            count++;
        }
    }
}
