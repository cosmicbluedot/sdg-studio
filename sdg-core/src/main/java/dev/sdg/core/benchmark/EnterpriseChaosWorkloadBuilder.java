package dev.sdg.core.benchmark;

import dev.sdg.core.config.BusinessInvariantConfig;
import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.TableConfig;
import dev.sdg.core.schema.*;

import java.math.BigDecimal;
import java.util.*;

/**
 * Deterministically builds a large-scale multi-schema enterprise estate (default 3,000 tables
 * across 12 schemas, 100+ instances of all 20 rule types, cyclic/diamond/composite/self-ref/polymorphic
 * relationships, and multi-million-row targets) without parsing giant DDL strings.
 */
public final class EnterpriseChaosWorkloadBuilder {

    private EnterpriseChaosWorkloadBuilder() {}

    public static EnterpriseChaosSpec.Workload build(EnterpriseChaosSpec.Options options) {
        Objects.requireNonNull(options, "options must not be null");
        int totalTables = options.tableCount();
        int pods = totalTables / EnterpriseChaosSpec.TABLES_PER_POD;
        int remainder = totalTables % EnterpriseChaosSpec.TABLES_PER_POD;
        int ruledPods = Math.min(pods, options.rulesPerType());

        // Estimate rows per pod so total generated rows matches targetRows closely across all pods & remainder tables.
        // Each 15-table pod emits ~26 * orgRows total rows across org + children + cycles.
        long avgRowsPerPod = Math.max(260L, options.targetRows() / Math.max(1, pods));
        int orgRows = (int) Math.max(10L, Math.min(200_000L, avgRowsPerPod / 26L));
        int baseChildRows = Math.max(10, orgRows * 2);

        List<TableDef> tableDefs = new ArrayList<>(totalTables);
        Map<String, TableConfig> tableConfigs = new LinkedHashMap<>(totalTables);
        List<BusinessInvariantConfig> invariants = new ArrayList<>();
        Map<String, Integer> ruleCounts = new LinkedHashMap<>();

        TableId firstOrgId = null;
        for (int pod = 0; pod < pods; pod++) {
            String schema = EnterpriseChaosSpec.ENTERPRISE_SCHEMAS.get(pod % EnterpriseChaosSpec.ENTERPRISE_SCHEMAS.size());
            boolean attachRules = pod < ruledPods;
            List<TableDef> podTables = buildPodSchema(pod, schema);
            if (firstOrgId == null) {
                firstOrgId = podTables.getFirst().id();
            }
            tableDefs.addAll(podTables);
            EnterpriseChaosRuleConfigurator.configurePodRules(
                    pod, schema, tableConfigs, invariants, ruleCounts,
                    orgRows, baseChildRows, attachRules, options.includeStreamingInvariants());
        }

        // Remainder satellite tables linked to the first root org so exact tableCount is met
        for (int r = 0; r < remainder; r++) {
            String schema = EnterpriseChaosSpec.ENTERPRISE_SCHEMAS.get(r % EnterpriseChaosSpec.ENTERPRISE_SCHEMAS.size());
            String name = String.format("sat_extra_%03d", r);
            TableId tid = TableId.of(schema, name);
            TableDef sat = new TableDef(
                    tid,
                    List.of(
                            col("id", LogicalType.BIGINT, null, null, null, false),
                            col("org_id", LogicalType.BIGINT, null, null, null, false),
                            col("payload", LogicalType.STRING, 80, null, null, false)
                    ),
                    List.of("id"),
                    List.of(),
                    List.of(new ForeignKeyDef("fk_" + name + "_org", tid, List.of("org_id"), firstOrgId, List.of("org_id"), false)),
                    List.of()
            );
            tableDefs.add(sat);
            TableConfig satCfg = new TableConfig();
            satCfg.setRows(Math.max(10, orgRows));
            satCfg.setColumns(Map.of("id", EnterpriseChaosSpec.seqRule(1L)));
            tableConfigs.put(tid.sqlName(), satCfg);
        }

        ProjectConfig cfg = new ProjectConfig();
        cfg.setName("enterprise-chaos-" + totalTables + "t");
        cfg.setDialect(options.dialect());
        cfg.setSeed(options.seed());
        cfg.setReferenceDate("2026-06-15");
        cfg.setDefaultRows(orgRows);
        cfg.setTables(tableConfigs);
        cfg.setInvariants(invariants);

        SchemaModel schemaModel = new SchemaModel(options.dialect(), tableDefs);
        int totalRules = ruleCounts.values().stream().mapToInt(Integer::intValue).sum();
        return new EnterpriseChaosSpec.Workload(
                options, schemaModel, cfg, pods, ruledPods, ruleCounts, totalRules, invariants.size());
    }

