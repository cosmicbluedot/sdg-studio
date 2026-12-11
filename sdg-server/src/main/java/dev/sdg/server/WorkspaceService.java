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
import dev.sdg.core.parser.DriverLoader;
import dev.sdg.core.parser.JdbcSchemaIntrospector;
import dev.sdg.core.planner.DependencyPlanner;
import dev.sdg.core.planner.GenerationPlan;
import dev.sdg.core.schema.*;
import dev.sdg.core.security.JdbcSecurityValidator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/**
 * Manages Git-friendly project workspaces ({@code workspaces/<name>/sdg-project.yaml} + DDL/seed files),
 * supporting both single-source and multi-datasource projects with cross-datasource mappings.
 */
@Service
public class WorkspaceService {

    private static final Logger log = LoggerFactory.getLogger(WorkspaceService.class);
    private static final Set<String> BUILTIN_SAMPLES = Set.of(
            "banking-db2-zos", "ecommerce-postgres", "orders-sqlserver",
            "enterprise-multi-db", "live-pg-mysql-multi-db"
    );

    private final Path workspacesRoot;
    private final Path driversRoot;
    private final Path examplesRoot;
    private final boolean allowDriverUpload;
    private final ProjectConfigLoader configLoader = new ProjectConfigLoader();
    private final DdlSchemaParser ddlParser = new DdlSchemaParser();
    private final DependencyPlanner planner = new DependencyPlanner();
    private final SyntheticDataGenerator generator = new SyntheticDataGenerator();
    private final JsonMapper snapshotMapper = JsonMapper.builder()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
            .build();

    private record SchemaSnapshot(DialectType dialect, List<TableDef> tables) {}

    // Scoped by "workspace" or "workspace::dataSourceId"
    private final Map<String, SchemaModel> liveSchemaCache = new ConcurrentHashMap<>();

    public WorkspaceService(SdgProperties props) throws IOException {
        this.workspacesRoot = Path.of(props.workspacesDir()).toAbsolutePath().normalize();
        this.driversRoot = Path.of(props.driversDir()).toAbsolutePath().normalize();
        this.examplesRoot = Path.of(props.examplesDir()).toAbsolutePath().normalize();
        this.allowDriverUpload = props.isDriverUploadAllowed();
        Files.createDirectories(this.workspacesRoot);
        Files.createDirectories(this.driversRoot);
    }

    public void seedExamplesIfEmpty() {
        if (!Files.isDirectory(examplesRoot)) return;
        try (Stream<Path> examples = Files.list(examplesRoot)) {
            for (Path exampleDir : examples.filter(Files::isDirectory).toList()) {
                Path target = workspacesRoot.resolve(exampleDir.getFileName());
                if (Files.exists(target)) continue;
                copyDirectory(exampleDir, target);
                if (!Files.exists(target.resolve("sdg-project.yaml"))) {
                    ProjectConfig cfg = new ProjectConfig();
                    cfg.setName(exampleDir.getFileName().toString());
                    cfg.setDialect(exampleDir.getFileName().toString().contains("sqlserver")
                            ? DialectType.SQL_SERVER : DialectType.GENERIC);
                    if (Files.exists(target.resolve("schema.sql"))) {
                        cfg.setDdlFiles(List.of("schema.sql"));
                    }
                    configLoader.save(cfg, target.resolve("sdg-project.yaml"));
                }
                log.info("Seeded example workspace '{}'", exampleDir.getFileName());
            }
        } catch (IOException e) {
            log.warn("Could not seed example workspaces: {}", e.getMessage());
        }
    }

