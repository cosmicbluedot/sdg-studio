package dev.sdg.server.storage;

import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.ProjectConfigLoader;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.schema.TableDef;
import dev.sdg.server.SdgProperties;
import dev.sdg.server.WorkspaceService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.*;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/**
 * Enterprise JDBC implementation of {@link WorkspaceStore} using Spring Boot 4's {@link JdbcClient}
 * and ANSI-portable SQL verified across PostgreSQL, MySQL, SQL Server, IBM DB2, Oracle, and H2.
 *
 * <p>Persists project configurations, DDLs, lookup CSVs, schema snapshots, optimistic-locking versions,
 * and immutable revision history in {@code sdg_projects}, {@code sdg_project_files}, and
 * {@code sdg_project_revisions}. Maintains a local working mirror directory for core DDL/CSV readers.</p>
 */
public class JdbcWorkspaceStore implements WorkspaceStore {

    private static final Logger log = LoggerFactory.getLogger(JdbcWorkspaceStore.class);
    private static final String PROJECT_YAML = "sdg-project.yaml";
    private static final String SNAPSHOT_PREFIX = ".sdg-schemas/";
    private static final int MAX_ZIP_ENTRIES = 500;
    private static final long MAX_ZIP_UNCOMPRESSED_BYTES = 50L * 1024 * 1024;
    private static final Set<String> ALLOWED_ZIP_EXTENSIONS = Set.of(
            ".yaml", ".yml", ".sql", ".ddl", ".csv", ".json", ".txt", ".md"
    );
    private static final Set<String> BUILTIN_SAMPLES = Set.of(
            "banking-db2-zos", "ecommerce-postgres", "orders-sqlserver",
            "enterprise-multi-db", "live-pg-mysql-multi-db", "enterprise-invariants"
    );

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final Path mirrorRoot;
    private final Path legacyWorkspacesRoot;
    private final String engineLabel;
    private final ProjectConfigLoader configLoader = new ProjectConfigLoader();
    private final JsonMapper jsonMapper = JsonMapper.builder()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
            .build();

    private record SchemaSnapshot(DialectType dialect, List<TableDef> tables) {}

    public JdbcWorkspaceStore(
            JdbcClient jdbc,
            TransactionTemplate tx,
            SdgProperties props,
            String engineLabel
    ) throws IOException {
        this.jdbc = jdbc;
        this.tx = tx;
        this.legacyWorkspacesRoot = Path.of(props.workspacesDir()).toAbsolutePath().normalize();
        this.mirrorRoot = this.legacyWorkspacesRoot.resolve(".db-mirror").normalize();
        this.engineLabel = engineLabel != null && !engineLabel.isBlank() ? engineLabel : "Relational Database";
        Files.createDirectories(this.mirrorRoot);
    }

    @Override
    public String storageMode() { return "database"; }

    @Override
    public String storageEngineLabel() { return engineLabel; }

    @Override
    public List<String> listWorkspaceNames() {
        return jdbc.sql("SELECT project_name FROM sdg_projects ORDER BY project_name ASC")
                .query(String.class)
                .list();
    }

    @Override
    public boolean exists(String safeName) {
        Integer cnt = jdbc.sql("SELECT COUNT(*) FROM sdg_projects WHERE project_name = :name")
                .param("name", safeName)
                .query(Integer.class)
                .single();
        return cnt != null && cnt > 0;
    }

    @Override
    public int getVersion(String safeName) {
        return jdbc.sql("SELECT version FROM sdg_projects WHERE project_name = :name")
                .param("name", safeName)
                .query(Integer.class)
                .optional()
                .orElse(0);
    }

    @Override
    public void createWorkspace(String safeName, String initialYaml) throws IOException {
        createWorkspaceInternal(safeName, initialYaml, BUILTIN_SAMPLES.contains(safeName), "Initial project created", "local-user");
    }

