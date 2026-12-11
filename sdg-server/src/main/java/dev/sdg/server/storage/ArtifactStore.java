package dev.sdg.server.storage;

import dev.sdg.server.ApiDtos;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Path;
import java.util.List;

/**
 * Storage Service Provider Interface for generated run output artifacts (SQL, CSV, JSON, Parquet)
 * and rollback manifests. Defaults to {@link FilesystemArtifactStore} (local disk or shared K8s PVC)
 * and keeps object-store backends (S3 / Azure Blob / GCS) pluggable without changing business logic.
 */
public interface ArtifactStore {

    Path allocateOutputDir(String safeWorkspace, String runId) throws IOException;

    Path resolveRunsDir(String safeWorkspace);

    Path resolveArtifact(Path runOutputDir, String relativeFile);

    void streamDirectoryZip(Path runOutputDir, OutputStream out) throws IOException;

    List<ApiDtos.ExportedFileInfo> collectFileDetails(Path runOutputDir) throws IOException;

    void deleteWorkspaceOutputs(String safeWorkspace);
}
