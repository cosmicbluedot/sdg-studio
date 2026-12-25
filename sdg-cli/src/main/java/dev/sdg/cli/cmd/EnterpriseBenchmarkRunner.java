package dev.sdg.cli.cmd;

import dev.sdg.cli.CliContext;
import dev.sdg.core.benchmark.EnterpriseChaosSpec;
import dev.sdg.core.benchmark.EnterpriseChaosWorkloadBuilder;
import dev.sdg.core.config.ProjectConfigLoader;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.generator.ExistingKeyProvider;
import dev.sdg.core.generator.GeneratedRow;
import dev.sdg.core.generator.QualityReport;
import dev.sdg.core.generator.RowSink;
import dev.sdg.core.generator.SyntheticDataGenerator;
import dev.sdg.core.planner.DependencyPlanner;
import dev.sdg.core.planner.GenerationPlan;
import dev.sdg.core.schema.TableId;
import dev.sdg.exporters.BulkLoadMode;
import dev.sdg.exporters.BulkLoadOptions;
import dev.sdg.exporters.BulkLoadReport;
import dev.sdg.exporters.CsvExporter;
import dev.sdg.exporters.JdbcBatchExporter;
import dev.sdg.exporters.JsonExporter;
import dev.sdg.exporters.SqlScriptExporter;
import dev.sdg.exporters.TargetSchemaProvisioner;
import dev.sdg.exporters.parquet.ParquetExporter;

import java.io.IOException;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

/**
 * Executes the reproducible Enterprise Chaos Benchmark ({@code sdg benchmark --profile enterprise})
 * measuring workload build, config validation, DAG planning, multi-million-row streaming generation,
 * peak heap &amp; GC overhead, streaming invariant verification, and optional live DB ingestion.
 */
final class EnterpriseBenchmarkRunner {

    private EnterpriseBenchmarkRunner() {}

