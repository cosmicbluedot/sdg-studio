package dev.sdg.server.storage;

import dev.sdg.core.generator.QualityReport;
import dev.sdg.exporters.ExportFormat;
import dev.sdg.server.ApiDtos;
import dev.sdg.server.SdgProperties;
import dev.sdg.server.WorkspaceService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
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
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Default local-filesystem implementation of {@link RunStore}, storing {@code .sdg-run-meta.json}
 * alongside generated run artifacts under {@code output/<workspace>/<runId>/} and manifests under {@code runs/}.
 */
@Component
public class FilesystemRunStore implements RunStore {

    private static final Logger log = LoggerFactory.getLogger(FilesystemRunStore.class);
    private static final String RUN_META_FILE = ".sdg-run-meta.json";

    private final Path outputRoot;
    private final Path runsRoot;
    private final Map<String, RunRecord> runs = new ConcurrentHashMap<>();
    private final JsonMapper metaMapper = JsonMapper.builder()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
            .build();

    private record PersistedRunMetadata(
            String runId,
            String workspace,
            String status,
            Instant startedAt,
            Instant finishedAt,
            List<ExportFormat> formats,
            long rowsEmitted,
            Map<String, String> manifestsByDataSource,
            QualityReport qualityReport,
            Map<String, Long> postLoadCounts,
            ApiDtos.CopyMaskAudit copyMaskAudit,
            String error
    ) {}

    public FilesystemRunStore(SdgProperties props) throws IOException {
        this.outputRoot = Path.of(props.outputDir()).toAbsolutePath().normalize();
        this.runsRoot = Path.of(props.runsDir()).toAbsolutePath().normalize();
        Files.createDirectories(this.outputRoot);
        Files.createDirectories(this.runsRoot);
        loadPersistedRuns();
    }

    @Override
    public void register(RunRecord record) {
        runs.put(record.runId(), record);
    }

    @Override
    public void persist(RunRecord record) {
        runs.put(record.runId(), record);
        try {
            Map<String, String> manifestStrings = new LinkedHashMap<>();
            record.manifestsByDataSource().forEach((k, p) -> manifestStrings.put(k, p.toAbsolutePath().toString()));
            PersistedRunMetadata meta = new PersistedRunMetadata(
                    record.runId(),
                    record.workspace(),
                    record.status(),
                    record.startedAt(),
                    record.finishedAt(),
                    record.formats(),
                    record.rowsEmitted().get(),
                    manifestStrings,
                    record.qualityReport(),
                    record.postLoadCounts(),
                    record.copyMaskAudit(),
                    record.error()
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
                .sorted(Comparator.comparing(RunRecord::startedAt).reversed())
                .toList();
    }

    @Override
    public void deleteForWorkspace(String workspaceName) {
        if (workspaceName == null) return;
        runs.entrySet().removeIf(e -> workspaceName.equalsIgnoreCase(e.getValue().workspace()));
        try {
            String safeWs = WorkspaceService.sanitizeWorkspaceName(workspaceName);
            Path wsOut = outputRoot.resolve(safeWs).normalize();
            if (wsOut.startsWith(outputRoot) && Files.isDirectory(wsOut)) {
                try (Stream<Path> walk = Files.walk(wsOut)) {
                    for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
                        Files.deleteIfExists(p);
                    }
                }
            }
        } catch (Exception ignored) {}
    }

    @Override
    public Path allocateOutputDir(String safeWorkspace, String runId) throws IOException {
        Path runOutDir = outputRoot.resolve(safeWorkspace).resolve(runId).normalize();
        if (!runOutDir.startsWith(outputRoot)) {
            throw new IllegalArgumentException("Invalid run output directory");
        }
        Files.createDirectories(runOutDir);
        return runOutDir;
    }

    @Override
    public Path resolveRunsDir(String safeWorkspace) {
        Path dir = runsRoot.resolve(safeWorkspace).normalize();
        if (!dir.startsWith(runsRoot)) {
            throw new IllegalArgumentException("Invalid runs directory");
        }
        return dir;
    }

    @Override
    public Path resolveArtifact(String runId, String relativeFile) {
        RunRecord record = runs.get(runId);
        if (record == null) throw new NoSuchElementException("Run not found: " + runId);
        Path target = record.outputDir().resolve(relativeFile).normalize();
        if (!target.startsWith(record.outputDir()) || !Files.isRegularFile(target)) {
            throw new NoSuchElementException("Artifact not found: " + relativeFile);
        }
        return target;
    }

    @Override
    public void streamRunZip(String runId, OutputStream out) throws IOException {
        RunRecord record = runs.get(runId);
        if (record == null) throw new NoSuchElementException("Run not found: " + runId);
        try (ZipOutputStream zos = new ZipOutputStream(out);
             Stream<Path> walk = Files.walk(record.outputDir())) {
            for (Path file : walk.filter(Files::isRegularFile)
                    .filter(p -> !p.getFileName().toString().startsWith("."))
                    .sorted().toList()) {
                String rel = record.outputDir().relativize(file).toString().replace('\\', '/');
                zos.putNextEntry(new ZipEntry(rel));
                Files.copy(file, zos);
                zos.closeEntry();
            }
        }
    }

    @Override
    public List<ApiDtos.ExportedFileInfo> collectFileDetails(Path root) throws IOException {
        try (Stream<Path> walk = Files.walk(root)) {
            List<ApiDtos.ExportedFileInfo> out = new ArrayList<>();
            for (Path p : walk.filter(Files::isRegularFile)
                    .filter(f -> !f.getFileName().toString().startsWith("."))
                    .sorted().toList()) {
                String rel = root.relativize(p).toString().replace('\\', '/');
                out.add(new ApiDtos.ExportedFileInfo(rel, categorize(rel), Files.size(p)));
            }
            return List.copyOf(out);
        }
    }

    private void loadPersistedRuns() {
        int loaded = 0;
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
                            st.setStatus(meta.status() != null ? meta.status() : "COMPLETED");
                            st.setFinishedAt(meta.finishedAt());
                            st.rowsEmitted().set(meta.rowsEmitted());
                            st.setQualityReport(meta.qualityReport());
                            st.setPostLoadCounts(meta.postLoadCounts() != null ? meta.postLoadCounts() : Map.of());
                            st.setCopyMaskAudit(meta.copyMaskAudit());
                            st.setError(meta.error());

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

    private static String categorize(String rel) {
        String lower = rel.toLowerCase(Locale.ROOT);
        if (lower.startsWith("quality-report")) return "REPORT";
        if (lower.endsWith(".sql")) return "SQL";
        if (lower.endsWith(".csv")) return "CSV";
        if (lower.endsWith(".ndjson")) return "NDJSON";
        if (lower.endsWith(".json")) return "JSON";
        if (lower.endsWith(".parquet")) return "PARQUET";
        return "OTHER";
    }
}
