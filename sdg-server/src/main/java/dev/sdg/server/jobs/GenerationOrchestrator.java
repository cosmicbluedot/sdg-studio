package dev.sdg.server.jobs;

import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.TableMode;
import dev.sdg.core.dialect.DialectRegistry;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.generator.*;
import dev.sdg.core.parser.JdbcSchemaIntrospector;
import dev.sdg.core.planner.DependencyPlanner;
import dev.sdg.core.planner.GenerationPlan;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.schema.TableId;
import dev.sdg.core.security.JdbcSecurityValidator;
import dev.sdg.exporters.*;
import dev.sdg.exporters.parquet.ParquetExporter;
import org.apache.parquet.hadoop.metadata.CompressionCodecName;
import dev.sdg.server.ApiDtos;
import dev.sdg.server.SdgProperties;
import dev.sdg.server.WorkspaceService;
import dev.sdg.server.api.StudioFeaturesService;
import dev.sdg.server.observability.RunTelemetry;
import dev.sdg.server.security.ServerSecretService;
import dev.sdg.server.storage.RunRecord;
import dev.sdg.server.storage.RunStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.util.*;

/**
 * Orchestrates synthetic data generation runs (file exports, multi-datasource JDBC loads,
 * post-load row-count verification) and surgical run rollbacks.
 */
@Component
public class GenerationOrchestrator {

    private static final Logger log = LoggerFactory.getLogger(GenerationOrchestrator.class);

    private final WorkspaceService workspaceService;
    private final RunStore runStore;
    private final RunEventBroadcaster broadcaster;
    private final SdgProperties props;
    private final ServerSecretService secrets;
    private final RunTelemetry telemetry;

    public GenerationOrchestrator(
            WorkspaceService workspaceService,
            RunStore runStore,
            RunEventBroadcaster broadcaster,
            SdgProperties props,
            ServerSecretService secrets
    ) {
        this(workspaceService, runStore, broadcaster, props, secrets, RunTelemetry.noop());
    }

    @Autowired
    public GenerationOrchestrator(
            WorkspaceService workspaceService,
            RunStore runStore,
            RunEventBroadcaster broadcaster,
            SdgProperties props,
            ServerSecretService secrets,
            RunTelemetry telemetry
    ) {
        this.workspaceService = workspaceService;
        this.runStore = runStore;
        this.broadcaster = broadcaster;
        this.props = props;
        this.secrets = secrets;
        this.telemetry = telemetry != null ? telemetry : RunTelemetry.noop();
    }

    public void validateRequest(ApiDtos.GenerateRequest req) {
        if (req == null) return;
        if (req.workers() != null && req.workers() < 0) {
            throw new IllegalArgumentException("workers must be >= 0 (0 = auto, >= 1 explicit worker threads)");
        }
        resolveParquetCompression(req.parquetCompression());
        GenerationChaosHelper.validateChaosRequest(req);
        enforceLocalInfilePolicy(Boolean.TRUE.equals(req.allowLocalInfile()));
        if (req.jdbcTargets() != null) {
            for (ApiDtos.JdbcTargetSpec spec : req.jdbcTargets().values()) {
                if (spec != null && Boolean.TRUE.equals(spec.allowLocalInfile())) {
                    enforceLocalInfilePolicy(true);
                }
            }
        }
    }

    public static CompressionCodecName resolveParquetCompression(String raw) {
        if (raw == null || raw.isBlank()) {
            return CompressionCodecName.UNCOMPRESSED;
        }
        return switch (raw.trim().toUpperCase(Locale.ROOT)) {
            case "UNCOMPRESSED" -> CompressionCodecName.UNCOMPRESSED;
            case "SNAPPY" -> CompressionCodecName.SNAPPY;
            case "GZIP" -> CompressionCodecName.GZIP;
            case "ZSTD" -> CompressionCodecName.ZSTD;
            default -> throw new IllegalArgumentException(
                    "Unsupported parquetCompression '" + raw.trim()
                            + "'. Supported values: UNCOMPRESSED, SNAPPY, GZIP, ZSTD.");
        };
    }

    private void enforceLocalInfilePolicy(boolean requested) {
        if (requested && !props.isMysqlLocalInfileAllowed()) {
            throw new SecurityException(
                    "MySQL LOAD DATA LOCAL INFILE is disabled by server policy (set SDG_ALLOW_MYSQL_LOCAL_INFILE=true to enable).");
        }
    }

