package dev.sdg.server.storage;

import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.ProjectConfigLoader;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.schema.TableDef;
import dev.sdg.server.SdgProperties;
import dev.sdg.server.WorkspaceService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.*;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/**
 * Local-filesystem implementation of {@link WorkspaceStore}, persisting Git-friendly
 * {@code workspaces/<name>/sdg-project.yaml}, DDLs, lookup CSVs, {@code .sdg-schemas/} snapshots,
 * and {@code .sdg-revisions/} immutable version history.
 */
public class FilesystemWorkspaceStore implements WorkspaceStore {

    private static final Logger log = LoggerFactory.getLogger(FilesystemWorkspaceStore.class);
    private static final String PROJECT_YAML = "sdg-project.yaml";
    private static final String SNAPSHOT_DIR = ".sdg-schemas";
    private static final String REVISIONS_DIR = ".sdg-revisions";
    private static final int MAX_ZIP_ENTRIES = 500;
    private static final long MAX_ZIP_UNCOMPRESSED_BYTES = 50L * 1024 * 1024;
    private static final Set<String> ALLOWED_ZIP_EXTENSIONS = Set.of(
            ".yaml", ".yml", ".sql", ".ddl", ".csv", ".json", ".txt", ".md"
    );

    private final Path workspacesRoot;
    private final JsonMapper jsonMapper = JsonMapper.builder()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
            .build();

    private record SchemaSnapshot(DialectType dialect, List<TableDef> tables) {}

    public FilesystemWorkspaceStore(SdgProperties props) throws IOException {
        this.workspacesRoot = Path.of(props.workspacesDir()).toAbsolutePath().normalize();
        Files.createDirectories(this.workspacesRoot);
    }

    @Override
    public String storageMode() { return "filesystem"; }

    @Override
    public String storageEngineLabel() { return "Local Filesystem"; }

    @Override
    public List<String> listWorkspaceNames() throws IOException {
        if (!Files.isDirectory(workspacesRoot)) return List.of();
        try (Stream<Path> dirs = Files.list(workspacesRoot)) {
            return dirs.filter(Files::isDirectory)
                    .map(p -> Objects.requireNonNull(p.getFileName()).toString())
                    .filter(n -> !n.startsWith("."))
                    .sorted()
                    .toList();
        }
    }

    @Override
    public boolean exists(String safeName) {
        return Files.exists(resolveLocalWorkspaceDir(safeName));
    }

    @Override
    public int getVersion(String safeName) {
        List<ProjectRevision> revs = listRevisions(safeName);
        if (!revs.isEmpty()) {
            return revs.getFirst().revNo();
        }
        return exists(safeName) ? 1 : 0;
    }

    @Override
    public synchronized void createWorkspace(String safeName, String initialYaml) throws IOException {
        Path dir = resolveLocalWorkspaceDir(safeName);
        if (Files.exists(dir)) {
            throw new IllegalArgumentException("Project already exists: " + safeName);
        }
        Files.createDirectories(dir);
        Files.writeString(dir.resolve(PROJECT_YAML), initialYaml, StandardCharsets.UTF_8);
        appendRevision(safeName, 1, initialYaml, "Initial project created", "local-user");
    }

