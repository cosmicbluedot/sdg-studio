package dev.sdg.server;

import dev.sdg.core.config.DataSourceConfig;
import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.ProjectConfigLoader;
import dev.sdg.core.config.RuleConflictFixer;
import dev.sdg.core.config.TableConfig;
import dev.sdg.core.config.ValidationIssue;
import dev.sdg.core.dialect.DialectId;
import dev.sdg.core.parser.DdlSchemaParser;
import dev.sdg.core.parser.SchemaInputDetector;
import dev.sdg.core.planner.DependencyPlanner;
import dev.sdg.core.planner.GenerationPlan;
import dev.sdg.core.schema.SchemaDiff;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.schema.TableId;
import dev.sdg.server.security.AuthorizationService;
import dev.sdg.server.security.Permission;
import dev.sdg.server.security.SdgPrincipal;
import dev.sdg.server.storage.AuditStore;
import dev.sdg.server.storage.WorkspaceStore;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Package-private collaborator owning workspace configuration persistence, schema resolution &amp;
 * live schema caching, data-source/mapping mutations, generation plan building, and config validation.
 */
final class WorkspaceSchemaConfigHelper {

    private final WorkspaceStore store;
    private final AuditStore auditStore;
    private final AuthorizationService authz;
    private final ProjectConfigLoader configLoader;
    private final DdlSchemaParser ddlParser;
    private final DependencyPlanner planner;

    // Scoped by "workspace" or "workspace::dataSourceId"
    private final Map<String, SchemaModel> liveSchemaCache = new ConcurrentHashMap<>();
    private final Map<String, AtomicLong> schemaEpochs = new ConcurrentHashMap<>();

    WorkspaceSchemaConfigHelper(
            WorkspaceStore store,
            AuditStore auditStore,
            AuthorizationService authz,
            ProjectConfigLoader configLoader,
            DdlSchemaParser ddlParser,
            DependencyPlanner planner
    ) {
        this.store = store;
        this.auditStore = auditStore;
        this.authz = authz;
        this.configLoader = configLoader;
        this.ddlParser = ddlParser;
        this.planner = planner;
    }

    long getSchemaEpoch(String name) {
        if (name == null) return 0L;
        AtomicLong counter = schemaEpochs.get(WorkspaceService.sanitizeWorkspaceName(name));
        return counter != null ? counter.get() : 0L;
    }

    void bumpSchemaEpoch(String safeName) {
        schemaEpochs.computeIfAbsent(safeName, _ -> new AtomicLong()).incrementAndGet();
    }

    void putLiveSchema(String safeName, String dsId, SchemaModel schema) {
        String key = (dsId != null && !dsId.isBlank()) ? liveCacheKey(safeName, dsId) : safeName;
        liveSchemaCache.put(key, schema);
    }

    void evictLiveSchema(String safeName, String dsId) {
        String key = (dsId != null && !dsId.isBlank()) ? liveCacheKey(safeName, dsId) : safeName;
        liveSchemaCache.remove(key);
    }

    void clearLiveCacheForWorkspace(String safeName) {
        liveSchemaCache.remove(safeName);
        liveSchemaCache.keySet().removeIf(k -> k.startsWith(safeName + "::"));
        bumpSchemaEpoch(safeName);
    }

    void migrateDefaultSnapshotToPrimary(String safeName) {
        SchemaModel cachedDefault = liveSchemaCache.remove(safeName);
        if (cachedDefault != null) {
            liveSchemaCache.put(liveCacheKey(safeName, "primary"), cachedDefault);
        }
        store.migrateDefaultSnapshotToPrimary(safeName);
    }

    ProjectConfig getConfig(String name) throws IOException {
        String safe = WorkspaceService.sanitizeWorkspaceName(name);
        authz.requirePermission(safe, Permission.PROJECT_READ);
        String yaml = store.readConfigYaml(safe);
        return configLoader.parseYaml(yaml);
    }

    String getConfigYaml(String name) throws IOException {
        String safe = WorkspaceService.sanitizeWorkspaceName(name);
        authz.requirePermission(safe, Permission.PROJECT_READ);
        return store.readConfigYaml(safe);
    }

    ProjectConfig saveConfig(String name, ProjectConfig config) throws IOException {
        return saveConfig(name, config, null, "Updated project configuration");
    }

