package dev.sdg.server.storage;

import org.springframework.jdbc.core.simple.JdbcClient;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;

/**
 * Package-private collaborator managing {@code .db-mirror/} synchronization for {@link JdbcWorkspaceStore}.
 * Fingerprints both {@code sdg_projects.version} and {@code sdg_project_files[file_path, content_hash]}
 * before skipping sync, and prunes deleted files from the local mirror directory.
 */
final class WorkspaceMirrorSync {

    private static final String PROJECT_YAML = "sdg-project.yaml";
    private static final int MAX_FINGERPRINTS = 1024;

    private final JdbcClient jdbc;
    private final Path mirrorRoot;
    private final ConcurrentHashMap<String, String> lastFingerprints = new ConcurrentHashMap<>();
    private final Object syncLock = new Object();

    WorkspaceMirrorSync(JdbcClient jdbc, Path mirrorRoot) {
        this.jdbc = jdbc;
        this.mirrorRoot = mirrorRoot;
    }

    Path resolveMirrorDir(String safeName) {
        Path dir = mirrorRoot.resolve(safeName).normalize();
        if (!dir.startsWith(mirrorRoot)) {
            throw new IllegalArgumentException("Invalid workspace path");
        }
        return dir;
    }

    void syncWorkspaceToMirror(String safeName, Path dir) throws IOException {
        synchronized (syncLock) {
            Files.createDirectories(dir);

            List<Map<String, Object>> projRows = jdbc.sql("""
                    SELECT version, content_hash FROM sdg_projects WHERE project_name = :name
                    """)
                    .param("name", safeName)
                    .query()
                    .listOfRows();
            if (projRows.isEmpty()) {
                return;
            }
            Map<String, Object> projMeta = projRows.getFirst();
            String version = Objects.toString(col(projMeta, "version"), "0");
            String projHash = Objects.toString(col(projMeta, "content_hash"), "");

            List<Map<String, Object>> fileHashes = jdbc.sql("""
                    SELECT file_path, content_hash FROM sdg_project_files
                    WHERE project_name = :name AND file_kind <> 'SCHEMA_SNAPSHOT'
                    ORDER BY file_path ASC
                    """)
                    .param("name", safeName)
                    .query()
                    .listOfRows();

            String fingerprint = computeFingerprint(version, projHash, fileHashes);
            String cached = lastFingerprints.get(safeName);
            if (fingerprint.equals(cached) && Files.isRegularFile(dir.resolve(PROJECT_YAML))) {
                return;
            }

            Optional<String> yaml = jdbc.sql("SELECT config_yaml FROM sdg_projects WHERE project_name = :name")
                    .param("name", safeName)
                    .query(String.class)
                    .optional();
            if (yaml.isEmpty()) {
                return;
            }

            Set<Path> expectedFiles = new HashSet<>();
            Path yamlPath = dir.resolve(PROJECT_YAML).normalize();
            Files.writeString(yamlPath, yaml.get(), StandardCharsets.UTF_8);
            expectedFiles.add(yamlPath);

            List<Map<String, Object>> files = jdbc.sql("""
                    SELECT file_path, content FROM sdg_project_files
                    WHERE project_name = :name AND file_kind <> 'SCHEMA_SNAPSHOT'
                    ORDER BY file_path ASC
                    """)
                    .param("name", safeName)
                    .query()
                    .listOfRows();

            for (Map<String, Object> row : files) {
                String rel = Objects.toString(col(row, "file_path"), "");
                String content = Objects.toString(col(row, "content"), "");
                if (rel.isBlank()) continue;
                Path target = dir.resolve(rel).normalize();
                if (!target.startsWith(dir)) continue;
                Files.createDirectories(Objects.requireNonNull(target.getParent()));
                Files.writeString(target, content, StandardCharsets.UTF_8);
                expectedFiles.add(target);
            }

            pruneDeletedMirrorFiles(dir, expectedFiles);

            if (lastFingerprints.size() >= MAX_FINGERPRINTS) {
                lastFingerprints.clear();
            }
            lastFingerprints.put(safeName, fingerprint);
        }
    }

    void writeMirrorFile(String safeName, String relPath, String content) throws IOException {
        synchronized (syncLock) {
            Path dir = resolveMirrorDir(safeName);
            Path target = dir.resolve(relPath).normalize();
            if (!target.startsWith(dir)) return;
            Files.createDirectories(Objects.requireNonNull(target.getParent()));
            Files.writeString(target, content, StandardCharsets.UTF_8);
            lastFingerprints.remove(safeName);
        }
    }

    void deleteMirrorDir(String safeName) {
        synchronized (syncLock) {
            lastFingerprints.remove(safeName);
            Path dir = mirrorRoot.resolve(safeName).normalize();
            if (!dir.startsWith(mirrorRoot) || !Files.exists(dir)) return;
            try (Stream<Path> walk = Files.walk(dir)) {
                for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
                    Files.deleteIfExists(p);
                }
            } catch (IOException ignored) {
            }
        }
    }

    void invalidate(String safeName) {
        if (safeName != null) {
            lastFingerprints.remove(safeName);
        }
    }

    String cachedFingerprint(String safeName) {
        return lastFingerprints.get(safeName);
    }

    private static void pruneDeletedMirrorFiles(Path dir, Set<Path> expectedFiles) throws IOException {
        List<Path> existing;
        try (Stream<Path> walk = Files.walk(dir)) {
            existing = walk.sorted(Comparator.reverseOrder()).toList();
        }
        for (Path p : existing) {
            if (p.equals(dir)) continue;
            Path norm = p.normalize();
            if (Files.isRegularFile(norm)) {
                if (!expectedFiles.contains(norm)) {
                    Files.deleteIfExists(norm);
                }
            } else if (Files.isDirectory(norm)) {
                try (Stream<Path> children = Files.list(norm)) {
                    if (children.findAny().isEmpty()) {
                        Files.deleteIfExists(norm);
                    }
                }
            }
        }
    }

    private static String computeFingerprint(
            String version, String projHash, List<Map<String, Object>> fileHashes
    ) {
        StringBuilder sb = new StringBuilder();
        sb.append(version).append('|').append(projHash);
        for (Map<String, Object> row : fileHashes) {
            String path = Objects.toString(col(row, "file_path"), "");
            String hash = Objects.toString(col(row, "content_hash"), "");
            sb.append('\n').append(path).append('=').append(hash);
        }
        return ContentHashing.sha256Hex(sb.toString());
    }

    private static Object col(Map<String, Object> row, String lowerName) {
        Object val = row.get(lowerName);
        return val != null ? val : row.get(lowerName.toUpperCase(java.util.Locale.ROOT));
    }
}
