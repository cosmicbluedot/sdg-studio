package dev.sdg.server.storage;

import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.ProjectConfigLoader;
import dev.sdg.core.dialect.DialectId;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.schema.TableDef;
import dev.sdg.server.WorkspaceService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/**
 * Package-private helper handling portable ZIP export/import and bundled/legacy workspace
 * seeding for {@link JdbcWorkspaceStore}.
 */
final class WorkspaceArchiveHelper {

    private static final Logger log = LoggerFactory.getLogger(WorkspaceArchiveHelper.class);
    private static final String PROJECT_YAML = "sdg-project.yaml";
    static final String SNAPSHOT_PREFIX = ".sdg-schemas/";
    private static final int MAX_ZIP_ENTRIES = 500;
    private static final long MAX_ZIP_UNCOMPRESSED_BYTES = 50L * 1024 * 1024;
    private static final Set<String> ALLOWED_ZIP_EXTENSIONS = Set.of(
            ".yaml", ".yml", ".sql", ".ddl", ".csv", ".json", ".xml", ".txt", ".md"
    );
    static final Set<String> BUILTIN_SAMPLES = Set.of(
            "banking-db2-zos", "ecommerce-postgres", "orders-sqlserver",
            "enterprise-multi-db", "live-pg-mysql-multi-db", "enterprise-invariants"
    );
    private static final JsonMapper JSON_MAPPER = JsonMapper.builder()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
            .build();

    private record SchemaSnapshot(DialectId dialect, List<TableDef> tables) {}

    private WorkspaceArchiveHelper() {}

    static void insertRevisionRow(
            JdbcClient jdbc,
            String safeName,
            int revNo,
            String yaml,
            String hash,
            String summary,
            String actor,
            long createdAt
    ) {
        jdbc.sql("""
                INSERT INTO sdg_project_revisions
                  (revision_id, project_name, rev_no, config_yaml, content_hash, change_summary, created_by, created_at)
                VALUES
                  (:id, :name, :revNo, :yaml, :hash, :summary, :actor, :createdAt)
                """)
                .param("id", UUID.randomUUID().toString())
                .param("name", safeName)
                .param("revNo", revNo)
                .param("yaml", yaml)
                .param("hash", hash)
                .param("summary", truncate(summary, 255))
                .param("actor", truncate(actor, 128))
                .param("createdAt", createdAt)
                .update();
    }

    static String truncate(String s, int max) {
        if (s == null) return null;
        return s.length() <= max ? s : s.substring(0, max);
    }

    static void writeSchemaSnapshot(JdbcWorkspaceStore store, String safeName, String dataSourceId, SchemaModel model) {
        try {
            String path = snapshotRelPath(dataSourceId);
            SchemaSnapshot snap = new SchemaSnapshot(model.dialectId(), model.allTables());
            String json = JSON_MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(snap);
            store.upsertFileRow(safeName, path, "SCHEMA_SNAPSHOT", json);
        } catch (Exception e) {
            log.warn("Could not persist schema snapshot for {} ({}): {}", safeName, dataSourceId, e.getMessage());
        }
    }

    static Optional<SchemaModel> readSchemaSnapshot(JdbcWorkspaceStore store, String safeName, String dataSourceId) {
        String path = snapshotRelPath(dataSourceId);
        Optional<String> raw = store.readFile(safeName, path);
        if (raw.isEmpty()) return Optional.empty();
        try {
            SchemaSnapshot snap = JSON_MAPPER.readValue(raw.get(), SchemaSnapshot.class);
            if (snap == null || snap.tables() == null) return Optional.empty();
            return Optional.of(new SchemaModel(
                    snap.dialect() != null ? snap.dialect() : DialectId.GENERIC, snap.tables()));
        } catch (Exception e) {
            log.warn("Ignoring unreadable schema snapshot {}/{}: {}", safeName, path, e.getMessage());
            return Optional.empty();
        }
    }

