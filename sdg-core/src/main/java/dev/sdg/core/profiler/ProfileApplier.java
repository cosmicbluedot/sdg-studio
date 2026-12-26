package dev.sdg.core.profiler;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import dev.sdg.core.config.*;
import dev.sdg.core.profiler.StatisticalProfile.*;
import dev.sdg.core.schema.*;

import java.util.*;

/**
 * Applies a portable {@link StatisticalProfile} onto a deep-copied {@link ProjectConfig} without
 * mutating the caller's instance. Preserves existing user-customized rules unless
 * {@link ApplyOptions#overwriteExisting()} is {@code true}, skips CPT edges that would introduce
 * cycles, respects detected PII suppression (never writing raw {@code CODE_SET} values onto PII
 * columns), and runs full {@link ProjectConfigLoader#validateDetailed(SchemaModel, ProjectConfig)}.
 */
public final class ProfileApplier {

    private static final ProjectConfigLoader CONFIG_LOADER = new ProjectConfigLoader();

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ApplyOptions(
            boolean applyCurves,
            boolean applyCategories,
            boolean applyNullRates,
            boolean applySeasonality,
            boolean applyCorrelations,
            boolean applyNullGroups,
            boolean applyCardinalities,
            boolean applyCategoricalDeps,
            boolean applyTimeSeries,
            boolean applyAutoPii,
            boolean applyMaskingPolicy,
            boolean overwriteExisting
    ) {
        @JsonCreator
        public static ApplyOptions fromJson(
                @JsonProperty("applyCurves") Boolean applyCurves, @JsonProperty("applyCategories") Boolean applyCategories,
                @JsonProperty("applyNullRates") Boolean applyNullRates, @JsonProperty("applySeasonality") Boolean applySeasonality,
                @JsonProperty("applyCorrelations") Boolean applyCorrelations, @JsonProperty("applyNullGroups") Boolean applyNullGroups,
                @JsonProperty("applyCardinalities") Boolean applyCardinalities, @JsonProperty("applyCategoricalDeps") Boolean applyCategoricalDeps,
                @JsonProperty("applyTimeSeries") Boolean applyTimeSeries, @JsonProperty("applyAutoPii") Boolean applyAutoPii,
                @JsonProperty("applyMaskingPolicy") Boolean applyMaskingPolicy, @JsonProperty("overwriteExisting") Boolean overwriteExisting
        ) {
            return new ApplyOptions(
                    applyCurves == null || applyCurves, applyCategories == null || applyCategories,
                    applyNullRates == null || applyNullRates, applySeasonality == null || applySeasonality,
                    applyCorrelations == null || applyCorrelations, applyNullGroups == null || applyNullGroups,
                    applyCardinalities == null || applyCardinalities, applyCategoricalDeps == null || applyCategoricalDeps,
                    applyTimeSeries == null || applyTimeSeries, applyAutoPii == null || applyAutoPii,
                    Boolean.TRUE.equals(applyMaskingPolicy), Boolean.TRUE.equals(overwriteExisting));
        }

        public static ApplyOptions defaults() {
            return new ApplyOptions(true, true, true, true, true, true, true, true, true, true, false, false);
        }
    }

    public record ApplyProfileResult(
            ProjectConfig updatedConfig,
            Map<String, Integer> countsByKind,
            List<String> appliedSummaries,
            List<ValidationIssue> remainingIssues
    ) {}

    private ProfileApplier() {}