    private void createWorkspaceInternal(
            String safeName,
            String initialYaml,
            boolean sample,
            String summary,
            String actor
    ) throws IOException {
        DialectType dialect = extractDialect(initialYaml);
        long now = Instant.now().toEpochMilli();
        String hash = ContentHashing.sha256Hex(initialYaml);

        tx.executeWithoutResult(_ -> {
            if (exists(safeName)) {
                throw new IllegalArgumentException("Project already exists: " + safeName);
            }
            jdbc.sql("""
                    INSERT INTO sdg_projects
                      (project_name, dialect, config_yaml, content_hash, version, is_sample, created_at, updated_at, updated_by)
                    VALUES
                      (:name, :dialect, :yaml, :hash, 1, :sample, :createdAt, :updatedAt, :actor)
                    """)
                    .param("name", safeName)
                    .param("dialect", dialect.name())
                    .param("yaml", initialYaml)
                    .param("hash", hash)
                    .param("sample", sample)
                    .param("createdAt", now)
                    .param("updatedAt", now)
                    .param("actor", actor)
                    .update();

            insertRevisionRow(safeName, 1, initialYaml, hash, summary, actor, now);
        });

        writeMirrorFile(safeName, PROJECT_YAML, initialYaml);
    }

    @Override
    public void deleteWorkspace(String safeName) throws IOException {
        tx.executeWithoutResult(_ -> {
            jdbc.sql("DELETE FROM sdg_project_files WHERE project_name = :name").param("name", safeName).update();
            jdbc.sql("DELETE FROM sdg_project_revisions WHERE project_name = :name").param("name", safeName).update();
            jdbc.sql("DELETE FROM sdg_project_memberships WHERE project_name = :name").param("name", safeName).update();
            jdbc.sql("DELETE FROM sdg_projects WHERE project_name = :name").param("name", safeName).update();
        });
        deleteMirrorDir(safeName);
    }

    @Override
    public void renameWorkspace(String oldSafeName, String newSafeName, String updatedYaml, String actor) throws IOException {
        if (oldSafeName.equals(newSafeName)) return;
        long now = Instant.now().toEpochMilli();
        String hash = ContentHashing.sha256Hex(updatedYaml);
        String safeActor = truncate(actor != null ? actor : "system", 128);
        DialectType dialect = extractDialect(updatedYaml);

        tx.executeWithoutResult(_ -> {
            if (!exists(oldSafeName)) {
                throw new NoSuchElementException("Workspace not found: " + oldSafeName);
            }
            if (exists(newSafeName)) {
                throw new IllegalArgumentException("Project already exists: " + newSafeName);
            }
            int oldVersion = getVersion(oldSafeName);
            int nextVersion = Math.max(1, oldVersion) + 1;

            // Create target parent row first (ANSI-portable across DB2/Oracle/MSSQL/MySQL/Postgres without ON UPDATE CASCADE)
            jdbc.sql("""
                    INSERT INTO sdg_projects
                      (project_name, dialect, config_yaml, content_hash, version, is_sample, created_at, updated_at, updated_by)
                    SELECT :newName, :dialect, :yaml, :hash, :nextVer, is_sample, created_at, :now, :actor
                    FROM sdg_projects WHERE project_name = :oldName
                    """)
                    .param("newName", newSafeName)
                    .param("dialect", dialect.name())
                    .param("yaml", updatedYaml)
                    .param("hash", hash)
                    .param("nextVer", nextVersion)
                    .param("now", now)
                    .param("actor", safeActor)
                    .param("oldName", oldSafeName)
                    .update();

            jdbc.sql("UPDATE sdg_project_files SET project_name = :newName WHERE project_name = :oldName")
                    .param("newName", newSafeName).param("oldName", oldSafeName).update();
            jdbc.sql("UPDATE sdg_project_revisions SET project_name = :newName WHERE project_name = :oldName")
                    .param("newName", newSafeName).param("oldName", oldSafeName).update();
            jdbc.sql("UPDATE sdg_project_memberships SET project_name = :newName WHERE project_name = :oldName")
                    .param("newName", newSafeName).param("oldName", oldSafeName).update();
            jdbc.sql("UPDATE sdg_runs SET project_name = :newName WHERE project_name = :oldName")
                    .param("newName", newSafeName).param("oldName", oldSafeName).update();
            jdbc.sql("UPDATE sdg_api_tokens SET project_scope = :newName WHERE project_scope = :oldName")
                    .param("newName", newSafeName).param("oldName", oldSafeName).update();

            insertRevisionRow(newSafeName, nextVersion, updatedYaml, hash, "Renamed from " + oldSafeName, safeActor, now);

            jdbc.sql("DELETE FROM sdg_projects WHERE project_name = :oldName")
                    .param("oldName", oldSafeName).update();
        });

        deleteMirrorDir(oldSafeName);
        writeMirrorFile(newSafeName, PROJECT_YAML, updatedYaml);
    }

