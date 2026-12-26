package dev.sdg.core.profiler;

import dev.sdg.core.config.CategoricalDependencyConfig;
import dev.sdg.core.config.ColumnRuleConfig;
import dev.sdg.core.config.LinkedColumnsConfig;
import dev.sdg.core.config.NullGroupConfig;
import dev.sdg.core.config.TableConfig;
import dev.sdg.core.config.TimeSeriesDriftConfig;
import dev.sdg.core.profiler.StatisticalProfile.CategoricalDepEstimate;
import dev.sdg.core.profiler.StatisticalProfile.CorrelationEstimate;
import dev.sdg.core.profiler.StatisticalProfile.NullGroupEstimate;
import dev.sdg.core.profiler.StatisticalProfile.TimeSeriesEstimate;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.LogicalType;
import dev.sdg.core.schema.TableDef;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Multivariate rule applier extracted from {@link ProfileApplier} handling copulas (including
 * fitted Student-<em>t</em> tail degrees of freedom), null groups, conditional categorical CPTs,
 * and AR(1) time-series drift.
 */
final class ProfileMultivariateApplier {

    private ProfileMultivariateApplier() {}

    static int applyCorrelations(
            TableConfig tc, TableDef table, List<CorrelationEstimate> corrs, boolean overwrite
    ) {
        if (overwrite) tc.setLinkedColumns(new ArrayList<>());
        Set<String> alreadyLinked = new HashSet<>();
        for (LinkedColumnsConfig g : tc.getLinkedColumns()) {
            for (String c : g.getColumns()) alreadyLinked.add(c.toUpperCase(Locale.ROOT));
        }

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
            valid.add(new CorrelationEstimate(na, nb, ce.r(), ce.pairCount(), false, ce.tailDegreesOfFreedom()));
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
            double nuSum = 0.0;
            int nuCount = 0;
            for (CorrelationEstimate e : valid) {
                if (compSet.contains(e.columnA()) && compSet.contains(e.columnB())) {
                    pairs.add(new LinkedColumnsConfig.CorrelationPair(e.columnA(), e.columnB(), e.r()));
                    if (e.tailDegreesOfFreedom() != null && Double.isFinite(e.tailDegreesOfFreedom())
                            && e.tailDegreesOfFreedom() > 2.0) {
                        nuSum += e.tailDegreesOfFreedom();
                        nuCount++;
                    }
                }
            }
            LinkedColumnsConfig cfg = new LinkedColumnsConfig();
            cfg.setName("Profiled: " + String.join(" & ", component.size() <= 3 ? component : component.subList(0, 3))
                    + (component.size() > 3 ? " (+" + (component.size() - 3) + ")" : ""));
            cfg.setColumns(component);
            cfg.setCorrelations(pairs);
            if (nuCount > 0) {
                cfg.setTailDegreesOfFreedom(Math.round((nuSum / nuCount) * 10.0) / 10.0);
            }
            if (component.size() >= 3) cfg.setAutoRepairMatrix(true);
            next.add(cfg);
            added++;
        }
        tc.setLinkedColumns(next);
        return added;
    }

    static int applyNullGroups(TableConfig tc, TableDef table, List<NullGroupEstimate> groups, boolean overwrite) {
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

    static int applyCategoricalDeps(
            TableConfig tc, TableDef table, List<CategoricalDepEstimate> deps, boolean overwrite
    ) {
        if (overwrite) tc.setCategoricalDependencies(new ArrayList<>());
        List<CategoricalDependencyConfig> next = new ArrayList<>(tc.getCategoricalDependencies());
        Map<String, Set<String>> edges = new HashMap<>();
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

    static int applyTimeSeries(TableConfig tc, TableDef table, List<TimeSeriesEstimate> series, boolean overwrite) {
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

    static boolean isNumeric(LogicalType lt) {
        return lt == LogicalType.INTEGER || lt == LogicalType.BIGINT || lt == LogicalType.DECIMAL || lt == LogicalType.DOUBLE;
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
}