    public static ApplyProfileResult apply(
            ProjectConfig source,
            SchemaModel schema,
            StatisticalProfile profile,
            ApplyOptions options
    ) {
        Objects.requireNonNull(source, "source config must not be null");
        Objects.requireNonNull(profile, "profile must not be null");
        ApplyOptions opts = options == null ? ApplyOptions.defaults() : options;

        ProjectConfig copy = CONFIG_LOADER.parseYaml(CONFIG_LOADER.toYaml(source));
        Map<String, Integer> counts = new LinkedHashMap<>();
        List<String> summaries = new ArrayList<>();

        // Index PII columns so we never accidentally write CODE_SET on them
        Set<String> piiKeys = new HashSet<>();
        for (PiiFinding f : profile.piiFindings()) {
            piiKeys.add(normKey(f.table(), f.column()));
        }

        for (TableStatProfile tp : profile.tables()) {
            TableDef table = resolveTable(schema, tp.table());
            if (table == null) continue;
            String tableKey = findExistingTableKey(copy, table.id()).orElse(table.id().qualifiedName());
            TableConfig tc = copy.getTables().computeIfAbsent(tableKey, k -> new TableConfig());

            Set<String> fkCols = new HashSet<>();
            for (ForeignKeyDef fk : table.foreignKeys()) {
                for (String sc : fk.sourceColumns()) fkCols.add(sc.toUpperCase(Locale.ROOT));
            }

            // 1. Per-column rules (curves, categories, seasonality, null rates)
            for (ColumnStatProfile cp : tp.columns()) {
                ColumnDef col = table.findColumn(cp.column()).orElse(null);
                if (col == null || col.isAutoGenerated() || table.isPrimaryKeyColumn(col.name())) continue;
                if (fkCols.contains(col.name().toUpperCase(Locale.ROOT))) continue;

                boolean isPii = cp.detectedPiiStrategy() != null
                        || piiKeys.contains(normKey(tp.table(), cp.column()))
                        || piiKeys.contains(normKey(table.id().qualifiedName(), col.name()));
            if (isPii && (col.logicalType() == LogicalType.STRING
                        || col.logicalType() == LogicalType.CHAR
                        || col.logicalType() == LogicalType.CLOB)) {
                    // Handled by applyAutoPii below
                    continue;
                }

                String existingColKey = findColKey(tc.getColumns(), col.name());
                if (existingColKey != null && !opts.overwriteExisting()) continue;
                String targetColKey = existingColKey != null ? existingColKey : col.name();

                ColumnRuleConfig rule = null;
                String kind = null;

                if (opts.applyCurves() && ProfileMultivariateApplier.isNumeric(col.logicalType())
                        && cp.nonNullCount() > 0 && cp.min() != null && cp.max() != null) {
                    rule = ProfileRuleBuilder.buildNumericRule(col, table, cp);
                    if (rule != null) kind = "curves";
                } else if (opts.applyCategories() && !cp.histogramSuppressed() && !isPii
                        && cp.categoryCounts() != null && !cp.categoryCounts().isEmpty()) {
                    rule = ProfileRuleBuilder.buildCategoryRule(cp);
                    if (rule != null) kind = "categories";
                } else if (opts.applySeasonality() && isTemporal(col.logicalType())
                        && cp.minDate() != null && cp.maxDate() != null
                        && (cp.dayOfWeekWeights() != null || cp.monthOfYearWeights() != null || cp.hourOfDayWeights() != null)) {
                    rule = ProfileRuleBuilder.buildSeasonalRule(cp);
                    kind = "seasonality";
                }

                if (rule != null) {
                    if (opts.applyNullRates() && col.nullable() && cp.nullRate() > 0.005) {
                        rule.setNullRate(Math.round(cp.nullRate() * 1000.0) / 1000.0);
                    }
                    tc.getColumns().put(targetColKey, rule);
                    counts.merge(kind, 1, Integer::sum);
                    summaries.add(tableKey + "." + col.name() + " → " + ProfileRuleBuilder.describeRule(rule));
                } else if (opts.applyNullRates() && col.nullable() && cp.nullRate() > 0.005) {
                    ColumnRuleConfig nr = new ColumnRuleConfig();
                    nr.setType(GeneratorType.AUTO);
                    nr.setNullRate(Math.round(cp.nullRate() * 1000.0) / 1000.0);
                    tc.getColumns().put(targetColKey, nr);
                    counts.merge("nullRates", 1, Integer::sum);
                }
            }

            // 2. Correlations, 3. Correlated nullability groups
            if (opts.applyCorrelations() && !tp.correlations().isEmpty()) {
                int added = ProfileMultivariateApplier.applyCorrelations(tc, table, tp.correlations(), opts.overwriteExisting());
                if (added > 0) {
                    counts.merge("correlations", added, Integer::sum);
                    summaries.add(tableKey + " → added " + added + " linked-column correlation group(s)");
                }
            }
            if (opts.applyNullGroups() && !tp.nullGroups().isEmpty()) {
                int added = ProfileMultivariateApplier.applyNullGroups(tc, table, tp.nullGroups(), opts.overwriteExisting());
                if (added > 0) {
                    counts.merge("nullGroups", added, Integer::sum);
                    summaries.add(tableKey + " → added " + added + " blank-together null group(s)");
                }
            }

            // 4. Parent-child cardinality (first non-self-ref FK when unset)
            if (opts.applyCardinalities() && !tp.cardinalities().isEmpty()
                    && tc.getLifecycleChain() == null && tc.getStateMachine() == null
                    && (opts.overwriteExisting() || (tc.getCardinalityDistribution() == null && tc.getMinPerParent() == null))) {
                CardinalityEstimate ce = selectPrimaryCardinality(tc, table, tp.cardinalities());
                if (ce != null && ce.max() > 0) {
                    if (tc.getParentTable() == null || tc.getParentTable().isBlank()) {
                        TableDef parentDef = resolveTable(schema, ce.parentTable());
                        tc.setParentTable(parentDef != null ? parentDef.id().qualifiedName() : ce.parentTable());
                    }
                    tc.setMinPerParent(ce.min());
                    tc.setMaxPerParent(ce.max());
                    tc.setCardinalityDistribution(ce.recommendedDistribution());
                    if ("POISSON".equals(ce.recommendedDistribution()) || "NEGATIVE_BINOMIAL".equals(ce.recommendedDistribution())) {
                        tc.setCardinalityMean(Math.max(0.2, ce.mean()));
                    }
                    if ("NEGATIVE_BINOMIAL".equals(ce.recommendedDistribution()) && ce.dispersion() != null) {
                        tc.setCardinalityDispersion(ce.dispersion());
                    }
                    counts.merge("cardinalities", 1, Integer::sum);
                    summaries.add(tableKey + " → cardinality " + ce.recommendedDistribution()
                            + " (" + ce.min() + "–" + ce.max() + " / parent, mean " + ce.mean() + ")");
                }
            }

            // 5. Conditional categorical dependencies, 6. Time-series AR(1) lag-1 drift
            if (opts.applyCategoricalDeps() && !tp.categoricalDeps().isEmpty()) {
                int added = ProfileMultivariateApplier.applyCategoricalDeps(tc, table, tp.categoricalDeps(), opts.overwriteExisting());
                if (added > 0) {
                    counts.merge("categoricalDeps", added, Integer::sum);
                    summaries.add(tableKey + " → added " + added + " categorical dependency CPT(s)");
                }
            }
            if (opts.applyTimeSeries() && !tp.timeSeries().isEmpty()) {
                int added = ProfileMultivariateApplier.applyTimeSeries(tc, table, tp.timeSeries(), opts.overwriteExisting());
                if (added > 0) {
                    counts.merge("timeSeries", added, Integer::sum);
                    summaries.add(tableKey + " → added " + added + " time-series drift rule(s)");
                }
            }
        }

        // 7. Auto-PII synthetic rules & optional masking policy
        if ((opts.applyAutoPii() || opts.applyMaskingPolicy()) && !profile.piiFindings().isEmpty()) {
            PiiClassifier.AutoPiiResult piiRes = PiiClassifier.applyAutoPiiRules(
                    copy, schema, profile.piiFindings(),
                    opts.applyAutoPii(), opts.applyMaskingPolicy(), opts.overwriteExisting()
            );
            copy = piiRes.config();
            if (piiRes.generationRulesAdded() > 0) {
                counts.put("piiRules", piiRes.generationRulesAdded());
                summaries.addAll(piiRes.details());
            }
            if (piiRes.maskingRulesAdded() > 0) {
                counts.put("maskingRules", piiRes.maskingRulesAdded());
            }
        }

        List<ValidationIssue> issues = schema != null
                ? CONFIG_LOADER.validateDetailed(schema, copy)
                : List.of();
        return new ApplyProfileResult(copy, counts, summaries, issues);
    }

