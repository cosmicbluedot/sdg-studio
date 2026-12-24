package dev.sdg.core.benchmark;

import dev.sdg.core.config.BusinessInvariantConfig;
import dev.sdg.core.config.ColumnRuleConfig;
import dev.sdg.core.config.FpeColumnConfig;
import dev.sdg.core.config.GeneratorType;
import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.StateMachineConfig;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.schema.SchemaModel;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Parameters and built artifact for the reproducible Enterprise Chaos Benchmark workload
 * (up to thousands of tables across 12 schemas, 100+ instances of every business rule family,
 * weird relational topologies, and multi-million-row streaming targets).
 */
public final class EnterpriseChaosSpec {

    public static final int TABLES_PER_POD = 15;

    public static final List<String> ENTERPRISE_SCHEMAS = List.of(
            "erp_core", "erp_finance", "erp_billing", "erp_hr",
            "erp_supply", "erp_risk", "erp_crm", "erp_ledger",
            "erp_claims", "erp_ops", "erp_audit", "erp_analytics"
    );

    private EnterpriseChaosSpec() {}

    /** Configuration knobs for {@link EnterpriseChaosWorkloadBuilder}. */
    public record Options(
            int tableCount,
            int rulesPerType,
            long targetRows,
            DialectType dialect,
            long seed,
            boolean includeStreamingInvariants
    ) {
        public Options {
            if (tableCount < TABLES_PER_POD) {
                throw new IllegalArgumentException("tableCount must be >= " + TABLES_PER_POD + " (got " + tableCount + ")");
            }
            if (rulesPerType < 0) {
                throw new IllegalArgumentException("rulesPerType must be >= 0");
            }
            if (targetRows < tableCount) {
                throw new IllegalArgumentException("targetRows must be >= tableCount");
            }
            dialect = dialect == null ? DialectType.POSTGRESQL : dialect;
        }

        public static Options enterpriseDefault() {
            return new Options(3_000, 100, 5_000_000L, DialectType.POSTGRESQL, 20260401L, true);
        }
    }

    /** Immutable generated benchmark estate ready for validation, planning, generation, and DB ingestion. */
    public record Workload(
            Options options,
            SchemaModel schema,
            ProjectConfig config,
            int podCount,
            int ruledPodCount,
            Map<String, Integer> ruleCountsByType,
            int totalRuleCount,
            int invariantCount
    ) {
        public Workload {
            Objects.requireNonNull(options, "options must not be null");
            Objects.requireNonNull(schema, "schema must not be null");
            Objects.requireNonNull(config, "config must not be null");
            ruleCountsByType = ruleCountsByType == null ? Map.of() : Map.copyOf(ruleCountsByType);
        }
    }

    static StateMachineConfig.StateConfig stateNode(
            String name, boolean terminal, int minGap, int maxGap, List<StateMachineConfig.TransitionConfig> tx
    ) {
        return StateMachineConfig.StateConfig.of(name, terminal, minGap, maxGap, tx);
    }

    static StateMachineConfig.TransitionConfig transition(String to, int weight) {
        StateMachineConfig.TransitionConfig t = new StateMachineConfig.TransitionConfig();
        t.setTo(to); t.setWeight(weight);
        return t;
    }

    static BusinessInvariantConfig rowInv(String name, String tbl, String expr) {
        BusinessInvariantConfig c = new BusinessInvariantConfig();
        c.setName(name); c.setType(BusinessInvariantConfig.InvariantType.ROW_PREDICATE); c.setTable(tbl); c.setExpression(expr);
        return c;
    }

    static BusinessInvariantConfig cardInv(String name, String tbl, String child, String when, int min, int max) {
        BusinessInvariantConfig c = new BusinessInvariantConfig();
        c.setName(name); c.setType(BusinessInvariantConfig.InvariantType.PARENT_CHILD_CARDINALITY);
        c.setTable(tbl); c.setChildTable(child); c.setWhen(when); c.setMinCount(min); c.setMaxCount(max);
        return c;
    }

    static BusinessInvariantConfig splitInv(String name, String tbl, String col, String tot, String tol) {
        BusinessInvariantConfig c = new BusinessInvariantConfig();
        c.setName(name); c.setType(BusinessInvariantConfig.InvariantType.SIBLING_SUM);
        c.setTable(tbl); c.setSumColumn(col); c.setExpectedTotal(new BigDecimal(tot)); c.setTolerance(new BigDecimal(tol));
        return c;
    }

