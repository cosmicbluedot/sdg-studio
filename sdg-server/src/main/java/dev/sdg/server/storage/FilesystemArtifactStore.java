package dev.sdg.server.storage;

import dev.sdg.server.ApiDtos;
import dev.sdg.server.SdgProperties;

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
        Path normRoot = runOutputDir.toAbsolutePath().normalize();
        Path target = normRoot.resolve(relativeFile).normalize();
        if (!target.startsWith(normRoot) || !Files.isRegularFile(target)) {
            throw new NoSuchElementException("Artifact not found: " + relativeFile);
        }
        return target;
    }

    @Override
    public void streamDirectoryZip(Path runOutputDir, OutputStream out) throws IOException {
        if (!Files.isDirectory(runOutputDir)) {
            throw new NoSuchElementException("Run output directory not found");
        }
        try (ZipOutputStream zos = new ZipOutputStream(out);
             Stream<Path> walk = Files.walk(runOutputDir)) {
            for (Path file : walk.filter(Files::isRegularFile)
                    .filter(p -> !p.getFileName().toString().startsWith("."))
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
                    .filter(f -> !f.getFileName().toString().startsWith("."))
                    .sorted().toList()) {
                String rel = runOutputDir.relativize(p).toString().replace('\\', '/');
                out.add(new ApiDtos.ExportedFileInfo(rel, categorize(rel), Files.size(p)));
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
        } catch (Exception ignored) {}
    }

    private static String categorize(String rel) {
        String lower = rel.toLowerCase(Locale.ROOT);
        if (lower.startsWith("quality-report")) return "REPORT";
        if (lower.startsWith("bulk-loaders/") || lower.endsWith(".ctl") || lower.endsWith(".sh")) return "BULK_SCRIPT";
        if (lower.endsWith(".sql")) return "SQL";
        if (lower.endsWith(".csv")) return "CSV";
        if (lower.endsWith(".ndjson")) return "NDJSON";
        if (lower.endsWith(".json")) return "JSON";
        if (lower.endsWith(".parquet")) return "PARQUET";
        return "OTHER";
    }
}
