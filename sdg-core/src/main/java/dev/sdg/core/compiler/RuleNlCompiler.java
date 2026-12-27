package dev.sdg.core.compiler;

import dev.sdg.core.api.PublicApi;
import dev.sdg.core.config.BusinessInvariantConfig;
import dev.sdg.core.config.ChaosConfig;
import dev.sdg.core.config.ColumnRuleConfig;
import dev.sdg.core.config.HolidayCalendarConfig;
import dev.sdg.core.config.LedgerAccumulatorConfig;
import dev.sdg.core.config.LifecycleChainConfig;
import dev.sdg.core.config.MaskingConfig;
import dev.sdg.core.config.NonOverlappingRangeConfig;
import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.ProjectConfigLoader;
import dev.sdg.core.config.ScopedForeignKeyConfig;
import dev.sdg.core.config.SiblingSplitConfig;
import dev.sdg.core.config.StateMachineConfig;
import dev.sdg.core.config.SubsetConfig;
import dev.sdg.core.config.TableConfig;
import dev.sdg.core.config.ValidationIssue;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.schema.TableDef;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Deterministic, zero-LLM natural-language-to-YAML rule compiler grounded against a
 * {@link SchemaModel} and validated through {@link ProjectConfigLoader#validateDetailed}.
 */
@PublicApi
public final class RuleNlCompiler {

    public record CompileRuleResult(
            boolean matched,
            String summary,
            String ruleKind,
            String targetTable,
            List<String> targetColumns,
            ProjectConfig candidateConfig,
            String patchYaml,
            List<ValidationIssue> issues,
            double confidence,
            List<String> warnings
    ) {}

    private static final tools.jackson.dataformat.yaml.YAMLMapper PATCH_YAML =
            tools.jackson.dataformat.yaml.YAMLMapper.builder().build();
    private final ProjectConfigLoader configLoader = new ProjectConfigLoader();

    public CompileRuleResult compile(SchemaModel schema, String prompt) {
        return compile(schema, null, prompt, null);
    }

    public CompileRuleResult compile(SchemaModel schema, ProjectConfig baseConfig, String prompt) {
        return compile(schema, baseConfig, prompt, null);
    }

    public CompileRuleResult compile(
            SchemaModel schema,
            ProjectConfig baseConfig,
            String prompt,
            String tableHint
    ) {
        Objects.requireNonNull(schema, "schema must not be null");
        String trimmedPrompt = prompt == null ? "" : prompt.trim();
        ProjectConfig candidate = cloneOrNewConfig(schema, baseConfig);
        if (trimmedPrompt.isBlank()) {
            return unmatched(candidate, "Rule prompt must not be blank.", List.of("Provide a non-empty rule description."));
        }

        List<String> warnings = new ArrayList<>();
        TableDef targetTable = RuleNlAstParser.resolveTargetTable(schema, trimmedPrompt, tableHint);
        List<ColumnDef> mentionedCols = RuleNlAstParser.findMentionedColumns(targetTable, trimmedPrompt);
        List<String> colNames = mentionedCols.stream().map(ColumnDef::name).toList();
        String tableKey = targetTable != null ? resolveConfigTableKey(candidate, targetTable) : null;

        // 1. Project-wide HolidayCalendarConfig
        HolidayCalendarConfig holiday = RuleNlAstParser.tryCompileHolidayCalendar(trimmedPrompt);
        if (holiday != null) {
            candidate.setHolidayCalendar(holiday);
            Map<String, Object> patch = Map.of("holidayCalendar", holiday);
            return buildResult(schema, candidate, patch, "HolidayCalendarConfig", null, List.of(),
                    "Configured project holiday calendar (" + holiday.getPresets() + ")", 0.90, warnings);
        }

        // 2. Project-wide ChaosConfig
        ChaosConfig chaos = RuleNlAstParser.tryCompileChaos(schema, trimmedPrompt);
        if (chaos != null) {
            candidate.setChaos(chaos);
            Map<String, Object> patch = Map.of("chaos", chaos);
            return buildResult(schema, candidate, patch, "ChaosConfig", null, List.of(),
                    "Configured outer-loop chaos injection (rate=" + chaos.getRate() + ", modes=" + chaos.getModes() + ")",
                    0.88, warnings);
        }

        // 3. Project-wide SubsetConfig
        SubsetConfig subset = RuleNlAstParser.tryCompileSubset(targetTable, trimmedPrompt);
        if (subset != null && targetTable != null) {
            MaskingConfig mc = candidate.getMasking() != null ? candidate.getMasking() : new MaskingConfig();
            mc.setSubset(subset);
            candidate.setMasking(mc);
            Map<String, Object> patch = Map.of("masking", Map.of("subset", subset));
            return buildResult(schema, candidate, patch, "SubsetConfig", tableKey, List.of(),
                    "Configured relational subset anchored on " + tableKey, 0.88, warnings);
        }

        if (targetTable == null) {
            return unmatched(candidate,
                    "Could not resolve a target table from prompt or tableHint.",
                    List.of("Mention a table name from the schema (e.g. 'on orders') or pass tableHint."));
        }

        TableConfig tc = candidate.getTables().computeIfAbsent(tableKey, _ -> new TableConfig());

        // 4. AssertionConfig
        ProjectConfig.AssertionConfig assertion = RuleNlAstParser.tryCompileAssertion(targetTable, mentionedCols, trimmedPrompt);
        if (assertion != null) {
            List<ProjectConfig.AssertionConfig> list = new ArrayList<>(candidate.getAssertions());
            list.add(assertion);
            candidate.setAssertions(list);
            Map<String, Object> patch = Map.of("assertions", List.of(assertion));
            List<String> cols = assertion.getColumn() != null ? List.of(assertion.getColumn()) : List.of();
            return buildResult(schema, candidate, patch, "AssertionConfig", tableKey, cols,
                    "Added quality assertion '" + assertion.getName() + "' on " + tableKey, 0.90, warnings);
        }

        // 5. SiblingSplitConfig
        SiblingSplitConfig split = RuleNlRelationalParser.tryCompileSiblingSplit(targetTable, mentionedCols, trimmedPrompt);
        if (split != null) {
            List<SiblingSplitConfig> splits = new ArrayList<>(tc.getSiblingSplits());
            splits.add(split);
            tc.setSiblingSplits(splits);
            Map<String, Object> patch = Map.of("tables", Map.of(tableKey, Map.of("siblingSplits", List.of(split))));
            return buildResult(schema, candidate, patch, "SiblingSplitConfig", tableKey, List.of(split.getColumn()),
                    "Added sibling split (" + split.getMode() + ") on " + tableKey + "." + split.getColumn(), 0.88, warnings);
        }

        // 6. LedgerAccumulatorConfig
        LedgerAccumulatorConfig acc = RuleNlRelationalParser.tryCompileLedgerAccumulator(targetTable, mentionedCols, trimmedPrompt);
        if (acc != null) {
            List<LedgerAccumulatorConfig> accs = new ArrayList<>(tc.getStateAccumulators());
            accs.add(acc);
            tc.setStateAccumulators(accs);
            Map<String, Object> patch = Map.of("tables", Map.of(tableKey, Map.of("stateAccumulators", List.of(acc))));
            List<String> cols = acc.getBalanceBeforeColumn() != null
                    ? List.of(acc.getDeltaColumn(), acc.getBalanceBeforeColumn(), acc.getBalanceAfterColumn())
                    : List.of(acc.getDeltaColumn(), acc.getBalanceAfterColumn());
            return buildResult(schema, candidate, patch, "LedgerAccumulatorConfig", tableKey, cols,
                    "Added running-balance ledger accumulator on " + tableKey, 0.88, warnings);
        }

        // 7. NonOverlappingRangeConfig
        NonOverlappingRangeConfig nr = RuleNlRelationalParser.tryCompileNonOverlapping(targetTable, mentionedCols, trimmedPrompt);
        if (nr != null) {
            List<NonOverlappingRangeConfig> nrs = new ArrayList<>(tc.getNonOverlappingRanges());
            nrs.add(nr);
            tc.setNonOverlappingRanges(nrs);
            Map<String, Object> patch = Map.of("tables", Map.of(tableKey, Map.of("nonOverlappingRanges", List.of(nr))));
            return buildResult(schema, candidate, patch, "NonOverlappingRangeConfig", tableKey,
                    List.of(nr.getStartColumn(), nr.getEndColumn()),
                    "Added non-overlapping range rule (" + nr.getStartColumn() + ".." + nr.getEndColumn() + ") on " + tableKey,
                    0.90, warnings);
        }

        // 8. ScopedForeignKeyConfig
        ScopedForeignKeyConfig sfk = RuleNlRelationalParser.tryCompileScopedFk(targetTable, mentionedCols, trimmedPrompt);
        if (sfk != null) {
            List<ScopedForeignKeyConfig> sfks = new ArrayList<>(tc.getScopedForeignKeys());
            sfks.add(sfk);
            tc.setScopedForeignKeys(sfks);
            Map<String, Object> patch = Map.of("tables", Map.of(tableKey, Map.of("scopedForeignKeys", List.of(sfk))));
            return buildResult(schema, candidate, patch, "ScopedForeignKeyConfig", tableKey, sfk.getFkColumns(),
                    "Added same-owner scoped FK on " + tableKey + " matching " + sfk.getLocalColumn(), 0.86, warnings);
        }

        // 9. StateMachineConfig
        StateMachineConfig sm = RuleNlRelationalParser.tryCompileStateMachine(targetTable, mentionedCols, trimmedPrompt);
        if (sm != null) {
            tc.setStateMachine(sm);
            Map<String, Object> patch = Map.of("tables", Map.of(tableKey, Map.of("stateMachine", sm)));
            return buildResult(schema, candidate, patch, "StateMachineConfig", tableKey, List.of(sm.getStateColumn()),
                    "Configured state machine on " + tableKey + "." + sm.getStateColumn(), 0.85, warnings);
        }

        // 10. LifecycleChainConfig
        LifecycleChainConfig lc = RuleNlRelationalParser.tryCompileLifecycleChain(targetTable, mentionedCols, trimmedPrompt);
        if (lc != null) {
            tc.setLifecycleChain(lc);
            Map<String, Object> patch = Map.of("tables", Map.of(tableKey, Map.of("lifecycleChain", lc)));
            return buildResult(schema, candidate, patch, "LifecycleChainConfig", tableKey, colNames,
                    "Configured ordered lifecycle chain on " + tableKey, 0.82, warnings);
        }

        // 11. BusinessInvariantConfig
        BusinessInvariantConfig inv = RuleNlAstParser.tryCompileInvariant(schema, targetTable, mentionedCols, trimmedPrompt);
        if (inv != null) {
            List<BusinessInvariantConfig> invs = new ArrayList<>(candidate.getInvariants());
            invs.add(inv);
            candidate.setInvariants(invs);
            Map<String, Object> patch = Map.of("invariants", List.of(inv));
            return buildResult(schema, candidate, patch, "BusinessInvariantConfig", tableKey, colNames,
                    "Added " + inv.getType() + " invariant '" + inv.getName() + "' on " + tableKey, 0.90, warnings);
        }

        // 12. ColumnRuleConfig
        ColumnRuleConfig colRule = RuleNlAstParser.tryCompileColumnRule(targetTable, mentionedCols, trimmedPrompt);
        if (colRule != null && !mentionedCols.isEmpty()) {
            String colName = mentionedCols.getFirst().name();
            tc.getColumns().put(colName, colRule);
            Map<String, Object> patch = Map.of("tables", Map.of(tableKey, Map.of("columns", Map.of(colName, colRule))));
            return buildResult(schema, candidate, patch, "ColumnRuleConfig", tableKey, List.of(colName),
                    "Configured " + colRule.getType() + " rule on " + tableKey + "." + colName, 0.92, warnings);
        }

        return unmatched(candidate,
                "Could not compile prompt into a schema-grounded rule for table " + tableKey + ".",
                List.of("Try specifying a column name and constraint, e.g. 'amount between 10 and 500 on orders' or 'assert at least 50 rows in orders'."));
    }

    private CompileRuleResult buildResult(
            SchemaModel schema,
            ProjectConfig candidate,
            Map<String, Object> patchObject,
            String ruleKind,
            String targetTable,
            List<String> targetColumns,
            String summary,
            double confidence,
            List<String> warnings
    ) {
        List<ValidationIssue> issues = configLoader.validateDetailed(schema, candidate);
        String patchYaml = toCleanYaml(patchObject);
        return new CompileRuleResult(
                true, summary, ruleKind, targetTable, List.copyOf(targetColumns),
                candidate, patchYaml, issues, confidence, List.copyOf(warnings));
    }

    private static CompileRuleResult unmatched(ProjectConfig candidate, String summary, List<String> warnings) {
        return new CompileRuleResult(
                false, summary, "NONE", null, List.of(),
                candidate, "", List.of(), 0.0, warnings);
    }

    private ProjectConfig cloneOrNewConfig(SchemaModel schema, ProjectConfig baseConfig) {
        if (baseConfig == null) {
            ProjectConfig fresh = new ProjectConfig();
            fresh.setDialect(schema.dialect());
            return fresh;
        }
        ProjectConfig copy = configLoader.parseYaml(configLoader.toYaml(baseConfig));
        if (copy.getTables() == null) copy.setTables(new LinkedHashMap<>());
        return copy;
    }

    private static String resolveConfigTableKey(ProjectConfig cfg, TableDef table) {
        for (String key : cfg.getTables().keySet()) {
            if (key.equalsIgnoreCase(table.id().qualifiedName())
                    || key.equalsIgnoreCase(table.id().sqlName())
                    || (table.id().dataSource() == null && key.equalsIgnoreCase(table.id().name()))) {
                return key;
            }
        }
        return table.id().qualifiedName();
    }

    private String toCleanYaml(Map<String, Object> patchObject) {
        String raw = PATCH_YAML.writeValueAsString(patchObject);
        return raw.startsWith("---\n") ? raw.substring(4) : raw;
    }
}
