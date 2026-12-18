package dev.sdg.core.config;

import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.stats.ConditionalGaussianCopula;
import dev.sdg.core.stats.MatrixMath;

import java.math.BigDecimal;
import java.util.*;

/**
 * Applies explicit, user-approved {@link ValidationIssue.QuickFix} remediations onto a
 * deep-copied {@link ProjectConfig} without mutating the caller's instance.
 */
public final class RuleConflictFixer {

    private static final ProjectConfigLoader LOADER = new ProjectConfigLoader();

    private RuleConflictFixer() {}

    public static ProjectConfig applyFix(SchemaModel schema, ProjectConfig source, ValidationIssue.QuickFix fix) {
        Objects.requireNonNull(source, "source config must not be null");
        Objects.requireNonNull(fix, "quickFix must not be null");
        ProjectConfig copy = LOADER.parseYaml(LOADER.toYaml(source));
        Map<String, Object> p = fix.params();

        switch (fix.action()) {
            case "RESET_NULL_RATE" -> findColumnRule(copy, str(p, "tableKey"), str(p, "columnKey"))
                    .ifPresent(r -> r.setNullRate(0.0));
            case "RESET_ZERO_RATE" -> findColumnRule(copy, str(p, "tableKey"), str(p, "columnKey"))
                    .ifPresent(r -> r.setZeroRate(0.0));
            case "CLAMP_RANGE_TO_CHECK" -> findColumnRule(copy, str(p, "tableKey"), str(p, "columnKey"))
                    .ifPresent(r -> {
                        Double ckMin = dbl(p, "min");
                        Double ckMax = dbl(p, "max");
                        if (ckMin != null && (r.getMin() == null || r.getMin().doubleValue() < ckMin)) {
                            r.setMin(BigDecimal.valueOf(ckMin));
                        }
                        if (ckMax != null && (r.getMax() == null || r.getMax().doubleValue() > ckMax)) {
                            r.setMax(BigDecimal.valueOf(ckMax));
                        }
                        if (r.getMin() != null && r.getMax() != null && r.getMin().compareTo(r.getMax()) > 0) {
                            if (ckMin != null) r.setMin(BigDecimal.valueOf(ckMin));
                            if (ckMax != null) r.setMax(BigDecimal.valueOf(ckMax));
                        }
                        if (r.getMedian() != null) {
                            if (r.getMin() != null && r.getMedian().compareTo(r.getMin()) < 0) r.setMedian(r.getMin());
                            if (r.getMax() != null && r.getMedian().compareTo(r.getMax()) > 0) r.setMedian(r.getMax());
                        }
                    });
            case "SORT_QUANTILES" -> findColumnRule(copy, str(p, "tableKey"), str(p, "columnKey"))
                    .ifPresent(r -> {
                        if (r.getQuantiles() == null) return;
                        List<ColumnRuleConfig.QuantilePoint> qs = new ArrayList<>(r.getQuantiles());
                        qs.sort(Comparator.comparingDouble(ColumnRuleConfig.QuantilePoint::getP)
                                .thenComparingDouble(ColumnRuleConfig.QuantilePoint::getValue));
                        double prevVal = Double.NEGATIVE_INFINITY;
                        for (ColumnRuleConfig.QuantilePoint q : qs) {
                            q.setP(Math.clamp(q.getP(), 0.0, 1.0));
                            if (q.getValue() < prevVal) q.setValue(prevVal);
                            prevVal = q.getValue();
                        }
                        r.setQuantiles(qs);
                    });
            case "REMOVE_OVERRIDDEN_CURVE" -> findColumnRule(copy, str(p, "tableKey"), str(p, "columnKey"))
                    .ifPresent(r -> {
                        r.setDistribution(null);
                        r.setMean(null);
                        r.setStdDev(null);
                        r.setMedian(null);
                        r.setP10(null);
                        r.setP90(null);
                        r.setZeroRate(null);
                        r.setQuantiles(null);
                        r.setSeasonalPattern(null);
                    });
            case "REMOVE_DUPLICATE_BRANCH" -> findColumnRule(copy, str(p, "tableKey"), str(p, "columnKey"))
                    .ifPresent(r -> {
                        int idx = integer(p, "index", -1);
                        if (r.getCases() != null && idx >= 0 && idx < r.getCases().size()) {
                            List<ColumnRuleConfig.ConditionalBranch> next = new ArrayList<>(r.getCases());
                            next.remove(idx);
                            r.setCases(next);
                        }
                    });
            case "REMOVE_DUPLICATE_CARDINALITY_RULE" -> {
                TableConfig tc = copy.getTables().get(str(p, "tableKey"));
                int idx = integer(p, "index", -1);
                if (tc != null && idx >= 0 && idx < tc.getParentCardinalityRules().size()) {
                    List<ParentCardinalityRuleConfig> next = new ArrayList<>(tc.getParentCardinalityRules());
                    next.remove(idx);
                    tc.setParentCardinalityRules(next);
                }
            }
            case "REPAIR_CORRELATION_MATRIX" -> {
                TableConfig tc = copy.getTables().get(str(p, "tableKey"));
                int gi = integer(p, "groupIndex", -1);
                if (tc != null && gi >= 0 && gi < tc.getLinkedColumns().size()) {
                    LinkedColumnsConfig g = tc.getLinkedColumns().get(gi);
                    List<String> vars = new ArrayList<>(g.getColumns());
                    vars.addAll(g.effectiveParentColumns());
                    double[][] raw = ConditionalGaussianCopula.buildRawMatrix(vars, g.getCorrelations());
                    MatrixMath.RepairResult repair = MatrixMath.nearestCorrelationMatrix(raw);
                    if (repair.wasModified()) {
                        Set<String> originalKeys = new HashSet<>();
                        for (LinkedColumnsConfig.CorrelationPair pair : g.getCorrelations()) {
                            originalKeys.add(pairKey(pair));
                        }
                        List<LinkedColumnsConfig.CorrelationPair> updated = new ArrayList<>();
                        for (int i = 0; i < vars.size(); i++) {
                            for (int j = i + 1; j < vars.size(); j++) {
                                double r = Math.round(repair.repaired()[i][j] * 10000.0) / 10000.0;
                                LinkedColumnsConfig.CorrelationPair candidate =
                                        new LinkedColumnsConfig.CorrelationPair(vars.get(i), vars.get(j), r);
                                if (originalKeys.contains(pairKey(candidate)) || Math.abs(r) >= 0.005) {
                                    updated.add(candidate);
                                }
                            }
                        }
                        g.setCorrelations(updated);
                    }
                }
            }
            case "MERGE_LINKED_COLUMNS" -> {
                TableConfig tc = copy.getTables().get(str(p, "tableKey"));
                int primary = integer(p, "primaryIndex", -1);
                int secondary = integer(p, "secondaryIndex", -1);
                if (tc != null && primary >= 0 && secondary >= 0 && primary != secondary
                        && primary < tc.getLinkedColumns().size() && secondary < tc.getLinkedColumns().size()) {
                    int keepIdx = Math.min(primary, secondary);
                    int dropIdx = Math.max(primary, secondary);
                    List<LinkedColumnsConfig> groups = new ArrayList<>(tc.getLinkedColumns());
                    LinkedColumnsConfig keep = groups.get(keepIdx);
                    LinkedColumnsConfig drop = groups.remove(dropIdx);

                    keep.setColumns(mergeCaseInsensitive(keep.getColumns(), drop.getColumns()));
                    keep.setParentColumns(mergeCaseInsensitive(keep.effectiveParentColumns(), drop.effectiveParentColumns()));
                    List<LinkedColumnsConfig.CorrelationPair> mergedPairs = new ArrayList<>(keep.getCorrelations());
                    Set<String> seen = new HashSet<>();
                    for (LinkedColumnsConfig.CorrelationPair cp : mergedPairs) seen.add(pairKey(cp));
                    for (LinkedColumnsConfig.CorrelationPair cp : drop.getCorrelations()) {
                        if (seen.add(pairKey(cp))) mergedPairs.add(cp);
                    }
                    keep.setCorrelations(mergedPairs);
                    if (keep.getWithinParentConsistency() == null && drop.getWithinParentConsistency() != null) {
                        keep.setWithinParentConsistency(drop.getWithinParentConsistency());
                    }
                    tc.setLinkedColumns(groups);
                }
            }
            default -> throw new IllegalArgumentException("Unsupported quick-fix action: " + fix.action());
        }
        return copy;
    }