    static void deleteSchemaSnapshot(JdbcClient jdbc, String safeName, String dataSourceId) {
        String path = snapshotRelPath(dataSourceId);
        jdbc.sql("DELETE FROM sdg_project_files WHERE project_name = :name AND file_path = :path")
                .param("name", safeName)
                .param("path", path)
                .update();
    }

    static void deleteAllSchemaSnapshots(JdbcClient jdbc, String safeName) {
        jdbc.sql("DELETE FROM sdg_project_files WHERE project_name = :name AND file_kind = 'SCHEMA_SNAPSHOT'")
                .param("name", safeName)
                .update();
    }

    static void migrateDefaultSnapshotToPrimary(JdbcWorkspaceStore store, JdbcClient jdbc, String safeName) {
        String defPath = snapshotRelPath(null);
        String primaryPath = snapshotRelPath("primary");
        Optional<String> defContent = store.readFile(safeName, defPath);
        if (defContent.isPresent() && !store.fileExists(safeName, primaryPath)) {
            store.upsertFileRow(safeName, primaryPath, "SCHEMA_SNAPSHOT", defContent.get());
            deleteSchemaSnapshot(jdbc, safeName, null);
        }
    }

    private static String snapshotRelPath(String dsId) {
        String file = (dsId == null || dsId.isBlank())
                ? "default.json"
                : WorkspaceService.sanitizeWorkspaceName(dsId) + ".json";
        return SNAPSHOT_PREFIX + file;
    }

    static void exportWorkspaceZip(JdbcClient jdbc, String yaml, String safeName, OutputStream out) throws IOException {
        List<Map<String, Object>> files = jdbc.sql("""
                SELECT file_path, content FROM sdg_project_files
                WHERE project_name = :name
                ORDER BY file_path ASC
                """)
                .param("name", safeName)
                .query()
                .listOfRows();

        try (ZipOutputStream zos = new ZipOutputStream(out)) {
            zos.putNextEntry(new ZipEntry(PROJECT_YAML));
            zos.write(yaml.getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();

            for (Map<String, Object> row : files) {
                String path = Objects.toString(row.get("file_path"), Objects.toString(row.get("FILE_PATH"), ""));
                String content = Objects.toString(row.get("content"), Objects.toString(row.get("CONTENT"), ""));
                if (path.isBlank()) continue;
                zos.putNextEntry(new ZipEntry(path));
                zos.write(content.getBytes(StandardCharsets.UTF_8));
                zos.closeEntry();
            }
        }
    }

    static boolean importWorkspaceZip(
            JdbcWorkspaceStore store,
            String safeName,
            InputStream zipStream
    ) throws IOException {
        Map<String, String> extractedFiles = new LinkedHashMap<>();
        String extractedYaml = null;
        int entryCount = 0;
        long totalBytes = 0;
        byte[] buf = new byte[8192];

        try (ZipInputStream zis = new ZipInputStream(zipStream)) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                if (entry.isDirectory()) continue;
                if (++entryCount > MAX_ZIP_ENTRIES) {
                    throw new SecurityException("Workspace archive exceeds maximum allowed entry count (" + MAX_ZIP_ENTRIES + ")");
                }
                String entryName = entry.getName().replace('\\', '/');
                while (entryName.startsWith("/")) entryName = entryName.substring(1);
                if (entryName.contains("..") || entryName.isBlank()) {
                    throw new SecurityException("Invalid zip entry path (Zip Slip blocked): " + entry.getName());
                }
                String lowerFile = entryName.toLowerCase(Locale.ROOT);
                boolean extAllowed = ALLOWED_ZIP_EXTENSIONS.stream().anyMatch(lowerFile::endsWith);
                if (!extAllowed) {
                    throw new SecurityException("Disallowed file type in workspace archive: " + entryName);
                }
                ByteArrayOutputStream baos = new ByteArrayOutputStream();
                int n;
                while ((n = zis.read(buf)) > 0) {
                    totalBytes += n;
                    if (totalBytes > MAX_ZIP_UNCOMPRESSED_BYTES) {
                        throw new SecurityException("Workspace archive exceeds maximum uncompressed size (50 MB)");
                    }
                    baos.write(buf, 0, n);
                }
                String text = baos.toString(StandardCharsets.UTF_8);
                if (PROJECT_YAML.equals(entryName) || entryName.endsWith("/" + PROJECT_YAML)) {
                    extractedYaml = text;
                } else {
                    extractedFiles.put(JdbcWorkspaceStore.normalizeRelPath(entryName), text);
                }
                zis.closeEntry();
            }
        }

