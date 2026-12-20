package dev.sdg.server.vending;

import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.ProjectConfigLoader;
import dev.sdg.core.config.TableMode;
import dev.sdg.core.dialect.DialectRegistry;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.generator.ExistingKeyProvider;
import dev.sdg.core.generator.GeneratedRow;
import dev.sdg.core.generator.QualityReport;
import dev.sdg.core.generator.RowSink;
import dev.sdg.core.generator.SyntheticDataGenerator;
import dev.sdg.core.planner.DependencyPlanner;
import dev.sdg.core.planner.GenerationPlan;
import dev.sdg.core.planner.TablePlan;
import dev.sdg.core.safety.ProductionGuard;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.schema.TableId;
import dev.sdg.core.security.JdbcSecurityValidator;
import dev.sdg.exporters.BulkLoadOptions;
import dev.sdg.exporters.CsvExporter;
import dev.sdg.exporters.ExportFormat;
import dev.sdg.exporters.JdbcBatchExporter;
import dev.sdg.exporters.JdbcRunRollback;
import dev.sdg.exporters.SqlScriptExporter;
import dev.sdg.server.SdgProperties;
import dev.sdg.server.WorkspaceService;
import dev.sdg.server.security.ServerSecretService;
import dev.sdg.server.storage.RunRecord;
import dev.sdg.server.storage.RunStore;
import dev.sdg.server.vending.VendingModels.EphemeralJdbcTarget;
import dev.sdg.server.vending.VendingModels.OutputFormat;
import dev.sdg.server.vending.VendingModels.VendPayload;

import java.io.IOException;
import java.io.StringWriter;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Package-private collaborator owning project snapshot caching, vending config preparation,
 * synthetic payload generation, JSON/SQL/CSV formatting, and ephemeral target DB seeding &amp; rollback.
 */
final class VendingExecutionHelper {