    private static Optional<ColumnRuleConfig> findColumnRule(ProjectConfig cfg, String tableKey, String colKey) {
        if (tableKey == null || colKey == null) return Optional.empty();
        TableConfig tc = cfg.getTables().get(tableKey);
        if (tc == null) return Optional.empty();
        return Optional.ofNullable(tc.getColumns().get(colKey));
    }

    private static List<String> mergeCaseInsensitive(List<String> a, List<String> b) {
        Set<String> seen = new LinkedHashSet<>();
        List<String> out = new ArrayList<>();
        for (String s : a) {
            if (s != null && seen.add(s.trim().toLowerCase(Locale.ROOT))) out.add(s.trim());
        }
        for (String s : b) {
            if (s != null && seen.add(s.trim().toLowerCase(Locale.ROOT))) out.add(s.trim());
        }
        return out;
    }

    private static String pairKey(LinkedColumnsConfig.CorrelationPair cp) {
        String a = cp.getColumnA() == null ? "" : cp.getColumnA().trim().toLowerCase(Locale.ROOT);
        String b = cp.getColumnB() == null ? "" : cp.getColumnB().trim().toLowerCase(Locale.ROOT);
        return a.compareTo(b) <= 0 ? a + "::" + b : b + "::" + a;
    }

    private static String str(Map<String, Object> p, String key) {
        Object v = p.get(key);
        return v == null ? null : v.toString();
    }

    private static Double dbl(Map<String, Object> p, String key) {
        Object v = p.get(key);
        if (v instanceof Number n) return n.doubleValue();
        if (v instanceof String s && !s.isBlank()) return Double.parseDouble(s);
        return null;
    }

    private static int integer(Map<String, Object> p, String key, int fallback) {
        Object v = p.get(key);
        if (v instanceof Number n) return n.intValue();
        if (v instanceof String s && !s.isBlank()) return Integer.parseInt(s);
        return fallback;
    }
}
