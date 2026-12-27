package dev.sdg.core.generator;

import dev.sdg.core.config.*;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.LogicalType;
import dev.sdg.core.schema.TableId;
import dev.sdg.core.stats.DistributionFactory;
import dev.sdg.core.stats.HolidayCalendarBitset;
import dev.sdg.core.stats.UniformDistribution;
import dev.sdg.core.stats.UnivariateDistribution;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.SplittableRandom;

/**
 * Cold setup and stage-support helpers extracted from {@link TableExecutionContext} and
 * {@link RowStageExecutor} to keep both classes compact and well under LOC limits.
 */
final class TableFeatureHelper {

    private TableFeatureHelper() {}

    static boolean computeNeedsParentContext(TableExecutionContext ctx, InvariantEvaluator invariantEvaluator) {
        if ((invariantEvaluator != null && invariantEvaluator.hasMonitorsForTable(ctx.tableId))
                || ctx.copulaRuntime.hasCopulas() || !ctx.intervalPlanner.isEmpty() || !ctx.driftTracker.isEmpty()
                || !ctx.catDepSampler.isEmpty() || ctx.nullGroupEnforcer.hasConditional() || ctx.hasRowInvariants
                || !ctx.tc.getScenarios().isEmpty() || !ctx.tc.getParentCardinalityRules().isEmpty()
                || ctx.tc.getLifecycleChain() != null || ctx.tc.getStateMachine() != null
                || !ctx.ledgerEngine.isEmpty() || !ctx.multiHopResolver.isEmpty()) {
            return true;
        }
        for (SiblingSplitConfig sp : ctx.tc.getSiblingSplits()) {
            if (sp != null && sp.getWhen() != null && !sp.getWhen().isBlank()) return true;
        }
        for (NonOverlappingRangeConfig nr : ctx.tc.getNonOverlappingRanges()) {
            if (nr != null && (DynamicDateParser.isDynamicBoundExpression(nr.getMaxEndDateExpression())
                    || SpelExpressionEvaluator.looksLikeSpel(nr.getMaxEndDateExpression()))) {
                return true;
            }
        }
        for (ScopedForeignKeyConfig sfk : ctx.tc.getScopedForeignKeys()) {
            if (sfk != null && isCrossTableRef(sfk.getLocalColumn())) return true;
        }
        for (TableConfig.PolymorphicForeignKeyConfig pfk : ctx.tc.getPolymorphicForeignKeys()) {
            if (pfk != null && isCrossTableRef(pfk.getLocalColumn())) return true;
        }
        for (CompiledColumnPlan p : ctx.compiledCols) {
            if (p.mode == CompiledColumnPlan.Mode.RANGE_DATE_DYNAMIC_BOUNDS) return true;
            ColumnRuleConfig r = p.baseRule;
            if (r == null) continue;
            GeneratorType t = r.getType();
            if (t == GeneratorType.COMPUTED || t == GeneratorType.CONDITIONAL
                    || t == GeneratorType.WEIGHTED_MIX || t == GeneratorType.PAYLOAD) {
                return true;
            }
            if (t == GeneratorType.RELATIVE_DATE && isCrossTableRef(r.getAfterColumn())) return true;
            if (SpelExpressionEvaluator.looksLikeSpel(r.getStartDate())
                    || SpelExpressionEvaluator.looksLikeSpel(r.getEndDate())
                    || DynamicDateParser.isDynamicBoundExpression(r.getStartDate())
                    || DynamicDateParser.isDynamicBoundExpression(r.getEndDate())) {
                return true;
            }
        }
        return false;
    }

    static boolean computeUsesFaker(TableExecutionContext ctx) {
        if (ctx.hasCorrelatedGroups || ctx.hasScopedFks || ctx.nullGroupEnforcer.hasConditional()
                || !ctx.tc.getScenarios().isEmpty() || hasOverridesConfigured(ctx.tc)) {
            return true;
        }
        for (CompiledColumnPlan p : ctx.compiledCols) {
            if (p.mode == CompiledColumnPlan.Mode.DELEGATE || p.mode == CompiledColumnPlan.Mode.AUTO_CHECK_COL_CMP) {
                return true;
            }
            if (p.mode == CompiledColumnPlan.Mode.AUTO_HEURISTIC
                    && p.autoHeuristic != CompiledColumnPlan.AutoHeuristic.ZIP
                    && p.autoHeuristic != CompiledColumnPlan.AutoHeuristic.PHONE) {
                return true;
            }
            if (ruleMayUseFaker(p.baseRule)) return true;
        }
        return false;
    }