    ProjectConfig saveConfig(
            String name,
            ProjectConfig config,
            Integer expectedVersion,
            String changeSummary
    ) throws IOException {
        String safe = WorkspaceService.sanitizeWorkspaceName(name);
        authz.requirePermission(safe, Permission.PROJECT_EDIT);
        SdgPrincipal caller = authz.currentPrincipal();
        config.setName(safe);
        int newVersion = store.writeConfigYaml(
                safe, configLoader.toYaml(config), expectedVersion, changeSummary, caller.actorLabel());
        auditStore.record(caller.userId(), caller.email(), "PROJECT_SAVE", safe, null, Map.of(
                "version", newVersion,
                "summary", changeSummary != null ? changeSummary : "Updated project configuration"
        ));
        return config;
    }

    ProjectConfig saveConfigYaml(String name, String yamlContent) throws IOException {
        return saveConfigYaml(name, yamlContent, null, "Edited sdg-project.yaml");
    }

    ProjectConfig saveConfigYaml(
            String name,
            String yamlContent,
            Integer expectedVersion,
            String changeSummary
    ) throws IOException {
        ProjectConfig parsed = configLoader.parseYaml(yamlContent);
        return saveConfig(name, parsed, expectedVersion,
                changeSummary != null && !changeSummary.isBlank() ? changeSummary : "Edited sdg-project.yaml");
    }

    ApiDtos.SchemaResponse addDataSource(String name, ApiDtos.AddDataSourceRequest req) throws IOException {
        String safeName = WorkspaceService.sanitizeWorkspaceName(name);
        ProjectConfig cfg = getConfig(safeName);

        String dsId = WorkspaceService.sanitizeWorkspaceName(
                req.id() != null && !req.id().isBlank() ? req.id() : req.name());
        List<DataSourceConfig> sources = new ArrayList<>(cfg.getDataSources());

        if (sources.isEmpty()) {
            DataSourceConfig primary = new DataSourceConfig(
                    "primary", "Primary (" + cfg.getDialectId().id() + ")", cfg.getDialectId());
            primary.setDdlFiles(new ArrayList<>(cfg.getDdlFiles()));
            sources.add(primary);
            Map<String, TableConfig> migrated = new LinkedHashMap<>();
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
                req.dialect() != null ? req.dialect() : DialectId.SQL_SERVER
        );
        sources.add(added);
        cfg.setDataSources(sources);
        saveConfig(safeName, cfg);

        return getSchemaAndPlan(safeName);
    }

    ApiDtos.SchemaResponse removeDataSource(String name, String dsId) throws IOException {
        String safeName = WorkspaceService.sanitizeWorkspaceName(name);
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
        evictLiveSchema(safeName, dsId);
        return getSchemaAndPlan(safeName);
    }

