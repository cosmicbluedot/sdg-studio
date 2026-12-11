package dev.sdg.core.config;

import dev.sdg.core.generator.DynamicDateParser;
import dev.sdg.core.parser.DatabaseProfiler;
import dev.sdg.core.schema.*;
import tools.jackson.dataformat.yaml.YAMLMapper;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/**
 * Loads, saves, validates, and auto-populates {@link ProjectConfig} workspaces ({@code sdg-project.yaml}).
 */
public final class ProjectConfigLoader {

    private final YAMLMapper yamlMapper;

    public ProjectConfigLoader() {
        this.yamlMapper = YAMLMapper.builder().build();
    }

    public ProjectConfig load(Path yamlPath) throws IOException {
        return yamlMapper.readValue(Files.readString(yamlPath), ProjectConfig.class);
    }

    public ProjectConfig parseYaml(String yamlContent) {
        return yamlMapper.readValue(yamlContent, ProjectConfig.class);
    }

    public void save(ProjectConfig config, Path yamlPath) throws IOException {
        if (yamlPath.getParent() != null) {
            Files.createDirectories(yamlPath.getParent());
        }
        Files.writeString(yamlPath, toYaml(config));
    }

    public String toYaml(ProjectConfig config) {
        return yamlMapper.writeValueAsString(config);
    }

    /**
     * Pre-flight validation catching incompatible column rules (e.g. pattern longer than VARCHAR(9),
     * unknown templates, nullRate > 0 on NOT NULL columns, unknown table/column references).
     */
    public List<String> validate(SchemaModel schema, ProjectConfig config) {
        List<String> issues = new ArrayList<>();

        if (config.getReferenceDate() != null && !config.getReferenceDate().isBlank()
                && !DynamicDateParser.isValid(config.getReferenceDate())) {
            issues.add("Invalid project referenceDate '" + config.getReferenceDate()
                    + "' (use ISO YYYY-MM-DD or dynamic expression like TODAY-1d)");
        }
        for (Map.Entry<String, TableConfig> entry : config.getTables().entrySet()) {
            Optional<TableDef> maybeTable = schema.findTable(entry.getKey());
            if (maybeTable.isEmpty()) {
                issues.add("Configured table not found in schema: " + entry.getKey());
                continue;
            }
            TableDef table = maybeTable.get();
            TableConfig tc = entry.getValue();
            if (tc == null) continue;

            for (Map.Entry<String, ColumnRuleConfig> colEntry : tc.getColumns().entrySet()) {
                Optional<ColumnDef> maybeCol = table.findColumn(colEntry.getKey());
                if (maybeCol.isEmpty()) {
                    issues.add("Configured column not found: " + table.id() + "." + colEntry.getKey());
                    continue;
                }
                ColumnDef col = maybeCol.get();
                ColumnRuleConfig rawRule = colEntry.getValue();
                if (rawRule.getTemplate() != null && !config.getTemplates().containsKey(rawRule.getTemplate())) {
                    issues.add("Unknown template '" + rawRule.getTemplate() + "' referenced on "
                            + table.id() + "." + col.name());
                }
                ColumnRuleConfig rule = config.resolveColumnRule(table.id(), col.name()).orElse(rawRule);

                if (rule.getNullRate() != null && rule.getNullRate() > 0 && !col.nullable()) {
                    issues.add("Non-zero nullRate configured on NOT NULL column: " + table.id() + "." + col.name());
                }
                if (col.length() != null && col.length() > 0) {
                    if (rule.getType() == GeneratorType.PATTERN && rule.getMask() != null
                            && rule.getMask().length() > col.length()) {
                        issues.add("PATTERN mask '" + rule.getMask() + "' (length " + rule.getMask().length()
                                + ") exceeds column max length " + col.length() + " on " + table.id() + "." + col.name());
                    }
                    if (rule.getType() == GeneratorType.STRING && rule.getMaxLength() != null
                            && rule.getMaxLength() > col.length()) {
                        issues.add("STRING maxLength " + rule.getMaxLength()
                                + " exceeds column max length " + col.length() + " on " + table.id() + "." + col.name());
                    }
                }
                if (rule.getType() == GeneratorType.RANGE && rule.getMin() != null && rule.getMax() != null
                        && rule.getMin().compareTo(rule.getMax()) > 0) {
                    issues.add("RANGE min (" + rule.getMin() + ") > max (" + rule.getMax()
                            + ") on " + table.id() + "." + col.name());
                }
                if (rule.getType() == GeneratorType.RANGE || rule.getType() == GeneratorType.LEGACY_DATE) {
                    if (rule.getStartDate() != null && !rule.getStartDate().isBlank()
                            && !DynamicDateParser.isValid(rule.getStartDate())) {
                        issues.add("Invalid startDate '" + rule.getStartDate() + "' on " + table.id() + "." + col.name()
                                + " (expected YYYY-MM-DD or expression like TODAY-5m, TODAY-1d)");
                    }
                    if (rule.getEndDate() != null && !rule.getEndDate().isBlank()
                            && !DynamicDateParser.isValid(rule.getEndDate())) {
                        issues.add("Invalid endDate '" + rule.getEndDate() + "' on " + table.id() + "." + col.name()
                                + " (expected YYYY-MM-DD or expression like TODAY, TODAY+30d)");
                    }
                }
                if (rule.getType() == GeneratorType.CONSTANT
                        && (col.logicalType() == LogicalType.DATE || col.logicalType() == LogicalType.TIMESTAMP)
                        && rule.getConstantValue() != null && !rule.getConstantValue().toString().isBlank()
                        && !DynamicDateParser.isValid(rule.getConstantValue().toString())) {
                    issues.add("Invalid CONSTANT date/timestamp '" + rule.getConstantValue() + "' on "
                            + table.id() + "." + col.name()
                            + " (expected YYYY-MM-DD or expression like TODAY-1d, TODAY-5m, NOW)");
                }
            }

            for (TableConfig.RollupRuleConfig rollup : tc.getRollups()) {
                if (rollup.getTargetColumn() == null || table.findColumn(rollup.getTargetColumn()).isEmpty()) {
                    issues.add("Rollup targetColumn not found: " + table.id() + "." + rollup.getTargetColumn());
                }
                Optional<TableDef> child = rollup.getChildTable() == null
                        ? Optional.empty()
                        : schema.findTable(rollup.getChildTable());
                if (child.isEmpty()) {
                    issues.add("Rollup childTable not found: " + rollup.getChildTable() + " (on " + table.id() + ")");
                } else {
                    String fn = rollup.getFunction().trim().toUpperCase(Locale.ROOT);
                    if (!Set.of("SUM", "COUNT", "MIN", "MAX", "AVG").contains(fn)) {
                        issues.add("Unsupported rollup function '" + rollup.getFunction() + "' on " + table.id());
                    }
                    if (!"COUNT".equals(fn) && (rollup.getChildColumn() == null
                            || child.get().findColumn(rollup.getChildColumn()).isEmpty())) {
                        issues.add("Rollup childColumn not found: " + child.get().id() + "." + rollup.getChildColumn());
                    }
                }
            }
        }
        return issues;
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
