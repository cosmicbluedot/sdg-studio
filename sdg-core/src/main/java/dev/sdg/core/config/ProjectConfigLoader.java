package dev.sdg.core.config;

import dev.sdg.core.api.PublicApi;
import dev.sdg.core.generator.DynamicDateParser;
import dev.sdg.core.generator.SpelExpressionEvaluator;
import dev.sdg.core.parser.DatabaseProfiler;
import dev.sdg.core.schema.*;
import org.snakeyaml.engine.v2.api.LoadSettings;
import tools.jackson.dataformat.yaml.YAMLFactory;
import tools.jackson.dataformat.yaml.YAMLMapper;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/**
 * Loads, saves, validates, and auto-populates {@link ProjectConfig} workspaces ({@code sdg-project.yaml}).
 */
@PublicApi
public final class ProjectConfigLoader {

    private static final int MAX_YAML_CODE_POINTS = 64 * 1024 * 1024;
    private final YAMLMapper yamlMapper = YAMLMapper.builder(YAMLFactory.builder()
            .loadSettings(LoadSettings.builder().setCodePointLimit(MAX_YAML_CODE_POINTS).build()).build()).build();

    public ProjectConfigLoader() {}

    public ProjectConfig load(Path yamlPath) throws IOException { return yamlMapper.readValue(Files.readString(yamlPath), ProjectConfig.class); }

    public ProjectConfig parseYaml(String yamlContent) { return yamlMapper.readValue(yamlContent, ProjectConfig.class); }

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
        List<String> legacyErrors = validateLegacy(schema, config);
        List<ValidationIssue> conflictIssues = RuleConflictAnalyzer.analyze(schema, config);
        Map<String, ValidationIssue> nullRateByCol = new LinkedHashMap<>();
        for (ValidationIssue vi : conflictIssues) {
            if ("NULL_RATE_ON_NOT_NULL".equals(vi.code()) && vi.table() != null && vi.column() != null) {
                nullRateByCol.put((vi.table() + "." + vi.column()).toLowerCase(Locale.ROOT), vi);
            }
        }
        Set<ValidationIssue> emittedInPlace = Collections.newSetFromMap(new IdentityHashMap<>());
        List<ValidationIssue> all = new ArrayList<>(legacyErrors.size() + conflictIssues.size());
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