    ApiDtos.SchemaResponse addMapping(String name, ProjectConfig.LogicalForeignKeyConfig mapping) throws IOException {
        String safeName = WorkspaceService.sanitizeWorkspaceName(name);
        ProjectConfig cfg = getConfig(safeName);
        if (mapping.getSourceTable() == null || mapping.getTargetTable() == null
                || mapping.getSourceColumns().isEmpty()
                || mapping.getSourceColumns().size() != mapping.getTargetColumns().size()) {
            throw new IllegalArgumentException(
                    "Mapping requires sourceTable, targetTable, and equal-length column lists");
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

    ApiDtos.SchemaResponse removeMapping(String name, String mappingName) throws IOException {
        String safeName = WorkspaceService.sanitizeWorkspaceName(name);
        ProjectConfig cfg = getConfig(safeName);
        List<ProjectConfig.LogicalForeignKeyConfig> updated = new ArrayList<>(cfg.getLogicalForeignKeys());
        updated.removeIf(m -> mappingName.equalsIgnoreCase(m.getName()));
        cfg.setLogicalForeignKeys(updated);
        saveConfig(safeName, cfg);
        return getSchemaAndPlan(safeName);
    }

    ApiDtos.SchemaResponse getSchemaAndPlan(String name) throws IOException {
        String safeName = WorkspaceService.sanitizeWorkspaceName(name);
        authz.requirePermission(safeName, Permission.PROJECT_READ);
        ProjectConfig cfg = getConfig(safeName);
        SchemaModel schema = safeResolveSchema(safeName, cfg)
                .orElse(new SchemaModel(cfg.getDialectId(), List.of()));
        return buildSchemaResponse(safeName, schema, cfg, null);
    }

    ApiDtos.SchemaResponse reloadFromDdls(String name) throws IOException {
        String safeName = WorkspaceService.sanitizeWorkspaceName(name);
        authz.requirePermission(safeName, Permission.SCHEMA_EDIT);
        clearLiveCacheForWorkspace(safeName);
        store.deleteAllSchemaSnapshots(safeName);
        return getSchemaAndPlan(safeName);
    }

    SchemaModel resolveSchema(String name, ProjectConfig cfg) throws IOException {
        String safeName = WorkspaceService.sanitizeWorkspaceName(name);
        Path dir = store.resolveLocalWorkspaceDir(safeName);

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
                        ? new SchemaModel(ds.getDialectId(), List.of())
                        : parseSchemaPaths(ddlPaths, ds.getDialectId());
                byDs.put(ds.getId(), parsed);
            }
            return SchemaModel.merge(cfg.getDialectId(), byDs);
        }

        SchemaModel cached = liveSchemaCache.get(safeName);
        if (cached == null) {
            cached = store.readSchemaSnapshot(safeName, null).orElse(null);
            if (cached != null) liveSchemaCache.put(safeName, cached);
        }
        if (cached != null) return cached;

        List<Path> ddlPaths = resolveExistingPaths(dir, cfg.getDdlFiles());
        if (ddlPaths.isEmpty()) {
            return new SchemaModel(cfg.getDialectId(), List.of());
        }
        return parseSchemaPaths(ddlPaths, cfg.getDialectId());
    }