    public List<ApiDtos.WorkspaceSummary> listWorkspaces() throws IOException {
        List<ApiDtos.WorkspaceSummary> summaries = new ArrayList<>();
        try (Stream<Path> dirs = Files.list(workspacesRoot)) {
            for (Path dir : dirs.filter(Files::isDirectory).sorted().toList()) {
                String name = dir.getFileName().toString();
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
                            BUILTIN_SAMPLES.contains(name)
                    ));
                } catch (Exception e) {
                    log.debug("Skipping non-workspace directory {}: {}", name, e.getMessage());
                }
            }
        }
        return summaries;
    }

    public ApiDtos.WorkspaceSummary createWorkspace(ApiDtos.CreateWorkspaceRequest req) throws IOException {
        String safeName = sanitizeWorkspaceName(req.name());
        Path dir = resolveWorkspaceDir(safeName);
        if (Files.exists(dir)) {
            throw new IllegalArgumentException("Project already exists: " + safeName);
        }
        Files.createDirectories(dir);

        ProjectConfig cfg = new ProjectConfig();
        cfg.setName(safeName);
        cfg.setDialect(req.dialect() != null ? req.dialect() : DialectType.DB2_ZOS);
        if (req.seed() != null) cfg.setSeed(req.seed());
        if (req.defaultRows() != null) cfg.setDefaultRows(req.defaultRows());

        configLoader.save(cfg, dir.resolve("sdg-project.yaml"));
        return new ApiDtos.WorkspaceSummary(
                safeName, cfg.getDialect(), cfg.getSeed(), 0, 0, 1,
                List.of(), effectiveDataSources(cfg), false
        );
    }

    public void deleteWorkspace(String name) throws IOException {
        String safe = sanitizeWorkspaceName(name);
        Path dir = resolveWorkspaceDir(safe);
        if (!Files.exists(dir)) return;
        clearLiveCacheForWorkspace(safe);
        try (Stream<Path> walk = Files.walk(dir)) {
            for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(p);
            }
        }
    }

    public ApiDtos.SchemaResponse addDataSource(String name, ApiDtos.AddDataSourceRequest req) throws IOException {
        String safeName = sanitizeWorkspaceName(name);
        ProjectConfig cfg = getConfig(safeName);

        String dsId = sanitizeWorkspaceName(req.id() != null && !req.id().isBlank() ? req.id() : req.name());
        List<DataSourceConfig> sources = new ArrayList<>(cfg.getDataSources());

        // If converting from a single-source project, promote existing DDLs & live snapshot into the primary data source
        if (sources.isEmpty()) {
            DataSourceConfig primary = new DataSourceConfig("primary", "Primary (" + cfg.getDialect() + ")", cfg.getDialect());
            primary.setDdlFiles(new ArrayList<>(cfg.getDdlFiles()));
            sources.add(primary);
            // Prefix existing table configs with "primary::" so rules stay intact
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
        // Clean up mappings referencing the removed data source
        String prefix = dsId.toLowerCase(Locale.ROOT) + "::";
        cfg.setLogicalForeignKeys(new ArrayList<>(cfg.getLogicalForeignKeys().stream()
                .filter(fk -> !fk.getSourceTable().toLowerCase(Locale.ROOT).startsWith(prefix)
                        && !fk.getTargetTable().toLowerCase(Locale.ROOT).startsWith(prefix))
                .toList()));
        saveConfig(safeName, cfg);
        deleteSnapshot(safeName, dsId);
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
        Path yaml = resolveWorkspaceDir(sanitizeWorkspaceName(name)).resolve("sdg-project.yaml");
        if (!Files.exists(yaml)) {
            throw new NoSuchElementException("Workspace not found: " + name);
        }
        return configLoader.load(yaml);
    }

    public String getConfigYaml(String name) throws IOException {
        Path yaml = resolveWorkspaceDir(sanitizeWorkspaceName(name)).resolve("sdg-project.yaml");
        if (!Files.exists(yaml)) {
            throw new NoSuchElementException("Workspace not found: " + name);
        }
        return Files.readString(yaml, StandardCharsets.UTF_8);
    }

    public ProjectConfig saveConfig(String name, ProjectConfig config) throws IOException {
        String safe = sanitizeWorkspaceName(name);
        config.setName(safe);
        configLoader.save(config, resolveWorkspaceDir(safe).resolve("sdg-project.yaml"));
        return config;
    }

    public ProjectConfig saveConfigYaml(String name, String yamlContent) throws IOException {
        ProjectConfig parsed = configLoader.parseYaml(yamlContent);
        return saveConfig(name, parsed);
    }

    public ApiDtos.SchemaResponse uploadDdl(String name, String filename, String sqlContent, String dataSourceId) throws IOException {
        String safeName = sanitizeWorkspaceName(name);
        Path dir = resolveWorkspaceDir(safeName);
        ProjectConfig cfg = getConfig(safeName);

        SchemaModel previous = safeResolveSchema(safeName, cfg).orElse(null);
        String safeFile = sanitizeFileName(filename, "schema.sql");
        Files.writeString(dir.resolve(safeFile), sqlContent, StandardCharsets.UTF_8);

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
                configLoader.save(cfg, dir.resolve("sdg-project.yaml"));
            }
            liveSchemaCache.remove(liveCacheKey(safeName, targetDs.getId()));
            deleteSnapshot(safeName, targetDs.getId());
        } else {
            if (!cfg.getDdlFiles().contains(safeFile)) {
                List<String> updated = new ArrayList<>(cfg.getDdlFiles());
                updated.add(safeFile);
                cfg.setDdlFiles(updated);
                configLoader.save(cfg, dir.resolve("sdg-project.yaml"));
            }
            liveSchemaCache.remove(safeName);
            deleteSnapshot(safeName, null);
        }

        SchemaModel current = resolveSchema(safeName, cfg);
        SchemaDiff diff = hasPriorBaseline(previous, effectiveDsId) ? SchemaDiff.compare(previous, current) : null;
        return buildSchemaResponse(safeName, current, cfg, diff);
    }

    public String getDdlContent(String name, String filename) throws IOException {
        Path file = resolveWorkspaceDir(sanitizeWorkspaceName(name)).resolve(sanitizeFileName(filename, "schema.sql"));
        if (!Files.exists(file)) throw new NoSuchElementException("DDL file not found: " + filename);
        return Files.readString(file, StandardCharsets.UTF_8);
    }

    public String uploadSeedFile(String name, String filename, String csvContent) throws IOException {
        String safeName = sanitizeWorkspaceName(name);
        String safeFile = sanitizeFileName(filename, "seed.csv");
        Files.writeString(resolveWorkspaceDir(safeName).resolve(safeFile), csvContent, StandardCharsets.UTF_8);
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
        deleteAllSnapshots(safeName);
        return getSchemaAndPlan(safeName);
    }

    public ApiDtos.DbTestResponse testConnection(ApiDtos.DbConnectionRequest req) {
        try {
            JdbcSecurityValidator.validateJdbcUrl(req.jdbcUrl());
        } catch (SecurityException se) {
            return new ApiDtos.DbTestResponse(false, null, null, se.getMessage());
        }
        try (Connection conn = DriverManager.getConnection(req.jdbcUrl(), req.username(), req.password())) {
            var meta = conn.getMetaData();
            return new ApiDtos.DbTestResponse(true, meta.getDatabaseProductName(), meta.getDatabaseProductVersion(), null);
        } catch (SQLException e) {
            return new ApiDtos.DbTestResponse(false, null, null, JdbcSecurityValidator.sanitizeErrorMessage(e.getMessage()));
        }
    }

    public ApiDtos.DbDiscoverResponse discoverSchemas(ApiDtos.DbConnectionRequest req) {
        JdbcSecurityValidator.validateJdbcUrl(req.jdbcUrl());
        DialectType effective = req.dialect() != null ? req.dialect() : DialectRegistry.detectFromJdbcUrl(req.jdbcUrl());
        try (Connection conn = DriverManager.getConnection(req.jdbcUrl(), req.username(), req.password())) {
            List<String> schemas = new JdbcSchemaIntrospector().discoverSchemas(conn, effective);
            return new ApiDtos.DbDiscoverResponse(schemas, null);
        } catch (SQLException e) {
            return new ApiDtos.DbDiscoverResponse(List.of(), JdbcSecurityValidator.sanitizeErrorMessage(e.getMessage()));
        }
    }

    public ApiDtos.DbDiscoverResponse discoverTables(ApiDtos.DbConnectionRequest req) {
        JdbcSecurityValidator.validateJdbcUrl(req.jdbcUrl());
        DialectType effective = req.dialect() != null ? req.dialect() : DialectRegistry.detectFromJdbcUrl(req.jdbcUrl());
        try (Connection conn = DriverManager.getConnection(req.jdbcUrl(), req.username(), req.password())) {
            List<String> tables = new JdbcSchemaIntrospector().discoverTables(conn, effective, req.schemas());
            return new ApiDtos.DbDiscoverResponse(tables, null);
        } catch (SQLException e) {
            return new ApiDtos.DbDiscoverResponse(List.of(), JdbcSecurityValidator.sanitizeErrorMessage(e.getMessage()));
        }
    }

    public ApiDtos.ResolveDependenciesResponse resolveTableDependencies(ApiDtos.ResolveDependenciesRequest req) {
        JdbcSecurityValidator.validateJdbcUrl(req.jdbcUrl());
        DialectType effective = req.dialect() != null ? req.dialect() : DialectRegistry.detectFromJdbcUrl(req.jdbcUrl());
        boolean incParents = req.includeParents() == null || req.includeParents();
        boolean incChildren = Boolean.TRUE.equals(req.includeChildren());
        int depth = req.childDepth() != null ? Math.clamp(req.childDepth(), 1, 8) : 1;
        try (Connection conn = DriverManager.getConnection(req.jdbcUrl(), req.username(), req.password())) {
            JdbcSchemaIntrospector.DependencyResolution res = new JdbcSchemaIntrospector().resolveTableDependencies(
                    conn, effective, req.schemas(), req.selectedTables(), incParents, incChildren, depth
            );
            return new ApiDtos.ResolveDependenciesResponse(
                    res.selectedTables(), res.addedParents(), res.addedChildren(), res.reasons(), res.allTables(), null
            );
        } catch (SQLException e) {
            return new ApiDtos.ResolveDependenciesResponse(
                    List.of(), List.of(), List.of(), Map.of(), List.of(), JdbcSecurityValidator.sanitizeErrorMessage(e.getMessage())
            );
        }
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
            writeSnapshot(safeName, effectiveDsId, liveSchema);
            cfg.findDataSource(effectiveDsId).ifPresent(ds -> {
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
            saveConfig(safeName, cfg);
        } else {
            liveSchemaCache.put(safeName, liveSchema);
            writeSnapshot(safeName, null, liveSchema);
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
                writeSnapshot(safeName, req.dataSourceId(), schema);
                cfg.findDataSource(req.dataSourceId()).ifPresent(ds -> {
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
                schema = schema.withDataSource(req.dataSourceId());
            } else {
                liveSchemaCache.put(safeName, schema);
                writeSnapshot(safeName, null, schema);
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

    /**
     * Generates a small, FK-consistent in-memory vertical slice across the entire connected graph
     * so users can preview parent and child rows side-by-side before launching a full run.
     */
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
        // Cap per-table rows & cardinality for instant in-memory graph preview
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
                    boolean match = true;
                    for (Map.Entry<String, Object> pk : pkValues.entrySet()) {
                        if (!Objects.equals(r.get(pk.getKey()), pk.getValue())) {
                            match = false;
                            break;
                        }
                    }
                    if (match) {
                        r.putAll(updates);
                        break;
                    }
                }
            }
        };

        generator.generate(schema, cfg, collector, resolveWorkspaceDir(safeName), dev.sdg.core.generator.ExistingKeyProvider.EMPTY);

        List<ApiDtos.PreviewResponse> previews = new ArrayList<>();
        for (Map.Entry<String, List<String>> e : colsByTable.entrySet()) {
            previews.add(new ApiDtos.PreviewResponse(e.getKey(), e.getValue(), rowsByTable.getOrDefault(e.getKey(), List.of())));
        }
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
        return Arrays.stream(lines.getFirst().split(",")).map(s -> s.replace("\"", "").trim()).filter(s -> !s.isBlank()).toList();
    }

    public SmartRuleSuggester.SuggestionResult suggestSmartRules(String name, boolean apply) throws IOException {
        String safeName = sanitizeWorkspaceName(name);
        ProjectConfig cfg = getConfig(safeName);
        SchemaModel rawSchema = resolveSchema(safeName, cfg);
        // Enrich with logical/cross-source FKs via DependencyPlanner so cross-DB rollups & cardinalities are detected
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
        List<Driver> registered = Collections.list(DriverManager.getDrivers());
        List<ApiDtos.DriverDialectStatus> statuses = List.of(
                probeDriver(DialectType.POSTGRESQL, "PostgreSQL", "jdbc:postgresql://localhost:5432/db", "Built-in (postgresql.jar)", registered),
                probeDriver(DialectType.MYSQL, "MySQL / MariaDB", "jdbc:mysql://localhost:3306/db", "Built-in (mysql-connector-j.jar)", registered),
                probeDriver(DialectType.SQL_SERVER, "Microsoft SQL Server", "jdbc:sqlserver://localhost:1433;databaseName=db", "Upload mssql-jdbc-*.jar", registered),
                probeDriver(DialectType.DB2_ZOS, "IBM DB2 (z/OS & LUW)", "jdbc:db2://localhost:50000/DB", "Upload db2jcc4.jar (+ license JAR)", registered),
                probeDriver(DialectType.ORACLE, "Oracle Database", "jdbc:oracle:thin:@localhost:1521:ORCL", "Upload ojdbc11.jar", registered)
        );
        List<String> jars = new ArrayList<>();
        if (Files.isDirectory(driversRoot)) {
            try (Stream<Path> files = Files.list(driversRoot)) {
                files.filter(f -> f.toString().toLowerCase(Locale.ROOT).endsWith(".jar"))
                        .map(f -> f.getFileName().toString())
                        .sorted()
                        .forEach(jars::add);
            }
        }
        return new ApiDtos.DriversResponse(statuses, jars);
    }

    public ApiDtos.DriversResponse uploadDriverJar(String filename, byte[] jarBytes) throws IOException {
        if (!allowDriverUpload) {
            throw new SecurityException("Runtime JDBC driver uploads are disabled by server policy (SDG_ALLOW_DRIVER_UPLOAD=false)");
        }
        String safeFile = sanitizeFileName(filename, "driver.jar");
        if (!safeFile.toLowerCase(Locale.ROOT).endsWith(".jar")) {
            throw new IllegalArgumentException("Only .jar JDBC driver files are supported");
        }
        if (jarBytes == null || jarBytes.length < 4
                || jarBytes[0] != 0x50 || jarBytes[1] != 0x4B || jarBytes[2] != 0x03 || jarBytes[3] != 0x04) {
            throw new SecurityException("Uploaded file does not have a valid JAR/ZIP archive header");
        }
        Files.createDirectories(driversRoot);
        Files.write(driversRoot.resolve(safeFile), jarBytes);
        DriverLoader.loadDriversFromDirectory(driversRoot);
        return listDrivers();
    }

    public void exportWorkspaceZip(String name, OutputStream out) throws IOException {
        String safeName = sanitizeWorkspaceName(name);
        Path dir = resolveWorkspaceDir(safeName);
        if (!Files.isDirectory(dir)) {
            throw new NoSuchElementException("Workspace not found: " + name);
        }
        try (ZipOutputStream zos = new ZipOutputStream(out);
             Stream<Path> walk = Files.walk(dir)) {
            for (Path p : walk.filter(Files::isRegularFile).sorted().toList()) {
                String rel = dir.relativize(p).toString().replace('\\', '/');
                zos.putNextEntry(new ZipEntry(rel));
                Files.copy(p, zos);
                zos.closeEntry();
            }
        }
    }

    public ApiDtos.WorkspaceSummary importWorkspaceZip(String desiredName, InputStream zipStream) throws IOException {
        String baseName = sanitizeWorkspaceName(
                desiredName != null && !desiredName.isBlank() ? desiredName : "imported-" + System.currentTimeMillis()
        );
        String finalName = baseName;
        int suffix = 2;
        while (Files.exists(resolveWorkspaceDir(finalName))) {
            finalName = baseName + "-" + suffix++;
        }
        Path targetDir = resolveWorkspaceDir(finalName);
        Files.createDirectories(targetDir);

        boolean foundYaml = false;
        final int maxEntries = 500;
        final long maxTotalBytes = 50L * 1024 * 1024; // 50 MB zip-bomb cap
        int entryCount = 0;
        long totalBytes = 0;
        Set<String> allowedExts = Set.of(".yaml", ".yml", ".sql", ".ddl", ".csv", ".json", ".txt", ".md");
        byte[] buf = new byte[8192];

        try (ZipInputStream zis = new ZipInputStream(zipStream)) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                if (entry.isDirectory()) continue;
                if (++entryCount > maxEntries) {
                    throw new SecurityException("Workspace archive exceeds maximum allowed entry count (" + maxEntries + ")");
                }
                String entryName = entry.getName().replace('\\', '/');
                while (entryName.startsWith("/")) entryName = entryName.substring(1);
                Path dest = targetDir.resolve(entryName).normalize();
                if (!dest.startsWith(targetDir)) {
                    throw new SecurityException("Invalid zip entry path (Zip Slip blocked): " + entry.getName());
                }
                String lowerFile = dest.getFileName().toString().toLowerCase(Locale.ROOT);
                boolean extAllowed = allowedExts.stream().anyMatch(lowerFile::endsWith);
                if (!extAllowed) {
                    throw new SecurityException("Disallowed file type in workspace archive: " + dest.getFileName());
                }
                Files.createDirectories(dest.getParent());
                try (OutputStream out = Files.newOutputStream(dest)) {
                    int n;
                    while ((n = zis.read(buf)) > 0) {
                        totalBytes += n;
                        if (totalBytes > maxTotalBytes) {
                            throw new SecurityException("Workspace archive exceeds maximum uncompressed size (50 MB)");
                        }
                        out.write(buf, 0, n);
                    }
                }
                if (dest.getFileName().toString().equals("sdg-project.yaml")) {
                    foundYaml = true;
                }
                zis.closeEntry();
            }
        }

        if (!foundYaml) {
            ProjectConfig fallback = new ProjectConfig();
            fallback.setName(finalName);
            configLoader.save(fallback, targetDir.resolve("sdg-project.yaml"));
        } else {
            ProjectConfig cfg = configLoader.load(targetDir.resolve("sdg-project.yaml"));
            cfg.setName(finalName);
            configLoader.save(cfg, targetDir.resolve("sdg-project.yaml"));
        }

        ProjectConfig cfg = getConfig(finalName);
        int tableCount = safeResolveSchema(finalName, cfg).map(SchemaModel::tableCount).orElse(0);
        List<DataSourceConfig> dsList = effectiveDataSources(cfg);
        int ddlCount = cfg.getDataSources().isEmpty()
                ? cfg.getDdlFiles().size()
                : cfg.getDataSources().stream().mapToInt(d -> d.getDdlFiles().size()).sum();
        return new ApiDtos.WorkspaceSummary(
                finalName, cfg.getDialect(), cfg.getSeed(), ddlCount, tableCount, dsList.size(),
                cfg.getDdlFiles(), dsList, false
        );
    }

    private static ApiDtos.DriverDialectStatus probeDriver(
            DialectType dialect,
            String displayName,
            String probeUrl,
            String hint,
            List<Driver> registered
    ) {
        for (Driver d : registered) {
            try {
                if (d.acceptsURL(probeUrl)) {
                    return new ApiDtos.DriverDialectStatus(dialect, displayName, true, d.getClass().getName(), hint);
                }
            } catch (Exception ignored) {}
        }
        return new ApiDtos.DriverDialectStatus(dialect, displayName, false, null, hint);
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
                    cachedDs = readSnapshot(safeName, ds.getId()).orElse(null);
                    if (cachedDs != null) {
                        liveSchemaCache.put(cacheKey, cachedDs);
                    }
                }
                if (cachedDs != null) {
                    byDs.put(ds.getId(), cachedDs);
                    continue;
                }
                List<Path> ddlPaths = new ArrayList<>();
                for (String rel : ds.getDdlFiles()) {
                    Path p = dir.resolve(rel).normalize();
                    if (Files.exists(p)) ddlPaths.add(p);
                }
                SchemaModel parsed = ddlPaths.isEmpty()
                        ? new SchemaModel(ds.getDialect(), List.of())
                        : ddlParser.parseFiles(ddlPaths, ds.getDialect());
                byDs.put(ds.getId(), parsed);
            }
            return SchemaModel.merge(cfg.getDialect(), byDs);
        }

        SchemaModel cached = liveSchemaCache.get(safeName);
        if (cached == null) {
            cached = readSnapshot(safeName, null).orElse(null);
            if (cached != null) {
                liveSchemaCache.put(safeName, cached);
            }
        }
        if (cached != null) return cached;

        List<Path> ddlPaths = new ArrayList<>();
        for (String rel : cfg.getDdlFiles()) {
            Path p = dir.resolve(rel).normalize();
            if (Files.exists(p)) ddlPaths.add(p);
        }
        if (ddlPaths.isEmpty()) {
            return new SchemaModel(cfg.getDialect(), List.of());
        }
        return ddlParser.parseFiles(ddlPaths, cfg.getDialect());
    }

    private Path snapshotPath(String safeName, String dsId) {
        String file = (dsId == null || dsId.isBlank()) ? "default.json" : sanitizeWorkspaceName(dsId) + ".json";
        return resolveWorkspaceDir(safeName).resolve(".sdg-schemas").resolve(file);
    }

    private void writeSnapshot(String safeName, String dsId, SchemaModel model) {
        try {
            Path target = snapshotPath(safeName, dsId);
            Files.createDirectories(target.getParent());
            SchemaSnapshot snap = new SchemaSnapshot(model.dialect(), model.allTables());
            String json = snapshotMapper.writerWithDefaultPrettyPrinter().writeValueAsString(snap);
            Files.writeString(target, json, StandardCharsets.UTF_8);
        } catch (Exception e) {
            log.warn("Could not persist live schema snapshot for {} ({}): {}", safeName, dsId, e.getMessage());
        }
    }

    private Optional<SchemaModel> readSnapshot(String safeName, String dsId) {
        Path target = snapshotPath(safeName, dsId);
        if (!Files.isRegularFile(target)) return Optional.empty();
        try {
            SchemaSnapshot snap = snapshotMapper.readValue(Files.readString(target, StandardCharsets.UTF_8), SchemaSnapshot.class);
            if (snap == null || snap.tables() == null) return Optional.empty();
            return Optional.of(new SchemaModel(snap.dialect() != null ? snap.dialect() : DialectType.GENERIC, snap.tables()));
        } catch (Exception e) {
            log.warn("Ignoring unreadable schema snapshot {}: {}", target, e.getMessage());
            return Optional.empty();
        }
    }

    private void deleteSnapshot(String safeName, String dsId) {
        try {
            Files.deleteIfExists(snapshotPath(safeName, dsId));
        } catch (IOException ignored) {}
    }

    private void deleteAllSnapshots(String safeName) {
        Path dir = resolveWorkspaceDir(safeName).resolve(".sdg-schemas");
        if (!Files.isDirectory(dir)) return;
        try (Stream<Path> files = Files.list(dir)) {
            for (Path f : files.toList()) {
                Files.deleteIfExists(f);
            }
        } catch (IOException ignored) {}
    }

    private void migrateDefaultSnapshotToPrimary(String safeName) {
        SchemaModel cachedDefault = liveSchemaCache.remove(safeName);
        if (cachedDefault != null) {
            liveSchemaCache.put(liveCacheKey(safeName, "primary"), cachedDefault);
        }
        Path defFile = snapshotPath(safeName, null);
        Path primaryFile = snapshotPath(safeName, "primary");
        if (Files.isRegularFile(defFile) && !Files.exists(primaryFile)) {
            try {
                Files.createDirectories(primaryFile.getParent());
                Files.move(defFile, primaryFile, StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException ignored) {}
        }
    }

    public Path resolveWorkspaceDir(String safeName) {
        Path resolved = workspacesRoot.resolve(safeName).normalize();
        if (!resolved.startsWith(workspacesRoot)) {
            throw new IllegalArgumentException("Invalid workspace path");
        }
        return resolved;
    }

    private void clearLiveCacheForWorkspace(String safeName) {
        liveSchemaCache.remove(safeName);
        liveSchemaCache.keySet().removeIf(k -> k.startsWith(safeName + "::"));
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
        // Expose enriched tables (including logical/cross-source FKs) so the ER diagram shows all mappings!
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

    private static void copyDirectory(Path src, Path dst) throws IOException {
        Files.createDirectories(dst);
        try (Stream<Path> files = Files.list(src)) {
            for (Path f : files.toList()) {
                if (Files.isRegularFile(f)) {
                    Files.copy(f, dst.resolve(f.getFileName()), StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
    }
}
