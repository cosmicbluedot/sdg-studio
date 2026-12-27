package dev.sdg.server.storage;

import dev.sdg.server.ApiDtos;
import dev.sdg.server.SdgProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Local-disk or shared-volume (NFS / PVC) implementation of {@link ArtifactStore}.
 */
public class FilesystemArtifactStore implements ArtifactStore {

    private static final Logger log = LoggerFactory.getLogger(FilesystemArtifactStore.class);

    private final Path outputRoot;
    private final Path runsRoot;

    public FilesystemArtifactStore(SdgProperties props) throws IOException {
        this.outputRoot = Path.of(props.outputDir()).toAbsolutePath().normalize();
        this.runsRoot = Path.of(props.runsDir()).toAbsolutePath().normalize();
        Files.createDirectories(this.outputRoot);
        Files.createDirectories(this.runsRoot);
    }

    public Path outputRoot() { return outputRoot; }
    public Path runsRoot() { return runsRoot; }

    @Override
    public String backendLabel() {
        return "Local Filesystem (" + outputRoot + ")";
    }

    @Override
    public boolean isHealthy() {
        return Files.isWritable(outputRoot) && Files.isWritable(runsRoot);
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
    public Path resolveArtifact(Path runOutputDir, String relativeFile) {
        if (runOutputDir == null || relativeFile == null || relativeFile.isBlank()) {
            throw new NoSuchElementException("Artifact not found: " + relativeFile);
        }
        if (relativeFile.indexOf('\0') >= 0 || relativeFile.indexOf('\\') >= 0) {
            throw new NoSuchElementException("Artifact not found: " + relativeFile);
        }
        String cleaned = relativeFile.trim();
        while (cleaned.startsWith("/")) {
            cleaned = cleaned.substring(1);
        }
        if (cleaned.isEmpty()) {
            throw new NoSuchElementException("Artifact not found: " + relativeFile);
        }
        for (String seg : cleaned.split("/", -1)) {
            if (seg.isEmpty() || ".".equals(seg) || "..".equals(seg)) {
                throw new NoSuchElementException("Artifact not found: " + relativeFile);
            }
        }
        try {
            Path realRoot = runOutputDir.toRealPath();
            Path candidate = realRoot.resolve(cleaned).normalize();
            if (!candidate.startsWith(realRoot) || !Files.exists(candidate)) {
                throw new NoSuchElementException("Artifact not found: " + relativeFile);
            }
            Path realTarget = candidate.toRealPath();
            if (!realTarget.startsWith(realRoot) || !Files.isRegularFile(realTarget)) {
                throw new NoSuchElementException("Artifact not found: " + relativeFile);
            }
            return realTarget;
        } catch (IOException ex) {
            throw new NoSuchElementException("Artifact not found: " + relativeFile);
        }
    }

    @Override
    public ArtifactMetadata statArtifact(
            String safeWorkspace,
            String runId,
            Path runOutputDir,
            String relativeFile
    ) throws IOException {
        Path file = resolveArtifact(runOutputDir, relativeFile);
        return new ArtifactMetadata(Objects.requireNonNull(file.getFileName()).toString(), Files.size(file));
    }

    @Override
    public ArtifactStream openArtifactRange(
            String safeWorkspace,
            String runId,
            Path runOutputDir,
            String relativeFile,
            long startInclusive,
            long endInclusive
    ) throws IOException {
        ArtifactStore.validateByteRange(startInclusive, endInclusive);
        Path file = resolveArtifact(runOutputDir, relativeFile);
        return ArtifactStore.openLocalArtifactRange(file, startInclusive, endInclusive);
    }

    @Override
    public void streamDirectoryZip(Path runOutputDir, OutputStream out) throws IOException {
        if (runOutputDir == null || !Files.isDirectory(runOutputDir)) {
            throw new NoSuchElementException("Run output directory not found");
        }
        try (ZipOutputStream zos = new ZipOutputStream(out);
             Stream<Path> walk = Files.walk(runOutputDir)) {
            for (Path file : walk.filter(Files::isRegularFile)
                    .filter(p -> !Objects.requireNonNull(p.getFileName()).toString().startsWith("."))
                    .sorted().toList()) {
                String rel = runOutputDir.relativize(file).toString().replace('\\', '/');
                zos.putNextEntry(new ZipEntry(rel));
                Files.copy(file, zos);
                zos.closeEntry();
            }
        }
    }

    @Override
    public List<ApiDtos.ExportedFileInfo> collectFileDetails(Path runOutputDir) throws IOException {
        if (runOutputDir == null || !Files.isDirectory(runOutputDir)) {
            return List.of();
        }
        try (Stream<Path> walk = Files.walk(runOutputDir)) {
            List<ApiDtos.ExportedFileInfo> out = new ArrayList<>();
            for (Path p : walk.filter(Files::isRegularFile)
                    .filter(f -> !Objects.requireNonNull(f.getFileName()).toString().startsWith("."))
                    .sorted().toList()) {
                String rel = runOutputDir.relativize(p).toString().replace('\\', '/');
                out.add(new ApiDtos.ExportedFileInfo(rel, ArtifactStore.categorize(rel), Files.size(p)));
            }
            return List.copyOf(out);
        }
    }

    @Override
    public void deleteWorkspaceOutputs(String safeWorkspace) {
        try {
            Path wsOut = outputRoot.resolve(safeWorkspace).normalize();
            if (wsOut.startsWith(outputRoot) && Files.isDirectory(wsOut)) {
                try (Stream<Path> walk = Files.walk(wsOut)) {
                    for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
                        Files.deleteIfExists(p);
                    }
                }
            }
        } catch (IOException | RuntimeException e) {
            log.debug("Could not delete workspace outputs for '{}': {}", safeWorkspace, e.getMessage());
        }
    }

    @Override
    public DeletedArtifactsResult deleteRunArtifacts(
            String safeWorkspace,
            String runId,
            Path runOutputDir
    ) throws IOException {
        Path dir = runOutputDir != null
                ? runOutputDir.toAbsolutePath().normalize()
                : outputRoot.resolve(safeWorkspace).resolve(runId).normalize();
        if (!dir.startsWith(outputRoot) || !Files.isDirectory(dir)) {
            return new DeletedArtifactsResult(0, 0L);
        }
        int filesDeleted = 0;
        long bytesReclaimed = 0L;
        List<Path> paths;
        try (Stream<Path> walk = Files.walk(dir)) {
            paths = walk.sorted(Comparator.reverseOrder()).toList();
        }
        for (Path p : paths) {
            if (p.equals(dir)) continue;
            Path fn = p.getFileName();
            if (fn != null && fn.toString().startsWith(".")) {
                continue;
            }
            if (Files.isRegularFile(p)) {
                long sz = Files.size(p);
                if (Files.deleteIfExists(p)) {
                    filesDeleted++;
                    bytesReclaimed += sz;
                }
            } else if (Files.isDirectory(p)) {
                try (Stream<Path> children = Files.list(p)) {
                    if (children.findFirst().isEmpty()) {
                        Files.deleteIfExists(p);
                    }
                }
            }
        }
        return new DeletedArtifactsResult(filesDeleted, bytesReclaimed);
    }
}
