package dev.sdg.core.config;

import dev.sdg.core.api.PublicApi;
import dev.sdg.core.parser.DatabaseProfiler;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.LogicalType;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.schema.TableId;
import org.snakeyaml.engine.v2.api.LoadSettings;
import tools.jackson.dataformat.yaml.YAMLFactory;
import tools.jackson.dataformat.yaml.YAMLMapper;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Loads, saves, validates, and auto-populates {@link ProjectConfig} workspaces ({@code sdg-project.yaml}).
 */
@PublicApi
public final class ProjectConfigLoader {

    private static final int MAX_YAML_CODE_POINTS = 64 * 1024 * 1024;
    private static final Pattern SCHEMA_VERSION_PATTERN = Pattern.compile("^(\\d+)\\.(\\d+)(?:\\.(\\d+))?$");
    private final YAMLMapper yamlMapper = YAMLMapper.builder(YAMLFactory.builder()
            .loadSettings(LoadSettings.builder().setCodePointLimit(MAX_YAML_CODE_POINTS).build()).build()).build();

    public ProjectConfigLoader() {}

    public ProjectConfig load(Path yamlPath) throws IOException {
        return parseYaml(Files.readString(yamlPath));
    }

    public ProjectConfig parseYaml(String yamlContent) {
        ProjectConfig config = yamlMapper.readValue(yamlContent, ProjectConfig.class);
        if (config != null) {
            assertSupportedSchemaVersion(config.getSchemaVersion());
        }
        return config;
    }

    /**
     * Compares two semantic {@code major.minor} (or {@code major.minor.patch}) schema versions.
     *
     * @throws IllegalArgumentException if either version string is not a valid {@code major.minor} version
     */
    public static int compareSchemaVersions(String left, String right) {
        int[] a = parseSchemaVersion(left);
        int[] b = parseSchemaVersion(right);
        for (int i = 0; i < 3; i++) {
            int cmp = Integer.compare(a[i], b[i]);
            if (cmp != 0) return cmp;
        }
        return 0;
    }

    /**
     * Fails fast if a YAML project declares a {@code schemaVersion} newer than
     * {@link ProjectConfig#CURRENT_SCHEMA_VERSION} or syntactically invalid.
     * Legacy YAML files omitting {@code schemaVersion} ({@code null} / blank) are accepted as {@code "0.5"}.
     */
    public static void assertSupportedSchemaVersion(String schemaVersion) {
        if (schemaVersion == null || schemaVersion.isBlank()) {
            return;
        }
        String trimmed = schemaVersion.trim();
        if (compareSchemaVersions(trimmed, ProjectConfig.CURRENT_SCHEMA_VERSION) > 0) {
            throw new IllegalArgumentException(
                    "Unsupported sdg-project.yaml schemaVersion '" + trimmed
                            + "': this SDG Studio release supports up to schemaVersion '"
                            + ProjectConfig.CURRENT_SCHEMA_VERSION
                            + "'. Please upgrade SDG Studio to open or execute this project.");
        }
    }

    private static int[] parseSchemaVersion(String version) {
        if (version == null || version.isBlank()) {
            throw new IllegalArgumentException(
                    "Invalid schemaVersion '" + version + "': expected semantic major.minor format (e.g. '"
                            + ProjectConfig.CURRENT_SCHEMA_VERSION + "').");
        }
        Matcher m = SCHEMA_VERSION_PATTERN.matcher(version.trim());
        if (!m.matches()) {
            throw new IllegalArgumentException(
                    "Invalid schemaVersion '" + version.trim() + "': expected semantic major.minor format (e.g. '"
                            + ProjectConfig.CURRENT_SCHEMA_VERSION + "').");
        }
        try {
            int major = Integer.parseInt(m.group(1));
            int minor = Integer.parseInt(m.group(2));
            int patch = m.group(3) != null ? Integer.parseInt(m.group(3)) : 0;
            return new int[]{major, minor, patch};
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException(
                    "Invalid schemaVersion '" + version.trim() + "': numeric component out of range.", ex);
        }
    }

    static Optional<ValidationIssue> validateSchemaVersionIssue(ProjectConfig config) {
        if (config == null || config.getSchemaVersion() == null || config.getSchemaVersion().isBlank()) {
            return Optional.empty();
        }
        String raw = config.getSchemaVersion().trim();
        try {
            if (compareSchemaVersions(raw, ProjectConfig.CURRENT_SCHEMA_VERSION) > 0) {
                return Optional.of(ValidationIssue.error(
                        "UNSUPPORTED_SCHEMA_VERSION",
                        null,
                        null,
                        "CONFIG",
                        "Unsupported sdg-project.yaml schemaVersion '" + raw
                                + "': this SDG Studio release supports up to schemaVersion '"
                                + ProjectConfig.CURRENT_SCHEMA_VERSION
                                + "'. Please upgrade SDG Studio to validate or run this project."
                ));
            }
            return Optional.empty();
        } catch (IllegalArgumentException ex) {
            return Optional.of(ValidationIssue.error(
                    "INVALID_SCHEMA_VERSION", null, null, "CONFIG", ex.getMessage()));
        }
    }

    public void save(ProjectConfig config, Path yamlPath) throws IOException {
        Path parent = yamlPath.getParent();
        if (parent != null) Files.createDirectories(parent);
        Files.writeString(yamlPath, toYaml(config));
    }

