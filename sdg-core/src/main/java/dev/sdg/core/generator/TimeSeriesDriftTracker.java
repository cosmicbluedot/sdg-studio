package dev.sdg.core.generator;

import dev.sdg.core.config.ColumnRuleConfig;
import dev.sdg.core.config.GeneratorType;
import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.TimeSeriesDriftConfig;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.ForeignKeyDef;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.stats.DistributionFactory;
import dev.sdg.core.stats.StatisticalFidelityMonitor;
import dev.sdg.core.stats.TimeSeriesMath;
import dev.sdg.core.stats.UnivariateDistribution;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.*;
import java.util.random.RandomGenerator;

/**
 * Retry-safe sequential AR(1) / Random-Walk time-series drift generator scoped per entity
 * partition (explicit {@code partitionBy}, {@code parent.*}/{@code fk.*.*}, driving parent PK,
 * or global table sequence).
 * <p>
 * {@link #previewForRow} computes candidate next values without mutating tracker state;
 * {@link #commit} persists them only after the row passes uniqueness and invariant checks,
 * ensuring failed retry attempts never corrupt autocorrelation trajectories.
 */
final class TimeSeriesDriftTracker {

    private record CompiledDrift(
            int index,
            ColumnDef column,
            ColumnRuleConfig colRule,
            String partitionBy,
            boolean partitionIsParentRef,
            double phi,
            double drift,
            double driftPct,
            double shockStdDev,
            double min,
            double max,
            Double initialValue,
            String initialExpression,
            UnivariateDistribution initDist,
            double defaultAnchor,
            StatisticalFidelityMonitor.TimeSeriesHandle fidelityHandle
    ) {}

    record PendingUpdates(Map<String, Double> values, Map<String, Double> anchors, Map<String, CompiledDrift> owners) {
        static final PendingUpdates EMPTY = new PendingUpdates(Map.of(), Map.of(), Map.of());
    }

    private static final TimeSeriesDriftTracker EMPTY = new TimeSeriesDriftTracker(List.of(), null, Set.of());

    private final List<CompiledDrift> drifts;
    private final ForeignKeyDef drivingFk;
    private final Set<String> requiredLocalPartitionColsUpper;
    private final Map<String, Double> lastValueByKey = new HashMap<>();
    private final Map<String, Double> anchorByKey = new HashMap<>();

    private TimeSeriesDriftTracker(
            List<CompiledDrift> drifts,
            ForeignKeyDef drivingFk,
            Set<String> requiredLocalPartitionColsUpper
    ) {
        this.drifts = drifts;
        this.drivingFk = drivingFk;
        this.requiredLocalPartitionColsUpper = requiredLocalPartitionColsUpper;
    }

    static TimeSeriesDriftTracker create(
            TableDef table,
            List<TimeSeriesDriftConfig> configs,
            ProjectConfig projectConfig,
            ForeignKeyDef drivingFk
    ) {
        return create(table, configs, projectConfig, drivingFk, null);
    }

