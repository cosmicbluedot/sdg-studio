package dev.sdg.server.storage;

import dev.sdg.server.ApiDtos;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Consumer;

/**
 * Storage Service Provider Interface (Repository Port) for run metadata, rollback manifests,
 * and generated output artifacts.
 */
public interface RunStore {

    void register(RunRecord record);

    void persist(RunRecord record);

    Optional<RunRecord> findById(String runId);

    List<RunRecord> findAll(String workspaceFilter);

    default List<RunRecord> findPage(String workspaceFilter, int offset, int limit) {
        if (limit <= 0) {
            return List.of();
        }
        int safeOffset = Math.max(0, offset);
        List<RunRecord> all = findAll(workspaceFilter);
        if (safeOffset >= all.size()) {
            return List.of();
        }
        return List.copyOf(all.subList(safeOffset, Math.min(all.size(), safeOffset + limit)));
    }

    default int countRuns(String workspaceFilter) {
        return findAll(workspaceFilter).size();
    }

    default Map<String, Integer> countRunsByWorkspace() {
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (RunRecord r : findAll(null)) {
            if (r.workspace() != null) {
                counts.merge(r.workspace(), 1, Integer::sum);
            }
        }
        return counts;
    }

    void deleteForWorkspace(String workspaceName);

    Path allocateOutputDir(String safeWorkspace, String runId) throws IOException;

    Path resolveRunsDir(String safeWorkspace);

    Path resolveArtifact(String runId, String relativeFile);

    default ArtifactStore.ArtifactMetadata statArtifact(String runId, String relativeFile) throws IOException {
        try (ArtifactStore.ArtifactStream s = openArtifact(runId, relativeFile)) {
            return new ArtifactStore.ArtifactMetadata(s.filename(), s.totalLength());
        }
    }

    default ArtifactStore.ArtifactStream openArtifact(String runId, String relativeFile) throws IOException {
        Path file = resolveArtifact(runId, relativeFile);
        return new ArtifactStore.ArtifactStream(
                Objects.requireNonNull(file.getFileName()).toString(),
                java.nio.file.Files.size(file),
                java.nio.file.Files.newInputStream(file)
        );
    }

    default ArtifactStore.ArtifactStream openArtifactRange(
            String runId,
            String relativeFile,
            long startInclusive,
            long endInclusive
    ) throws IOException {
        ArtifactStore.validateByteRange(startInclusive, endInclusive);
        Path file = resolveArtifact(runId, relativeFile);
        return ArtifactStore.openLocalArtifactRange(file, startInclusive, endInclusive);
    }

    default void publishRunArtifacts(RunRecord record) throws IOException {}

    void streamRunZip(String runId, OutputStream out) throws IOException;

    List<ApiDtos.ExportedFileInfo> collectFileDetails(Path outputDir) throws IOException;

    default void touchHeartbeat(String runId, long rowsEmitted) {}

    default int reclaimStaleRuns(Instant staleBefore) { return 0; }

    default void markCancelling(String runId) {}

    default boolean isCancelledExternally(String runId) { return false; }

    default int countActiveRuns(String projectNameOrNull) {
        int count = 0;
        for (RunRecord r : findAll(projectNameOrNull)) {
            if (!r.isTerminal() && !"APPROVAL_PENDING".equals(r.status())) {
                count++;
            }
        }
        return count;
    }

    default Map<String, Integer> countActiveRunsByWorkspace() {
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (RunRecord r : findAll(null)) {
            if (r.workspace() != null && !r.isTerminal() && !"APPROVAL_PENDING".equals(r.status())) {
                counts.merge(r.workspace(), 1, Integer::sum);
            }
        }
        return counts;
    }

    default List<RunRecord> findPendingApprovals(String projectFilter) {
        return findAll(projectFilter).stream()
                .filter(r -> "APPROVAL_PENDING".equals(r.status()))
                .toList();
    }

    default boolean tryTransitionStatus(
            String runId,
            String expectedStatus,
            String targetStatus,
            Consumer<RunRecord> mutator
    ) {
        Optional<RunRecord> found = findById(runId);
        if (found.isEmpty()) return false;
        RunRecord rec = found.get();
        synchronized (rec) {
            if (!expectedStatus.equals(rec.status())) {
                return false;
            }
            if (mutator != null) {
                mutator.accept(rec);
            }
            rec.setStatus(targetStatus);
            persist(rec);
            return true;
        }
    }

    default int expirePendingApprovals(Instant createdBefore) { return 0; }

    default List<RunRecord> findTerminalRunsForRetention(String projectFilter) {
        return findAll(projectFilter).stream()
                .filter(r -> r.isTerminal() && !r.artifactsExpired())
                .toList();
    }

    default void markArtifactsExpired(String runId) {
        findById(runId).ifPresent(r -> {
            r.setArtifactsExpired(true);
            persist(r);
        });
    }
}