    @Override
    public void cloneWorkspace(String sourceSafeName, String targetSafeName, String clonedYaml, String actor) throws IOException {
        if (!exists(sourceSafeName)) {
            throw new NoSuchElementException("Workspace not found: " + sourceSafeName);
        }
        createWorkspaceInternal(targetSafeName, clonedYaml, false, "Cloned from " + sourceSafeName, actor);

        List<Map<String, Object>> files = jdbc.sql("""
                SELECT file_path, file_kind, content FROM sdg_project_files
                WHERE project_name = :name
                """)
                .param("name", sourceSafeName)
                .query()
                .listOfRows();

        for (Map<String, Object> row : files) {
            String path = Objects.toString(row.get("file_path"), Objects.toString(row.get("FILE_PATH"), ""));
            String kind = Objects.toString(row.get("file_kind"), Objects.toString(row.get("FILE_KIND"), "OTHER"));
            String content = Objects.toString(row.get("content"), Objects.toString(row.get("CONTENT"), ""));
            if (path.isBlank()) continue;
            upsertFileRow(targetSafeName, path, kind, content);
            if (!"SCHEMA_SNAPSHOT".equals(kind)) {
                writeMirrorFile(targetSafeName, path, content);
            }
        }
    }

    @Override
    public String readConfigYaml(String safeName) {
        return jdbc.sql("SELECT config_yaml FROM sdg_projects WHERE project_name = :name")
                .param("name", safeName)
                .query(String.class)
                .optional()
                .orElseThrow(() -> new NoSuchElementException("Workspace not found: " + safeName));
    }

    @Override
    public int writeConfigYaml(
            String safeName,
            String yamlContent,
            Integer expectedVersion,
            String changeSummary,
            String actor
    ) throws IOException {
        DialectType dialect = extractDialect(yamlContent);
        long now = Instant.now().toEpochMilli();
        String hash = ContentHashing.sha256Hex(yamlContent);
        String effectiveSummary = (changeSummary != null && !changeSummary.isBlank())
                ? truncate(changeSummary, 255) : "Updated configuration";
        String effectiveActor = (actor != null && !actor.isBlank())
                ? truncate(actor, 128) : "local-user";

        Integer newVersion = tx.execute(_ -> {
            Optional<Integer> currentOpt = jdbc.sql("SELECT version FROM sdg_projects WHERE project_name = :name")
                    .param("name", safeName)
                    .query(Integer.class)
                    .optional();

            if (currentOpt.isEmpty()) {
                jdbc.sql("""
                        INSERT INTO sdg_projects
                          (project_name, dialect, config_yaml, content_hash, version, is_sample, created_at, updated_at, updated_by)
                        VALUES
                          (:name, :dialect, :yaml, :hash, 1, :sample, :createdAt, :updatedAt, :actor)
                        """)
                        .param("name", safeName)
                        .param("dialect", dialect.name())
                        .param("yaml", yamlContent)
                        .param("hash", hash)
                        .param("sample", BUILTIN_SAMPLES.contains(safeName))
                        .param("createdAt", now)
                        .param("updatedAt", now)
                        .param("actor", effectiveActor)
                        .update();
                insertRevisionRow(safeName, 1, yamlContent, hash, effectiveSummary, effectiveActor, now);
                return 1;
            }

            int current = currentOpt.get();
            if (expectedVersion != null && expectedVersion != current) {
                throw new OptimisticLockException(safeName, expectedVersion, current);
            }

            int next = current + 1;
            int updated = jdbc.sql("""
                    UPDATE sdg_projects
                    SET dialect = :dialect,
                        config_yaml = :yaml,
                        content_hash = :hash,
                        version = :nextVersion,
                        updated_at = :updatedAt,
                        updated_by = :actor
                    WHERE project_name = :name AND version = :expectedVersion
                    """)
                    .param("dialect", dialect.name())
                    .param("yaml", yamlContent)
                    .param("hash", hash)
                    .param("nextVersion", next)
                    .param("updatedAt", now)
                    .param("actor", effectiveActor)
                    .param("name", safeName)
                    .param("expectedVersion", current)
                    .update();

            if (updated == 0) {
                int actual = getVersion(safeName);
                throw new OptimisticLockException(safeName, expectedVersion != null ? expectedVersion : current, actual);
            }

            insertRevisionRow(safeName, next, yamlContent, hash, effectiveSummary, effectiveActor, now);
            return next;
        });

        writeMirrorFile(safeName, PROJECT_YAML, yamlContent);
        return newVersion != null ? newVersion : 1;
    }

