package dev.sdg.server.storage;

import dev.sdg.server.ApiDtos;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

/**
 * Storage Service Provider Interface (Repository Port) for run metadata, rollback manifests,
 * and generated output artifacts.
 */
public interface RunStore {

    void register(RunRecord record);

    void persist(RunRecord record);

    Optional<RunRecord> findById(String runId);

    List<RunRecord> findAll(String workspaceFilter);

    void deleteForWorkspace(String workspaceName);

    Path allocateOutputDir(String safeWorkspace, String runId) throws IOException;

    Path resolveRunsDir(String safeWorkspace);

    Path resolveArtifact(String runId, String relativeFile);

    void streamRunZip(String runId, OutputStream out) throws IOException;

    List<ApiDtos.ExportedFileInfo> collectFileDetails(Path outputDir) throws IOException;
}