    static final int MAX_ROWS_PER_TABLE = 1_000;
    private static final int MAX_TOTAL_PAYLOAD_ROWS = 10_000;
    private static final int SNAPSHOT_CACHE_MAX = 128;
    private static final DateTimeFormatter RUN_ID_TIME =
            DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneOffset.UTC);

    record FormattedOutput(String text, Map<String, String> files) {}

    record ProjectSnapshot(
            int version,
            long schemaEpoch,
            String rawYaml,
            long defaultSeed,
            SchemaModel schema,
            GenerationPlan defaultPlan
    ) {}

    private final WorkspaceService workspaceService;
    private final RunStore runStore;
    private final SdgProperties props;
    private final ServerSecretService secrets;
    private final SyntheticDataGenerator generator = new SyntheticDataGenerator();
    private final DependencyPlanner planner = new DependencyPlanner();
    private final ProjectConfigLoader configLoader = new ProjectConfigLoader();
    private final ConcurrentHashMap<String, ProjectSnapshot> snapshotCache = new ConcurrentHashMap<>();

    VendingExecutionHelper(
            WorkspaceService workspaceService,
            RunStore runStore,
            SdgProperties props,
            ServerSecretService secrets
    ) {
        this.workspaceService = workspaceService;
        this.runStore = runStore;
        this.props = props;
        this.secrets = secrets;
    }

    ProjectSnapshot resolveSnapshot(String safeWs) throws IOException {
        int version = workspaceService.getVersion(safeWs);
        long epoch = workspaceService.getSchemaEpoch(safeWs);
        ProjectSnapshot cached = snapshotCache.get(safeWs);
        if (cached != null && cached.version() == version && cached.schemaEpoch() == epoch) {
            return cached;
        }
        String rawYaml = workspaceService.getConfigYaml(safeWs);
        ProjectConfig baseCfg = configLoader.parseYaml(rawYaml);
        SchemaModel schema = workspaceService.resolveSchema(safeWs, baseCfg);
        GenerationPlan defaultPlan = planner.plan(schema, baseCfg);
        ProjectSnapshot fresh = new ProjectSnapshot(
                version, epoch, rawYaml, baseCfg.getSeed(), schema, defaultPlan);
        if (snapshotCache.size() >= SNAPSHOT_CACHE_MAX) {
            snapshotCache.clear();
        }
        snapshotCache.put(safeWs, fresh);
        return fresh;
    }

    void evictSnapshot(String safeWs) {
        snapshotCache.remove(safeWs);
    }

    ProjectConfig parseConfig(String rawYaml) throws IOException {
        return configLoader.parseYaml(rawYaml);
    }

    ProjectConfig prepareVendingConfig(
            ProjectSnapshot snap, long seed, int rowsPerTable,
            List<String> subsetTables, boolean includeChildren
    ) throws IOException {
        ProjectConfig cfg = configLoader.parseYaml(snap.rawYaml());
        cfg.setSeed(seed);
        cfg.setDefaultRows(rowsPerTable);
        if (subsetTables != null && !subsetTables.isEmpty()) {
            cfg.setSubsetTables(List.copyOf(subsetTables));
            cfg.setIncludeChildTables(includeChildren);
        }
        for (TableDef t : snap.schema().allTables()) {
            var tc = cfg.findTableConfig(t.id()).orElse(null);
            if (tc != null && tc.getRows() != null && tc.getRows() > rowsPerTable) {
                tc.setRows(rowsPerTable);
            }
        }
        return cfg;
    }

    GenerationPlan resolvePlan(ProjectSnapshot snap, ProjectConfig cfg, boolean hasSubsetOverride) {
        return hasSubsetOverride ? planner.plan(snap.schema(), cfg) : snap.defaultPlan();
    }

    VendPayload generatePayload(String safeWs, SchemaModel schema, ProjectConfig cfg, long seed) throws IOException {
        long start = System.nanoTime();
        Map<String, List<String>> colsByTable = new LinkedHashMap<>();
        Map<String, List<Map<String, Object>>> rowsByTable = new LinkedHashMap<>();
        AtomicInteger total = new AtomicInteger();
        AtomicBoolean truncated = new AtomicBoolean();

        RowSink collector = new RowSink() {
            @Override
            public void onTableStart(TableDef table, TableMode mode) {
                if (mode == TableMode.SKIP || mode == TableMode.EXISTING_DB) return;
                String key = table.id().qualifiedName();
                colsByTable.put(key, table.generatableColumns().stream().map(ColumnDef::name).toList());
                rowsByTable.put(key, new ArrayList<>());
            }

            @Override
            public void onRow(GeneratedRow row) {
                if (total.get() >= MAX_TOTAL_PAYLOAD_ROWS) {
                    truncated.set(true);
                    return;
                }
                List<Map<String, Object>> bucket = rowsByTable.get(row.tableId().qualifiedName());
                if (bucket != null) {
                    bucket.add(new LinkedHashMap<>(row.values()));
                    total.incrementAndGet();
                }
            }

            @Override
            public void onDeferredUpdate(TableId tableId, Map<String, Object> pkValues, Map<String, Object> updates) {
                List<Map<String, Object>> bucket = rowsByTable.get(tableId.qualifiedName());
                if (bucket == null) return;
                for (Map<String, Object> r : bucket) {
                    boolean match = pkValues.entrySet().stream()
                            .allMatch(pk -> Objects.equals(r.get(pk.getKey()), pk.getValue()));
                    if (match) {
                        r.putAll(updates);
                        break;
                    }
                }
            }
        };

        QualityReport report = generator.generate(
                schema, cfg, collector, workspaceService.resolveWorkspaceDir(safeWs), ExistingKeyProvider.EMPTY);
        long elapsedMs = (System.nanoTime() - start) / 1_000_000L;

        Map<String, Integer> rowCounts = new LinkedHashMap<>();
        rowsByTable.forEach((k, v) -> rowCounts.put(k, v.size()));
        return new VendPayload(seed, elapsedMs, report.allAssertionsPassed(),
                colsByTable, rowsByTable, rowCounts, truncated.get());
    }

    FormattedOutput formatPayload(
            SchemaModel schema, ProjectConfig cfg, GenerationPlan plan, VendPayload payload, OutputFormat format
    ) throws IOException {
        if (format == OutputFormat.JSON) {
            return new FormattedOutput(null, Map.of());
        }
        GenerationPlan effectivePlan = plan != null ? plan : planner.plan(schema, cfg);
        Map<String, StringWriter> buffers = new LinkedHashMap<>();
        if (format == OutputFormat.SQL) {
            try (SqlScriptExporter exp = SqlScriptExporter.inMemory(
                    cfg.getDialect(), schema.dataSourceDialects(), cfg.getChunkCommitSize(), buffers)) {
                replayIntoSink(effectivePlan, payload, exp, false);
            }
            Map<String, String> files = new TreeMap<>();
            buffers.forEach((k, sw) -> files.put(k, sw.toString()));
            String combined = files.size() == 1
                    ? files.values().iterator().next()
                    : String.join("\n\n", files.values());
            return new FormattedOutput(combined, files);
        }
        try (CsvExporter exp = CsvExporter.inMemory(buffers)) {
            replayIntoSink(effectivePlan, payload, exp, false);
        }
        Map<String, String> files = new TreeMap<>();
        buffers.forEach((k, sw) -> files.put(k, sw.toString()));
        return new FormattedOutput(null, files);
    }

    void validateEphemeralTarget(EphemeralJdbcTarget target) {
        JdbcSecurityValidator.validateJdbcUrl(target.jdbcUrl());
        if (Boolean.TRUE.equals(target.allowLocalInfile()) && !props.isMysqlLocalInfileAllowed()) {
            throw new SecurityException(
                    "MySQL LOAD DATA LOCAL INFILE is disabled by server policy (set SDG_ALLOW_MYSQL_LOCAL_INFILE=true to enable).");
        }
    }

    String seedPayloadToTargetDb(
            String safeWs, SchemaModel schema, ProjectConfig cfg, VendPayload payload,
            EphemeralJdbcTarget target, String triggeredBy
    ) throws Exception {
        if (Boolean.TRUE.equals(target.allowLocalInfile()) && !props.isMysqlLocalInfileAllowed()) {
            throw new SecurityException(
                    "MySQL LOAD DATA LOCAL INFILE is disabled by server policy (set SDG_ALLOW_MYSQL_LOCAL_INFILE=true to enable).");
        }
        ProductionGuard.assertSafeTarget(target.jdbcUrl(), cfg.getProtectedHostPatterns(),
                Boolean.TRUE.equals(target.allowProdOverride()));
        GenerationPlan plan = new DependencyPlanner().plan(schema, cfg);
        DialectType tgtDialect = target.dialect() != null
                ? target.dialect()
                : (cfg.getDialect() != null ? cfg.getDialect() : DialectRegistry.detectFromJdbcUrl(target.jdbcUrl()));
        BulkLoadOptions bulkOpts = BulkLoadOptions.of(
                target.bulkLoadMode(), cfg.getChunkCommitSize(), false, Boolean.TRUE.equals(target.allowLocalInfile()));
        String optUrl = BulkLoadOptions.optimizeJdbcUrl(target.jdbcUrl(), tgtDialect, bulkOpts);

        String runId = "vend-" + RUN_ID_TIME.format(Instant.now()) + "-" + UUID.randomUUID().toString().substring(0, 4);
        Path outDir = runStore.allocateOutputDir(safeWs, runId);
        RunRecord record = new RunRecord(runId, safeWs, List.of(ExportFormat.JDBC), outDir);
        record.setTriggeredBy(triggeredBy);
        record.setStatus("RUNNING");
        runStore.register(record);

        try (Connection conn = DriverManager.getConnection(optUrl, secrets.resolve(target.username()), secrets.resolve(target.password()));
             JdbcBatchExporter exporter = new JdbcBatchExporter(
                     conn, optUrl, cfg, tgtDialect, plan, JdbcBatchExporter.LoadMode.APPEND,
                     Boolean.TRUE.equals(target.allowProdOverride()),
                     runStore.resolveRunsDir(safeWs), null)) {
            exporter.setBulkLoadOptions(bulkOpts);
            long totalRows = replayIntoSink(plan, payload, exporter, true);
            record.rowsEmitted().set(totalRows);
            record.setBulkLoadReport(exporter.bulkLoadReport());
            if (exporter.manifestPath() != null) {
                record.setManifestsByDataSource(Map.of("default", exporter.manifestPath()));
            }
            record.setStatus("COMPLETED");
            record.setFinishedAt(Instant.now());
            runStore.persist(record);
            return runId;
        } catch (Exception e) {
            record.setStatus("FAILED");
            record.setError(JdbcSecurityValidator.sanitizeErrorMessage(e.getMessage()));
            record.setFinishedAt(Instant.now());
            runStore.persist(record);
            throw e;
        }
    }

    long rollbackVendedRun(String manifestRunId, EphemeralJdbcTarget target) throws Exception {
        JdbcSecurityValidator.validateJdbcUrl(target.jdbcUrl());
        RunRecord record = runStore.findById(manifestRunId)
                .orElseThrow(() -> new NoSuchElementException("Rollback run manifest not found: " + manifestRunId));
        Path manifest = record.manifestsByDataSource().values().stream().findFirst()
                .orElseThrow(() -> new IllegalStateException("No manifest recorded for run: " + manifestRunId));
        try (Connection conn = DriverManager.getConnection(
                target.jdbcUrl(), secrets.resolve(target.username()), secrets.resolve(target.password()))) {
            JdbcRunRollback.RollbackResult res = new JdbcRunRollback().rollback(conn, manifest, 2_000);
            record.setStatus("ROLLED_BACK");
            runStore.persist(record);
            return res.totalDeleted();
        }
    }

    private static long replayIntoSink(GenerationPlan plan, VendPayload payload, RowSink sink, boolean coerceTypes) {
        long count = 0L;
        for (TablePlan tp : plan.insertOrder()) {
            if (tp.mode() == TableMode.SKIP || tp.mode() == TableMode.EXISTING_DB) continue;
            TableDef table = tp.table();
            List<Map<String, Object>> rows = payload.tables().get(table.id().qualifiedName());
            if (rows == null || rows.isEmpty()) continue;
            sink.onTableStart(table, tp.mode());
            long idx = 0L;
            for (Map<String, Object> raw : rows) {
                Map<String, Object> values = coerceTypes ? coerceRow(table, raw) : raw;
                sink.onRow(new GeneratedRow(table.id(), idx++, values, null));
                count++;
            }
            sink.onTableEnd(table, idx);
        }
        return count;
    }

    private static Map<String, Object> coerceRow(TableDef table, Map<String, Object> raw) {
        Map<String, Object> out = new LinkedHashMap<>(raw.size());
        for (Map.Entry<String, Object> e : raw.entrySet()) {
            ColumnDef col = table.findColumn(e.getKey()).orElse(null);
            out.put(e.getKey(), coerceValue(e.getValue(), col));
        }
        return out;
    }

    private static Object coerceValue(Object val, ColumnDef col) {
        if (val == null || col == null) return val;
        if (val instanceof String s) {
            try {
                return switch (col.logicalType()) {
                    case DATE -> LocalDate.parse(s.length() > 10 ? s.substring(0, 10) : s);
                    case TIME -> LocalTime.parse(s);
                    case TIMESTAMP -> LocalDateTime.parse(s.replace(' ', 'T'));
                    case DECIMAL -> new BigDecimal(s);
                    case BINARY -> Base64.getDecoder().decode(s);
                    default -> s;
                };
            } catch (Exception ignored) {
                return s;
            }
        }
        return val;
    }
}
