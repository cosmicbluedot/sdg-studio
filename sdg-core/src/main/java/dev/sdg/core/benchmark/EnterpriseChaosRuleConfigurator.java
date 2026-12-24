package dev.sdg.core.benchmark;

import dev.sdg.core.config.*;

import java.math.BigDecimal;
import java.util.*;

import static dev.sdg.core.benchmark.EnterpriseChaosSpec.*;

/**
 * Wires all 19+ table/column business rule families and streaming {@link BusinessInvariantConfig}
 * assertions onto each 15-table enterprise domain pod produced by {@link EnterpriseChaosWorkloadBuilder}.
 */
final class EnterpriseChaosRuleConfigurator {

    private EnterpriseChaosRuleConfigurator() {}

    static void configurePodRules(
            int pod,
            String schema,
            Map<String, TableConfig> tables,
            List<BusinessInvariantConfig> invariants,
            Map<String, Integer> ruleCounts,
            int orgRows,
            int baseChildRows,
            boolean attachRules,
            boolean attachInvariants
    ) {
        String p = String.format("%03d", pod);
        String orgKey = schema + ".org_" + p;
        String hierKey = schema + ".hierarchy_" + p;
        String bankKey = schema + ".bank_acct_" + p;
        String invHdrKey = schema + ".invoice_hdr_" + p;
        String invLineKey = schema + ".invoice_line_" + p;
        String settleKey = schema + ".settlement_" + p;
        String bookKey = schema + ".booking_" + p;
        String lifeKey = schema + ".lifecycle_evt_" + p;
        String smKey = schema + ".claim_sm_" + p;
        String balKey = schema + ".balance_snap_" + p;
        String vipKey = schema + ".vip_order_" + p;
        String polyKey = schema + ".poly_note_" + p;
        String cycAKey = schema + ".cycle_a_" + p;
        String cycBKey = schema + ".cycle_b_" + p;
        String cycCKey = schema + ".cycle_c_" + p;

        // 1. org_p: root with correlatedGroups, linkedColumns copula, FPE_SSN, scenarios, 3-tier rollup + LAST rollup
        TableConfig orgCfg = new TableConfig();
        orgCfg.setRows(orgRows);
        Map<String, ColumnRuleConfig> orgCols = new LinkedHashMap<>();
        orgCols.put("org_id", seqRule(1L + pod * 1_000_000L));
        orgCols.put("tier", weightedCodeSet(List.of("ENTERPRISE", "TEAM", "SOLO"), List.of(45, 30, 25)));
        orgCols.put("country", weightedCodeSet(List.of("US", "DE", "GB"), List.of(60, 25, 15)));
        orgCols.put("created_date", dateRange("2022-01-01", "2025-01-01"));
        orgCols.put("open_bal", numRange(1000, 50000, "LOGNORMAL"));
        orgCols.put("credit_limit", numRange(5000, 250000, "LOGNORMAL"));
        orgCols.put("tax_id", fpeSsnRule());
        orgCols.put("total_billed", constantRule(BigDecimal.ZERO));
        orgCols.put("last_event_date", constantRule(null));
        orgCfg.setColumns(orgCols);

        if (attachRules) {
            // Correlated group (PERSON_EMAIL)
            TableConfig.CorrelatedGroupConfig corr = new TableConfig.CorrelatedGroupConfig();
            corr.setType("PERSON_EMAIL");
            corr.setColumns(Map.of("contact_name", "fullName", "contact_email", "email"));
            orgCfg.setCorrelatedGroups(List.of(corr));
            inc(ruleCounts, "correlatedGroups");

            // Linked columns copula (open_bal <-> credit_limit)
            LinkedColumnsConfig copula = new LinkedColumnsConfig();
            copula.setName("org-bal-limit-copula-" + p);
            copula.setColumns(List.of("open_bal", "credit_limit"));
            copula.setCorrelations(List.of(new LinkedColumnsConfig.CorrelationPair("open_bal", "credit_limit", 0.78)));
            orgCfg.setLinkedColumns(List.of(copula));
            inc(ruleCounts, "linkedColumns");

            // Scenario override
            TableConfig.ScenarioConfig scen = new TableConfig.ScenarioConfig();
            scen.setName("vip-whale-" + p);
            scen.setCount(Math.min(2, Math.max(1, orgRows / 10)));
            scen.setColumnOverrides(Map.of("tier", constantRule("ENTERPRISE")));
            orgCfg.setScenarios(List.of(scen));
            inc(ruleCounts, "scenarios");

            // 3-tier cascading SUM rollup (invoice_line -> invoice_hdr.line_total_sum -> org.total_billed) + LAST rollup
            TableConfig.RollupRuleConfig rSum = new TableConfig.RollupRuleConfig("total_billed", invHdrKey, "line_total_sum", "SUM");
            TableConfig.RollupRuleConfig rLast = new TableConfig.RollupRuleConfig("last_event_date", lifeKey, "evt_date", "LAST");
            rLast.setOrderByColumn("evt_seq");
            rLast.setWhere("#row['evt_type'] == 'ACTIVATED'");
            orgCfg.setRollups(List.of(rSum, rLast));
            inc(ruleCounts, "rollups", 2);
            inc(ruleCounts, "columnFpeAndCurves", 3);
        }
        tables.put(orgKey, orgCfg);

        // 2. hierarchy_p: self-referencing depth-bounded tree
        TableConfig hierCfg = new TableConfig();
        hierCfg.setRows(baseChildRows);
        hierCfg.setColumns(Map.of("node_id", seqRule(1L)));
        if (attachRules) {
            hierCfg.setSelfRefHierarchy(SelfRefHierarchyConfig.of(5, 0.12));
            inc(ruleCounts, "selfRefHierarchy");
        }
        tables.put(hierKey, hierCfg);

        // 3. bank_acct_p: diamond left-branch parent + credit card pattern
        TableConfig bankCfg = new TableConfig();
        bankCfg.setParentTable(orgKey);
        bankCfg.setMinPerParent(2);
        bankCfg.setMaxPerParent(3);
        Map<String, ColumnRuleConfig> bankCols = new LinkedHashMap<>();
        bankCols.put("acct_id", seqRule(1L));
        bankCols.put("card_ref", fpeCreditCardRule());
        bankCfg.setColumns(bankCols);
        tables.put(bankKey, bankCfg);

        // 4. invoice_hdr_p: composite PK, parentCardinalityRules, rowInvariants, nullGroups, chained CPT, mid-level rollup
        TableConfig hdrCfg = new TableConfig();
        hdrCfg.setParentTable(orgKey);
        Map<String, ColumnRuleConfig> hdrCols = new LinkedHashMap<>();
        hdrCols.put("inv_no", patternRule("INV-" + p + "-######"));
        hdrCols.put("status", weightedCodeSet(List.of("PENDING", "PAID"), List.of(35, 65)));
        hdrCols.put("gross_amt", numRange(100, 10000, "LOGNORMAL"));
        hdrCols.put("discount_amt", numRange(0, 80, "UNIFORM"));
        hdrCols.put("net_amt", computedRule("#row['gross_amt'] - #row['discount_amt']"));
        hdrCols.put("line_total_sum", constantRule(BigDecimal.ZERO));
        hdrCols.put("paid_at", dateRange("2025-02-01", "2026-03-01"));
        hdrCols.put("receipt_no", patternRule("RCP-######"));
        hdrCfg.setColumns(hdrCols);

        if (attachRules) {
            ParentCardinalityRuleConfig pEnt = new ParentCardinalityRuleConfig();
            pEnt.setName("ent-inv-" + p);
            pEnt.setWhen("#parent['tier'] == 'ENTERPRISE'");
            pEnt.setMinPerParent(2);
            pEnt.setMaxPerParent(3);
            ParentCardinalityRuleConfig pOther = new ParentCardinalityRuleConfig();
            pOther.setName("std-inv-" + p);
            pOther.setWhen("#parent['tier'] != 'ENTERPRISE'");
            pOther.setMinPerParent(1);
            pOther.setMaxPerParent(2);
            hdrCfg.setParentCardinalityRules(List.of(pEnt, pOther));
            inc(ruleCounts, "parentCardinalityRules", 2);

            RowInvariantConfig ri = new RowInvariantConfig();
            ri.setName("net-lte-gross-" + p);
            ri.setExpression("#row['net_amt'] <= #row['gross_amt']");
            ri.setMaxRetries(10);
            hdrCfg.setRowInvariants(List.of(ri));
            inc(ruleCounts, "rowInvariants");

            NullGroupConfig ng = new NullGroupConfig();
            ng.setName("pending-unpaid-" + p);
            ng.setColumns(List.of("paid_at", "receipt_no"));
            ng.setWhen("#row['status'] == 'PENDING'");
            ng.setInverseWhenFalse(true);
            hdrCfg.setNullGroups(List.of(ng));
            inc(ruleCounts, "nullGroups");

            CategoricalDependencyConfig cpt1 = new CategoricalDependencyConfig();
            cpt1.setName("parent-to-cycle-" + p);
            cpt1.setGivenColumns(List.of("parent.country", "parent.tier"));
            cpt1.setTargetColumn("billing_cycle");
            cpt1.setDistributions(Map.of(
                    "US|ENTERPRISE", List.of(new ColumnRuleConfig.WeightedValue("ANNUAL", 100)),
                    "*", List.of(new ColumnRuleConfig.WeightedValue("MONTHLY", 100))));
            CategoricalDependencyConfig cpt2 = new CategoricalDependencyConfig();
            cpt2.setName("cycle-to-terms-" + p);
            cpt2.setGivenColumns(List.of("billing_cycle"));
            cpt2.setTargetColumn("net_terms");
            cpt2.setDistributions(Map.of(
                    "ANNUAL", List.of(new ColumnRuleConfig.WeightedValue("NET30", 100)),
                    "MONTHLY", List.of(new ColumnRuleConfig.WeightedValue("DUE_NOW", 100))));
            hdrCfg.setCategoricalDependencies(List.of(cpt1, cpt2));
            inc(ruleCounts, "categoricalDependencies", 2);

            hdrCfg.setRollups(List.of(new TableConfig.RollupRuleConfig("line_total_sum", invLineKey, "line_amt", "SUM")));
            inc(ruleCounts, "rollups");
            inc(ruleCounts, "computedSpel");

            if (attachInvariants) {
                invariants.add(rowInv("inv-net-lte-gross-" + p, invHdrKey, "#row['net_amt'] <= #row['gross_amt']"));
                invariants.add(cardInv("inv-ent-card-" + p, orgKey, invHdrKey, "#row['tier'] == 'ENTERPRISE'", 2, 3));
            }
        } else {
            hdrCfg.setMinPerParent(1);
            hdrCfg.setMaxPerParent(2);
        }
        tables.put(invHdrKey, hdrCfg);

        // 5. invoice_line_p: composite FK, siblingSplits (exact sum 100.00), COMPUTED line_amt
        TableConfig lineCfg = new TableConfig();
        lineCfg.setParentTable(invHdrKey);
        lineCfg.setMinPerParent(2);
        lineCfg.setMaxPerParent(3);
        Map<String, ColumnRuleConfig> lineCols = new LinkedHashMap<>();
        lineCols.put("line_id", seqRule(1L));
        lineCols.put("qty", numRange(1, 10, "UNIFORM"));
        lineCols.put("unit_price", numRange(10, 500, "LOGNORMAL"));
        lineCols.put("line_amt", computedRule("#row['unit_price'] * #row['qty']"));
        lineCfg.setColumns(lineCols);
        if (attachRules) {
            SiblingSplitConfig split = new SiblingSplitConfig();
            split.setName("line-alloc-100-" + p);
            split.setColumn("alloc_pct");
            split.setTargetTotal(new BigDecimal("100.00"));
            split.setScale(2);
            split.setMinShare(new BigDecimal("5.00"));
            lineCfg.setSiblingSplits(List.of(split));
            inc(ruleCounts, "siblingSplits");
            inc(ruleCounts, "computedSpel");

            if (attachInvariants) {
                invariants.add(splitInv("inv-split-100-" + p, invLineKey, "alloc_pct", "100.00", "0.01"));
            }
        }
        tables.put(invLineKey, lineCfg);

        // 6. settlement_p: diamond scopedForeignKeys + exclusiveGroups (XOR) + logicalUniqueKeys
        TableConfig setCfg = new TableConfig();
        setCfg.setParentTable(orgKey);
        setCfg.setMinPerParent(1);
        setCfg.setMaxPerParent(2);
        Map<String, ColumnRuleConfig> setCols = new LinkedHashMap<>();
        setCols.put("settle_id", seqRule(1L));
        setCols.put("channel_code", weightedCodeSet(List.of("ACH", "WIRE", "CARD", "CHECK"), List.of(25, 25, 25, 25)));
        setCols.put("status", weightedCodeSet(List.of("ACTIVE", "ARCHIVED"), List.of(50, 50)));
        setCols.put("ach_ref", patternRule("ACH-######"));
        setCols.put("wire_ref", patternRule("WIR-######"));
        setCols.put("card_ref", patternRule("CRD-######"));
        setCfg.setColumns(setCols);
        if (attachRules) {
            ScopedForeignKeyConfig sfk = new ScopedForeignKeyConfig();
            sfk.setName("same-org-bank-" + p);
            sfk.setFkColumns(List.of("acct_id"));
            sfk.setMatchColumn("org_id");
            sfk.setLocalColumn("org_id");
            sfk.setFallbackPolicy(ScopedForeignKeyConfig.FallbackPolicy.ERROR);
            setCfg.setScopedForeignKeys(List.of(sfk));
            inc(ruleCounts, "scopedForeignKeys");

            setCfg.setExclusiveGroups(List.of(ExclusiveGroupConfig.of("pay-rail-xor-" + p, List.of("ach_ref", "wire_ref", "card_ref"), true)));
            inc(ruleCounts, "exclusiveGroups");

            LogicalUniqueKeyConfig luk = new LogicalUniqueKeyConfig();
            luk.setName("active-org-channel-" + p);
            luk.setColumns(List.of("org_id", "channel_code"));
            luk.setWhere("#row['status'] == 'ACTIVE'");
            setCfg.setLogicalUniqueKeys(List.of(luk));
            inc(ruleCounts, "logicalUniqueKeys");

            if (attachInvariants) {
                invariants.add(sfkInv("inv-sfk-" + p, settleKey, "acct_id", "org_id"));
                invariants.add(xorInv("inv-xor-" + p, settleKey, List.of("ach_ref", "wire_ref", "card_ref")));
            }
        }
        tables.put(settleKey, setCfg);

        // 7. booking_p: nonOverlappingRanges
        TableConfig bookCfg = new TableConfig();
        bookCfg.setParentTable(orgKey);
        bookCfg.setMinPerParent(2);
        bookCfg.setMaxPerParent(3);
        bookCfg.setColumns(Map.of("booking_id", seqRule(1L)));
        if (attachRules) {
            NonOverlappingRangeConfig nor = NonOverlappingRangeConfig.of("no-overlap-" + p, "start_date", "end_date", 2, 10, 1, 5);
            nor.setParentTable(orgKey);
            nor.setAnchorDateExpression("#parent['created_date']");
            bookCfg.setNonOverlappingRanges(List.of(nor));
            inc(ruleCounts, "nonOverlappingRanges");

            if (attachInvariants) {
                invariants.add(norInv("inv-nor-" + p, bookKey, "start_date", "end_date", 1));
            }
        }
        tables.put(bookKey, bookCfg);

        // 8. lifecycle_evt_p: lifecycleChain
        TableConfig lifeCfg = new TableConfig();
        lifeCfg.setParentTable(orgKey);
        lifeCfg.setColumns(Map.of("evt_id", seqRule(1L)));
        if (attachRules) {
            LifecycleChainConfig lc = new LifecycleChainConfig();
            lc.setParentTable(orgKey);
            lc.setSequenceColumn("evt_seq");
            lc.setDateColumn("evt_date");
            lc.setAnchorDateExpression("#parent['created_date']");
            LifecycleChainConfig.LifecycleStepConfig s1 = new LifecycleChainConfig.LifecycleStepConfig();
            s1.setName("created");
            s1.setMinCount(1);
            s1.setMaxCount(1);
            s1.setDayGapMin(0);
            s1.setDayGapMax(0);
            s1.setColumnOverrides(Map.of("evt_type", constantRule("CREATED")));
            LifecycleChainConfig.LifecycleStepConfig s2 = new LifecycleChainConfig.LifecycleStepConfig();
            s2.setName("activated");
            s2.setMinCount(1);
            s2.setMaxCount(2);
            s2.setDayGapMin(1);
            s2.setDayGapMax(15);
            s2.setColumnOverrides(Map.of("evt_type", constantRule("ACTIVATED")));
            lc.setSteps(List.of(s1, s2));
            lifeCfg.setLifecycleChain(lc);
            inc(ruleCounts, "lifecycleChain");

            if (attachInvariants) {
                invariants.add(lifecycleInv("inv-lc-" + p, lifeKey, "evt_seq", "#row['evt_type'] == 'CREATED'", "evt_date"));
            }
        } else {
            lifeCfg.setMinPerParent(1);
            lifeCfg.setMaxPerParent(2);
        }
        tables.put(lifeKey, lifeCfg);

        // 9. claim_sm_p: stateMachine
        TableConfig smCfg = new TableConfig();
        smCfg.setParentTable(orgKey);
        smCfg.setColumns(Map.of("sm_id", seqRule(1L)));
        if (attachRules) {
            StateMachineConfig sm = new StateMachineConfig();
            sm.setName("claim-sm-" + p);
            sm.setParentTable(orgKey);
            sm.setStateColumn("state");
            sm.setSequenceColumn("step_seq");
            sm.setDateColumn("step_date");
            sm.setAnchorDateExpression("#parent['created_date']");
            sm.setInitialState("SUBMITTED");
            sm.setMaxTransitions(4);
            sm.setStates(List.of(
                    stateNode("SUBMITTED", false, 0, 0, List.of(transition("IN_REVIEW", 100))),
                    stateNode("IN_REVIEW", false, 1, 5, List.of(transition("APPROVED", 75), transition("DENIED", 25))),
                    stateNode("APPROVED", true, 1, 5, List.of()),
                    stateNode("DENIED", true, 1, 5, List.of())
            ));
            smCfg.setStateMachine(sm);
            inc(ruleCounts, "stateMachine");
        } else {
            smCfg.setMinPerParent(1);
            smCfg.setMaxPerParent(2);
        }
        tables.put(smKey, smCfg);

        // 10. balance_snap_p: timeSeriesDrifts
        TableConfig balCfg = new TableConfig();
        balCfg.setParentTable(orgKey);
        balCfg.setMinPerParent(2);
        balCfg.setMaxPerParent(3);
        balCfg.setColumns(Map.of("snap_id", seqRule(1L), "balance", numRange(100, 100000, "UNIFORM")));
        if (attachRules) {
            TimeSeriesDriftConfig ts = new TimeSeriesDriftConfig();
            ts.setName("bal-drift-" + p);
            ts.setColumn("balance");
            ts.setAutocorrelation(0.85);
            ts.setDriftPerStep(25.0);
            ts.setShockStdDev(10.0);
            ts.setInitialExpression("#parent['open_bal']");
            balCfg.setTimeSeriesDrifts(List.of(ts));
            inc(ruleCounts, "timeSeriesDrifts");
        }
        tables.put(balKey, balCfg);

        // 11. vip_order_p: filteredForeignKeys
        TableConfig vipCfg = new TableConfig();
        vipCfg.setRows(baseChildRows);
        vipCfg.setColumns(Map.of("vip_order_id", seqRule(1L)));
        if (attachRules) {
            TableConfig.FilteredForeignKeyConfig ffk = new TableConfig.FilteredForeignKeyConfig();
            ffk.setFkColumns(List.of("org_id"));
            ffk.setParentFilterColumn("tier");
            ffk.setParentAllowedValues(List.of("ENTERPRISE"));
            vipCfg.setFilteredForeignKeys(List.of(ffk));
            inc(ruleCounts, "filteredForeignKeys");
        }
        tables.put(vipKey, vipCfg);

        // 12. poly_note_p: polymorphicForeignKeys
        TableConfig polyCfg = new TableConfig();
        polyCfg.setRows(baseChildRows);
        polyCfg.setColumns(Map.of(
                "note_id", seqRule(1L),
                "owner_type", weightedCodeSet(List.of("ORG", "BANK"), List.of(50, 50))));
        if (attachRules) {
            TableConfig.PolymorphicForeignKeyConfig pfk = new TableConfig.PolymorphicForeignKeyConfig();
            pfk.setDiscriminatorColumn("owner_type");
            pfk.setTargetColumn("owner_id");
            Map<String, TableConfig.PolymorphicTarget> targets = new LinkedHashMap<>();
            targets.put("ORG", new TableConfig.PolymorphicTarget(orgKey, "org_id"));
            targets.put("BANK", new TableConfig.PolymorphicTarget(bankKey, "acct_id"));
            pfk.setTargets(targets);
            polyCfg.setPolymorphicForeignKeys(List.of(pfk));
            inc(ruleCounts, "polymorphicForeignKeys");
        }
        tables.put(polyKey, polyCfg);

        // 13-15. cycle_a_p <-> cycle_b_p <-> cycle_c_p (3-node nullable FK cycle + SCD2 on cycle_a_p)
        for (String cycKey : List.of(cycAKey, cycBKey, cycCKey)) {
            TableConfig cCfg = new TableConfig();
            cCfg.setRows(Math.max(10, baseChildRows / 2));
            cCfg.setColumns(Map.of("id", seqRule(1L)));
            if (attachRules && cycKey.equals(cycAKey)) {
                TableConfig.Scd2Config scd2 = new TableConfig.Scd2Config();
                scd2.setEntityKeyColumn("entity_code");
                scd2.setEffectiveDateColumn("eff_date");
                scd2.setExpirationDateColumn("exp_date");
                scd2.setCurrentFlagColumn("is_current");
                scd2.setMinVersions(2);
                scd2.setMaxVersions(3);
                cCfg.setScd2(scd2);
                inc(ruleCounts, "scd2");
            }
            tables.put(cycKey, cCfg);
        }
        if (attachRules) {
            inc(ruleCounts, "cyclicTableTriads");
        }
    }

    private static void inc(Map<String, Integer> map, String key) {
        map.merge(key, 1, Integer::sum);
    }

    private static void inc(Map<String, Integer> map, String key, int delta) {
        map.merge(key, delta, Integer::sum);
    }
}