    static int run(
            CliContext ctx,
            int tables,
            int rulesPerType,
            long targetRows,
            DialectType dialect,
            List<String> formats,
            long seed,
            Integer workers,
            String jdbcUrl,
            String user,
            String password,
            Path markdownOut
    ) throws Exception {
        EnterpriseChaosSpec.Options opts = new EnterpriseChaosSpec.Options(
                tables, rulesPerType, targetRows, dialect, seed, true);

        if (!ctx.json) {
            ctx.info(String.format("Enterprise Chaos Benchmark: %,d tables | %d rules/type | target %,d rows | dialect=%s | seed=%d | maxHeap=%d MB",
                    tables, rulesPerType, targetRows, dialect, seed, Runtime.getRuntime().maxMemory() / (1024 * 1024)));
        }

        // Phase 1: Build schema + rules workload
        long t0 = System.nanoTime();
        EnterpriseChaosSpec.Workload workload = EnterpriseChaosWorkloadBuilder.build(opts);
        if (workers != null) {
            workload.config().setWorkers(workers);
        }
        long buildMs = (System.nanoTime() - t0) / 1_000_000L;

        // Phase 2: Config validation (strict O(T + R) check)
        long tVal = System.nanoTime();
        List<String> validationIssues = new ProjectConfigLoader().validate(workload.schema(), workload.config());
        long validateMs = (System.nanoTime() - tVal) / 1_000_000L;

        // Phase 3: Dependency planning (Tarjan/Kosaraju SCC cycle breaking + topological wave sort)
        long tPlan = System.nanoTime();
        GenerationPlan plan = new DependencyPlanner().plan(workload.schema(), workload.config());
        long planMs = (System.nanoTime() - tPlan) / 1_000_000L;

        if (!ctx.json) {
            ctx.info(String.format("  Workload: %,d tables (%d pods, %d ruled pods) | %,d active rules | %,d invariants | %,d broken cycles",
                    workload.schema().tableCount(), workload.podCount(), workload.ruledPodCount(),
                    workload.totalRuleCount(), workload.invariantCount(), plan.deferredCycleUpdates().size()));
            ctx.info(String.format("  Phases  : build=%,d ms | validate=%,d ms (%d issues) | plan=%,d ms",
                    buildMs, validateMs, validationIssues.size(), planMs));
        }
        if (!validationIssues.isEmpty()) {
            ctx.error("Enterprise workload validation failed (" + validationIssues.size() + " issues): "
                    + validationIssues.subList(0, Math.min(5, validationIssues.size())));
            return 1;
        }

        List<Map<String, Object>> sinkRuns = new ArrayList<>();
        Path tempRoot = Files.createTempDirectory("sdg-ent-bench-");
        try {
            List<String> effectiveFormats = (formats == null || formats.isEmpty())
                    ? List.of("IN_MEMORY") : formats;
            for (String rawFmt : effectiveFormats) {
                String fmt = rawFmt.trim().toUpperCase(Locale.ROOT);
                if (fmt.isEmpty()) continue;
                Map<String, Object> runMetrics = runGenerationSink(workload, fmt, tempRoot.resolve(fmt));
                sinkRuns.add(runMetrics);
                if (!ctx.json) {
                    ctx.info(String.format(
                            "  [%-9s] %,10d rows in %,7d ms | %,9d rows/s | peakHeap=%d/%d MB | GC=%d (%d ms) | invariants=%d/%d passed",
                            fmt,
                            ((Number) runMetrics.get("rowsGenerated")).longValue(),
                            ((Number) runMetrics.get("durationMs")).longValue(),
                            ((Number) runMetrics.get("rowsPerSec")).longValue(),
                            ((Number) runMetrics.get("peakUsedHeapMb")).longValue(),
                            ((Number) runMetrics.get("maxHeapMb")).longValue(),
                            ((Number) runMetrics.get("gcCount")).longValue(),
                            ((Number) runMetrics.get("gcTimeMs")).longValue(),
                            ((Number) runMetrics.get("invariantsPassed")).intValue(),
                            ((Number) runMetrics.get("invariantsTotal")).intValue()));
                }
            }

            Map<String, Object> jdbcMetrics = null;
            if (jdbcUrl != null && !jdbcUrl.isBlank()) {
                jdbcMetrics = runLiveJdbcIngestion(workload, plan, jdbcUrl, user, password, tempRoot.resolve("jdbc"));
                if (!ctx.json) {
                    ctx.info(String.format(
                            "  [LIVE JDBC] %,10d rows in %,7d ms | %,9d rows/s | provisioned=%d tables, %d FKs | loader=%s",
                            ((Number) jdbcMetrics.get("rowsLoaded")).longValue(),
                            ((Number) jdbcMetrics.get("loadDurationMs")).longValue(),
                            ((Number) jdbcMetrics.get("rowsPerSec")).longValue(),
                            ((Number) jdbcMetrics.get("tablesProvisioned")).intValue(),
                            ((Number) jdbcMetrics.get("foreignKeysAdded")).intValue(),
                            jdbcMetrics.get("loader")));
                }
            }

            Map<String, Object> env = new LinkedHashMap<>();
            env.put("timestampUtc", Instant.now().toString());
            env.put("os", System.getProperty("os.name") + " " + System.getProperty("os.arch"));
            env.put("runtime", "Java " + System.getProperty("java.version"));
            env.put("availableProcessors", Runtime.getRuntime().availableProcessors());
            env.put("maxMemoryMb", Runtime.getRuntime().maxMemory() / (1024 * 1024));

            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("profile", "enterprise");
            payload.put("environment", env);
            payload.put("tables", workload.schema().tableCount());
            payload.put("pods", workload.podCount());
            payload.put("ruledPods", workload.ruledPodCount());
            payload.put("totalRules", workload.totalRuleCount());
            payload.put("ruleCountsByType", workload.ruleCountsByType());
            payload.put("invariantsCount", workload.invariantCount());
            payload.put("brokenCyclesCount", plan.deferredCycleUpdates().size());
            payload.put("buildMs", buildMs);
            payload.put("validateMs", validateMs);
            payload.put("planMs", planMs);
            payload.put("runs", sinkRuns);
            if (jdbcMetrics != null) {
                payload.put("liveJdbc", jdbcMetrics);
            }

            if (markdownOut != null) {
                Path parentDir = markdownOut.toAbsolutePath().getParent();
                if (parentDir != null) Files.createDirectories(parentDir);
                Files.writeString(markdownOut, BenchmarkMarkdownRenderer.renderEnterpriseMarkdown(payload));
            }
            if (ctx.json) {
                ctx.printJson(payload);
            }
            boolean allPassed = sinkRuns.stream().allMatch(m -> Boolean.TRUE.equals(m.get("allInvariantsPassed")));
            return allPassed ? 0 : 1;
        } finally {
            deleteRecursively(tempRoot);
        }
    }