    static long computeFeatureMask(
            TableExecutionContext ctx,
            RollupTracker rollupTracker,
            InvariantEvaluator invariantEvaluator
    ) {
        long mask = 0L;
        if (hasOverridesConfigured(ctx.tc)) mask |= TableExecutionContext.FM_ASSIGNMENT_OVERRIDES;
        if (!ctx.tc.getScenarios().isEmpty()) mask |= TableExecutionContext.FM_SCENARIOS;
        if (ctx.hasExclusiveGroups) mask |= TableExecutionContext.FM_EXCLUSIVE_GROUPS;
        if (!ctx.nullGroupEnforcer.isEmpty()) mask |= TableExecutionContext.FM_NULL_GROUPS;
        if (ctx.hasCorrelatedGroups) mask |= TableExecutionContext.FM_CORRELATED_GROUPS;
        if (!ctx.lookupGroups.isEmpty()) mask |= TableExecutionContext.FM_LOOKUP_GROUPS;
        if (ctx.scd2Manager != null) mask |= TableExecutionContext.FM_SCD2;
        if (ctx.hasSelfRefFks) mask |= TableExecutionContext.FM_SELF_REF_FKS;
        if (ctx.hasDeferredFks) mask |= TableExecutionContext.FM_DEFERRED_FKS;
        if (ctx.hasScopedFks) mask |= TableExecutionContext.FM_SCOPED_FKS;
        if (ctx.hasPolymorphicFks) mask |= TableExecutionContext.FM_POLYMORPHIC_FKS;
        if (!ctx.intervalPlanner.isEmpty()) mask |= TableExecutionContext.FM_INTERVALS;
        if (ctx.copulaRuntime.hasCopulas()) mask |= TableExecutionContext.FM_COPULAS;
        if (!ctx.driftTracker.isEmpty()) mask |= TableExecutionContext.FM_DRIFT;
        if (!ctx.catDepSampler.isEmpty()) mask |= TableExecutionContext.FM_CAT_DEPS;
        if (ctx.hasRowInvariants) mask |= TableExecutionContext.FM_ROW_INVARIANTS;
        if (ctx.needsParentContext) mask |= TableExecutionContext.FM_NEEDS_PARENT_CONTEXT;
        if (hasNonMonotonicUnique(ctx)) mask |= TableExecutionContext.FM_NON_MONOTONIC_UNIQUE;
        if ((rollupTracker != null && rollupTracker.isInvolved(ctx.tableId))
                || (invariantEvaluator != null && invariantEvaluator.hasMonitorsForTable(ctx.tableId))) {
            mask |= TableExecutionContext.FM_ROLLUP_OR_INVARIANTS;
        }
        if ((ctx.tc.getLifecycleChain() != null && !ctx.tc.getLifecycleChain().getSteps().isEmpty())
                || (ctx.tc.getStateMachine() != null && !ctx.tc.getStateMachine().getStates().isEmpty())
                || !ctx.tc.getSiblingSplits().isEmpty()) {
            mask |= TableExecutionContext.FM_PRE_POPULATED;
        }
        if (!ctx.ledgerEngine.isEmpty()) mask |= TableExecutionContext.FM_STATE_ACCUMULATORS;
        if (!ctx.dagEnforcer.isEmpty()) mask |= TableExecutionContext.FM_DAG_EDGES;
        if (ctx.layout.size() > 64) {
            for (CompiledColumnPlan p : ctx.nonFkCompiledCols) {
                if (p.layoutIndex >= 64 && p.edgeRate > 0.0 && p.edgeEligible) {
                    mask |= TableExecutionContext.FM_OVERFLOW_EDGE_COLS;
                    break;
                }
            }
        }
        return mask;
    }