    static TimeSeriesDriftTracker create(
            TableDef table,
            List<TimeSeriesDriftConfig> configs,
            ProjectConfig projectConfig,
            ForeignKeyDef drivingFk,
            StatisticalFidelityMonitor monitor
    ) {
        if (configs == null || configs.isEmpty()) return EMPTY;
        List<CompiledDrift> compiled = new ArrayList<>();
        Set<String> localParts = new HashSet<>();
        for (int i = 0; i < configs.size(); i++) {
            TimeSeriesDriftConfig ts = configs.get(i);
            if (ts == null || ts.getColumn() == null || ts.getColumn().isBlank()) continue;
            ColumnDef col = table.findColumn(ts.getColumn()).orElse(null);
            if (col == null || !DistributionFactory.isNumericType(col.logicalType())) continue;

            ColumnRuleConfig colRule = projectConfig.resolveColumnRule(table.id(), col.name()).orElse(null);
            double[] effBounds = DistributionFactory.resolveEffectiveNumericBounds(table, col, colRule);
            double min = ts.getMin() != null && Double.isFinite(ts.getMin()) ? ts.getMin() : effBounds[0];
            double max = ts.getMax() != null && Double.isFinite(ts.getMax()) ? ts.getMax() : effBounds[1];
            if (min > max) { double tmp = min; min = max; max = tmp; }

            double phi = Double.isFinite(ts.getAutocorrelation()) ? Math.clamp(ts.getAutocorrelation(), -0.99, 1.0) : 0.85;
            double drift = Double.isFinite(ts.getDriftPerStep()) ? ts.getDriftPerStep() : 0.0;
            double driftPct = Double.isFinite(ts.getDriftPctPerStep()) ? ts.getDriftPctPerStep() : 0.0;

            UnivariateDistribution initDist = null;
            if (colRule != null && colRule.getType() == GeneratorType.RANGE) {
                initDist = DistributionFactory.fromRule(colRule, min, max);
            }
            double span = Math.max(1e-6, max - min);
            double defaultAnchor = initDist != null ? Math.clamp(initDist.summary().median(), min, max) : 0.5 * (min + max);

            double shock;
            if (ts.getShockStdDev() != null && Double.isFinite(ts.getShockStdDev()) && ts.getShockStdDev() > 0.0) {
                shock = ts.getShockStdDev();
            } else if (initDist != null && DistributionFactory.isStatisticalNumericCurve(colRule)) {
                double stationaryScale = Math.sqrt(Math.max(0.02, 1.0 - phi * phi));
                shock = Math.clamp(initDist.summary().stdDev() * stationaryScale, 1e-4, span * 0.15);
            } else {
                shock = Math.max(1e-4, span * 0.05);
            }

            String pb = ts.getPartitionBy() != null ? ts.getPartitionBy().trim() : "";
            boolean isParentRef = pb.toLowerCase(Locale.ROOT).startsWith("parent.")
                    || pb.toLowerCase(Locale.ROOT).startsWith("fk.");
            if (!pb.isEmpty() && !isParentRef) {
                table.findColumn(pb).ifPresent(c -> localParts.add(c.name().toUpperCase(Locale.ROOT)));
            }
            String initExpr = ts.getInitialExpression() != null ? ts.getInitialExpression().trim() : "";
            String label = (ts.getName() != null && !ts.getName().isBlank()) ? ts.getName() : col.name() + " drift";
            StatisticalFidelityMonitor.TimeSeriesHandle handle = monitor != null
                    ? monitor.registerTimeSeries(table.id().qualifiedName(), label, phi, drift, driftPct)
                    : null;
            compiled.add(new CompiledDrift(
                    i, col, colRule, pb, isParentRef, phi, drift, driftPct, shock,
                    min, max, ts.getInitialValue(), initExpr.isEmpty() ? null : initExpr, initDist, defaultAnchor, handle
            ));
        }
        return compiled.isEmpty() ? EMPTY : new TimeSeriesDriftTracker(List.copyOf(compiled), drivingFk, Set.copyOf(localParts));
    }

    boolean isEmpty() { return drifts.isEmpty(); }

    Set<String> requiredLocalPartitionColumnsUpper() { return requiredLocalPartitionColsUpper; }

    PendingUpdates previewForRow(Map<String, Object> rowValues, ParentContext parentCtx, RandomGenerator rng) {
        if (drifts.isEmpty()) return PendingUpdates.EMPTY;
        Map<String, Double> pendingVals = new HashMap<>(drifts.size() * 2);
        Map<String, Double> pendingAnchors = new HashMap<>(drifts.size() * 2);
        Map<String, CompiledDrift> pendingOwners = new HashMap<>(drifts.size() * 2);

        for (CompiledDrift cd : drifts) {
            if (rowValues.containsKey(cd.column().name())) continue; // suppressed NULL or pre-populated
            String key = cd.index() + "::" + resolvePartitionKey(cd, rowValues, parentCtx);
            Double prev = lastValueByKey.get(key);
            double next;
            if (prev == null) {
                double init = sampleInitial(cd, rowValues, parentCtx, rng);
                next = TimeSeriesMath.reflect(init, cd.min(), cd.max());
                double anchor = (cd.initialExpression() != null || cd.initialValue() != null) ? next : cd.defaultAnchor();
                pendingAnchors.put(key, anchor);
            } else {
                double anc = anchorByKey.getOrDefault(key, cd.defaultAnchor());
                next = TimeSeriesMath.step(prev, anc, cd.phi(), cd.drift(), cd.driftPct(),
                        cd.shockStdDev(), cd.min(), cd.max(), rng);
            }
            pendingVals.put(key, next);
            pendingOwners.put(key, cd);
            rowValues.put(cd.column().name(), toTypedNumeric(cd, next));
        }
        return pendingVals.isEmpty() ? PendingUpdates.EMPTY : new PendingUpdates(pendingVals, pendingAnchors, pendingOwners);
    }