    private static Map<String, Object> runGenerationSink(
            EnterpriseChaosSpec.Workload workload,
            String fmt,
            Path outDir
    ) throws IOException {
        Files.createDirectories(outDir);
        Runtime rt = Runtime.getRuntime();
        long gcCountBefore = totalGcCount();
        long gcTimeBefore = totalGcTimeMs();
        long maxHeapMb = rt.maxMemory() / (1024 * 1024);

        SamplingSink counting = new SamplingSink();
        long startNanos = System.nanoTime();
        QualityReport qr;
        SyntheticDataGenerator gen = new SyntheticDataGenerator();

        switch (fmt) {
            case "IN_MEMORY" -> qr = gen.generate(workload.schema(), workload.config(), counting, outDir, ExistingKeyProvider.EMPTY);
            case "CSV" -> {
                try (CsvExporter exp = new CsvExporter(outDir)) {
                    qr = gen.generate(workload.schema(), workload.config(), new TeeSink(exp, counting), outDir, ExistingKeyProvider.EMPTY);
                }
            }
            case "SQL" -> {
                try (SqlScriptExporter exp = new SqlScriptExporter(outDir, workload.options().dialect(), true, 1000)) {
                    qr = gen.generate(workload.schema(), workload.config(), new TeeSink(exp, counting), outDir, ExistingKeyProvider.EMPTY);
                }
            }
            case "NDJSON" -> {
                try (JsonExporter exp = new JsonExporter(outDir, true)) {
                    qr = gen.generate(workload.schema(), workload.config(), new TeeSink(exp, counting), outDir, ExistingKeyProvider.EMPTY);
                }
            }
            case "PARQUET" -> {
                try (ParquetExporter exp = new ParquetExporter(outDir)) {
                    qr = gen.generate(workload.schema(), workload.config(), new TeeSink(exp, counting), outDir, ExistingKeyProvider.EMPTY);
                }
            }
            default -> throw new IllegalArgumentException("Unsupported benchmark format: " + fmt);
        }

        long durationMs = Math.max(1L, (System.nanoTime() - startNanos) / 1_000_000L);
        long usedAfterMb = (rt.totalMemory() - rt.freeMemory()) / (1024 * 1024);
        long peakUsedMb = Math.max(counting.peakUsedHeapMb.get(), usedAfterMb);
        long rows = Math.max(counting.rows.sum(), qr.totalRowsGenerated());
        int totalInv = qr.assertions().size();
        int passedInv = (int) qr.assertions().stream().filter(QualityReport.AssertionResult::passed).count();
        List<String> failedSamples = qr.assertions().stream()
                .filter(a -> !a.passed())
                .limit(5)
                .map(a -> a.name() + " [" + a.table() + "]: " + a.details())
                .toList();

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("sink", fmt);
        out.put("rowsGenerated", rows);
        out.put("deferredUpdates", counting.deferredUpdates.sum());
        out.put("durationMs", durationMs);
        out.put("rowsPerSec", Math.round((rows * 1000.0) / durationMs));
        out.put("peakUsedHeapMb", peakUsedMb);
        out.put("maxHeapMb", maxHeapMb);
        out.put("gcCount", totalGcCount() - gcCountBefore);
        out.put("gcTimeMs", totalGcTimeMs() - gcTimeBefore);
        out.put("invariantsTotal", totalInv);
        out.put("invariantsPassed", passedInv);
        out.put("invariantsFailed", totalInv - passedInv);
        out.put("allInvariantsPassed", qr.allAssertionsPassed());
        if (!failedSamples.isEmpty()) {
            out.put("failedInvariantSamples", failedSamples);
        }
        deleteRecursively(outDir);
        return out;
    }

    private static Map<String, Object> runLiveJdbcIngestion(
            EnterpriseChaosSpec.Workload workload,
            GenerationPlan plan,
            String jdbcUrl,
            String user,
            String password,
            Path workDir
    ) throws Exception {
        Files.createDirectories(workDir);
        DialectType dialect = workload.options().dialect();
        try (Connection conn = DriverManager.getConnection(jdbcUrl, user, password)) {
            TargetSchemaProvisioner.ProvisionOptions provOpts = TargetSchemaProvisioner.ProvisionOptions.safeAdditive(true);
            var tablesOrdered = plan.insertOrder().stream().map(tp -> tp.table()).toList();
            long tProv = System.nanoTime();
            var provPlan = TargetSchemaProvisioner.plan(conn, dialect, tablesOrdered, provOpts, jdbcUrl);
            var provRes = TargetSchemaProvisioner.apply(conn, provPlan, provOpts, jdbcUrl, true, false);
            long provMs = (System.nanoTime() - tProv) / 1_000_000L;

            long tLoad = System.nanoTime();
            QualityReport qr;
            BulkLoadReport bulkReport;
            try (JdbcBatchExporter exporter = new JdbcBatchExporter(
                    conn, jdbcUrl, workload.config(), dialect, plan,
                    JdbcBatchExporter.LoadMode.APPEND, true, workDir, null)) {
                exporter.setBulkLoadOptions(new BulkLoadOptions(BulkLoadMode.AUTO, 2000, false, false, false));
                qr = new SyntheticDataGenerator().generate(workload.schema(), workload.config(), exporter, workDir, ExistingKeyProvider.EMPTY);
                bulkReport = exporter.bulkLoadReport();
            }
            long loadMs = Math.max(1L, (System.nanoTime() - tLoad) / 1_000_000L);

            long tFk = System.nanoTime();
            var fkRes = TargetSchemaProvisioner.applyDeferredForeignKeys(conn, provPlan);
            long fkMs = (System.nanoTime() - tFk) / 1_000_000L;

            String loader = bulkReport.tables().isEmpty() ? "JDBC_BATCH" : bulkReport.tables().getFirst().loader();
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("dialect", dialect.name());
            m.put("tablesProvisioned", provRes.tablesCreated());
            m.put("provisionMs", provMs);
            m.put("rowsLoaded", qr.totalRowsGenerated());
            m.put("loadDurationMs", loadMs);
            m.put("rowsPerSec", Math.round((qr.totalRowsGenerated() * 1000.0) / loadMs));
            m.put("foreignKeysAdded", fkRes.foreignKeysAdded());
            m.put("fkValidationMs", fkMs);
            m.put("loader", loader);
            return m;
        }
    }

