package dev.sdg.core.config;

import dev.sdg.core.api.PublicApi;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Comment-preserving configuration migrator for {@code sdg-project.yaml}.
 * <p>
 * Detects the current {@code schemaVersion} (defaulting to {@code "0.5"} when absent) and upgrades
 * YAML documents to {@link ProjectConfig#CURRENT_SCHEMA_VERSION} without stripping comments, blank
 * lines, or custom formatting.
 */
@PublicApi
public final class ProjectConfigMigrator {

    private static final Pattern TOP_LEVEL_SCHEMA_VERSION =
            Pattern.compile("^schemaVersion\\s*:(.*)$");

    private final ProjectConfigLoader loader;

    /**
     * Outcome of migrating a {@code sdg-project.yaml} document.
     */
    @PublicApi
    public record MigrationResult(
            String fromVersion,
            String toVersion,
            boolean changed,
            String updatedYaml,
            List<String> notes
    ) {
        public MigrationResult {
            notes = notes == null ? List.of() : List.copyOf(notes);
        }
    }

    public ProjectConfigMigrator() {
        this(new ProjectConfigLoader());
    }

    public ProjectConfigMigrator(ProjectConfigLoader loader) {
        this.loader = loader == null ? new ProjectConfigLoader() : loader;
    }

    /**
     * Upgrades raw {@code sdg-project.yaml} text to {@link ProjectConfig#CURRENT_SCHEMA_VERSION}
     * while preserving existing comments, line endings, and formatting.
     */
    public MigrationResult migrate(String rawYaml) {
        if (rawYaml == null || rawYaml.isBlank()) {
            throw new IllegalArgumentException("Project YAML must not be blank.");
        }

        // Parse and enforce schemaVersion compatibility guard before mutating text.
        ProjectConfig config = loader.parseYaml(rawYaml);
        String explicitVersion = config.getSchemaVersion();
        String fromVersion = config.effectiveSchemaVersion();
        String targetVersion = ProjectConfig.CURRENT_SCHEMA_VERSION;

        if (explicitVersion != null
                && ProjectConfigLoader.compareSchemaVersions(explicitVersion, targetVersion) == 0) {
            return new MigrationResult(
                    fromVersion,
                    targetVersion,
                    false,
                    rawYaml,
                    List.of("Configuration is already at schemaVersion " + targetVersion + "; no changes needed.")
            );
        }

        String lineSep = rawYaml.contains("\r\n") ? "\r\n" : "\n";
        boolean trailingNewline = rawYaml.endsWith("\n");
        String normalized = rawYaml.replace("\r\n", "\n");
        String body = trailingNewline ? normalized.substring(0, normalized.length() - 1) : normalized;
        List<String> lines = new ArrayList<>(List.of(body.split("\n", -1)));

        List<String> notes = new ArrayList<>();
        int existingIdx = findTopLevelSchemaVersionLine(lines);
        if (existingIdx >= 0) {
            String trailingComment = extractTrailingComment(lines.get(existingIdx));
            lines.set(existingIdx, "schemaVersion: \"" + targetVersion + "\"" + trailingComment);
            notes.add("Updated schemaVersion from " + fromVersion + " to " + targetVersion + " in place.");
        } else {
            int insertIdx = findHeaderInsertionIndex(lines);
            lines.add(insertIdx, "schemaVersion: \"" + targetVersion + "\"");
            notes.add("Added schemaVersion: \"" + targetVersion
                    + "\" (upgraded from legacy implicit schemaVersion " + fromVersion + ").");
        }

        String updatedYaml = String.join(lineSep, lines) + (trailingNewline ? lineSep : "");
        ProjectConfig verified = loader.parseYaml(updatedYaml);
        if (!targetVersion.equals(verified.getSchemaVersion())) {
            throw new IllegalStateException("Migrated YAML failed schemaVersion verification.");
        }
        return new MigrationResult(fromVersion, targetVersion, true, updatedYaml, notes);
    }

    /**
     * Migrates a {@code sdg-project.yaml} file on disk, optionally writing back when {@code write} is true.
     */
    public MigrationResult migrateFile(Path yamlPath, boolean write) throws IOException {
        if (yamlPath == null || !Files.exists(yamlPath)) {
            throw new IllegalArgumentException("Project file not found: " + yamlPath);
        }
        String raw = Files.readString(yamlPath, StandardCharsets.UTF_8);
        MigrationResult result = migrate(raw);
        if (write && result.changed()) {
            Files.writeString(yamlPath, result.updatedYaml(), StandardCharsets.UTF_8);
        }
        return result;
    }

    private static int findTopLevelSchemaVersionLine(List<String> lines) {
        for (int i = 0; i < lines.size(); i++) {
            if (TOP_LEVEL_SCHEMA_VERSION.matcher(lines.get(i)).matches()) {
                return i;
            }
        }
        return -1;
    }

    /**
     * Finds the first YAML content line after any leading {@code ---} document marker,
     * leading {@code #} comment block, and leading blank lines.
     */
    private static int findHeaderInsertionIndex(List<String> lines) {
        int idx = 0;
        while (idx < lines.size()) {
            String trimmed = lines.get(idx).trim();
            if (trimmed.isEmpty() || trimmed.startsWith("#") || "---".equals(trimmed)) {
                idx++;
            } else {
                break;
            }
        }
        return idx;
    }

    private static String extractTrailingComment(String line) {
        Matcher m = TOP_LEVEL_SCHEMA_VERSION.matcher(line);
        if (!m.matches()) {
            return "";
        }
        String rest = m.group(1);
        boolean inSingle = false;
        boolean inDouble = false;
        for (int i = 0; i < rest.length(); i++) {
            char c = rest.charAt(i);
            if (c == '\'' && !inDouble) {
                inSingle = !inSingle;
            } else if (c == '"' && !inSingle) {
                inDouble = !inDouble;
            } else if (c == '#' && !inSingle && !inDouble) {
                return " " + rest.substring(i);
            }
        }
        return "";
    }
}
