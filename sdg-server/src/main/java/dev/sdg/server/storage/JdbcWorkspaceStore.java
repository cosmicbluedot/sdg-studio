package dev.sdg.server.storage;

import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.ProjectConfigLoader;
import dev.sdg.core.dialect.DialectId;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.server.SdgProperties;
import dev.sdg.server.WorkspaceService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Optional;

/**
 * Enterprise JDBC implementation of {@link WorkspaceStore} using Spring Boot 4's {@link JdbcClient}
 * and ANSI-portable SQL verified across PostgreSQL, MySQL, SQL Server, IBM DB2, Oracle, and H2.
 *
 * <p>Persists project configurations, DDLs, lookup CSVs, schema snapshots, optimistic-locking versions,
 * and immutable revision history in {@code sdg_projects}, {@code sdg_project_files}, and
 * {@code sdg_project_revisions}. Delegates local mirror sync to {@link WorkspaceMirrorSync} and
 * archive/seeding operations to {@link WorkspaceArchiveHelper}.</p>
 */
public class JdbcWorkspaceStore implements WorkspaceStore {

    private static final Logger log = LoggerFactory.getLogger(JdbcWorkspaceStore.class);
    private static final String PROJECT_YAML = "sdg-project.yaml";

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final Path legacyWorkspacesRoot;
    private final String engineLabel;
    private final WorkspaceMirrorSync mirrorSync;
    private final ProjectConfigLoader configLoader = new ProjectConfigLoader();

    public JdbcWorkspaceStore(
            JdbcClient jdbc,
            TransactionTemplate tx,
            SdgProperties props,
            String engineLabel
    ) throws IOException {
        this.jdbc = jdbc;
        this.tx = tx;
        this.legacyWorkspacesRoot = Path.of(props.workspacesDir()).toAbsolutePath().normalize();
        Path mirrorRoot = this.legacyWorkspacesRoot.resolve(".db-mirror").normalize();
        this.engineLabel = engineLabel != null && !engineLabel.isBlank() ? engineLabel : "Relational Database";
        Files.createDirectories(mirrorRoot);
        this.mirrorSync = new WorkspaceMirrorSync(jdbc, mirrorRoot);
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
        createWorkspaceInternal(safeName, initialYaml, WorkspaceArchiveHelper.BUILTIN_SAMPLES.contains(safeName),
                "Initial project created", "local-user");
    }

