package dev.sdg.server.storage;

import dev.sdg.server.ApiDtos;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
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

    default ArtifactStore.ArtifactStream openArtifact(String runId, String relativeFile) throws IOException {
        Path file = resolveArtifact(runId, relativeFile);
        return new ArtifactStore.ArtifactStream(
                Objects.requireNonNull(file.getFileName()).toString(),
                java.nio.file.Files.size(file),
                java.nio.file.Files.newInputStream(file)
        );
    }

    default void publishRunArtifacts(RunRecord record) throws IOException {}

    void streamRunZip(String runId, OutputStream out) throws IOException;

    List<ApiDtos.ExportedFileInfo> collectFileDetails(Path outputDir) throws IOException;

    default void touchHeartbeat(String runId, long rowsEmitted) {}

    default int reclaimStaleRuns(Instant staleBefore) { return 0; }

    default void markCancelling(String runId) {}

    default boolean isCancelledExternally(String runId) { return false; }
}