    @Override
    public List<ProjectRevision> listRevisions(String safeName) {
        return jdbc.sql("""
                SELECT revision_id, project_name, rev_no, content_hash, change_summary, created_by, created_at
                FROM sdg_project_revisions
                WHERE project_name = :name
                ORDER BY rev_no DESC
                """)
                .param("name", safeName)
                .query((rs, _) -> new ProjectRevision(
                        rs.getString("revision_id"),
                        rs.getString("project_name"),
                        rs.getInt("rev_no"),
                        rs.getString("content_hash"),
                        rs.getString("change_summary"),
                        rs.getString("created_by"),
                        Instant.ofEpochMilli(rs.getLong("created_at")),
                        null
                ))
                .list();
    }

    @Override
    public Optional<ProjectRevision> getRevision(String safeName, int revNo) {
        return jdbc.sql("""
                SELECT revision_id, project_name, rev_no, content_hash, change_summary, created_by, created_at, config_yaml
                FROM sdg_project_revisions
                WHERE project_name = :name AND rev_no = :revNo
                """)
                .param("name", safeName)
                .param("revNo", revNo)
                .query((rs, _) -> new ProjectRevision(
                        rs.getString("revision_id"),
                        rs.getString("project_name"),
                        rs.getInt("rev_no"),
                        rs.getString("content_hash"),
                        rs.getString("change_summary"),
                        rs.getString("created_by"),
                        Instant.ofEpochMilli(rs.getLong("created_at")),
                        rs.getString("config_yaml")
                ))
                .optional();
    }

    @Override
    public int restoreRevision(String safeName, int targetRevNo, String actor) throws IOException {
        ProjectRevision target = getRevision(safeName, targetRevNo)
                .orElseThrow(() -> new NoSuchElementException("Revision v" + targetRevNo + " not found for " + safeName));
        return writeConfigYaml(safeName, target.configYaml(), null,
                "Restored from revision v" + targetRevNo, actor);
    }

    @Override
    public void writeFile(String safeName, String relativeFile, String content) throws IOException {
        String normPath = normalizeRelPath(relativeFile);
        upsertFileRow(safeName, normPath, classifyFileKind(normPath), content);
        writeMirrorFile(safeName, normPath, content);
    }

    @Override
    public Optional<String> readFile(String safeName, String relativeFile) {
        String normPath = normalizeRelPath(relativeFile);
        return jdbc.sql("""
                SELECT content FROM sdg_project_files
                WHERE project_name = :name AND file_path = :path
                """)
                .param("name", safeName)
                .param("path", normPath)
                .query(String.class)
                .optional();
    }

