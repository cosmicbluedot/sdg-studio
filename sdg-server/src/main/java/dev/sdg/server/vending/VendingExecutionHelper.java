package dev.sdg.server.vending;

import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.dialect.DialectId;
import dev.sdg.core.dialect.DialectRegistry;
import dev.sdg.core.planner.DependencyPlanner;
import dev.sdg.core.planner.GenerationPlan;
import dev.sdg.core.safety.ProductionGuard;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.security.JdbcSecurityValidator;
import dev.sdg.core.vending.LocalSliceVendor;
import dev.sdg.core.vending.LocalSliceVendor.VendSliceResult;
import dev.sdg.exporters.BulkLoadOptions;
import dev.sdg.exporters.ExportFormat;
import dev.sdg.exporters.JdbcBatchExporter;
import dev.sdg.exporters.JdbcRunRollback;
import dev.sdg.exporters.LocalSliceFormatter;
import dev.sdg.exporters.LocalSliceFormatter.FormattedSlice;
import dev.sdg.exporters.LocalSliceFormatter.SliceFormat;
import dev.sdg.server.SdgProperties;
import dev.sdg.server.WorkspaceService;
import dev.sdg.server.security.ServerSecretService;
import dev.sdg.server.storage.RunRecord;
import dev.sdg.server.storage.RunStore;
import dev.sdg.server.vending.VendingModels.EphemeralJdbcTarget;
import dev.sdg.server.vending.VendingModels.OutputFormat;
import dev.sdg.server.vending.VendingModels.VendPayload;

import java.io.IOException;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Package-private collaborator delegating snapshot caching, vending config preparation,
 * payload synthesis, and SQL/CSV formatting to {@link LocalSliceVendor} and
 * {@link LocalSliceFormatter}, while owning server-side ephemeral target DB seeding &amp; rollback.
 */
final class VendingExecutionHelper {

    static final int MAX_ROWS_PER_TABLE = LocalSliceVendor.MAX_ROWS_PER_TABLE;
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
            GenerationPlan defaultPlan,
            LocalSliceVendor.ProjectSnapshot coreSnapshot
    ) {}

    private final WorkspaceService workspaceService;
    private final RunStore runStore;
    private final SdgProperties props;
    private final ServerSecretService secrets;
    private final LocalSliceVendor localVendor = new LocalSliceVendor();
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
        ProjectConfig baseCfg = localVendor.parseConfig(rawYaml);
        SchemaModel schema = workspaceService.resolveSchema(safeWs, baseCfg);
        Path wsDir = workspaceService.resolveWorkspaceDir(safeWs);
        LocalSliceVendor.ProjectSnapshot coreSnap = localVendor.resolveSnapshot(wsDir, rawYaml, schema);
        ProjectSnapshot fresh = new ProjectSnapshot(
                version, epoch, rawYaml, coreSnap.defaultSeed(), coreSnap.schema(), coreSnap.defaultPlan(), coreSnap);
        if (snapshotCache.size() >= SNAPSHOT_CACHE_MAX) {
            snapshotCache.clear();
        }
        snapshotCache.put(safeWs, fresh);
        return fresh;
    }

    void evictSnapshot(String safeWs) {
        snapshotCache.remove(safeWs);
        try {
            localVendor.evictSnapshot(workspaceService.resolveWorkspaceDir(safeWs));
        } catch (Exception ignored) {
            // Workspace may already be deleted
        }
    }

    ProjectConfig parseConfig(String rawYaml) {
        return localVendor.parseConfig(rawYaml);
    }

    ProjectConfig prepareVendingConfig(
            ProjectSnapshot snap, long seed, int rowsPerTable,
            List<String> subsetTables, boolean includeChildren
    ) {
        return localVendor.prepareVendingConfig(
                snap.coreSnapshot(), seed, rowsPerTable, subsetTables, includeChildren);
    }

    GenerationPlan resolvePlan(ProjectSnapshot snap, ProjectConfig cfg, boolean hasSubsetOverride) {
        return localVendor.resolvePlan(snap.coreSnapshot(), cfg, hasSubsetOverride);
    }

    VendPayload generatePayload(String safeWs, SchemaModel schema, ProjectConfig cfg, long seed) throws IOException {
        VendSliceResult res = localVendor.generatePayload(
                schema, cfg, workspaceService.resolveWorkspaceDir(safeWs), seed);
        return new VendPayload(
                res.seed(), res.durationMs(), res.qualityPassed(),
                res.columns(), res.tables(), res.rowCounts(), res.truncated());
    }

    FormattedOutput formatPayload(
            SchemaModel schema, ProjectConfig cfg, GenerationPlan plan, VendPayload payload, OutputFormat format
    ) throws IOException {
        SliceFormat sliceFmt = switch (format) {
            case SQL -> SliceFormat.SQL;
            case CSV -> SliceFormat.CSV;
            case JSON -> SliceFormat.JSON;
        };
        FormattedSlice formatted = LocalSliceFormatter.format(schema, cfg, plan, toCoreResult(payload), sliceFmt);
        return new FormattedOutput(formatted.formattedText(), formatted.formattedFiles());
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
        DialectId tgtDialect = target.dialect() != null
                ? target.dialect()
                : (cfg.getDialectId() != null ? cfg.getDialectId() : DialectRegistry.detectDialectIdFromJdbcUrl(target.jdbcUrl()));
        BulkLoadOptions bulkOpts = BulkLoadOptions.of(
                target.bulkLoadMode(), cfg.getChunkCommitSize(), false, Boolean.TRUE.equals(target.allowLocalInfile()));
        String optUrl = BulkLoadOptions.optimizeJdbcUrlForDialect(target.jdbcUrl(), tgtDialect, bulkOpts);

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
                     runStore.resolveRunsDir(safeWs), null, false, null)) {
            exporter.setBulkLoadOptions(bulkOpts);
            long totalRows = LocalSliceVendor.replayIntoSink(plan, toCoreResult(payload), schema, exporter, true);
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

    private static VendSliceResult toCoreResult(VendPayload payload) {
        return new VendSliceResult(
                payload.seed(), payload.durationMs(), payload.qualityPassed(),
                payload.columns(), payload.tables(), payload.rowCounts(), payload.truncated());
    }
}