    private static long totalGcCount() {
        long sum = 0;
        for (GarbageCollectorMXBean gc : ManagementFactory.getGarbageCollectorMXBeans()) {
            long c = gc.getCollectionCount();
            if (c > 0) sum += c;
        }
        return sum;
    }

    private static long totalGcTimeMs() {
        long sum = 0;
        for (GarbageCollectorMXBean gc : ManagementFactory.getGarbageCollectorMXBeans()) {
            long t = gc.getCollectionTime();
            if (t > 0) sum += t;
        }
        return sum;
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

    private static final class SamplingSink implements RowSink {
        final LongAdder rows = new LongAdder();
        final LongAdder deferredUpdates = new LongAdder();
        final AtomicLong peakUsedHeapMb = new AtomicLong(0);

        @Override
        public boolean supportsParallelComponents() {
            return true;
        }

        @Override
        public RowSink forkForComponent(int componentIndex) {
            return new WorkerSamplingSink(this);
        }

        @Override
        public void onRow(GeneratedRow row) {
            rows.increment();
        }

        @Override
        public void onDeferredUpdate(TableId tableId, Map<String, Object> pkValues, Map<String, Object> fkUpdates) {
            deferredUpdates.increment();
        }

        void sampleHeap() {
            Runtime rt = Runtime.getRuntime();
            long usedMb = (rt.totalMemory() - rt.freeMemory()) / (1024 * 1024);
            peakUsedHeapMb.accumulateAndGet(usedMb, Math::max);
        }
    }

    private static final class WorkerSamplingSink implements RowSink, AutoCloseable {
        private final SamplingSink parent;
        private long localRows;
        private long localDeferred;

        WorkerSamplingSink(SamplingSink parent) {
            this.parent = parent;
        }

        @Override
        public void onRow(GeneratedRow row) {
            localRows++;
            if ((localRows & 0xFFFFL) == 0L) {
                parent.sampleHeap();
            }
        }

        @Override
        public void onDeferredUpdate(TableId tableId, Map<String, Object> pkValues, Map<String, Object> fkUpdates) {
            localDeferred++;
        }

        @Override
        public void close() {
            parent.rows.add(localRows);
            parent.deferredUpdates.add(localDeferred);
            parent.sampleHeap();
        }
    }

    private static final class TeeSink implements RowSink, AutoCloseable {
        private final RowSink primary;
        private final RowSink observer;

        TeeSink(RowSink primary, RowSink observer) {
            this.primary = primary;
            this.observer = observer;
        }

        @Override
        public boolean supportsParallelComponents() {
            return primary.supportsParallelComponents() && observer.supportsParallelComponents();
        }

        @Override
        public RowSink forkForComponent(int componentIndex) {
            return new TeeSink(primary.forkForComponent(componentIndex), observer.forkForComponent(componentIndex));
        }

        @Override
        public void onTableStart(dev.sdg.core.schema.TableDef table, dev.sdg.core.config.TableMode mode) {
            primary.onTableStart(table, mode);
        }

        @Override
        public void onRow(GeneratedRow row) {
            primary.onRow(row);
            observer.onRow(row);
        }

        @Override
        public void onTableEnd(dev.sdg.core.schema.TableDef table, long rowsEmitted) {
            primary.onTableEnd(table, rowsEmitted);
        }

        @Override
        public void onDeferredUpdate(TableId tableId, Map<String, Object> pkValues, Map<String, Object> fkUpdates) {
            primary.onDeferredUpdate(tableId, pkValues, fkUpdates);
            observer.onDeferredUpdate(tableId, pkValues, fkUpdates);
        }

        @Override
        public void flush() {
            primary.flush();
            observer.flush();
        }

        @Override
        public void close() throws Exception {
            if (primary instanceof AutoCloseable ac) ac.close();
            if (observer instanceof AutoCloseable ac) ac.close();
        }
    }
}