        if (extractedYaml == null) {
            return false;
        }

        store.createWorkspaceInternal(safeName, extractedYaml, false, "Imported from workspace archive", "local-user");
        for (Map.Entry<String, String> e : extractedFiles.entrySet()) {
            store.writeFile(safeName, e.getKey(), e.getValue());
        }
        return true;
    }

    static void seedExamplesIfEmpty(
            JdbcWorkspaceStore store,
            Path examplesRoot,
            Path legacyWorkspacesRoot,
            String engineLabel,
            ProjectConfigLoader loader
    ) {
        if (Files.isDirectory(examplesRoot)) {
            try (Stream<Path> examples = Files.list(examplesRoot)) {
                for (Path exampleDir : examples.filter(Files::isDirectory).sorted().toList()) {
                    String name = Objects.requireNonNull(exampleDir.getFileName()).toString();
                    if (store.exists(name)) continue;
                    importDirectoryIntoDb(store, name, exampleDir, true, "Bundled sample seeded", loader);
                    log.info("Seeded example workspace '{}' into metadata database ({})", name, engineLabel);
                }
            } catch (IOException e) {
                log.warn("Could not seed example workspaces into DB: {}", e.getMessage());
            }
        }

        if (Files.isDirectory(legacyWorkspacesRoot)) {
            try (Stream<Path> localDirs = Files.list(legacyWorkspacesRoot)) {
                for (Path localDir : localDirs.filter(Files::isDirectory).sorted().toList()) {
                    String name = Objects.requireNonNull(localDir.getFileName()).toString();
                    if (name.startsWith(".") || store.exists(name)) continue;
                    if (!Files.isRegularFile(localDir.resolve(PROJECT_YAML))) continue;
                    importDirectoryIntoDb(store, name, localDir, BUILTIN_SAMPLES.contains(name),
                            "Migrated from local filesystem", loader);
                    log.info("Migrated existing filesystem workspace '{}' into metadata database", name);
                }
            } catch (IOException e) {
                log.warn("Could not scan legacy workspaces directory: {}", e.getMessage());
            }
        }
    }

    private static void importDirectoryIntoDb(
            JdbcWorkspaceStore store,
            String name,
            Path sourceDir,
            boolean sample,
            String summary,
            ProjectConfigLoader loader
    ) throws IOException {
        Path yamlPath = sourceDir.resolve(PROJECT_YAML);
        String yaml;
        if (Files.isRegularFile(yamlPath)) {
            yaml = Files.readString(yamlPath, StandardCharsets.UTF_8);
        } else {
            ProjectConfig cfg = new ProjectConfig();
            cfg.setName(name);
            cfg.setDialectId(name.contains("sqlserver") ? DialectId.SQL_SERVER : DialectId.GENERIC);
            if (Files.isRegularFile(sourceDir.resolve("schema.sql"))) {
                cfg.setDdlFiles(List.of("schema.sql"));
            }
            yaml = loader.toYaml(cfg);
        }

        store.createWorkspaceInternal(name, yaml, sample, summary, "system");

        try (Stream<Path> walk = Files.walk(sourceDir)) {
            for (Path p : walk.filter(Files::isRegularFile).sorted().toList()) {
                String rel = sourceDir.relativize(p).toString().replace('\\', '/');
                if (PROJECT_YAML.equals(rel) || rel.startsWith(".sdg-revisions/")) continue;
                String lower = rel.toLowerCase(Locale.ROOT);
                boolean allowed = ALLOWED_ZIP_EXTENSIONS.stream().anyMatch(lower::endsWith);
                if (!allowed) continue;
                String content = Files.readString(p, StandardCharsets.UTF_8);
                store.writeFile(name, rel, content);
            }
        }
    }
}
