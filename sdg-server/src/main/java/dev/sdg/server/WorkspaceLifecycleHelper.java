package dev.sdg.server;

import dev.sdg.core.config.DataSourceConfig;
import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.ProjectConfigLoader;
import dev.sdg.core.dialect.DialectId;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.server.security.AuthorizationService;
import dev.sdg.server.security.Permission;
import dev.sdg.server.security.ProjectRole;
import dev.sdg.server.security.SdgPrincipal;
import dev.sdg.server.security.SecurityRepository;
import dev.sdg.server.storage.AuditStore;
import dev.sdg.server.storage.WorkspaceStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Package-private collaborator handling workspace lifecycle (seeding examples, listing, creation,
 * renaming, cloning, deletion) and ZIP bundle import/export.
 */
final class WorkspaceLifecycleHelper {

    private static final Logger log = LoggerFactory.getLogger(WorkspaceLifecycleHelper.class);
    private static final Set<String> BUILTIN_SAMPLES = Set.of(
            "banking-db2-zos", "ecommerce-postgres", "orders-sqlserver",
            "enterprise-multi-db", "live-pg-mysql-multi-db", "enterprise-invariants"
    );

    private final WorkspaceStore store;
    private final AuditStore auditStore;
    private final SecurityRepository securityRepo;
    private final AuthorizationService authz;
    private final ProjectConfigLoader configLoader;
    private final Path examplesRoot;
    private final WorkspaceSchemaConfigHelper schemaConfig;

    WorkspaceLifecycleHelper(
            WorkspaceStore store,
            AuditStore auditStore,
            SecurityRepository securityRepo,
            AuthorizationService authz,
            ProjectConfigLoader configLoader,
            Path examplesRoot,
            WorkspaceSchemaConfigHelper schemaConfig
    ) {
        this.store = store;
        this.auditStore = auditStore;
        this.securityRepo = securityRepo;
        this.authz = authz;
        this.configLoader = configLoader;
        this.examplesRoot = examplesRoot;
        this.schemaConfig = schemaConfig;
    }

    void seedExamplesIfEmpty() {
        store.seedExamplesIfEmpty(examplesRoot, configLoader);
        try {
            securityRepo.ensureDefaultTeams();
            for (String ws : store.listWorkspaceNames()) {
                if (BUILTIN_SAMPLES.contains(ws)) {
                    securityRepo.ensureDefaultGroupMemberships(ws);
                }
            }
        } catch (Exception e) {
            log.warn("Could not seed default teams/group memberships: {}", e.getMessage());
        }
    }

    List<ApiDtos.WorkspaceSummary> listWorkspaces() throws IOException {
        SdgPrincipal caller = authz.currentPrincipal();
        List<ApiDtos.WorkspaceSummary> summaries = new ArrayList<>();
        for (String name : store.listWorkspaceNames()) {
            Optional<ProjectRole> role = authz.effectiveRole(caller, name);
            if (role.isEmpty()) continue;
            try {
                ProjectConfig cfg = configLoader.parseYaml(store.readConfigYaml(name));
                summaries.add(buildSummary(name, cfg, BUILTIN_SAMPLES.contains(name), role.get()));
            } catch (Exception e) {
                log.debug("Skipping non-workspace entry {}: {}", name, e.getMessage());
            }
        }
        return summaries;
    }

    ApiDtos.WorkspaceSummary createWorkspace(ApiDtos.CreateWorkspaceRequest req) throws IOException {
        authz.requireCreateProject();
        SdgPrincipal caller = authz.currentPrincipal();
        String safeName = WorkspaceService.sanitizeWorkspaceName(req.name());
        ProjectConfig cfg = new ProjectConfig();
        cfg.setName(safeName);
        cfg.setDialectId(req.dialect() != null ? req.dialect() : DialectId.DB2_ZOS);
        if (req.seed() != null) cfg.setSeed(req.seed());
        if (req.defaultRows() != null) cfg.setDefaultRows(req.defaultRows());

        store.createWorkspace(safeName, configLoader.toYaml(cfg));
        grantCreatorProjectAdmin(safeName, caller);
        auditStore.record(caller.userId(), caller.email(), "PROJECT_CREATE", safeName, null,
                Map.of("dialect", cfg.getDialectId().id()));
        return new ApiDtos.WorkspaceSummary(
                safeName, cfg.getDialectId(), cfg.getSeed(), 0, 0, 1,
                List.of(), WorkspaceSchemaConfigHelper.effectiveDataSources(cfg), false, 1,
                ProjectRole.PROJECT_ADMIN.name(),
                permissionNames(ProjectRole.PROJECT_ADMIN)
        );
    }

    void deleteWorkspace(String name) throws IOException {
        String safe = WorkspaceService.sanitizeWorkspaceName(name);
        authz.requirePermission(safe, Permission.PROJECT_DELETE);
        SdgPrincipal caller = authz.currentPrincipal();
        schemaConfig.clearLiveCacheForWorkspace(safe);
        store.deleteWorkspace(safe);
        auditStore.record(caller.userId(), caller.email(), "PROJECT_DELETE", safe, null, Map.of());
    }