    @Override
    public boolean fileExists(String safeName, String relativeFile) {
        String normPath = normalizeRelPath(relativeFile);
        Integer cnt = jdbc.sql("""
                SELECT COUNT(*) FROM sdg_project_files
                WHERE project_name = :name AND file_path = :path
                """)
                .param("name", safeName)
                .param("path", normPath)
                .query(Integer.class)
                .single();
        return cnt != null && cnt > 0;
    }

    @Override
    public void writeSchemaSnapshot(String safeName, String dataSourceId, SchemaModel model) {
        try {
            String path = snapshotRelPath(dataSourceId);
            SchemaSnapshot snap = new SchemaSnapshot(model.dialect(), model.allTables());
            String json = jsonMapper.writerWithDefaultPrettyPrinter().writeValueAsString(snap);
            upsertFileRow(safeName, path, "SCHEMA_SNAPSHOT", json);
        } catch (Exception e) {
            log.warn("Could not persist schema snapshot for {} ({}): {}", safeName, dataSourceId, e.getMessage());
        }
    }

    @Override
    public Optional<SchemaModel> readSchemaSnapshot(String safeName, String dataSourceId) {
        String path = snapshotRelPath(dataSourceId);
        Optional<String> raw = readFile(safeName, path);
        if (raw.isEmpty()) return Optional.empty();
        try {
            SchemaSnapshot snap = jsonMapper.readValue(raw.get(), SchemaSnapshot.class);
            if (snap == null || snap.tables() == null) return Optional.empty();
            return Optional.of(new SchemaModel(
                    snap.dialect() != null ? snap.dialect() : DialectType.GENERIC, snap.tables()));
        } catch (Exception e) {
            log.warn("Ignoring unreadable schema snapshot {}/{}: {}", safeName, path, e.getMessage());
            return Optional.empty();
        }
    }

    @Override
    public void deleteSchemaSnapshot(String safeName, String dataSourceId) {
        String path = snapshotRelPath(dataSourceId);
        jdbc.sql("DELETE FROM sdg_project_files WHERE project_name = :name AND file_path = :path")
                .param("name", safeName)
                .param("path", path)
                .update();
    }

    @Override
    public void deleteAllSchemaSnapshots(String safeName) {
        jdbc.sql("DELETE FROM sdg_project_files WHERE project_name = :name AND file_kind = 'SCHEMA_SNAPSHOT'")
                .param("name", safeName)
                .update();
    }

    @Override
    public void migrateDefaultSnapshotToPrimary(String safeName) {
        String defPath = snapshotRelPath(null);
        String primaryPath = snapshotRelPath("primary");
        Optional<String> defContent = readFile(safeName, defPath);
        if (defContent.isPresent() && !fileExists(safeName, primaryPath)) {
            upsertFileRow(safeName, primaryPath, "SCHEMA_SNAPSHOT", defContent.get());
            deleteSchemaSnapshot(safeName, null);
        }
    }