    void commit(PendingUpdates pending) {
        if (pending == null || pending.values().isEmpty()) return;
        lastValueByKey.putAll(pending.values());
        anchorByKey.putAll(pending.anchors());
        for (Map.Entry<String, Double> e : pending.values().entrySet()) {
            CompiledDrift cd = pending.owners().get(e.getKey());
            if (cd != null && cd.fidelityHandle() != null) {
                double anc = anchorByKey.getOrDefault(e.getKey(), cd.defaultAnchor());
                cd.fidelityHandle().recordCommitted(e.getKey(), e.getValue(), anc);
            }
        }
    }

    private double sampleInitial(CompiledDrift cd, Map<String, Object> rowValues, ParentContext parentCtx, RandomGenerator rng) {
        if (cd.initialExpression() != null) {
            try {
                Object eval = SpelExpressionEvaluator.SHARED.evaluate(cd.initialExpression(), rowValues, parentCtx);
                double num = StatisticalFidelityMonitor.toNumeric(eval);
                if (Double.isFinite(num)) return num;
            } catch (RuntimeException ignored) {}
        }
        if (cd.initialValue() != null && Double.isFinite(cd.initialValue())) {
            return cd.initialValue();
        }
        if (cd.initDist() != null) {
            return cd.initDist().sample(rng);
        }
        return 0.5 * (cd.min() + cd.max());
    }

    private String resolvePartitionKey(CompiledDrift cd, Map<String, Object> rowValues, ParentContext parentCtx) {
        if (!cd.partitionBy().isEmpty()) {
            Object raw = cd.partitionIsParentRef()
                    ? (parentCtx != null ? parentCtx.resolvePath(cd.partitionBy()) : null)
                    : CaseInsensitiveRowView.getCI(rowValues, cd.partitionBy());
            return raw == null ? "__NULL__" : raw.toString();
        }
        if (drivingFk != null) {
            StringBuilder sb = new StringBuilder();
            Map<String, Object> parentRow = null;
            if (parentCtx != null && !parentCtx.isEmpty()) {
                parentRow = parentCtx.fkParentRow(drivingFk.sourceColumns().getFirst());
                if (parentRow == null) parentRow = parentCtx.drivingParent();
            }
            for (int i = 0; i < drivingFk.sourceColumns().size(); i++) {
                if (i > 0) sb.append('|');
                Object v = CaseInsensitiveRowView.getCI(rowValues, drivingFk.sourceColumns().get(i));
                if (v == null && parentRow != null) {
                    v = CaseInsensitiveRowView.getCI(parentRow, drivingFk.targetColumns().get(i));
                }
                sb.append(v == null ? "__NULL__" : v.toString());
            }
            return sb.toString();
        }
        return "__GLOBAL__";
    }

    /** @see TimeSeriesMath#reflect */
    static double reflect(double value, double min, double max) {
        return TimeSeriesMath.reflect(value, min, max);
    }

    private static Object toTypedNumeric(CompiledDrift cd, double value) {
        ColumnDef col = cd.column();
        return switch (col.logicalType()) {
            case INTEGER -> (int) Math.clamp(Math.round(value), Math.round(cd.min()), Math.round(cd.max()));
            case BIGINT -> Math.clamp(Math.round(value), Math.round(cd.min()), Math.round(cd.max()));
            case DOUBLE -> value;
            case DECIMAL -> {
                int scale = DistributionSampler.resolveScale(col, cd.colRule());
                BigDecimal bd = BigDecimal.valueOf(value);
                BigDecimal lo = BigDecimal.valueOf(cd.min());
                BigDecimal hi = BigDecimal.valueOf(cd.max());
                if (bd.compareTo(lo) < 0) bd = lo;
                if (bd.compareTo(hi) > 0) bd = hi;
                yield bd.setScale(scale, RoundingMode.HALF_UP);
            }
            default -> value;
        };
    }
}