    ApiDtos.WorkspaceSummary renameWorkspace(String oldName, String newName) throws IOException {
        String safeOld = WorkspaceService.sanitizeWorkspaceName(oldName);
        String safeNew = WorkspaceService.sanitizeWorkspaceName(newName);
        authz.requirePermission(safeOld, Permission.PROJECT_DELETE);
        if (safeOld.equals(safeNew)) {
            throw new IllegalArgumentException("New project name must be different from current name");
        }
        if (store.exists(safeNew)) {
            throw new IllegalArgumentException("A project named '" + safeNew + "' already exists");
        }
        SdgPrincipal caller = authz.currentPrincipal();
        ProjectConfig cfg = configLoader.parseYaml(store.readConfigYaml(safeOld));
        cfg.setName(safeNew);
        schemaConfig.clearLiveCacheForWorkspace(safeOld);
        store.renameWorkspace(safeOld, safeNew, configLoader.toYaml(cfg), caller.actorLabel());
        auditStore.record(caller.userId(), caller.email(), "PROJECT_RENAME", safeNew, null,
                Map.of("oldName", safeOld, "newName", safeNew));
        return buildSummary(safeNew, cfg, BUILTIN_SAMPLES.contains(safeNew), ProjectRole.PROJECT_ADMIN);
    }

    ApiDtos.WorkspaceSummary cloneWorkspace(String sourceName, String targetName) throws IOException {
        String safeSrc = WorkspaceService.sanitizeWorkspaceName(sourceName);
        String safeDst = WorkspaceService.sanitizeWorkspaceName(targetName);
        authz.requirePermission(safeSrc, Permission.PROJECT_READ);
        authz.requireCreateProject();
        if (store.exists(safeDst)) {
            throw new IllegalArgumentException("A project named '" + safeDst + "' already exists");
        }
        SdgPrincipal caller = authz.currentPrincipal();
        ProjectConfig cfg = configLoader.parseYaml(store.readConfigYaml(safeSrc));
        cfg.setName(safeDst);
        store.cloneWorkspace(safeSrc, safeDst, configLoader.toYaml(cfg), caller.actorLabel());
        grantCreatorProjectAdmin(safeDst, caller);
        auditStore.record(caller.userId(), caller.email(), "PROJECT_CLONE", safeDst, null,
                Map.of("clonedFrom", safeSrc));
        return buildSummary(safeDst, cfg, false, ProjectRole.PROJECT_ADMIN);
    }

    void exportWorkspaceZip(String name, OutputStream out) throws IOException {
        String safe = WorkspaceService.sanitizeWorkspaceName(name);
        authz.requirePermission(safe, Permission.PROJECT_READ);
        store.exportWorkspaceZip(safe, out);
    }

    ApiDtos.WorkspaceSummary importWorkspaceZip(String desiredName, InputStream zipStream) throws IOException {
        authz.requireCreateProject();
        SdgPrincipal caller = authz.currentPrincipal();
        String baseName = WorkspaceService.sanitizeWorkspaceName(
                desiredName != null && !desiredName.isBlank()
                        ? desiredName
                        : "imported-" + System.currentTimeMillis()
        );
        String finalName = baseName;
        int suffix = 2;
        while (store.exists(finalName)) {
            finalName = baseName + "-" + suffix++;
        }

        boolean foundYaml = store.importWorkspaceZip(finalName, zipStream);
        grantCreatorProjectAdmin(finalName, caller);
        if (!foundYaml) {
            ProjectConfig fallback = new ProjectConfig();
            fallback.setName(finalName);
            schemaConfig.saveConfig(finalName, fallback);
        } else {
            ProjectConfig cfg = schemaConfig.getConfig(finalName);
            cfg.setName(finalName);
            schemaConfig.saveConfig(finalName, cfg);
        }

        ProjectConfig cfg = schemaConfig.getConfig(finalName);
        ApiDtos.WorkspaceSummary summary = buildSummary(finalName, cfg, false, ProjectRole.PROJECT_ADMIN);
        auditStore.record(caller.userId(), caller.email(), "PROJECT_IMPORT", finalName, null,
                Map.of("tables", summary.tableCount()));
        return summary;
    }

    private ApiDtos.WorkspaceSummary buildSummary(
            String name, ProjectConfig cfg, boolean builtinSample, ProjectRole role
    ) {
        int tableCount = schemaConfig.safeResolveSchema(name, cfg).map(SchemaModel::tableCount).orElse(0);
        List<DataSourceConfig> dsList = WorkspaceSchemaConfigHelper.effectiveDataSources(cfg);
        int ddlCount = cfg.getDataSources().isEmpty()
                ? cfg.getDdlFiles().size()
                : cfg.getDataSources().stream().mapToInt(d -> d.getDdlFiles().size()).sum();
        return new ApiDtos.WorkspaceSummary(
                name, cfg.getDialectId(), cfg.getSeed(),
                ddlCount, tableCount, dsList.size(),
                List.copyOf(cfg.getDdlFiles()), dsList,
                builtinSample,
                store.getVersion(name),
                role.name(),
                permissionNames(role)
        );
    }

    private void grantCreatorProjectAdmin(String workspaceName, SdgPrincipal caller) {
        if (!caller.appAdmin() && caller.email() != null && !caller.email().isBlank()) {
            securityRepo.upsertMembership(
                    workspaceName, SecurityRepository.PrincipalType.USER, caller.email(),
                    ProjectRole.PROJECT_ADMIN, caller.actorLabel()
            );
        }
    }

    private static List<String> permissionNames(ProjectRole role) {
        return role.permissions().stream().map(Enum::name).sorted().toList();
    }
}
