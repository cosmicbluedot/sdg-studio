package dev.sdg.core.config;

import dev.sdg.core.generator.DynamicDateParser;
import dev.sdg.core.generator.SpelExpressionEvaluator;
import dev.sdg.core.plugin.PluginRegistry;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.LogicalType;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.schema.TableDef;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Validates {@link ProjectConfig} rules against a {@link SchemaModel}: project reference dates,
 * table and column rule compatibility, rollup definitions, table business rules, and project-level
 * business invariants.
 */
final class ProjectConfigRuleValidator {

    private ProjectConfigRuleValidator() {}

    static List<String> validate(SchemaModel schema, ProjectConfig config) {
        List<String> issues = new ArrayList<>();

        if (config.getReferenceDate() != null && !config.getReferenceDate().isBlank()
                && !DynamicDateParser.isValid(config.getReferenceDate())) {
            issues.add("Invalid project referenceDate '" + config.getReferenceDate()
                    + "' (use ISO YYYY-MM-DD or dynamic expression like TODAY-1d)");
        }
        if (config.getHolidayCalendar() != null) {
            validateHolidayDates(config.getHolidayCalendar().getCustomDates(), "holidayCalendar.customDates", issues);
            validateHolidayDates(config.getHolidayCalendar().getExcludeDates(), "holidayCalendar.excludeDates", issues);
        }
        if (config.getChaos() != null) {
            ChaosConfig ch = config.getChaos();
            if (!Double.isFinite(ch.getRate()) || ch.getRate() < 0.0 || ch.getRate() > 0.5) {
                issues.add("chaos.rate must be in [0.0, 0.5] (got " + ch.getRate() + ")");
            }
            if (ch.getMaxInjections() != null && ch.getMaxInjections() < 1) {
                issues.add("chaos.maxInjections must be >= 1");
            }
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

            validateColumnRules(config, table, tc, issues);
            validateRollups(schema, table, tc, issues);
            TableBusinessRuleValidator.validate(schema, config, table, tc, issues);
        }

        validateProjectInvariants(schema, config, issues);
        return issues;
    }

    private static void validateColumnRules(
            ProjectConfig config,
            TableDef table,
            TableConfig tc,
            List<String> issues
    ) {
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
                if (rule.getStartDate() != null && !rule.getStartDate().isBlank()) {
                    if (SpelExpressionEvaluator.looksLikeSpel(rule.getStartDate())) {
                        validateSpel(rule.getStartDate(), "startDate on " + table.id() + "." + col.name(), issues);
                    } else if (!DynamicDateParser.isValidDateExpressionOrRef(rule.getStartDate())) {
                        issues.add("Invalid startDate '" + rule.getStartDate() + "' on " + table.id() + "." + col.name()
                                + " (expected YYYY-MM-DD, expression like TODAY-5m, COALESCE(...), or parent.col)");
                    }
                }
                if (rule.getEndDate() != null && !rule.getEndDate().isBlank()) {
                    if (SpelExpressionEvaluator.looksLikeSpel(rule.getEndDate())) {
                        validateSpel(rule.getEndDate(), "endDate on " + table.id() + "." + col.name(), issues);
                    } else if (!DynamicDateParser.isValidDateExpressionOrRef(rule.getEndDate())) {
                        issues.add("Invalid endDate '" + rule.getEndDate() + "' on " + table.id() + "." + col.name()
                                + " (expected YYYY-MM-DD, expression like TODAY+30d, COALESCE(...), or parent.col)");
                    }
                }
            }
            if (rule.getType() == GeneratorType.TIERED_BRACKET) {
                if (rule.getInputColumn() == null || rule.getInputColumn().isBlank()
                        || table.findColumn(rule.getInputColumn()).isEmpty()) {
                    issues.add("TIERED_BRACKET inputColumn not found: "
                            + table.id() + "." + rule.getInputColumn() + " (for " + col.name() + ")");
                }
                if (rule.getBrackets().isEmpty()) {
                    issues.add("TIERED_BRACKET on " + table.id() + "." + col.name() + " must define at least one bracket");
                }
                for (int bi = 0; bi < rule.getBrackets().size(); bi++) {
                    ColumnRuleConfig.BracketTier bt = rule.getBrackets().get(bi);
                    if (bt != null && bt.getUpTo() != null && bt.getUpTo().signum() < 0) {
                        issues.add("TIERED_BRACKET tier #" + (bi + 1) + " on " + table.id() + "." + col.name()
                                + " has negative upTo threshold");
                    }
                }
            }
            if (rule.getType() == GeneratorType.COMPUTED && rule.getExpression() != null) {
                validateSpel(rule.getExpression(), "COMPUTED expression on " + table.id() + "." + col.name(), issues);
            }
            if (rule.getType() == GeneratorType.CONDITIONAL) {
                if (rule.getWhen() != null && !rule.getWhen().isBlank()) {
                    validateSpel(rule.getWhen(), "CONDITIONAL when on " + table.id() + "." + col.name(), issues);
                }
                if (rule.getCases() != null) {
                    for (int ci = 0; ci < rule.getCases().size(); ci++) {
                        ColumnRuleConfig.ConditionalBranch br = rule.getCases().get(ci);
                        if (br != null && br.getWhen() != null && !br.getWhen().isBlank()) {
                            validateSpel(br.getWhen(), "CONDITIONAL branch #" + (ci + 1)
                                    + " on " + table.id() + "." + col.name(), issues);
                        }
                    }
                }
            }
            if (rule.getType() == GeneratorType.WEIGHTED_MIX) {
                if (rule.getVariants() == null || rule.getVariants().isEmpty()) {
                    issues.add("WEIGHTED_MIX on " + table.id() + "." + col.name() + " must define at least one variant");
                } else {
                    for (int vi = 0; vi < rule.getVariants().size(); vi++) {
                        ColumnRuleConfig.WeightedVariant v = rule.getVariants().get(vi);
                        if (v != null && v.getRule() != null
                                && v.getRule().getType() == GeneratorType.COMPUTED
                                && v.getRule().getExpression() != null) {
                            validateSpel(v.getRule().getExpression(), "WEIGHTED_MIX variant #" + (vi + 1)
                                    + " on " + table.id() + "." + col.name(), issues);
                        }
                    }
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
            if (rule.getType() == GeneratorType.CUSTOM) {
                if (rule.getCustomRuleType() == null || rule.getCustomRuleType().isBlank()) {
                    issues.add("CUSTOM rule on " + table.id() + "." + col.name() + " requires customRuleType");
                } else if (PluginRegistry.findCustomRuleProvider(rule.getCustomRuleType()).isEmpty()) {
                    issues.add("Unknown CustomRuleProvider '" + rule.getCustomRuleType()
                            + "' on " + table.id() + "." + col.name());
                }
            } else if (rule.getCustomRuleType() != null && !rule.getCustomRuleType().isBlank()
                    && PluginRegistry.findCustomRuleProvider(rule.getCustomRuleType()).isEmpty()) {
                issues.add("Unknown CustomRuleProvider '" + rule.getCustomRuleType()
                        + "' on " + table.id() + "." + col.name());
            }
        }
    }

