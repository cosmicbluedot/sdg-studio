package dev.sdg.server;

import dev.sdg.core.config.DataSourceConfig;
import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.ProjectConfigLoader;
import dev.sdg.core.config.SmartRuleSuggester;
import dev.sdg.core.dialect.DialectRegistry;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.generator.DataMasker;
import dev.sdg.core.generator.GeneratedRow;
import dev.sdg.core.generator.RowSink;
import dev.sdg.core.generator.SeedFileLoader;
import dev.sdg.core.generator.SyntheticDataGenerator;
import dev.sdg.core.parser.DatabaseProfiler;
import dev.sdg.core.parser.DdlSchemaParser;
import dev.sdg.core.parser.JdbcSchemaIntrospector;
import dev.sdg.core.planner.DependencyPlanner;
import dev.sdg.core.planner.GenerationPlan;
import dev.sdg.core.schema.*;
import dev.sdg.core.security.JdbcSecurityValidator;
import dev.sdg.server.storage.AuditStore;
import dev.sdg.server.storage.ProjectRevision;
import dev.sdg.server.storage.WorkspaceStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Domain service for managing SDG Studio project workspaces, schemas, previews, smart rule suggestions,
 * and workspace bundles. Persistence is delegated to {@link WorkspaceStore}, live JDBC probes to
 * {@link LiveDatabaseService}, and JDBC driver management to {@link DriverManagementService}.
 */
@Service
public class WorkspaceService {

    private static final Logger log = LoggerFactory.getLogger(WorkspaceService.class);
    private static final Set<String> BUILTIN_SAMPLES = Set.of(
            "banking-db2-zos", "ecommerce-postgres", "orders-sqlserver",
            "enterprise-multi-db", "live-pg-mysql-multi-db"
    );

    private final WorkspaceStore store;
    private final AuditStore auditStore;
    private final LiveDatabaseService liveDatabaseService;
    private final DriverManagementService driverManagementService;
    private final Path examplesRoot;

    private final ProjectConfigLoader configLoader = new ProjectConfigLoader();
    private final DdlSchemaParser ddlParser = new DdlSchemaParser();
    private final DependencyPlanner planner = new DependencyPlanner();
    private final SyntheticDataGenerator generator = new SyntheticDataGenerator();

    // Scoped by "workspace" or "workspace::dataSourceId"
    private final Map<String, SchemaModel> liveSchemaCache = new ConcurrentHashMap<>();

    public WorkspaceService(
            SdgProperties props,
            WorkspaceStore store,
            AuditStore auditStore,
            LiveDatabaseService liveDatabaseService,
            DriverManagementService driverManagementService
    ) {
        this.store = store;
        this.auditStore = auditStore;
        this.liveDatabaseService = liveDatabaseService;
        this.driverManagementService = driverManagementService;
        this.examplesRoot = Path.of(props.examplesDir()).toAbsolutePath().normalize();
    }

    public String storageMode() {
        return store.storageMode();
    }

    public String storageEngineLabel() {
        return store.storageEngineLabel();
    }

    public int getVersion(String name) {
        return store.getVersion(sanitizeWorkspaceName(name));
    }

    public List<ProjectRevision> listRevisions(String name) {
        return store.listRevisions(sanitizeWorkspaceName(name));
    }

    public Optional<ProjectRevision> getRevision(String name, int revNo) {
        return store.getRevision(sanitizeWorkspaceName(name), revNo);
    }

    public ProjectConfig restoreRevision(String name, int revNo) throws IOException {
        String safe = sanitizeWorkspaceName(name);
        int newVersion = store.restoreRevision(safe, revNo, "local-user");
        clearLiveCacheForWorkspace(safe);
        auditStore.record("PROJECT_RESTORE", safe, Map.of("restoredFromRev", revNo, "newVersion", newVersion));
        return getConfig(safe);
    }

    public List<AuditStore.AuditEvent> listAuditEvents(String name, int limit) {
        String safe = (name != null && !name.isBlank()) ? sanitizeWorkspaceName(name) : null;
        return auditStore.listRecent(safe, limit);
    }

    public void seedExamplesIfEmpty() {
        store.seedExamplesIfEmpty(examplesRoot, configLoader);
    }

