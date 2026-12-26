package dev.sdg.core.config;

import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.parser.DatabaseProfiler;
import dev.sdg.core.schema.CheckConstraintDef;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.ForeignKeyDef;
import dev.sdg.core.schema.LogicalType;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.schema.TableId;
import dev.sdg.core.schema.UniqueConstraintDef;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ConfigValidationAndConflictFixTest {

    // -------------------------------------------------------------------------
    // ProjectConfigLoader: YAML round-trip, profile suggestions, column/rollup/business/invariant validation
    // -------------------------------------------------------------------------

    @Test
    void savesLoadsYamlRoundTripAndAppliesProfileSuggestions(@TempDir Path tempDir) throws Exception {
        SchemaModel schema = buildParentChildLoaderSchema();
        TableId parentId = TableId.of("APP", "PARENT_ORG");
        ProjectConfigLoader loader = new ProjectConfigLoader();

        Path yamlPath = tempDir.resolve("sub/sdg-project.yaml");
        ProjectConfig cleanCfg = new ProjectConfig();
        cleanCfg.setName("roundtrip");
        loader.save(cleanCfg, yamlPath);
        assertThat(loader.load(yamlPath).getName()).isEqualTo("roundtrip");

        Map<String, DatabaseProfiler.ColumnProfile> colProfs = new LinkedHashMap<>();
        colProfs.put("total_amt", new DatabaseProfiler.ColumnProfile("total_amt", 100, 100, 0.0, 10, "not-a-num", "not-a-num", Map.of()));
        colProfs.put("label", new DatabaseProfiler.ColumnProfile("label", 100, 75, 0.25, 10, null, null, Map.of()));
        DatabaseProfiler.TableProfile tProf = new DatabaseProfiler.TableProfile(parentId, 100, colProfs);

        loader.applyProfileSuggestions(cleanCfg, schema, Map.of(parentId, tProf));
        TableConfig pCfg = cleanCfg.getTables().get("APP.PARENT_ORG");
        assertThat(pCfg.getColumns()).doesNotContainKey("total_amt");
        assertThat(pCfg.getColumns().get("label").getType()).isEqualTo(GeneratorType.AUTO);
        assertThat(pCfg.getColumns().get("label").getNullRate()).isEqualTo(0.25);
    }

    @Test
    void validatesProjectDateUnknownTargetsTemplatesStringBoundsAndDates() {
        SchemaModel schema = buildParentChildLoaderSchema();
        ProjectConfig cfg = new ProjectConfig();
        cfg.setReferenceDate("NOT_A_DATE");
        cfg.getTables().put("APP.NO_SUCH_TABLE", new TableConfig());

        TableConfig childTc = new TableConfig();
        childTc.getColumns().put("no_such_col", new ColumnRuleConfig());

        ColumnRuleConfig badCode = rule(GeneratorType.STRING);
        badCode.setTemplate("MISSING_TPL");
        badCode.setMaxLength(12); // exceeds column length 5
        badCode.setNullRate(0.2); // invalid on NOT NULL
        childTc.getColumns().put("code", badCode);

        ColumnRuleConfig badRange = rangeRule(50, 10);
        childTc.getColumns().put("amount", badRange);

        ColumnRuleConfig badDates = rule(GeneratorType.RANGE);
        badDates.setStartDate("BAD_START");
        badDates.setEndDate("BAD_END");
        childTc.getColumns().put("evt_date", badDates);

        ColumnRuleConfig badConstDate = rule(GeneratorType.CONSTANT);
        badConstDate.setConstantValue("NOT-A-DATE");
        childTc.getColumns().put("end_date", badConstDate);

        cfg.getTables().put("APP.CHILD_EVT", childTc);

        assertThat(new ProjectConfigLoader().validate(schema, cfg))
                .anyMatch(e -> e.contains("Invalid project referenceDate"))
                .anyMatch(e -> e.contains("Configured table not found"))
                .anyMatch(e -> e.contains("Configured column not found"))
                .anyMatch(e -> e.contains("Unknown template 'MISSING_TPL'"))
                .anyMatch(e -> e.contains("STRING maxLength"))
                .anyMatch(e -> e.contains("RANGE min"))
                .anyMatch(e -> e.contains("Invalid startDate"))
                .anyMatch(e -> e.contains("Invalid endDate"))
                .anyMatch(e -> e.contains("Invalid CONSTANT date/timestamp"));
    }

    @Test
    void validatesWeightedMixConditionalAndComputedExpressionErrors() {
        SchemaModel schema = buildParentChildLoaderSchema();
        ProjectConfig cfg = new ProjectConfig();
        TableConfig childTc = new TableConfig();

        ColumnRuleConfig badComp = rule(GeneratorType.COMPUTED);
        badComp.setExpression("1 + (");

        ColumnRuleConfig badWeighted = rule(GeneratorType.WEIGHTED_MIX);
        badWeighted.setVariants(List.of(ColumnRuleConfig.WeightedVariant.of("bad", 50, badComp)));
        childTc.getColumns().put("status", badWeighted);

        ColumnRuleConfig badCond = rule(GeneratorType.CONDITIONAL);
        badCond.setWhen("1 + (");
        badCond.setCases(List.of(ColumnRuleConfig.ConditionalBranch.of("2 + (", badComp)));
        childTc.getColumns().put("seq_no", badCond);

        cfg.getTables().put("APP.CHILD_EVT", childTc);

        assertThat(new ProjectConfigLoader().validate(schema, cfg))
                .anyMatch(e -> e.contains("WEIGHTED_MIX variant #1"));
    }

    @Test
    void validatesRollupRuleTargetsFunctionsOrderByAndWhereClause() {
        SchemaModel schema = buildParentChildLoaderSchema();
        ProjectConfig cfg = new ProjectConfig();
        TableConfig parentTc = new TableConfig();

        TableConfig.RollupRuleConfig badRollup1 = new TableConfig.RollupRuleConfig();
        badRollup1.setTargetColumn("missing_target");
        badRollup1.setChildTable("APP.NO_CHILD");

        TableConfig.RollupRuleConfig badRollup2 = new TableConfig.RollupRuleConfig(
                "total_amt", "APP.CHILD_EVT", "missing_child_col", "MEDIAN");
        badRollup2.setOrderByColumn("missing_order_col");
        badRollup2.setWhere("1 + (");
        badRollup2.setChildFkColumns(List.of("parent_id"));

        parentTc.setRollups(List.of(badRollup1, badRollup2));
        cfg.getTables().put("APP.PARENT_ORG", parentTc);

        assertThat(new ProjectConfigLoader().validate(schema, cfg))
                .anyMatch(e -> e.contains("Unsupported rollup function"))
                .anyMatch(e -> e.contains("Rollup orderByColumn not found"));
    }

    @Test
    void validatesParentCardinalityAndLifecycleChainConfigErrors() {
        SchemaModel schema = buildParentChildLoaderSchema();
        ProjectConfigLoader loader = new ProjectConfigLoader();
        ProjectConfig cfg = new ProjectConfig();
        TableConfig childTc = new TableConfig();

        ParentCardinalityRuleConfig badPcr = ParentCardinalityRuleConfig.of("badPcr", "1 + (", -1, -2);
        badPcr.setColumnOverrides(Map.of("missing_ov", new ColumnRuleConfig()));
        childTc.setParentCardinalityRules(List.of(badPcr));

        LifecycleChainConfig lc = new LifecycleChainConfig();
        lc.setParentTable("APP.NO_PARENT");
        lc.setSequenceColumn("missing_seq");
        lc.setDateColumn("missing_dt");
        lc.setAnchorDateExpression("NOT_VALID_DATE");
        LifecycleChainConfig.LifecycleStepConfig badStep = LifecycleChainConfig.LifecycleStepConfig.of("s1", 3, 1);
        badStep.setProbability(1.5);
        badStep.setDayGapMin(10);
        badStep.setDayGapMax(2);
        badStep.setWhen("1 + (");
        badStep.setColumnOverrides(Map.of("missing_step_col", new ColumnRuleConfig()));
        lc.setSteps(List.of(badStep));
        childTc.setLifecycleChain(lc);
        cfg.getTables().put("APP.CHILD_EVT", childTc);

        assertThat(loader.validate(schema, cfg))
                .anyMatch(e -> e.contains("parentCardinalityRules"))
                .anyMatch(e -> e.contains("lifecycleChain"));

        LifecycleChainConfig emptyLc = new LifecycleChainConfig();
        emptyLc.setAnchorDateExpression("#parent['a'] + (");
        TableConfig emptyTc = new TableConfig();
        emptyTc.setLifecycleChain(emptyLc);
        ProjectConfig emptyCfg = new ProjectConfig();
        emptyCfg.getTables().put("APP.CHILD_EVT", emptyTc);
        assertThat(loader.validate(schema, emptyCfg))
                .anyMatch(e -> e.contains("must define at least one step"));
    }

    @Test
    void validatesSiblingSplitsExclusiveGroupsLukAndRowInvariantErrors() {
        SchemaModel schema = buildParentChildLoaderSchema();
        ProjectConfig cfg = new ProjectConfig();
        TableConfig childTc = new TableConfig();

        SiblingSplitConfig badSplit1 = new SiblingSplitConfig();
        badSplit1.setName("badSplit");
        badSplit1.setColumn("missing_split_col");
        badSplit1.setMode("UNKNOWN_MODE");
        badSplit1.setDebitCreditColumn("missing_dc");
        badSplit1.setParentTable("APP.PARENT_ORG");
        SiblingSplitConfig badSplit2 = new SiblingSplitConfig();
        badSplit2.setColumn("amount");
        badSplit2.setMode("PARTITION");
        childTc.setSiblingSplits(List.of(badSplit1, badSplit2));

        ExclusiveGroupConfig badXor1 = ExclusiveGroupConfig.of("oneCol", List.of("arc_a"), true);
        ExclusiveGroupConfig badXor2 = ExclusiveGroupConfig.of("badCols", List.of("missing_arc", "arc_b"), true);
        badXor2.setWeights(List.of(100));
        childTc.setExclusiveGroups(List.of(badXor1, badXor2));

        childTc.setLogicalUniqueKeys(List.of(
                LogicalUniqueKeyConfig.of("emptyLuk", List.of(), null),
                LogicalUniqueKeyConfig.of("badLuk", List.of("missing_luk"), "1 + (")
        ));
        childTc.setRowInvariants(List.of(
                RowInvariantConfig.of("blankRi", "  "),
                RowInvariantConfig.of("badRi", "1 + (")
        ));
        cfg.getTables().put("APP.CHILD_EVT", childTc);

        assertThat(new ProjectConfigLoader().validate(schema, cfg))
                .anyMatch(e -> e.contains("siblingSplits"))
                .anyMatch(e -> e.contains("exclusiveGroups"))
                .anyMatch(e -> e.contains("logicalUniqueKeys"))
                .anyMatch(e -> e.contains("rowInvariants"));
    }

    @Test
    void validatesHierarchyScopedFkStateMachineAndNonOverlappingRangeErrors() {
        SchemaModel schema = buildParentChildLoaderSchema();
        ProjectConfigLoader loader = new ProjectConfigLoader();
        ProjectConfig cfg = new ProjectConfig();
        TableConfig childTc = new TableConfig();

        childTc.setSelfRefHierarchy(SelfRefHierarchyConfig.of(0, 1.5));
        childTc.setScopedForeignKeys(List.of(
                ScopedForeignKeyConfig.of("emptySfk", List.of(), "id", "tenant_id"),
                ScopedForeignKeyConfig.of("badSfk", List.of("missing_fk"), "", "missing_local")
        ));

        StateMachineConfig badSm = new StateMachineConfig();
        badSm.setStateColumn("missing_state");
        badSm.setSequenceColumn("missing_seq");
        badSm.setDateColumn("missing_dt");
        badSm.setAnchorDateExpression("#parent['a'] + (");
        StateMachineConfig.StateConfig blankState = StateMachineConfig.StateConfig.of(" ", false, 1, 5,
                List.of(StateMachineConfig.TransitionConfig.of("UNDECLARED", 10, "1 + (")));
        badSm.setStates(List.of(blankState));
        badSm.setInitialState("NOT_IN_STATES");
        childTc.setStateMachine(badSm);

        NonOverlappingRangeConfig badNr = NonOverlappingRangeConfig.of("badRange", "missing_start", "missing_end", 1, 5, 1, 3);
        badNr.setPartitionColumns(List.of("missing_part"));
        badNr.setAnchorDateExpression("#parent['x'] + (");
        badNr.setBlackoutDates(List.of("not-a-date"));
        badNr.setContiguous(false);
        badNr.setBusinessDaysOnly(true);
        assertThat(badNr.getContiguous()).isFalse();
        assertThat(badNr.getBusinessDaysOnly()).isTrue();
        childTc.setNonOverlappingRanges(List.of(badNr));

        cfg.getTables().put("APP.CHILD_EVT", childTc);

        assertThat(loader.validate(schema, cfg))
                .anyMatch(e -> e.contains("selfRefHierarchy"))
                .anyMatch(e -> e.contains("scopedForeignKeys"))
                .anyMatch(e -> e.contains("stateMachine"))
                .anyMatch(e -> e.contains("nonOverlappingRanges"));

        StateMachineConfig emptySm = new StateMachineConfig();
        emptySm.setStateColumn("status");
        TableConfig emptyTc = new TableConfig();
        emptyTc.setStateMachine(emptySm);
        ProjectConfig emptyCfg = new ProjectConfig();
        emptyCfg.getTables().put("APP.CHILD_EVT", emptyTc);
        assertThat(loader.validate(schema, emptyCfg))
                .anyMatch(e -> e.contains("must define at least one state"));
    }

    @Test
    void validatesRowCardinalityLifecycleAndSiblingSumBusinessInvariants() {
        SchemaModel schema = buildParentChildLoaderSchema();
        ProjectConfig cfg = new ProjectConfig();

        BusinessInvariantConfig iNoTable = new BusinessInvariantConfig();
        iNoTable.setName("noTable");

        BusinessInvariantConfig iBadTable = new BusinessInvariantConfig();
        iBadTable.setTable("APP.NO_SUCH");

        BusinessInvariantConfig iRowPred = invariant(BusinessInvariantConfig.InvariantType.ROW_PREDICATE, "APP.CHILD_EVT");
        iRowPred.setWhen("1 + (");
        iRowPred.setExpression(" ");

        BusinessInvariantConfig iCard = invariant(BusinessInvariantConfig.InvariantType.PARENT_CHILD_CARDINALITY, "APP.PARENT_ORG");
        iCard.setChildTable("APP.NO_CHILD");

        BusinessInvariantConfig iLifecycle = invariant(BusinessInvariantConfig.InvariantType.LIFECYCLE_ORDER, "APP.CHILD_EVT");
        iLifecycle.setOrderByColumn("missing_ord");
        iLifecycle.setMonotonicDateColumn("missing_mono");
        iLifecycle.setFirstMatchExpression("1 + (");
        iLifecycle.setLastMatchExpression("2 + (");

        BusinessInvariantConfig iSum = invariant(BusinessInvariantConfig.InvariantType.SIBLING_SUM, "APP.CHILD_EVT");
        iSum.setSumColumn("missing_sum");
        iSum.setExpectedTotalExpression("1 + (");

        cfg.setInvariants(List.of(iNoTable, iBadTable, iRowPred, iCard, iLifecycle, iSum));

        assertThat(new ProjectConfigLoader().validate(schema, cfg))
                .anyMatch(e -> e.contains("Invariant 'noTable' must specify a table"))
                .anyMatch(e -> e.contains("ROW_PREDICATE"))
                .anyMatch(e -> e.contains("PARENT_CHILD_CARDINALITY"))
                .anyMatch(e -> e.contains("monotonicDateColumn not found"))
                .anyMatch(e -> e.contains("sumColumn not found"));
    }

    @Test
    void validatesLukXorScopedFkStateMachineAndRangeBusinessInvariants() {
        SchemaModel schema = buildParentChildLoaderSchema();
        ProjectConfig cfg = new ProjectConfig();

        BusinessInvariantConfig iLuk = invariant(BusinessInvariantConfig.InvariantType.LOGICAL_UNIQUE, "APP.CHILD_EVT");
        iLuk.setColumns(List.of());

        BusinessInvariantConfig iXor = invariant(BusinessInvariantConfig.InvariantType.EXCLUSIVE_GROUP, "APP.CHILD_EVT");
        iXor.setColumns(List.of("missing_xor_col"));

        BusinessInvariantConfig iSfk = invariant(BusinessInvariantConfig.InvariantType.SCOPED_FK, "APP.CHILD_EVT");
        iSfk.setFkColumns(List.of());
        iSfk.setLocalColumn("missing_loc");
        iSfk.setMatchColumn("");

        BusinessInvariantConfig iSm = invariant(BusinessInvariantConfig.InvariantType.STATE_MACHINE, "APP.CHILD_EVT");
        iSm.setStateColumn("missing_st");
        iSm.setOrderByColumn("missing_ord");
        iSm.setMonotonicDateColumn("missing_mono");
        iSm.setTerminalStates(List.of("DONE"));

        BusinessInvariantConfig iNr = invariant(BusinessInvariantConfig.InvariantType.NON_OVERLAPPING_RANGE, "APP.CHILD_EVT");
        iNr.setStartColumn("missing_s");
        iNr.setEndColumn("missing_e");

        cfg.setInvariants(List.of(iLuk, iXor, iSfk, iSm, iNr));

        assertThat(new ProjectConfigLoader().validate(schema, cfg))
                .anyMatch(e -> e.contains("SCOPED_FK"))
                .anyMatch(e -> e.contains("stateColumn not found"))
                .anyMatch(e -> e.contains("startColumn not found"));
    }

    // -------------------------------------------------------------------------
    // ColumnRuleConflictValidator & RuleConflictFixer
    // -------------------------------------------------------------------------

    @Test
    void detectsNullZeroUniqueRangeAndPrecedenceColumnConflicts() {
        SchemaModel schema = buildMetricsSchema();
        TableConfig tc = new TableConfig();
        tc.setRows(50);

        TimeSeriesDriftConfig ts = new TimeSeriesDriftConfig();
        ts.setName("drift");
        ts.setColumn("drift_num");
        tc.setTimeSeriesDrifts(List.of(ts));

        SiblingSplitConfig split = new SiblingSplitConfig();
        split.setName("alloc");
        split.setColumn("split_num");
        split.setTargetTotal(BigDecimal.valueOf(100));
        tc.setSiblingSplits(List.of(split));

        ColumnRuleConfig rId = rule(GeneratorType.RANGE);
        rId.setNullRate(1.5);
        rId.setZeroRate(-0.2);
        tc.getColumns().put("id", rId);

        ColumnRuleConfig rUk = rangeRule(1, 10);
        rUk.setZeroRate(0.2);
        rUk.setNullRate(0.9);
        tc.getColumns().put("uk_num", rUk);

        tc.getColumns().put("computed_num", distRule("NORMAL"));
        tc.getColumns().put("drift_num", distRule("NORMAL"));
        tc.getColumns().put("split_num", distRule("LOG_NORMAL"));

        ColumnRuleConfig rFormula = rule(GeneratorType.COMPUTED);
        rFormula.setExpression("42");
        rFormula.setDistribution("NORMAL");
        tc.getColumns().put("formula_num", rFormula);

        assertThat(analyzeCodes(schema, configWith("APP.METRICS", tc))).contains(
                "INVALID_NULL_RATE", "INVALID_ZERO_RATE", "ZERO_RATE_ON_UNIQUE",
                "NULL_PLUS_ZERO_EXCEEDS_ONE", "UNIQUE_RANGE_TOO_SMALL",
                "CURVE_ON_DB_MANAGED", "CURVE_SEEDS_TIME_SERIES_DRIFT",
                "CURVE_OVERRIDDEN_BY_HARD_RULE", "CURVE_OVERRIDDEN_BY_FORMULA"
        );
    }

    @Test
    void detectsNumericCurveParameterConflictsAcrossDistributions() {
        SchemaModel schema = buildMetricsSchema();
        TableConfig tc = new TableConfig();

        ColumnRuleConfig rLog = rangeRule(10, 100);
        rLog.setDistribution("LOG_NORMAL");
        rLog.setStdDev(BigDecimal.ZERO);
        rLog.setMedian(BigDecimal.ZERO);
        rLog.setP10(BigDecimal.valueOf(80));
        rLog.setP90(BigDecimal.valueOf(20));
        tc.getColumns().put("log_num", rLog);

        ColumnRuleConfig rPois = rangeRule(1, 10);
        rPois.setDistribution("POISSON");
        rPois.setMean(BigDecimal.ZERO);
        rPois.setMedian(BigDecimal.valueOf(20));
        rPois.setP90(BigDecimal.valueOf(5));
        tc.getColumns().put("poisson_num", rPois);

        ColumnRuleConfig rNb = distRule("NEGATIVE_BINOMIAL");
        rNb.setMean(BigDecimal.valueOf(-1));
        rNb.setDispersion(0.01);
        tc.getColumns().put("negbin_num", rNb);

        ColumnRuleConfig rBeta = distRule("BETA");
        rBeta.setAlpha(-1.0);
        tc.getColumns().put("beta_num", rBeta);

        ColumnRuleConfig rPareto = distRule("PARETO");
        rPareto.setAlpha(0.05);
        tc.getColumns().put("pareto_num", rPareto);

        ProjectConfig cfg = configWith("APP.METRICS", tc);
        assertThat(analyzeCodes(schema, cfg)).contains(
                "INVALID_STD_DEV", "MEDIAN_BELOW_MIN", "LOG_NORMAL_NON_POSITIVE_MEDIAN",
                "P10_ABOVE_P90", "P10_ABOVE_MEDIAN", "MEDIAN_ABOVE_MAX", "MEDIAN_ABOVE_P90",
                "INVALID_POISSON_MEAN", "INVALID_NEGBIN_MEAN", "INVALID_NEGBIN_DISPERSION",
                "INVALID_BETA_ALPHA", "BETA_PARTIAL_PARAMS", "INVALID_PARETO_ALPHA"
        );

        rBeta.setAlpha(2.0);
        rBeta.setBeta(0.0);
        assertThat(analyzeCodes(schema, cfg)).contains("INVALID_BETA_BETA");
    }

    @Test
    void detectsWhatIfOverlayAndEmpiricalQuantileConflicts() {
        SchemaModel schema = buildMetricsSchema();
        TableConfig tc = new TableConfig();

        ColumnRuleConfig rWhatIf = distRule("NORMAL");
        ColumnRuleConfig.WhatIfOverlay ov = new ColumnRuleConfig.WhatIfOverlay();
        ov.setEnabled(true);
        ov.setShiftPct(-0.99);
        ov.setSpreadMultiplier(0.01);
        ov.setOutlierRate(0.75);
        ov.setOutlierMinMultiplier(10.0);
        ov.setOutlierMaxMultiplier(5.0);
        assertThat(ov.getEnabled()).isTrue();
        rWhatIf.setWhatIf(ov);
        tc.getColumns().put("whatif_num", rWhatIf);

        ColumnRuleConfig rEmpFew = distRule("EMPIRICAL");
        rEmpFew.setQuantiles(List.of(new ColumnRuleConfig.QuantilePoint(0.5, 10.0)));
        tc.getColumns().put("emp_few", rEmpFew);

        ColumnRuleConfig rEmpBad = distRule("EMPIRICAL");
        rEmpBad.setQuantiles(List.of(
                new ColumnRuleConfig.QuantilePoint(0.8, 50.0),
                new ColumnRuleConfig.QuantilePoint(0.2, 10.0),
                new ColumnRuleConfig.QuantilePoint(1.5, 90.0)
        ));
        tc.getColumns().put("emp_bad", rEmpBad);

        assertThat(analyzeCodes(schema, configWith("APP.METRICS", tc))).contains(
                "INVALID_WHATIF_SHIFT", "INVALID_WHATIF_SPREAD",
                "INVALID_WHATIF_OUTLIER_RATE", "INVALID_WHATIF_OUTLIER_BOUNDS",
                "EMPIRICAL_TOO_FEW_QUANTILES", "EMPIRICAL_INVALID_QUANTILE", "EMPIRICAL_UNSORTED_QUANTILES"
        );
    }

    @Test
    void detectsCheckRangeTemporalSeasonalDayGapAndDuplicateBranchConflicts() {
        SchemaModel schema = buildMetricsSchema();
        TableConfig tc = new TableConfig();

        ColumnRuleConfig rChkOvf = rangeRule(0, 150);
        rChkOvf.setMedian(BigDecimal.valueOf(140));
        tc.getColumns().put("chk_overflow", rChkOvf);

        ColumnRuleConfig rChkDisj = rangeRule(200, 300);
        rChkDisj.setMedian(BigDecimal.valueOf(250));
        tc.getColumns().put("chk_disjoint", rChkDisj);

        tc.getColumns().put("bad_dates", dateRangeRule("2025-05-10", "2025-05-01", false));
        tc.getColumns().put("wknd_date", dateRangeRule("2025-05-03", "2025-05-04", true));
        tc.getColumns().put("seasonal_dt", buildInvalidSeasonalRule());

        ColumnRuleConfig rRel = rule(GeneratorType.RELATIVE_DATE);
        rRel.setAfterColumn("bad_dates");
        rRel.setMinDays(1);
        rRel.setMaxDays(10);
        rRel.setDistribution("WEIBULL");
        rRel.setMedian(BigDecimal.valueOf(20));
        rRel.setP90(BigDecimal.valueOf(15));
        tc.getColumns().put("rel_dt", rRel);

        ColumnRuleConfig rCond = rule(GeneratorType.CONDITIONAL);
        rCond.setCases(List.of(
                ColumnRuleConfig.ConditionalBranch.of("#row['id'] > 1", new ColumnRuleConfig()),
                ColumnRuleConfig.ConditionalBranch.of("#row['id']   >   1", new ColumnRuleConfig())
        ));
        tc.getColumns().put("cond_col", rCond);

        assertThat(analyzeCodes(schema, configWith("APP.METRICS", tc))).contains(
                "RANGE_EXCEEDS_CHECK", "RANGE_DISJOINT_FROM_CHECK",
                "START_DATE_AFTER_END_DATE", "BUSINESS_DAYS_WEEKEND_ONLY",
                "SEASONAL_WEIGHT_LENGTH", "SEASONAL_NEGATIVE_WEIGHT", "SEASONAL_ALL_ZERO_WEIGHTS",
                "INVALID_DAY_GAP_DISTRIBUTION", "INVALID_DAY_GAP_MEDIAN", "INVALID_DAY_GAP_P90", "INVALID_DAY_GAP_ORDER",
                "DUPLICATE_CONDITIONAL_BRANCH"
        );
    }

    @Test
    void appliesColumnConflictQuickFixesAndRejectsUnknownAction() {
        SchemaModel schema = buildMetricsSchema();
        TableConfig tc = new TableConfig();
        tc.getColumns().put("computed_num", distRule("NORMAL"));

        ColumnRuleConfig rChkOvf = rangeRule(0, 150);
        rChkOvf.setMedian(BigDecimal.valueOf(140));
        tc.getColumns().put("chk_overflow", rChkOvf);

        ColumnRuleConfig rChkDisj = rangeRule(200, 300);
        rChkDisj.setMedian(BigDecimal.valueOf(250));
        tc.getColumns().put("chk_disjoint", rChkDisj);

        ColumnRuleConfig rCond = rule(GeneratorType.CONDITIONAL);
        rCond.setCases(List.of(
                ColumnRuleConfig.ConditionalBranch.of("#row['id'] > 1", new ColumnRuleConfig()),
                ColumnRuleConfig.ConditionalBranch.of("#row['id']   >   1", new ColumnRuleConfig())
        ));
        tc.getColumns().put("cond_col", rCond);

        ProjectConfig cfg = configWith("APP.METRICS", tc);
        List<ValidationIssue> issues = RuleConflictAnalyzer.analyze(schema, cfg);

        ProjectConfig fixedCurve = RuleConflictFixer.applyFix(schema, cfg, findIssue(issues, "CURVE_ON_DB_MANAGED").quickFix());
        assertThat(fixedCurve.getTables().get("APP.METRICS").getColumns().get("computed_num").getDistribution()).isNull();

        ProjectConfig fixedDisj = RuleConflictFixer.applyFix(schema, cfg, findIssue(issues, "RANGE_DISJOINT_FROM_CHECK").quickFix());
        ColumnRuleConfig fixedDisjRule = fixedDisj.getTables().get("APP.METRICS").getColumns().get("chk_disjoint");
        assertThat(fixedDisjRule.getMin()).isEqualByComparingTo("10");
        assertThat(fixedDisjRule.getMax()).isEqualByComparingTo("100");
        assertThat(fixedDisjRule.getMedian()).isEqualByComparingTo("100");

        // String-typed params exercise dbl() and integer() conversion branches
        ProjectConfig fixedStrParams = RuleConflictFixer.applyFix(schema, cfg, new ValidationIssue.QuickFix(
                "CLAMP_RANGE_TO_CHECK", "Clamp", "Clamp",
                Map.of("tableKey", "APP.METRICS", "columnKey", "chk_overflow", "min", "10", "max", "100")
        ));
        assertThat(fixedStrParams.getTables().get("APP.METRICS").getColumns().get("chk_overflow").getMin())
                .isEqualByComparingTo("10");

        ProjectConfig fixedBranch = RuleConflictFixer.applyFix(schema, cfg, new ValidationIssue.QuickFix(
                "REMOVE_DUPLICATE_BRANCH", "Rm", "Rm",
                Map.of("tableKey", "APP.METRICS", "columnKey", "cond_col", "index", "1")
        ));
        assertThat(fixedBranch.getTables().get("APP.METRICS").getColumns().get("cond_col").getCases()).hasSize(1);

        assertThatThrownBy(() -> RuleConflictFixer.applyFix(schema, cfg,
                new ValidationIssue.QuickFix("NO_SUCH_ACTION", "x", "x", Map.of())))
                .isInstanceOf(IllegalArgumentException.class);
    }

    // -------------------------------------------------------------------------
    // BusinessRuleConflictValidator & StatisticalConflictValidator
    // -------------------------------------------------------------------------

    @Test
    void detectsCardinalityLifecyclePrecedenceAndStepDayGapConflicts() {
        SchemaModel schema = buildParentChildConflictSchema();
        TableConfig tc = new TableConfig();
        tc.setParentTable("PARENT_T");
        tc.setCardinalityDistribution("EXPONENTIAL");
        tc.setCardinalityMean(-2.0);
        tc.setCardinalityDispersion(0.01);

        ParentCardinalityRuleConfig pcr = ParentCardinalityRuleConfig.of("r1", "#parent['id'] > 0", 1, 3);
        pcr.setCardinalityDistribution("BAD_DIST");
        pcr.setCardinalityMean(0.0);
        pcr.setCardinalityDispersion(0.02);
        tc.setParentCardinalityRules(List.of(pcr));

        LifecycleChainConfig lc = new LifecycleChainConfig();
        lc.setDateColumn("evt_dt");
        LifecycleChainConfig.LifecycleStepConfig step = LifecycleChainConfig.LifecycleStepConfig.of("st", 1, 1);
        step.setDayGapMin(2);
        step.setDayGapMax(10);
        step.setDayGapDistribution("GAMMA");
        step.setDayGapMedian(15.0);
        step.setDayGapP90(12.0);
        lc.setSteps(List.of(step));
        tc.setLifecycleChain(lc);

        assertThat(analyzeCodes(schema, configWith("APP.CHILD_T", tc))).contains(
                "PRECEDENCE_LIFECYCLE_OVERRIDES_CARDINALITY",
                "INVALID_CARDINALITY_DISTRIBUTION", "INVALID_CARDINALITY_MEAN", "INVALID_CARDINALITY_DISPERSION",
                "INVALID_DAY_GAP_DISTRIBUTION", "INVALID_DAY_GAP_MEDIAN", "INVALID_DAY_GAP_P90", "INVALID_DAY_GAP_ORDER"
        );
    }

    @Test
    void detectsAllNullGroupConflictsIncludingXorAndNotNull() {
        SchemaModel schema = buildParentChildConflictSchema();
        TableConfig tc = new TableConfig();
        tc.setExclusiveGroups(List.of(ExclusiveGroupConfig.of("xor1", List.of("txt1", "txt2"), true)));

        NullGroupConfig ng0 = new NullGroupConfig();
        ng0.setName("ng0");
        ng0.setColumns(List.of("txt2"));

        NullGroupConfig ng1 = new NullGroupConfig();
        ng1.setName("ng1");
        ng1.setColumns(List.of("txt1"));
        ng1.setNullRate(1.5);
        ng1.setWhen("1 + (");

        NullGroupConfig ng2 = new NullGroupConfig();
        ng2.setColumns(List.of("txt1", "missing_ng", "req_col"));
        ng2.setNullRate(0.2);

        tc.setNullGroups(List.of(ng0, ng1, ng2));

        assertThat(analyzeCodes(schema, configWith("APP.CHILD_T", tc))).contains(
                "NULL_GROUP_TOO_FEW_COLS", "NULL_GROUP_INVALID_RATE", "NULL_GROUP_INVALID_WHEN",
                "NULL_GROUP_COL_NOT_FOUND", "NULL_GROUP_NOT_NULL_COL", "NULL_GROUP_OVERLAP", "NULL_GROUP_XOR_CONFLICT"
        );
    }

    @Test
    void detectsAllTimeSeriesDriftConflicts() {
        SchemaModel schema = buildParentChildConflictSchema();
        TableConfig tc = new TableConfig();
        tc.setParentTable("PARENT_T");

        SiblingSplitConfig split = new SiblingSplitConfig();
        split.setColumn("n1");
        split.setTargetTotal(BigDecimal.valueOf(100));
        tc.setSiblingSplits(List.of(split));

        TimeSeriesDriftConfig tsMissing = new TimeSeriesDriftConfig();
        tsMissing.setColumn("");

        TimeSeriesDriftConfig tsBad1 = new TimeSeriesDriftConfig();
        tsBad1.setColumn("missing_ts");
        tsBad1.setAutocorrelation(1.5);
        tsBad1.setShockStdDev(0.0);
        tsBad1.setMin(100.0);
        tsBad1.setMax(10.0);
        tsBad1.setInitialExpression("1 + (");
        tsBad1.setPartitionBy("parent.missing_pcol");

        TimeSeriesDriftConfig tsWrongType = new TimeSeriesDriftConfig();
        tsWrongType.setColumn("txt1");
        tsWrongType.setPartitionBy("missing_local_part");

        TimeSeriesDriftConfig tsDup1 = new TimeSeriesDriftConfig();
        tsDup1.setColumn("n1");
        TimeSeriesDriftConfig tsDup2 = new TimeSeriesDriftConfig();
        tsDup2.setColumn("n1");

        tc.setTimeSeriesDrifts(List.of(tsMissing, tsBad1, tsWrongType, tsDup1, tsDup2));

        assertThat(analyzeCodes(schema, configWith("APP.CHILD_T", tc))).contains(
                "TS_DRIFT_MISSING_COL", "TS_DRIFT_COL_NOT_FOUND", "TS_DRIFT_WRONG_TYPE", "TS_DRIFT_DUPLICATE_COL",
                "TS_DRIFT_OVERRIDDEN", "TS_DRIFT_INVALID_PHI", "TS_DRIFT_INVALID_SHOCK", "TS_DRIFT_INVALID_BOUNDS",
                "TS_DRIFT_INVALID_INIT_EXPR", "TS_DRIFT_INVALID_PARTITION"
        );
    }

    @Test
    void detectsAllCategoricalDependencyConflictsIncludingCycles() {
        SchemaModel schema = buildParentChildConflictSchema();
        TableConfig tc = new TableConfig();
        tc.setParentTable("PARENT_T");

        CategoricalDependencyConfig cd1 = new CategoricalDependencyConfig();
        cd1.setTargetColumn("");
        cd1.setGivenColumns(List.of());

        CategoricalDependencyConfig cd2 = new CategoricalDependencyConfig();
        cd2.setTargetColumn("missing_tgt");
        cd2.setGivenColumns(List.of("parent.missing_p", "missing_local"));

        CategoricalDependencyConfig cd3 = new CategoricalDependencyConfig();
        cd3.setTargetColumn("txt1");
        cd3.setGivenColumns(List.of("txt1", "txt2"));
        cd3.setDistributions(Map.of("A", List.of(new ColumnRuleConfig.WeightedValue("X", 0))));

        CategoricalDependencyConfig cd4 = new CategoricalDependencyConfig();
        cd4.setTargetColumn("txt2");
        cd4.setGivenColumns(List.of("txt1"));
        cd4.setDistributions(Map.of("X", List.of(new ColumnRuleConfig.WeightedValue("A", 10))));

        CategoricalDependencyConfig cd5 = new CategoricalDependencyConfig();
        cd5.setTargetColumn("txt1");
        cd5.setGivenColumns(List.of("txt2"));
        cd5.setDistributions(Map.of("A", List.of(new ColumnRuleConfig.WeightedValue("X", 10))));

        tc.setCategoricalDependencies(List.of(cd1, cd2, cd3, cd4, cd5));

        assertThat(analyzeCodes(schema, configWith("APP.CHILD_T", tc))).contains(
                "CAT_DEP_MISSING_TARGET", "CAT_DEP_TARGET_NOT_FOUND", "CAT_DEP_DUPLICATE_TARGET",
                "CAT_DEP_NO_GIVENS", "CAT_DEP_GIVEN_NOT_FOUND", "CAT_DEP_SELF_REF",
                "CAT_DEP_EMPTY_DISTRIBUTIONS", "CAT_DEP_ZERO_WEIGHT", "CAT_DEP_CYCLE"
        );
    }

    @Test
    void detectsAllLinkedColumnsValidationConflicts() {
        SchemaModel schema = buildParentChildConflictSchema();
        TableConfig tc = new TableConfig();
        tc.setParentTable("PARENT_T");

        SiblingSplitConfig split = new SiblingSplitConfig();
        split.setColumn("n1");
        split.setTargetTotal(BigDecimal.valueOf(100));
        tc.setSiblingSplits(List.of(split));

        LinkedColumnsConfig lcEmpty = new LinkedColumnsConfig();
        lcEmpty.setColumns(List.of());

        LinkedColumnsConfig lcTooFew = new LinkedColumnsConfig();
        lcTooFew.setName("tooFewLink");
        lcTooFew.setColumns(List.of("n2"));

        LinkedColumnsConfig lcBad = new LinkedColumnsConfig();
        lcBad.setName("badLink");
        lcBad.setColumns(List.of("n1"));
        lcBad.setTailDegreesOfFreedom(1.5);
        lcBad.setWithinParentConsistency(1.2);
        lcBad.setParentColumns(List.of("parent.missing_p", "parent.p_text"));
        LinkedColumnsConfig.CorrelationPair pBlank = new LinkedColumnsConfig.CorrelationPair();
        pBlank.setColumnA("n1");
        pBlank.setColumnB("n1");
        pBlank.setR(0.5);
        lcBad.setCorrelations(List.of(
                pBlank,
                new LinkedColumnsConfig.CorrelationPair("n1", "unknown_v", 0.5),
                new LinkedColumnsConfig.CorrelationPair("n1", "parent.p_text", 1.5),
                new LinkedColumnsConfig.CorrelationPair("n1", "parent.p_text", 0.4),
                new LinkedColumnsConfig.CorrelationPair("parent.p_text", "n1", 0.3)
        ));

        LinkedColumnsConfig lcNonPsd = new LinkedColumnsConfig();
        lcNonPsd.setName("nonPsd");
        lcNonPsd.setColumns(List.of("n1", "n2", "n3", "missing_c", "txt1"));
        lcNonPsd.setWithinParentConsistency(0.5);
        lcNonPsd.setCorrelations(List.of(
                new LinkedColumnsConfig.CorrelationPair("n1", "n2", 0.95),
                new LinkedColumnsConfig.CorrelationPair("n2", "n3", 0.95),
                new LinkedColumnsConfig.CorrelationPair("n1", "n3", -0.95)
        ));

        tc.setLinkedColumns(List.of(lcEmpty, lcTooFew, lcBad, lcNonPsd));

        assertThat(analyzeCodes(schema, configWith("APP.CHILD_T", tc))).contains(
                "LINKED_COLS_EMPTY", "LINKED_COLS_TOO_FEW", "LINKED_INVALID_TAIL_DF", "INVALID_SIBLING_CONSISTENCY",
                "LINKED_COL_NOT_FOUND", "LINKED_COL_WRONG_TYPE", "LINKED_COL_DUPLICATE_GROUP",
                "LINKED_COL_OVERRIDDEN_BY_HARD_RULE", "LINKED_PARENT_COL_NOT_FOUND", "LINKED_PARENT_COL_WRONG_TYPE",
                "LINKED_SELF_OR_BLANK_PAIR", "LINKED_PAIR_UNKNOWN_VAR", "LINKED_INVALID_R", "LINKED_DUPLICATE_PAIR"
        );
    }

    @Test
    void mergesDuplicateLinkedGroupsAndRepairsNonPsdMatrices() {
        SchemaModel schema = buildParentChildConflictSchema();
        TableConfig psdTc = new TableConfig();

        LinkedColumnsConfig gA = new LinkedColumnsConfig();
        gA.setColumns(List.of("n1", "n2"));
        gA.setCorrelations(List.of(new LinkedColumnsConfig.CorrelationPair("n1", "n2", 0.95)));

        LinkedColumnsConfig gB = new LinkedColumnsConfig();
        gB.setColumns(List.of("n2", "n3"));
        gB.setWithinParentConsistency(0.4);
        gB.setCorrelations(List.of(
                new LinkedColumnsConfig.CorrelationPair("n2", "n3", 0.95),
                new LinkedColumnsConfig.CorrelationPair("n1", "n3", -0.95)
        ));
        psdTc.setLinkedColumns(List.of(gA, gB));

        ProjectConfig psdCfg = configWith("APP.CHILD_T", psdTc);
        ValidationIssue mergeIssue = findIssue(RuleConflictAnalyzer.analyze(schema, psdCfg), "LINKED_COL_DUPLICATE_GROUP");
        ProjectConfig merged = RuleConflictFixer.applyFix(schema, psdCfg, mergeIssue.quickFix());
        assertThat(merged.getTables().get("APP.CHILD_T").getLinkedColumns()).hasSize(1);
        assertThat(merged.getTables().get("APP.CHILD_T").getLinkedColumns().getFirst().getWithinParentConsistency())
                .isEqualTo(0.4);

        ValidationIssue nonPsd = findIssue(RuleConflictAnalyzer.analyze(schema, merged), "LINKED_MATRIX_NOT_PSD");
        ProjectConfig repaired = RuleConflictFixer.applyFix(schema, merged, nonPsd.quickFix());
        assertThat(RuleConflictAnalyzer.analyze(schema, repaired))
                .noneMatch(i -> i.code().equals("LINKED_MATRIX_NOT_PSD"));

        merged.getTables().get("APP.CHILD_T").getLinkedColumns().getFirst().setAutoRepairMatrix(true);
        assertThat(analyzeCodes(schema, merged)).contains("LINKED_MATRIX_AUTO_REPAIRED");
    }

    // -------------------------------------------------------------------------
    // Shared fixtures & builders
    // -------------------------------------------------------------------------

    private static ProjectConfig configWith(String tableKey, TableConfig tc) {
        ProjectConfig cfg = new ProjectConfig();
        cfg.getTables().put(tableKey, tc);
        return cfg;
    }

    private static ColumnRuleConfig rule(GeneratorType type) {
        ColumnRuleConfig r = new ColumnRuleConfig();
        r.setType(type);
        return r;
    }

    private static ColumnRuleConfig distRule(String distribution) {
        ColumnRuleConfig r = rule(GeneratorType.RANGE);
        r.setDistribution(distribution);
        return r;
    }

    private static ColumnRuleConfig rangeRule(long min, long max) {
        ColumnRuleConfig r = rule(GeneratorType.RANGE);
        r.setMin(BigDecimal.valueOf(min));
        r.setMax(BigDecimal.valueOf(max));
        return r;
    }

    private static ColumnRuleConfig dateRangeRule(String start, String end, boolean businessDaysOnly) {
        ColumnRuleConfig r = rule(GeneratorType.RANGE);
        r.setStartDate(start);
        r.setEndDate(end);
        if (businessDaysOnly) {
            r.setBusinessDaysOnly(true);
        }
        return r;
    }

    private static ColumnRuleConfig buildInvalidSeasonalRule() {
        ColumnRuleConfig rSeas = distRule("SEASONAL");
        SeasonalPatternConfig sp = new SeasonalPatternConfig();
        sp.setDayOfWeekWeights(List.of(1.0, 2.0));
        sp.setMonthOfYearWeights(List.of(-1.0, 1.0, 1.0, 1.0, 1.0, 1.0, 1.0, 1.0, 1.0, 1.0, 1.0, 1.0));
        sp.setHourOfDayWeights(Collections.nCopies(24, 0.0));
        SeasonalPatternConfig.AnomalyWindow aw = new SeasonalPatternConfig.AnomalyWindow();
        aw.setLabel("bf");
        aw.setStartDate("2025-11-28");
        aw.setEndDate("2025-11-30");
        aw.setMultiplier(3.0);
        assertThat(aw.getLabel()).isEqualTo("bf");
        assertThat(aw.getMultiplier()).isEqualTo(3.0);
        sp.setAnomalyWindows(List.of(aw));
        rSeas.setSeasonalPattern(sp);
        return rSeas;
    }

    private static BusinessInvariantConfig invariant(BusinessInvariantConfig.InvariantType type, String table) {
        BusinessInvariantConfig inv = new BusinessInvariantConfig();
        inv.setType(type);
        inv.setTable(table);
        return inv;
    }

    private static Set<String> analyzeCodes(SchemaModel schema, ProjectConfig cfg) {
        return RuleConflictAnalyzer.analyze(schema, cfg).stream()
                .map(ValidationIssue::code)
                .collect(Collectors.toSet());
    }

    private static ValidationIssue findIssue(List<ValidationIssue> issues, String code) {
        return issues.stream()
                .filter(i -> i.code().equals(code))
                .findFirst()
                .orElseThrow();
    }

    private static SchemaModel buildParentChildLoaderSchema() {
        TableId parentId = TableId.of("APP", "PARENT_ORG");
        TableId childId = TableId.of("APP", "CHILD_EVT");

        TableDef parent = new TableDef(
                parentId,
                List.of(
                        ColumnDef.builder("id", LogicalType.BIGINT).nullable(false).identity(true).build(),
                        ColumnDef.builder("org_code", LogicalType.STRING).length(20).nullable(false).build(),
                        ColumnDef.builder("total_amt", LogicalType.DECIMAL).precision(12).scale(2).nullable(true).build(),
                        ColumnDef.builder("score", LogicalType.DOUBLE).nullable(true).build(),
                        ColumnDef.builder("label", LogicalType.STRING).length(40).nullable(true).build()
                ),
                List.of("id"), List.of(), List.of(), List.of()
        );
        TableDef child = new TableDef(
                childId,
                List.of(
                        ColumnDef.builder("id", LogicalType.BIGINT).nullable(false).identity(true).build(),
                        ColumnDef.builder("parent_id", LogicalType.BIGINT).nullable(false).build(),
                        ColumnDef.builder("code", LogicalType.STRING).length(5).nullable(false).build(),
                        ColumnDef.builder("amount", LogicalType.DECIMAL).precision(10).scale(2).nullable(true).build(),
                        ColumnDef.builder("evt_date", LogicalType.DATE).nullable(true).build(),
                        ColumnDef.builder("end_date", LogicalType.DATE).nullable(true).build(),
                        ColumnDef.builder("status", LogicalType.STRING).length(20).nullable(true).build(),
                        ColumnDef.builder("seq_no", LogicalType.INTEGER).nullable(true).build(),
                        ColumnDef.builder("arc_a", LogicalType.STRING).length(20).nullable(true).build(),
                        ColumnDef.builder("arc_b", LogicalType.STRING).length(20).nullable(false).build(),
                        ColumnDef.builder("tenant_id", LogicalType.BIGINT).nullable(true).build()
                ),
                List.of("id"),
                List.of(),
                List.of(new ForeignKeyDef("FK_CHILD_PARENT", childId, List.of("parent_id"), parentId, List.of("id"), false)),
                List.of()
        );
        return new SchemaModel(DialectType.POSTGRESQL, List.of(parent, child));
    }

    private static SchemaModel buildMetricsSchema() {
        TableId tId = TableId.of("APP", "METRICS");
        TableDef table = new TableDef(
                tId,
                List.of(
                        ColumnDef.builder("id", LogicalType.INTEGER).nullable(false).build(),
                        ColumnDef.builder("uk_num", LogicalType.INTEGER).nullable(false).build(),
                        ColumnDef.builder("computed_num", LogicalType.DOUBLE).computed(true).nullable(true).build(),
                        ColumnDef.builder("drift_num", LogicalType.DOUBLE).nullable(true).build(),
                        ColumnDef.builder("split_num", LogicalType.DECIMAL).precision(10).scale(2).nullable(true).build(),
                        ColumnDef.builder("formula_num", LogicalType.DOUBLE).nullable(true).build(),
                        ColumnDef.builder("log_num", LogicalType.DOUBLE).nullable(true).build(),
                        ColumnDef.builder("poisson_num", LogicalType.INTEGER).nullable(true).build(),
                        ColumnDef.builder("negbin_num", LogicalType.INTEGER).nullable(true).build(),
                        ColumnDef.builder("beta_num", LogicalType.DOUBLE).nullable(true).build(),
                        ColumnDef.builder("pareto_num", LogicalType.DOUBLE).nullable(true).build(),
                        ColumnDef.builder("whatif_num", LogicalType.DOUBLE).nullable(true).build(),
                        ColumnDef.builder("emp_few", LogicalType.DOUBLE).nullable(true).build(),
                        ColumnDef.builder("emp_bad", LogicalType.DOUBLE).nullable(true).build(),
                        ColumnDef.builder("chk_overflow", LogicalType.INTEGER).nullable(true).build(),
                        ColumnDef.builder("chk_disjoint", LogicalType.INTEGER).nullable(true).build(),
                        ColumnDef.builder("bad_dates", LogicalType.DATE).nullable(true).build(),
                        ColumnDef.builder("wknd_date", LogicalType.DATE).nullable(true).build(),
                        ColumnDef.builder("seasonal_dt", LogicalType.TIMESTAMP).nullable(true).build(),
                        ColumnDef.builder("rel_dt", LogicalType.DATE).nullable(true).build(),
                        ColumnDef.builder("cond_col", LogicalType.STRING).length(20).nullable(true).build()
                ),
                List.of("id"),
                List.of(new UniqueConstraintDef("UK_NUM", List.of("uk_num"), false)),
                List.of(),
                List.of(
                        new CheckConstraintDef("CK_OVF", "chk_overflow BETWEEN 10 AND 100", "chk_overflow",
                                List.of(), BigDecimal.TEN, BigDecimal.valueOf(100)),
                        new CheckConstraintDef("CK_DISJ", "chk_disjoint BETWEEN 10 AND 100", "chk_disjoint",
                                List.of(), BigDecimal.TEN, BigDecimal.valueOf(100))
                )
        );
        return new SchemaModel(DialectType.POSTGRESQL, List.of(table));
    }

    private static SchemaModel buildParentChildConflictSchema() {
        TableId pId = TableId.of("APP", "PARENT_T");
        TableId cId = TableId.of("APP", "CHILD_T");

        TableDef parent = new TableDef(
                pId,
                List.of(
                        ColumnDef.builder("id", LogicalType.BIGINT).nullable(false).build(),
                        ColumnDef.builder("p_num", LogicalType.DOUBLE).nullable(true).build(),
                        ColumnDef.builder("p_text", LogicalType.STRING).length(30).nullable(true).build()
                ),
                List.of("id"), List.of(), List.of(), List.of()
        );
        TableDef child = new TableDef(
                cId,
                List.of(
                        ColumnDef.builder("id", LogicalType.BIGINT).nullable(false).build(),
                        ColumnDef.builder("parent_id", LogicalType.BIGINT).nullable(false).build(),
                        ColumnDef.builder("n1", LogicalType.DOUBLE).nullable(true).build(),
                        ColumnDef.builder("n2", LogicalType.DOUBLE).nullable(true).build(),
                        ColumnDef.builder("n3", LogicalType.DOUBLE).nullable(true).build(),
                        ColumnDef.builder("txt1", LogicalType.STRING).length(20).nullable(true).build(),
                        ColumnDef.builder("txt2", LogicalType.STRING).length(20).nullable(true).build(),
                        ColumnDef.builder("req_col", LogicalType.STRING).length(20).nullable(false).build(),
                        ColumnDef.builder("evt_dt", LogicalType.DATE).nullable(true).build()
                ),
                List.of("id"), List.of(),
                List.of(new ForeignKeyDef("FK_C_P", cId, List.of("parent_id"), pId, List.of("id"), false)),
                List.of()
        );
        return new SchemaModel(DialectType.POSTGRESQL, List.of(parent, child));
    }
}