    private static CardinalityEstimate selectPrimaryCardinality(
            TableConfig tc, TableDef table, List<CardinalityEstimate> list
    ) {
        if (tc.getParentTable() != null && !tc.getParentTable().isBlank()) {
            for (CardinalityEstimate ce : list) {
                if (ce.parentTable().equalsIgnoreCase(tc.getParentTable())) return ce;
            }
        }
        return list.stream()
                .max(Comparator.comparingLong(CardinalityEstimate::parentCount))
                .orElse(null);
    }

    private static TableDef resolveTable(SchemaModel schema, String name) {
        if (schema == null || name == null) return null;
        return schema.findTable(name).orElseGet(() -> schema.allTables().stream()
                .filter(t -> t.id().qualifiedName().equalsIgnoreCase(name)
                        || t.id().sqlName().equalsIgnoreCase(name)
                        || t.id().name().equalsIgnoreCase(name))
                .findFirst().orElse(null));
    }

    private static Optional<String> findExistingTableKey(ProjectConfig cfg, TableId id) {
        for (String key : cfg.getTables().keySet()) {
            if (key.equalsIgnoreCase(id.qualifiedName()) || key.equalsIgnoreCase(id.sqlName()) || key.equalsIgnoreCase(id.name())) {
                return Optional.of(key);
            }
        }
        return Optional.empty();
    }

    private static String findColKey(Map<String, ColumnRuleConfig> cols, String name) {
        for (String k : cols.keySet()) {
            if (k.equalsIgnoreCase(name)) return k;
        }
        return null;
    }

    private static boolean isTemporal(LogicalType lt) {
        return lt == LogicalType.DATE || lt == LogicalType.TIMESTAMP;
    }

    private static String normKey(String table, String col) {
        return (table == null ? "" : table.trim().toUpperCase(Locale.ROOT)) + "::" + (col == null ? "" : col.trim().toUpperCase(Locale.ROOT));
    }
}