    public void execute(RunRecord record, ProjectConfig cfg, ApiDtos.GenerateRequest req) {
        DialectType runDialect = cfg != null ? cfg.getDialect() : null;
        telemetry.observeRun(record, runDialect, record.formats(), () -> executeObserved(record, cfg, req, runDialect));
    }

    private void executeObserved(
            RunRecord record,
            ProjectConfig cfg,
            ApiDtos.GenerateRequest req,
            DialectType runDialect
    ) {
        record.setStatus("RUNNING");
        broadcaster.broadcast(record);

        List<Connection> openConnections = new ArrayList<>();
        try {
            Path wsDir = workspaceService.resolveWorkspaceDir(record.workspace());
            SchemaModel schema = resolveExecutionSchema(record.workspace(), cfg, req);
            GenerationPlan plan = new DependencyPlanner().plan(schema, cfg);
            long estimatedRows = 0L;
            int scheduledTables = 0;
            for (var tp : plan.insertOrder()) {
                if (tp.mode() != TableMode.SKIP && tp.mode() != TableMode.EXISTING_DB) {
                    estimatedRows += Math.max(0L, tp.targetRows());
                    scheduledTables++;
                }
            }
            record.setEstimatedTargetRows(estimatedRows);
            record.setTotalTables(scheduledTables);
            broadcaster.broadcast(record);

            List<RowSink> sinks = new ArrayList<>();
            Map<String, ExistingKeyProvider> existingProvidersByDs = new HashMap<>();
            Map<String, Connection> connectionsByDs = new LinkedHashMap<>();
            Map<String, DialectType> dialectsByDs = new LinkedHashMap<>();
            Map<Connection, TargetSchemaProvisioner.ProvisionPlan> deferredFkPlans = new LinkedHashMap<>();
            MultiDataSourceJdbcExporter multiJdbcExporter = null;
            JdbcBatchExporter singleJdbcExporter = null;
            GenerationChaosHelper.assertSafeForJdbc(cfg, record.formats());

            if (record.formats().contains(ExportFormat.JDBC)) {
                boolean hasMultiTargets = req.jdbcTargets() != null && !req.jdbcTargets().isEmpty();
                if (hasMultiTargets) {
                    multiJdbcExporter = setupMultiTargetJdbc(
                            record, cfg, req, schema, plan,
                            openConnections, connectionsByDs, dialectsByDs, existingProvidersByDs, deferredFkPlans);
                    sinks.add(multiJdbcExporter);
                } else {
                    singleJdbcExporter = setupSingleTargetJdbc(
                            record, cfg, req, plan,
                            openConnections, connectionsByDs, dialectsByDs, existingProvidersByDs, deferredFkPlans);
                    sinks.add(singleJdbcExporter);
                }
            }

            ExistingKeyProvider keyProvider = (table, cols) -> {
                String dsKey = table.id().dataSource() != null ? table.id().dataSource() : "default";
                ExistingKeyProvider p = existingProvidersByDs.getOrDefault(
                        dsKey, existingProvidersByDs.getOrDefault("default", ExistingKeyProvider.EMPTY));
                return p.loadExistingKeys(table, cols);
            };

            addFileExporters(record, cfg, req, schema, sinks);
            sinks.add(telemetry.tableObservationSink(record, runDialect, record.formats()));
            sinks.add(progressSink(record));

            QualityReport report;
            try (CompositeRowSink composite = new CompositeRowSink(sinks)) {
                report = new SyntheticDataGenerator().generate(
                        schema, cfg, composite, wsDir, keyProvider, record::isCancelRequested);
            }
            for (Map.Entry<Connection, TargetSchemaProvisioner.ProvisionPlan> fkEntry : deferredFkPlans.entrySet()) {
                TargetSchemaProvisioner.applyDeferredForeignKeys(fkEntry.getKey(), fkEntry.getValue());
            }

            final MultiDataSourceJdbcExporter finalMultiJdbc = multiJdbcExporter;
            final JdbcBatchExporter finalSingleJdbc = singleJdbcExporter;
            telemetry.observeExport(record, runDialect, record.formats(), () -> {
                Files.writeString(record.outputDir().resolve("quality-report.json"), report.toJson());
                Files.writeString(record.outputDir().resolve("quality-report.md"), report.toMarkdown());

                if (Boolean.TRUE.equals(req.generateBulkScripts()) && record.formats().contains(ExportFormat.CSV)) {
                    BulkLoadScriptGenerator.writeScripts(
                            record.outputDir().resolve("bulk-loaders"),
                            record.outputDir().resolve("csv"),
                            plan,
                            cfg.getDialect(),
                            schema.dataSourceDialects(),
                            null
                    );
                }

                BulkLoadMode requestedBulkMode = req.bulkLoadMode() != null ? req.bulkLoadMode() : BulkLoadMode.AUTO;
                if (finalMultiJdbc != null) {
                    record.setBulkLoadReport(finalMultiJdbc.combinedBulkLoadReport(requestedBulkMode));
                    record.setManifestsByDataSource(new LinkedHashMap<>(finalMultiJdbc.manifestsByDataSource()));
                } else if (finalSingleJdbc != null) {
                    record.setBulkLoadReport(finalSingleJdbc.bulkLoadReport());
                    if (finalSingleJdbc.manifestPath() != null) {
                        record.setManifestsByDataSource(Map.of("default", finalSingleJdbc.manifestPath()));
                    }
                }

                record.setQualityReport(report);
                if (!connectionsByDs.isEmpty()) {
                    record.setPostLoadCounts(collectPostLoadRowCounts(plan, connectionsByDs, dialectsByDs));
                }

                List<ApiDtos.ExportedFileInfo> details = runStore.collectFileDetails(record.outputDir());
                record.setFileDetails(details);
                record.setExportedFiles(details.stream().map(ApiDtos.ExportedFileInfo::path).toList());
                runStore.publishRunArtifacts(record);
            });
            record.setStatus("COMPLETED");
            record.setFinishedAt(Instant.now());
            runStore.persist(record);
            broadcaster.complete(record);
        } catch (RunCancelledException cancelled) {
            log.info("Generation run {} cancelled after {} row(s)", record.runId(), record.rowsEmitted().get());
            record.setStatus("CANCELLED");
            record.setError(null);
            record.setCurrentTable(null);
            record.setFinishedAt(Instant.now());
            runStore.persist(record);
            broadcaster.complete(record);
        } catch (Exception e) {
            String safeErr = JdbcSecurityValidator.sanitizeErrorMessage(e.getMessage());
            log.error("Generation run {} failed: {}", record.runId(), safeErr);
            record.setStatus("FAILED");
            record.setError(safeErr);
            record.setFinishedAt(Instant.now());
            runStore.persist(record);
            broadcaster.complete(record);
        } finally {
            for (Connection c : openConnections) {
                try {
                    c.close();
                } catch (Exception ex) {
                    log.debug("Failed closing JDBC connection during cleanup: {}", ex.getMessage());
                }
            }
        }
    }

