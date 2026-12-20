package dev.sdg.server;

import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.ProjectConfigLoader;
import dev.sdg.core.config.SmartRuleSuggester;
import dev.sdg.core.config.ValidationIssue;
import dev.sdg.core.generator.DataMasker;
import dev.sdg.core.generator.SyntheticDataGenerator;
import dev.sdg.core.parser.DdlSchemaParser;
import dev.sdg.core.planner.DependencyPlanner;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.server.security.AuthorizationService;
import dev.sdg.server.security.Permission;
import dev.sdg.server.security.SdgPrincipal;
import dev.sdg.server.security.SecurityRepository;
import dev.sdg.server.storage.AuditStore;
import dev.sdg.server.storage.ProjectRevision;
import dev.sdg.server.storage.WorkspaceStore;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Domain service facade for managing SDG Studio project workspaces, schemas, previews, smart rule
 * suggestions, and workspace bundles. Persistence is delegated to {@link WorkspaceStore}, live JDBC
 * probes to {@link LiveDatabaseService}, JDBC driver management to {@link DriverManagementService},
 * and specialized workspace operations to package-private collaborators.
 */
@Service
public class WorkspaceService {

    private final WorkspaceStore store;
    private final AuditStore auditStore;
    private final AuthorizationService authz;
    private final LiveDatabaseService liveDatabaseService;
    private final DriverManagementService driverManagementService;

    private final WorkspaceSchemaConfigHelper schemaConfigHelper;
    private final WorkspaceFileAssetHelper fileAssetHelper;
    private final WorkspacePreviewHelper previewHelper;
    private final WorkspaceLifecycleHelper lifecycleHelper;

    public record WorkspaceContext(
            String safeName,
            ProjectConfig savedConfig,
            ProjectConfig effectiveConfig,
            SchemaModel schema
    ) {}

    public record ApplyFixResult(ProjectConfig config, List<ValidationIssue> issues) {}

    public WorkspaceService(
            SdgProperties props,
            WorkspaceStore store,
            AuditStore auditStore,
            SecurityRepository securityRepo,
            AuthorizationService authz,
            LiveDatabaseService liveDatabaseService,
            DriverManagementService driverManagementService,
            ApplicationEventPublisher eventPublisher
    ) {
        this.store = store;
        this.auditStore = auditStore;
        this.authz = authz;
        this.liveDatabaseService = liveDatabaseService;
        this.driverManagementService = driverManagementService;

        ProjectConfigLoader configLoader = new ProjectConfigLoader();
        DdlSchemaParser ddlParser = new DdlSchemaParser();
        DependencyPlanner planner = new DependencyPlanner();
        SyntheticDataGenerator generator = new SyntheticDataGenerator();
        Path examplesRoot = Path.of(props.examplesDir()).toAbsolutePath().normalize();

        this.schemaConfigHelper = new WorkspaceSchemaConfigHelper(
                store, auditStore, authz, configLoader, ddlParser, planner);
        this.fileAssetHelper = new WorkspaceFileAssetHelper(
                store, authz, liveDatabaseService, eventPublisher, configLoader, schemaConfigHelper);
        this.previewHelper = new WorkspacePreviewHelper(
                configLoader, planner, generator, schemaConfigHelper);
        this.lifecycleHelper = new WorkspaceLifecycleHelper(
                store, auditStore, securityRepo, authz, configLoader, examplesRoot, schemaConfigHelper);
    }

    public long getSchemaEpoch(String name) {
        return schemaConfigHelper.getSchemaEpoch(name);
    }

    public String storageMode() {
        return store.storageMode();
    }

    public String storageEngineLabel() {
        return store.storageEngineLabel();
    }

    public int getVersion(String name) {
        String safe = sanitizeWorkspaceName(name);
        authz.requirePermission(safe, Permission.PROJECT_READ);
        return store.getVersion(safe);
    }

    public List<ProjectRevision> listRevisions(String name) {
        String safe = sanitizeWorkspaceName(name);
        authz.requirePermission(safe, Permission.PROJECT_READ);
        return store.listRevisions(safe);
    }

