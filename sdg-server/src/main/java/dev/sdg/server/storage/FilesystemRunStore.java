package dev.sdg.server.storage;

import dev.sdg.core.generator.QualityReport;
import dev.sdg.exporters.BulkLoadReport;
import dev.sdg.exporters.ExportFormat;
import dev.sdg.server.ApiDtos;
import dev.sdg.server.WorkspaceService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.stream.Stream;

/**
 * Local-filesystem implementation of {@link RunStore}, storing {@code .sdg-run-meta.json}
 * alongside generated run artifacts managed by {@link ArtifactStore}.
 */
public class FilesystemRunStore implements RunStore {

    private static final Logger log = LoggerFactory.getLogger(FilesystemRunStore.class);
    private static final String RUN_META_FILE = ".sdg-run-meta.json";

    private final FilesystemArtifactStore localStore;
    private final ArtifactStore artifactStore;
    private final Map<String, RunRecord> runs = new ConcurrentHashMap<>();
    private final JsonMapper metaMapper = JsonMapper.builder()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
            .build();

    private record PersistedRunMetadata(
            String runId,
            String workspace,
            String triggeredBy,
            String status,
            Instant startedAt,
            Instant finishedAt,
            List<ExportFormat> formats,
            long rowsEmitted,
            Map<String, String> manifestsByDataSource,
            QualityReport qualityReport,
            Map<String, Long> postLoadCounts,
            ApiDtos.CopyMaskAudit copyMaskAudit,
            BulkLoadReport bulkLoadReport,
            String error,
            boolean approvalRequired,
            String approvalReason,
            String requestedByUserId,
            String approvedBy,
            Instant approvedAt,
            String rejectionReason,
            String deferredRequestJson,
            boolean artifactsExpired
    ) {}

    public FilesystemRunStore(FilesystemArtifactStore artifactStore) {
        this(artifactStore, artifactStore);
    }

    public FilesystemRunStore(FilesystemArtifactStore localStore, ArtifactStore artifactStore) {
        this.localStore = localStore;
        this.artifactStore = artifactStore;
        loadPersistedRuns();
    }

    @Override
    public void register(RunRecord record) {
        persist(record);
    }

    @Override
    public void persist(RunRecord record) {
        runs.put(record.runId(), record);
        if (record.outputDir() == null) {
            return;
        }
        try {
            Files.createDirectories(record.outputDir());
            Map<String, String> manifestStrings = new LinkedHashMap<>();
            record.manifestsByDataSource().forEach((k, p) -> manifestStrings.put(k, p.toAbsolutePath().toString()));
            PersistedRunMetadata meta = new PersistedRunMetadata(
                    record.runId(),
                    record.workspace(),
                    record.triggeredBy(),
                    record.status(),
                    record.startedAt(),
                    record.finishedAt(),
                    record.formats(),
                    record.rowsEmitted().get(),
                    manifestStrings,
                    record.qualityReport(),
                    record.postLoadCounts(),
                    record.copyMaskAudit(),
                    record.bulkLoadReport(),
                    record.error(),
                    record.approvalRequired(),
                    record.approvalReason(),
                    record.requestedByUserId(),
                    record.approvedBy(),
                    record.approvedAt(),
                    record.rejectionReason(),
                    record.deferredRequestJson(),
                    record.artifactsExpired()
            );
            String json = metaMapper.writerWithDefaultPrettyPrinter().writeValueAsString(meta);
            Files.writeString(record.outputDir().resolve(RUN_META_FILE), json, StandardCharsets.UTF_8);
        } catch (Exception e) {
            log.warn("Could not persist run metadata for {}: {}", record.runId(), e.getMessage());
        }
    }

    @Override
    public Optional<RunRecord> findById(String runId) {
        return Optional.ofNullable(runs.get(runId));
    }

    @Override
    public List<RunRecord> findAll(String workspaceFilter) {
        return runs.values().stream()
                .filter(r -> workspaceFilter == null || workspaceFilter.isBlank()
                        || r.workspace().equalsIgnoreCase(workspaceFilter))
                .sorted(Comparator.comparing(RunRecord::startedAt).thenComparing(RunRecord::runId).reversed())
                .toList();
    }

    @Override
    public List<RunRecord> findPage(String workspaceFilter, int offset, int limit) {
        if (limit <= 0) return List.of();
        int safeOffset = Math.max(0, offset);
        return runs.values().stream()
                .filter(r -> workspaceFilter == null || workspaceFilter.isBlank()
                        || r.workspace().equalsIgnoreCase(workspaceFilter))
                .sorted(Comparator.comparing(RunRecord::startedAt).thenComparing(RunRecord::runId).reversed())
                .skip(safeOffset)
                .limit(limit)
                .toList();
    }