    private List<String> validateLegacy(SchemaModel schema, ProjectConfig config) {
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
                    if (rule.getStartDate() != null && !rule.getStartDate().isBlank()) {
                        if (SpelExpressionEvaluator.looksLikeSpel(rule.getStartDate())) {
                            validateSpel(rule.getStartDate(), "startDate on " + table.id() + "." + col.name(), issues);
                        } else if (!DynamicDateParser.isValid(rule.getStartDate())) {
                            issues.add("Invalid startDate '" + rule.getStartDate() + "' on " + table.id() + "." + col.name()
                                    + " (expected YYYY-MM-DD, expression like TODAY-5m, or #parent['col'])");
                        }
                    }
                    if (rule.getEndDate() != null && !rule.getEndDate().isBlank()) {
                        if (SpelExpressionEvaluator.looksLikeSpel(rule.getEndDate())) {
                            validateSpel(rule.getEndDate(), "endDate on " + table.id() + "." + col.name(), issues);
                        } else if (!DynamicDateParser.isValid(rule.getEndDate())) {
                            issues.add("Invalid endDate '" + rule.getEndDate() + "' on " + table.id() + "." + col.name()
                                    + " (expected YYYY-MM-DD, expression like TODAY+30d, or #parent['col'])");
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

            validateTableBusinessRules(schema, table, tc, issues);
        }

        validateProjectInvariants(schema, config, issues);
        return issues;
    }

    private void validateTableBusinessRules(
            SchemaModel schema,
            TableDef table,
            TableConfig tc,
            List<String> issues
    ) {
        // 1. Parent-conditioned child cardinality rules
        for (int i = 0; i < tc.getParentCardinalityRules().size(); i++) {
            ParentCardinalityRuleConfig r = tc.getParentCardinalityRules().get(i);
            String label = r.getName() != null && !r.getName().isBlank() ? r.getName() : "rule #" + (i + 1);
            if (r.getMinPerParent() < 0) {
                issues.add("parentCardinalityRules '" + label + "' on " + table.id() + ": minPerParent must be >= 0");
            }
            if (r.getMaxPerParent() < r.getMinPerParent()) {
                issues.add("parentCardinalityRules '" + label + "' on " + table.id()
                        + ": maxPerParent (" + r.getMaxPerParent() + ") < minPerParent (" + r.getMinPerParent() + ")");
            }
            if (r.getWhen() != null && !r.getWhen().isBlank()) {
                validateSpel(r.getWhen(), "parentCardinalityRules '" + label + "' on " + table.id(), issues);
            }
            for (String ovCol : r.getColumnOverrides().keySet()) {
                if (table.findColumn(ovCol).isEmpty()) {
                    issues.add("parentCardinalityRules '" + label + "' override column not found: " + table.id() + "." + ovCol);
                }
            }
        }

        // 2. Ordered lifecycle / event chains & per-parent slots
        LifecycleChainConfig lc = tc.getLifecycleChain();
        if (lc != null) {
            if (lc.getParentTable() != null && !lc.getParentTable().isBlank()
                    && schema.findTable(lc.getParentTable()).isEmpty()) {
                issues.add("lifecycleChain parentTable not found: " + lc.getParentTable() + " (on " + table.id() + ")");
            }
            if (lc.getSequenceColumn() != null && !lc.getSequenceColumn().isBlank()
                    && table.findColumn(lc.getSequenceColumn()).isEmpty()) {
                issues.add("lifecycleChain sequenceColumn not found: " + table.id() + "." + lc.getSequenceColumn());
            }
            if (lc.getDateColumn() != null && !lc.getDateColumn().isBlank()
                    && table.findColumn(lc.getDateColumn()).isEmpty()) {
                issues.add("lifecycleChain dateColumn not found: " + table.id() + "." + lc.getDateColumn());
            }
            if (lc.getAnchorDateExpression() != null && !lc.getAnchorDateExpression().isBlank()) {
                if (SpelExpressionEvaluator.looksLikeSpel(lc.getAnchorDateExpression())) {
                    validateSpel(lc.getAnchorDateExpression(), "lifecycleChain anchorDateExpression on " + table.id(), issues);
                } else if (!DynamicDateParser.isValid(lc.getAnchorDateExpression())) {
                    issues.add("Invalid lifecycleChain anchorDateExpression '" + lc.getAnchorDateExpression() + "' on " + table.id());
                }
            }
            if (lc.getSteps().isEmpty()) {
                issues.add("lifecycleChain on " + table.id() + " must define at least one step");
            }
            for (int i = 0; i < lc.getSteps().size(); i++) {
                LifecycleChainConfig.LifecycleStepConfig step = lc.getSteps().get(i);
                String label = step.getName() != null && !step.getName().isBlank() ? step.getName() : "step #" + (i + 1);
                if (step.getMinCount() < 0 || step.getMaxCount() < step.getMinCount()) {
                    issues.add("lifecycleChain step '" + label + "' on " + table.id()
                            + ": invalid count bounds [" + step.getMinCount() + ", " + step.getMaxCount() + "]");
                }
                if (step.getProbability() != null && (step.getProbability() < 0.0 || step.getProbability() > 1.0)) {
                    issues.add("lifecycleChain step '" + label + "' on " + table.id() + ": probability must be in [0.0, 1.0]");
                }
                if (step.getDayGapMax() < step.getDayGapMin()) {
                    issues.add("lifecycleChain step '" + label + "' on " + table.id()
                            + ": dayGapMax (" + step.getDayGapMax() + ") < dayGapMin (" + step.getDayGapMin() + ")");
                }
                if (step.getWhen() != null && !step.getWhen().isBlank()) {
                    validateSpel(step.getWhen(), "lifecycleChain step '" + label + "' when on " + table.id(), issues);
                }
                for (String ovCol : step.getColumnOverrides().keySet()) {
                    if (table.findColumn(ovCol).isEmpty()) {
                        issues.add("lifecycleChain step '" + label + "' override column not found: " + table.id() + "." + ovCol);
                    }
                }
            }
        }

        // 3. Sibling splits (exact allocation sums & double-entry balanced pairs)
        for (int i = 0; i < tc.getSiblingSplits().size(); i++) {
            SiblingSplitConfig split = tc.getSiblingSplits().get(i);
            String label = split.getName() != null && !split.getName().isBlank() ? split.getName() : "split #" + (i + 1);
            if (split.getColumn() == null || table.findColumn(split.getColumn()).isEmpty()) {
                issues.add("siblingSplits '" + label + "' column not found: " + table.id() + "." + split.getColumn());
            }
            String mode = split.getMode().trim().toUpperCase(Locale.ROOT);
            if (!Set.of("PARTITION", "BALANCED_PAIRS").contains(mode)) {
                issues.add("siblingSplits '" + label + "' unsupported mode '" + split.getMode() + "' (use PARTITION or BALANCED_PAIRS)");
            }
            if ("PARTITION".equals(mode) && split.getTargetTotal() == null
                    && (split.getTargetTotalExpression() == null || split.getTargetTotalExpression().isBlank())) {
                issues.add("siblingSplits '" + label + "' on " + table.id()
                        + " requires targetTotal or targetTotalExpression");
            }
            if (split.getTargetTotalExpression() != null && !split.getTargetTotalExpression().isBlank()) {
                validateSpel(split.getTargetTotalExpression(), "siblingSplits '" + label + "' targetTotalExpression on " + table.id(), issues);
            }
            if (split.getDebitCreditColumn() != null && !split.getDebitCreditColumn().isBlank()
                    && table.findColumn(split.getDebitCreditColumn()).isEmpty()) {
                issues.add("siblingSplits '" + label + "' debitCreditColumn not found: " + table.id() + "." + split.getDebitCreditColumn());
            }
        }

        // 4. Exclusive groups (XOR / exclusive-arc FKs)
        for (int i = 0; i < tc.getExclusiveGroups().size(); i++) {
            ExclusiveGroupConfig eg = tc.getExclusiveGroups().get(i);
            String label = eg.getName() != null && !eg.getName().isBlank() ? eg.getName() : "exclusiveGroup #" + (i + 1);
            if (eg.getColumns().size() < 2) {
                issues.add("exclusiveGroups '" + label + "' on " + table.id() + " must list at least 2 columns");
            }
            for (String colName : eg.getColumns()) {
                Optional<ColumnDef> col = table.findColumn(colName);
                if (col.isEmpty()) {
                    issues.add("exclusiveGroups '" + label + "' column not found: " + table.id() + "." + colName);
                } else if (!col.get().nullable()) {
                    issues.add("exclusiveGroups '" + label + "' column " + table.id() + "." + colName
                            + " must be nullable so unselected branches can be NULL");
                }
            }
            if (!eg.getWeights().isEmpty() && eg.getWeights().size() != eg.getColumns().size()) {
                issues.add("exclusiveGroups '" + label + "' on " + table.id()
                        + ": weights count must match columns count");
            }
        }

        // 5. Logical & filtered unique keys
        for (int i = 0; i < tc.getLogicalUniqueKeys().size(); i++) {
            LogicalUniqueKeyConfig luk = tc.getLogicalUniqueKeys().get(i);
            String label = luk.getName() != null && !luk.getName().isBlank() ? luk.getName() : "logicalUniqueKey #" + (i + 1);
            if (luk.getColumns().isEmpty()) {
                issues.add("logicalUniqueKeys '" + label + "' on " + table.id() + " must list at least 1 column");
            }
            for (String colName : luk.getColumns()) {
                if (table.findColumn(colName).isEmpty()) {
                    issues.add("logicalUniqueKeys '" + label + "' column not found: " + table.id() + "." + colName);
                }
            }
            if (luk.getWhere() != null && !luk.getWhere().isBlank()) {
                validateSpel(luk.getWhere(), "logicalUniqueKeys '" + label + "' where on " + table.id(), issues);
            }
        }

        // 6. Generation-time row invariants
        for (int i = 0; i < tc.getRowInvariants().size(); i++) {
            RowInvariantConfig ri = tc.getRowInvariants().get(i);
            String label = ri.getName() != null && !ri.getName().isBlank() ? ri.getName() : "rowInvariant #" + (i + 1);
            if (ri.getExpression() == null || ri.getExpression().isBlank()) {
                issues.add("rowInvariants '" + label + "' on " + table.id() + " requires a non-blank SpEL expression");
            } else {
                validateSpel(ri.getExpression(), "rowInvariants '" + label + "' on " + table.id(), issues);
            }
        }

        // 7. Self-referencing hierarchy depth
        if (tc.getSelfRefHierarchy() != null) {
            SelfRefHierarchyConfig sh = tc.getSelfRefHierarchy();
            if (sh.getMaxDepth() != null && sh.getMaxDepth() < 1) {
                issues.add("selfRefHierarchy maxDepth on " + table.id() + " must be >= 1");
            }
            if (sh.getRootRate() != null && (sh.getRootRate() < 0.0 || sh.getRootRate() > 1.0)) {
                issues.add("selfRefHierarchy rootRate on " + table.id() + " must be in [0.0, 1.0]");
            }
        }

        // 8. Scoped / diamond-consistent ("same-owner") foreign keys
        for (int i = 0; i < tc.getScopedForeignKeys().size(); i++) {
            ScopedForeignKeyConfig sfk = tc.getScopedForeignKeys().get(i);
            String label = sfk.getName() != null && !sfk.getName().isBlank() ? sfk.getName() : "scopedForeignKey #" + (i + 1);
            if (sfk.getFkColumns().isEmpty()) {
                issues.add("scopedForeignKeys '" + label + "' on " + table.id() + " must specify fkColumns");
                continue;
            }
            for (String c : sfk.getFkColumns()) {
                if (table.findColumn(c).isEmpty()) {
                    issues.add("scopedForeignKeys '" + label + "' fkColumn not found: " + table.id() + "." + c);
                }
            }
            if (sfk.getLocalColumn() == null || sfk.getLocalColumn().isBlank()
                    || table.findColumn(sfk.getLocalColumn()).isEmpty()) {
                issues.add("scopedForeignKeys '" + label + "' localColumn not found: " + table.id() + "." + sfk.getLocalColumn());
            }
            if (sfk.getMatchColumn() == null || sfk.getMatchColumn().isBlank()) {
                issues.add("scopedForeignKeys '" + label + "' on " + table.id() + " must specify matchColumn");
            }
        }

        // 9. Branching State Machine (Markov workflow lifecycle)
        if (tc.getStateMachine() != null) {
            StateMachineConfig sm = tc.getStateMachine();
            if (sm.getStateColumn() == null || sm.getStateColumn().isBlank()
                    || table.findColumn(sm.getStateColumn()).isEmpty()) {
                issues.add("stateMachine stateColumn not found: " + table.id() + "." + sm.getStateColumn());
            }
            if (sm.getSequenceColumn() != null && !sm.getSequenceColumn().isBlank()
                    && table.findColumn(sm.getSequenceColumn()).isEmpty()) {
                issues.add("stateMachine sequenceColumn not found: " + table.id() + "." + sm.getSequenceColumn());
            }
            if (sm.getDateColumn() != null && !sm.getDateColumn().isBlank()
                    && table.findColumn(sm.getDateColumn()).isEmpty()) {
                issues.add("stateMachine dateColumn not found: " + table.id() + "." + sm.getDateColumn());
            }
            if (sm.getAnchorDateExpression() != null && !sm.getAnchorDateExpression().isBlank()
                    && sm.getAnchorDateExpression().contains("#")) {
                validateSpel(sm.getAnchorDateExpression(), "stateMachine anchorDateExpression on " + table.id(), issues);
            }
            if (sm.getStates().isEmpty()) {
                issues.add("stateMachine on " + table.id() + " must define at least one state");
            } else {
                Set<String> declaredStates = new HashSet<>();
                for (StateMachineConfig.StateConfig st : sm.getStates()) {
                    if (st.getName() == null || st.getName().isBlank()) {
                        issues.add("stateMachine on " + table.id() + " has a state with blank name");
                    } else {
                        declaredStates.add(st.getName());
                    }
                }
                if (sm.getInitialState() == null || !declaredStates.contains(sm.getInitialState())) {
                    issues.add("stateMachine initialState '" + sm.getInitialState() + "' on " + table.id() + " is not in states[]");
                }
                for (StateMachineConfig.StateConfig st : sm.getStates()) {
                    for (StateMachineConfig.TransitionConfig tr : st.getTransitions()) {
                        if (tr.getTo() == null || !declaredStates.contains(tr.getTo())) {
                            issues.add("stateMachine transition target '" + tr.getTo() + "' from '" + st.getName()
                                    + "' on " + table.id() + " is not declared in states[]");
                        }
                        if (tr.getWhen() != null && !tr.getWhen().isBlank()) {
                            validateSpel(tr.getWhen(), "stateMachine transition '" + st.getName() + "->" + tr.getTo() + "' when on " + table.id(), issues);
                        }
                    }
                }
            }
        }

        // 10. Non-overlapping date/timestamp interval schedules
        for (int i = 0; i < tc.getNonOverlappingRanges().size(); i++) {
            NonOverlappingRangeConfig nr = tc.getNonOverlappingRanges().get(i);
            String label = nr.getName() != null && !nr.getName().isBlank() ? nr.getName() : "nonOverlappingRange #" + (i + 1);
            if (nr.getStartColumn() == null || table.findColumn(nr.getStartColumn()).isEmpty()) {
                issues.add("nonOverlappingRanges '" + label + "' startColumn not found: " + table.id() + "." + nr.getStartColumn());
            }
            if (nr.getEndColumn() == null || table.findColumn(nr.getEndColumn()).isEmpty()) {
                issues.add("nonOverlappingRanges '" + label + "' endColumn not found: " + table.id() + "." + nr.getEndColumn());
            }
            for (String pc : nr.getPartitionColumns()) {
                if (table.findColumn(pc).isEmpty()) {
                    issues.add("nonOverlappingRanges '" + label + "' partitionColumn not found: " + table.id() + "." + pc);
                }
            }
            if (nr.getAnchorDateExpression() != null && !nr.getAnchorDateExpression().isBlank()
                    && nr.getAnchorDateExpression().contains("#")) {
                validateSpel(nr.getAnchorDateExpression(), "nonOverlappingRanges '" + label + "' anchorDateExpression on " + table.id(), issues);
            }
            for (String bd : nr.getBlackoutDates()) {
                try {
                    java.time.LocalDate.parse(bd.trim());
                } catch (Exception ex) {
                    issues.add("nonOverlappingRanges '" + label + "' invalid blackoutDate (expected YYYY-MM-DD): " + bd);
                }
            }
        }
    }

    private void validateProjectInvariants(SchemaModel schema, ProjectConfig config, List<String> issues) {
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

    private static void validateSpel(String expression, String contextLabel, List<String> issues) {
        SpelExpressionEvaluator.SHARED.validateSyntax(expression)
                .ifPresent(err -> issues.add(contextLabel + ": " + err));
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