    public JdbcRunRollback.RollbackResult rollback(RunRecord record, ApiDtos.RollbackRequest req) throws Exception {
        if (record.manifestsByDataSource().isEmpty()) {
            throw new IllegalArgumentException("No rollback manifest available for run: " + record.runId());
        }
        int chunk = req.chunkSize() != null ? req.chunkSize() : 2000;
        long totalDeleted = 0;
        Map<String, Long> combinedDeleted = new LinkedHashMap<>();

        List<Map.Entry<String, Path>> entries = new ArrayList<>(record.manifestsByDataSource().entrySet());
        Collections.reverse(entries); // downstream data sources first

        for (Map.Entry<String, Path> entry : entries) {
            String dsId = entry.getKey();
            Path manifestPath = entry.getValue();
            if (!Files.exists(manifestPath)) continue;

            ApiDtos.JdbcTargetSpec spec = (req.jdbcTargets() != null) ? req.jdbcTargets().get(dsId) : null;
            String url = secrets.resolve(spec != null && spec.jdbcUrl() != null && !spec.jdbcUrl().isBlank()
                    ? spec.jdbcUrl() : req.jdbcUrl());
            String user = secrets.resolve(spec != null && spec.username() != null ? spec.username() : req.username());
            String pass = secrets.resolve(spec != null && spec.password() != null ? spec.password() : req.password());
            if (url == null || url.isBlank()) {
                throw new IllegalArgumentException("Missing JDBC URL for rolling back data source: " + dsId);
            }
            JdbcSecurityValidator.validateJdbcUrl(url);

            try (Connection conn = DriverManager.getConnection(url, user, pass)) {
                JdbcRunRollback.RollbackResult res = new JdbcRunRollback().rollback(conn, manifestPath, chunk);
                totalDeleted += res.totalDeleted();
                res.deletedByTable().forEach((tbl, cnt) ->
                        combinedDeleted.put("default".equals(dsId) || tbl.contains("::") ? tbl : dsId + "::" + tbl, cnt));
            }
        }

        record.setStatus("ROLLED_BACK");
        runStore.persist(record);
        broadcaster.broadcast(record);
        return new JdbcRunRollback.RollbackResult(record.runId(), totalDeleted, combinedDeleted);
    }