    public List<ApiDtos.WorkspaceSummary> listWorkspaces() throws IOException {
        List<ApiDtos.WorkspaceSummary> summaries = new ArrayList<>();
        for (String name : store.listWorkspaceNames()) {
            try {
                ProjectConfig cfg = getConfig(name);
                int tableCount = 0;
                try {
                    tableCount = resolveSchema(name, cfg).tableCount();
                } catch (Exception ignored) {}
                List<DataSourceConfig> dsList = effectiveDataSources(cfg);
                int ddlCount = cfg.getDataSources().isEmpty()
                        ? cfg.getDdlFiles().size()
                        : cfg.getDataSources().stream().mapToInt(d -> d.getDdlFiles().size()).sum();
                summaries.add(new ApiDtos.WorkspaceSummary(
                        name, cfg.getDialect(), cfg.getSeed(),
                        ddlCount, tableCount, dsList.size(),
                        List.copyOf(cfg.getDdlFiles()), dsList,
                        BUILTIN_SAMPLES.contains(name),
                        store.getVersion(name)
                ));
            } catch (Exception e) {
                log.debug("Skipping non-workspace entry {}: {}", name, e.getMessage());
            }
        }
        return summaries;
    }

    public ApiDtos.WorkspaceSummary createWorkspace(ApiDtos.CreateWorkspaceRequest req) throws IOException {
        String safeName = sanitizeWorkspaceName(req.name());
        ProjectConfig cfg = new ProjectConfig();
        cfg.setName(safeName);
        cfg.setDialect(req.dialect() != null ? req.dialect() : DialectType.DB2_ZOS);
        if (req.seed() != null) cfg.setSeed(req.seed());
        if (req.defaultRows() != null) cfg.setDefaultRows(req.defaultRows());

        store.createWorkspace(safeName, configLoader.toYaml(cfg));
        auditStore.record("PROJECT_CREATE", safeName, Map.of("dialect", cfg.getDialect().name()));
        return new ApiDtos.WorkspaceSummary(
                safeName, cfg.getDialect(), cfg.getSeed(), 0, 0, 1,
                List.of(), effectiveDataSources(cfg), false, 1
        );
    }

    public void deleteWorkspace(String name) throws IOException {
        String safe = sanitizeWorkspaceName(name);
        clearLiveCacheForWorkspace(safe);
        store.deleteWorkspace(safe);
        auditStore.record("PROJECT_DELETE", safe, Map.of());
    }

    public ApiDtos.SchemaResponse addDataSource(String name, ApiDtos.AddDataSourceRequest req) throws IOException {
        String safeName = sanitizeWorkspaceName(name);
        ProjectConfig cfg = getConfig(safeName);

        String dsId = sanitizeWorkspaceName(req.id() != null && !req.id().isBlank() ? req.id() : req.name());
        List<DataSourceConfig> sources = new ArrayList<>(cfg.getDataSources());

        if (sources.isEmpty()) {
            DataSourceConfig primary = new DataSourceConfig("primary", "Primary (" + cfg.getDialect() + ")", cfg.getDialect());
            primary.setDdlFiles(new ArrayList<>(cfg.getDdlFiles()));
            sources.add(primary);
            Map<String, dev.sdg.core.config.TableConfig> migrated = new LinkedHashMap<>();
            cfg.getTables().forEach((k, v) -> migrated.put(k.contains("::") ? k : "primary::" + k, v));
            cfg.setTables(migrated);
            migrateDefaultSnapshotToPrimary(safeName);
        }

        boolean exists = sources.stream().anyMatch(s -> s.getId().equalsIgnoreCase(dsId));
        if (exists) {
            throw new IllegalArgumentException("Data source already exists in project: " + dsId);
        }
        DataSourceConfig added = new DataSourceConfig(
                dsId,
                req.name() != null && !req.name().isBlank() ? req.name().trim() : dsId,
                req.dialect() != null ? req.dialect() : DialectType.SQL_SERVER
        );
        sources.add(added);
        cfg.setDataSources(sources);
        saveConfig(safeName, cfg);

        return getSchemaAndPlan(safeName);
    }

