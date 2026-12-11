package dev.sdg.server.storage;

import dev.sdg.core.config.ProjectConfigLoader;
import dev.sdg.core.schema.SchemaModel;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

/**
 * Storage Service Provider Interface (Repository Port) for SDG Studio workspaces, files,
 * optimistic locking versions, and immutable revision history.
 *
 * <p>Decouples project business logic from the persistence medium so SDG Server can run against
 * either local filesystem directories ({@link FilesystemWorkspaceStore}) or an enterprise metadata
 * database ({@link JdbcWorkspaceStore}: PostgreSQL, SQL Server, Oracle, DB2, MySQL, H2) without
 * changing any controllers or domain services.</p>
 */
public interface WorkspaceStore {

    /** Returns {@code "database"} or {@code "filesystem"} plus optional engine description. */
    String storageMode();

    /** Human-readable description of the backing store (e.g. {@code "PostgreSQL 17"} or {@code "Local Filesystem"}). */
    default String storageEngineLabel() {
        return storageMode();
    }

    /** Lists all workspace identifiers in deterministic sorted order. */
    List<String> listWorkspaceNames() throws IOException;

    boolean exists(String safeName);

    /** Returns the current optimistic-locking version number of the workspace (starts at 1). */
    int getVersion(String safeName);

    void createWorkspace(String safeName, String initialYaml) throws IOException;

    void deleteWorkspace(String safeName) throws IOException;

    /** Atomically renames a workspace across projects, files, revisions, memberships, and runs. */
    void renameWorkspace(String oldSafeName, String newSafeName, String updatedYaml, String actor) throws IOException;

    /** Copies all files and YAML of {@code sourceSafeName} into a brand-new workspace {@code targetSafeName}. */
    void cloneWorkspace(String sourceSafeName, String targetSafeName, String clonedYaml, String actor) throws IOException;

    String readConfigYaml(String safeName) throws IOException;

    /**
     * Persists updated YAML configuration, optionally enforcing optimistic locking against
     * {@code expectedVersion} (throwing {@link OptimisticLockException} on mismatch), and appends
     * an immutable revision record.
     *
     * @return the newly committed version number
     */
    int writeConfigYaml(
            String safeName,
            String yamlContent,
            Integer expectedVersion,
            String changeSummary,
            String actor
    ) throws IOException;

    default void writeConfigYaml(String safeName, String yamlContent) throws IOException {
        writeConfigYaml(safeName, yamlContent, null, "Updated configuration", "system");
    }

    /** Lists immutable revision summaries for a project (newest first, YAML omitted for speed). */
    List<ProjectRevision> listRevisions(String safeName);

    /** Retrieves a single revision including its full {@code configYaml} snapshot. */
    Optional<ProjectRevision> getRevision(String safeName, int revNo);

    /**
     * Restores a historical revision non-destructively by committing its YAML as a brand-new version.
     *
     * @return the newly created version number
     */
    int restoreRevision(String safeName, int targetRevNo, String actor) throws IOException;

    void writeFile(String safeName, String relativeFile, String content) throws IOException;

    Optional<String> readFile(String safeName, String relativeFile) throws IOException;

    boolean fileExists(String safeName, String relativeFile);

    void writeSchemaSnapshot(String safeName, String dataSourceId, SchemaModel model);

    Optional<SchemaModel> readSchemaSnapshot(String safeName, String dataSourceId);

    void deleteSchemaSnapshot(String safeName, String dataSourceId);

    void deleteAllSchemaSnapshots(String safeName);

    void migrateDefaultSnapshotToPrimary(String safeName);

    void exportWorkspaceZip(String safeName, OutputStream out) throws IOException;

    /**
     * Imports a ZIP archive into a new workspace with Zip-Slip, Zip-Bomb, and extension checks.
     *
     * @return {@code true} if the archive contained an {@code sdg-project.yaml} file.
     */
    boolean importWorkspaceZip(String safeName, InputStream zipStream) throws IOException;

    /**
     * Returns a local working directory containing the workspace's DDL &amp; seed files for
     * core parser/generator file operations.
     */
    Path resolveLocalWorkspaceDir(String safeName);

    /** Seeds bundled example workspaces if not already present. */
    void seedExamplesIfEmpty(Path examplesRoot, ProjectConfigLoader configLoader);
}