    private static void validateRollups(
            SchemaModel schema,
            TableDef table,
            TableConfig tc,
            List<String> issues
    ) {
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
                if (!Set.of("SUM", "COUNT", "MIN", "MAX", "AVG", "FIRST", "LAST").contains(fn)) {
                    issues.add("Unsupported rollup function '" + rollup.getFunction() + "' on " + table.id());
                }
                if (!"COUNT".equals(fn) && (rollup.getChildColumn() == null
                        || child.get().findColumn(rollup.getChildColumn()).isEmpty())) {
                    issues.add("Rollup childColumn not found: " + child.get().id() + "." + rollup.getChildColumn());
                }
                if (rollup.getOrderByColumn() != null && !rollup.getOrderByColumn().isBlank()
                        && child.get().findColumn(rollup.getOrderByColumn()).isEmpty()) {
                    issues.add("Rollup orderByColumn not found: " + child.get().id() + "." + rollup.getOrderByColumn());
                }
                if (rollup.getWhere() != null && !rollup.getWhere().isBlank()) {
                    validateSpel(rollup.getWhere(), "Rollup where on " + table.id() + "." + rollup.getTargetColumn(), issues);
                }
            }
        }
    }

    private static void validateProjectInvariants(SchemaModel schema, ProjectConfig config, List<String> issues) {
        for (int i = 0; i < config.getInvariants().size(); i++) {
            BusinessInvariantConfig inv = config.getInvariants().get(i);
            String label = inv.getName() != null && !inv.getName().isBlank() ? inv.getName() : "invariant #" + (i + 1);
            if (inv.getTable() == null || inv.getTable().isBlank()) {
                issues.add("Invariant '" + label + "' must specify a table");
                continue;
            }
            Optional<TableDef> tableOpt = schema.findTable(inv.getTable());
            if (tableOpt.isEmpty()) {
                issues.add("Invariant '" + label + "' table not found: " + inv.getTable());
                continue;
            }
            TableDef table = tableOpt.get();
            if (inv.getWhen() != null && !inv.getWhen().isBlank()) {
                validateSpel(inv.getWhen(), "Invariant '" + label + "' when", issues);
            }
            switch (inv.getType()) {
                case ROW_PREDICATE -> {
                    if (inv.getExpression() == null || inv.getExpression().isBlank()) {
                        issues.add("Invariant '" + label + "' (ROW_PREDICATE) requires expression");
                    } else {
                        validateSpel(inv.getExpression(), "Invariant '" + label + "' expression", issues);
                    }
                }
                case PARENT_CHILD_CARDINALITY -> {
                    if (inv.getChildTable() == null || schema.findTable(inv.getChildTable()).isEmpty()) {
                        issues.add("Invariant '" + label + "' (PARENT_CHILD_CARDINALITY) childTable not found: " + inv.getChildTable());
                    }
                }
                case LIFECYCLE_ORDER -> {
                    if (inv.getOrderByColumn() != null && !inv.getOrderByColumn().isBlank()
                            && table.findColumn(inv.getOrderByColumn()).isEmpty()) {
                        issues.add("Invariant '" + label + "' orderByColumn not found: " + table.id() + "." + inv.getOrderByColumn());
                    }
                    if (inv.getMonotonicDateColumn() != null && !inv.getMonotonicDateColumn().isBlank()
                            && table.findColumn(inv.getMonotonicDateColumn()).isEmpty()) {
                        issues.add("Invariant '" + label + "' monotonicDateColumn not found: " + table.id() + "." + inv.getMonotonicDateColumn());
                    }
                    if (inv.getFirstMatchExpression() != null && !inv.getFirstMatchExpression().isBlank()) {
                        validateSpel(inv.getFirstMatchExpression(), "Invariant '" + label + "' firstMatchExpression", issues);
                    }
                    if (inv.getLastMatchExpression() != null && !inv.getLastMatchExpression().isBlank()) {
                        validateSpel(inv.getLastMatchExpression(), "Invariant '" + label + "' lastMatchExpression", issues);
                    }
                }
                case SIBLING_SUM -> {
                    if (inv.getSumColumn() == null || table.findColumn(inv.getSumColumn()).isEmpty()) {
                        issues.add("Invariant '" + label + "' sumColumn not found: " + table.id() + "." + inv.getSumColumn());
                    }
                    if (inv.getExpectedTotalExpression() != null && !inv.getExpectedTotalExpression().isBlank()) {
                        validateSpel(inv.getExpectedTotalExpression(), "Invariant '" + label + "' expectedTotalExpression", issues);
                    }
                }
                case LOGICAL_UNIQUE, EXCLUSIVE_GROUP -> {
                    if (inv.getColumns().isEmpty()) {
                        issues.add("Invariant '" + label + "' (" + inv.getType() + ") requires columns");
                    }
                    for (String c : inv.getColumns()) {
                        if (table.findColumn(c).isEmpty()) {
                            issues.add("Invariant '" + label + "' column not found: " + table.id() + "." + c);
                        }
                    }
                }
                case SCOPED_FK -> {
                    if (inv.getFkColumns().isEmpty()) {
                        issues.add("Invariant '" + label + "' (SCOPED_FK) requires fkColumns");
                    }
                    if (inv.getLocalColumn() == null || table.findColumn(inv.getLocalColumn()).isEmpty()) {
                        issues.add("Invariant '" + label + "' localColumn not found: " + table.id() + "." + inv.getLocalColumn());
                    }
                    if (inv.getMatchColumn() == null || inv.getMatchColumn().isBlank()) {
                        issues.add("Invariant '" + label + "' (SCOPED_FK) requires matchColumn");
                    }
                }
                case STATE_MACHINE -> {
                    if (inv.getStateColumn() == null || table.findColumn(inv.getStateColumn()).isEmpty()) {
                        issues.add("Invariant '" + label + "' stateColumn not found: " + table.id() + "." + inv.getStateColumn());
                    }
                    if (inv.getOrderByColumn() != null && !inv.getOrderByColumn().isBlank()
                            && table.findColumn(inv.getOrderByColumn()).isEmpty()) {
                        issues.add("Invariant '" + label + "' orderByColumn not found: " + table.id() + "." + inv.getOrderByColumn());
                    }
                    if (inv.getMonotonicDateColumn() != null && !inv.getMonotonicDateColumn().isBlank()
                            && table.findColumn(inv.getMonotonicDateColumn()).isEmpty()) {
                        issues.add("Invariant '" + label + "' monotonicDateColumn not found: " + table.id() + "." + inv.getMonotonicDateColumn());
                    }
                }
                case NON_OVERLAPPING_RANGE -> {
                    if (inv.getStartColumn() == null || table.findColumn(inv.getStartColumn()).isEmpty()) {
                        issues.add("Invariant '" + label + "' startColumn not found: " + table.id() + "." + inv.getStartColumn());
                    }
                    if (inv.getEndColumn() == null || table.findColumn(inv.getEndColumn()).isEmpty()) {
                        issues.add("Invariant '" + label + "' endColumn not found: " + table.id() + "." + inv.getEndColumn());
                    }
                }
            }
        }
    }

    static void validateSpel(String expression, String contextLabel, List<String> issues) {
        SpelExpressionEvaluator.SHARED.validateSyntax(expression)
                .ifPresent(err -> issues.add(contextLabel + ": " + err));
    }

    private static void validateHolidayDates(List<String> dates, String fieldName, List<String> issues) {
        if (dates == null) return;
        for (String d : dates) {
            if (d == null || d.isBlank()) continue;
            try {
                java.time.LocalDate.parse(d.trim());
            } catch (Exception ex) {
                issues.add(fieldName + " invalid ISO date (expected YYYY-MM-DD): " + d);
            }
        }
    }
}