    void createWorkspaceInternal(
            String safeName,
            String initialYaml,
            boolean sample,
            String summary,
            String actor
    ) throws IOException {
        DialectId dialect = extractDialect(initialYaml);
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
                    .param("dialect", WorkspaceArchiveHelper.truncate(dialect.id(), 32))
                    .param("yaml", initialYaml)
                    .param("hash", hash)
                    .param("sample", sample)
                    .param("createdAt", now)
                    .param("updatedAt", now)
                    .param("actor", actor)
                    .update();

            WorkspaceArchiveHelper.insertRevisionRow(jdbc, safeName, 1, initialYaml, hash, summary, actor, now);
        });

        mirrorSync.writeMirrorFile(safeName, PROJECT_YAML, initialYaml);
    }

    @Override
    public void deleteWorkspace(String safeName) throws IOException {
        tx.executeWithoutResult(_ -> {
            jdbc.sql("DELETE FROM sdg_project_files WHERE project_name = :name").param("name", safeName).update();
            jdbc.sql("DELETE FROM sdg_project_revisions WHERE project_name = :name").param("name", safeName).update();
            jdbc.sql("DELETE FROM sdg_project_memberships WHERE project_name = :name").param("name", safeName).update();
            jdbc.sql("DELETE FROM sdg_projects WHERE project_name = :name").param("name", safeName).update();
        });
        mirrorSync.deleteMirrorDir(safeName);
    }

    @Override
    public void renameWorkspace(String oldSafeName, String newSafeName, String updatedYaml, String actor) throws IOException {
        if (oldSafeName.equals(newSafeName)) return;
        long now = Instant.now().toEpochMilli();
        String hash = ContentHashing.sha256Hex(updatedYaml);
        String safeActor = WorkspaceArchiveHelper.truncate(actor != null ? actor : "system", 128);
        DialectId dialect = extractDialect(updatedYaml);

        tx.executeWithoutResult(_ -> {
            if (!exists(oldSafeName)) {
                throw new NoSuchElementException("Workspace not found: " + oldSafeName);
            }
            if (exists(newSafeName)) {
                throw new IllegalArgumentException("Project already exists: " + newSafeName);
            }
            int oldVersion = getVersion(oldSafeName);
            int nextVersion = Math.max(1, oldVersion) + 1;

            jdbc.sql("""
                    INSERT INTO sdg_projects
                      (project_name, dialect, config_yaml, content_hash, version, is_sample, created_at, updated_at, updated_by)
                    SELECT :newName, :dialect, :yaml, :hash, :nextVer, is_sample, created_at, :now, :actor
                    FROM sdg_projects WHERE project_name = :oldName
                    """)
                    .param("newName", newSafeName)
                    .param("dialect", WorkspaceArchiveHelper.truncate(dialect.id(), 32))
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

            WorkspaceArchiveHelper.insertRevisionRow(jdbc, newSafeName, nextVersion, updatedYaml, hash, "Renamed from " + oldSafeName, safeActor, now);

            jdbc.sql("DELETE FROM sdg_projects WHERE project_name = :oldName")
                    .param("oldName", oldSafeName).update();
        });

        mirrorSync.deleteMirrorDir(oldSafeName);
        mirrorSync.writeMirrorFile(newSafeName, PROJECT_YAML, updatedYaml);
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
                mirrorSync.writeMirrorFile(targetSafeName, path, content);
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
        DialectId dialect = extractDialect(yamlContent);
        long now = Instant.now().toEpochMilli();
        String hash = ContentHashing.sha256Hex(yamlContent);
        String effectiveSummary = (changeSummary != null && !changeSummary.isBlank())
                ? WorkspaceArchiveHelper.truncate(changeSummary, 255) : "Updated configuration";
        String effectiveActor = (actor != null && !actor.isBlank())
                ? WorkspaceArchiveHelper.truncate(actor, 128) : "local-user";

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
                        .param("dialect", WorkspaceArchiveHelper.truncate(dialect.id(), 32))
                        .param("yaml", yamlContent)
                        .param("hash", hash)
                        .param("sample", WorkspaceArchiveHelper.BUILTIN_SAMPLES.contains(safeName))
                        .param("createdAt", now)
                        .param("updatedAt", now)
                        .param("actor", effectiveActor)
                        .update();
                WorkspaceArchiveHelper.insertRevisionRow(jdbc, safeName, 1, yamlContent, hash, effectiveSummary, effectiveActor, now);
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
                    .param("dialect", WorkspaceArchiveHelper.truncate(dialect.id(), 32))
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

            WorkspaceArchiveHelper.insertRevisionRow(jdbc, safeName, next, yamlContent, hash, effectiveSummary, effectiveActor, now);
            return next;
        });

        mirrorSync.writeMirrorFile(safeName, PROJECT_YAML, yamlContent);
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
        mirrorSync.writeMirrorFile(safeName, normPath, content);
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
        WorkspaceArchiveHelper.writeSchemaSnapshot(this, safeName, dataSourceId, model);
    }

    @Override
    public Optional<SchemaModel> readSchemaSnapshot(String safeName, String dataSourceId) {
        return WorkspaceArchiveHelper.readSchemaSnapshot(this, safeName, dataSourceId);
    }

    @Override
    public void deleteSchemaSnapshot(String safeName, String dataSourceId) {
        WorkspaceArchiveHelper.deleteSchemaSnapshot(jdbc, safeName, dataSourceId);
    }

    @Override
    public void deleteAllSchemaSnapshots(String safeName) {
        WorkspaceArchiveHelper.deleteAllSchemaSnapshots(jdbc, safeName);
    }

    @Override
    public void migrateDefaultSnapshotToPrimary(String safeName) {
        WorkspaceArchiveHelper.migrateDefaultSnapshotToPrimary(this, jdbc, safeName);
    }

    @Override
    public void exportWorkspaceZip(String safeName, OutputStream out) throws IOException {
        WorkspaceArchiveHelper.exportWorkspaceZip(jdbc, readConfigYaml(safeName), safeName, out);
    }

    @Override
    public boolean importWorkspaceZip(String safeName, InputStream zipStream) throws IOException {
        return WorkspaceArchiveHelper.importWorkspaceZip(this, safeName, zipStream);
    }

    @Override
    public Path resolveLocalWorkspaceDir(String safeName) {
        Path dir = mirrorSync.resolveMirrorDir(safeName);
        try {
            mirrorSync.syncWorkspaceToMirror(safeName, dir);
        } catch (Exception e) {
            log.warn("Could not sync workspace '{}' to local mirror: {}", safeName, e.getMessage());
        }
        return dir;
    }

    @Override
    public void seedExamplesIfEmpty(Path examplesRoot, ProjectConfigLoader loader) {
        WorkspaceArchiveHelper.seedExamplesIfEmpty(
                this, examplesRoot, legacyWorkspacesRoot, engineLabel, loader);
    }

    void upsertFileRow(String safeName, String normPath, String fileKind, String content) {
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
        if (!"SCHEMA_SNAPSHOT".equals(fileKind)) {
            mirrorSync.invalidate(safeName);
        }
    }

    private DialectId extractDialect(String yaml) {
        try {
            ProjectConfig cfg = configLoader.parseYaml(yaml);
            return cfg.getDialectId() != null ? cfg.getDialectId() : DialectId.GENERIC;
        } catch (Exception e) {
            return DialectId.GENERIC;
        }
    }

    static String normalizeRelPath(String rel) {
        if (rel == null || rel.isBlank()) throw new IllegalArgumentException("Empty file path");
        String cleaned = rel.replace('\\', '/').trim();
        while (cleaned.startsWith("/")) cleaned = cleaned.substring(1);
        if (cleaned.contains("..")) throw new IllegalArgumentException("Invalid relative file path: " + rel);
        return cleaned;
    }

    private static String classifyFileKind(String path) {
        if (path.startsWith(WorkspaceArchiveHelper.SNAPSHOT_PREFIX)) return "SCHEMA_SNAPSHOT";
        String lower = path.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".sql") || lower.endsWith(".ddl")) return "DDL";
        if (lower.endsWith(".csv")) return "CSV";
        return "OTHER";
    }
}