    static boolean hasOverridesConfigured(TableConfig tc) {
        for (ParentCardinalityRuleConfig pcr : tc.getParentCardinalityRules()) {
            if (pcr != null && !pcr.getColumnOverrides().isEmpty()) return true;
        }
        if (tc.getLifecycleChain() != null) {
            for (LifecycleChainConfig.LifecycleStepConfig st : tc.getLifecycleChain().getSteps()) {
                if (st != null && !st.getColumnOverrides().isEmpty()) return true;
            }
        }
        if (tc.getStateMachine() != null) {
            for (StateMachineConfig.StateConfig st : tc.getStateMachine().getStates()) {
                if (st != null && !st.getColumnOverrides().isEmpty()) return true;
            }
        }
        return false;
    }

    private static boolean hasNonMonotonicUnique(TableExecutionContext ctx) {
        if (!ctx.tc.getLogicalUniqueKeys().isEmpty()) return true;
        var uks = ctx.table.uniqueConstraints();
        if (uks.isEmpty() && !ctx.table.primaryKeyColumns().isEmpty()) {
            return !isMonotonicSinglePk(ctx, ctx.table.primaryKeyColumns());
        }
        for (var uk : uks) {
            if (!uk.primaryKey() || !isMonotonicSinglePk(ctx, uk.columns())) return true;
        }
        return false;
    }

    private static boolean isMonotonicSinglePk(TableExecutionContext ctx, List<String> cols) {
        if (cols.size() != 1) return false;
        String pkCol = cols.getFirst();
        if (ctx.fkBoundCols.contains(pkCol.toUpperCase(Locale.ROOT))) return false;
        for (CompiledColumnPlan p : ctx.nonFkCompiledCols) {
            if (p.column.name().equalsIgnoreCase(pkCol)) {
                if (p.mode == CompiledColumnPlan.Mode.SEQUENCE) {
                    var lt = p.column.logicalType();
                    return p.seqStep != 0L && p.seqFormat == null && p.nullRate == 0.0
                            && (lt == dev.sdg.core.schema.LogicalType.INTEGER
                            || lt == dev.sdg.core.schema.LogicalType.BIGINT
                            || lt == dev.sdg.core.schema.LogicalType.DECIMAL);
                }
                return p.mode == CompiledColumnPlan.Mode.AUTO_FALLBACK
                        && p.column.identity() && p.edgeRate == 0.0 && p.nullRate == 0.0;
            }
        }
        return false;
    }

    private static boolean ruleMayUseFaker(ColumnRuleConfig rule) {
        if (rule == null) return false;
        GeneratorType t = rule.getType();
        if (t == GeneratorType.FAKER || t == GeneratorType.REGEX) return true;
        if (ruleMayUseFaker(rule.getThenRule()) || ruleMayUseFaker(rule.getElseRule())) return true;
        if (rule.getCases() != null) {
            for (ColumnRuleConfig.ConditionalBranch br : rule.getCases()) {
                if (br != null && ruleMayUseFaker(br.getThenRule())) return true;
            }
        }
        if (rule.getVariants() != null) {
            for (ColumnRuleConfig.WeightedVariant v : rule.getVariants()) {
                if (v != null && ruleMayUseFaker(v.getRule())) return true;
            }
        }
        return false;
    }

    static boolean isCrossTableRef(String ref) {
        if (ref == null || ref.isBlank()) return false;
        String lower = ref.trim().toLowerCase(Locale.ROOT);
        return lower.startsWith("parent.") || lower.startsWith("fk.");
    }