    @Override
    public synchronized void deleteWorkspace(String safeName) throws IOException {
        Path dir = resolveLocalWorkspaceDir(safeName);
        if (!Files.exists(dir)) return;
        try (Stream<Path> walk = Files.walk(dir)) {
            for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(p);
            }
        }
    }

    @Override
    public synchronized void renameWorkspace(String oldSafeName, String newSafeName, String updatedYaml, String actor) throws IOException {
        Path oldDir = resolveLocalWorkspaceDir(oldSafeName);
        Path newDir = resolveLocalWorkspaceDir(newSafeName);
        if (!Files.exists(oldDir)) {
            throw new NoSuchElementException("Workspace not found: " + oldSafeName);
        }
        if (Files.exists(newDir)) {
            throw new IllegalArgumentException("Project already exists: " + newSafeName);
        }
        Files.move(oldDir, newDir);
        writeConfigYaml(newSafeName, updatedYaml, null, "Renamed from " + oldSafeName, actor);
    }

    @Override
    public synchronized void cloneWorkspace(String sourceSafeName, String targetSafeName, String clonedYaml, String actor) throws IOException {
        Path srcDir = resolveLocalWorkspaceDir(sourceSafeName);
        Path dstDir = resolveLocalWorkspaceDir(targetSafeName);
        if (!Files.exists(srcDir)) {
            throw new NoSuchElementException("Workspace not found: " + sourceSafeName);
        }
        if (Files.exists(dstDir)) {
            throw new IllegalArgumentException("Project already exists: " + targetSafeName);
        }
        Files.createDirectories(dstDir);
        try (Stream<Path> walk = Files.walk(srcDir)) {
            for (Path p : walk.filter(Files::isRegularFile).toList()) {
                String rel = srcDir.relativize(p).toString().replace('\\', '/');
                if (rel.startsWith(REVISIONS_DIR + "/")) continue;
                Path target = dstDir.resolve(rel);
                Files.createDirectories(Objects.requireNonNull(target.getParent()));
                Files.copy(p, target, StandardCopyOption.REPLACE_EXISTING);
            }
        }
        Files.writeString(dstDir.resolve(PROJECT_YAML), clonedYaml, StandardCharsets.UTF_8);
        appendRevision(targetSafeName, 1, clonedYaml, "Cloned from " + sourceSafeName, actor);
    }

    @Override
    public String readConfigYaml(String safeName) throws IOException {
        Path yaml = resolveLocalWorkspaceDir(safeName).resolve(PROJECT_YAML);
        if (!Files.exists(yaml)) {
            throw new NoSuchElementException("Workspace not found: " + safeName);
        }
        return Files.readString(yaml, StandardCharsets.UTF_8);
    }

    @Override
    public synchronized int writeConfigYaml(
            String safeName,
            String yamlContent,
            Integer expectedVersion,
            String changeSummary,
            String actor
    ) throws IOException {
        Path dir = resolveLocalWorkspaceDir(safeName);
        Files.createDirectories(dir);
        int currentVersion = getVersion(safeName);
        if (expectedVersion != null && currentVersion > 0 && expectedVersion != currentVersion) {
            throw new OptimisticLockException(safeName, expectedVersion, currentVersion);
        }
        // Ensure v1 baseline exists if workspace predated revision tracking
        if (Files.exists(dir.resolve(PROJECT_YAML)) && listRevisions(safeName).isEmpty()) {
            String priorYaml = Files.readString(dir.resolve(PROJECT_YAML), StandardCharsets.UTF_8);
            appendRevision(safeName, 1, priorYaml, "Baseline snapshot", "system");
            currentVersion = 1;
        }
        int nextVersion = currentVersion + 1;
        Files.writeString(dir.resolve(PROJECT_YAML), yamlContent, StandardCharsets.UTF_8);
        appendRevision(safeName, nextVersion, yamlContent,
                changeSummary != null && !changeSummary.isBlank() ? changeSummary : "Updated configuration",
                actor != null && !actor.isBlank() ? actor : "local-user");
        return nextVersion;
    }

    @Override
    public List<ProjectRevision> listRevisions(String safeName) {
        Path revDir = resolveLocalWorkspaceDir(safeName).resolve(REVISIONS_DIR);
        if (!Files.isDirectory(revDir)) return List.of();
        List<ProjectRevision> list = new ArrayList<>();
        try (Stream<Path> files = Files.list(revDir)) {
            for (Path p : files.filter(Files::isRegularFile).toList()) {
                try {
                    ProjectRevision r = jsonMapper.readValue(Files.readString(p, StandardCharsets.UTF_8), ProjectRevision.class);
                    if (r != null) list.add(r.withoutYaml());
                } catch (Exception ex) {
                    log.debug("Skipping unreadable revision file {}: {}", p.getFileName(), ex.getMessage());
                }
            }
        } catch (IOException ex) {
            log.debug("Could not list revisions in {}: {}", revDir, ex.getMessage());
        }
        list.sort(Comparator.comparingInt(ProjectRevision::revNo).reversed());
        return list;
    }

    @Override
    public Optional<ProjectRevision> getRevision(String safeName, int revNo) {
        Path file = revisionPath(safeName, revNo);
        if (!Files.isRegularFile(file)) return Optional.empty();
        try {
            return Optional.ofNullable(jsonMapper.readValue(Files.readString(file, StandardCharsets.UTF_8), ProjectRevision.class));
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    @Override
    public synchronized int restoreRevision(String safeName, int targetRevNo, String actor) throws IOException {
        ProjectRevision target = getRevision(safeName, targetRevNo)
                .orElseThrow(() -> new NoSuchElementException("Revision v" + targetRevNo + " not found for " + safeName));
        return writeConfigYaml(safeName, target.configYaml(), null,
                "Restored from revision v" + targetRevNo, actor);
    }

    private void appendRevision(String safeName, int revNo, String yaml, String summary, String actor) {
        try {
            Path file = revisionPath(safeName, revNo);
            Files.createDirectories(Objects.requireNonNull(file.getParent()));
            ProjectRevision rev = new ProjectRevision(
                    UUID.randomUUID().toString(),
                    safeName,
                    revNo,
                    ContentHashing.sha256Hex(yaml),
                    summary,
                    actor,
                    Instant.now(),
                    yaml
            );
            Files.writeString(file, jsonMapper.writerWithDefaultPrettyPrinter().writeValueAsString(rev), StandardCharsets.UTF_8);
        } catch (Exception e) {
            log.warn("Could not write revision v{} for {}: {}", revNo, safeName, e.getMessage());
        }
    }

    private Path revisionPath(String safeName, int revNo) {
        return resolveLocalWorkspaceDir(safeName)
                .resolve(REVISIONS_DIR)
                .resolve(String.format("rev-%05d.json", revNo));
    }

    @Override
    public void writeFile(String safeName, String relativeFile, String content) throws IOException {
        Path target = resolveSafeFile(safeName, relativeFile);
        Files.createDirectories(Objects.requireNonNull(target.getParent()));
        Files.writeString(target, content, StandardCharsets.UTF_8);
    }

    @Override
    public Optional<String> readFile(String safeName, String relativeFile) throws IOException {
        Path target = resolveSafeFile(safeName, relativeFile);
        if (!Files.isRegularFile(target)) return Optional.empty();
        return Optional.of(Files.readString(target, StandardCharsets.UTF_8));
    }

    @Override
    public boolean fileExists(String safeName, String relativeFile) {
        return Files.isRegularFile(resolveSafeFile(safeName, relativeFile));
    }

    @Override
    public void writeSchemaSnapshot(String safeName, String dataSourceId, SchemaModel model) {
        try {
            Path target = snapshotPath(safeName, dataSourceId);
            Files.createDirectories(Objects.requireNonNull(target.getParent()));
            SchemaSnapshot snap = new SchemaSnapshot(model.dialect(), model.allTables());
            String json = jsonMapper.writerWithDefaultPrettyPrinter().writeValueAsString(snap);
            Files.writeString(target, json, StandardCharsets.UTF_8);
        } catch (Exception e) {
            log.warn("Could not persist live schema snapshot for {} ({}): {}", safeName, dataSourceId, e.getMessage());
        }
    }

    @Override
    public Optional<SchemaModel> readSchemaSnapshot(String safeName, String dataSourceId) {
        Path target = snapshotPath(safeName, dataSourceId);
        if (!Files.isRegularFile(target)) return Optional.empty();
        try {
            SchemaSnapshot snap = jsonMapper.readValue(
                    Files.readString(target, StandardCharsets.UTF_8), SchemaSnapshot.class);
            if (snap == null || snap.tables() == null) return Optional.empty();
            return Optional.of(new SchemaModel(
                    snap.dialect() != null ? snap.dialect() : DialectType.GENERIC, snap.tables()));
        } catch (Exception e) {
            log.warn("Ignoring unreadable schema snapshot {}: {}", target, e.getMessage());
            return Optional.empty();
        }
    }

    @Override
    public void deleteSchemaSnapshot(String safeName, String dataSourceId) {
        try {
            Files.deleteIfExists(snapshotPath(safeName, dataSourceId));
        } catch (IOException e) {
            log.debug("Could not delete schema snapshot for {} ({}): {}", safeName, dataSourceId, e.getMessage());
        }
    }

    @Override
    public void deleteAllSchemaSnapshots(String safeName) {
        Path dir = resolveLocalWorkspaceDir(safeName).resolve(SNAPSHOT_DIR);
        if (!Files.isDirectory(dir)) return;
        try (Stream<Path> files = Files.list(dir)) {
            for (Path f : files.toList()) {
                Files.deleteIfExists(f);
            }
        } catch (IOException ignored) {}
    }

    @Override
    public void migrateDefaultSnapshotToPrimary(String safeName) {
        Path defFile = snapshotPath(safeName, null);
        Path primaryFile = snapshotPath(safeName, "primary");
        if (Files.isRegularFile(defFile) && !Files.exists(primaryFile)) {
            try {
                Files.createDirectories(Objects.requireNonNull(primaryFile.getParent()));
                Files.move(defFile, primaryFile, StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException ignored) {}
        }
    }

    @Override
    public void exportWorkspaceZip(String safeName, OutputStream out) throws IOException {
        Path dir = resolveLocalWorkspaceDir(safeName);
        if (!Files.isDirectory(dir)) {
            throw new NoSuchElementException("Workspace not found: " + safeName);
        }
        try (ZipOutputStream zos = new ZipOutputStream(out);
             Stream<Path> walk = Files.walk(dir)) {
            for (Path p : walk.filter(Files::isRegularFile).sorted().toList()) {
                String rel = dir.relativize(p).toString().replace('\\', '/');
                if (rel.startsWith(REVISIONS_DIR + "/")) continue;
                zos.putNextEntry(new ZipEntry(rel));
                Files.copy(p, zos);
                zos.closeEntry();
            }
        }
    }

    @Override
    public boolean importWorkspaceZip(String safeName, InputStream zipStream) throws IOException {
        Path targetDir = resolveLocalWorkspaceDir(safeName);
        Files.createDirectories(targetDir);

        boolean foundYaml = false;
        int entryCount = 0;
        long totalBytes = 0;
        byte[] buf = new byte[8192];

        try (ZipInputStream zis = new ZipInputStream(zipStream)) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                if (entry.isDirectory()) continue;
                if (++entryCount > MAX_ZIP_ENTRIES) {
                    throw new SecurityException("Workspace archive exceeds maximum allowed entry count (" + MAX_ZIP_ENTRIES + ")");
                }
                String entryName = entry.getName().replace('\\', '/');
                while (entryName.startsWith("/")) entryName = entryName.substring(1);
                Path dest = targetDir.resolve(entryName).normalize();
                if (!dest.startsWith(targetDir)) {
                    throw new SecurityException("Invalid zip entry path (Zip Slip blocked): " + entry.getName());
                }
                String destFileName = Objects.requireNonNull(dest.getFileName()).toString();
                String lowerFile = destFileName.toLowerCase(Locale.ROOT);
                boolean extAllowed = ALLOWED_ZIP_EXTENSIONS.stream().anyMatch(lowerFile::endsWith);
                if (!extAllowed) {
                    throw new SecurityException("Disallowed file type in workspace archive: " + destFileName);
                }
                Files.createDirectories(Objects.requireNonNull(dest.getParent()));
                try (OutputStream out = Files.newOutputStream(dest)) {
                    int n;
                    while ((n = zis.read(buf)) > 0) {
                        totalBytes += n;
                        if (totalBytes > MAX_ZIP_UNCOMPRESSED_BYTES) {
                            throw new SecurityException("Workspace archive exceeds maximum uncompressed size (50 MB)");
                        }
                        out.write(buf, 0, n);
                    }
                }
                if (PROJECT_YAML.equals(destFileName)) {
                    foundYaml = true;
                }
                zis.closeEntry();
            }
        }
        if (foundYaml) {
            String yaml = Files.readString(targetDir.resolve(PROJECT_YAML), StandardCharsets.UTF_8);
            appendRevision(safeName, 1, yaml, "Imported from workspace archive", "local-user");
        }
        return foundYaml;
    }

    @Override
    public Path resolveLocalWorkspaceDir(String safeName) {
        Path resolved = workspacesRoot.resolve(safeName).normalize();
        if (!resolved.startsWith(workspacesRoot)) {
            throw new IllegalArgumentException("Invalid workspace path");
        }
        return resolved;
    }

    @Override
    public void seedExamplesIfEmpty(Path examplesRoot, ProjectConfigLoader configLoader) {
        if (!Files.isDirectory(examplesRoot)) return;
        try (Stream<Path> examples = Files.list(examplesRoot)) {
            for (Path exampleDir : examples.filter(Files::isDirectory).toList()) {
                Path exampleFileName = Objects.requireNonNull(exampleDir.getFileName());
                String exampleName = exampleFileName.toString();
                Path target = workspacesRoot.resolve(exampleFileName);
                if (Files.exists(target)) continue;
                copyDirectory(exampleDir, target);
                if (!Files.exists(target.resolve(PROJECT_YAML))) {
                    ProjectConfig cfg = new ProjectConfig();
                    cfg.setName(exampleName);
                    cfg.setDialect(exampleName.contains("sqlserver")
                            ? DialectType.SQL_SERVER : DialectType.GENERIC);
                    if (Files.exists(target.resolve("schema.sql"))) {
                        cfg.setDdlFiles(List.of("schema.sql"));
                    }
                    configLoader.save(cfg, target.resolve(PROJECT_YAML));
                }
                String yaml = Files.readString(target.resolve(PROJECT_YAML), StandardCharsets.UTF_8);
                appendRevision(exampleName, 1, yaml, "Bundled sample seeded", "system");
                log.info("Seeded example workspace '{}'", exampleName);
            }
        } catch (IOException e) {
            log.warn("Could not seed example workspaces: {}", e.getMessage());
        }
    }

    private Path resolveSafeFile(String safeName, String relativeFile) {
        Path dir = resolveLocalWorkspaceDir(safeName);
        Path target = dir.resolve(relativeFile).normalize();
        if (!target.startsWith(dir)) {
            throw new IllegalArgumentException("Invalid workspace file path: " + relativeFile);
        }
        return target;
    }

    private Path snapshotPath(String safeName, String dsId) {
        String file = (dsId == null || dsId.isBlank())
                ? "default.json"
                : WorkspaceService.sanitizeWorkspaceName(dsId) + ".json";
        Path snapDir = resolveLocalWorkspaceDir(safeName).resolve(SNAPSHOT_DIR).toAbsolutePath().normalize();
        Path resolved = snapDir.resolve(file).normalize();
        if (!resolved.startsWith(snapDir)) {
            throw new SecurityException("Snapshot path escapes workspace snapshot directory");
        }
        return resolved;
    }

    private static void copyDirectory(Path src, Path dst) throws IOException {
        Files.createDirectories(dst);
        try (Stream<Path> files = Files.list(src)) {
            for (Path f : files.toList()) {
                if (Files.isRegularFile(f)) {
                    Files.copy(f, dst.resolve(f.getFileName()), StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
    }
}