    public String toYaml(ProjectConfig config) { return yamlMapper.writeValueAsString(config); }

    /**
     * Structured pre-flight validation returning both blocking {@link ValidationIssue.Severity#ERROR}s
     * and advisory {@link ValidationIssue.Severity#WARNING}s (including rule-conflict diagnostics,
     * precedence notes, and explicit 1-click {@link ValidationIssue.QuickFix} actions).
     */
    public List<ValidationIssue> validateDetailed(SchemaModel schema, ProjectConfig config) {
        List<String> legacyErrors = ProjectConfigRuleValidator.validate(schema, config);
        List<ValidationIssue> conflictIssues = RuleConflictAnalyzer.analyze(schema, config);
        Map<String, ValidationIssue> nullRateByCol = new LinkedHashMap<>();
        for (ValidationIssue vi : conflictIssues) {
            if ("NULL_RATE_ON_NOT_NULL".equals(vi.code()) && vi.table() != null && vi.column() != null) {
                nullRateByCol.put((vi.table() + "." + vi.column()).toLowerCase(Locale.ROOT), vi);
            }
        }
        Set<ValidationIssue> emittedInPlace = Collections.newSetFromMap(new IdentityHashMap<>());
        List<ValidationIssue> all = new ArrayList<>(legacyErrors.size() + conflictIssues.size() + 1);
        validateSchemaVersionIssue(config).ifPresent(all::add);
        for (String msg : legacyErrors) {
            if (msg.startsWith("Non-zero nullRate configured on NOT NULL column:")) {
                String tail = msg.substring(msg.indexOf(':') + 1).trim().toLowerCase(Locale.ROOT);
                ValidationIssue replacement = nullRateByCol.get(tail);
                if (replacement != null && emittedInPlace.add(replacement)) {
                    all.add(replacement);
                    continue;
                }
            }
            all.add(ValidationIssue.error("CONFIG_VALIDATION", null, null, "CONFIG", msg));
        }
        for (ValidationIssue vi : conflictIssues) {
            if (!emittedInPlace.contains(vi)) {
                all.add(vi);
            }
        }
        return all;
    }

    /**
     * Pre-flight validation catching incompatible column rules and blocking rule conflicts.
     * Returns only {@link ValidationIssue.Severity#ERROR} messages for backwards compatibility.
     */
    public List<String> validate(SchemaModel schema, ProjectConfig config) {
        return validateDetailed(schema, config).stream()
                .filter(i -> i.severity() == ValidationIssue.Severity.ERROR)
                .map(ValidationIssue::message)
                .toList();
    }

    /**
     * Enriches a {@link ProjectConfig} with non-destructive suggestions from the Privacy-Safe
     * {@link DatabaseProfiler} (enum weights, numeric ranges, and null rates) without overwriting
     * rules the user already customized.
     */
    public void applyProfileSuggestions(
            ProjectConfig config,
            SchemaModel schema,
            Map<TableId, DatabaseProfiler.TableProfile> profiles
    ) {
        for (Map.Entry<TableId, DatabaseProfiler.TableProfile> entry : profiles.entrySet()) {
            TableId tableId = entry.getKey();
            TableDef table = schema.findTable(tableId).orElse(null);
            if (table == null) continue;

            TableConfig tc = config.findTableConfig(tableId).orElseGet(() -> {
                TableConfig created = new TableConfig();
                config.getTables().put(tableId.qualifiedName(), created);
                return created;
            });

            for (DatabaseProfiler.ColumnProfile cp : entry.getValue().columns().values()) {
                ColumnDef col = table.findColumn(cp.columnName()).orElse(null);
                if (col == null || col.isAutoGenerated() || table.isPrimaryKeyColumn(col.name())) continue;
                if (tc.getColumns().containsKey(col.name())) continue; // preserve user customization

                ColumnRuleConfig suggested = new ColumnRuleConfig();
                if (col.nullable() && cp.nullRate() > 0.01) {
                    suggested.setNullRate(Math.round(cp.nullRate() * 100.0) / 100.0);
                }

                if (!cp.weightedValues().isEmpty()) {
                    suggested.setType(GeneratorType.CODE_SET);
                    List<ColumnRuleConfig.WeightedValue> wv = cp.weightedValues().entrySet().stream()
                            .map(e -> new ColumnRuleConfig.WeightedValue(e.getKey(), e.getValue()))
                            .toList();
                    suggested.setValues(wv);
                    tc.getColumns().put(col.name(), suggested);
                } else if ((col.logicalType() == LogicalType.INTEGER || col.logicalType() == LogicalType.BIGINT
                        || col.logicalType() == LogicalType.DECIMAL)
                        && cp.minValue() != null && cp.maxValue() != null) {
                    try {
                        suggested.setType(GeneratorType.RANGE);
                        suggested.setMin(new BigDecimal(cp.minValue()));
                        suggested.setMax(new BigDecimal(cp.maxValue()));
                        tc.getColumns().put(col.name(), suggested);
                    } catch (NumberFormatException ignored) {
                        // non-numeric min/max
                    }
                } else if (suggested.getNullRate() != null) {
                    suggested.setType(GeneratorType.AUTO);
                    tc.getColumns().put(col.name(), suggested);
                }
            }
        }
    }
}
