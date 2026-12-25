package dev.sdg.cli.cmd;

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
import dev.sdg.exporters.BulkLoadMode;
import dev.sdg.exporters.BulkLoadOptions;
import dev.sdg.exporters.BulkLoadReport;
import dev.sdg.exporters.CompositeRowSink;
import dev.sdg.exporters.CsvExporter;
import dev.sdg.exporters.JdbcBatchExporter;
import dev.sdg.exporters.JsonExporter;
import dev.sdg.exporters.SqlScriptExporter;
import dev.sdg.exporters.parquet.ParquetExporter;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.IntFunction;

/**
 * Standard 2-table relational benchmark workload, FPE cipher micro-benchmark suite, and optional
 * live JDBC bulk-load comparison runner backing {@link BenchmarkCommand}.
 */
final class StandardBenchmarkSuite {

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

    private StandardBenchmarkSuite() {}

    record SingleRunResult(long rowsGenerated, long durationMs, double rowsPerSecond, long outputBytes) {}

    static SchemaModel parseSchema() {
        return new DdlSchemaParser().parse(BENCH_DDL, DialectType.POSTGRESQL);
    }

    static SingleRunResult runSingleGeneration(
            SchemaModel schema, ProjectConfig cfg, String fmt, Path dir
    ) throws Exception {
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

    static List<Map<String, Object>> runFpeSuite(long seed, int fpeOps, int warmupRuns) {
        FormatPreservingCipher cipher = new FormatPreservingCipher(seed, "sdg-benchmark-salt");
        FpeColumnConfig ccCfg = new FpeColumnConfig();
        ccCfg.setPreservePrefix(6);
        ccCfg.setPreserveCheckDigit(true);
        FpeColumnConfig ibanCfg = new FpeColumnConfig();
        ibanCfg.setPreserveCheckDigit(true);

        List<Map<String, Object>> fpeResults = new ArrayList<>(4);
        fpeResults.add(benchmarkFpe("FPE_CREDIT_CARD (Luhn, BIN-6)", fpeOps, warmupRuns,
                i -> cipher.encryptCreditCard("4532-1198-7654-3210", ccCfg, "pan:" + (i & 15))));
        fpeResults.add(benchmarkFpe("FPE_SSN (9-digit)", fpeOps, warmupRuns,
                i -> cipher.encryptFormat("123-45-6789", "ssn:" + (i & 15), 0, 0)));
        fpeResults.add(benchmarkFpe("FPE_IBAN (ISO 7064 mod-97)", fpeOps, warmupRuns,
                i -> cipher.encryptIban("DE89370400440532013000", ibanCfg, "iban:" + (i & 15))));
        fpeResults.add(benchmarkFpe("FPE_FORMAT (Alphanumeric SKU)", fpeOps, warmupRuns,
                i -> cipher.encryptFormat("ACCT-8492-XK9Q", "sku:" + (i & 15), 4, 0)));
        return fpeResults;
    }

    private static Map<String, Object> benchmarkFpe(
            String name, int ops, int warmupRuns, IntFunction<String> fn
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

    static List<Map<String, Object>> benchmarkJdbcBulkLoad(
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

    static ProjectConfig buildBenchmarkConfig(int customerRows, int txnRows, long seed) {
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

    static long medianLong(List<Long> values) {
        List<Long> sorted = values.stream().sorted().toList();
        return sorted.get(sorted.size() / 2);
    }

    static double medianDouble(List<Double> values) {
        List<Double> sorted = values.stream().sorted().toList();
        return sorted.get(sorted.size() / 2);
    }

    static long computeDirectorySize(Path dir) throws IOException {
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

    static void deleteRecursively(Path dir) throws IOException {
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
