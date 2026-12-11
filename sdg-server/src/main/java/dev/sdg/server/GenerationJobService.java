package dev.sdg.server;

import dev.sdg.core.config.MaskingConfig;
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
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Asynchronous generation &amp; rollback runner powered by Java 25 Virtual Threads with
 * strict project-scoped run history, multi-datasource JDBC writes &amp; rollback, SSE progress,
 * and ZIP artifact bundling.
 */
@Service
public class GenerationJobService {

    private static final Logger log = LoggerFactory.getLogger(GenerationJobService.class);
    private static final String RUN_META_FILE = ".sdg-run-meta.json";

    private final WorkspaceService workspaceService;
    private final Path outputRoot;
    private final Path runsRoot;
    private final ExecutorService virtualExecutor = Executors.newVirtualThreadPerTaskExecutor();
    private final Map<String, RunState> runs = new ConcurrentHashMap<>();
    private final JsonMapper metaMapper = JsonMapper.builder()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
            .build();

    private record PersistedRunMetadata(
            String runId,
            String workspace,
            String status,
            Instant startedAt,
            Instant finishedAt,
            List<ExportFormat> formats,
            long rowsEmitted,
            Map<String, String> manifestsByDataSource,
            QualityReport qualityReport,
            Map<String, Long> postLoadCounts,
            ApiDtos.CopyMaskAudit copyMaskAudit,
            String error
    ) {}

    public GenerationJobService(WorkspaceService workspaceService, SdgProperties props) throws IOException {
        this.workspaceService = workspaceService;
        this.outputRoot = Path.of(props.outputDir()).toAbsolutePath().normalize();
        this.runsRoot = Path.of(props.runsDir()).toAbsolutePath().normalize();
        Files.createDirectories(this.outputRoot);
        Files.createDirectories(this.runsRoot);
        loadPersistedRuns();
    }

    public ApiDtos.RunStatusResponse startGeneration(String workspaceName, ApiDtos.GenerateRequest req) throws IOException {
        String safeWs = WorkspaceService.sanitizeWorkspaceName(workspaceName);
        ProjectConfig cfg = workspaceService.getConfig(safeWs);
        if (req.seedOverride() != null) cfg.setSeed(req.seedOverride());
        if (req.subsetTables() != null && !req.subsetTables().isEmpty()) {
            cfg.setSubsetTables(List.copyOf(req.subsetTables()));
            if (req.includeChildTables() != null) {
                cfg.setIncludeChildTables(req.includeChildTables());
            }
        }

        List<ExportFormat> formats = (req.formats() == null || req.formats().isEmpty())
                ? List.of(ExportFormat.SQL)
                : List.copyOf(req.formats());

        String runId = "run-" + System.currentTimeMillis() + "-" + UUID.randomUUID().toString().substring(0, 6);
        Path runOutDir = outputRoot.resolve(safeWs).resolve(runId);
        Files.createDirectories(runOutDir);

        RunState state = new RunState(runId, safeWs, formats, runOutDir);
        runs.put(runId, state);

        virtualExecutor.submit(() -> executeRun(state, cfg, req));
        return state.toResponse();
    }

    public List<ApiDtos.RunStatusResponse> listRuns(String workspaceFilter) {
        return runs.values().stream()
                .filter(r -> workspaceFilter == null || workspaceFilter.isBlank()
                        || r.workspace.equalsIgnoreCase(workspaceFilter))
                .sorted(Comparator.comparing((RunState r) -> r.startedAt).reversed())
                .map(RunState::toResponse)
                .toList();
    }

