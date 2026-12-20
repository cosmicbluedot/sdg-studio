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
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ConfigValidatorAndSuggesterMaxCoverageTest {

    // -------------------------------------------------------------------------
    // 1. ProjectConfigLoader: save/load YAML, all validation branches across
    //    column rules, rollups, lifecycle, splits, XOR, LUK, row invariants,
    //    self-ref hierarchy, scoped FKs, state machines, non-overlapping ranges,
    //    project invariants, and DatabaseProfiler suggestions
    // -------------------------------------------------------------------------

    @Test
    void projectConfigLoaderValidatesEveryRuleTypeBusinessRuleAndInvariant(@TempDir Path tempDir) throws Exception {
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
        SchemaModel schema = new SchemaModel(DialectType.POSTGRESQL, List.of(parent, child));

        ProjectConfig cfg = new ProjectConfig();
        cfg.setReferenceDate("NOT_A_DATE");

        // Unknown table entry
        cfg.getTables().put("APP.NO_SUCH_TABLE", new TableConfig());

        // Parent table with invalid rollup rules
        TableConfig parentTc = new TableConfig();
        TableConfig.RollupRuleConfig badRollup1 = new TableConfig.RollupRuleConfig();
        badRollup1.setTargetColumn("missing_target");
        badRollup1.setChildTable("APP.NO_CHILD");
        TableConfig.RollupRuleConfig badRollup2 = new TableConfig.RollupRuleConfig("total_amt", "APP.CHILD_EVT", "missing_child_col", "MEDIAN");
        badRollup2.setOrderByColumn("missing_order_col");
        badRollup2.setWhere("1 + (");
        badRollup2.setChildFkColumns(List.of("parent_id"));
        parentTc.setRollups(List.of(badRollup1, badRollup2));
        cfg.getTables().put("APP.PARENT_ORG", parentTc);

        // Child table exercising every legacy validation error
        TableConfig childTc = new TableConfig();
        childTc.getColumns().put("no_such_col", new ColumnRuleConfig());

        ColumnRuleConfig badCode = new ColumnRuleConfig();
        badCode.setTemplate("MISSING_TPL");
        badCode.setType(GeneratorType.STRING);
        badCode.setMaxLength(12); // exceeds length 5
        badCode.setNullRate(0.2); // on NOT NULL
        childTc.getColumns().put("code", badCode);

        ColumnRuleConfig badRange = new ColumnRuleConfig();
        badRange.setType(GeneratorType.RANGE);
        badRange.setMin(BigDecimal.valueOf(50));
        badRange.setMax(BigDecimal.valueOf(10));
        childTc.getColumns().put("amount", badRange);

        ColumnRuleConfig badDates = new ColumnRuleConfig();
        badDates.setType(GeneratorType.RANGE);
        badDates.setStartDate("BAD_START");
        badDates.setEndDate("BAD_END");
        childTc.getColumns().put("evt_date", badDates);

        ColumnRuleConfig badConstDate = new ColumnRuleConfig();
        badConstDate.setType(GeneratorType.CONSTANT);
        badConstDate.setConstantValue("NOT-A-DATE");
        childTc.getColumns().put("end_date", badConstDate);

        ColumnRuleConfig badWeighted = new ColumnRuleConfig();
        badWeighted.setType(GeneratorType.WEIGHTED_MIX);
        ColumnRuleConfig badComp = new ColumnRuleConfig();
        badComp.setType(GeneratorType.COMPUTED);
        badComp.setExpression("1 + (");
        badWeighted.setVariants(List.of(ColumnRuleConfig.WeightedVariant.of("bad", 50, badComp)));
        childTc.getColumns().put("status", badWeighted);

        ColumnRuleConfig badCond = new ColumnRuleConfig();
        badCond.setType(GeneratorType.CONDITIONAL);
        badCond.setWhen("1 + (");
        badCond.setCases(List.of(ColumnRuleConfig.ConditionalBranch.of("2 + (", badComp)));
        childTc.getColumns().put("seq_no", badCond);

        // 1. parentCardinalityRules errors
        ParentCardinalityRuleConfig badPcr = ParentCardinalityRuleConfig.of("badPcr", "1 + (", -1, -2);
        badPcr.setColumnOverrides(Map.of("missing_ov", new ColumnRuleConfig()));
        childTc.setParentCardinalityRules(List.of(badPcr));

        // 2. lifecycleChain errors (empty steps & bad fields first, then bad step)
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

        // 3. siblingSplits errors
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

        // 4. exclusiveGroups errors
        ExclusiveGroupConfig badXor1 = ExclusiveGroupConfig.of("oneCol", List.of("arc_a"), true);
        ExclusiveGroupConfig badXor2 = ExclusiveGroupConfig.of("badCols", List.of("missing_arc", "arc_b"), true);
        badXor2.setWeights(List.of(100)); // size mismatch
        childTc.setExclusiveGroups(List.of(badXor1, badXor2));

        // 5. logicalUniqueKeys errors
        childTc.setLogicalUniqueKeys(List.of(
                LogicalUniqueKeyConfig.of("emptyLuk", List.of(), null),
                LogicalUniqueKeyConfig.of("badLuk", List.of("missing_luk"), "1 + (")
        ));

        // 6. rowInvariants errors
        childTc.setRowInvariants(List.of(
                RowInvariantConfig.of("blankRi", "  "),
                RowInvariantConfig.of("badRi", "1 + (")
        ));

        // 7. selfRefHierarchy errors
        childTc.setSelfRefHierarchy(SelfRefHierarchyConfig.of(0, 1.5));

        // 8. scopedForeignKeys errors
        childTc.setScopedForeignKeys(List.of(
                ScopedForeignKeyConfig.of("emptySfk", List.of(), "id", "tenant_id"),
                ScopedForeignKeyConfig.of("badSfk", List.of("missing_fk"), "", "missing_local")
        ));

        // 9. stateMachine errors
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

        // 10. nonOverlappingRanges errors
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

        // Project-level invariants covering every InvariantType error branch
        List<BusinessInvariantConfig> invs = new ArrayList<>();
        BusinessInvariantConfig iNoTable = new BusinessInvariantConfig();
        iNoTable.setName("noTable");
        invs.add(iNoTable);

        BusinessInvariantConfig iBadTable = new BusinessInvariantConfig();
        iBadTable.setTable("APP.NO_SUCH");
        invs.add(iBadTable);

        BusinessInvariantConfig iRowPred = new BusinessInvariantConfig();
        iRowPred.setType(BusinessInvariantConfig.InvariantType.ROW_PREDICATE);
        iRowPred.setTable("APP.CHILD_EVT");
        iRowPred.setWhen("1 + (");
        iRowPred.setExpression(" ");
        invs.add(iRowPred);

        BusinessInvariantConfig iCard = new BusinessInvariantConfig();
        iCard.setType(BusinessInvariantConfig.InvariantType.PARENT_CHILD_CARDINALITY);
        iCard.setTable("APP.PARENT_ORG");
        iCard.setChildTable("APP.NO_CHILD");
        invs.add(iCard);

        BusinessInvariantConfig iLifecycle = new BusinessInvariantConfig();
        iLifecycle.setType(BusinessInvariantConfig.InvariantType.LIFECYCLE_ORDER);
        iLifecycle.setTable("APP.CHILD_EVT");
        iLifecycle.setOrderByColumn("missing_ord");
        iLifecycle.setMonotonicDateColumn("missing_mono");
        iLifecycle.setFirstMatchExpression("1 + (");
        iLifecycle.setLastMatchExpression("2 + (");
        invs.add(iLifecycle);

        BusinessInvariantConfig iSum = new BusinessInvariantConfig();
        iSum.setType(BusinessInvariantConfig.InvariantType.SIBLING_SUM);
        iSum.setTable("APP.CHILD_EVT");
        iSum.setSumColumn("missing_sum");
        iSum.setExpectedTotalExpression("1 + (");
        invs.add(iSum);

        BusinessInvariantConfig iLuk = new BusinessInvariantConfig();
        iLuk.setType(BusinessInvariantConfig.InvariantType.LOGICAL_UNIQUE);
        iLuk.setTable("APP.CHILD_EVT");
        iLuk.setColumns(List.of());
        invs.add(iLuk);

        BusinessInvariantConfig iXor = new BusinessInvariantConfig();
        iXor.setType(BusinessInvariantConfig.InvariantType.EXCLUSIVE_GROUP);
        iXor.setTable("APP.CHILD_EVT");
        iXor.setColumns(List.of("missing_xor_col"));
        invs.add(iXor);

        BusinessInvariantConfig iSfk = new BusinessInvariantConfig();
        iSfk.setType(BusinessInvariantConfig.InvariantType.SCOPED_FK);
        iSfk.setTable("APP.CHILD_EVT");
        iSfk.setFkColumns(List.of());
        iSfk.setLocalColumn("missing_loc");
        iSfk.setMatchColumn("");
        invs.add(iSfk);

        BusinessInvariantConfig iSm = new BusinessInvariantConfig();
        iSm.setType(BusinessInvariantConfig.InvariantType.STATE_MACHINE);
        iSm.setTable("APP.CHILD_EVT");
        iSm.setStateColumn("missing_st");
        iSm.setOrderByColumn("missing_ord");
        iSm.setMonotonicDateColumn("missing_mono");
        iSm.setTerminalStates(List.of("DONE"));
        invs.add(iSm);

        BusinessInvariantConfig iNr = new BusinessInvariantConfig();
        iNr.setType(BusinessInvariantConfig.InvariantType.NON_OVERLAPPING_RANGE);
        iNr.setTable("APP.CHILD_EVT");
        iNr.setStartColumn("missing_s");
        iNr.setEndColumn("missing_e");
        invs.add(iNr);
        cfg.setInvariants(invs);

        ProjectConfigLoader loader = new ProjectConfigLoader();
        List<String> errors = loader.validate(schema, cfg);
        assertThat(errors).anyMatch(e -> e.contains("Invalid project referenceDate"));
        assertThat(errors).anyMatch(e -> e.contains("Configured table not found"));
        assertThat(errors).anyMatch(e -> e.contains("Configured column not found"));
        assertThat(errors).anyMatch(e -> e.contains("Unknown template 'MISSING_TPL'"));
        assertThat(errors).anyMatch(e -> e.contains("STRING maxLength"));
        assertThat(errors).anyMatch(e -> e.contains("RANGE min"));
        assertThat(errors).anyMatch(e -> e.contains("Invalid startDate"));
        assertThat(errors).anyMatch(e -> e.contains("Invalid endDate"));
        assertThat(errors).anyMatch(e -> e.contains("Invalid CONSTANT date/timestamp"));
        assertThat(errors).anyMatch(e -> e.contains("WEIGHTED_MIX variant #1"));
        assertThat(errors).anyMatch(e -> e.contains("Unsupported rollup function"));
        assertThat(errors).anyMatch(e -> e.contains("Rollup orderByColumn not found"));
        assertThat(errors).anyMatch(e -> e.contains("parentCardinalityRules"));
        assertThat(errors).anyMatch(e -> e.contains("lifecycleChain"));
        assertThat(errors).anyMatch(e -> e.contains("siblingSplits"));
        assertThat(errors).anyMatch(e -> e.contains("exclusiveGroups"));
        assertThat(errors).anyMatch(e -> e.contains("logicalUniqueKeys"));
        assertThat(errors).anyMatch(e -> e.contains("rowInvariants"));
        assertThat(errors).anyMatch(e -> e.contains("selfRefHierarchy"));
        assertThat(errors).anyMatch(e -> e.contains("scopedForeignKeys"));
        assertThat(errors).anyMatch(e -> e.contains("stateMachine"));
        assertThat(errors).anyMatch(e -> e.contains("nonOverlappingRanges"));
        assertThat(errors).anyMatch(e -> e.contains("Invariant 'noTable' must specify a table"));
        assertThat(errors).anyMatch(e -> e.contains("ROW_PREDICATE"));
        assertThat(errors).anyMatch(e -> e.contains("PARENT_CHILD_CARDINALITY"));
        assertThat(errors).anyMatch(e -> e.contains("monotonicDateColumn not found"));
        assertThat(errors).anyMatch(e -> e.contains("sumColumn not found"));
        assertThat(errors).anyMatch(e -> e.contains("SCOPED_FK"));
        assertThat(errors).anyMatch(e -> e.contains("stateColumn not found"));
        assertThat(errors).anyMatch(e -> e.contains("startColumn not found"));

        // Empty lifecycle steps + empty state machine states
        LifecycleChainConfig emptyLc = new LifecycleChainConfig();
        emptyLc.setAnchorDateExpression("#parent['a'] + (");
        StateMachineConfig emptySm = new StateMachineConfig();
        emptySm.setStateColumn("status");
        TableConfig extraTc = new TableConfig();
        extraTc.setLifecycleChain(emptyLc);
        extraTc.setStateMachine(emptySm);
        ProjectConfig extraCfg = new ProjectConfig();
        extraCfg.getTables().put("APP.CHILD_EVT", extraTc);
        assertThat(loader.validate(schema, extraCfg))
                .anyMatch(e -> e.contains("must define at least one step"))
                .anyMatch(e -> e.contains("must define at least one state"));

        // Save and reload YAML round-trip + applyProfileSuggestions (non-numeric min/max & pure nullRate)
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

    // -------------------------------------------------------------------------
    // 2. ColumnRuleConflictValidator + RuleConflictFixer + RuleConflictAnalyzer:
    //    every curve error, What-If error, CHECK overlap, seasonal vector error,
    //    precedence warnings, and every QuickFix action
    // -------------------------------------------------------------------------

    @Test
    void columnRuleConflictValidatorAndFixerCoverAllDiagnosticsAndQuickFixes() {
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
        SchemaModel schema = new SchemaModel(DialectType.POSTGRESQL, List.of(table));

        ProjectConfig cfg = new ProjectConfig();
        TableConfig tc = new TableConfig();
        tc.setRows(50);

        // Time-series drift on drift_num & sibling split on split_num for precedence warnings
        TimeSeriesDriftConfig ts = new TimeSeriesDriftConfig();
        ts.setName("drift");
        ts.setColumn("drift_num");
        tc.setTimeSeriesDrifts(List.of(ts));

        SiblingSplitConfig split = new SiblingSplitConfig();
        split.setName("alloc");
        split.setColumn("split_num");
        split.setTargetTotal(BigDecimal.valueOf(100));
        tc.setSiblingSplits(List.of(split));

        // 1. invalid nullRate (>1) + invalid zeroRate (>1)
        ColumnRuleConfig rId = new ColumnRuleConfig();
        rId.setType(GeneratorType.RANGE);
        rId.setNullRate(1.5);
        rId.setZeroRate(-0.2);
        tc.getColumns().put("id", rId);

        // 2. unique range too small + zeroRate on unique + nullRate on NOT NULL
        ColumnRuleConfig rUk = new ColumnRuleConfig();
        rUk.setType(GeneratorType.RANGE);
        rUk.setMin(BigDecimal.ONE);
        rUk.setMax(BigDecimal.TEN); // only 10 distinct for 50 rows!
        rUk.setZeroRate(0.2);
        rUk.setNullRate(0.9); // null + zero > 1.0 + on NOT NULL!
        tc.getColumns().put("uk_num", rUk);

        // 3. curve on DB-managed column
        ColumnRuleConfig rComp = new ColumnRuleConfig();
        rComp.setType(GeneratorType.RANGE);
        rComp.setDistribution("NORMAL");
        tc.getColumns().put("computed_num", rComp);

        // 4. curve seeds Time-Series Drift
        ColumnRuleConfig rDrift = new ColumnRuleConfig();
        rDrift.setType(GeneratorType.RANGE);
        rDrift.setDistribution("NORMAL");
        tc.getColumns().put("drift_num", rDrift);

        // 5. curve overridden by Exact Total Split
        ColumnRuleConfig rSplit = new ColumnRuleConfig();
        rSplit.setType(GeneratorType.RANGE);
        rSplit.setDistribution("LOG_NORMAL");
        tc.getColumns().put("split_num", rSplit);

        // 6. curve on COMPUTED formula
        ColumnRuleConfig rFormula = new ColumnRuleConfig();
        rFormula.setType(GeneratorType.COMPUTED);
        rFormula.setExpression("42");
        rFormula.setDistribution("NORMAL");
        tc.getColumns().put("formula_num", rFormula);

        // 7. log-normal non-positive median, stdDev <= 0, median < min, p10 > p90, p10 > median
        ColumnRuleConfig rLog = new ColumnRuleConfig();
        rLog.setType(GeneratorType.RANGE);
        rLog.setDistribution("LOG_NORMAL");
        rLog.setMin(BigDecimal.TEN);
        rLog.setMax(BigDecimal.valueOf(100));
        rLog.setStdDev(BigDecimal.ZERO);
        rLog.setMedian(BigDecimal.ZERO); // < min AND <= 0!
        rLog.setP10(BigDecimal.valueOf(80));
        rLog.setP90(BigDecimal.valueOf(20)); // p10 > p90 AND p10 > median
        tc.getColumns().put("log_num", rLog);

        // 8. poisson mean <= 0 + median > max + median > p90
        ColumnRuleConfig rPois = new ColumnRuleConfig();
        rPois.setType(GeneratorType.RANGE);
        rPois.setDistribution("POISSON");
        rPois.setMin(BigDecimal.ONE);
        rPois.setMax(BigDecimal.TEN);
        rPois.setMean(BigDecimal.ZERO);
        rPois.setMedian(BigDecimal.valueOf(20)); // > max AND > p90
        rPois.setP90(BigDecimal.valueOf(5));
        tc.getColumns().put("poisson_num", rPois);

        // 9. negbin mean <= 0 & dispersion <= 0.05
        ColumnRuleConfig rNb = new ColumnRuleConfig();
        rNb.setType(GeneratorType.RANGE);
        rNb.setDistribution("NEGATIVE_BINOMIAL");
        rNb.setMean(BigDecimal.valueOf(-1));
        rNb.setDispersion(0.01);
        tc.getColumns().put("negbin_num", rNb);

        // 10. beta alpha <= 0 + partial params (beta null)
        ColumnRuleConfig rBeta = new ColumnRuleConfig();
        rBeta.setType(GeneratorType.RANGE);
        rBeta.setDistribution("BETA");
        rBeta.setAlpha(-1.0);
        tc.getColumns().put("beta_num", rBeta);

        // 11. pareto alpha <= 0.1
        ColumnRuleConfig rPareto = new ColumnRuleConfig();
        rPareto.setType(GeneratorType.RANGE);
        rPareto.setDistribution("PARETO");
        rPareto.setAlpha(0.05);
        tc.getColumns().put("pareto_num", rPareto);

        // 12. What-If overlay all 4 error branches
        ColumnRuleConfig rWhatIf = new ColumnRuleConfig();
        rWhatIf.setType(GeneratorType.RANGE);
        rWhatIf.setDistribution("NORMAL");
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

        // 13. Empirical: too few quantiles & invalid + unsorted quantiles
        ColumnRuleConfig rEmpFew = new ColumnRuleConfig();
        rEmpFew.setType(GeneratorType.RANGE);
        rEmpFew.setDistribution("EMPIRICAL");
        rEmpFew.setQuantiles(List.of(new ColumnRuleConfig.QuantilePoint(0.5, 10.0)));
        tc.getColumns().put("emp_few", rEmpFew);

        ColumnRuleConfig rEmpBad = new ColumnRuleConfig();
        rEmpBad.setType(GeneratorType.RANGE);
        rEmpBad.setDistribution("EMPIRICAL");
        rEmpBad.setQuantiles(List.of(
                new ColumnRuleConfig.QuantilePoint(0.8, 50.0),
                new ColumnRuleConfig.QuantilePoint(0.2, 10.0),
                new ColumnRuleConfig.QuantilePoint(1.5, 90.0)
        ));
        tc.getColumns().put("emp_bad", rEmpBad);

        // 14. CHECK overflow & CHECK disjoint
        ColumnRuleConfig rChkOvf = new ColumnRuleConfig();
        rChkOvf.setType(GeneratorType.RANGE);
        rChkOvf.setMin(BigDecimal.ZERO);
        rChkOvf.setMax(BigDecimal.valueOf(150));
        rChkOvf.setMedian(BigDecimal.valueOf(140));
        tc.getColumns().put("chk_overflow", rChkOvf);

        ColumnRuleConfig rChkDisj = new ColumnRuleConfig();
        rChkDisj.setType(GeneratorType.RANGE);
        rChkDisj.setMin(BigDecimal.valueOf(200));
        rChkDisj.setMax(BigDecimal.valueOf(300));
        rChkDisj.setMedian(BigDecimal.valueOf(250));
        tc.getColumns().put("chk_disjoint", rChkDisj);

        // 15. Temporal: startDate > endDate, businessDaysOnly weekend-only, seasonal vector errors
        ColumnRuleConfig rBadDt = new ColumnRuleConfig();
        rBadDt.setType(GeneratorType.RANGE);
        rBadDt.setStartDate("2025-05-10");
        rBadDt.setEndDate("2025-05-01");
        tc.getColumns().put("bad_dates", rBadDt);

        ColumnRuleConfig rWknd = new ColumnRuleConfig();
        rWknd.setType(GeneratorType.RANGE);
        rWknd.setStartDate("2025-05-03"); // Saturday
        rWknd.setEndDate("2025-05-04");   // Sunday
        rWknd.setBusinessDaysOnly(true);
        tc.getColumns().put("wknd_date", rWknd);

        ColumnRuleConfig rSeas = new ColumnRuleConfig();
        rSeas.setType(GeneratorType.RANGE);
        rSeas.setDistribution("SEASONAL");
        SeasonalPatternConfig sp = new SeasonalPatternConfig();
        sp.setDayOfWeekWeights(List.of(1.0, 2.0)); // wrong length
        sp.setMonthOfYearWeights(List.of(-1.0, 1.0, 1.0, 1.0, 1.0, 1.0, 1.0, 1.0, 1.0, 1.0, 1.0, 1.0)); // negative
        sp.setHourOfDayWeights(java.util.Collections.nCopies(24, 0.0)); // all zero
        SeasonalPatternConfig.AnomalyWindow aw = new SeasonalPatternConfig.AnomalyWindow();
        aw.setLabel("bf");
        aw.setStartDate("2025-11-28");
        aw.setEndDate("2025-11-30");
        aw.setMultiplier(3.0);
        assertThat(aw.getLabel()).isEqualTo("bf");
        assertThat(aw.getMultiplier()).isEqualTo(3.0);
        sp.setAnomalyWindows(List.of(aw));
        rSeas.setSeasonalPattern(sp);
        tc.getColumns().put("seasonal_dt", rSeas);

        // 16. RELATIVE_DATE day-gap curve validation
        ColumnRuleConfig rRel = new ColumnRuleConfig();
        rRel.setType(GeneratorType.RELATIVE_DATE);
        rRel.setAfterColumn("bad_dates");
        rRel.setMinDays(1);
        rRel.setMaxDays(10);
        rRel.setDistribution("WEIBULL"); // unsupported day-gap curve
        rRel.setMedian(BigDecimal.valueOf(20)); // outside [1, 10]
        rRel.setP90(BigDecimal.valueOf(15));    // outside [1, 10] AND < median
        tc.getColumns().put("rel_dt", rRel);

        // 17. Duplicate CONDITIONAL branch
        ColumnRuleConfig rCond = new ColumnRuleConfig();
        rCond.setType(GeneratorType.CONDITIONAL);
        rCond.setCases(List.of(
                ColumnRuleConfig.ConditionalBranch.of("#row['id'] > 1", new ColumnRuleConfig()),
                ColumnRuleConfig.ConditionalBranch.of("#row['id']   >   1", new ColumnRuleConfig())
        ));
        tc.getColumns().put("cond_col", rCond);

        // Beta beta <= 0 on separate check via RuleConflictAnalyzer
        cfg.getTables().put("APP.METRICS", tc);

        List<ValidationIssue> issues = RuleConflictAnalyzer.analyze(schema, cfg);
        Set<String> codes = issues.stream().map(ValidationIssue::code).collect(Collectors.toSet());
        assertThat(codes).contains(
                "INVALID_NULL_RATE", "INVALID_ZERO_RATE", "ZERO_RATE_ON_UNIQUE", "NULL_PLUS_ZERO_EXCEEDS_ONE",
                "UNIQUE_RANGE_TOO_SMALL", "CURVE_ON_DB_MANAGED", "CURVE_SEEDS_TIME_SERIES_DRIFT",
                "CURVE_OVERRIDDEN_BY_HARD_RULE", "CURVE_OVERRIDDEN_BY_FORMULA",
                "INVALID_STD_DEV", "MEDIAN_BELOW_MIN", "LOG_NORMAL_NON_POSITIVE_MEDIAN",
                "P10_ABOVE_P90", "P10_ABOVE_MEDIAN", "MEDIAN_ABOVE_MAX", "MEDIAN_ABOVE_P90",
                "INVALID_POISSON_MEAN", "INVALID_NEGBIN_MEAN", "INVALID_NEGBIN_DISPERSION",
                "INVALID_BETA_ALPHA", "BETA_PARTIAL_PARAMS", "INVALID_PARETO_ALPHA",
                "INVALID_WHATIF_SHIFT", "INVALID_WHATIF_SPREAD", "INVALID_WHATIF_OUTLIER_RATE", "INVALID_WHATIF_OUTLIER_BOUNDS",
                "EMPIRICAL_TOO_FEW_QUANTILES", "EMPIRICAL_INVALID_QUANTILE", "EMPIRICAL_UNSORTED_QUANTILES",
                "RANGE_EXCEEDS_CHECK", "RANGE_DISJOINT_FROM_CHECK",
                "START_DATE_AFTER_END_DATE", "BUSINESS_DAYS_WEEKEND_ONLY",
                "SEASONAL_WEIGHT_LENGTH", "SEASONAL_NEGATIVE_WEIGHT", "SEASONAL_ALL_ZERO_WEIGHTS",
                "INVALID_DAY_GAP_DISTRIBUTION", "INVALID_DAY_GAP_MEDIAN", "INVALID_DAY_GAP_P90", "INVALID_DAY_GAP_ORDER",
                "DUPLICATE_CONDITIONAL_BRANCH"
        );

        // Exercise RuleConflictFixer on REMOVE_OVERRIDDEN_CURVE, CLAMP_RANGE_TO_CHECK (disjoint + median clamp + String params),
        // SORT_QUANTILES, REMOVE_DUPLICATE_BRANCH, RESET_NULL_RATE, RESET_ZERO_RATE, and unsupported action
        ValidationIssue removeCurve = issues.stream().filter(i -> i.code().equals("CURVE_ON_DB_MANAGED")).findFirst().orElseThrow();
        ProjectConfig fixedCurve = RuleConflictFixer.applyFix(schema, cfg, removeCurve.quickFix());
        assertThat(fixedCurve.getTables().get("APP.METRICS").getColumns().get("computed_num").getDistribution()).isNull();

        ValidationIssue disjCheck = issues.stream().filter(i -> i.code().equals("RANGE_DISJOINT_FROM_CHECK")).findFirst().orElseThrow();
        ProjectConfig fixedDisj = RuleConflictFixer.applyFix(schema, cfg, disjCheck.quickFix());
        ColumnRuleConfig fixedDisjRule = fixedDisj.getTables().get("APP.METRICS").getColumns().get("chk_disjoint");
        assertThat(fixedDisjRule.getMin()).isEqualByComparingTo("10");
        assertThat(fixedDisjRule.getMax()).isEqualByComparingTo("100");
        assertThat(fixedDisjRule.getMedian()).isEqualByComparingTo("100");

        // String-typed params in RuleConflictFixer.dbl & integer helpers
        ProjectConfig fixedStrParams = RuleConflictFixer.applyFix(schema, cfg, new ValidationIssue.QuickFix(
                "CLAMP_RANGE_TO_CHECK", "Clamp", "Clamp",
                Map.of("tableKey", "APP.METRICS", "columnKey", "chk_overflow", "min", "10", "max", "100")
        ));
        assertThat(fixedStrParams.getTables().get("APP.METRICS").getColumns().get("chk_overflow").getMin()).isEqualByComparingTo("10");

        ProjectConfig fixedBranch = RuleConflictFixer.applyFix(schema, cfg, new ValidationIssue.QuickFix(
                "REMOVE_DUPLICATE_BRANCH", "Rm", "Rm",
                Map.of("tableKey", "APP.METRICS", "columnKey", "cond_col", "index", "1")
        ));
        assertThat(fixedBranch.getTables().get("APP.METRICS").getColumns().get("cond_col").getCases()).hasSize(1);

        assertThatThrownBy(() -> RuleConflictFixer.applyFix(schema, cfg,
                new ValidationIssue.QuickFix("NO_SUCH_ACTION", "x", "x", Map.of())))
                .isInstanceOf(IllegalArgumentException.class);

        // Beta invalid beta (<= 0)
        rBeta.setAlpha(2.0);
        rBeta.setBeta(0.0);
        assertThat(RuleConflictAnalyzer.analyze(schema, cfg))
                .extracting(ValidationIssue::code).contains("INVALID_BETA_BETA");
    }

    // -------------------------------------------------------------------------
    // 3. BusinessRuleConflictValidator + StatisticalConflictValidator:
    //    null groups, time-series drift, categorical CPTs, linked columns,
    //    cardinality distributions, lifecycle/state-machine day-gap curves,
    //    MERGE_LINKED_COLUMNS & REPAIR_CORRELATION_MATRIX fixes
    // -------------------------------------------------------------------------

    @Test
    void businessAndStatisticalConflictValidatorsCoverAllRuleInteractionsAndFixes() {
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
        SchemaModel schema = new SchemaModel(DialectType.POSTGRESQL, List.of(parent, child));

        ProjectConfig cfg = new ProjectConfig();
        TableConfig tc = new TableConfig();
        tc.setParentTable("PARENT_T");
        tc.setCardinalityDistribution("EXPONENTIAL"); // invalid cardinality dist
        tc.setCardinalityMean(-2.0);
        tc.setCardinalityDispersion(0.01);

        // Parent cardinality rule + lifecycle chain (precedence warning + invalid count dist + day-gap error)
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

        // Hard rule on n1 for LINKED_COL_OVERRIDDEN_BY_HARD_RULE and TS_DRIFT_OVERRIDDEN
        SiblingSplitConfig split = new SiblingSplitConfig();
        split.setColumn("n1");
        split.setTargetTotal(BigDecimal.valueOf(100));
        tc.setSiblingSplits(List.of(split));

        // Exclusive group sharing txt1 for NULL_GROUP_XOR_CONFLICT
        tc.setExclusiveGroups(List.of(ExclusiveGroupConfig.of("xor1", List.of("txt1", "txt2"), true)));

        // Null groups covering all 7 BusinessRuleConflictValidator.analyzeNullGroups error codes
        NullGroupConfig ng1 = new NullGroupConfig();
        ng1.setName("ng1");
        ng1.setColumns(List.of("txt1")); // <2 cols + XOR conflict
        ng1.setNullRate(1.5);            // invalid rate
        ng1.setWhen("1 + (");            // invalid when
        NullGroupConfig ng2 = new NullGroupConfig();
        ng2.setColumns(List.of("txt1", "missing_ng", "req_col")); // overlap + missing + NOT NULL
        ng2.setNullRate(0.2);
        tc.setNullGroups(List.of(ng1, ng2));

        // Time-series drifts covering all 10 TS_DRIFT codes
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
        tsDup1.setColumn("n1"); // overridden by SiblingSplit!
        TimeSeriesDriftConfig tsDup2 = new TimeSeriesDriftConfig();
        tsDup2.setColumn("n1"); // duplicate!
        tc.setTimeSeriesDrifts(List.of(tsMissing, tsBad1, tsWrongType, tsDup1, tsDup2));

        // Categorical dependencies covering all 9 CAT_DEP codes including cycle
        CategoricalDependencyConfig cd1 = new CategoricalDependencyConfig();
        cd1.setTargetColumn("");
        cd1.setGivenColumns(List.of());
        CategoricalDependencyConfig cd2 = new CategoricalDependencyConfig();
        cd2.setTargetColumn("missing_tgt");
        cd2.setGivenColumns(List.of("parent.missing_p", "missing_local"));
        CategoricalDependencyConfig cd3 = new CategoricalDependencyConfig();
        cd3.setTargetColumn("txt1");
        cd3.setGivenColumns(List.of("txt1", "txt2")); // self-ref + cycle edge txt2 -> txt1
        cd3.setDistributions(Map.of("A", List.of(new ColumnRuleConfig.WeightedValue("X", 0)))); // zero weight
        CategoricalDependencyConfig cd4 = new CategoricalDependencyConfig();
        cd4.setTargetColumn("txt2");
        cd4.setGivenColumns(List.of("txt1")); // cycle txt1 -> txt2 -> txt1
        cd4.setDistributions(Map.of("X", List.of(new ColumnRuleConfig.WeightedValue("A", 10))));
        CategoricalDependencyConfig cd5 = new CategoricalDependencyConfig();
        cd5.setTargetColumn("txt1"); // duplicate target
        cd5.setGivenColumns(List.of("txt2"));
        cd5.setDistributions(Map.of("A", List.of(new ColumnRuleConfig.WeightedValue("X", 10))));
        tc.setCategoricalDependencies(List.of(cd1, cd2, cd3, cd4, cd5));

        // Linked columns covering every StatisticalConflictValidator.analyzeLinkedColumns code
        LinkedColumnsConfig lcEmpty = new LinkedColumnsConfig();
        lcEmpty.setColumns(List.of());

        LinkedColumnsConfig lcBad = new LinkedColumnsConfig();
        lcBad.setName("badLink");
        lcBad.setColumns(List.of("n1")); // too few
        lcBad.setTailDegreesOfFreedom(1.5);
        lcBad.setWithinParentConsistency(1.2);
        lcBad.setParentColumns(List.of("parent.missing_p", "parent.p_text")); // not found & wrong type!
        LinkedColumnsConfig.CorrelationPair pBlank = new LinkedColumnsConfig.CorrelationPair();
        pBlank.setColumnA("n1");
        pBlank.setColumnB("n1");
        pBlank.setR(0.5);
        lcBad.setCorrelations(List.of(
                pBlank,
                new LinkedColumnsConfig.CorrelationPair("n1", "unknown_v", 0.5),
                new LinkedColumnsConfig.CorrelationPair("n1", "parent.p_text", 1.5),
                new LinkedColumnsConfig.CorrelationPair("n1", "parent.p_text", 0.4),
                new LinkedColumnsConfig.CorrelationPair("parent.p_text", "n1", 0.3) // duplicate pair!
        ));

        // Group with missing col & wrong type + duplicate group on n1 + non-PSD matrix (both autoRepair=false and true)
        LinkedColumnsConfig lcNonPsd = new LinkedColumnsConfig();
        lcNonPsd.setName("nonPsd");
        lcNonPsd.setColumns(List.of("n1", "n2", "n3", "missing_c", "txt1"));
        lcNonPsd.setWithinParentConsistency(0.5);
        lcNonPsd.setCorrelations(List.of(
                new LinkedColumnsConfig.CorrelationPair("n1", "n2", 0.95),
                new LinkedColumnsConfig.CorrelationPair("n2", "n3", 0.95),
                new LinkedColumnsConfig.CorrelationPair("n1", "n3", -0.95)
        ));

        LinkedColumnsConfig lcTooFew = new LinkedColumnsConfig();
        lcTooFew.setName("tooFewLink");
        lcTooFew.setColumns(List.of("n2"));

        tc.setLinkedColumns(List.of(lcEmpty, lcTooFew, lcBad, lcNonPsd));
        cfg.getTables().put("APP.CHILD_T", tc);

        List<ValidationIssue> issues = RuleConflictAnalyzer.analyze(schema, cfg);
        Set<String> codes = issues.stream().map(ValidationIssue::code).collect(Collectors.toSet());
        assertThat(codes).contains(
                "PRECEDENCE_LIFECYCLE_OVERRIDES_CARDINALITY",
                "INVALID_CARDINALITY_DISTRIBUTION", "INVALID_CARDINALITY_MEAN", "INVALID_CARDINALITY_DISPERSION",
                "INVALID_DAY_GAP_DISTRIBUTION", "INVALID_DAY_GAP_MEDIAN", "INVALID_DAY_GAP_P90", "INVALID_DAY_GAP_ORDER",
                "NULL_GROUP_TOO_FEW_COLS", "NULL_GROUP_INVALID_RATE", "NULL_GROUP_INVALID_WHEN",
                "NULL_GROUP_COL_NOT_FOUND", "NULL_GROUP_NOT_NULL_COL", "NULL_GROUP_OVERLAP", "NULL_GROUP_XOR_CONFLICT",
                "TS_DRIFT_MISSING_COL", "TS_DRIFT_COL_NOT_FOUND", "TS_DRIFT_WRONG_TYPE", "TS_DRIFT_DUPLICATE_COL",
                "TS_DRIFT_OVERRIDDEN", "TS_DRIFT_INVALID_PHI", "TS_DRIFT_INVALID_SHOCK", "TS_DRIFT_INVALID_BOUNDS",
                "TS_DRIFT_INVALID_INIT_EXPR", "TS_DRIFT_INVALID_PARTITION",
                "CAT_DEP_MISSING_TARGET", "CAT_DEP_TARGET_NOT_FOUND", "CAT_DEP_DUPLICATE_TARGET",
                "CAT_DEP_NO_GIVENS", "CAT_DEP_GIVEN_NOT_FOUND", "CAT_DEP_SELF_REF",
                "CAT_DEP_EMPTY_DISTRIBUTIONS", "CAT_DEP_ZERO_WEIGHT", "CAT_DEP_CYCLE",
                "LINKED_COLS_EMPTY", "LINKED_COLS_TOO_FEW", "LINKED_INVALID_TAIL_DF", "INVALID_SIBLING_CONSISTENCY",
                "LINKED_COL_NOT_FOUND", "LINKED_COL_WRONG_TYPE", "LINKED_COL_DUPLICATE_GROUP",
                "LINKED_COL_OVERRIDDEN_BY_HARD_RULE", "LINKED_PARENT_COL_NOT_FOUND", "LINKED_PARENT_COL_WRONG_TYPE",
                "LINKED_SELF_OR_BLANK_PAIR", "LINKED_PAIR_UNKNOWN_VAR", "LINKED_INVALID_R", "LINKED_DUPLICATE_PAIR"
        );

        // Clean PSD conflict & MERGE_LINKED_COLUMNS quick fixes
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
        ProjectConfig psdCfg = new ProjectConfig();
        psdCfg.getTables().put("APP.CHILD_T", psdTc);

        ValidationIssue mergeIssue = RuleConflictAnalyzer.analyze(schema, psdCfg).stream()
                .filter(i -> i.code().equals("LINKED_COL_DUPLICATE_GROUP")).findFirst().orElseThrow();
        ProjectConfig merged = RuleConflictFixer.applyFix(schema, psdCfg, mergeIssue.quickFix());
        assertThat(merged.getTables().get("APP.CHILD_T").getLinkedColumns()).hasSize(1);
        assertThat(merged.getTables().get("APP.CHILD_T").getLinkedColumns().getFirst().getWithinParentConsistency())
                .isEqualTo(0.4);

        ValidationIssue nonPsd = RuleConflictAnalyzer.analyze(schema, merged).stream()
                .filter(i -> i.code().equals("LINKED_MATRIX_NOT_PSD")).findFirst().orElseThrow();
        ProjectConfig repaired = RuleConflictFixer.applyFix(schema, merged, nonPsd.quickFix());
        assertThat(RuleConflictAnalyzer.analyze(schema, repaired))
                .noneMatch(i -> i.code().equals("LINKED_MATRIX_NOT_PSD"));

        // autoRepairMatrix = true emits LINKED_MATRIX_AUTO_REPAIRED warning
        merged.getTables().get("APP.CHILD_T").getLinkedColumns().getFirst().setAutoRepairMatrix(true);
        assertThat(RuleConflictAnalyzer.analyze(schema, merged))
                .extracting(ValidationIssue::code).contains("LINKED_MATRIX_AUTO_REPAIRED");
    }

    // -------------------------------------------------------------------------
    // 4. SmartRuleSuggester: every pattern & faker heuristic, two-column date
    //    CHECK, line_total formula, parent rollup, child cardinality, SKIP mode,
    //    existing correlated group preservation, and ProjectConfig wildcards
    // -------------------------------------------------------------------------

    @Test
    void smartRuleSuggesterCoversAllStringHeuristicsRollupsChecksAndProjectConfigHelpers() {
        TableId orderId = TableId.of("SALES", "ORDERS");
        TableId lineId = TableId.of("SALES", "ORDER_LINES");
        TableId skipId = TableId.of("SALES", "AUDIT_SKIP");

        TableDef orders = new TableDef(
                orderId,
                List.of(
                        ColumnDef.builder("id", LogicalType.BIGINT).identity(true).nullable(false).build(),
                        ColumnDef.builder("order_no", LogicalType.STRING).length(20).build(),
                        ColumnDef.builder("invoice_no", LogicalType.STRING).length(20).build(),
                        ColumnDef.builder("contract_no", LogicalType.STRING).length(20).build(),
                        ColumnDef.builder("warehouse_code", LogicalType.STRING).length(10).build(),
                        ColumnDef.builder("customer_code", LogicalType.STRING).length(15).build(),
                        ColumnDef.builder("member_no", LogicalType.STRING).length(12).build(),
                        ColumnDef.builder("account_no", LogicalType.STRING).length(12).build(),
                        ColumnDef.builder("project_code", LogicalType.STRING).length(15).build(),
                        ColumnDef.builder("dept_code", LogicalType.STRING).length(10).build(),
                        ColumnDef.builder("phone_num", LogicalType.STRING).length(20).build(),
                        ColumnDef.builder("tracking_no", LogicalType.STRING).length(6).build(), // triggers fitMask truncation!
                        ColumnDef.builder("short_code", LogicalType.STRING).length(8).build(),
                        ColumnDef.builder("sku_code", LogicalType.STRING).length(15).build(),
                        ColumnDef.builder("company_name", LogicalType.STRING).length(60).build(),
                        ColumnDef.builder("product_name", LogicalType.STRING).length(60).build(),
                        ColumnDef.builder("notes", LogicalType.STRING).length(100).build(),
                        ColumnDef.builder("city", LogicalType.STRING).length(40).build(),
                        ColumnDef.builder("order_date", LogicalType.DATE).build(),
                        ColumnDef.builder("custom_ship_dt", LogicalType.DATE).build(),
                        ColumnDef.builder("total_amount", LogicalType.DECIMAL).precision(12).scale(2).build(),
                        ColumnDef.builder("first_name", LogicalType.STRING).length(30).build(),
                        ColumnDef.builder("last_name", LogicalType.STRING).length(30).build()
                ),
                List.of("id"),
                List.of(),
                List.of(),
                List.of(new CheckConstraintDef("CK_SHIP", "custom_ship_dt >= order_date", "custom_ship_dt",
                        List.of(), null, null, "order_date", ">="))
        );

        TableDef lines = new TableDef(
                lineId,
                List.of(
                        ColumnDef.builder("id", LogicalType.BIGINT).identity(true).nullable(false).build(),
                        ColumnDef.builder("order_id", LogicalType.BIGINT).nullable(false).build(),
                        ColumnDef.builder("quantity", LogicalType.INTEGER).build(),
                        ColumnDef.builder("unit_price", LogicalType.DECIMAL).precision(10).scale(2).build(),
                        ColumnDef.builder("line_total", LogicalType.DECIMAL).precision(12).scale(2).build()
                ),
                List.of("id"),
                List.of(),
                List.of(new ForeignKeyDef("FK_LINE_ORD", lineId, List.of("order_id"), orderId, List.of("id"), false)),
                List.of()
        );

        TableDef skipTbl = new TableDef(
                skipId,
                List.of(ColumnDef.builder("id", LogicalType.BIGINT).build()),
                List.of("id"), List.of(), List.of(), List.of()
        );

        SchemaModel schema = new SchemaModel(DialectType.POSTGRESQL, List.of(orders, lines, skipTbl));

        ProjectConfig existing = new ProjectConfig();
        TableConfig skipTc = new TableConfig();
        skipTc.setMode(TableMode.SKIP);
        existing.getTables().put("AUDIT_SKIP", skipTc);

        // Pre-existing PERSON_EMAIL correlated group on ORDERS (bare name key matching!)
        TableConfig ordTc = new TableConfig();
        TableConfig.CorrelatedGroupConfig existingGrp = new TableConfig.CorrelatedGroupConfig();
        existingGrp.setType("PERSON_EMAIL");
        existingGrp.setColumns(Map.of("firstName", "first_name", "lastName", "last_name"));
        ordTc.setCorrelatedGroups(new ArrayList<>(List.of(existingGrp)));
        existing.getTables().put("ORDERS", ordTc);

        SmartRuleSuggester suggester = new SmartRuleSuggester();
        SmartRuleSuggester.SuggestionResult res = suggester.suggest(schema, existing);
        TableConfig suggestedOrd = res.suggestedConfig().getTables().get("ORDERS");
        TableConfig suggestedLines = res.suggestedConfig().getTables().get("SALES.ORDER_LINES");

        assertThat(suggestedOrd.getColumns().get("sku_code").getMask()).isEqualTo("SKU-####-??");
        assertThat(suggestedOrd.getColumns().get("tracking_no").getMask()).isEqualTo("######"); // truncated to length 6
        assertThat(suggestedOrd.getColumns().get("invoice_no").getMask()).isEqualTo("INV-####-????");
        assertThat(suggestedOrd.getColumns().get("order_no").getMask()).isEqualTo("ORD-######-??");
        assertThat(suggestedOrd.getColumns().get("contract_no").getMask()).isEqualTo("CTR-######-??");
        assertThat(suggestedOrd.getColumns().get("warehouse_code").getMask()).isEqualTo("WH-###");
        assertThat(suggestedOrd.getColumns().get("customer_code").getMask()).isEqualTo("CUST-#####");
        assertThat(suggestedOrd.getColumns().get("member_no").getMask()).isEqualTo("#########");
        assertThat(suggestedOrd.getColumns().get("account_no").getMask()).isEqualTo("ACC-####");
        assertThat(suggestedOrd.getColumns().get("project_code").getMask()).isEqualTo("PRJ-####-??");
        assertThat(suggestedOrd.getColumns().get("dept_code").getMask()).isEqualTo("DPT###");
        assertThat(suggestedOrd.getColumns().get("phone_num").getMask()).isEqualTo("###-###-####");
        assertThat(suggestedOrd.getColumns().get("short_code").getMask()).isEqualTo("########");
        assertThat(suggestedOrd.getColumns().get("company_name").getProvider()).isEqualTo("company.name");
        assertThat(suggestedOrd.getColumns().get("product_name").getProvider()).isEqualTo("commerce.productName");
        assertThat(suggestedOrd.getColumns().get("notes").getProvider()).isEqualTo("lorem.sentence");
        assertThat(suggestedOrd.getColumns().get("city").getProvider()).isEqualTo("address.city");
        assertThat(suggestedOrd.getColumns().get("custom_ship_dt").getType()).isEqualTo(GeneratorType.RELATIVE_DATE);
        assertThat(suggestedOrd.getColumns().get("custom_ship_dt").getAfterColumn()).isEqualTo("order_date");
        assertThat(suggestedOrd.getRollups()).hasSize(1);
        assertThat(suggestedOrd.getRollups().getFirst().getTargetColumn()).isEqualTo("total_amount");

        assertThat(suggestedLines.getColumns().get("line_total").getType()).isEqualTo(GeneratorType.COMPUTED);
        assertThat(suggestedLines.getMinPerParent()).isEqualTo(1);
        assertThat(suggestedLines.getMaxPerParent()).isEqualTo(3);

        // ProjectConfig wildcard template patterns, DataSourceConfig, AssertionConfig, PolymorphicTarget
        ProjectConfig pc = new ProjectConfig();
        ColumnRuleConfig idTpl = new ColumnRuleConfig();
        idTpl.setType(GeneratorType.PATTERN);
        idTpl.setMask("ID-######");
        pc.getTemplates().put("id_tpl", idTpl);
        pc.getTemplateColumnPatterns().put("*_member_?d*", "id_tpl");
        assertThat(pc.resolveColumnRule(orderId, "primary_member_id_v1")).isPresent();
        assertThat(pc.resolveColumnRule(orderId, "unrelated_col")).isEmpty();

        DataSourceConfig ds1 = new DataSourceConfig();
        ds1.setId("core-pg");
        ds1.setName("");
        ds1.setDialect(null);
        ds1.setJdbcUrl("jdbc:postgresql://localhost/core");
        ds1.setSchemas(List.of("public"));
        ds1.setIncludeTables(List.of("orders"));
        assertThat(ds1.getName()).isEqualTo("core-pg");
        assertThat(ds1.getDialect()).isEqualTo(DialectType.GENERIC);
        assertThat(ds1.getJdbcUrl()).contains("postgresql");
        assertThat(ds1.getSchemas()).containsExactly("public");
        assertThat(ds1.getIncludeTables()).containsExactly("orders");

        DataSourceConfig ds2 = new DataSourceConfig("dw", "Warehouse", DialectType.MYSQL);
        pc.setDataSources(List.of(ds1, ds2));
        assertThat(pc.isMultiDataSource()).isTrue();
        assertThat(pc.findDataSource("CORE-PG")).isPresent();
        assertThat(pc.findDataSource(null)).isEmpty();

        ProjectConfig.AssertionConfig ac = new ProjectConfig.AssertionConfig();
        ac.setName("a1");
        ac.setTable("ORDERS");
        ac.setColumn("order_no");
        ac.setMinRows(1L);
        ac.setMaxRows(100L);
        ac.setMaxNullRate(0.05);
        ac.setMinDistinct(5L);
        assertThat(ac.getColumn()).isEqualTo("order_no");
        assertThat(ac.getMaxRows()).isEqualTo(100L);
        assertThat(ac.getMaxNullRate()).isEqualTo(0.05);
        assertThat(ac.getMinDistinct()).isEqualTo(5L);

        TableConfig.PolymorphicTarget pt = new TableConfig.PolymorphicTarget();
        pt.setTable("ORDERS");
        pt.setColumn("id");
        assertThat(pt.getTable()).isEqualTo("ORDERS");
        assertThat(pt.getColumn()).isEqualTo("id");
    }
}
