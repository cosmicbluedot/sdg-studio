package dev.sdg.server;

import dev.sdg.core.config.DataSourceConfig;
import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.ProjectConfigLoader;
import dev.sdg.core.dialect.DialectId;
import dev.sdg.core.dialect.DialectRegistry;
import dev.sdg.core.generator.SeedFileLoader;
import dev.sdg.core.parser.DatabaseProfiler;
import dev.sdg.core.parser.JdbcSchemaIntrospector;
import dev.sdg.core.schema.SchemaDiff;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.security.JdbcSecurityValidator;
import dev.sdg.server.security.AuthorizationService;
import dev.sdg.server.security.Permission;
import dev.sdg.server.storage.WorkspaceStore;
import dev.sdg.server.webhooks.SdgDomainEvent;
import dev.sdg.server.webhooks.WebhookModels;
import org.springframework.context.ApplicationEventPublisher;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;

/**
 * Package-private collaborator managing workspace DDL/seed file assets, live JDBC schema
 * introspection and profiling, and schema drift webhook publication.
 */
final class WorkspaceFileAssetHelper {

    private final WorkspaceStore store;
    private final AuthorizationService authz;
    private final LiveDatabaseService liveDatabaseService;
    private final ApplicationEventPublisher eventPublisher;
    private final ProjectConfigLoader configLoader;
    private final WorkspaceSchemaConfigHelper schemaConfig;

    WorkspaceFileAssetHelper(
            WorkspaceStore store,
            AuthorizationService authz,
            LiveDatabaseService liveDatabaseService,
            ApplicationEventPublisher eventPublisher,
            ProjectConfigLoader configLoader,
            WorkspaceSchemaConfigHelper schemaConfig
    ) {
        this.store = store;
        this.authz = authz;
        this.liveDatabaseService = liveDatabaseService;
        this.eventPublisher = eventPublisher;
        this.configLoader = configLoader;
        this.schemaConfig = schemaConfig;
    }