    public void removeRunsForWorkspace(String workspaceName) {
        if (workspaceName == null) return;
        runs.entrySet().removeIf(e -> workspaceName.equalsIgnoreCase(e.getValue().workspace));
        try {
            String safeWs = WorkspaceService.sanitizeWorkspaceName(workspaceName);
            Path wsOut = outputRoot.resolve(safeWs).normalize();
            if (wsOut.startsWith(outputRoot) && Files.isDirectory(wsOut)) {
                try (Stream<Path> walk = Files.walk(wsOut)) {
                    for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
                        Files.deleteIfExists(p);
                    }
                }
            }
        } catch (Exception ignored) {}
    }

    public ApiDtos.RunStatusResponse getRun(String runId) {
        RunState state = runs.get(runId);
        if (state == null) throw new NoSuchElementException("Run not found: " + runId);
        return state.toResponse();
    }

    public SseEmitter subscribe(String runId) {
        RunState state = runs.get(runId);
        if (state == null) throw new NoSuchElementException("Run not found: " + runId);

        SseEmitter emitter = new SseEmitter(300_000L);
        state.emitters.add(emitter);
        emitter.onCompletion(() -> state.emitters.remove(emitter));
        emitter.onTimeout(() -> state.emitters.remove(emitter));
        emitter.onError(_ -> state.emitters.remove(emitter));

        try {
            emitter.send(SseEmitter.event().name("status").data(state.toResponse()));
            if (!"RUNNING".equals(state.status) && !"PENDING".equals(state.status)) {
                emitter.complete();
            }
        } catch (IOException ignored) {
            state.emitters.remove(emitter);
        }
        return emitter;
    }

    public Path resolveArtifact(String runId, String relativeFile) {
        RunState state = runs.get(runId);
        if (state == null) throw new NoSuchElementException("Run not found: " + runId);
        Path target = state.outputDir.resolve(relativeFile).normalize();
        if (!target.startsWith(state.outputDir) || !Files.isRegularFile(target)) {
            throw new NoSuchElementException("Artifact not found: " + relativeFile);
        }
        return target;
    }

    public void streamRunZip(String runId, OutputStream out) throws IOException {
        RunState state = runs.get(runId);
        if (state == null) throw new NoSuchElementException("Run not found: " + runId);
        try (ZipOutputStream zos = new ZipOutputStream(out);
             Stream<Path> walk = Files.walk(state.outputDir)) {
            for (Path file : walk.filter(Files::isRegularFile)
                    .filter(p -> !p.getFileName().toString().startsWith("."))
                    .sorted().toList()) {
                String rel = state.outputDir.relativize(file).toString().replace('\\', '/');
                zos.putNextEntry(new ZipEntry(rel));
                Files.copy(file, zos);
                zos.closeEntry();
            }
        }
    }

    public JdbcRunRollback.RollbackResult rollbackRun(String runId, ApiDtos.RollbackRequest req) throws Exception {
        RunState state = runs.get(runId);
        if (state == null || state.manifestsByDataSource.isEmpty()) {
            throw new IllegalArgumentException("No rollback manifest available for run: " + runId);
        }
        int chunk = req.chunkSize() != null ? req.chunkSize() : 2000;
        long totalDeleted = 0;
        Map<String, Long> combinedDeleted = new LinkedHashMap<>();

        List<Map.Entry<String, Path>> entries = new ArrayList<>(state.manifestsByDataSource.entrySet());
        Collections.reverse(entries); // downstream data sources first

        for (Map.Entry<String, Path> entry : entries) {
            String dsId = entry.getKey();
            Path manifestPath = entry.getValue();
            if (!Files.exists(manifestPath)) continue;

            ApiDtos.JdbcTargetSpec spec = (req.jdbcTargets() != null) ? req.jdbcTargets().get(dsId) : null;
            String url = spec != null && spec.jdbcUrl() != null && !spec.jdbcUrl().isBlank()
                    ? spec.jdbcUrl() : req.jdbcUrl();
            String user = spec != null && spec.username() != null ? spec.username() : req.username();
            String pass = spec != null && spec.password() != null ? spec.password() : req.password();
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

        state.status = "ROLLED_BACK";
        persistRunMetadata(state);
        state.broadcast();
        return new JdbcRunRollback.RollbackResult(runId, totalDeleted, combinedDeleted);
    }

    private void executeRun(RunState state, ProjectConfig cfg, ApiDtos.GenerateRequest req) {
        state.status = "RUNNING";
        state.broadcast();

        List<Connection> openConnections = new ArrayList<>();
        try {
            Path wsDir = workspaceService.resolveWorkspaceDir(state.workspace);
            SchemaModel schema;
            if (Boolean.TRUE.equals(req.introspectLive()) && req.jdbcUrl() != null && !req.jdbcUrl().isBlank()) {
                JdbcSecurityValidator.validateJdbcUrl(req.jdbcUrl());
                var dialect = cfg.getDialect() != null ? cfg.getDialect() : DialectRegistry.detectFromJdbcUrl(req.jdbcUrl());
                try (Connection introConn = DriverManager.getConnection(req.jdbcUrl(), req.username(), req.password())) {
                    schema = new JdbcSchemaIntrospector().introspect(introConn, dialect, req.schemas());
                }
            } else {
                schema = workspaceService.resolveSchema(state.workspace, cfg);
            }

            GenerationPlan plan = new DependencyPlanner().plan(schema, cfg);
            List<RowSink> sinks = new ArrayList<>();
            Map<String, ExistingKeyProvider> existingProvidersByDs = new HashMap<>();
            Map<String, Connection> connectionsByDs = new LinkedHashMap<>();
            Map<String, DialectType> dialectsByDs = new LinkedHashMap<>();
            MultiDataSourceJdbcExporter multiJdbcExporter = null;
            JdbcBatchExporter singleJdbcExporter = null;

            boolean needsJdbc = state.formats.contains(ExportFormat.JDBC);
            boolean hasMultiTargets = req.jdbcTargets() != null && !req.jdbcTargets().isEmpty();

            if (needsJdbc) {
                if (hasMultiTargets) {
                    Map<String, JdbcBatchExporter> exportersByDs = new LinkedHashMap<>();
                    for (Map.Entry<String, ApiDtos.JdbcTargetSpec> entry : req.jdbcTargets().entrySet()) {
                        String dsId = entry.getKey();
                        ApiDtos.JdbcTargetSpec spec = entry.getValue();
                        if (spec == null || spec.jdbcUrl() == null || spec.jdbcUrl().isBlank()) continue;
                        JdbcSecurityValidator.validateJdbcUrl(spec.jdbcUrl());

                        Connection conn = DriverManager.getConnection(spec.jdbcUrl(), spec.username(), spec.password());
                        openConnections.add(conn);

                        DialectType dsDialect = schema.dataSourceDialects().getOrDefault(
                                dsId, DialectRegistry.detectFromJdbcUrl(spec.jdbcUrl()));
                        connectionsByDs.put(dsId, conn);
                        dialectsByDs.put(dsId, dsDialect);
                        JdbcBatchExporter.LoadMode mode = spec.loadMode() != null
                                ? spec.loadMode()
                                : (req.loadMode() != null ? req.loadMode() : JdbcBatchExporter.LoadMode.APPEND);
                        boolean prodOverride = Boolean.TRUE.equals(spec.allowProdOverride())
                                || Boolean.TRUE.equals(req.allowProdOverride());

                        String dsFilter = "default".equals(dsId) ? null : dsId;
                        JdbcBatchExporter exp = new JdbcBatchExporter(
                                conn, spec.jdbcUrl(), cfg, dsDialect, plan, mode, prodOverride,
                                runsRoot.resolve(state.workspace), dsFilter);
                        exportersByDs.put(dsId, exp);
                        existingProvidersByDs.put(dsId, new JdbcExistingKeyProvider(conn, dsDialect));
                    }
                    if (exportersByDs.isEmpty()) {
                        throw new IllegalArgumentException("Provide at least one target JDBC URL for Direct DB export");
                    }
                    multiJdbcExporter = new MultiDataSourceJdbcExporter(exportersByDs);
                    sinks.add(multiJdbcExporter);
                } else {
                    if (req.jdbcUrl() == null || req.jdbcUrl().isBlank()) {
                        throw new IllegalArgumentException("jdbcUrl is required for Direct DB (JDBC) export");
                    }
                    JdbcSecurityValidator.validateJdbcUrl(req.jdbcUrl());
                    Connection conn = DriverManager.getConnection(req.jdbcUrl(), req.username(), req.password());
                    openConnections.add(conn);
                    connectionsByDs.put("default", conn);
                    dialectsByDs.put("default", cfg.getDialect());
                    JdbcBatchExporter.LoadMode mode = req.loadMode() != null
                            ? req.loadMode() : JdbcBatchExporter.LoadMode.APPEND;
                    singleJdbcExporter = new JdbcBatchExporter(
                            conn, req.jdbcUrl(), cfg, cfg.getDialect(), plan, mode,
                            Boolean.TRUE.equals(req.allowProdOverride()),
                            runsRoot.resolve(state.workspace), null);
                    sinks.add(singleJdbcExporter);
                    existingProvidersByDs.put("default", new JdbcExistingKeyProvider(conn, cfg.getDialect()));
                }
            }

            ExistingKeyProvider keyProvider = (table, cols) -> {
                String dsKey = table.id().dataSource() != null ? table.id().dataSource() : "default";
                ExistingKeyProvider p = existingProvidersByDs.getOrDefault(
                        dsKey, existingProvidersByDs.getOrDefault("default", ExistingKeyProvider.EMPTY));
                return p.loadExistingKeys(table, cols);
            };

            for (ExportFormat fmt : state.formats) {
                switch (fmt) {
                    case JDBC -> { /* configured above */ }
                    case SQL -> sinks.add(new SqlScriptExporter(
                            state.outputDir.resolve("sql"),
                            cfg.getDialect(),
                            schema.dataSourceDialects(),
                            true,
                            cfg.getChunkCommitSize()));
                    case CSV -> sinks.add(new CsvExporter(state.outputDir.resolve("csv")));
                    case JSON -> sinks.add(new JsonExporter(state.outputDir.resolve("json"), false));
                    case NDJSON -> sinks.add(new JsonExporter(state.outputDir.resolve("ndjson"), true));
                    case PARQUET -> sinks.add(new ParquetExporter(state.outputDir.resolve("parquet")));
                }
            }

            sinks.add(new RowSink() {
                @Override
                public void onTableStart(TableDef table, TableMode mode) {
                    state.currentTable = table.id().qualifiedName();
                    state.broadcast();
                }

                @Override
                public void onRow(GeneratedRow row) {
                    long count = state.rowsEmitted.incrementAndGet();
                    if (count % 500 == 0) {
                        state.broadcast();
                    }
                }
            });

            QualityReport report;
            try (CompositeRowSink composite = new CompositeRowSink(sinks)) {
                report = new SyntheticDataGenerator().generate(schema, cfg, composite, wsDir, keyProvider);
            }

            Files.writeString(state.outputDir.resolve("quality-report.json"), report.toJson());
            Files.writeString(state.outputDir.resolve("quality-report.md"), report.toMarkdown());

            state.qualityReport = report;
            if (!connectionsByDs.isEmpty()) {
                state.postLoadCounts = collectPostLoadRowCounts(plan, connectionsByDs, dialectsByDs);
            }
            if (multiJdbcExporter != null) {
                state.manifestsByDataSource = new LinkedHashMap<>(multiJdbcExporter.manifestsByDataSource());
            } else if (singleJdbcExporter != null && singleJdbcExporter.manifestPath() != null) {
                state.manifestsByDataSource = Map.of("default", singleJdbcExporter.manifestPath());
            }
            List<ApiDtos.ExportedFileInfo> details = collectFileDetails(state.outputDir);
            state.fileDetails = details;
            state.exportedFiles = details.stream().map(ApiDtos.ExportedFileInfo::path).toList();
            state.status = "COMPLETED";
            state.finishedAt = Instant.now();
            persistRunMetadata(state);
            state.completeEmitters();
        } catch (Exception e) {
            log.error("Generation run {} failed: {}", state.runId, e.getMessage(), e);
            state.status = "FAILED";
            state.error = e.getMessage();
            state.finishedAt = Instant.now();
            persistRunMetadata(state);
            state.completeEmitters();
        } finally {
            for (Connection c : openConnections) {
                try { c.close(); } catch (Exception ignored) {}
            }
        }
    }

    private void persistRunMetadata(RunState state) {
        try {
            Map<String, String> manifestStrings = new LinkedHashMap<>();
            state.manifestsByDataSource.forEach((k, p) -> manifestStrings.put(k, p.toAbsolutePath().toString()));
            PersistedRunMetadata meta = new PersistedRunMetadata(
                    state.runId,
                    state.workspace,
                    state.status,
                    state.startedAt,
                    state.finishedAt,
                    state.formats,
                    state.rowsEmitted.get(),
                    manifestStrings,
                    state.qualityReport,
                    state.postLoadCounts,
                    state.copyMaskAudit,
                    state.error
            );
            String json = metaMapper.writerWithDefaultPrettyPrinter().writeValueAsString(meta);
            Files.writeString(state.outputDir.resolve(RUN_META_FILE), json, StandardCharsets.UTF_8);
        } catch (Exception e) {
            log.warn("Could not persist run metadata for {}: {}", state.runId, e.getMessage());
        }
    }

    private void loadPersistedRuns() {
        int loaded = 0;
        try (Stream<Path> wsDirs = Files.list(outputRoot)) {
            for (Path wsDir : wsDirs.filter(Files::isDirectory).toList()) {
                try (Stream<Path> runDirs = Files.list(wsDir)) {
                    for (Path runDir : runDirs.filter(Files::isDirectory).toList()) {
                        Path metaFile = runDir.resolve(RUN_META_FILE);
                        if (!Files.isRegularFile(metaFile)) continue;
                        try {
                            PersistedRunMetadata meta = metaMapper.readValue(
                                    Files.readString(metaFile, StandardCharsets.UTF_8),
                                    PersistedRunMetadata.class
                            );
                            if (meta == null || meta.runId() == null || meta.workspace() == null) continue;
                            RunState st = new RunState(
                                    meta.runId(),
                                    meta.workspace(),
                                    meta.formats() != null ? meta.formats() : List.of(ExportFormat.SQL),
                                    runDir,
                                    meta.startedAt() != null ? meta.startedAt() : Instant.now()
                            );
                            st.status = meta.status() != null ? meta.status() : "COMPLETED";
                            st.finishedAt = meta.finishedAt();
                            st.rowsEmitted.set(meta.rowsEmitted());
                            st.qualityReport = meta.qualityReport();
                            st.postLoadCounts = meta.postLoadCounts() != null ? meta.postLoadCounts() : Map.of();
                            st.copyMaskAudit = meta.copyMaskAudit();
                            st.error = meta.error();

                            Map<String, Path> manifests = new LinkedHashMap<>();
                            if (meta.manifestsByDataSource() != null) {
                                meta.manifestsByDataSource().forEach((dsId, pathStr) -> {
                                    Path mp = Path.of(pathStr);
                                    if (Files.isRegularFile(mp)) manifests.put(dsId, mp);
                                });
                            }
                            st.manifestsByDataSource = manifests;

                            List<ApiDtos.ExportedFileInfo> details = collectFileDetails(runDir);
                            st.fileDetails = details;
                            st.exportedFiles = details.stream().map(ApiDtos.ExportedFileInfo::path).toList();
                            runs.put(st.runId, st);
                            loaded++;
                        } catch (Exception e) {
                            log.warn("Skipping unreadable run metadata {}: {}", metaFile, e.getMessage());
                        }
                    }
                }
            }
        } catch (IOException e) {
            log.warn("Could not scan persisted runs in {}: {}", outputRoot, e.getMessage());
        }
        if (loaded > 0) {
            log.info("Restored {} persisted generation run(s) from {}", loaded, outputRoot);
        }
    }

    /**
     * Dry-run masked preview &amp; optional Target DB pre-flight check (read-only on Source, zero writes to Target).
     */
    public JdbcCopyAndMaskRunner.DryRunPreview previewCopyAndMask(
            String workspaceName,
            ApiDtos.CopyMaskPreviewRequest req
    ) throws Exception {
        String safeWs = WorkspaceService.sanitizeWorkspaceName(workspaceName);
        ProjectConfig cfg = workspaceService.getConfig(safeWs);
        SchemaModel schema = workspaceService.resolveSchema(safeWs, cfg);
        GenerationPlan plan = new DependencyPlanner().plan(schema, cfg);

        JdbcSecurityValidator.validateJdbcUrl(req.sourceJdbcUrl());
        if (req.targetJdbcUrl() != null && !req.targetJdbcUrl().isBlank()) {
            JdbcSecurityValidator.validateJdbcUrl(req.targetJdbcUrl());
        }

        MaskingConfig saved = cfg.getMasking();
        DialectType srcDialect = req.sourceDialect() != null
                ? req.sourceDialect()
                : DialectRegistry.detectFromJdbcUrl(req.sourceJdbcUrl());
        long seed = req.seed() != null ? req.seed() : (saved != null && saved.getSeed() != null ? saved.getSeed() : cfg.getSeed());
        Locale locale = Locale.forLanguageTag(cfg.getLocale());
        DataMasker masker = new DataMasker(seed, locale, req.maskSecret());

        MaskingConfig.FkHandlingMode fkMode = req.fkMode() != null
                ? req.fkMode()
                : (saved != null ? saved.getFkMode() : MaskingConfig.FkHandlingMode.FK_COHERENT);
        List<String> included = (req.includedTables() != null && !req.includedTables().isEmpty())
                ? req.includedTables()
                : (saved != null ? saved.getIncludedTables() : List.of());
        Map<String, String> wheres = (req.tableWhereClauses() != null && !req.tableWhereClauses().isEmpty())
                ? req.tableWhereClauses()
                : (saved != null ? saved.getTableWhereClauses() : Map.of());
        Map<String, Map<String, DataMasker.MaskStrategy>> masks = resolveMaskMap(req.masksByTable(), saved, schema);

        JdbcCopyAndMaskRunner.CopyMaskOptions opts = new JdbcCopyAndMaskRunner.CopyMaskOptions(
                req.sourceDataSourceId(), fkMode, false, 25, included, wheres, Map.of());

        Connection targetConn = null;
        DialectType tgtDialect = srcDialect;
        try (Connection sourceConn = DriverManager.getConnection(req.sourceJdbcUrl(), req.sourceUsername(), req.sourcePassword())) {
            if (req.targetJdbcUrl() != null && !req.targetJdbcUrl().isBlank()) {
                tgtDialect = DialectRegistry.detectFromJdbcUrl(req.targetJdbcUrl());
                targetConn = DriverManager.getConnection(req.targetJdbcUrl(), req.targetUsername(), req.targetPassword());
            }
            return new JdbcCopyAndMaskRunner().previewAndPreflight(
                    sourceConn, srcDialect, targetConn, tgtDialect, plan, opts, masks, masker,
                    req.sampleRows() != null ? req.sampleRows() : 5
            );
        } finally {
            if (targetConn != null) {
                try { targetConn.close(); } catch (Exception ignored) {}
            }
        }
    }

    /**
     * Launches an asynchronous Copy-and-Mask migration on a Java 25 Virtual Thread with live SSE progress,
     * 3-mode FK handling, post-load live DB verification, and surgical Rollback manifests.
     */
    public ApiDtos.RunStatusResponse startCopyAndMaskAsync(
            String workspaceName,
            ApiDtos.CopyMaskRequest req
    ) throws Exception {
        String safeWs = WorkspaceService.sanitizeWorkspaceName(workspaceName);
        ProjectConfig cfg = workspaceService.getConfig(safeWs);
        validateCopyMaskRequest(req);

        List<ExportFormat> formats = (req.formats() == null || req.formats().isEmpty())
                ? List.of(ExportFormat.SQL)
                : List.copyOf(req.formats());

        String runId = "mask-" + System.currentTimeMillis() + "-" + UUID.randomUUID().toString().substring(0, 6);
        Path runOutDir = outputRoot.resolve(safeWs).resolve(runId);
        Files.createDirectories(runOutDir);

        RunState state = new RunState(runId, safeWs, formats, runOutDir);
        runs.put(runId, state);

        virtualExecutor.submit(() -> {
            try {
                executeCopyAndMask(state, cfg, req);
            } catch (Throwable t) {
                state.status = "FAILED";
                state.finishedAt = Instant.now();
                state.error = JdbcSecurityValidator.sanitizeErrorMessage(t.getMessage());
                persistRunMetadata(state);
                state.completeEmitters();
            }
        });

        return state.toResponse();
    }

    /**
     * Synchronous Copy-and-Mask execution (kept for scripting/API callers).
     */
    public ApiDtos.CopyMaskResponse runCopyAndMask(String workspaceName, ApiDtos.CopyMaskRequest req) throws Exception {
        String safeWs = WorkspaceService.sanitizeWorkspaceName(workspaceName);
        ProjectConfig cfg = workspaceService.getConfig(safeWs);
        validateCopyMaskRequest(req);

        List<ExportFormat> formats = (req.formats() == null || req.formats().isEmpty())
                ? List.of(ExportFormat.SQL)
                : List.copyOf(req.formats());

        String runId = "mask-" + System.currentTimeMillis() + "-" + UUID.randomUUID().toString().substring(0, 6);
        Path runOutDir = outputRoot.resolve(safeWs).resolve(runId);
        Files.createDirectories(runOutDir);

        RunState state = new RunState(runId, safeWs, formats, runOutDir);
        runs.put(runId, state);

        JdbcCopyAndMaskRunner.CopyMaskSummary summary = executeCopyAndMask(state, cfg, req);
        return new ApiDtos.CopyMaskResponse(
                runId,
                summary.totalRowsCopied(),
                summary.totalValuesMasked(),
                summary.piiLeakChecksFailed(),
                summary.durationMs(),
                summary.rowsPerSecond(),
                summary.parallelismUsed(),
                summary.fkMode(),
                summary.rowsByTable(),
                summary.maskedColumns(),
                summary.warnings(),
                state.exportedFiles
        );
    }

    private void validateCopyMaskRequest(ApiDtos.CopyMaskRequest req) {
        JdbcSecurityValidator.validateJdbcUrl(req.sourceJdbcUrl());
        if (req.formats() != null && req.formats().contains(ExportFormat.JDBC)) {
            if (req.targetJdbcUrl() == null || req.targetJdbcUrl().isBlank()) {
                throw new IllegalArgumentException("targetJdbcUrl is required when Direct DB (JDBC) output is selected");
            }
            JdbcSecurityValidator.validateJdbcUrl(req.targetJdbcUrl());
            JdbcSecurityValidator.assertDistinctSourceAndTarget(
                    req.sourceJdbcUrl(), req.targetJdbcUrl(), Boolean.TRUE.equals(req.allowSameDatabase()));
        }
    }

    private JdbcCopyAndMaskRunner.CopyMaskSummary executeCopyAndMask(
            RunState state,
            ProjectConfig cfg,
            ApiDtos.CopyMaskRequest req
    ) throws Exception {
        state.status = "RUNNING";
        state.broadcast();

        SchemaModel schema = workspaceService.resolveSchema(state.workspace, cfg);
        GenerationPlan plan = new DependencyPlanner().plan(schema, cfg);
        MaskingConfig saved = cfg.getMasking();

        DialectType srcDialect = req.sourceDialect() != null
                ? req.sourceDialect()
                : DialectRegistry.detectFromJdbcUrl(req.sourceJdbcUrl());
        long seed = req.seed() != null ? req.seed() : (saved != null && saved.getSeed() != null ? saved.getSeed() : cfg.getSeed());
        Locale locale = Locale.forLanguageTag(cfg.getLocale());
        DataMasker masker = new DataMasker(seed, locale, req.maskSecret());

        MaskingConfig.FkHandlingMode fkMode = req.fkMode() != null
                ? req.fkMode()
                : (saved != null ? saved.getFkMode() : MaskingConfig.FkHandlingMode.FK_COHERENT);
        boolean revalidate = req.revalidateConstraints() != null
                ? req.revalidateConstraints()
                : (saved != null && saved.isRevalidateConstraints());
        boolean preserveIds = req.preserveSourceIds() != null
                ? req.preserveSourceIds()
                : (saved == null || saved.isPreserveSourceIds());
        int defaultLimit = req.maxRowsPerTable() != null
                ? Math.max(0, req.maxRowsPerTable())
                : (saved != null ? saved.getDefaultMaxRowsPerTable() : 5_000);
        int effectiveBatchSize = req.batchCommitSize() != null && req.batchCommitSize() > 0
                ? req.batchCommitSize()
                : (saved != null && saved.getBatchCommitSize() != null && saved.getBatchCommitSize() > 0
                    ? saved.getBatchCommitSize()
                    : cfg.getChunkCommitSize());
        cfg.setChunkCommitSize(effectiveBatchSize);
        int parallelism = req.parallelism() != null && req.parallelism() > 0
                ? Math.clamp(req.parallelism(), 1, 8)
                : (saved != null ? saved.getParallelism() : 4);
        List<String> included = (req.includedTables() != null && !req.includedTables().isEmpty())
                ? req.includedTables()
                : (saved != null ? saved.getIncludedTables() : List.of());
        Map<String, String> wheres = (req.tableWhereClauses() != null && !req.tableWhereClauses().isEmpty())
                ? req.tableWhereClauses()
                : (saved != null ? saved.getTableWhereClauses() : Map.of());
        Map<String, Integer> limits = (req.tableRowLimits() != null && !req.tableRowLimits().isEmpty())
                ? req.tableRowLimits()
                : (saved != null ? saved.getTableRowLimits() : Map.of());
        Map<String, Map<String, DataMasker.MaskStrategy>> masks = resolveMaskMap(req.masksByTable(), saved, schema);

        JdbcCopyAndMaskRunner runner = new JdbcCopyAndMaskRunner();
        JdbcCopyAndMaskRunner.CopyMaskOptions opts = new JdbcCopyAndMaskRunner.CopyMaskOptions(
                req.sourceDataSourceId(), fkMode, revalidate, defaultLimit, parallelism, included, wheres, limits);
        List<TableDef> scopedTables = runner.resolveTargetTables(plan, opts);
        List<TableId> scopedDeleteOrder = new ArrayList<>(scopedTables.stream().map(TableDef::id).toList());
        Collections.reverse(scopedDeleteOrder);

        boolean hasTargetJdbc = state.formats.contains(ExportFormat.JDBC);
        DialectType tgtDialect = hasTargetJdbc ? DialectRegistry.detectFromJdbcUrl(req.targetJdbcUrl()) : srcDialect;
        String optimizedTargetUrl = hasTargetJdbc
                ? PostgresCopyBulkWriter.optimizeTargetJdbcUrl(req.targetJdbcUrl(), tgtDialect) : null;

        List<RowSink> fileSinks = new ArrayList<>();
        for (ExportFormat fmt : state.formats) {
            switch (fmt) {
                case JDBC -> {}
                case SQL -> fileSinks.add(new SqlScriptExporter(
                        state.outputDir.resolve("sql"), srcDialect, schema.dataSourceDialects(), true, effectiveBatchSize));
                case CSV -> fileSinks.add(new CsvExporter(state.outputDir.resolve("csv")));
                case JSON -> fileSinks.add(new JsonExporter(state.outputDir.resolve("json"), false));
                case NDJSON -> fileSinks.add(new JsonExporter(state.outputDir.resolve("ndjson"), true));
                case PARQUET -> fileSinks.add(new ParquetExporter(state.outputDir.resolve("parquet")));
            }
        }

        Connection coordTargetConn = null;
        TargetFkManager coordFkManager = null;
        JdbcBatchExporter singleJdbcExporter = null;
        Path manifestPathForRun = null;

        try {
            if (hasTargetJdbc) {
                coordTargetConn = DriverManager.getConnection(optimizedTargetUrl, req.targetUsername(), req.targetPassword());
                if (fkMode == MaskingConfig.FkHandlingMode.DISABLE_TARGET_FKS) {
                    coordFkManager = new TargetFkManager(coordTargetConn, tgtDialect, scopedTables, revalidate);
                    coordFkManager.suspendForeignKeys();
                }
            }

            boolean useParallel = parallelism > 1 && scopedTables.size() > 1;
            JdbcCopyAndMaskRunner.CopyMaskSummary summary;

            if (useParallel) {
                // Upfront clean if CLEAN_AND_LOAD so parallel workers safely APPEND to already-cleaned tables
                if (hasTargetJdbc && req.targetLoadMode() == JdbcBatchExporter.LoadMode.CLEAN_AND_LOAD) {
                    try (JdbcBatchExporter cleaner = new JdbcBatchExporter(
                            coordTargetConn, optimizedTargetUrl, cfg, tgtDialect, plan,
                            JdbcBatchExporter.LoadMode.CLEAN_AND_LOAD,
                            Boolean.TRUE.equals(req.allowProdOverride()),
                            null, req.sourceDataSourceId(), preserveIds, scopedDeleteOrder)) {
                        // constructor performs cleanTargetTables
                    }
                }
                final DialectType finalTgtDialect = tgtDialect;
                final boolean sessionFkSuspend = hasTargetJdbc
                        && fkMode == MaskingConfig.FkHandlingMode.DISABLE_TARGET_FKS
                        && (finalTgtDialect == DialectType.MYSQL || finalTgtDialect == DialectType.POSTGRESQL);

                RunManifest.Writer sharedManifest = hasTargetJdbc
                        ? RunManifest.createWriter(
                            runsRoot.resolve(state.workspace).resolve(state.runId + ".manifest.jsonl.gz"),
                            state.runId, finalTgtDialect, scopedDeleteOrder)
                        : null;
                if (sharedManifest != null) {
                    manifestPathForRun = sharedManifest.path();
                }

                JdbcCopyAndMaskRunner.TableSinkSupplier targetFactory = hasTargetJdbc ? (table -> {
                    Connection workerTgt = DriverManager.getConnection(optimizedTargetUrl, req.targetUsername(), req.targetPassword());
                    TargetFkManager workerFk = null;
                    if (sessionFkSuspend) {
                        workerFk = new TargetFkManager(workerTgt, finalTgtDialect, List.of(table), revalidate);
                        workerFk.suspendForeignKeys();
                    }
                    RowSink writer = null;
                    if (finalTgtDialect == DialectType.POSTGRESQL && preserveIds) {
                        writer = PostgresCopyBulkWriter.tryCreate(workerTgt, effectiveBatchSize, null);
                    }
                    if (writer == null) {
                        writer = new JdbcBatchExporter(
                                workerTgt, optimizedTargetUrl, cfg, finalTgtDialect, plan,
                                JdbcBatchExporter.LoadMode.APPEND,
                                Boolean.TRUE.equals(req.allowProdOverride()),
                                null, req.sourceDataSourceId(), preserveIds, List.of(table.id()));
                    }
                    final RowSink delegate = writer;
                    final TargetFkManager fkRef = workerFk;
                    return new DelegatingCloseableRowSink(delegate, table, sharedManifest, () -> {
                        if (delegate instanceof AutoCloseable ac) try { ac.close(); } catch (Exception ignored) {}
                        if (fkRef != null) try { fkRef.close(); } catch (Exception ignored) {}
                        try { workerTgt.close(); } catch (Exception ignored) {}
                    });
                }) : null;

                try (CompositeRowSink sharedFiles = fileSinks.isEmpty() ? null : new CompositeRowSink(fileSinks)) {
                    summary = runner.executeParallel(
                            () -> DriverManager.getConnection(req.sourceJdbcUrl(), req.sourceUsername(), req.sourcePassword()),
                            srcDialect, plan, opts, masks, masker, targetFactory, sharedFiles,
                            (tbl, rowsSoFar) -> {
                                state.currentTable = tbl;
                                state.rowsEmitted.set(rowsSoFar);
                                state.broadcast();
                            }
                    );
                } finally {
                    if (sharedManifest != null) {
                        try { sharedManifest.close(); } catch (Exception ignored) {}
                    }
                }
            } else {
                List<RowSink> allSinks = new ArrayList<>(fileSinks);
                if (hasTargetJdbc) {
                    JdbcBatchExporter.LoadMode mode = req.targetLoadMode() != null
                            ? req.targetLoadMode() : JdbcBatchExporter.LoadMode.APPEND;
                    singleJdbcExporter = new JdbcBatchExporter(
                            coordTargetConn, optimizedTargetUrl, cfg, tgtDialect, plan, mode,
                            Boolean.TRUE.equals(req.allowProdOverride()),
                            runsRoot.resolve(state.workspace),
                            req.sourceDataSourceId(),
                            preserveIds,
                            scopedDeleteOrder
                    );
                    allSinks.add(singleJdbcExporter);
                    manifestPathForRun = singleJdbcExporter.manifestPath();
                }
                try (Connection sourceConn = DriverManager.getConnection(req.sourceJdbcUrl(), req.sourceUsername(), req.sourcePassword());
                     CompositeRowSink composite = new CompositeRowSink(allSinks)) {
                    summary = runner.execute(
                            sourceConn, srcDialect, plan, opts, masks, masker, composite,
                            (tbl, rowsSoFar) -> {
                                state.currentTable = tbl;
                                state.rowsEmitted.set(rowsSoFar);
                                state.broadcast();
                            }
                    );
                }
            }

            // Collect live post-load SELECT COUNT(*) on Target if Direct DB was used
            if (coordTargetConn != null) {
                Map<String, Long> liveCounts = new LinkedHashMap<>();
                var d = DialectRegistry.get(tgtDialect);
                for (TableDef t : scopedTables) {
                    try (Statement st = coordTargetConn.createStatement();
                         ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + d.formatTableName(t.id()))) {
                        if (rs.next()) liveCounts.put(t.id().qualifiedName(), rs.getLong(1));
                    } catch (Exception ignored) {}
                }
                state.postLoadCounts = liveCounts;
            }
            if (manifestPathForRun != null) {
                String dsKey = (req.sourceDataSourceId() != null && !req.sourceDataSourceId().isBlank())
                        ? req.sourceDataSourceId() : "default";
                state.manifestsByDataSource = Map.of(dsKey, manifestPathForRun);
            }

            List<String> allWarnings = new ArrayList<>(summary.warnings());
            if (coordFkManager != null) {
                coordFkManager.close();
                allWarnings.addAll(coordFkManager.warnings());
                coordFkManager = null;
            }

            List<ApiDtos.ExportedFileInfo> details = collectFileDetails(state.outputDir);
            List<String> files = details.stream().map(ApiDtos.ExportedFileInfo::path).toList();
            state.status = "COMPLETED";
            state.finishedAt = Instant.now();
            state.currentTable = null;
            state.rowsEmitted.set(summary.totalRowsCopied());
            state.fileDetails = details;
            state.exportedFiles = files;
            state.copyMaskAudit = new ApiDtos.CopyMaskAudit(
                    summary.totalRowsCopied(),
                    summary.totalValuesMasked(),
                    summary.piiLeakChecksFailed(),
                    summary.durationMs(),
                    summary.rowsPerSecond(),
                    summary.parallelismUsed(),
                    summary.fkMode(),
                    summary.rowsByTable(),
                    summary.maskedColumns(),
                    List.copyOf(allWarnings)
            );
            persistRunMetadata(state);
            state.completeEmitters();

            return new JdbcCopyAndMaskRunner.CopyMaskSummary(
                    summary.totalRowsCopied(),
                    summary.totalValuesMasked(),
                    summary.piiLeakChecksFailed(),
                    summary.durationMs(),
                    summary.rowsPerSecond(),
                    summary.parallelismUsed(),
                    summary.fkMode(),
                    summary.rowsByTable(),
                    summary.maskedColumns(),
                    List.copyOf(allWarnings)
            );
        } finally {
            if (coordFkManager != null) {
                try { coordFkManager.close(); } catch (Exception ignored) {}
            }
            if (coordTargetConn != null) {
                try { coordTargetConn.close(); } catch (Exception ignored) {}
            }
        }
    }

    private static final class DelegatingCloseableRowSink implements RowSink, AutoCloseable {
        private final RowSink delegate;
        private final TableDef table;
        private final RunManifest.Writer manifestWriter;
        private final Runnable onClose;

        DelegatingCloseableRowSink(RowSink delegate, TableDef table, RunManifest.Writer manifestWriter, Runnable onClose) {
            this.delegate = delegate;
            this.table = table;
            this.manifestWriter = manifestWriter;
            this.onClose = onClose;
        }

        @Override public void onTableStart(TableDef t, TableMode mode) { delegate.onTableStart(t, mode); }
        @Override public void onRow(GeneratedRow row) {
            delegate.onRow(row);
            if (manifestWriter != null && table != null && !table.primaryKeyColumns().isEmpty()) {
                try {
                    Map<String, Object> pk = new LinkedHashMap<>();
                    for (String pkCol : table.primaryKeyColumns()) {
                        pk.put(pkCol, row.get(pkCol));
                    }
                    manifestWriter.recordInsertedPk(table.id(), pk);
                } catch (IOException ignored) {}
            }
        }
        @Override public void onTableEnd(TableDef t, long rowsEmitted) { delegate.onTableEnd(t, rowsEmitted); }
        @Override public void close() { onClose.run(); }
    }

    private static Map<String, Map<String, DataMasker.MaskStrategy>> resolveMaskMap(
            Map<String, Map<String, DataMasker.MaskStrategy>> requestMasks,
            MaskingConfig saved,
            SchemaModel schema
    ) {
        // Respect an explicit map from UI/API callers (even an empty map {} meaning "copy without masking")
        if (requestMasks != null) {
            return requestMasks;
        }
        if (saved != null && saved.getTables() != null && !saved.getTables().isEmpty()) {
            return saved.getTables();
        }
        Map<String, Map<String, DataMasker.MaskStrategy>> auto = new LinkedHashMap<>();
        for (DataMasker.DetectedPiiColumn pii : DataMasker.detectPiiColumns(schema.allTables())) {
            auto.computeIfAbsent(pii.table(), _ -> new LinkedHashMap<>()).put(pii.column(), pii.strategy());
        }
        return auto;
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

    private static List<ApiDtos.ExportedFileInfo> collectFileDetails(Path root) throws IOException {
        try (Stream<Path> walk = Files.walk(root)) {
            List<ApiDtos.ExportedFileInfo> out = new ArrayList<>();
            for (Path p : walk.filter(Files::isRegularFile)
                    .filter(f -> !f.getFileName().toString().startsWith("."))
                    .sorted().toList()) {
                String rel = root.relativize(p).toString().replace('\\', '/');
                out.add(new ApiDtos.ExportedFileInfo(rel, categorize(rel), Files.size(p)));
            }
            return List.copyOf(out);
        }
    }

    private static String categorize(String rel) {
        String lower = rel.toLowerCase(Locale.ROOT);
        if (lower.startsWith("quality-report")) return "REPORT";
        if (lower.endsWith(".sql")) return "SQL";
        if (lower.endsWith(".csv")) return "CSV";
        if (lower.endsWith(".ndjson")) return "NDJSON";
        if (lower.endsWith(".json")) return "JSON";
        if (lower.endsWith(".parquet")) return "PARQUET";
        return "OTHER";
    }

    private static final class RunState {
        final String runId;
        final String workspace;
        final Instant startedAt;
        final List<ExportFormat> formats;
        final Path outputDir;
        final AtomicLong rowsEmitted = new AtomicLong();
        final CopyOnWriteArrayList<SseEmitter> emitters = new CopyOnWriteArrayList<>();

        volatile String status = "PENDING";
        volatile Instant finishedAt;
        volatile String currentTable;
        volatile QualityReport qualityReport;
        volatile Map<String, Long> postLoadCounts = Map.of();
        volatile ApiDtos.CopyMaskAudit copyMaskAudit;
        volatile Map<String, Path> manifestsByDataSource = Map.of();
        volatile List<String> exportedFiles = List.of();
        volatile List<ApiDtos.ExportedFileInfo> fileDetails = List.of();
        volatile String error;

        RunState(String runId, String workspace, List<ExportFormat> formats, Path outputDir) {
            this(runId, workspace, formats, outputDir, Instant.now());
        }

        RunState(String runId, String workspace, List<ExportFormat> formats, Path outputDir, Instant startedAt) {
            this.runId = runId;
            this.workspace = workspace;
            this.formats = formats;
            this.outputDir = outputDir;
            this.startedAt = startedAt;
        }

        ApiDtos.RunStatusResponse toResponse() {
            List<String> manifestSources = List.copyOf(manifestsByDataSource.keySet());
            return new ApiDtos.RunStatusResponse(
                    runId, workspace, status, startedAt, finishedAt, formats,
                    currentTable, rowsEmitted.get(), !manifestSources.isEmpty(), manifestSources,
                    exportedFiles, fileDetails, qualityReport, postLoadCounts, copyMaskAudit, error
            );
        }

        void broadcast() {
            ApiDtos.RunStatusResponse payload = toResponse();
            for (SseEmitter emitter : emitters) {
                try {
                    emitter.send(SseEmitter.event().name("status").data(payload));
                } catch (IOException e) {
                    emitters.remove(emitter);
                }
            }
        }

        void completeEmitters() {
            broadcast();
            for (SseEmitter emitter : emitters) {
                try { emitter.complete(); } catch (Exception ignored) {}
            }
            emitters.clear();
        }
    }
}