    static void populateLocaleCountryIfExplicit(
            TableExecutionContext ctx,
            TableConfig.CorrelatedGroupConfig group,
            long attemptRowIdx,
            TableConfig.ScenarioConfig activeScenario,
            RowAssignmentPlanner.RowAssignment assignment,
            IndexedRow rowValues
    ) {
        if (group == null || group.getType() == null || group.getColumns() == null) return;
        String t = group.getType().trim().toUpperCase(Locale.ROOT);
        if (!"LOCALE_IDENTITY".equals(t) && !"GLOBAL_ADDRESS".equals(t)) return;
        Map<String, String> mapping = group.getColumns();
        String mappedCountry = mapping.containsKey("country") ? mapping.get("country") : mapping.get("countryCode");
        if (mappedCountry == null || mappedCountry.isBlank()) return;
        String canon = TableGenerationPlanner.canonicalName(ctx.table, mappedCountry);
        int idx = ctx.layout.indexOf(canon);
        if (idx < 0 || rowValues.isSet(idx)) return;
        ColumnRuleConfig baseRule = ctx.baseRules.get(canon);
        if (baseRule == null || baseRule.getType() == null || baseRule.getType() == GeneratorType.AUTO) return;
        ColumnDef col = ctx.table.findColumn(canon).orElse(null);
        if (col == null) return;
        ColumnRuleConfig eff = TableExecutionContext.resolveEffectiveRule(col, baseRule, assignment, activeScenario);
        ParentContext pCtx = (assignment != null && assignment.drivingParentRow() != null)
                ? ParentContext.ofDrivingParent(assignment.drivingParentRow())
                : ParentContext.EMPTY;
        ColumnValueGenerator.GeneratedValue gv = ctx.valueGenerator.generate(
                ctx.table, col, eff, attemptRowIdx, ctx.rowRng, ctx.faker(), rowValues,
                ctx.edgeCaseRate, ctx.runReferenceTime, pCtx, false,
                ctx.holidayCalendar != null ? ctx.holidayCalendar : HolidayCalendarBitset.EMPTY);
        rowValues.putByIndex(idx, gv.value());
    }

    static void populatePolymorphicFks(
            TableExecutionContext ctx,
            RowStageExecutor.RowAttemptState state,
            long attemptRowIdx,
            TableConfig.ScenarioConfig activeScenario,
            RowAssignmentPlanner.RowAssignment assignment,
            ParentContext interimCtx,
            IndexedRow rowValues
    ) {
        List<TableConfig.PolymorphicForeignKeyConfig> pfks = ctx.tc.getPolymorphicForeignKeys();
        for (int i = 0; i < pfks.size(); i++) {
            TableConfig.PolymorphicForeignKeyConfig pfk = pfks.get(i);
            if (state.xorSelection.isSuppressed(pfk.getTargetColumn())) {
                rowValues.put(TableGenerationPlanner.canonicalName(ctx.table, pfk.getDiscriminatorColumn()), null);
                rowValues.put(TableGenerationPlanner.canonicalName(ctx.table, pfk.getTargetColumn()), null);
                continue;
            }
            populateExplicitLocalCol(ctx, state, pfk.getDiscriminatorColumn(), attemptRowIdx, activeScenario, assignment, interimCtx, rowValues);
            if (pfk.getLocalColumn() != null && !pfk.getLocalColumn().isBlank() && !isCrossTableRef(pfk.getLocalColumn())) {
                populateExplicitLocalCol(ctx, state, pfk.getLocalColumn(), attemptRowIdx, activeScenario, assignment, interimCtx, rowValues);
            }
            ForeignKeyRowPopulator.populatePolymorphicFk(
                    ctx.table, pfk, ctx.parentPools, ctx.polyFkIndex, interimCtx, ctx.rowRng, rowValues);
        }
    }

    private static void populateExplicitLocalCol(
            TableExecutionContext ctx,
            RowStageExecutor.RowAttemptState state,
            String colName,
            long attemptRowIdx,
            TableConfig.ScenarioConfig activeScenario,
            RowAssignmentPlanner.RowAssignment assignment,
            ParentContext interimCtx,
            IndexedRow rowValues
    ) {
        if (colName == null || colName.isBlank()) return;
        String canon = TableGenerationPlanner.canonicalName(ctx.table, colName.trim());
        int idx = ctx.layout.indexOf(canon);
        if (idx < 0 || rowValues.isSet(idx) || ctx.fkBoundCols.contains(canon.toUpperCase(Locale.ROOT))) {
            return;
        }
        ColumnDef col = ctx.table.findColumn(canon).orElse(null);
        if (col == null) return;
        if (!ctx.catDepSampler.isEmpty()
                && ctx.catDepSampler.tryPopulateColumn(col, rowValues, interimCtx, ctx.runReferenceTime, ctx.rowRng)) {
            return;
        }
        ColumnRuleConfig baseRule = ctx.baseRules.get(col.name());
        if (baseRule == null || baseRule.getType() == null || baseRule.getType() == GeneratorType.AUTO) {
            return;
        }
        ColumnRuleConfig rule = TableExecutionContext.resolveEffectiveRule(col, baseRule, assignment, activeScenario);
        ColumnValueGenerator.GeneratedValue gv = ctx.valueGenerator.generate(
                ctx.table, col, rule, attemptRowIdx, ctx.rowRng, ctx.faker(), rowValues,
                ctx.edgeCaseRate, ctx.runReferenceTime, interimCtx,
                state.xorSelection.isRequiredNonNull(col.name()),
                ctx.holidayCalendar != null ? ctx.holidayCalendar : HolidayCalendarBitset.EMPTY);
        rowValues.putByIndex(idx, gv.value());
    }

