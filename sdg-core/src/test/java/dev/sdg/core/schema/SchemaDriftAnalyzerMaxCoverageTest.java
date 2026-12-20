package dev.sdg.core.schema;

import dev.sdg.core.config.*;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.generator.DataMasker;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SchemaDriftAnalyzerMaxCoverageTest {

    private static ColumnDef col(String name, LogicalType type, Integer len, boolean nullable) {
        return ColumnDef.builder(name, type)
                .rawSqlType(type.name())
                .length(len)
                .nullable(nullable)
                .build();
    }

    // ---------------------------------------------------------------------
    // SchemaDriftAnalyzer.analyzeImpact
    // ---------------------------------------------------------------------

    @Test
    void analyzeImpactHandlesNullEmptyAndNonBreakingDiffs() {
        SchemaModel schema = new SchemaModel(DialectType.POSTGRESQL, List.of(
                new TableDef(TableId.of("core", "orders"), List.of(
                        col("id", LogicalType.BIGINT, null, false),
                        col("code", LogicalType.STRING, 20, true)
                ), List.of("id"), List.of(), List.of(), List.of())
        ));
        ProjectConfig cfg = new ProjectConfig();
        SchemaDiff emptyDiff = new SchemaDiff(null, null, null, null, null);

        assertThat(SchemaDriftAnalyzer.analyzeImpact(schema, null, cfg)).isEmpty();
        assertThat(SchemaDriftAnalyzer.analyzeImpact(schema, emptyDiff, null)).isEmpty();
        assertThat(SchemaDriftAnalyzer.analyzeImpact(schema, emptyDiff, cfg)).isEmpty();

        // Non-breaking column and constraint changes produce zero impacted rules
        SchemaDiff nonBreaking = new SchemaDiff(
                List.of(TableId.of("core", "new_table")),
                List.of(),
                List.of(
                        new SchemaDiff.ColumnChange(TableId.of("core", "orders"), "added_col", SchemaDiff.ChangeKind.ADDED, "Added VARCHAR", false),
                        new SchemaDiff.ColumnChange(TableId.of("core", "orders"), "code", SchemaDiff.ChangeKind.LENGTH_WIDENED, "10 -> 20", false),
                        new SchemaDiff.ColumnChange(TableId.of("core", "orders"), "code", SchemaDiff.ChangeKind.NULLABILITY_RELAXED, "NOT NULL -> NULL", false)
                ),
                List.of(),
                List.of(
                        new SchemaDiff.ConstraintChange(TableId.of("core", "orders"), "UNIQUE_REMOVED", "uq_code", "Removed UNIQUE", false),
                        new SchemaDiff.ConstraintChange(TableId.of("core", "orders"), "CHECK_REMOVED", "ck_1", "Removed CHECK", false)
                )
        );
        TableConfig tc = new TableConfig();
        ColumnRuleConfig r = new ColumnRuleConfig();
        r.setType(GeneratorType.STRING);
        tc.getColumns().put("code", r);
        cfg.getTables().put("core.orders", tc);

        assertThat(SchemaDriftAnalyzer.analyzeImpact(schema, nonBreaking, cfg)).isEmpty();
    }

    @Test
    void analyzeImpactDetectsOrphanedTablesAllRuleKindsConstraintsInvariantsAndLogicalFks() {
        TableId ordersId = TableId.of("core", "orders");
        TableId removedId = TableId.of("core", "legacy_audit");
        TableId removedChildId = TableId.of("core", "legacy_lines");
        TableId plainId = TableId.of("core", "plain_tbl");

        SchemaModel current = new SchemaModel(DialectType.POSTGRESQL, List.of(
                new TableDef(ordersId, List.of(col("id", LogicalType.BIGINT, null, false)), List.of("id"), List.of(), List.of(), List.of()),
                new TableDef(plainId, List.of(col("id", LogicalType.BIGINT, null, false)), List.of("id"), List.of(), List.of(), List.of())
        ));

        SchemaDiff diff = new SchemaDiff(
                List.of(),
                List.of(removedId, removedChildId),
                List.of(
                        new SchemaDiff.ColumnChange(ordersId, "col_removed", SchemaDiff.ChangeKind.REMOVED, "Removed", true),
                        new SchemaDiff.ColumnChange(ordersId, "col_retyped", SchemaDiff.ChangeKind.TYPE_CHANGED, "DECIMAL -> STRING", true),
                        new SchemaDiff.ColumnChange(ordersId, "col_tightened", SchemaDiff.ChangeKind.NULLABILITY_TIGHTENED, "NULL -> NOT NULL", true),
                        new SchemaDiff.ColumnChange(ordersId, "col_tightened_zero", SchemaDiff.ChangeKind.NULLABILITY_TIGHTENED, "NULL -> NOT NULL", true),
                        new SchemaDiff.ColumnChange(ordersId, "col_narrowed", SchemaDiff.ChangeKind.LENGTH_NARROWED, "50 -> 10", true),
                        new SchemaDiff.ColumnChange(ordersId, "part_removed", SchemaDiff.ChangeKind.REMOVED, "Removed", true),
                        new SchemaDiff.ColumnChange(ordersId, "part_retyped", SchemaDiff.ChangeKind.TYPE_CHANGED, "INT -> STRING", true),
                        new SchemaDiff.ColumnChange(ordersId, "dc_col", SchemaDiff.ChangeKind.TYPE_CHANGED, "STRING -> INT", true),
                        new SchemaDiff.ColumnChange(ordersId, "range_end", SchemaDiff.ChangeKind.REMOVED, "Removed", true),
                        new SchemaDiff.ColumnChange(ordersId, "range_part", SchemaDiff.ChangeKind.TYPE_CHANGED, "INT -> STRING", true),
                        new SchemaDiff.ColumnChange(ordersId, "sfk_fk", SchemaDiff.ChangeKind.REMOVED, "Removed", true),
                        new SchemaDiff.ColumnChange(ordersId, "lc_date", SchemaDiff.ChangeKind.TYPE_CHANGED, "DATE -> STRING", true),
                        new SchemaDiff.ColumnChange(ordersId, "sm_state", SchemaDiff.ChangeKind.REMOVED, "Removed", true),
                        new SchemaDiff.ColumnChange(ordersId, "sm_seq", SchemaDiff.ChangeKind.TYPE_CHANGED, "INT -> STRING", true),
                        new SchemaDiff.ColumnChange(ordersId, "sm_date", SchemaDiff.ChangeKind.TYPE_CHANGED, "DATE -> STRING", true),
                        new SchemaDiff.ColumnChange(ordersId, "rollup_tgt", SchemaDiff.ChangeKind.TYPE_CHANGED, "DECIMAL -> STRING", true)
                ),
                List.of(),
                List.of(
                        new SchemaDiff.ConstraintChange(ordersId, "FK_REMOVED", "fk_cust", "Removed FK (cust_id) -> core.cust", true),
                        new SchemaDiff.ConstraintChange(ordersId, "PK_CHANGED", "PRIMARY KEY", "(id) -> (id, tenant_id)", true),
                        new SchemaDiff.ConstraintChange(ordersId, "CHECK_ADDED", "ck_pos", "amount > 0", true),
                        new SchemaDiff.ConstraintChange(plainId, "FK_REMOVED", "fk_plain", "Removed FK on plain table", true)
                )
        );

        ProjectConfig cfg = new ProjectConfig();

        // 1. Removed table with lifecycleChain + stateMachine (exercises ruleCount expression)
        TableConfig removedTc = new TableConfig();
        removedTc.setLifecycleChain(new LifecycleChainConfig());
        removedTc.setStateMachine(new StateMachineConfig());
        cfg.getTables().put("core.legacy_audit", removedTc);

        // Null TableConfig entry is safely skipped
        cfg.getTables().put("core.null_tc", null);

        // Plain table with no parentTable/lifecycle/stateMachine/scopedFks ignores FK_REMOVED
        TableConfig plainTc = new TableConfig();
        plainTc.setRollups(null);
        cfg.getTables().put("core.plain_tbl", plainTc);

        // 2. Surviving table configured with EVERY rule kind
        TableConfig tc = new TableConfig();
        tc.setParentTable("core.cust");

        ColumnRuleConfig rRem = new ColumnRuleConfig();
        rRem.setType(GeneratorType.RANGE);
        tc.getColumns().put("col_removed", rRem);

        ColumnRuleConfig rRet = new ColumnRuleConfig();
        rRet.setType(GeneratorType.RANGE);
        tc.getColumns().put("col_retyped", rRet);

        ColumnRuleConfig rTight = new ColumnRuleConfig();
        rTight.setType(GeneratorType.STRING);
        rTight.setNullRate(0.25);
        tc.getColumns().put("col_tightened", rTight);

        ColumnRuleConfig rTightZero = new ColumnRuleConfig();
        rTightZero.setType(GeneratorType.STRING);
        rTightZero.setNullRate(0.0);
        tc.getColumns().put("col_tightened_zero", rTightZero);

        ColumnRuleConfig rNarrow = new ColumnRuleConfig();
        rNarrow.setType(GeneratorType.PATTERN);
        tc.getColumns().put("col_narrowed", rNarrow);

        LinkedColumnsConfig linked = new LinkedColumnsConfig();
        linked.setName(""); // fallback label
        linked.setColumns(List.of("col_removed", "col_retyped", "col_tightened"));
        tc.setLinkedColumns(List.of(linked));

        NullGroupConfig ng = new NullGroupConfig();
        ng.setName("Billing nulls");
        ng.setColumns(List.of("col_removed", "col_tightened", "col_retyped"));
        tc.setNullGroups(List.of(ng));

        TimeSeriesDriftConfig ts1 = new TimeSeriesDriftConfig();
        ts1.setName("Balance drift");
        ts1.setColumn("col_retyped");
        ts1.setPartitionBy("part_retyped");
        TimeSeriesDriftConfig ts2 = new TimeSeriesDriftConfig();
        ts2.setColumn("col_removed");
        ts2.setPartitionBy("part_removed");
        tc.setTimeSeriesDrifts(List.of(ts1, ts2));

        CategoricalDependencyConfig cd1 = new CategoricalDependencyConfig();
        cd1.setName("Status CPT");
        cd1.setTargetColumn("col_removed");
        cd1.setGivenColumns(List.of("col_retyped"));
        CategoricalDependencyConfig cd2 = new CategoricalDependencyConfig();
        cd2.setTargetColumn("col_retyped");
        cd2.setGivenColumns(List.of("part_removed"));
        tc.setCategoricalDependencies(List.of(cd1, cd2));

        ExclusiveGroupConfig xor = ExclusiveGroupConfig.of("Contact XOR", List.of("col_removed", "col_tightened", "col_retyped"), true);
        tc.setExclusiveGroups(List.of(xor));

        LogicalUniqueKeyConfig luk = LogicalUniqueKeyConfig.of("Natural key", List.of("col_removed", "col_retyped"), null);
        tc.setLogicalUniqueKeys(List.of(luk));

        SiblingSplitConfig ss1 = new SiblingSplitConfig();
        ss1.setName("Split A");
        ss1.setColumn("col_removed");
        ss1.setDebitCreditColumn("dc_col");
        tc.setSiblingSplits(List.of(ss1));

        NonOverlappingRangeConfig nor1 = new NonOverlappingRangeConfig();
        nor1.setName("Coverage");
        nor1.setStartColumn("col_retyped");
        nor1.setEndColumn("range_end");
        nor1.setPartitionColumns(List.of("range_part"));
        tc.setNonOverlappingRanges(List.of(nor1));

        ScopedForeignKeyConfig sfk1 = ScopedForeignKeyConfig.of("Same owner", List.of("sfk_fk"), "tenant_id", "col_removed");
        tc.setScopedForeignKeys(List.of(sfk1));

        LifecycleChainConfig lc = new LifecycleChainConfig();
        lc.setSequenceColumn("col_removed");
        lc.setDateColumn("lc_date");
        tc.setLifecycleChain(lc);

        StateMachineConfig sm = new StateMachineConfig();
        sm.setName("Claim flow");
        sm.setStateColumn("sm_state");
        sm.setSequenceColumn("sm_seq");
        sm.setDateColumn("sm_date");
        tc.setStateMachine(sm);

        RowInvariantConfig ri1 = RowInvariantConfig.of("Single quote check", "#row['col_removed'] > 0");
        RowInvariantConfig ri2 = RowInvariantConfig.of("Double quote check", "#row[\"col_removed\"] != null");
        RowInvariantConfig ri3 = RowInvariantConfig.of("Unrelated check", "#row['other'] > 0");
        RowInvariantConfig ri4 = RowInvariantConfig.of("Null expr", null);
        tc.setRowInvariants(List.of(ri1, ri2, ri3, ri4));

        TableConfig.RollupRuleConfig rollup = new TableConfig.RollupRuleConfig("rollup_tgt", "core.lines", "amt", "SUM");
        tc.setRollups(List.of(rollup));

        cfg.getTables().put("core.orders", tc);

        // 3. Project-level invariants
        BusinessInvariantConfig invParentGone = new BusinessInvariantConfig();
        invParentGone.setName("Parent gone");
        invParentGone.setTable("core.legacy_audit");
        BusinessInvariantConfig invChildGone = new BusinessInvariantConfig();
        invChildGone.setName("Child gone");
        invChildGone.setTable("core.orders");
        invChildGone.setChildTable("core.legacy_lines");
        BusinessInvariantConfig invOk = new BusinessInvariantConfig();
        invOk.setName("Surviving");
        invOk.setTable("core.orders");
        cfg.setInvariants(List.of(invParentGone, invChildGone, invOk));

        // 4. Project-level logical FKs
        ProjectConfig.LogicalForeignKeyConfig lfkSrcGone = new ProjectConfig.LogicalForeignKeyConfig();
        lfkSrcGone.setName("lfk_src");
        lfkSrcGone.setSourceTable("core.legacy_audit");
        lfkSrcGone.setTargetTable("core.orders");
        ProjectConfig.LogicalForeignKeyConfig lfkTgtGone = new ProjectConfig.LogicalForeignKeyConfig();
        lfkTgtGone.setName("lfk_tgt");
        lfkTgtGone.setSourceTable("core.orders");
        lfkTgtGone.setTargetTable("core.legacy_lines");
        ProjectConfig.LogicalForeignKeyConfig lfkOk = new ProjectConfig.LogicalForeignKeyConfig();
        lfkOk.setName("lfk_ok");
        lfkOk.setSourceTable("core.orders");
        lfkOk.setTargetTable("core.plain_tbl");
        cfg.setLogicalForeignKeys(List.of(lfkSrcGone, lfkTgtGone, lfkOk));

        List<SchemaDriftAnalyzer.ImpactedRule> impacts = SchemaDriftAnalyzer.analyzeImpact(current, diff, cfg);

        assertThat(impacts).extracting(SchemaDriftAnalyzer.ImpactedRule::ruleKind)
                .contains(
                        "TABLE", "COLUMN_RULE", "LINKED_COLUMNS", "NULL_GROUP",
                        "TIME_SERIES", "CATEGORICAL_DEP", "EXCLUSIVE_GROUP",
                        "LOGICAL_UNIQUE", "SIBLING_SPLIT", "NON_OVERLAPPING",
                        "SCOPED_FK", "LIFECYCLE", "STATE_MACHINE",
                        "ROW_INVARIANT", "ROLLUP", "CONSTRAINT", "INVARIANT", "LOGICAL_FK"
                );
        assertThat(impacts).extracting(SchemaDriftAnalyzer.ImpactedRule::remediationAction)
                .contains(
                        "REMOVE_TABLE_CONFIG", "REMOVE_COLUMN_RULE", "RESET_COLUMN_RULE",
                        "RESET_NULL_RATE", "REVIEW", "PRUNE_LINKED_COLUMN", "PRUNE_NULL_GROUP",
                        "REMOVE_TIME_SERIES", "REMOVE_CATEGORICAL_DEP", "PRUNE_EXCLUSIVE_GROUP",
                        "PRUNE_LOGICAL_UNIQUE", "REMOVE_SIBLING_SPLIT", "REMOVE_INVARIANT",
                        "REMOVE_LOGICAL_FK"
                );
        // Verify col_tightened_zero was NOT flagged and plain_tbl FK_REMOVED was NOT flagged
        assertThat(impacts).noneMatch(i -> "col_tightened_zero".equals(i.column()));
        assertThat(impacts).noneMatch(i -> "core.plain_tbl".equals(i.table()) && "CONSTRAINT".equals(i.ruleKind()));
        // Verify both single- and double-quoted row invariants were caught
        assertThat(impacts.stream().filter(i -> "ROW_INVARIANT".equals(i.ruleKind())).count()).isEqualTo(2);
    }

    // ---------------------------------------------------------------------
    // SchemaDriftAnalyzer.autoHeal
    // ---------------------------------------------------------------------

    @Test
    void autoHealPrunesOrRemediatesEveryRuleCategoryWithoutMutatingDraft() {
        TableDef parentTable = new TableDef(
                TableId.of("core", "customers"),
                List.of(
                        col("id", LogicalType.BIGINT, null, false),
                        col("income", LogicalType.DECIMAL, null, false),
                        col("tier", LogicalType.STRING, 20, false)
                ),
                List.of("id"), List.of(), List.of(), List.of()
        );
        TableDef ordersTable = new TableDef(
                TableId.of("core", "orders"),
                List.of(
                        col("id", LogicalType.BIGINT, null, false),
                        col("cust_id", LogicalType.BIGINT, null, false),
                        col("amount", LogicalType.DECIMAL, null, false),
                        col("tax", LogicalType.DOUBLE, null, true),
                        col("qty", LogicalType.INTEGER, null, false),
                        col("order_date", LogicalType.DATE, null, false),
                        col("created_ts", LogicalType.TIMESTAMP, null, true),
                        col("note", LogicalType.STRING, 100, true),
                        col("flag_bool", LogicalType.BOOLEAN, null, false),
                        col("opt_a", LogicalType.STRING, 20, true),
                        col("opt_b", LogicalType.STRING, 20, true),
                        col("status", LogicalType.STRING, 20, false),
                        col("region", LogicalType.STRING, 20, false)
                ),
                List.of("id"), List.of(), List.of(), List.of()
        );
        SchemaModel current = new SchemaModel(DialectType.POSTGRESQL, List.of(parentTable, ordersTable));

        ProjectConfig draft = new ProjectConfig();
        draft.setDialect(DialectType.POSTGRESQL);

        // Missing table -> auto-removed
        draft.getTables().put("core.deleted_table", new TableConfig());

        // Surviving table keyed by bare table name (exercises resolveTable fallback)
        TableConfig tc = new TableConfig();

        // 1. Column rules
        ColumnRuleConfig orphanedCol = new ColumnRuleConfig();
        orphanedCol.setType(GeneratorType.STRING);
        tc.getColumns().put("missing_col", orphanedCol);

        ColumnRuleConfig notNullWithRate = new ColumnRuleConfig();
        notNullWithRate.setType(GeneratorType.STRING);
        notNullWithRate.setNullRate(0.3);
        tc.getColumns().put("status", notNullWithRate);

        ColumnRuleConfig badNumericRangeOnString = new ColumnRuleConfig();
        badNumericRangeOnString.setType(GeneratorType.RANGE);
        badNumericRangeOnString.setMin(BigDecimal.ONE);
        badNumericRangeOnString.setMax(BigDecimal.TEN);
        tc.getColumns().put("note", badNumericRangeOnString);

        ColumnRuleConfig badDateRangeOnBool = new ColumnRuleConfig();
        badDateRangeOnBool.setType(GeneratorType.RANGE);
        badDateRangeOnBool.setStartDate("2025-01-01");
        badDateRangeOnBool.setEndDate("2025-12-31");
        tc.getColumns().put("flag_bool", badDateRangeOnBool);

        ColumnRuleConfig validNumericRange = new ColumnRuleConfig();
        validNumericRange.setType(GeneratorType.RANGE);
        validNumericRange.setMin(BigDecimal.ONE);
        validNumericRange.setMax(BigDecimal.valueOf(500));
        tc.getColumns().put("amount", validNumericRange);

        ColumnRuleConfig validDateRange = new ColumnRuleConfig();
        validDateRange.setType(GeneratorType.RANGE);
        validDateRange.setStartDate("2025-01-01");
        validDateRange.setEndDate("2025-12-31");
        tc.getColumns().put("order_date", validDateRange);

        // 2. Linked columns: (a) pruned & kept with parent ref, (b) kept with 1 local + parent correlation, (c) removed (<2 vars), (d) untouched
        LinkedColumnsConfig lcPrune = new LinkedColumnsConfig();
        lcPrune.setName("prune_group");
        lcPrune.setColumns(List.of("amount", "tax", "note", "gone"));
        lcPrune.setParentColumns(List.of("parent.income", "  "));
        lcPrune.setCorrelations(List.of(
                new LinkedColumnsConfig.CorrelationPair("amount", "tax", 0.7),
                new LinkedColumnsConfig.CorrelationPair("amount", "note", 0.5),
                new LinkedColumnsConfig.CorrelationPair("parent.income", "amount", 0.6),
                new LinkedColumnsConfig.CorrelationPair("tax", "fk.customers.income", 0.4)
        ));

        LinkedColumnsConfig lcSingleWithParent = new LinkedColumnsConfig();
        lcSingleWithParent.setName("cross_only");
        lcSingleWithParent.setColumns(List.of("created_ts"));
        lcSingleWithParent.setCorrelations(List.of(
                new LinkedColumnsConfig.CorrelationPair("parent.income", "created_ts", 0.3)
        ));

        LinkedColumnsConfig lcDrop = new LinkedColumnsConfig();
        lcDrop.setName("drop_group");
        lcDrop.setColumns(List.of("note", "gone"));

        tc.setLinkedColumns(List.of(lcPrune, lcSingleWithParent, lcDrop));

        // 3. Null groups: (a) pruned from 3 -> 2 nullable, (b) removed (<2 nullable), (c) untouched
        NullGroupConfig ngPrune = new NullGroupConfig();
        ngPrune.setName("ng_prune");
        ngPrune.setColumns(List.of("opt_a", "opt_b", "status")); // status is NOT NULL
        NullGroupConfig ngDrop = new NullGroupConfig();
        ngDrop.setName("ng_drop");
        ngDrop.setColumns(List.of("opt_a", "status"));
        NullGroupConfig ngKeep = new NullGroupConfig();
        ngKeep.setName("ng_keep");
        ngKeep.setColumns(List.of("opt_a", "opt_b"));
        tc.setNullGroups(List.of(ngPrune, ngDrop, ngKeep));

        // 4. Time-series drifts: valid (no part), valid (parent.id), valid (local col), invalid (non-numeric), invalid (bad part)
        TimeSeriesDriftConfig tsNoPart = new TimeSeriesDriftConfig();
        tsNoPart.setName("ts_ok1");
        tsNoPart.setColumn("amount");
        TimeSeriesDriftConfig tsParentPart = new TimeSeriesDriftConfig();
        tsParentPart.setName("ts_ok2");
        tsParentPart.setColumn("qty");
        tsParentPart.setPartitionBy("parent.id");
        TimeSeriesDriftConfig tsLocalPart = new TimeSeriesDriftConfig();
        tsLocalPart.setName("ts_ok3");
        tsLocalPart.setColumn("tax");
        tsLocalPart.setPartitionBy("region");
        TimeSeriesDriftConfig tsBadCol = new TimeSeriesDriftConfig();
        tsBadCol.setName("ts_bad_col");
        tsBadCol.setColumn("note");
        TimeSeriesDriftConfig tsBadPart = new TimeSeriesDriftConfig();
        tsBadPart.setName("ts_bad_part");
        tsBadPart.setColumn("amount");
        tsBadPart.setPartitionBy("missing_part");
        tc.setTimeSeriesDrifts(List.of(tsNoPart, tsParentPart, tsLocalPart, tsBadCol, tsBadPart));

        // 5. Categorical dependencies: valid (local + parent ref), missing target, missing given
        CategoricalDependencyConfig cdOk = new CategoricalDependencyConfig();
        cdOk.setName("cd_ok");
        cdOk.setTargetColumn("status");
        cdOk.setGivenColumns(List.of("region", "parent.tier"));
        CategoricalDependencyConfig cdBadTgt = new CategoricalDependencyConfig();
        cdBadTgt.setName("cd_bad_tgt");
        cdBadTgt.setTargetColumn("gone");
        cdBadTgt.setGivenColumns(List.of("region"));
        CategoricalDependencyConfig cdBadGiven = new CategoricalDependencyConfig();
        cdBadGiven.setName("cd_bad_given");
        cdBadGiven.setTargetColumn("status");
        cdBadGiven.setGivenColumns(List.of("missing_given"));
        tc.setCategoricalDependencies(List.of(cdOk, cdBadTgt, cdBadGiven));

        // 6. Exclusive groups: pruned 3->2 (clears weights), dropped (<2), untouched
        ExclusiveGroupConfig xorPrune = ExclusiveGroupConfig.of("xor_prune", List.of("opt_a", "opt_b", "status"), true);
        xorPrune.setWeights(List.of(50, 30, 20));
        ExclusiveGroupConfig xorDrop = ExclusiveGroupConfig.of("xor_drop", List.of("opt_a", "missing"), true);
        ExclusiveGroupConfig xorKeep = ExclusiveGroupConfig.of("xor_keep", List.of("opt_a", "opt_b"), false);
        tc.setExclusiveGroups(List.of(xorPrune, xorDrop, xorKeep));

        // 7. Logical unique keys: pruned 2->1, removed (all missing), untouched
        LogicalUniqueKeyConfig lukPrune = LogicalUniqueKeyConfig.of("luk_prune", List.of("status", "missing"), null);
        LogicalUniqueKeyConfig lukDrop = LogicalUniqueKeyConfig.of("luk_drop", List.of("missing1", "missing2"), null);
        LogicalUniqueKeyConfig lukKeep = LogicalUniqueKeyConfig.of("luk_keep", List.of("cust_id", "order_date"), null);
        tc.setLogicalUniqueKeys(List.of(lukPrune, lukDrop, lukKeep));

        // 8. Sibling splits: kept & removed
        SiblingSplitConfig ssKeep = new SiblingSplitConfig();
        ssKeep.setName("ss_keep");
        ssKeep.setColumn("amount");
        SiblingSplitConfig ssDrop = new SiblingSplitConfig();
        ssDrop.setName("ss_drop");
        ssDrop.setColumn("gone");
        tc.setSiblingSplits(List.of(ssKeep, ssDrop));

        draft.getTables().put("orders", tc);

        // 9. Masking policies: missing table + surviving table with missing & valid columns
        MaskingConfig masking = new MaskingConfig();
        Map<String, DataMasker.MaskStrategy> goneMask = new LinkedHashMap<>();
        goneMask.put("email", DataMasker.MaskStrategy.EMAIL);
        masking.getTables().put("core.deleted_table", goneMask);
        Map<String, DataMasker.MaskStrategy> ordMask = new LinkedHashMap<>();
        ordMask.put("note", DataMasker.MaskStrategy.TEXT_REDACT);
        ordMask.put("dropped_pii", DataMasker.MaskStrategy.SSN);
        masking.getTables().put("core.orders", ordMask);
        draft.setMasking(masking);

        // 10. Logical foreign keys: valid, missing src table, missing tgt col
        ProjectConfig.LogicalForeignKeyConfig lfkOk = new ProjectConfig.LogicalForeignKeyConfig();
        lfkOk.setName("lfk_ok");
        lfkOk.setSourceTable("core.orders");
        lfkOk.setSourceColumns(List.of("cust_id"));
        lfkOk.setTargetTable("core.customers");
        lfkOk.setTargetColumns(List.of("id"));

        ProjectConfig.LogicalForeignKeyConfig lfkBadTbl = new ProjectConfig.LogicalForeignKeyConfig();
        lfkBadTbl.setName("lfk_bad_tbl");
        lfkBadTbl.setSourceTable("core.deleted_table");
        lfkBadTbl.setSourceColumns(List.of("cust_id"));
        lfkBadTbl.setTargetTable("core.customers");
        lfkBadTbl.setTargetColumns(List.of("id"));

        ProjectConfig.LogicalForeignKeyConfig lfkBadCol = new ProjectConfig.LogicalForeignKeyConfig();
        lfkBadCol.setName("lfk_bad_col");
        lfkBadCol.setSourceTable("core.orders");
        lfkBadCol.setSourceColumns(List.of("cust_id"));
        lfkBadCol.setTargetTable("core.customers");
        lfkBadCol.setTargetColumns(List.of("nonexistent_pk"));
        draft.setLogicalForeignKeys(List.of(lfkOk, lfkBadTbl, lfkBadCol));

        // 11. Business invariants: valid, missing parent, missing child
        BusinessInvariantConfig invOk = new BusinessInvariantConfig();
        invOk.setName("inv_ok");
        invOk.setTable("core.customers");
        invOk.setChildTable("core.orders");
        BusinessInvariantConfig invBadParent = new BusinessInvariantConfig();
        invBadParent.setName("inv_bad_p");
        invBadParent.setTable("core.deleted_table");
        BusinessInvariantConfig invBadChild = new BusinessInvariantConfig();
        invBadChild.setName("inv_bad_c");
        invBadChild.setTable("core.customers");
        invBadChild.setChildTable("core.deleted_table");
        draft.setInvariants(List.of(invOk, invBadParent, invBadChild));

        SchemaDriftAnalyzer.HealResult res = SchemaDriftAnalyzer.autoHeal(current, draft);
        ProjectConfig healed = res.healedConfig();

        // Draft was not mutated
        assertThat(draft.getTables()).containsKey("core.deleted_table");
        assertThat(draft.getTables().get("orders").getColumns()).containsKeys("missing_col", "note", "flag_bool");

        // Healed state verified
        assertThat(healed.getTables()).doesNotContainKey("core.deleted_table").containsKey("orders");
        TableConfig htc = healed.getTables().get("orders");
        assertThat(htc.getColumns()).doesNotContainKeys("missing_col", "note", "flag_bool")
                .containsKeys("status", "amount", "order_date");
        assertThat(htc.getColumns().get("status").getNullRate()).isEqualTo(0.0);

        assertThat(htc.getLinkedColumns()).hasSize(2);
        assertThat(htc.getLinkedColumns().getFirst().getColumns()).containsExactly("amount", "tax");
        assertThat(htc.getLinkedColumns().getFirst().getCorrelations()).hasSize(3);

        assertThat(htc.getNullGroups()).hasSize(2);
        assertThat(htc.getNullGroups().getFirst().getColumns()).containsExactly("opt_a", "opt_b");

        assertThat(htc.getTimeSeriesDrifts()).hasSize(3);
        assertThat(htc.getCategoricalDependencies()).hasSize(1);

        assertThat(htc.getExclusiveGroups()).hasSize(2);
        assertThat(htc.getExclusiveGroups().getFirst().getColumns()).containsExactly("opt_a", "opt_b");
        assertThat(htc.getExclusiveGroups().getFirst().getWeights()).isEmpty();

        assertThat(htc.getLogicalUniqueKeys()).hasSize(2);
        assertThat(htc.getLogicalUniqueKeys().getFirst().getColumns()).containsExactly("status");

        assertThat(htc.getSiblingSplits()).hasSize(1);

        assertThat(healed.getMasking().getTables()).doesNotContainKey("core.deleted_table");
        assertThat(healed.getMasking().getTables().get("core.orders")).containsOnlyKeys("note");

        assertThat(healed.getLogicalForeignKeys()).hasSize(1);
        assertThat(healed.getInvariants()).hasSize(1);
        assertThat(res.actionsTaken()).isNotEmpty();
    }

    // ---------------------------------------------------------------------
    // SchemaDiff full matrix
    // ---------------------------------------------------------------------

    @Test
    void schemaDiffDetectsWideningRelaxationAndAllConstraintDrifts() {
        TableId parentId = TableId.of("app", "parent");
        TableId childId = TableId.of("app", "child");

        TableDef parentV1 = new TableDef(parentId, List.of(col("id", LogicalType.BIGINT, null, false)),
                List.of("id"), List.of(), List.of(), List.of());
        TableDef childV1 = new TableDef(
                childId,
                List.of(
                        col("id", LogicalType.BIGINT, null, false),
                        col("parent_id", LogicalType.BIGINT, null, false),
                        col("code", LogicalType.STRING, 10, false),
                        col("score", LogicalType.INTEGER, null, false)
                ),
                List.of(), // no PK initially -> formats as "(none)"
                List.of(
                        new UniqueConstraintDef("pk_ignored", List.of("id"), true),
                        new UniqueConstraintDef("uq_old", List.of("code"), false),
                        new UniqueConstraintDef("uq_kept", List.of("parent_id"), false)
                ),
                List.of(
                        new ForeignKeyDef("fk_kept", childId, List.of("parent_id"), parentId, List.of("id"), false),
                        new ForeignKeyDef("fk_dropped", childId, List.of("id"), parentId, List.of("id"), false)
                ),
                List.of(
                        new CheckConstraintDef("ck_kept", "score >= 0", "score", List.of(), BigDecimal.ZERO, null),
                        new CheckConstraintDef("ck_dropped", "code <> ''", "code", List.of(), null, null)
                )
        );

        TableDef childV2 = new TableDef(
                childId,
                List.of(
                        col("id", LogicalType.BIGINT, null, false),
                        col("parent_id", LogicalType.BIGINT, null, false),
                        col("code", LogicalType.STRING, 50, true), // widened & relaxed
                        col("score", LogicalType.DECIMAL, null, false) // type changed
                ),
                List.of("id"), // PK added -> PK_CHANGED
                List.of(
                        new UniqueConstraintDef("pk_v2", List.of("id"), true),
                        new UniqueConstraintDef("uq_kept", List.of("parent_id"), false),
                        new UniqueConstraintDef("uq_new", List.of("code", "score"), false)
                ),
                List.of(
                        new ForeignKeyDef("fk_kept", childId, List.of("parent_id"), parentId, List.of("id"), false),
                        new ForeignKeyDef("fk_added", childId, List.of("score"), parentId, List.of("id"), false)
                ),
                List.of(
                        new CheckConstraintDef("ck_kept", "  SCORE   >= 0 ", "score", List.of(), BigDecimal.ZERO, null),
                        new CheckConstraintDef("ck_added", "score <= 100", "score", List.of(), null, BigDecimal.valueOf(100))
                )
        );

        SchemaModel v1 = new SchemaModel(DialectType.POSTGRESQL, List.of(parentV1, childV1));
        SchemaModel v2 = new SchemaModel(DialectType.POSTGRESQL, List.of(parentV1, childV2));
        SchemaDiff diff = SchemaDiff.compare(v1, v2);

        assertThat(diff.hasChanges()).isTrue();
        assertThat(diff.hasBreakingChanges()).isTrue();
        assertThat(diff.columnChanges()).extracting(SchemaDiff.ColumnChange::kind)
                .contains(SchemaDiff.ChangeKind.LENGTH_WIDENED, SchemaDiff.ChangeKind.NULLABILITY_RELAXED, SchemaDiff.ChangeKind.TYPE_CHANGED);
        assertThat(diff.constraintChanges()).extracting(SchemaDiff.ConstraintChange::kind)
                .contains("PK_CHANGED", "FK_ADDED", "FK_REMOVED", "UNIQUE_ADDED", "UNIQUE_REMOVED", "CHECK_ADDED", "CHECK_REMOVED");

        // 4-arg constructor and hasChanges / hasBreakingChanges edge cases
        SchemaDiff legacy = new SchemaDiff(List.of(), List.of(), List.of(), List.of());
        assertThat(legacy.hasChanges()).isFalse();
        assertThat(legacy.hasBreakingChanges()).isFalse();

        SchemaDiff addedOnly = new SchemaDiff(List.of(childId), List.of(), List.of(), List.of(), List.of());
        assertThat(addedOnly.hasChanges()).isTrue();
        assertThat(addedOnly.hasBreakingChanges()).isFalse();

        SchemaDiff colOnly = new SchemaDiff(List.of(), List.of(),
                List.of(new SchemaDiff.ColumnChange(childId, "x", SchemaDiff.ChangeKind.ADDED, "Added", false)),
                List.of(), List.of());
        assertThat(colOnly.hasChanges()).isTrue();
        assertThat(colOnly.hasBreakingChanges()).isFalse();

        SchemaDiff nonBreakCon = new SchemaDiff(List.of(), List.of(), List.of(), List.of(),
                List.of(new SchemaDiff.ConstraintChange(childId, "CHECK_REMOVED", "ck", "Removed", false)));
        assertThat(nonBreakCon.hasChanges()).isTrue();
        assertThat(nonBreakCon.hasBreakingChanges()).isFalse();

        SchemaDiff breakCon = new SchemaDiff(List.of(), List.of(), List.of(), List.of(),
                List.of(new SchemaDiff.ConstraintChange(childId, "CHECK_ADDED", "ck", "x > 0", true)));
        assertThat(breakCon.hasChanges()).isTrue();
        assertThat(breakCon.hasBreakingChanges()).isTrue();
    }

    // ---------------------------------------------------------------------
    // SchemaModel, TableDef, ColumnDef, TableId, ForeignKeyDef, CheckConstraintDef, UniqueConstraintDef
    // ---------------------------------------------------------------------

    @Test
    void schemaModelAndValueObjectsCoverAllConstructorsGuardsAndLookups() {
        // TableId constructors, quote stripping, blank validation, matchesIgnoreCase, equals
        TableId twoArg = new TableId("core", "member");
        assertThat(twoArg.dataSource()).isNull();
        assertThat(twoArg.matchesIgnoreCase(TableId.of("CORE", "MEMBER"))).isTrue();
        assertThat(twoArg.matchesIgnoreCase(null)).isFalse();
        assertThat(twoArg.equals("not-a-table-id")).isFalse();
        assertThat(TableId.of("  ", "  ", "\"orders\"").qualifiedName()).isEqualTo("orders");
        assertThat(TableId.of("`db`", "[tbl]").sqlName()).isEqualTo("db.tbl");
        assertThat(TableId.of("a").name()).isEqualTo("a"); // 1-char name
        assertThat(TableId.parse("ds1::app.orders", null, null).qualifiedName()).isEqualTo("ds1::app.orders");
        assertThat(TableId.parse("::orders", "defDs", "defSch").dataSource()).isEqualTo("defDs");
        assertThatThrownBy(() -> TableId.of("   ")).isInstanceOf(IllegalArgumentException.class);

        // ColumnDef builder & defaults
        ColumnDef rawNull = new ColumnDef("c1", null, LogicalType.INTEGER, 0, null, null, true, null, false, false, false);
        assertThat(rawNull.rawSqlType()).isEqualTo("INTEGER");
        assertThat(rawNull.isAutoGenerated()).isFalse();
        assertThat(rawNull.effectiveMaxLength(50)).isEqualTo(50);

        ColumnDef idCol = ColumnDef.builder("id", LogicalType.BIGINT)
                .defaultExpression("NEXT VALUE FOR seq")
                .identity(true)
                .nullable(false)
                .build();
        ColumnDef compCol = ColumnDef.builder("full_name", LogicalType.STRING).computed(true).length(100).build();
        ColumnDef tempCol = ColumnDef.builder("sys_start", LogicalType.TIMESTAMP).temporal(true).build();
        assertThat(idCol.isAutoGenerated()).isTrue();
        assertThat(compCol.isAutoGenerated()).isTrue();
        assertThat(tempCol.isAutoGenerated()).isTrue();
        assertThat(compCol.effectiveMaxLength(50)).isEqualTo(100);
        assertThat(idCol.defaultExpression()).isEqualTo("NEXT VALUE FOR seq");

        // UniqueConstraintDef
        assertThatThrownBy(() -> new UniqueConstraintDef("uq", List.of(), false))
                .isInstanceOf(IllegalArgumentException.class);
        UniqueConstraintDef autoPk = new UniqueConstraintDef(null, List.of("a", "b"), true);
        assertThat(autoPk.name()).isEqualTo("PK_a_b");
        assertThat(autoPk.isComposite()).isTrue();
        UniqueConstraintDef autoUq = new UniqueConstraintDef("  ", List.of("c"), false);
        assertThat(autoUq.name()).isEqualTo("UQ_c");
        assertThat(autoUq.isComposite()).isFalse();

        // ForeignKeyDef
        TableId t1 = TableId.of("app", "orders");
        TableId t2 = TableId.of("app", "customers");
        assertThatThrownBy(() -> new ForeignKeyDef("fk", t1, List.of(), t2, List.of(), false))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ForeignKeyDef("fk", t1, List.of("a", "b"), t2, List.of("id"), false))
                .isInstanceOf(IllegalArgumentException.class);
        ForeignKeyDef autoFk = new ForeignKeyDef("  ", t1, List.of("a", "b"), t2, List.of("x", "y"), false);
        assertThat(autoFk.name()).isEqualTo("FK_orders_a_b");
        assertThat(autoFk.isComposite()).isTrue();

        // CheckConstraintDef
        CheckConstraintDef ckDefaultName = new CheckConstraintDef(" ", "x >= 0", "x", null, null, BigDecimal.TEN);
        assertThat(ckDefaultName.name()).startsWith("CK_");
        assertThat(ckDefaultName.allowedValues()).isEmpty();
        assertThat(ckDefaultName.hasNumericRange()).isTrue();
        assertThat(ckDefaultName.hasColumnComparison()).isFalse();

        CheckConstraintDef ckNeitherBound = new CheckConstraintDef("ck_none", "x IS NOT NULL", "x", List.of(), null, null, "y", "  ");
        assertThat(ckNeitherBound.hasNumericRange()).isFalse();
        assertThat(ckNeitherBound.hasColumnComparison()).isFalse();
        CheckConstraintDef ckBlankCol = new CheckConstraintDef("ck_bc", "x > y", "x", List.of(), null, null, " ", ">");
        assertThat(ckBlankCol.hasColumnComparison()).isFalse();
        CheckConstraintDef ckNullOp = new CheckConstraintDef("ck_no", "x > y", "x", List.of(), null, null, "y", null);
        assertThat(ckNullOp.hasColumnComparison()).isFalse();

        // TableDef null lists, findColumn(null), isCompositePrimaryKey, directInsertColumns
        TableDef tblNullLists = new TableDef(t1, List.of(idCol, compCol, tempCol, rawNull), null, null, null, null);
        assertThat(tblNullLists.findColumn(null)).isEmpty();
        assertThat(tblNullLists.isCompositePrimaryKey()).isFalse();
        assertThat(tblNullLists.directInsertColumns(true)).extracting(ColumnDef::name).containsExactly("id", "c1");
        assertThat(tblNullLists.directInsertColumns(false)).extracting(ColumnDef::name).containsExactly("c1");

        TableDef compositePkTbl = new TableDef(t2, List.of(idCol, rawNull), List.of("id", "c1"), List.of(), List.of(), List.of());
        assertThat(compositePkTbl.isCompositePrimaryKey()).isTrue();

        // SchemaModel: dialectFor, withDataSource (blank, null, cross-source FK), findTable variants, incomingForeignKeys
        TableId crossTarget = TableId.of("crm", "public", "accounts");
        ForeignKeyDef intraFk = new ForeignKeyDef("fk_intra", t1, List.of("c1"), t2, List.of("id"), false);
        ForeignKeyDef crossFk = new ForeignKeyDef("fk_cross", t1, List.of("id"), crossTarget, List.of("id"), true);
        TableDef ordersWithFks = tblNullLists.withAdditionalForeignKey(intraFk).withAdditionalForeignKey(crossFk);

        SchemaModel baseSchema = new SchemaModel(DialectType.POSTGRESQL, List.of(ordersWithFks, compositePkTbl));
        assertThat(baseSchema.withDataSource(null)).isSameAs(baseSchema);
        assertThat(baseSchema.withDataSource("  ")).isSameAs(baseSchema);
        assertThat(baseSchema.incomingForeignKeys(t2)).containsExactly(intraFk);
        assertThat(baseSchema.findTable((TableId) null)).isEmpty();
        assertThat(baseSchema.findTable(TableId.of("orders"))).isPresent();
        assertThat(baseSchema.findTable(TableId.of("other_schema", "orders"))).isEmpty();

        SchemaModel scoped = baseSchema.withDataSource("erp");
        assertThat(scoped.dialectFor(null)).isEqualTo(DialectType.POSTGRESQL);
        assertThat(scoped.dialectFor(TableId.of("erp", "app", "orders"))).isEqualTo(DialectType.POSTGRESQL);
        assertThat(scoped.dialectFor(TableId.of("unknown_ds", "app", "orders"))).isEqualTo(DialectType.POSTGRESQL);
        assertThat(scoped.dialectFor(TableId.of("app", "orders"))).isEqualTo(DialectType.POSTGRESQL);
        // Cross-source FK keeps its existing dataSource, intra-source FK gets prefixed with "erp"
        TableDef scopedOrders = scoped.requireTable(TableId.of("erp", "app", "orders"));
        assertThat(scopedOrders.foreignKeys()).extracting(fk -> fk.targetTable().dataSource())
                .containsExactly("erp", "crm");
        assertThat(scoped.findTable(TableId.of("app", "orders"))).isPresent();
        assertThat(scoped.findTable(TableId.of("erp", null, "orders"))).isPresent();
        assertThat(scoped.findTable(TableId.of("other", null, "orders"))).isEmpty();
    }
}