    Optional<SchemaModel> safeResolveSchema(String name, ProjectConfig cfg) {
        try {
            SchemaModel s = resolveSchema(name, cfg);
            return s.tableCount() > 0 ? Optional.of(s) : Optional.empty();
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    WorkspaceService.WorkspaceContext loadWorkspaceContext(
            String name, ProjectConfig draftOverride, Permission permission
    ) throws IOException {
        String safe = WorkspaceService.sanitizeWorkspaceName(name);
        authz.requirePermission(safe, permission);
        ProjectConfig saved = configLoader.parseYaml(store.readConfigYaml(safe));
        ProjectConfig effective = draftOverride != null ? draftOverride : saved;
        ProjectConfig schemaCfg = (draftOverride != null
                && draftOverride.getDdlFiles().isEmpty()
                && draftOverride.getDataSources().isEmpty()) ? saved : effective;
        SchemaModel schema = resolveSchema(safe, schemaCfg);
        return new WorkspaceService.WorkspaceContext(safe, saved, effective, schema);
    }

    List<ValidationIssue> validateDetailed(SchemaModel schema, ProjectConfig cfg) {
        return configLoader.validateDetailed(schema, cfg);
    }

    List<ValidationIssue> validateConfig(String name, ProjectConfig draftOverride) throws IOException {
        WorkspaceService.WorkspaceContext ctx = loadWorkspaceContext(name, draftOverride, Permission.PROJECT_READ);
        return configLoader.validateDetailed(ctx.schema(), ctx.effectiveConfig());
    }

    WorkspaceService.ApplyFixResult applyValidationFix(
            String name, ProjectConfig draftOverride, ValidationIssue.QuickFix quickFix
    ) throws IOException {
        WorkspaceService.WorkspaceContext ctx = loadWorkspaceContext(name, draftOverride, Permission.PROJECT_EDIT);
        ProjectConfig updated = RuleConflictFixer.applyFix(ctx.schema(), ctx.effectiveConfig(), quickFix);
        List<ValidationIssue> issues = configLoader.validateDetailed(ctx.schema(), updated);
        return new WorkspaceService.ApplyFixResult(updated, issues);
    }

    ApiDtos.SchemaResponse buildSchemaResponse(
            String workspace, SchemaModel schema, ProjectConfig cfg, SchemaDiff diff
    ) {
        List<ValidationIssue> detailed = configLoader.validateDetailed(schema, cfg);
        List<String> issues = detailed.stream()
                .filter(i -> i.severity() == ValidationIssue.Severity.ERROR)
                .map(ValidationIssue::message)
                .toList();
        SchemaModel enrichedSchema = schema.tableCount() > 0
                ? DependencyPlanner.enrichWithLogicalForeignKeys(schema, cfg)
                : schema;
        GenerationPlan plan = schema.tableCount() > 0
                ? planner.plan(schema, cfg)
                : new GenerationPlan(List.of(), List.of(), List.of());
        List<TableDef> catalogTables = buildCatalogTables(enrichedSchema, plan);
        return new ApiDtos.SchemaResponse(
                workspace,
                schema.dialectId(),
                effectiveDataSources(cfg),
                catalogTables,
                plan,
                issues,
                detailed,
                diff
        );
    }

    /**
     * Returns the full logical-FK-enriched schema catalog (planned/scoped tables first in
     * topological insert order, followed by any out-of-scope catalog tables in deterministic
     * order) so project-scoped workspaces can still browse and pin tables in "All Tables".
     */
    static List<TableDef> buildCatalogTables(SchemaModel enrichedSchema, GenerationPlan plan) {
        if (enrichedSchema.tableCount() == 0) {
            return List.of();
        }
        List<TableDef> ordered = new ArrayList<>(enrichedSchema.tableCount());
        Set<TableId> seen = new LinkedHashSet<>(enrichedSchema.tableCount() * 2);
        for (var tp : plan.insertOrder()) {
            TableDef enriched = enrichedSchema.findTable(tp.table().id()).orElse(tp.table());
            if (seen.add(enriched.id())) {
                ordered.add(enriched);
            }
        }
        List<TableDef> remaining = new ArrayList<>();
        for (TableDef table : enrichedSchema.allTables()) {
            if (!seen.contains(table.id())) {
                remaining.add(table);
            }
        }
        remaining.sort(Comparator.comparing(TableDef::id));
        ordered.addAll(remaining);
        return List.copyOf(ordered);
    }

    Path resolveWorkspaceDir(String safeName) {
        return store.resolveLocalWorkspaceDir(safeName);
    }

    static List<DataSourceConfig> effectiveDataSources(ProjectConfig cfg) {
        if (cfg.getDataSources() != null && !cfg.getDataSources().isEmpty()) {
            return List.copyOf(cfg.getDataSources());
        }
        DataSourceConfig single = new DataSourceConfig("default", cfg.getDialectId().id(), cfg.getDialectId());
        single.setDdlFiles(List.copyOf(cfg.getDdlFiles()));
        return List.of(single);
    }

    private static SchemaModel parseSchemaPaths(List<Path> paths, DialectId dialectId) throws IOException {
        Path liquibaseRoot = null;
        int bestDepth = Integer.MAX_VALUE;
        Path dbtManifest = null;
        for (Path p : paths) {
            SchemaInputDetector.InputFormat fmt = SchemaInputDetector.detect(p);
            if (fmt == SchemaInputDetector.InputFormat.LIQUIBASE_CHANGELOG) {
                int depth = p.normalize().getNameCount();
                if (liquibaseRoot == null || depth < bestDepth) {
                    liquibaseRoot = p;
                    bestDepth = depth;
                }
            } else if (fmt == SchemaInputDetector.InputFormat.DBT_MANIFEST && dbtManifest == null) {
                dbtManifest = p;
            }
        }
        if (liquibaseRoot != null) {
            return SchemaInputDetector.parse(liquibaseRoot, dialectId);
        }
        if (dbtManifest != null) {
            return SchemaInputDetector.parse(dbtManifest, dialectId);
        }
        return SchemaInputDetector.parse(paths, dialectId);
    }

    private static List<Path> resolveExistingPaths(Path dir, List<String> relativeFiles) {
        Path base = dir.toAbsolutePath().normalize();
        List<Path> paths = new ArrayList<>();
        for (String rel : relativeFiles) {
            if (rel == null || rel.isBlank()) continue;
            Path p = base.resolve(rel).normalize();
            if (p.startsWith(base) && Files.exists(p)) paths.add(p);
        }
        return paths;
    }

    private static String liveCacheKey(String ws, String dsId) {
        return ws + "::" + dsId;
    }
}