    static void initMultivariateFidelity(TableExecutionContext ctx) {
        if (ctx.fidelityMonitor == null) return;
        boolean hasSw2Assertion = hasSw2Assertion(ctx.tableId, ctx.config);
        boolean hasLinked = !ctx.tc.getLinkedColumns().isEmpty();
        if (!hasSw2Assertion && !hasLinked) return;

        final int maxCols = 16;
        final int refSamples = 2048;
        Map<String, ColumnDef> selected = new LinkedHashMap<>();
        for (LinkedColumnsConfig g : ctx.tc.getLinkedColumns()) {
            for (String rawCol : g.getColumns()) {
                if (selected.size() >= maxCols) break;
                ColumnDef col = ctx.table.findColumn(rawCol).orElse(null);
                if (col != null && DistributionFactory.isNumericType(col.logicalType())) {
                    selected.putIfAbsent(col.name().toLowerCase(Locale.ROOT), col);
                }
            }
        }
        for (ColumnDef col : ctx.table.generatableColumns()) {
            if (selected.size() >= maxCols) break;
            if (!DistributionFactory.isNumericType(col.logicalType())) continue;
            ColumnRuleConfig rule = ctx.config.resolveColumnRule(ctx.tableId, col.name()).orElse(null);
            if (rule != null && rule.getType() == GeneratorType.RANGE) {
                selected.putIfAbsent(col.name().toLowerCase(Locale.ROOT), col);
            }
        }
        if (hasSw2Assertion && selected.size() < 2) {
            for (ColumnDef col : ctx.table.generatableColumns()) {
                if (selected.size() >= maxCols) break;
                if (!DistributionFactory.isNumericType(col.logicalType())) continue;
                if (ctx.table.isPrimaryKeyColumn(col.name()) || col.identity()) continue;
                ColumnRuleConfig rule = ctx.config.resolveColumnRule(ctx.tableId, col.name()).orElse(null);
                if (rule == null || rule.getType() == GeneratorType.AUTO) {
                    selected.putIfAbsent(col.name().toLowerCase(Locale.ROOT), col);
                }
            }
        }
        if (selected.size() < 2) return;

        List<String> colNames = new ArrayList<>(selected.size());
        Map<String, Integer> colIdxByLower = new LinkedHashMap<>();
        for (Map.Entry<String, ColumnDef> e : selected.entrySet()) {
            colIdxByLower.put(e.getKey(), colNames.size());
            colNames.add(e.getValue().name());
        }
        int dims = colNames.size();
        UnivariateDistribution[] marginalDists = new UnivariateDistribution[dims];
        for (int j = 0; j < dims; j++) {
            ColumnDef col = selected.get(colNames.get(j).toLowerCase(Locale.ROOT));
            ColumnRuleConfig rule = ctx.config.resolveColumnRule(ctx.tableId, col.name()).orElse(null);
            if (rule != null && rule.getType() == GeneratorType.RANGE) {
                double[] bounds = DistributionFactory.resolveEffectiveNumericBounds(ctx.table, col, rule);
                marginalDists[j] = DistributionFactory.fromRule(rule, bounds[0], bounds[1]);
            } else {
                marginalDists[j] = autoFallbackDistribution(col);
            }
        }

        double[][] refMatrix = new double[refSamples][dims];
        SplittableRandom refRng = new SplittableRandom(
                TableGenerationPlanner.deriveSeed(ctx.config.getSeed(), "SW2_REF::" + ctx.tableId.canonicalKey()));
        List<TableCopulaRuntime.CompiledCopula> copulas = ctx.copulaRuntime.compiledCopulas();
        boolean[] filledByCopula = new boolean[dims];

        for (int r = 0; r < refSamples; r++) {
            if (r == 0) {
                java.util.Arrays.fill(filledByCopula, false);
            }
            for (TableCopulaRuntime.CompiledCopula cc : copulas) {
                Double[] observed = null;
                if (!cc.parentRefs().isEmpty() && cc.drivingParentPool() != null && !cc.drivingParentPool().isEmpty()) {
                    Map<String, Object> pRow = cc.drivingParentPool().get(refRng.nextInt(cc.drivingParentPool().size()));
                    observed = new Double[cc.parentRefs().size()];
                    for (int pi = 0; pi < cc.parentRefs().size(); pi++) {
                        String pRef = cc.parentRefs().get(pi);
                        int dot = pRef.lastIndexOf('.');
                        String pCol = dot >= 0 && dot < pRef.length() - 1 ? pRef.substring(dot + 1) : pRef;
                        double v = dev.sdg.core.stats.StatisticalFidelityMonitor.toNumeric(
                                CaseInsensitiveRowView.getCI(pRow, pCol));
                        observed[pi] = Double.isFinite(v) ? v : null;
                    }
                }
                double[] sampled = cc.copula().sampleRow(observed, null, refRng);
                for (int ci = 0; ci < cc.children().size(); ci++) {
                    TableCopulaRuntime.CompiledChild ch = cc.children().get(ci);
                    if (ch.skipCopulaAssignment()) continue;
                    Integer pos = colIdxByLower.get(ch.column().name().toLowerCase(Locale.ROOT));
                    if (pos != null) {
                        refMatrix[r][pos] = sampled[ci];
                        if (r == 0) filledByCopula[pos] = true;
                    }
                }
            }
            for (int j = 0; j < dims; j++) {
                if (!filledByCopula[j]) {
                    refMatrix[r][j] = marginalDists[j].sample(refRng);
                }
            }
        }

        ctx.fidelityMonitor.registerMultivariate(ctx.tableQualifiedName, colNames, refMatrix);
        ctx.copulaRuntime.bindMultivariateColumns(colNames, ctx.layout);
    }

