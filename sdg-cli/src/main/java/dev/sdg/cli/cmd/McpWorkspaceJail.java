package dev.sdg.cli.cmd;

import dev.sdg.core.config.DataSourceConfig;
import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.TableConfig;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Enforces strict filesystem containment within {@code --workspace-root} and disables all
 * JDBC URLs and secret-reference schemes for {@code sdg mcp}.
 */
public final class McpWorkspaceJail {

    public static final int INVALID_PARAMS = -32602;

    public static final class McpJailException extends RuntimeException {
        private final int rpcCode;

        public McpJailException(int rpcCode, String message) {
            super(message);
            this.rpcCode = rpcCode;
        }

        public int rpcCode() {
            return rpcCode;
        }
    }

    private final Path workspaceRoot;

    public McpWorkspaceJail(Path workspaceRoot) throws IOException {
        Path raw = workspaceRoot == null ? Path.of(".") : workspaceRoot;
        Path abs = raw.toAbsolutePath().normalize();
        if (!Files.isDirectory(abs)) {
            throw new IllegalArgumentException("Workspace root is not an existing directory: " + abs);
        }
        this.workspaceRoot = abs.toRealPath();
    }

    public Path workspaceRoot() {
        return workspaceRoot;
    }

    public Path resolveExistingFile(String rawPath, String label) {
        return resolveExistingFile(workspaceRoot, rawPath, label);
    }

    public Path resolveExistingFile(Path baseDir, String rawPath, String label) {
        Path effectiveBase = baseDir == null ? workspaceRoot : baseDir.toAbsolutePath().normalize();
        rejectUnsafePathSyntax(rawPath, label);
        Path parsed = Path.of(rawPath.trim());
        Path candidate = parsed.isAbsolute() ? parsed.normalize() : effectiveBase.resolve(parsed).normalize();

        if (!candidate.startsWith(workspaceRoot)) {
            throw new McpJailException(INVALID_PARAMS,
                    "Path escapes workspace root (" + label + "): " + rawPath);
        }

        verifyExistingAncestorsInsideJail(candidate, rawPath, label);

        try {
            if (Files.isSymbolicLink(candidate)) {
                verifySymlinkInsideJail(candidate, rawPath, label);
            }
            if (!Files.exists(candidate)) {
                throw new McpJailException(INVALID_PARAMS,
                        "File not found inside workspace (" + label + "): " + rawPath);
            }
            Path real = candidate.toRealPath();
            if (!real.startsWith(workspaceRoot)) {
                throw new McpJailException(INVALID_PARAMS,
                        "Resolved path escapes workspace root (" + label + "): " + rawPath);
            }
            if (!Files.isRegularFile(real)) {
                throw new McpJailException(INVALID_PARAMS,
                        "Expected regular file (" + label + "): " + rawPath);
            }
            return real;
        } catch (IOException ex) {
            throw new McpJailException(INVALID_PARAMS,
                    "Unable to resolve jailed path (" + label + "): " + ex.getMessage());
        }
    }

    /**
     * Validates all external file references embedded in {@link ProjectConfig} and forbids any
     * configured JDBC URLs before any parser or generator touches disk.
     */
    public List<Path> validateProjectConfigAndCollectDdls(ProjectConfig cfg, Path configDir, boolean requireExplicitDdls) {
        Objects.requireNonNull(cfg, "cfg must not be null");
        Path base = configDir != null ? configDir : workspaceRoot;

        List<Path> ddls = new ArrayList<>();
        if (cfg.getDataSources() != null) {
            for (DataSourceConfig ds : cfg.getDataSources()) {
                if (ds == null) continue;
                if (ds.getJdbcUrl() != null && !ds.getJdbcUrl().isBlank()) {
                    throw new McpJailException(INVALID_PARAMS,
                            "JDBC URLs are forbidden in sdg mcp sandbox (dataSource: " + ds.getId() + ").");
                }
                if (ds.getDdlFiles() != null) {
                    for (String rel : ds.getDdlFiles()) {
                        if (rel == null || rel.isBlank()) continue;
                        ddls.add(resolveExistingFile(base, rel, "dataSources.ddlFiles"));
                    }
                }
            }
        }

        if (cfg.getDdlFiles() != null && !cfg.getDdlFiles().isEmpty()) {
            for (String rel : cfg.getDdlFiles()) {
                if (rel == null || rel.isBlank()) continue;
                ddls.add(resolveExistingFile(base, rel, "ddlFiles"));
            }
        } else if (ddls.isEmpty() && !requireExplicitDdls) {
            Path defaultSchema = base.resolve("schema.sql");
            if (Files.exists(defaultSchema, LinkOption.NOFOLLOW_LINKS)) {
                ddls.add(resolveExistingFile(base, "schema.sql", "schema.sql"));
            }
        }

        if (cfg.getTables() != null) {
            for (Map.Entry<String, TableConfig> entry : cfg.getTables().entrySet()) {
                String tableKey = entry.getKey();
                TableConfig tc = entry.getValue();
                if (tc == null) continue;
                if (tc.getSeedFile() != null && !tc.getSeedFile().isBlank()) {
                    resolveExistingFile(base, tc.getSeedFile(), "tables." + tableKey + ".seedFile");
                }
                if (tc.getLookupGroups() != null) {
                    for (TableConfig.LookupGroupConfig lg : tc.getLookupGroups()) {
                        if (lg != null && lg.getCsvFile() != null && !lg.getCsvFile().isBlank()) {
                            resolveExistingFile(base, lg.getCsvFile(),
                                    "tables." + tableKey + ".lookupGroups.csvFile");
                        }
                    }
                }
            }
        }

        return List.copyOf(ddls);
    }