    public ApiDtos.SchemaResponse removeDataSource(String name, String dsId) throws IOException {
        String safeName = sanitizeWorkspaceName(name);
        ProjectConfig cfg = getConfig(safeName);
        List<DataSourceConfig> remaining = cfg.getDataSources().stream()
                .filter(d -> !d.getId().equalsIgnoreCase(dsId))
                .toList();
        cfg.setDataSources(new ArrayList<>(remaining));
        String prefix = dsId.toLowerCase(Locale.ROOT) + "::";
        cfg.setLogicalForeignKeys(new ArrayList<>(cfg.getLogicalForeignKeys().stream()
                .filter(fk -> !fk.getSourceTable().toLowerCase(Locale.ROOT).startsWith(prefix)
                        && !fk.getTargetTable().toLowerCase(Locale.ROOT).startsWith(prefix))
                .toList()));
        saveConfig(safeName, cfg);
        store.deleteSchemaSnapshot(safeName, dsId);
        liveSchemaCache.remove(liveCacheKey(safeName, dsId));
        return getSchemaAndPlan(safeName);
    }

    public ApiDtos.SchemaResponse addMapping(String name, ProjectConfig.LogicalForeignKeyConfig mapping) throws IOException {
        String safeName = sanitizeWorkspaceName(name);
        ProjectConfig cfg = getConfig(safeName);
        if (mapping.getSourceTable() == null || mapping.getTargetTable() == null
                || mapping.getSourceColumns().isEmpty()
                || mapping.getSourceColumns().size() != mapping.getTargetColumns().size()) {
            throw new IllegalArgumentException("Mapping requires sourceTable, targetTable, and equal-length column lists");
        }
        if (mapping.getName() == null || mapping.getName().isBlank()) {
            mapping.setName("MAP_" + System.currentTimeMillis());
        }
        List<ProjectConfig.LogicalForeignKeyConfig> updated = new ArrayList<>(cfg.getLogicalForeignKeys());
        updated.removeIf(existing -> mapping.getName().equalsIgnoreCase(existing.getName()));
        updated.add(mapping);
        cfg.setLogicalForeignKeys(updated);
        saveConfig(safeName, cfg);
        return getSchemaAndPlan(safeName);
    }

    public ApiDtos.SchemaResponse removeMapping(String name, String mappingName) throws IOException {
        String safeName = sanitizeWorkspaceName(name);
        ProjectConfig cfg = getConfig(safeName);
        List<ProjectConfig.LogicalForeignKeyConfig> updated = new ArrayList<>(cfg.getLogicalForeignKeys());
        updated.removeIf(m -> mappingName.equalsIgnoreCase(m.getName()));
        cfg.setLogicalForeignKeys(updated);
        saveConfig(safeName, cfg);
        return getSchemaAndPlan(safeName);
    }

    public ProjectConfig getConfig(String name) throws IOException {
        String yaml = store.readConfigYaml(sanitizeWorkspaceName(name));
        return configLoader.parseYaml(yaml);
    }

    public String getConfigYaml(String name) throws IOException {
        return store.readConfigYaml(sanitizeWorkspaceName(name));
    }

    public ProjectConfig saveConfig(String name, ProjectConfig config) throws IOException {
        return saveConfig(name, config, null, "Updated project configuration");
    }

    public ProjectConfig saveConfig(
            String name,
            ProjectConfig config,
            Integer expectedVersion,
            String changeSummary
    ) throws IOException {
        String safe = sanitizeWorkspaceName(name);
        config.setName(safe);
        int newVersion = store.writeConfigYaml(
                safe, configLoader.toYaml(config), expectedVersion, changeSummary, "local-user");
        auditStore.record("PROJECT_SAVE", safe, Map.of(
                "version", newVersion,
                "summary", changeSummary != null ? changeSummary : "Updated project configuration"
        ));
        return config;
    }

    public ProjectConfig saveConfigYaml(String name, String yamlContent) throws IOException {
        return saveConfigYaml(name, yamlContent, null, "Edited sdg-project.yaml");
    }

    public ProjectConfig saveConfigYaml(
            String name,
            String yamlContent,
            Integer expectedVersion,
            String changeSummary
    ) throws IOException {
        ProjectConfig parsed = configLoader.parseYaml(yamlContent);
        return saveConfig(name, parsed, expectedVersion,
                changeSummary != null && !changeSummary.isBlank() ? changeSummary : "Edited sdg-project.yaml");
    }