    private static boolean hasSw2Assertion(TableId tableId, ProjectConfig config) {
        if (config.getAssertions().isEmpty()) return false;
        String q = tableId.qualifiedName();
        String s = tableId.sqlName();
        String n = tableId.name();
        for (ProjectConfig.AssertionConfig a : config.getAssertions()) {
            if (a == null || a.getMaxSlicedWasserstein() == null || a.getTable() == null) continue;
            String t = a.getTable().trim();
            if (q.equalsIgnoreCase(t) || s.equalsIgnoreCase(t) || n.equalsIgnoreCase(t)
                    || q.toLowerCase(Locale.ROOT).endsWith("::" + t.toLowerCase(Locale.ROOT))
                    || q.toLowerCase(Locale.ROOT).endsWith("." + t.toLowerCase(Locale.ROOT))) {
                return true;
            }
        }
        return false;
    }

    private static UnivariateDistribution autoFallbackDistribution(ColumnDef col) {
        return switch (col.logicalType()) {
            case INTEGER -> new UniformDistribution(1.0, 99_999.0, 0.0);
            case BIGINT -> new UniformDistribution(1.0, 999_999.0, 0.0);
            case DECIMAL -> {
                int scale = DistributionSampler.resolveScale(col, null);
                int intDigits = col.precision() != null ? Math.max(1, Math.min(6, col.precision() - scale)) : 4;
                yield new UniformDistribution(0.0, Math.pow(10.0, intDigits) - 1.0, 0.0);
            }
            default -> new UniformDistribution(0.0, 10_000.0, 0.0);
        };
    }
}