    @Override
    public int countRuns(String workspaceFilter) {
        if (workspaceFilter == null || workspaceFilter.isBlank()) {
            return runs.size();
        }
        int count = 0;
        for (RunRecord r : runs.values()) {
            if (r.workspace().equalsIgnoreCase(workspaceFilter)) {
                count++;
            }
        }
        return count;
    }

    @Override
    public Map<String, Integer> countRunsByWorkspace() {
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (RunRecord r : runs.values()) {
            if (r.workspace() != null) {
                counts.merge(r.workspace(), 1, Integer::sum);
            }
        }
        return counts;
    }

    @Override
    public void deleteForWorkspace(String workspaceName) {
        if (workspaceName == null) return;
        runs.entrySet().removeIf(e -> workspaceName.equalsIgnoreCase(e.getValue().workspace()));
        String safeWs = WorkspaceService.sanitizeWorkspaceName(workspaceName);
        artifactStore.deleteWorkspaceOutputs(safeWs);
    }

    @Override
    public Path allocateOutputDir(String safeWorkspace, String runId) throws IOException {
        return artifactStore.allocateOutputDir(safeWorkspace, runId);
    }

    @Override
    public Path resolveRunsDir(String safeWorkspace) {
        return artifactStore.resolveRunsDir(safeWorkspace);
    }

    @Override
    public Path resolveArtifact(String runId, String relativeFile) {
        RunRecord record = runs.get(runId);
        if (record == null) throw new NoSuchElementException("Run not found: " + runId);
        return artifactStore.resolveArtifact(record.outputDir(), relativeFile);
    }

    @Override
    public ArtifactStore.ArtifactMetadata statArtifact(String runId, String relativeFile) throws IOException {
        Path file = resolveArtifact(runId, relativeFile);
        return new ArtifactStore.ArtifactMetadata(Objects.requireNonNull(file.getFileName()).toString(), Files.size(file));
    }

    @Override
    public ArtifactStore.ArtifactStream openArtifact(String runId, String relativeFile) throws IOException {
        RunRecord record = runs.get(runId);
        if (record == null) throw new NoSuchElementException("Run not found: " + runId);
        return artifactStore.openArtifact(
                WorkspaceService.sanitizeWorkspaceName(record.workspace()),
                record.runId(),
                record.outputDir(),
                relativeFile
        );
    }

    @Override
    public ArtifactStore.ArtifactStream openArtifactRange(
            String runId,
            String relativeFile,
            long startInclusive,
            long endInclusive
    ) throws IOException {
        ArtifactStore.validateByteRange(startInclusive, endInclusive);
        RunRecord record = runs.get(runId);
        if (record == null) throw new NoSuchElementException("Run not found: " + runId);
        return artifactStore.openArtifactRange(
                WorkspaceService.sanitizeWorkspaceName(record.workspace()),
                record.runId(),
                record.outputDir(),
                relativeFile,
                startInclusive,
                endInclusive
        );
    }

    @Override
    public void publishRunArtifacts(RunRecord record) throws IOException {
        if (record == null) return;
        artifactStore.publishRunArtifacts(
                WorkspaceService.sanitizeWorkspaceName(record.workspace()),
                record.runId(),
                record.outputDir()
        );
    }

    @Override
    public void streamRunZip(String runId, OutputStream out) throws IOException {
        RunRecord record = runs.get(runId);
        if (record == null) throw new NoSuchElementException("Run not found: " + runId);
        artifactStore.streamRunZip(
                WorkspaceService.sanitizeWorkspaceName(record.workspace()),
                record.runId(),
                record.outputDir(),
                out
        );
    }

    @Override
    public List<ApiDtos.ExportedFileInfo> collectFileDetails(Path root) throws IOException {
        return artifactStore.collectFileDetails(root);
    }

    @Override
    public void markCancelling(String runId) {
        RunRecord r = runs.get(runId);
        if (r == null) return;
        synchronized (r) {
            if ("PENDING".equals(r.status()) || "APPROVAL_PENDING".equals(r.status())) {
                r.setStatus("CANCELLED");
                r.setFinishedAt(Instant.now());
                persist(r);
            } else if ("RUNNING".equals(r.status())) {
                r.setStatus("CANCELLING");
            }
        }
    }

    @Override
    public boolean tryTransitionStatus(
            String runId, String expectedStatus, String targetStatus, Consumer<RunRecord> mutator
    ) {
        RunRecord r = runs.get(runId);
        if (r == null) return false;
        synchronized (r) {
            if (!expectedStatus.equals(r.status())) {
                return false;
            }
            if (mutator != null) {
                mutator.accept(r);
            }
            r.setStatus(targetStatus);
            persist(r);
            return true;
        }
    }