    public ApiDtos.SchemaResponse uploadDdl(String name, String filename, String sqlContent, String dataSourceId) throws IOException {
        String safeName = sanitizeWorkspaceName(name);
        ProjectConfig cfg = getConfig(safeName);

        SchemaModel previous = safeResolveSchema(safeName, cfg).orElse(null);
        String safeFile = sanitizeFileName(filename, "schema.sql");
        store.writeFile(safeName, safeFile, sqlContent);

        String effectiveDsId = null;
        if (!cfg.getDataSources().isEmpty()) {
            DataSourceConfig targetDs = (dataSourceId != null && !dataSourceId.isBlank())
                    ? cfg.findDataSource(dataSourceId)
                        .orElseThrow(() -> new IllegalArgumentException("Data source not found: " + dataSourceId))
                    : cfg.getDataSources().getFirst();
            effectiveDsId = targetDs.getId();
            if (!targetDs.getDdlFiles().contains(safeFile)) {
                List<String> files = new ArrayList<>(targetDs.getDdlFiles());
                files.add(safeFile);
                targetDs.setDdlFiles(files);
                saveConfig(safeName, cfg);
            }
            liveSchemaCache.remove(liveCacheKey(safeName, targetDs.getId()));
            store.deleteSchemaSnapshot(safeName, targetDs.getId());
        } else {
            if (!cfg.getDdlFiles().contains(safeFile)) {
                List<String> updated = new ArrayList<>(cfg.getDdlFiles());
                updated.add(safeFile);
                cfg.setDdlFiles(updated);
                saveConfig(safeName, cfg);
            }
            liveSchemaCache.remove(safeName);
            store.deleteSchemaSnapshot(safeName, null);
        }

        SchemaModel current = resolveSchema(safeName, cfg);
        SchemaDiff diff = hasPriorBaseline(previous, effectiveDsId) ? SchemaDiff.compare(previous, current) : null;
        return buildSchemaResponse(safeName, current, cfg, diff);
    }

    public String getDdlContent(String name, String filename) throws IOException {
        String safeName = sanitizeWorkspaceName(name);
        String safeFile = sanitizeFileName(filename, "schema.sql");
        return store.readFile(safeName, safeFile)
                .orElseThrow(() -> new NoSuchElementException("DDL file not found: " + filename));
    }

    public String uploadSeedFile(String name, String filename, String csvContent) throws IOException {
        String safeName = sanitizeWorkspaceName(name);
        String safeFile = sanitizeFileName(filename, "seed.csv");
        store.writeFile(safeName, safeFile, csvContent);
        return safeFile;
    }

    public ApiDtos.SchemaResponse getSchemaAndPlan(String name) throws IOException {
        String safeName = sanitizeWorkspaceName(name);
        ProjectConfig cfg = getConfig(safeName);
        SchemaModel schema = safeResolveSchema(safeName, cfg)
                .orElse(new SchemaModel(cfg.getDialect(), List.of()));
        return buildSchemaResponse(safeName, schema, cfg, null);
    }

    public ApiDtos.SchemaResponse reloadFromDdls(String name) throws IOException {
        String safeName = sanitizeWorkspaceName(name);
        clearLiveCacheForWorkspace(safeName);
        store.deleteAllSchemaSnapshots(safeName);
        return getSchemaAndPlan(safeName);
    }

    public ApiDtos.DbTestResponse testConnection(ApiDtos.DbConnectionRequest req) {
        return liveDatabaseService.testConnection(req);
    }

    public ApiDtos.DbDiscoverResponse discoverSchemas(ApiDtos.DbConnectionRequest req) {
        return liveDatabaseService.discoverSchemas(req);
    }

    public ApiDtos.DbDiscoverResponse discoverTables(ApiDtos.DbConnectionRequest req) {
        return liveDatabaseService.discoverTables(req);
    }

    public ApiDtos.ResolveDependenciesResponse resolveTableDependencies(ApiDtos.ResolveDependenciesRequest req) {
        return liveDatabaseService.resolveTableDependencies(req);
    }