    private static List<TableDef> buildPodSchema(int pod, String schema) {
        String p = String.format("%03d", pod);
        TableId orgId = TableId.of(schema, "org_" + p);
        TableId hierId = TableId.of(schema, "hierarchy_" + p);
        TableId bankId = TableId.of(schema, "bank_acct_" + p);
        TableId hdrId = TableId.of(schema, "invoice_hdr_" + p);
        TableId lineId = TableId.of(schema, "invoice_line_" + p);
        TableId settleId = TableId.of(schema, "settlement_" + p);
        TableId bookId = TableId.of(schema, "booking_" + p);
        TableId lifeId = TableId.of(schema, "lifecycle_evt_" + p);
        TableId smId = TableId.of(schema, "claim_sm_" + p);
        TableId balId = TableId.of(schema, "balance_snap_" + p);
        TableId vipId = TableId.of(schema, "vip_order_" + p);
        TableId polyId = TableId.of(schema, "poly_note_" + p);
        TableId cycA = TableId.of(schema, "cycle_a_" + p);
        TableId cycB = TableId.of(schema, "cycle_b_" + p);
        TableId cycC = TableId.of(schema, "cycle_c_" + p);

        TableDef org = new TableDef(
                orgId,
                List.of(
                        col("org_id", LogicalType.BIGINT, null, null, null, false),
                        col("tier", LogicalType.STRING, 16, null, null, false),
                        col("country", LogicalType.STRING, 8, null, null, false),
                        col("contact_name", LogicalType.STRING, 80, null, null, false),
                        col("contact_email", LogicalType.STRING, 120, null, null, false),
                        col("tax_id", LogicalType.STRING, 20, null, null, false),
                        col("created_date", LogicalType.DATE, null, null, null, false),
                        col("open_bal", LogicalType.DECIMAL, null, 14, 2, false),
                        col("credit_limit", LogicalType.DECIMAL, null, 14, 2, false),
                        col("total_billed", LogicalType.DECIMAL, null, 18, 2, false),
                        col("last_event_date", LogicalType.DATE, null, null, null, true)
                ),
                List.of("org_id"), List.of(), List.of(),
                List.of(new CheckConstraintDef("ck_tier_" + p, "tier IN ('ENTERPRISE','TEAM','SOLO')",
                        "tier", List.of("ENTERPRISE", "TEAM", "SOLO"), null, null))
        );

        TableDef hier = new TableDef(
                hierId,
                List.of(
                        col("node_id", LogicalType.BIGINT, null, null, null, false),
                        col("org_id", LogicalType.BIGINT, null, null, null, false),
                        col("parent_node_id", LogicalType.BIGINT, null, null, null, true),
                        col("node_name", LogicalType.STRING, 64, null, null, false)
                ),
                List.of("node_id"), List.of(),
                List.of(
                        new ForeignKeyDef("fk_hier_org_" + p, hierId, List.of("org_id"), orgId, List.of("org_id"), false),
                        new ForeignKeyDef("fk_hier_self_" + p, hierId, List.of("parent_node_id"), hierId, List.of("node_id"), false)
                ),
                List.of()
        );

        TableDef bank = new TableDef(
                bankId,
                List.of(
                        col("acct_id", LogicalType.BIGINT, null, null, null, false),
                        col("org_id", LogicalType.BIGINT, null, null, null, false),
                        col("acct_code", LogicalType.STRING, 24, null, null, false),
                        col("card_ref", LogicalType.STRING, 25, null, null, false),
                        col("eff_date", LogicalType.DATE, null, null, null, false),
                        col("exp_date", LogicalType.DATE, null, null, null, false),
                        col("is_current", LogicalType.CHAR, 1, null, null, false)
                ),
                List.of("acct_id"), List.of(),
                List.of(new ForeignKeyDef("fk_bank_org_" + p, bankId, List.of("org_id"), orgId, List.of("org_id"), false)),
                List.of()
        );

        TableDef hdr = new TableDef(
                hdrId,
                List.of(
                        col("org_id", LogicalType.BIGINT, null, null, null, false),
                        col("inv_no", LogicalType.STRING, 32, null, null, false),
                        col("status", LogicalType.STRING, 16, null, null, false),
                        col("billing_cycle", LogicalType.STRING, 16, null, null, false),
                        col("net_terms", LogicalType.STRING, 16, null, null, false),
                        col("gross_amt", LogicalType.DECIMAL, null, 14, 2, false),
                        col("discount_amt", LogicalType.DECIMAL, null, 14, 2, false),
                        col("net_amt", LogicalType.DECIMAL, null, 14, 2, false),
                        col("line_total_sum", LogicalType.DECIMAL, null, 18, 2, false),
                        col("paid_at", LogicalType.DATE, null, null, null, true),
                        col("receipt_no", LogicalType.STRING, 24, null, null, true)
                ),
                List.of("org_id", "inv_no"), List.of(),
                List.of(new ForeignKeyDef("fk_hdr_org_" + p, hdrId, List.of("org_id"), orgId, List.of("org_id"), false)),
                List.of(new CheckConstraintDef("ck_gross_" + p, "gross_amt >= 100.00", "gross_amt",
                        List.of(), new BigDecimal("100.00"), null))
        );

        TableDef line = new TableDef(
                lineId,
                List.of(
                        col("line_id", LogicalType.BIGINT, null, null, null, false),
                        col("org_id", LogicalType.BIGINT, null, null, null, false),
                        col("inv_no", LogicalType.STRING, 32, null, null, false),
                        col("qty", LogicalType.INTEGER, null, null, null, false),
                        col("unit_price", LogicalType.DECIMAL, null, 12, 2, false),
                        col("line_amt", LogicalType.DECIMAL, null, 16, 2, false),
                        col("alloc_pct", LogicalType.DECIMAL, null, 5, 2, false)
                ),
                List.of("line_id"), List.of(),
                List.of(new ForeignKeyDef("fk_line_hdr_" + p, lineId, List.of("org_id", "inv_no"), hdrId, List.of("org_id", "inv_no"), false)),
                List.of(new CheckConstraintDef("ck_price_" + p, "unit_price >= 1.00", "unit_price",
                        List.of(), BigDecimal.ONE, null))
        );

        TableDef settle = new TableDef(
                settleId,
                List.of(
                        col("settle_id", LogicalType.BIGINT, null, null, null, false),
                        col("org_id", LogicalType.BIGINT, null, null, null, false),
                        col("acct_id", LogicalType.BIGINT, null, null, null, false),
                        col("channel_code", LogicalType.STRING, 16, null, null, false),
                        col("status", LogicalType.STRING, 16, null, null, false),
                        col("ach_ref", LogicalType.STRING, 20, null, null, true),
                        col("wire_ref", LogicalType.STRING, 20, null, null, true),
                        col("card_ref", LogicalType.STRING, 20, null, null, true)
                ),
                List.of("settle_id"), List.of(),
                List.of(
                        new ForeignKeyDef("fk_set_org_" + p, settleId, List.of("org_id"), orgId, List.of("org_id"), false),
                        new ForeignKeyDef("fk_set_bank_" + p, settleId, List.of("acct_id"), bankId, List.of("acct_id"), false)
                ),
                List.of()
        );

        TableDef booking = new TableDef(
                bookId,
                List.of(
                        col("booking_id", LogicalType.BIGINT, null, null, null, false),
                        col("org_id", LogicalType.BIGINT, null, null, null, false),
                        col("start_date", LogicalType.DATE, null, null, null, false),
                        col("end_date", LogicalType.DATE, null, null, null, false)
                ),
                List.of("booking_id"), List.of(),
                List.of(new ForeignKeyDef("fk_book_org_" + p, bookId, List.of("org_id"), orgId, List.of("org_id"), false)),
                List.of()
        );

        TableDef lifecycle = new TableDef(
                lifeId,
                List.of(
                        col("evt_id", LogicalType.BIGINT, null, null, null, false),
                        col("org_id", LogicalType.BIGINT, null, null, null, false),
                        col("evt_seq", LogicalType.INTEGER, null, null, null, false),
                        col("evt_type", LogicalType.STRING, 20, null, null, false),
                        col("evt_date", LogicalType.DATE, null, null, null, false)
                ),
                List.of("evt_id"), List.of(),
                List.of(new ForeignKeyDef("fk_life_org_" + p, lifeId, List.of("org_id"), orgId, List.of("org_id"), false)),
                List.of()
        );

        TableDef sm = new TableDef(
                smId,
                List.of(
                        col("sm_id", LogicalType.BIGINT, null, null, null, false),
                        col("org_id", LogicalType.BIGINT, null, null, null, false),
                        col("step_seq", LogicalType.INTEGER, null, null, null, false),
                        col("state", LogicalType.STRING, 20, null, null, false),
                        col("step_date", LogicalType.DATE, null, null, null, false)
                ),
                List.of("sm_id"), List.of(),
                List.of(new ForeignKeyDef("fk_sm_org_" + p, smId, List.of("org_id"), orgId, List.of("org_id"), false)),
                List.of()
        );

        TableDef bal = new TableDef(
                balId,
                List.of(
                        col("snap_id", LogicalType.BIGINT, null, null, null, false),
                        col("org_id", LogicalType.BIGINT, null, null, null, false),
                        col("balance", LogicalType.DECIMAL, null, 14, 2, false)
                ),
                List.of("snap_id"), List.of(),
                List.of(new ForeignKeyDef("fk_bal_org_" + p, balId, List.of("org_id"), orgId, List.of("org_id"), false)),
                List.of()
        );

        TableDef vip = new TableDef(
                vipId,
                List.of(
                        col("vip_order_id", LogicalType.BIGINT, null, null, null, false),
                        col("org_id", LogicalType.BIGINT, null, null, null, false),
                        col("amount", LogicalType.DECIMAL, null, 12, 2, false)
                ),
                List.of("vip_order_id"), List.of(),
                List.of(new ForeignKeyDef("fk_vip_org_" + p, vipId, List.of("org_id"), orgId, List.of("org_id"), false)),
                List.of()
        );

        TableDef poly = new TableDef(
                polyId,
                List.of(
                        col("note_id", LogicalType.BIGINT, null, null, null, false),
                        col("owner_type", LogicalType.STRING, 16, null, null, false),
                        col("owner_id", LogicalType.BIGINT, null, null, null, false),
                        col("body", LogicalType.STRING, 120, null, null, false)
                ),
                List.of("note_id"), List.of(), List.of(), List.of()
        );

        TableDef tCycA = new TableDef(
                cycA,
                List.of(col("id", LogicalType.BIGINT, null, null, null, false),
                        col("ref_c_id", LogicalType.BIGINT, null, null, null, true),
                        col("entity_code", LogicalType.STRING, 24, null, null, false),
                        col("eff_date", LogicalType.DATE, null, null, null, false),
                        col("exp_date", LogicalType.DATE, null, null, null, false),
                        col("is_current", LogicalType.CHAR, 1, null, null, false)),
                List.of("id"), List.of(),
                List.of(new ForeignKeyDef("fk_ca_cc_" + p, cycA, List.of("ref_c_id"), cycC, List.of("id"), false)),
                List.of()
        );
        TableDef tCycB = new TableDef(
                cycB,
                List.of(col("id", LogicalType.BIGINT, null, null, null, false),
                        col("ref_a_id", LogicalType.BIGINT, null, null, null, true)),
                List.of("id"), List.of(),
                List.of(new ForeignKeyDef("fk_cb_ca_" + p, cycB, List.of("ref_a_id"), cycA, List.of("id"), false)),
                List.of()
        );
        TableDef tCycC = new TableDef(
                cycC,
                List.of(col("id", LogicalType.BIGINT, null, null, null, false),
                        col("ref_b_id", LogicalType.BIGINT, null, null, null, true)),
                List.of("id"), List.of(),
                List.of(new ForeignKeyDef("fk_cc_cb_" + p, cycC, List.of("ref_b_id"), cycB, List.of("id"), false)),
                List.of()
        );

        return List.of(org, hier, bank, hdr, line, settle, booking, lifecycle, sm, bal, vip, poly, tCycA, tCycB, tCycC);
    }

    private static ColumnDef col(
            String name, LogicalType type, Integer len, Integer prec, Integer scale, boolean nullable
    ) {
        return ColumnDef.builder(name, type)
                .length(len)
                .precision(prec)
                .scale(scale)
                .nullable(nullable)
                .build();
    }
}