    @Override
    public void exportWorkspaceZip(String safeName, OutputStream out) throws IOException {
        String yaml = readConfigYaml(safeName);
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

    @Override
    public boolean importWorkspaceZip(String safeName, InputStream zipStream) throws IOException {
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
                    extractedFiles.put(normalizeRelPath(entryName), text);
                }
                zis.closeEntry();
            }
        }

        if (extractedYaml == null) {
            return false;
        }

        String finalYaml = extractedYaml;
        createWorkspaceInternal(safeName, finalYaml, false, "Imported from workspace archive", "local-user");
        for (Map.Entry<String, String> e : extractedFiles.entrySet()) {
            writeFile(safeName, e.getKey(), e.getValue());
        }
        return true;
    }

    @Override
    public Path resolveLocalWorkspaceDir(String safeName) {
        Path dir = mirrorRoot.resolve(safeName).normalize();
        if (!dir.startsWith(mirrorRoot)) {
            throw new IllegalArgumentException("Invalid workspace path");
        }
        try {
            syncWorkspaceToMirror(safeName, dir);
        } catch (Exception e) {
            log.warn("Could not sync workspace '{}' to local mirror: {}", safeName, e.getMessage());
        }
        return dir;
    }

    @Override
    public void seedExamplesIfEmpty(Path examplesRoot, ProjectConfigLoader loader) {
        // 1. Seed bundled sample workspaces from examplesRoot if missing from DB
        if (Files.isDirectory(examplesRoot)) {
            try (Stream<Path> examples = Files.list(examplesRoot)) {
                for (Path exampleDir : examples.filter(Files::isDirectory).sorted().toList()) {
                    String name = Objects.requireNonNull(exampleDir.getFileName()).toString();
                    if (exists(name)) continue;
                    importDirectoryIntoDb(name, exampleDir, true, "Bundled sample seeded", loader);
                    log.info("Seeded example workspace '{}' into metadata database ({})", name, engineLabel);
                }
            } catch (IOException e) {
                log.warn("Could not seed example workspaces into DB: {}", e.getMessage());
            }
        }

        // 2. Seamlessly import any pre-existing user workspaces from ./workspaces if not yet in DB
        if (Files.isDirectory(legacyWorkspacesRoot)) {
            try (Stream<Path> localDirs = Files.list(legacyWorkspacesRoot)) {
                for (Path localDir : localDirs.filter(Files::isDirectory).sorted().toList()) {
                    String name = Objects.requireNonNull(localDir.getFileName()).toString();
                    if (name.startsWith(".") || exists(name)) continue;
                    if (!Files.isRegularFile(localDir.resolve(PROJECT_YAML))) continue;
                    importDirectoryIntoDb(name, localDir, BUILTIN_SAMPLES.contains(name), "Migrated from local filesystem", loader);
                    log.info("Migrated existing filesystem workspace '{}' into metadata database", name);
                }
            } catch (IOException e) {
                log.warn("Could not scan legacy workspaces directory: {}", e.getMessage());
            }
        }
    }

    private void importDirectoryIntoDb(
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
            cfg.setDialect(name.contains("sqlserver") ? DialectType.SQL_SERVER : DialectType.GENERIC);
            if (Files.isRegularFile(sourceDir.resolve("schema.sql"))) {
                cfg.setDdlFiles(List.of("schema.sql"));
            }
            yaml = loader.toYaml(cfg);
        }

        createWorkspaceInternal(name, yaml, sample, summary, "system");

        try (Stream<Path> walk = Files.walk(sourceDir)) {
            for (Path p : walk.filter(Files::isRegularFile).sorted().toList()) {
                String rel = sourceDir.relativize(p).toString().replace('\\', '/');
                if (PROJECT_YAML.equals(rel) || rel.startsWith(".sdg-revisions/")) continue;
                String lower = rel.toLowerCase(Locale.ROOT);
                boolean allowed = ALLOWED_ZIP_EXTENSIONS.stream().anyMatch(lower::endsWith);
                if (!allowed) continue;
                String content = Files.readString(p, StandardCharsets.UTF_8);
                writeFile(name, rel, content);
            }
        }
    }

    private void syncWorkspaceToMirror(String safeName, Path dir) throws IOException {
        Files.createDirectories(dir);
        Optional<String> yaml = jdbc.sql("SELECT config_yaml FROM sdg_projects WHERE project_name = :name")
                .param("name", safeName)
                .query(String.class)
                .optional();
        if (yaml.isEmpty()) return;

        Files.writeString(dir.resolve(PROJECT_YAML), yaml.get(), StandardCharsets.UTF_8);

        List<Map<String, Object>> files = jdbc.sql("""
                SELECT file_path, content FROM sdg_project_files
                WHERE project_name = :name AND file_kind <> 'SCHEMA_SNAPSHOT'
                """)
                .param("name", safeName)
                .query()
                .listOfRows();

        for (Map<String, Object> row : files) {
            String rel = Objects.toString(row.get("file_path"), Objects.toString(row.get("FILE_PATH"), ""));
            String content = Objects.toString(row.get("content"), Objects.toString(row.get("CONTENT"), ""));
            if (rel.isBlank()) continue;
            Path target = dir.resolve(rel).normalize();
            if (!target.startsWith(dir)) continue;
            Files.createDirectories(Objects.requireNonNull(target.getParent()));
            Files.writeString(target, content, StandardCharsets.UTF_8);
        }
    }

    private void upsertFileRow(String safeName, String normPath, String fileKind, String content) {
        long now = Instant.now().toEpochMilli();
        String hash = ContentHashing.sha256Hex(content);
        tx.executeWithoutResult(_ -> {
            int updated = jdbc.sql("""
                    UPDATE sdg_project_files
                    SET file_kind = :kind, content = :content, content_hash = :hash, updated_at = :updatedAt
                    WHERE project_name = :name AND file_path = :path
                    """)
                    .param("kind", fileKind)
                    .param("content", content)
                    .param("hash", hash)
                    .param("updatedAt", now)
                    .param("name", safeName)
                    .param("path", normPath)
                    .update();
            if (updated == 0) {
                jdbc.sql("""
                        INSERT INTO sdg_project_files
                          (project_name, file_path, file_kind, content, content_hash, updated_at)
                        VALUES
                          (:name, :path, :kind, :content, :hash, :updatedAt)
                        """)
                        .param("name", safeName)
                        .param("path", normPath)
                        .param("kind", fileKind)
                        .param("content", content)
                        .param("hash", hash)
                        .param("updatedAt", now)
                        .update();
            }
        });
    }

    private void insertRevisionRow(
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

    private void writeMirrorFile(String safeName, String relPath, String content) throws IOException {
        Path dir = mirrorRoot.resolve(safeName).normalize();
        if (!dir.startsWith(mirrorRoot)) return;
        Path target = dir.resolve(relPath).normalize();
        if (!target.startsWith(dir)) return;
        Files.createDirectories(Objects.requireNonNull(target.getParent()));
        Files.writeString(target, content, StandardCharsets.UTF_8);
    }

    private void deleteMirrorDir(String safeName) {
        Path dir = mirrorRoot.resolve(safeName).normalize();
        if (!dir.startsWith(mirrorRoot) || !Files.exists(dir)) return;
        try (Stream<Path> walk = Files.walk(dir)) {
            for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(p);
            }
        } catch (IOException ignored) {}
    }

    private DialectType extractDialect(String yaml) {
        try {
            ProjectConfig cfg = configLoader.parseYaml(yaml);
            return cfg.getDialect() != null ? cfg.getDialect() : DialectType.GENERIC;
        } catch (Exception e) {
            return DialectType.GENERIC;
        }
    }

    private static String normalizeRelPath(String rel) {
        if (rel == null || rel.isBlank()) throw new IllegalArgumentException("Empty file path");
        String cleaned = rel.replace('\\', '/').trim();
        while (cleaned.startsWith("/")) cleaned = cleaned.substring(1);
        if (cleaned.contains("..")) throw new IllegalArgumentException("Invalid relative file path: " + rel);
        return cleaned;
    }

    private static String snapshotRelPath(String dsId) {
        String file = (dsId == null || dsId.isBlank())
                ? "default.json"
                : WorkspaceService.sanitizeWorkspaceName(dsId) + ".json";
        return SNAPSHOT_PREFIX + file;
    }

    private static String classifyFileKind(String path) {
        if (path.startsWith(SNAPSHOT_PREFIX)) return "SCHEMA_SNAPSHOT";
        String lower = path.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".sql") || lower.endsWith(".ddl")) return "DDL";
        if (lower.endsWith(".csv")) return "CSV";
        return "OTHER";
    }

    private static String truncate(String s, int max) {
        if (s == null) return null;
        return s.length() <= max ? s : s.substring(0, max);
    }
}