    private SchemaModel resolveExecutionSchema(String workspace, ProjectConfig cfg, ApiDtos.GenerateRequest req) throws Exception {
        if (Boolean.TRUE.equals(req.introspectLive()) && req.jdbcUrl() != null && !req.jdbcUrl().isBlank()) {
            String resolvedUrl = secrets.resolve(req.jdbcUrl());
            JdbcSecurityValidator.validateJdbcUrl(resolvedUrl);
            var dialect = cfg.getDialect() != null ? cfg.getDialect() : DialectRegistry.detectFromJdbcUrl(resolvedUrl);
            try (Connection introConn = DriverManager.getConnection(resolvedUrl, secrets.resolve(req.username()), secrets.resolve(req.password()))) {
                return new JdbcSchemaIntrospector().introspect(introConn, dialect, req.schemas());
            }
        }
        return workspaceService.resolveSchema(workspace, cfg);
    }

    private MultiDataSourceJdbcExporter setupMultiTargetJdbc(
            RunRecord record, ProjectConfig cfg, ApiDtos.GenerateRequest req,
            SchemaModel schema, GenerationPlan plan,
            List<Connection> openConnections,
            Map<String, Connection> connectionsByDs,
            Map<String, DialectType> dialectsByDs,
            Map<String, ExistingKeyProvider> existingProvidersByDs,
            Map<Connection, TargetSchemaProvisioner.ProvisionPlan> deferredFkPlans
    ) throws Exception {
        Map<String, JdbcBatchExporter> exportersByDs = new LinkedHashMap<>();
        Path runManifestDir = Boolean.TRUE.equals(req.noManifest())
                ? null
                : runStore.resolveRunsDir(record.workspace());
        for (Map.Entry<String, ApiDtos.JdbcTargetSpec> entry : req.jdbcTargets().entrySet()) {
            String dsId = entry.getKey();
            ApiDtos.JdbcTargetSpec spec = entry.getValue();
            if (spec == null || spec.jdbcUrl() == null || spec.jdbcUrl().isBlank()) continue;
            String resolvedSpecUrl = secrets.resolve(spec.jdbcUrl());
            JdbcSecurityValidator.validateJdbcUrl(resolvedSpecUrl);

            DialectType dsDialect = schema.dataSourceDialects().getOrDefault(
                    dsId, DialectRegistry.detectFromJdbcUrl(resolvedSpecUrl));
            boolean allowLocalInfile = spec.allowLocalInfile() != null
                    ? spec.allowLocalInfile()
                    : Boolean.TRUE.equals(req.allowLocalInfile());
            enforceLocalInfilePolicy(allowLocalInfile);
            BulkLoadOptions bulkOpts = BulkLoadOptions.of(
                    spec.bulkLoadMode() != null ? spec.bulkLoadMode() : req.bulkLoadMode(),
                    cfg.getChunkCommitSize(),
                    false,
                    allowLocalInfile
            );
            String targetUrl = BulkLoadOptions.optimizeJdbcUrl(resolvedSpecUrl, dsDialect, bulkOpts);
            Connection conn = DriverManager.getConnection(targetUrl, secrets.resolve(spec.username()), secrets.resolve(spec.password()));
            openConnections.add(conn);

            connectionsByDs.put(dsId, conn);
            dialectsByDs.put(dsId, dsDialect);

            JdbcBatchExporter.LoadMode mode = spec.loadMode() != null
                    ? spec.loadMode()
                    : (req.loadMode() != null ? req.loadMode() : JdbcBatchExporter.LoadMode.APPEND);
            boolean prodOverride = Boolean.TRUE.equals(spec.allowProdOverride())
                    || Boolean.TRUE.equals(req.allowProdOverride());

            String dsFilter = "default".equals(dsId) ? null : dsId;
            boolean provisionMissing = Boolean.TRUE.equals(spec.provisionMissingTables())
                    || Boolean.TRUE.equals(req.provisionMissingTables());
            if (provisionMissing) {
                TargetSchemaProvisioner.ProvisionPlan provPlan =
                        StudioFeaturesService.provisionMissingTablesBeforeLoad(
                                conn, dsDialect, tablesForDataSource(plan, dsFilter), cfg,
                                resolvedSpecUrl, prodOverride, props.isPrivateJdbcHostsAllowed());
                if (!provPlan.foreignKeyStatements().isEmpty()) {
                    deferredFkPlans.put(conn, provPlan);
                }
            }

            JdbcBatchExporter exp = new JdbcBatchExporter(
                    conn, targetUrl, cfg, dsDialect, plan, mode, prodOverride, runManifestDir, dsFilter);
            exp.setBulkLoadOptions(bulkOpts);
            exportersByDs.put(dsId, exp);
            existingProvidersByDs.put(dsId, new JdbcExistingKeyProvider(conn, dsDialect));
        }
        if (exportersByDs.isEmpty()) {
            throw new IllegalArgumentException("Provide at least one target JDBC URL for Direct DB export");
        }
        return new MultiDataSourceJdbcExporter(exportersByDs);
    }