    ApiDtos.SchemaResponse uploadDdl(String name, String filename, String sqlContent, String dataSourceId) throws IOException {
        String safeName = WorkspaceService.sanitizeWorkspaceName(name);
        authz.requirePermission(safeName, Permission.SCHEMA_EDIT);
        ProjectConfig cfg = schemaConfig.getConfig(safeName);

        SchemaModel previous = schemaConfig.safeResolveSchema(safeName, cfg).orElse(null);
        String relUnderDdls = sanitizeRelativeDdlPath(filename);
        verifyDdlsContainment(safeName, relUnderDdls);
        String safeFile = "ddls/" + relUnderDdls;
        store.writeFile(safeName, safeFile, sqlContent);
        schemaConfig.bumpSchemaEpoch(safeName);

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
                schemaConfig.saveConfig(safeName, cfg);
            }
            schemaConfig.evictLiveSchema(safeName, targetDs.getId());
            store.deleteSchemaSnapshot(safeName, targetDs.getId());
        } else {
            if (!cfg.getDdlFiles().contains(safeFile)) {
                List<String> updated = new ArrayList<>(cfg.getDdlFiles());
                updated.add(safeFile);
                cfg.setDdlFiles(updated);
                schemaConfig.saveConfig(safeName, cfg);
            }
            schemaConfig.evictLiveSchema(safeName, null);
            store.deleteSchemaSnapshot(safeName, null);
        }

        SchemaModel current;
        try {
            current = schemaConfig.resolveSchema(safeName, cfg);
        } catch (java.nio.file.NoSuchFileException pendingInclude) {
            current = new SchemaModel(cfg.getDialectId(), List.of());
        }
        SchemaDiff diff = hasPriorBaseline(previous, effectiveDsId) ? SchemaDiff.compare(previous, current) : null;
        publishDriftIfChanged(safeName, effectiveDsId, diff);
        return schemaConfig.buildSchemaResponse(safeName, current, cfg, diff);
    }

    String getDdlContent(String name, String filename) throws IOException {
        String safeName = WorkspaceService.sanitizeWorkspaceName(name);
        authz.requirePermission(safeName, Permission.PROJECT_READ);
        String rel = sanitizeRelativeDdlPath(filename);
        return store.readFile(safeName, "ddls/" + rel)
                .or(() -> readLegacyDdl(safeName, rel))
                .orElseThrow(() -> new NoSuchElementException("DDL file not found: " + filename));
    }

    private java.util.Optional<String> readLegacyDdl(String safeName, String rel) {
        try {
            return store.readFile(safeName, rel);
        } catch (IOException e) {
            return java.util.Optional.empty();
        }
    }

    String uploadSeedFile(String name, String filename, String csvContent) throws IOException {
        String safeName = WorkspaceService.sanitizeWorkspaceName(name);
        authz.requirePermission(safeName, Permission.PROJECT_EDIT);
        String safeFile = sanitizeFileName(filename, "seed.csv");
        store.writeFile(safeName, safeFile, csvContent);
        return safeFile;
    }

    List<String> readCsvHeaders(String name, String filename) throws IOException {
        Path wsDir = schemaConfig.resolveWorkspaceDir(WorkspaceService.sanitizeWorkspaceName(name))
                .toAbsolutePath().normalize();
        Path p = wsDir.resolve(sanitizeFileName(filename, "seed.csv")).normalize();
        if (!p.startsWith(wsDir) || !Files.isRegularFile(p)) return List.of();
        List<Map<String, String>> rows = SeedFileLoader.loadRawCsv(p);
        if (!rows.isEmpty()) return List.copyOf(rows.getFirst().keySet());
        List<String> lines = Files.readAllLines(p);
        if (lines.isEmpty()) return List.of();
        return Arrays.stream(lines.getFirst().split(","))
                .map(s -> s.replace("\"", "").trim())
                .filter(s -> !s.isBlank())
                .toList();
    }

    ApiDtos.SchemaResponse introspectLiveDb(String name, ApiDtos.DbConnectionRequest req) throws Exception {
        JdbcSecurityValidator.validateJdbcUrl(req.jdbcUrl());
        String safeName = WorkspaceService.sanitizeWorkspaceName(name);
        authz.requirePermission(safeName, Permission.SCHEMA_EDIT);
        ProjectConfig cfg = schemaConfig.getConfig(safeName);
        SchemaModel previous = schemaConfig.safeResolveSchema(safeName, cfg).orElse(null);

        DialectId effective = req.dialect() != null
                ? req.dialect()
                : DialectRegistry.detectDialectIdFromJdbcUrl(req.jdbcUrl());
        SchemaModel liveSchema;
        try (Connection conn = liveDatabaseService.openValidatedConnection(req.jdbcUrl(), req.username(), req.password())) {
            liveSchema = new JdbcSchemaIntrospector().introspect(conn, effective, req.schemas(), req.includeTables());
        }

        String effectiveDsId = null;
        if (!cfg.getDataSources().isEmpty() && req.dataSourceId() != null && !req.dataSourceId().isBlank()) {
            effectiveDsId = req.dataSourceId();
            schemaConfig.putLiveSchema(safeName, effectiveDsId, liveSchema);
            store.writeSchemaSnapshot(safeName, effectiveDsId, liveSchema);
            updateDataSourceConnectionMeta(cfg, effectiveDsId, req);
            schemaConfig.saveConfig(safeName, cfg);
        } else {
            schemaConfig.putLiveSchema(safeName, null, liveSchema);
            store.writeSchemaSnapshot(safeName, null, liveSchema);
        }

        schemaConfig.bumpSchemaEpoch(safeName);
        SchemaModel merged = schemaConfig.resolveSchema(safeName, cfg);
        SchemaDiff diff = hasPriorBaseline(previous, effectiveDsId) ? SchemaDiff.compare(previous, merged) : null;
        publishDriftIfChanged(safeName, effectiveDsId, diff);
        return schemaConfig.buildSchemaResponse(safeName, merged, cfg, diff);
    }

    ProjectConfig profileLiveDb(String name, ApiDtos.DbConnectionRequest req) throws Exception {
        JdbcSecurityValidator.validateJdbcUrl(req.jdbcUrl());
        String safeName = WorkspaceService.sanitizeWorkspaceName(name);
        authz.requirePermission(safeName, Permission.SCHEMA_EDIT);
        ProjectConfig cfg = schemaConfig.getConfig(safeName);
        DialectId effective = req.dialect() != null
                ? req.dialect()
                : DialectRegistry.detectDialectIdFromJdbcUrl(req.jdbcUrl());

        try (Connection conn = liveDatabaseService.openValidatedConnection(req.jdbcUrl(), req.username(), req.password())) {
            SchemaModel schema = new JdbcSchemaIntrospector().introspect(conn, effective, req.schemas(), req.includeTables());
            if (!cfg.getDataSources().isEmpty() && req.dataSourceId() != null && !req.dataSourceId().isBlank()) {
                schemaConfig.putLiveSchema(safeName, req.dataSourceId(), schema);
                store.writeSchemaSnapshot(safeName, req.dataSourceId(), schema);
                updateDataSourceConnectionMeta(cfg, req.dataSourceId(), req);
                schema = schema.withDataSource(req.dataSourceId());
            } else {
                schemaConfig.putLiveSchema(safeName, null, schema);
                store.writeSchemaSnapshot(safeName, null, schema);
            }
            schemaConfig.bumpSchemaEpoch(safeName);
            var profiles = new DatabaseProfiler().profileSchema(conn, schema);
            configLoader.applyProfileSuggestions(cfg, schema, profiles);
        }
        return schemaConfig.saveConfig(safeName, cfg);
    }

    private void publishDriftIfChanged(String projectName, String dataSourceId, SchemaDiff diff) {
        if (eventPublisher == null || diff == null) return;
        boolean changed = !diff.addedTables().isEmpty()
                || !diff.removedTables().isEmpty()
                || !diff.columnChanges().isEmpty()
                || !diff.constraintChanges().isEmpty();
        if (!changed) return;
        eventPublisher.publishEvent(new SdgDomainEvent(
                WebhookModels.EVENT_SCHEMA_DRIFT,
                projectName,
                Map.of(
                        "dataSourceId", dataSourceId != null ? dataSourceId : "default",
                        "addedTables", diff.addedTables().size(),
                        "removedTables", diff.removedTables().size(),
                        "columnChanges", diff.columnChanges().size(),
                        "constraintChanges", diff.constraintChanges().size()
                )
        ));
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

    private static boolean hasPriorBaseline(SchemaModel previous, String dataSourceId) {
        if (previous == null || previous.tableCount() == 0) return false;
        if (dataSourceId == null || dataSourceId.isBlank()) return true;
        return previous.allTables().stream()
                .anyMatch(t -> dataSourceId.equalsIgnoreCase(t.id().dataSource()));
    }

    private void verifyDdlsContainment(String safeName, String relUnderDdls) throws IOException {
        Path wsDir = schemaConfig.resolveWorkspaceDir(safeName);
        Path ddlsDir = wsDir.resolve("ddls");
        Files.createDirectories(ddlsDir);
        Path ddlsReal = ddlsDir.toRealPath();
        Path target = ddlsReal.resolve(relUnderDdls).normalize();
        if (!target.startsWith(ddlsReal)) {
            throw new SecurityException("DDL path escapes workspace ddls directory: " + relUnderDdls);
        }
        Path parent = target.getParent();
        if (parent != null) {
            Path existing = parent;
            while (existing != null && !Files.exists(existing)) {
                existing = existing.getParent();
            }
            if (existing == null || !existing.toRealPath().startsWith(ddlsReal)) {
                throw new SecurityException("DDL ancestor directory escapes workspace ddls directory: " + relUnderDdls);
            }
            Files.createDirectories(parent);
            if (!parent.toRealPath().startsWith(ddlsReal)) {
                throw new SecurityException("DDL parent directory escapes workspace ddls directory: " + relUnderDdls);
            }
        }
        if (Files.exists(target) && !target.toRealPath().startsWith(ddlsReal)) {
            throw new SecurityException("DDL target symlink escapes workspace ddls directory: " + relUnderDdls);
        }
    }

    static String sanitizeRelativeDdlPath(String raw) {
        if (raw == null || raw.isBlank()) {
            return "schema.sql";
        }
        String trimmed = raw.trim();
        if (trimmed.indexOf('\0') >= 0 || trimmed.indexOf('\\') >= 0) {
            throw new SecurityException("Invalid characters or backslash escape in DDL path: " + raw);
        }
        if (trimmed.startsWith("/") || (trimmed.length() >= 2 && Character.isLetter(trimmed.charAt(0)) && trimmed.charAt(1) == ':')) {
            throw new SecurityException("Absolute DDL file paths are forbidden: " + raw);
        }
        String[] rawSegments = trimmed.split("/", -1);
        List<String> sanitized = new ArrayList<>(rawSegments.length);
        for (String seg : rawSegments) {
            if (seg.isEmpty() || ".".equals(seg) || "..".equals(seg)) {
                throw new SecurityException("Invalid or traversal path segment in DDL path: " + raw);
            }
            String clean = seg.replaceAll("[^A-Za-z0-9._-]", "_");
            if (clean.isEmpty() || ".".equals(clean) || "..".equals(clean)) {
                throw new SecurityException("Invalid path segment in DDL path: " + raw);
            }
            sanitized.add(clean);
        }
        return String.join("/", sanitized);
    }

    private static String sanitizeFileName(String raw, String fallback) {
        if (raw == null || raw.isBlank()) return fallback;
        String base = Objects.toString(Path.of(raw).getFileName(), "").replaceAll("[^A-Za-z0-9._-]", "_");
        return base.isEmpty() ? fallback : base;
    }
}