    public ApiDtos.SchemaResponse introspectLiveDb(String name, ApiDtos.DbConnectionRequest req) throws Exception {
        JdbcSecurityValidator.validateJdbcUrl(req.jdbcUrl());
        String safeName = sanitizeWorkspaceName(name);
        ProjectConfig cfg = getConfig(safeName);
        SchemaModel previous = safeResolveSchema(safeName, cfg).orElse(null);

        DialectType effective = req.dialect() != null ? req.dialect() : DialectRegistry.detectFromJdbcUrl(req.jdbcUrl());
        SchemaModel liveSchema;
        try (Connection conn = DriverManager.getConnection(req.jdbcUrl(), req.username(), req.password())) {
            liveSchema = new JdbcSchemaIntrospector().introspect(conn, effective, req.schemas(), req.includeTables());
        }

        String effectiveDsId = null;
        if (!cfg.getDataSources().isEmpty() && req.dataSourceId() != null && !req.dataSourceId().isBlank()) {
            effectiveDsId = req.dataSourceId();
            liveSchemaCache.put(liveCacheKey(safeName, effectiveDsId), liveSchema);
            store.writeSchemaSnapshot(safeName, effectiveDsId, liveSchema);
            updateDataSourceConnectionMeta(cfg, effectiveDsId, req);
            saveConfig(safeName, cfg);
        } else {
            liveSchemaCache.put(safeName, liveSchema);
            store.writeSchemaSnapshot(safeName, null, liveSchema);
        }

        SchemaModel merged = resolveSchema(safeName, cfg);
        SchemaDiff diff = hasPriorBaseline(previous, effectiveDsId) ? SchemaDiff.compare(previous, merged) : null;
        return buildSchemaResponse(safeName, merged, cfg, diff);
    }

    public ProjectConfig profileLiveDb(String name, ApiDtos.DbConnectionRequest req) throws Exception {
        JdbcSecurityValidator.validateJdbcUrl(req.jdbcUrl());
        String safeName = sanitizeWorkspaceName(name);
        ProjectConfig cfg = getConfig(safeName);
        DialectType effective = req.dialect() != null ? req.dialect() : DialectRegistry.detectFromJdbcUrl(req.jdbcUrl());

        try (Connection conn = DriverManager.getConnection(req.jdbcUrl(), req.username(), req.password())) {
            SchemaModel schema = new JdbcSchemaIntrospector().introspect(conn, effective, req.schemas(), req.includeTables());
            if (!cfg.getDataSources().isEmpty() && req.dataSourceId() != null && !req.dataSourceId().isBlank()) {
                liveSchemaCache.put(liveCacheKey(safeName, req.dataSourceId()), schema);
                store.writeSchemaSnapshot(safeName, req.dataSourceId(), schema);
                updateDataSourceConnectionMeta(cfg, req.dataSourceId(), req);
                schema = schema.withDataSource(req.dataSourceId());
            } else {
                liveSchemaCache.put(safeName, schema);
                store.writeSchemaSnapshot(safeName, null, schema);
            }
            var profiles = new DatabaseProfiler().profileSchema(conn, schema);
            configLoader.applyProfileSuggestions(cfg, schema, profiles);
        }
        return saveConfig(safeName, cfg);
    }

    public ApiDtos.PreviewResponse previewTable(String name, ApiDtos.PreviewRequest req) throws IOException {
        String safeName = sanitizeWorkspaceName(name);
        ProjectConfig cfg = req.configOverride() != null ? req.configOverride() : getConfig(safeName);
        SchemaModel schema = resolveSchema(safeName, cfg);
        TableDef table = schema.findTable(req.table())
                .orElseThrow(() -> new IllegalArgumentException("Table not found: " + req.table()));
        int sampleSize = req.sampleSize() != null ? Math.clamp(req.sampleSize(), 1, 50) : 10;

        List<GeneratedRow> rows = generator.previewTable(schema, cfg, table.id(), sampleSize, resolveWorkspaceDir(safeName));
        List<String> cols = table.generatableColumns().stream().map(ColumnDef::name).toList();
        List<Map<String, Object>> rawRows = rows.stream().map(GeneratedRow::values).toList();
        return new ApiDtos.PreviewResponse(table.id().qualifiedName(), cols, rawRows);
    }