    @Override
    public int expirePendingApprovals(Instant createdBefore) {
        int expired = 0;
        Instant now = Instant.now();
        for (RunRecord r : runs.values()) {
            if ("APPROVAL_PENDING".equals(r.status()) && r.startedAt().isBefore(createdBefore)) {
                synchronized (r) {
                    if ("APPROVAL_PENDING".equals(r.status()) && r.startedAt().isBefore(createdBefore)) {
                        r.setStatus("REJECTED");
                        r.setFinishedAt(now);
                        r.setRejectionReason("Approval request expired (TTL exceeded)");
                        persist(r);
                        expired++;
                    }
                }
            }
        }
        return expired;
    }

    @Override
    public List<RunRecord> findTerminalRunsForRetention(String projectFilter) {
        return runs.values().stream()
                .filter(r -> projectFilter == null || projectFilter.isBlank()
                        || r.workspace().equalsIgnoreCase(projectFilter))
                .filter(r -> r.isTerminal() && !r.artifactsExpired())
                .sorted(Comparator.comparing(RunRecord::startedAt).thenComparing(RunRecord::runId))
                .toList();
    }

    private void loadPersistedRuns() {
        int loaded = 0;
        Path outputRoot = localStore.outputRoot();
        try (Stream<Path> wsDirs = Files.list(outputRoot)) {
            for (Path wsDir : wsDirs.filter(Files::isDirectory).toList()) {
                try (Stream<Path> runDirs = Files.list(wsDir)) {
                    for (Path runDir : runDirs.filter(Files::isDirectory).toList()) {
                        Path metaFile = runDir.resolve(RUN_META_FILE);
                        if (!Files.isRegularFile(metaFile)) continue;
                        try {
                            PersistedRunMetadata meta = metaMapper.readValue(
                                    Files.readString(metaFile, StandardCharsets.UTF_8),
                                    PersistedRunMetadata.class
                            );
                            if (meta == null || meta.runId() == null || meta.workspace() == null) continue;
                            RunRecord st = new RunRecord(
                                    meta.runId(),
                                    meta.workspace(),
                                    meta.formats() != null ? meta.formats() : List.of(ExportFormat.SQL),
                                    runDir,
                                    meta.startedAt() != null ? meta.startedAt() : Instant.now()
                            );
                            String loadedStatus = meta.status() != null ? meta.status() : "COMPLETED";
                            if ("RUNNING".equals(loadedStatus) || "PENDING".equals(loadedStatus)
                                    || "CANCELLING".equals(loadedStatus)) {
                                loadedStatus = "INTERRUPTED";
                            }
                            st.setTriggeredBy(meta.triggeredBy());
                            st.setStatus(loadedStatus);
                            st.setFinishedAt(meta.finishedAt());
                            st.rowsEmitted().set(meta.rowsEmitted());
                            st.setQualityReport(meta.qualityReport());
                            st.setPostLoadCounts(meta.postLoadCounts() != null ? meta.postLoadCounts() : Map.of());
                            st.setCopyMaskAudit(meta.copyMaskAudit());
                            st.setBulkLoadReport(meta.bulkLoadReport());
                            st.setError(meta.error());
                            st.setApprovalRequired(meta.approvalRequired());
                            st.setApprovalReason(meta.approvalReason());
                            st.setRequestedByUserId(meta.requestedByUserId());
                            st.setApprovedBy(meta.approvedBy());
                            st.setApprovedAt(meta.approvedAt());
                            st.setRejectionReason(meta.rejectionReason());
                            st.setDeferredRequestJson(meta.deferredRequestJson());
                            st.setArtifactsExpired(meta.artifactsExpired());

                            Map<String, Path> manifests = new LinkedHashMap<>();
                            if (meta.manifestsByDataSource() != null) {
                                meta.manifestsByDataSource().forEach((dsId, pathStr) -> {
                                    Path mp = Path.of(pathStr);
                                    if (Files.isRegularFile(mp)) manifests.put(dsId, mp);
                                });
                            }
                            st.setManifestsByDataSource(manifests);

                            List<ApiDtos.ExportedFileInfo> details = collectFileDetails(runDir);
                            st.setFileDetails(details);
                            st.setExportedFiles(details.stream().map(ApiDtos.ExportedFileInfo::path).toList());
                            runs.put(st.runId(), st);
                            loaded++;
                        } catch (Exception e) {
                            log.warn("Skipping unreadable run metadata {}: {}", metaFile, e.getMessage());
                        }
                    }
                }
            }
        } catch (IOException e) {
            log.warn("Could not scan persisted runs in {}: {}", outputRoot, e.getMessage());
        }
        if (loaded > 0) {
            log.info("Restored {} persisted generation run(s) from {}", loaded, outputRoot);
        }
    }
}