    public static void rejectForbiddenArgs(Map<String, Object> args) {
        if (args == null || args.isEmpty()) return;
        for (Map.Entry<String, Object> entry : args.entrySet()) {
            String key = entry.getKey() == null ? "" : entry.getKey().trim().toLowerCase(Locale.ROOT);
            if ("jdbcurl".equals(key) || "jdbc_url".equals(key) || "url".equals(key)
                    || "driversdir".equals(key) || "drivers_dir".equals(key)
                    || "password".equals(key) || "passwordenv".equals(key) || "password_env".equals(key)) {
                throw new McpJailException(INVALID_PARAMS,
                        "Parameter '" + entry.getKey() + "' is forbidden in sdg mcp zero-JDBC/zero-secret sandbox.");
            }
            Object val = entry.getValue();
            if (val instanceof String s) {
                rejectSecretOrJdbcString(s, entry.getKey());
            }
        }
    }

    public static void rejectSecretOrJdbcString(String raw, String label) {
        if (raw == null) return;
        String lower = raw.trim().toLowerCase(Locale.ROOT);
        if (lower.startsWith("jdbc:") || lower.startsWith("env:") || lower.startsWith("file:")
                || lower.startsWith("vault:") || lower.startsWith("aws-secrets:")
                || lower.startsWith("http:") || lower.startsWith("https:")) {
            throw new McpJailException(INVALID_PARAMS,
                    "Forbidden URI or secret scheme in '" + label + "'.");
        }
    }

    private static void rejectUnsafePathSyntax(String rawPath, String label) {
        if (rawPath == null || rawPath.isBlank()) {
            throw new McpJailException(INVALID_PARAMS, "Path parameter '" + label + "' must not be blank.");
        }
        if (rawPath.indexOf('\0') >= 0) {
            throw new McpJailException(INVALID_PARAMS, "Invalid NUL byte in path '" + label + "'.");
        }
        rejectSecretOrJdbcString(rawPath, label);
    }

    private void verifyExistingAncestorsInsideJail(Path candidate, String rawPath, String label) {
        Path cursor = candidate.getParent();
        while (cursor != null) {
            if (Files.exists(cursor, LinkOption.NOFOLLOW_LINKS)) {
                try {
                    Path realAncestor = cursor.toRealPath();
                    if (!realAncestor.startsWith(workspaceRoot)) {
                        throw new McpJailException(INVALID_PARAMS,
                                "Parent directory escapes workspace root (" + label + "): " + rawPath);
                    }
                    return;
                } catch (IOException ex) {
                    throw new McpJailException(INVALID_PARAMS,
                            "Unable to resolve parent directory (" + label + "): " + ex.getMessage());
                }
            }
            if (cursor.equals(workspaceRoot)) {
                return;
            }
            cursor = cursor.getParent();
        }
    }

    private void verifySymlinkInsideJail(Path symlink, String rawPath, String label) throws IOException {
        Path target = Files.readSymbolicLink(symlink);
        Path parent = symlink.getParent();
        Path realParent = parent != null ? parent.toRealPath() : workspaceRoot;
        if (!realParent.startsWith(workspaceRoot)) {
            throw new McpJailException(INVALID_PARAMS,
                    "Symlink parent escapes workspace root (" + label + "): " + rawPath);
        }
        Path resolvedTarget = target.isAbsolute()
                ? target.normalize()
                : realParent.resolve(target).normalize();
        if (!resolvedTarget.startsWith(workspaceRoot)) {
            throw new McpJailException(INVALID_PARAMS,
                    "Symlink target escapes workspace root (" + label + "): " + rawPath);
        }
        verifyExistingAncestorsInsideJail(resolvedTarget, rawPath, label);
    }
}