    public ApiDtos.GraphPreviewResponse previewConnectedGraph(String name, ApiDtos.GraphPreviewRequest req) throws IOException {
        String safeName = sanitizeWorkspaceName(name);
        ProjectConfig baseCfg = getConfig(safeName);
        ProjectConfig cfg = configLoader.parseYaml(configLoader.toYaml(baseCfg));
        SchemaModel schema = resolveSchema(safeName, cfg);
        int perTable = (req != null && req.rowsPerTable() != null) ? Math.clamp(req.rowsPerTable(), 1, 10) : 4;

        cfg.setDefaultRows(perTable);
        if (req != null && req.subsetTables() != null && !req.subsetTables().isEmpty()) {
            cfg.setSubsetTables(List.copyOf(req.subsetTables()));
            if (req.includeChildTables() != null) cfg.setIncludeChildTables(req.includeChildTables());
        }
        for (TableDef t : schema.allTables()) {
            var tc = cfg.findTableConfig(t.id()).orElse(null);
            if (tc != null) {
                if (tc.getRows() != null && tc.getRows() > perTable) tc.setRows(perTable);
                if (tc.getMinPerParent() != null && tc.getMinPerParent() > 2) tc.setMinPerParent(1);
                if (tc.getMaxPerParent() != null && tc.getMaxPerParent() > 2) tc.setMaxPerParent(2);
            }
        }

        Map<String, List<String>> colsByTable = new LinkedHashMap<>();
        Map<String, List<Map<String, Object>>> rowsByTable = new LinkedHashMap<>();
        RowSink collector = new RowSink() {
            @Override
            public void onTableStart(TableDef table, dev.sdg.core.config.TableMode mode) {
                if (mode == dev.sdg.core.config.TableMode.SKIP || mode == dev.sdg.core.config.TableMode.EXISTING_DB) return;
                String key = table.id().qualifiedName();
                colsByTable.put(key, table.generatableColumns().stream().map(ColumnDef::name).toList());
                rowsByTable.put(key, new ArrayList<>());
            }

            @Override
            public void onRow(GeneratedRow row) {
                List<Map<String, Object>> bucket = rowsByTable.get(row.tableId().qualifiedName());
                if (bucket != null && bucket.size() < 12) {
                    bucket.add(new LinkedHashMap<>(row.values()));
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

        generator.generate(schema, cfg, collector, resolveWorkspaceDir(safeName), dev.sdg.core.generator.ExistingKeyProvider.EMPTY);

        List<ApiDtos.PreviewResponse> previews = new ArrayList<>();
        colsByTable.forEach((tbl, cols) ->
                previews.add(new ApiDtos.PreviewResponse(tbl, cols, rowsByTable.getOrDefault(tbl, List.of()))));
        return new ApiDtos.GraphPreviewResponse(previews);
    }

    public List<DataMasker.DetectedPiiColumn> detectPiiColumns(String name) throws IOException {
        String safeName = sanitizeWorkspaceName(name);
        ProjectConfig cfg = getConfig(safeName);
        SchemaModel schema = resolveSchema(safeName, cfg);
        return DataMasker.detectPiiColumns(schema.allTables());
    }

    public List<String> readCsvHeaders(String name, String filename) throws IOException {
        Path p = resolveWorkspaceDir(sanitizeWorkspaceName(name)).resolve(sanitizeFileName(filename, "seed.csv"));
        if (!Files.isRegularFile(p)) return List.of();
        List<Map<String, String>> rows = SeedFileLoader.loadRawCsv(p);
        if (!rows.isEmpty()) return List.copyOf(rows.getFirst().keySet());
        List<String> lines = Files.readAllLines(p);
        if (lines.isEmpty()) return List.of();
        return Arrays.stream(lines.getFirst().split(","))
                .map(s -> s.replace("\"", "").trim())
                .filter(s -> !s.isBlank())
                .toList();
    }

    public SmartRuleSuggester.SuggestionResult suggestSmartRules(String name, boolean apply) throws IOException {
        String safeName = sanitizeWorkspaceName(name);
        ProjectConfig cfg = getConfig(safeName);
        SchemaModel rawSchema = resolveSchema(safeName, cfg);
        GenerationPlan plan = rawSchema.tableCount() > 0
                ? planner.plan(rawSchema, cfg)
                : new GenerationPlan(List.of(), List.of(), List.of());
        SchemaModel enriched = new SchemaModel(
                rawSchema.dialect(),
                plan.insertOrder().stream().map(tp -> tp.table()).toList(),
                rawSchema.dataSourceDialects()
        );
        SmartRuleSuggester.SuggestionResult res = new SmartRuleSuggester().suggest(enriched, cfg);
        if (apply && !res.suggestions().isEmpty()) {
            saveConfig(safeName, res.suggestedConfig());
        }
        return res;
    }

    public ApiDtos.DriversResponse listDrivers() throws IOException {
        return driverManagementService.listDrivers();
    }

    public ApiDtos.DriversResponse uploadDriverJar(String filename, byte[] jarBytes) throws IOException {
        return driverManagementService.uploadDriverJar(filename, jarBytes);
    }

    public void exportWorkspaceZip(String name, OutputStream out) throws IOException {
        store.exportWorkspaceZip(sanitizeWorkspaceName(name), out);
    }

    public ApiDtos.WorkspaceSummary importWorkspaceZip(String desiredName, InputStream zipStream) throws IOException {
        String baseName = sanitizeWorkspaceName(
                desiredName != null && !desiredName.isBlank() ? desiredName : "imported-" + System.currentTimeMillis()
        );
        String finalName = baseName;
        int suffix = 2;
        while (store.exists(finalName)) {
            finalName = baseName + "-" + suffix++;
        }

        boolean foundYaml = store.importWorkspaceZip(finalName, zipStream);
        if (!foundYaml) {
            ProjectConfig fallback = new ProjectConfig();
            fallback.setName(finalName);
            saveConfig(finalName, fallback);
        } else {
            ProjectConfig cfg = getConfig(finalName);
            cfg.setName(finalName);
            saveConfig(finalName, cfg);
        }

        ProjectConfig cfg = getConfig(finalName);
        int tableCount = safeResolveSchema(finalName, cfg).map(SchemaModel::tableCount).orElse(0);
        List<DataSourceConfig> dsList = effectiveDataSources(cfg);
        int ddlCount = cfg.getDataSources().isEmpty()
                ? cfg.getDdlFiles().size()
                : cfg.getDataSources().stream().mapToInt(d -> d.getDdlFiles().size()).sum();
        auditStore.record("PROJECT_IMPORT", finalName, Map.of("tables", tableCount));
        return new ApiDtos.WorkspaceSummary(
                finalName, cfg.getDialect(), cfg.getSeed(), ddlCount, tableCount, dsList.size(),
                cfg.getDdlFiles(), dsList, false, store.getVersion(finalName)
        );
    }

    public SchemaModel resolveSchema(String name, ProjectConfig cfg) throws IOException {
        String safeName = sanitizeWorkspaceName(name);
        Path dir = resolveWorkspaceDir(safeName);

        if (cfg.getDataSources() != null && !cfg.getDataSources().isEmpty()) {
            Map<String, SchemaModel> byDs = new LinkedHashMap<>();
            for (DataSourceConfig ds : cfg.getDataSources()) {
                String cacheKey = liveCacheKey(safeName, ds.getId());
                SchemaModel cachedDs = liveSchemaCache.get(cacheKey);
                if (cachedDs == null) {
                    cachedDs = store.readSchemaSnapshot(safeName, ds.getId()).orElse(null);
                    if (cachedDs != null) liveSchemaCache.put(cacheKey, cachedDs);
                }
                if (cachedDs != null) {
                    byDs.put(ds.getId(), cachedDs);
                    continue;
                }
                List<Path> ddlPaths = resolveExistingPaths(dir, ds.getDdlFiles());
                SchemaModel parsed = ddlPaths.isEmpty()
                        ? new SchemaModel(ds.getDialect(), List.of())
                        : ddlParser.parseFiles(ddlPaths, ds.getDialect());
                byDs.put(ds.getId(), parsed);
            }
            return SchemaModel.merge(cfg.getDialect(), byDs);
        }

        SchemaModel cached = liveSchemaCache.get(safeName);
        if (cached == null) {
            cached = store.readSchemaSnapshot(safeName, null).orElse(null);
            if (cached != null) liveSchemaCache.put(safeName, cached);
        }
        if (cached != null) return cached;

        List<Path> ddlPaths = resolveExistingPaths(dir, cfg.getDdlFiles());
        if (ddlPaths.isEmpty()) {
            return new SchemaModel(cfg.getDialect(), List.of());
        }
        return ddlParser.parseFiles(ddlPaths, cfg.getDialect());
    }

    public Path resolveWorkspaceDir(String safeName) {
        return store.resolveLocalWorkspaceDir(safeName);
    }

    private void migrateDefaultSnapshotToPrimary(String safeName) {
        SchemaModel cachedDefault = liveSchemaCache.remove(safeName);
        if (cachedDefault != null) {
            liveSchemaCache.put(liveCacheKey(safeName, "primary"), cachedDefault);
        }
        store.migrateDefaultSnapshotToPrimary(safeName);
    }

    private void clearLiveCacheForWorkspace(String safeName) {
        liveSchemaCache.remove(safeName);
        liveSchemaCache.keySet().removeIf(k -> k.startsWith(safeName + "::"));
    }

    private static void updateDataSourceConnectionMeta(
            ProjectConfig cfg, String dsId, ApiDtos.DbConnectionRequest req
    ) {
        cfg.findDataSource(dsId).ifPresent(ds -> {
            if (req.jdbcUrl() != null && !req.jdbcUrl().isBlank()) {
                ds.setJdbcUrl(JdbcSecurityValidator.redactJdbcUrl(req.jdbcUrl().trim()));
            }
            if (req.schemas() != null && !req.schemas().isEmpty()) {
                ds.setSchemas(List.copyOf(req.schemas()));
            }
            if (req.includeTables() != null) {
                ds.setIncludeTables(List.copyOf(req.includeTables()));
            }
        });
    }

    private static List<Path> resolveExistingPaths(Path dir, List<String> relativeFiles) {
        List<Path> paths = new ArrayList<>();
        for (String rel : relativeFiles) {
            Path p = dir.resolve(rel).normalize();
            if (Files.exists(p)) paths.add(p);
        }
        return paths;
    }

    private static String liveCacheKey(String ws, String dsId) {
        return ws + "::" + dsId;
    }

    private static List<DataSourceConfig> effectiveDataSources(ProjectConfig cfg) {
        if (cfg.getDataSources() != null && !cfg.getDataSources().isEmpty()) {
            return List.copyOf(cfg.getDataSources());
        }
        DataSourceConfig single = new DataSourceConfig("default", cfg.getDialect().name(), cfg.getDialect());
        single.setDdlFiles(List.copyOf(cfg.getDdlFiles()));
        return List.of(single);
    }

    private static boolean hasPriorBaseline(SchemaModel previous, String dataSourceId) {
        if (previous == null || previous.tableCount() == 0) return false;
        if (dataSourceId == null || dataSourceId.isBlank()) return true;
        return previous.allTables().stream()
                .anyMatch(t -> dataSourceId.equalsIgnoreCase(t.id().dataSource()));
    }

    private Optional<SchemaModel> safeResolveSchema(String name, ProjectConfig cfg) {
        try {
            SchemaModel s = resolveSchema(name, cfg);
            return s.tableCount() > 0 ? Optional.of(s) : Optional.empty();
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    private ApiDtos.SchemaResponse buildSchemaResponse(
            String workspace, SchemaModel schema, ProjectConfig cfg, SchemaDiff diff
    ) {
        List<String> issues = configLoader.validate(schema, cfg);
        GenerationPlan plan = schema.tableCount() > 0
                ? planner.plan(schema, cfg)
                : new GenerationPlan(List.of(), List.of(), List.of());
        List<TableDef> enrichedTables = plan.insertOrder().stream()
                .map(tp -> tp.table())
                .toList();
        return new ApiDtos.SchemaResponse(
                workspace,
                schema.dialect(),
                effectiveDataSources(cfg),
                enrichedTables.isEmpty() ? schema.allTables() : enrichedTables,
                plan,
                issues,
                diff
        );
    }

    public static String sanitizeWorkspaceName(String raw) {
        if (raw == null || raw.isBlank()) throw new IllegalArgumentException("Workspace name is required");
        String cleaned = raw.trim().replaceAll("[^A-Za-z0-9._-]", "-");
        if (cleaned.isEmpty() || cleaned.equals(".") || cleaned.equals("..")) {
            throw new IllegalArgumentException("Invalid workspace name: " + raw);
        }
        return cleaned;
    }

    private static String sanitizeFileName(String raw, String fallback) {
        if (raw == null || raw.isBlank()) return fallback;
        String base = Path.of(raw).getFileName().toString().replaceAll("[^A-Za-z0-9._-]", "_");
        return base.isEmpty() ? fallback : base;
    }
}
