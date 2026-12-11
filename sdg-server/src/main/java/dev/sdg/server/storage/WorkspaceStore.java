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
 * Storage Service Provider Interface (Repository Port) for SDG Studio workspaces.
 *
 * <p>Decouples project business logic from the persistence medium so SDG Server can run against
 * either local filesystem directories ({@link FilesystemWorkspaceStore}) or an enterprise metadata
 * database (PostgreSQL, SQL Server, Oracle, DB2, MySQL, H2) without changing any controllers or
 * domain services.</p>
 */
public interface WorkspaceStore {

    /** Lists all workspace identifiers in deterministic sorted order. */
    List<String> listWorkspaceNames() throws IOException;

    boolean exists(String safeName);

    void createWorkspace(String safeName, String initialYaml) throws IOException;

    void deleteWorkspace(String safeName) throws IOException;

    String readConfigYaml(String safeName) throws IOException;

    void writeConfigYaml(String safeName, String yamlContent) throws IOException;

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
     * Imports a ZIP archive into a new workspace directory with Zip-Slip, Zip-Bomb, and extension checks.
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