    private JdbcBatchExporter setupSingleTargetJdbc(
            RunRecord record, ProjectConfig cfg, ApiDtos.GenerateRequest req,
            GenerationPlan plan,
            List<Connection> openConnections,
            Map<String, Connection> connectionsByDs,
            Map<String, DialectType> dialectsByDs,
            Map<String, ExistingKeyProvider> existingProvidersByDs,
            Map<Connection, TargetSchemaProvisioner.ProvisionPlan> deferredFkPlans
    ) throws Exception {
        if (req.jdbcUrl() == null || req.jdbcUrl().isBlank()) {
            throw new IllegalArgumentException("jdbcUrl is required for Direct DB (JDBC) export");
        }
        String resolvedUrl = secrets.resolve(req.jdbcUrl());
        JdbcSecurityValidator.validateJdbcUrl(resolvedUrl);
        DialectType targetDialect = cfg.getDialect() != null
                ? cfg.getDialect() : DialectRegistry.detectFromJdbcUrl(resolvedUrl);
        boolean allowLocalInfile = Boolean.TRUE.equals(req.allowLocalInfile());
        enforceLocalInfilePolicy(allowLocalInfile);
        BulkLoadOptions bulkOpts = BulkLoadOptions.of(
                req.bulkLoadMode(), cfg.getChunkCommitSize(), false, allowLocalInfile);
        String targetUrl = BulkLoadOptions.optimizeJdbcUrl(resolvedUrl, targetDialect, bulkOpts);
        Connection conn = DriverManager.getConnection(targetUrl, secrets.resolve(req.username()), secrets.resolve(req.password()));
        openConnections.add(conn);
        connectionsByDs.put("default", conn);
        dialectsByDs.put("default", targetDialect);

        boolean prodOverride = Boolean.TRUE.equals(req.allowProdOverride());
        if (Boolean.TRUE.equals(req.provisionMissingTables())) {
            TargetSchemaProvisioner.ProvisionPlan provPlan =
                    StudioFeaturesService.provisionMissingTablesBeforeLoad(
                            conn, targetDialect, tablesForDataSource(plan, null), cfg,
                            resolvedUrl, prodOverride, props.isPrivateJdbcHostsAllowed());
            if (!provPlan.foreignKeyStatements().isEmpty()) {
                deferredFkPlans.put(conn, provPlan);
            }
        }

        JdbcBatchExporter.LoadMode mode = req.loadMode() != null ? req.loadMode() : JdbcBatchExporter.LoadMode.APPEND;
        Path manifestDir = Boolean.TRUE.equals(req.noManifest())
                ? null
                : runStore.resolveRunsDir(record.workspace());
        JdbcBatchExporter exporter = new JdbcBatchExporter(
                conn, targetUrl, cfg, targetDialect, plan, mode, prodOverride, manifestDir, null);
        exporter.setBulkLoadOptions(bulkOpts);
        existingProvidersByDs.put("default", new JdbcExistingKeyProvider(conn, targetDialect));
        return exporter;
    }