    public Optional<ProjectRevision> getRevision(String name, int revNo) {
        String safe = sanitizeWorkspaceName(name);
        authz.requirePermission(safe, Permission.PROJECT_READ);
        return store.getRevision(safe, revNo);
    }

    public ProjectConfig restoreRevision(String name, int revNo) throws IOException {
        String safe = sanitizeWorkspaceName(name);
        authz.requirePermission(safe, Permission.REVISION_RESTORE);
        SdgPrincipal caller = authz.currentPrincipal();
        int newVersion = store.restoreRevision(safe, revNo, caller.actorLabel());
        schemaConfigHelper.clearLiveCacheForWorkspace(safe);
        auditStore.record(caller.userId(), caller.email(), "PROJECT_RESTORE", safe, null,
                Map.of("restoredFromRev", revNo, "newVersion", newVersion));
        return getConfig(safe);
    }

    public List<AuditStore.AuditEvent> listAuditEvents(String name, int limit) {
        if (name != null && !name.isBlank()) {
            String safe = sanitizeWorkspaceName(name);
            authz.requirePermission(safe, Permission.AUDIT_READ);
            return auditStore.listRecent(safe, limit);
        }
        authz.requireAppAdmin();
        return auditStore.listRecent(null, limit);
    }

    public void seedExamplesIfEmpty() {
        lifecycleHelper.seedExamplesIfEmpty();
    }

    public List<ApiDtos.WorkspaceSummary> listWorkspaces() throws IOException {
        return lifecycleHelper.listWorkspaces();
    }

    public ApiDtos.WorkspaceSummary createWorkspace(ApiDtos.CreateWorkspaceRequest req) throws IOException {
        return lifecycleHelper.createWorkspace(req);
    }

    public void deleteWorkspace(String name) throws IOException {
        lifecycleHelper.deleteWorkspace(name);
    }

    public ApiDtos.WorkspaceSummary renameWorkspace(String oldName, String newName) throws IOException {
        return lifecycleHelper.renameWorkspace(oldName, newName);
    }

    public ApiDtos.WorkspaceSummary cloneWorkspace(String sourceName, String targetName) throws IOException {
        return lifecycleHelper.cloneWorkspace(sourceName, targetName);
    }

    public ApiDtos.SchemaResponse addDataSource(String name, ApiDtos.AddDataSourceRequest req) throws IOException {
        return schemaConfigHelper.addDataSource(name, req);
    }

    public ApiDtos.SchemaResponse removeDataSource(String name, String dsId) throws IOException {
        return schemaConfigHelper.removeDataSource(name, dsId);
    }

    public ApiDtos.SchemaResponse addMapping(String name, ProjectConfig.LogicalForeignKeyConfig mapping) throws IOException {
        return schemaConfigHelper.addMapping(name, mapping);
    }

    public ApiDtos.SchemaResponse removeMapping(String name, String mappingName) throws IOException {
        return schemaConfigHelper.removeMapping(name, mappingName);
    }

    public ProjectConfig getConfig(String name) throws IOException {
        return schemaConfigHelper.getConfig(name);
    }

    public String getConfigYaml(String name) throws IOException {
        return schemaConfigHelper.getConfigYaml(name);
    }

    public ProjectConfig saveConfig(String name, ProjectConfig config) throws IOException {
        return schemaConfigHelper.saveConfig(name, config);
    }

    public ProjectConfig saveConfig(
            String name,
            ProjectConfig config,
            Integer expectedVersion,
            String changeSummary
    ) throws IOException {
        return schemaConfigHelper.saveConfig(name, config, expectedVersion, changeSummary);
    }

    public ProjectConfig saveConfigYaml(String name, String yamlContent) throws IOException {
        return schemaConfigHelper.saveConfigYaml(name, yamlContent);
    }

    public ProjectConfig saveConfigYaml(
            String name,
            String yamlContent,
            Integer expectedVersion,
            String changeSummary
    ) throws IOException {
        return schemaConfigHelper.saveConfigYaml(name, yamlContent, expectedVersion, changeSummary);
    }

    public ApiDtos.SchemaResponse uploadDdl(String name, String filename, String sqlContent, String dataSourceId) throws IOException {
        return fileAssetHelper.uploadDdl(name, filename, sqlContent, dataSourceId);
    }