    static BusinessInvariantConfig sfkInv(String name, String tbl, String fkCol, String match) {
        BusinessInvariantConfig c = new BusinessInvariantConfig();
        c.setName(name); c.setType(BusinessInvariantConfig.InvariantType.SCOPED_FK);
        c.setTable(tbl); c.setFkColumns(List.of(fkCol)); c.setMatchColumn(match); c.setLocalColumn(match);
        return c;
    }

    static BusinessInvariantConfig xorInv(String name, String tbl, List<String> cols) {
        BusinessInvariantConfig c = new BusinessInvariantConfig();
        c.setName(name); c.setType(BusinessInvariantConfig.InvariantType.EXCLUSIVE_GROUP);
        c.setTable(tbl); c.setColumns(cols); c.setRequired(true);
        return c;
    }

    static BusinessInvariantConfig norInv(String name, String tbl, String sCol, String eCol, int maxConc) {
        BusinessInvariantConfig c = new BusinessInvariantConfig();
        c.setName(name); c.setType(BusinessInvariantConfig.InvariantType.NON_OVERLAPPING_RANGE);
        c.setTable(tbl); c.setStartColumn(sCol); c.setEndColumn(eCol); c.setMaxConcurrent(maxConc);
        return c;
    }

    static BusinessInvariantConfig lifecycleInv(String name, String tbl, String seq, String first, String dateCol) {
        BusinessInvariantConfig c = new BusinessInvariantConfig();
        c.setName(name); c.setType(BusinessInvariantConfig.InvariantType.LIFECYCLE_ORDER);
        c.setTable(tbl); c.setOrderByColumn(seq); c.setFirstMatchExpression(first); c.setMonotonicDateColumn(dateCol);
        return c;
    }

    static ColumnRuleConfig seqRule(long start) {
        ColumnRuleConfig r = new ColumnRuleConfig();
        r.setType(GeneratorType.SEQUENCE); r.setStart(start);
        return r;
    }

    static ColumnRuleConfig constantRule(Object val) {
        ColumnRuleConfig r = new ColumnRuleConfig();
        r.setType(GeneratorType.CONSTANT); r.setConstantValue(val);
        return r;
    }

    static ColumnRuleConfig patternRule(String mask) {
        ColumnRuleConfig r = new ColumnRuleConfig();
        r.setType(GeneratorType.PATTERN); r.setMask(mask);
        return r;
    }

    static ColumnRuleConfig computedRule(String expr) {
        ColumnRuleConfig r = new ColumnRuleConfig();
        r.setType(GeneratorType.COMPUTED); r.setExpression(expr);
        return r;
    }

    static ColumnRuleConfig dateRange(String start, String end) {
        ColumnRuleConfig r = new ColumnRuleConfig();
        r.setType(GeneratorType.RANGE); r.setStartDate(start); r.setEndDate(end);
        return r;
    }

    static ColumnRuleConfig numRange(double min, double max, String dist) {
        ColumnRuleConfig r = new ColumnRuleConfig();
        r.setType(GeneratorType.RANGE); r.setMin(BigDecimal.valueOf(min)); r.setMax(BigDecimal.valueOf(max)); r.setDistribution(dist);
        return r;
    }

    static ColumnRuleConfig weightedCodeSet(List<String> values, List<Integer> weights) {
        ColumnRuleConfig r = new ColumnRuleConfig();
        r.setType(GeneratorType.CODE_SET);
        List<ColumnRuleConfig.WeightedValue> wv = new ArrayList<>(values.size());
        for (int i = 0; i < values.size(); i++) {
            wv.add(new ColumnRuleConfig.WeightedValue(values.get(i), weights.get(i)));
        }
        r.setValues(wv);
        return r;
    }

    static ColumnRuleConfig fpeSsnRule() {
        ColumnRuleConfig r = new ColumnRuleConfig();
        r.setType(GeneratorType.PATTERN); r.setMask("###-##-####");
        return r;
    }

    static ColumnRuleConfig fpeCreditCardRule() {
        ColumnRuleConfig r = new ColumnRuleConfig();
        r.setType(GeneratorType.PATTERN); r.setMask("4532-####-####-####");
        return r;
    }
}