    private static List<TableDef> tablesForDataSource(GenerationPlan plan, String dsFilter) {
        List<TableDef> out = new ArrayList<>(plan.insertOrder().size());
        for (var tp : plan.insertOrder()) {
            TableDef td = tp.table();
            if (dsFilter != null && !dsFilter.isBlank()
                    && td.id().dataSource() != null
                    && !dsFilter.equalsIgnoreCase(td.id().dataSource())) {
                continue;
            }
            out.add(td);
        }
        return out;
    }

    private static void addFileExporters(
            RunRecord record, ProjectConfig cfg, ApiDtos.GenerateRequest req, SchemaModel schema, List<RowSink> sinks
    ) throws Exception {
        for (ExportFormat fmt : record.formats()) {
            switch (fmt) {
                case JDBC -> {}
                case SQL -> sinks.add(new SqlScriptExporter(
                        record.outputDir().resolve("sql"),
                        cfg.getDialect(),
                        schema.dataSourceDialects(),
                        true,
                        cfg.getChunkCommitSize()));
                case CSV -> sinks.add(new CsvExporter(record.outputDir().resolve("csv")));
                case JSON -> sinks.add(new JsonExporter(record.outputDir().resolve("json"), false));
                case NDJSON -> sinks.add(new JsonExporter(record.outputDir().resolve("ndjson"), true));
                case PARQUET -> sinks.add(new ParquetExporter(
                        record.outputDir().resolve("parquet"),
                        resolveParquetCompression(req != null ? req.parquetCompression() : null),
                        req != null && Boolean.TRUE.equals(req.parquetLogicalTypes())
                                ? ParquetExporter.ParquetTypeMode.NATIVE_LOGICAL
                                : ParquetExporter.ParquetTypeMode.STRING_COMPAT,
                        GenerationChaosHelper.resolveChaos(cfg)));
            }
        }
    }

    private RowSink progressSink(RunRecord record) {
        Set<TableId> activeTables = java.util.concurrent.ConcurrentHashMap.newKeySet();
        return new RowSink() {
            @Override
            public void onTableStart(TableDef table, TableMode mode) {
                if (record.isCancelRequested()) throw new RunCancelledException();
                if (mode != TableMode.SKIP && mode != TableMode.EXISTING_DB) {
                    activeTables.add(table.id());
                }
                record.setCurrentTable(table.id().qualifiedName());
                broadcaster.broadcast(record);
            }

            @Override
            public void onRow(GeneratedRow row) {
                if (record.isCancelRequested()) throw new RunCancelledException();
                long count = record.rowsEmitted().incrementAndGet();
                if (count % 500 == 0) {
                    broadcaster.broadcast(record);
                }
            }

            @Override
            public void onTableEnd(TableDef table, long rowsEmitted) {
                if (record.isCancelRequested()) throw new RunCancelledException();
                if (activeTables.remove(table.id())) {
                    record.incrementCompletedTables();
                    broadcaster.broadcast(record);
                }
            }
        };
    }

    private static Map<String, Long> collectPostLoadRowCounts(
            GenerationPlan plan,
            Map<String, Connection> connectionsByDs,
            Map<String, DialectType> dialectsByDs
    ) {
        Map<String, Long> counts = new LinkedHashMap<>();
        for (var tp : plan.insertOrder()) {
            if (tp.mode() == TableMode.SKIP || tp.mode() == TableMode.EXISTING_DB) continue;
            TableDef table = tp.table();
            String dsKey = table.id().dataSource() != null ? table.id().dataSource() : "default";
            Connection conn = connectionsByDs.getOrDefault(dsKey, connectionsByDs.get("default"));
            if (conn == null) continue;
            DialectType dt = dialectsByDs.getOrDefault(dsKey, dialectsByDs.getOrDefault("default", DialectType.GENERIC));
            String fqTable = DialectRegistry.get(dt).formatTableName(table.id());
            try (Statement st = conn.createStatement();
                 ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + fqTable)) {
                if (rs.next()) {
                    counts.put(table.id().qualifiedName(), rs.getLong(1));
                }
            } catch (Exception ignored) {
                // best-effort post-load verification
            }
        }
        return counts;
    }
}
