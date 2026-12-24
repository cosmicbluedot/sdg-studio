package dev.sdg.core.profiler;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import dev.sdg.core.config.*;
import dev.sdg.core.profiler.StatisticalProfile.*;
import dev.sdg.core.schema.*;
import dev.sdg.core.stats.DistributionFitter;
import dev.sdg.core.stats.EmpiricalQuantileDistribution;

import java.math.BigDecimal;
import java.math.RoundingMode;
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

                if (opts.applyCurves() && isNumeric(col.logicalType()) && cp.nonNullCount() > 0 && cp.min() != null && cp.max() != null) {
                    rule = buildNumericRule(col, table, cp);
                    if (rule != null) kind = "curves";
                } else if (opts.applyCategories() && !cp.histogramSuppressed() && !isPii
                        && cp.categoryCounts() != null && !cp.categoryCounts().isEmpty()) {
                    rule = buildCategoryRule(cp);
                    if (rule != null) kind = "categories";
                } else if (opts.applySeasonality() && isTemporal(col.logicalType())
                        && cp.minDate() != null && cp.maxDate() != null
                        && (cp.dayOfWeekWeights() != null || cp.monthOfYearWeights() != null || cp.hourOfDayWeights() != null)) {
                    rule = buildSeasonalRule(cp);
                    kind = "seasonality";
                }

                if (rule != null) {
                    if (opts.applyNullRates() && col.nullable() && cp.nullRate() > 0.005) {
                        rule.setNullRate(Math.round(cp.nullRate() * 1000.0) / 1000.0);
                    }
                    tc.getColumns().put(targetColKey, rule);
                    counts.merge(kind, 1, Integer::sum);
                    summaries.add(tableKey + "." + col.name() + " → " + describeRule(rule));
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
                int added = applyCorrelations(tc, table, tp.correlations(), opts.overwriteExisting());
                if (added > 0) {
                    counts.merge("correlations", added, Integer::sum);
                    summaries.add(tableKey + " → added " + added + " linked-column correlation group(s)");
                }
            }
            if (opts.applyNullGroups() && !tp.nullGroups().isEmpty()) {
                int added = applyNullGroups(tc, table, tp.nullGroups(), opts.overwriteExisting());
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
                int added = applyCategoricalDeps(tc, table, tp.categoricalDeps(), opts.overwriteExisting());
                if (added > 0) {
                    counts.merge("categoricalDeps", added, Integer::sum);
                    summaries.add(tableKey + " → added " + added + " categorical dependency CPT(s)");
                }
            }
            if (opts.applyTimeSeries() && !tp.timeSeries().isEmpty()) {
                int added = applyTimeSeries(tc, table, tp.timeSeries(), opts.overwriteExisting());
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

    private static ColumnRuleConfig buildNumericRule(ColumnDef col, TableDef table, ColumnStatProfile cp) {
        double lo = cp.min();
        double hi = cp.max();
        // Clamp against any single-column numeric CHECK constraints so DP noise stays legal
        for (CheckConstraintDef ck : table.checkConstraintsForColumn(col.name())) {
            if (ck.minValue() != null) lo = Math.max(lo, ck.minValue().doubleValue());
            if (ck.maxValue() != null) hi = Math.min(hi, ck.maxValue().doubleValue());
        }
        if (hi < lo) {
            lo = cp.min();
            hi = Math.max(lo, cp.max());
        }
        boolean isInt = col.logicalType() == LogicalType.INTEGER || col.logicalType() == LogicalType.BIGINT;
        if (isInt) {
            lo = Math.floor(lo);
            hi = Math.ceil(hi);
        }

        String rec = cp.recommendedDistribution();
        ColumnRuleConfig rule;
        if (("POISSON".equals(rec) || "NEGATIVE_BINOMIAL".equals(rec)) && cp.mean() != null && hi > lo) {
            rule = new ColumnRuleConfig();
            rule.setType(GeneratorType.RANGE);
            rule.setDistribution(rec);
            rule.setMin(toBd(lo, isInt));
            rule.setMax(toBd(hi, isInt));
            double mean = Math.max(0.2, cp.mean());
            rule.setMean(toBd(mean, false));
            if ("NEGATIVE_BINOMIAL".equals(rec)) {
                double sd = cp.stdDev() != null ? cp.stdDev() : Math.sqrt(mean * 2.0);
                double var = sd * sd;
                double r = var > mean ? Math.clamp((mean * mean) / (var - mean), 0.1, 200.0) : 10.0;
                rule.setDispersion(Math.round(r * 100.0) / 100.0);
            }
        } else if (cp.quantiles() != null && cp.quantiles().size() >= 2 && hi > lo) {
            double zr = cp.zeroRate() != null && cp.zeroRate() >= 0.15 && cp.zeroRate() < 1.0 ? cp.zeroRate() : 0.0;
            List<EmpiricalQuantileDistribution.Quantile> eqs = new ArrayList<>(cp.quantiles().size());
            double prev = Double.NEGATIVE_INFINITY;
            for (ColumnRuleConfig.QuantilePoint qp : cp.quantiles()) {
                double v = Math.clamp(qp.getValue(), lo, hi);
                if (v < prev) v = prev;
                prev = v;
                eqs.add(new EmpiricalQuantileDistribution.Quantile(qp.getP(), v));
            }
            DistributionFitter.FitResult fit = DistributionFitter.fitFromQuantiles(eqs, zr);
            rule = DistributionFitter.toSuggestedRule(fit);
            rule.setMin(toBd(lo, isInt));
            rule.setMax(toBd(hi, isInt));
            clampStatFields(rule);
        } else {
            rule = new ColumnRuleConfig();
            rule.setType(GeneratorType.RANGE);
            rule.setDistribution("UNIFORM");
            rule.setMin(toBd(lo, isInt));
            rule.setMax(toBd(hi, isInt));
        }
        return rule;
    }

    private static ColumnRuleConfig buildCategoryRule(ColumnStatProfile cp) {
        Map<String, Long> counts = cp.categoryCounts();
        long total = 0L;
        for (Map.Entry<String, Long> e : counts.entrySet()) {
            if (StatisticalProfile.SUPPRESSED_BUCKET.equals(e.getKey()) && counts.size() > 1) continue;
            if (e.getValue() != null && e.getValue() > 0) total += e.getValue();
        }
        if (total <= 0) return null;
        List<ColumnRuleConfig.WeightedValue> wv = new ArrayList<>();
        for (Map.Entry<String, Long> e : counts.entrySet()) {
            if (StatisticalProfile.SUPPRESSED_BUCKET.equals(e.getKey())) continue;
            long c = e.getValue() == null ? 0L : e.getValue();
            if (c <= 0) continue;
            int w = Math.max(1, (int) Math.round((c * 100.0) / total));
            wv.add(new ColumnRuleConfig.WeightedValue(e.getKey(), w));
        }
        if (wv.isEmpty()) return null;
        ColumnRuleConfig rule = new ColumnRuleConfig();
        rule.setType(GeneratorType.CODE_SET);
        rule.setValues(wv);
        return rule;
    }

    private static ColumnRuleConfig buildSeasonalRule(ColumnStatProfile cp) {
        ColumnRuleConfig rule = new ColumnRuleConfig();
        rule.setType(GeneratorType.RANGE);
        rule.setStartDate(cp.minDate());
        rule.setEndDate(cp.maxDate());
        rule.setDistribution("SEASONAL");
        SeasonalPatternConfig sp = new SeasonalPatternConfig();
        sp.setPreset("CUSTOM");
        if (cp.dayOfWeekWeights() != null && cp.dayOfWeekWeights().size() == 7) {
            sp.setDayOfWeekWeights(new ArrayList<>(cp.dayOfWeekWeights()));
        }
        if (cp.monthOfYearWeights() != null && cp.monthOfYearWeights().size() == 12) {
            sp.setMonthOfYearWeights(new ArrayList<>(cp.monthOfYearWeights()));
        }
        if (cp.hourOfDayWeights() != null && cp.hourOfDayWeights().size() == 24) {
            sp.setHourOfDayWeights(new ArrayList<>(cp.hourOfDayWeights()));
        }
        rule.setSeasonalPattern(sp);
        return rule;
    }

    private static int applyCorrelations(
            TableConfig tc, TableDef table, List<CorrelationEstimate> corrs, boolean overwrite
    ) {
        if (overwrite) tc.setLinkedColumns(new ArrayList<>());
        Set<String> alreadyLinked = new HashSet<>();
        for (LinkedColumnsConfig g : tc.getLinkedColumns()) {
            for (String c : g.getColumns()) alreadyLinked.add(c.toUpperCase(Locale.ROOT));
        }

        // Build adjacency over valid unlinked local numeric/temporal columns
        Map<String, List<CorrelationEstimate>> adj = new LinkedHashMap<>();
        List<CorrelationEstimate> valid = new ArrayList<>();
        for (CorrelationEstimate ce : corrs) {
            if (ce.crossTable()) continue;
            Optional<ColumnDef> ca = table.findColumn(ce.columnA());
            Optional<ColumnDef> cb = table.findColumn(ce.columnB());
            if (ca.isEmpty() || cb.isEmpty()) continue;
            String na = ca.get().name();
            String nb = cb.get().name();
            if (alreadyLinked.contains(na.toUpperCase(Locale.ROOT)) || alreadyLinked.contains(nb.toUpperCase(Locale.ROOT))) {
                continue;
            }
            valid.add(new CorrelationEstimate(na, nb, ce.r(), ce.pairCount(), false));
            adj.computeIfAbsent(na, k -> new ArrayList<>()).add(valid.getLast());
            adj.computeIfAbsent(nb, k -> new ArrayList<>()).add(valid.getLast());
        }
        if (valid.isEmpty()) return 0;

        Set<String> visited = new HashSet<>();
        List<LinkedColumnsConfig> next = new ArrayList<>(tc.getLinkedColumns());
        int added = 0;
        for (String start : adj.keySet()) {
            if (!visited.add(start)) continue;
            List<String> component = new ArrayList<>();
            Deque<String> q = new ArrayDeque<>();
            q.add(start);
            while (!q.isEmpty()) {
                String u = q.poll();
                component.add(u);
                for (CorrelationEstimate e : adj.getOrDefault(u, List.of())) {
                    String v = e.columnA().equals(u) ? e.columnB() : e.columnA();
                    if (visited.add(v)) q.add(v);
                }
            }
            if (component.size() < 2) continue;
            Set<String> compSet = new HashSet<>(component);
            List<LinkedColumnsConfig.CorrelationPair> pairs = new ArrayList<>();
            for (CorrelationEstimate e : valid) {
                if (compSet.contains(e.columnA()) && compSet.contains(e.columnB())) {
                    pairs.add(new LinkedColumnsConfig.CorrelationPair(e.columnA(), e.columnB(), e.r()));
                }
            }
            LinkedColumnsConfig cfg = new LinkedColumnsConfig();
            cfg.setName("Profiled: " + String.join(" & ", component.size() <= 3 ? component : component.subList(0, 3))
                    + (component.size() > 3 ? " (+" + (component.size() - 3) + ")" : ""));
            cfg.setColumns(component);
            cfg.setCorrelations(pairs);
            if (component.size() >= 3) cfg.setAutoRepairMatrix(true);
            next.add(cfg);
            added++;
        }
        tc.setLinkedColumns(next);
        return added;
    }

    private static int applyNullGroups(TableConfig tc, TableDef table, List<NullGroupEstimate> groups, boolean overwrite) {
        if (overwrite) tc.setNullGroups(new ArrayList<>());
        Set<String> existing = new HashSet<>();
        for (NullGroupConfig ng : tc.getNullGroups()) {
            for (String c : ng.getColumns()) existing.add(c.toUpperCase(Locale.ROOT));
        }
        List<NullGroupConfig> next = new ArrayList<>(tc.getNullGroups());
        int added = 0;
        for (NullGroupEstimate g : groups) {
            List<String> validCols = new ArrayList<>();
            for (String c : g.columns()) {
                Optional<ColumnDef> cd = table.findColumn(c);
                if (cd.isPresent() && cd.get().nullable() && !existing.contains(cd.get().name().toUpperCase(Locale.ROOT))) {
                    validCols.add(cd.get().name());
                }
            }
            if (validCols.size() < 2) continue;
            NullGroupConfig cfg = new NullGroupConfig();
            cfg.setName("Blank together: " + String.join(", ", validCols));
            cfg.setColumns(validCols);
            cfg.setNullRate(g.coNullRate());
            next.add(cfg);
            for (String c : validCols) existing.add(c.toUpperCase(Locale.ROOT));
            added++;
        }
        tc.setNullGroups(next);
        return added;
    }

    private static int applyCategoricalDeps(
            TableConfig tc, TableDef table, List<CategoricalDepEstimate> deps, boolean overwrite
    ) {
        if (overwrite) tc.setCategoricalDependencies(new ArrayList<>());
        List<CategoricalDependencyConfig> next = new ArrayList<>(tc.getCategoricalDependencies());
        Map<String, Set<String>> edges = new HashMap<>(); // given -> targets
        Set<String> existingTargets = new HashSet<>();
        for (CategoricalDependencyConfig cd : next) {
            if (cd.getTargetColumn() == null) continue;
            String tgt = cd.getTargetColumn().toUpperCase(Locale.ROOT);
            existingTargets.add(tgt);
            for (String g : cd.getGivenColumns()) {
                edges.computeIfAbsent(g.toUpperCase(Locale.ROOT), k -> new HashSet<>()).add(tgt);
            }
        }

        int added = 0;
        for (CategoricalDepEstimate est : deps) {
            if (est.givenColumns().isEmpty() || est.targetColumn() == null || est.conditionalCounts().isEmpty()) continue;
            Optional<ColumnDef> tgtDef = table.findColumn(est.targetColumn());
            if (tgtDef.isEmpty()) continue;
            String tgtName = tgtDef.get().name();
            String tgtUp = tgtName.toUpperCase(Locale.ROOT);
            if (existingTargets.contains(tgtUp)) continue;

            List<String> givenNames = new ArrayList<>();
            boolean allValid = true;
            for (String g : est.givenColumns()) {
                Optional<ColumnDef> gd = table.findColumn(g);
                if (gd.isEmpty() || gd.get().name().equalsIgnoreCase(tgtName)) {
                    allValid = false;
                    break;
                }
                givenNames.add(gd.get().name());
            }
            if (!allValid) continue;

            // Check DAG acyclicity: adding given -> tgt must not create a path tgt ->* given
            boolean createsCycle = false;
            for (String g : givenNames) {
                if (canReach(edges, tgtUp, g.toUpperCase(Locale.ROOT))) {
                    createsCycle = true;
                    break;
                }
            }
            if (createsCycle) continue;

            Map<String, List<ColumnRuleConfig.WeightedValue>> dists = new LinkedHashMap<>();
            for (Map.Entry<String, Map<String, Long>> bucket : est.conditionalCounts().entrySet()) {
                long total = bucket.getValue().entrySet().stream()
                        .filter(e -> !StatisticalProfile.SUPPRESSED_BUCKET.equals(e.getKey()))
                        .mapToLong(e -> e.getValue() == null ? 0L : e.getValue())
                        .sum();
                if (total <= 0) continue;
                List<ColumnRuleConfig.WeightedValue> wv = new ArrayList<>();
                for (Map.Entry<String, Long> e : bucket.getValue().entrySet()) {
                    if (StatisticalProfile.SUPPRESSED_BUCKET.equals(e.getKey())) continue;
                    long c = e.getValue() == null ? 0L : e.getValue();
                    if (c <= 0) continue;
                    wv.add(new ColumnRuleConfig.WeightedValue(e.getKey(), Math.max(1, (int) Math.round((c * 100.0) / total))));
                }
                if (!wv.isEmpty()) dists.put(bucket.getKey(), wv);
            }
            if (dists.size() < 2) continue;

            CategoricalDependencyConfig cfg = new CategoricalDependencyConfig();
            cfg.setName(String.join("+", givenNames) + " → " + tgtName);
            cfg.setGivenColumns(givenNames);
            cfg.setTargetColumn(tgtName);
            cfg.setDistributions(dists);
            next.add(cfg);
            existingTargets.add(tgtUp);
            for (String g : givenNames) {
                edges.computeIfAbsent(g.toUpperCase(Locale.ROOT), k -> new HashSet<>()).add(tgtUp);
            }
            added++;
        }
        tc.setCategoricalDependencies(next);
        return added;
    }

    private static int applyTimeSeries(TableConfig tc, TableDef table, List<TimeSeriesEstimate> series, boolean overwrite) {
        if (overwrite) tc.setTimeSeriesDrifts(new ArrayList<>());
        Set<String> existingCols = new HashSet<>();
        for (TimeSeriesDriftConfig ts : tc.getTimeSeriesDrifts()) {
            if (ts.getColumn() != null) existingCols.add(ts.getColumn().toUpperCase(Locale.ROOT));
        }
        List<TimeSeriesDriftConfig> next = new ArrayList<>(tc.getTimeSeriesDrifts());
        int added = 0;
        for (TimeSeriesEstimate est : series) {
            Optional<ColumnDef> cd = table.findColumn(est.column());
            if (cd.isEmpty() || !isNumeric(cd.get().logicalType())) continue;
            String colName = cd.get().name();
            if (existingCols.contains(colName.toUpperCase(Locale.ROOT))) continue;
            TimeSeriesDriftConfig cfg = new TimeSeriesDriftConfig();
            cfg.setName("Profiled drift: " + colName);
            cfg.setColumn(colName);
            if (est.partitionBy() != null && table.findColumn(est.partitionBy()).isPresent()) {
                cfg.setPartitionBy(table.findColumn(est.partitionBy()).get().name());
            }
            cfg.setAutocorrelation(est.lag1Autocorrelation());
            cfg.setDriftPerStep(est.meanDelta());
            if (est.shockStdDev() > 0.0) cfg.setShockStdDev(est.shockStdDev());
            next.add(cfg);
            existingCols.add(colName.toUpperCase(Locale.ROOT));
            added++;
        }
        tc.setTimeSeriesDrifts(next);
        return added;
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

    private static boolean canReach(Map<String, Set<String>> edges, String start, String target) {
        if (start.equals(target)) return true;
        Set<String> seen = new HashSet<>();
        Deque<String> stack = new ArrayDeque<>();
        stack.push(start);
        while (!stack.isEmpty()) {
            String u = stack.pop();
            for (String v : edges.getOrDefault(u, Set.of())) {
                if (v.equals(target)) return true;
                if (seen.add(v)) stack.push(v);
            }
        }
        return false;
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

    private static boolean isNumeric(LogicalType lt) {
        return lt == LogicalType.INTEGER || lt == LogicalType.BIGINT || lt == LogicalType.DECIMAL || lt == LogicalType.DOUBLE;
    }

    private static boolean isTemporal(LogicalType lt) {
        return lt == LogicalType.DATE || lt == LogicalType.TIMESTAMP;
    }

    private static void clampStatFields(ColumnRuleConfig rule) {
        BigDecimal min = rule.getMin(), max = rule.getMax();
        if (min == null || max == null) return;
        if (rule.getMedian() != null) rule.setMedian(clampBd(rule.getMedian(), min, max));
        if (rule.getMean() != null) rule.setMean(clampBd(rule.getMean(), min, max));
        if (rule.getP10() != null) rule.setP10(clampBd(rule.getP10(), min, max));
        if (rule.getP90() != null) rule.setP90(clampBd(rule.getP90(), min, max));
        if (rule.getP10() != null && rule.getP90() != null && rule.getP10().compareTo(rule.getP90()) > 0) {
            rule.setP10(min);
            rule.setP90(max);
        }
    }

    private static BigDecimal clampBd(BigDecimal v, BigDecimal lo, BigDecimal hi) {
        return v.compareTo(lo) < 0 ? lo : (v.compareTo(hi) > 0 ? hi : v);
    }

    private static BigDecimal toBd(double v, boolean integer) {
        return integer
                ? BigDecimal.valueOf(Math.round(v))
                : BigDecimal.valueOf(Math.round(v * 100.0) / 100.0).setScale(2, RoundingMode.HALF_UP).stripTrailingZeros();
    }

    private static String normKey(String table, String col) {
        return (table == null ? "" : table.trim().toUpperCase(Locale.ROOT)) + "::" + (col == null ? "" : col.trim().toUpperCase(Locale.ROOT));
    }

    private static String describeRule(ColumnRuleConfig r) {
        if (r.getType() == GeneratorType.CODE_SET) return "CODE_SET (" + (r.getValues() != null ? r.getValues().size() : 0) + " values)";
        if (r.getType() == GeneratorType.RANGE) {
            if ("SEASONAL".equals(r.getDistribution())) return "SEASONAL (" + r.getStartDate() + " .. " + r.getEndDate() + ")";
            return (r.getDistribution() != null ? r.getDistribution() : "RANGE") + " [" + r.getMin() + ", " + r.getMax() + "]";
        }
        return r.getType() != null ? r.getType().name() : "AUTO";
    }
}