    public String getDdlContent(String name, String filename) throws IOException {
        return fileAssetHelper.getDdlContent(name, filename);
    }

    public String uploadSeedFile(String name, String filename, String csvContent) throws IOException {
        return fileAssetHelper.uploadSeedFile(name, filename, csvContent);
    }

    public ApiDtos.SchemaResponse getSchemaAndPlan(String name) throws IOException {
        return schemaConfigHelper.getSchemaAndPlan(name);
    }

    public ApiDtos.SchemaResponse reloadFromDdls(String name) throws IOException {
        return schemaConfigHelper.reloadFromDdls(name);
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
        return fileAssetHelper.introspectLiveDb(name, req);
    }

    public ProjectConfig profileLiveDb(String name, ApiDtos.DbConnectionRequest req) throws Exception {
        return fileAssetHelper.profileLiveDb(name, req);
    }

    public ApiDtos.PreviewResponse previewTable(String name, ApiDtos.PreviewRequest req) throws IOException {
        return previewHelper.previewTable(name, req);
    }

    public ApiDtos.GraphPreviewResponse previewConnectedGraph(String name, ApiDtos.GraphPreviewRequest req) throws IOException {
        return previewHelper.previewConnectedGraph(name, req);
    }

    public List<DataMasker.DetectedPiiColumn> detectPiiColumns(String name) throws IOException {
        return previewHelper.detectPiiColumns(name);
    }

    public List<String> readCsvHeaders(String name, String filename) throws IOException {
        return fileAssetHelper.readCsvHeaders(name, filename);
    }

    public SmartRuleSuggester.SuggestionResult suggestSmartRules(String name, boolean apply) throws IOException {
        return previewHelper.suggestSmartRules(name, apply);
    }

    public ApiDtos.DriversResponse listDrivers() throws IOException {
        return driverManagementService.listDrivers();
    }

    public ApiDtos.DriversResponse uploadDriverJar(String filename, byte[] jarBytes) throws IOException {
        authz.requireAppAdmin();
        return driverManagementService.uploadDriverJar(filename, jarBytes);
    }

    public void exportWorkspaceZip(String name, OutputStream out) throws IOException {
        lifecycleHelper.exportWorkspaceZip(name, out);
    }

    public ApiDtos.WorkspaceSummary importWorkspaceZip(String desiredName, InputStream zipStream) throws IOException {
        return lifecycleHelper.importWorkspaceZip(desiredName, zipStream);
    }

    public SchemaModel resolveSchema(String name, ProjectConfig cfg) throws IOException {
        return schemaConfigHelper.resolveSchema(name, cfg);
    }

    public Path resolveWorkspaceDir(String safeName) {
        return store.resolveLocalWorkspaceDir(safeName);
    }

    public WorkspaceContext loadWorkspaceContext(
            String name, ProjectConfig draftOverride, Permission permission
    ) throws IOException {
        return schemaConfigHelper.loadWorkspaceContext(name, draftOverride, permission);
    }

    public List<ValidationIssue> validateDetailed(SchemaModel schema, ProjectConfig cfg) {
        return schemaConfigHelper.validateDetailed(schema, cfg);
    }

    public List<ValidationIssue> validateConfig(String name, ProjectConfig draftOverride) throws IOException {
        return schemaConfigHelper.validateConfig(name, draftOverride);
    }

    public ApplyFixResult applyValidationFix(
            String name, ProjectConfig draftOverride, ValidationIssue.QuickFix quickFix
    ) throws IOException {
        return schemaConfigHelper.applyValidationFix(name, draftOverride, quickFix);
    }

    public static String sanitizeWorkspaceName(String raw) {
        if (raw == null || raw.isBlank()) throw new IllegalArgumentException("Workspace name is required");
        String cleaned = raw.trim().replaceAll("[^A-Za-z0-9._-]", "-");
        if (cleaned.isEmpty() || cleaned.equals(".") || cleaned.equals("..")) {
            throw new IllegalArgumentException("Invalid workspace name: " + raw);
        }
        return cleaned;
    }
}
