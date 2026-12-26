package dev.sdg.core.generator;

import dev.sdg.core.config.ColumnRuleConfig;
import dev.sdg.core.config.GeneratorType;
import dev.sdg.core.config.LedgerAccumulatorConfig;
import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.TableConfig;
import dev.sdg.core.planner.TablePlan;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.ForeignKeyDef;
import dev.sdg.core.schema.LogicalType;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.schema.TableId;
import dev.sdg.core.stats.StatisticalFidelityMonitor;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.*;
import java.util.random.RandomGenerator;

/**
 * Constructive {@code O(1)} retry-safe running-balance accumulator engine for {@code stateAccumulators}.
 * <p>
 * Indexes per-parent state into unboxed {@code long[]} minor-unit arrays ({@code 10^scale}) whenever
 * {@code partitionColumns} is empty, a driving FK exists, and precision {@code <= 18}; falls back
 * cleanly to {@code BigDecimal[]} or a composite-key {@link Map} otherwise.
 */
final class LedgerAccumulatorEngine {

    static final LedgerAccumulatorEngine EMPTY = new LedgerAccumulatorEngine(List.of());

    private static final class CompiledAccumulator {
        final int index;
        final LedgerAccumulatorConfig config;
        final ColumnDef deltaCol;
        final ColumnDef beforeCol;
        final ColumnDef afterCol;
        final int deltaIdx;
        final int beforeIdx;
        final int afterIdx;
        final int scale;
        final long unitFactor;
        final boolean hasExplicitDeltaRule;
        final int drivingFkIndex;
        final boolean useOrdinalArray;
        final boolean useLongUnits;

        long[] longBalances;
        boolean[] initialized;
        BigDecimal[] bdBalances;
        final Map<String, Long> longMap;
        final Map<String, BigDecimal> bdMap;

        CompiledAccumulator(
                int index,
                LedgerAccumulatorConfig config,
                ColumnDef deltaCol,
                ColumnDef beforeCol,
                ColumnDef afterCol,
                TableColumnLayout layout,
                int scale,
                boolean hasExplicitDeltaRule,
                int drivingFkIndex,
                int parentPoolSize,
                boolean useLongUnits
        ) {
            this.index = index;
            this.config = config;
            this.deltaCol = deltaCol;
            this.beforeCol = beforeCol;
            this.afterCol = afterCol;
            this.deltaIdx = layout.indexOf(deltaCol.name());
            this.beforeIdx = beforeCol != null ? layout.indexOf(beforeCol.name()) : -1;
            this.afterIdx = layout.indexOf(afterCol.name());
            this.scale = scale;
            this.unitFactor = pow10(scale);
            this.hasExplicitDeltaRule = hasExplicitDeltaRule;
            this.drivingFkIndex = drivingFkIndex;
            this.useOrdinalArray = config.getPartitionColumns().isEmpty() && drivingFkIndex >= 0 && parentPoolSize > 0;
            this.useLongUnits = useLongUnits;

            if (useOrdinalArray) {
                this.initialized = new boolean[parentPoolSize];
                if (useLongUnits) {
                    this.longBalances = new long[parentPoolSize];
                } else {
                    this.bdBalances = new BigDecimal[parentPoolSize];
                }
                this.longMap = null;
                this.bdMap = null;
            } else {
                this.longMap = useLongUnits ? new HashMap<>() : null;
                this.bdMap = useLongUnits ? null : new HashMap<>();
            }
        }
    }

    record PendingSlot(int accIdx, int ordinal, String key, long longVal, BigDecimal bdVal, boolean isLong) {}

    static final class PendingUpdates {
        static final PendingUpdates EMPTY = new PendingUpdates(new PendingSlot[0]);
        final PendingSlot[] slots;

        PendingUpdates(PendingSlot[] slots) {
            this.slots = slots;
        }
    }

    private final List<CompiledAccumulator> accumulators;

    private LedgerAccumulatorEngine(List<CompiledAccumulator> accumulators) {
        this.accumulators = accumulators;
    }

    static LedgerAccumulatorEngine create(
            TablePlan tp,
            TableConfig tc,
            ProjectConfig config,
            TableColumnLayout layout,
            TableExecutionContext.CompiledFkPlan[] activeFkPlans,
            Map<TableId, List<Map<String, Object>>> parentPools
    ) {
        if (tc == null || tc.getStateAccumulators().isEmpty()) {
            return EMPTY;
        }
        TableDef table = tp.table();
        List<CompiledAccumulator> compiled = new ArrayList<>();
        List<LedgerAccumulatorConfig> configs = tc.getStateAccumulators();

        for (int i = 0; i < configs.size(); i++) {
            LedgerAccumulatorConfig cfg = configs.get(i);
            if (cfg == null) continue;
            ColumnDef deltaCol = cfg.getDeltaColumn() != null ? table.findColumn(cfg.getDeltaColumn()).orElse(null) : null;
            ColumnDef afterCol = cfg.getBalanceAfterColumn() != null ? table.findColumn(cfg.getBalanceAfterColumn()).orElse(null) : null;
            if (deltaCol == null || afterCol == null) continue;
            ColumnDef beforeCol = (cfg.getBalanceBeforeColumn() != null && !cfg.getBalanceBeforeColumn().isBlank())
                    ? table.findColumn(cfg.getBalanceBeforeColumn()).orElse(null) : null;

            int scale = resolveScale(cfg, afterCol, deltaCol);
            int maxPrecision = resolvePrecision(afterCol, deltaCol, beforeCol);
            boolean useLongUnits = maxPrecision <= 18 && scale <= 6;

            ForeignKeyDef drivingFk = ParentProjectionAnalyzer.resolveDrivingFk(tp, cfg.getParentTable(), tc.getParentTable());
            int fkIdx = -1;
            int poolSize = 0;
            if (drivingFk != null && activeFkPlans != null) {
                for (int f = 0; f < activeFkPlans.length; f++) {
                    if (activeFkPlans[f].fk.equals(drivingFk)) {
                        fkIdx = f;
                        poolSize = activeFkPlans[f].targetPool.size();
                        break;
                    }
                }
            } else if (drivingFk != null && parentPools != null) {
                poolSize = parentPools.getOrDefault(drivingFk.targetTable(), List.of()).size();
            }

            boolean explicitDelta = config != null && config.resolveColumnRule(table.id(), deltaCol.name())
                    .map(r -> r.getType() != null && r.getType() != GeneratorType.AUTO)
                    .orElse(false);

            compiled.add(new CompiledAccumulator(
                    i, cfg, deltaCol, beforeCol, afterCol, layout, scale, explicitDelta, fkIdx, poolSize, useLongUnits));
        }
        return compiled.isEmpty() ? EMPTY : new LedgerAccumulatorEngine(List.copyOf(compiled));
    }

    boolean isEmpty() {
        return accumulators.isEmpty();
    }

    PendingUpdates previewForRow(
            IndexedRow rowValues,
            ParentContext parentCtx,
            int[] pickedParentOrdinals,
            RandomGenerator rng
    ) {
        if (accumulators.isEmpty()) return PendingUpdates.EMPTY;
        PendingSlot[] slots = new PendingSlot[accumulators.size()];
        for (int i = 0; i < accumulators.size(); i++) {
            CompiledAccumulator acc = accumulators.get(i);
            int ord = -1;
            String mapKey = null;
            if (acc.useOrdinalArray && pickedParentOrdinals != null && acc.drivingFkIndex < pickedParentOrdinals.length) {
                ord = pickedParentOrdinals[acc.drivingFkIndex];
            }
            if (!acc.useOrdinalArray || ord < 0 || ord >= acc.initialized.length) {
                mapKey = buildCompositeKey(acc, rowValues, parentCtx);
            }

            if (acc.useLongUnits) {
                PendingSlot slot = previewLong(i, acc, ord, mapKey, rowValues, parentCtx, rng);
                if (slot != null) {
                    slots[i] = slot;
                    continue;
                }
            }
            slots[i] = previewBigDecimal(i, acc, ord, mapKey, rowValues, parentCtx, rng);
        }
        return new PendingUpdates(slots);
    }

    void commit(PendingUpdates pending) {
        if (pending == null || pending.slots.length == 0) return;
        for (PendingSlot s : pending.slots) {
            if (s == null) continue;
            CompiledAccumulator acc = accumulators.get(s.accIdx());
            if (s.key() == null && acc.useOrdinalArray && s.ordinal() >= 0 && s.ordinal() < acc.initialized.length) {
                acc.initialized[s.ordinal()] = true;
                if (s.isLong() && acc.longBalances != null) {
                    acc.longBalances[s.ordinal()] = s.longVal();
                } else {
                    if (acc.bdBalances == null) {
                        acc.bdBalances = new BigDecimal[acc.initialized.length];
                    }
                    acc.bdBalances[s.ordinal()] = s.isLong()
                            ? BigDecimal.valueOf(s.longVal(), acc.scale)
                            : s.bdVal();
                }
            } else {
                String k = s.key() != null ? s.key() : "__GLOBAL__";
                if (s.isLong() && acc.longMap != null) {
                    acc.longMap.put(k, s.longVal());
                } else if (acc.bdMap != null) {
                    acc.bdMap.put(k, s.isLong() ? BigDecimal.valueOf(s.longVal(), acc.scale) : s.bdVal());
                }
            }
        }
    }

    private PendingSlot previewLong(
            int idx, CompiledAccumulator acc, int ord, String mapKey,
            IndexedRow rowValues, ParentContext parentCtx, RandomGenerator rng
    ) {
        try {
            long minU = resolveBoundLong(acc.config.getMinBalanceExpression(), acc.config.getMinBalance(),
                    BigDecimal.ZERO, acc.scale, rowValues, parentCtx);
            long maxU = resolveBoundLong(acc.config.getMaxBalanceExpression(), acc.config.getMaxBalance(),
                    null, acc.scale, rowValues, parentCtx);
            if (maxU < minU) maxU = minU;

            long balBefore;
            if (mapKey == null && ord >= 0 && acc.initialized[ord] && acc.longBalances != null) {
                balBefore = acc.longBalances[ord];
            } else if (mapKey != null && acc.longMap != null && acc.longMap.containsKey(mapKey)) {
                balBefore = acc.longMap.get(mapKey);
            } else if (mapKey == null && ord >= 0 && acc.initialized[ord] && acc.bdBalances != null && acc.bdBalances[ord] != null) {
                balBefore = toUnitsExact(acc.bdBalances[ord], acc.scale);
            } else {
                long initU = resolveBoundLong(acc.config.getInitialBalanceExpression(), acc.config.getInitialBalance(),
                        BigDecimal.ZERO, acc.scale, rowValues, parentCtx);
                balBefore = Math.clamp(initU, minU, maxU);
            }

            long deltaU = resolveDeltaLong(acc, rowValues, rng);
            long balAfter;
            try {
                balAfter = Math.addExact(balBefore, deltaU);
            } catch (ArithmeticException overflow) {
                return null;
            }
            if (balAfter < minU || balAfter > maxU) {
                long flipped = -deltaU;
                long flippedAfter;
                boolean canFlip = false;
                try {
                    flippedAfter = Math.addExact(balBefore, flipped);
                    canFlip = flippedAfter >= minU && flippedAfter <= maxU;
                } catch (ArithmeticException overflow) {
                    flippedAfter = 0L;
                }
                if (canFlip) {
                    deltaU = flipped;
                    balAfter = flippedAfter;
                } else {
                    balAfter = Math.clamp(balAfter, minU, maxU);
                    deltaU = Math.subtractExact(balAfter, balBefore);
                }
            }

            writeOutputs(acc, rowValues,
                    toTypedNumeric(BigDecimal.valueOf(deltaU, acc.scale), acc.deltaCol),
                    acc.beforeCol != null ? toTypedNumeric(BigDecimal.valueOf(balBefore, acc.scale), acc.beforeCol) : null,
                    toTypedNumeric(BigDecimal.valueOf(balAfter, acc.scale), acc.afterCol));
            return new PendingSlot(idx, ord, mapKey, balAfter, null, true);
        } catch (ArithmeticException overflow) {
            return null;
        }
    }

    private PendingSlot previewBigDecimal(
            int idx, CompiledAccumulator acc, int ord, String mapKey,
            IndexedRow rowValues, ParentContext parentCtx, RandomGenerator rng
    ) {
        BigDecimal minB = resolveBoundBd(acc.config.getMinBalanceExpression(), acc.config.getMinBalance(),
                BigDecimal.ZERO, acc.scale, rowValues, parentCtx);
        BigDecimal maxB = resolveBoundBd(acc.config.getMaxBalanceExpression(), acc.config.getMaxBalance(),
                null, acc.scale, rowValues, parentCtx);
        if (maxB != null && maxB.compareTo(minB) < 0) maxB = minB;

        BigDecimal balBefore;
        if (mapKey == null && ord >= 0 && acc.initialized[ord]) {
            if (acc.bdBalances != null && acc.bdBalances[ord] != null) {
                balBefore = acc.bdBalances[ord];
            } else if (acc.longBalances != null) {
                balBefore = BigDecimal.valueOf(acc.longBalances[ord], acc.scale);
            } else {
                balBefore = BigDecimal.ZERO.setScale(acc.scale, RoundingMode.HALF_UP);
            }
        } else if (mapKey != null && acc.bdMap != null && acc.bdMap.containsKey(mapKey)) {
            balBefore = acc.bdMap.get(mapKey);
        } else if (mapKey != null && acc.longMap != null && acc.longMap.containsKey(mapKey)) {
            balBefore = BigDecimal.valueOf(acc.longMap.get(mapKey), acc.scale);
        } else {
            BigDecimal initB = resolveBoundBd(acc.config.getInitialBalanceExpression(), acc.config.getInitialBalance(),
                    BigDecimal.ZERO, acc.scale, rowValues, parentCtx);
            balBefore = clampBd(initB, minB, maxB);
        }

        BigDecimal delta = resolveDeltaBd(acc, rowValues, rng);
        BigDecimal balAfter = balBefore.add(delta).setScale(acc.scale, RoundingMode.HALF_UP);
        if (balAfter.compareTo(minB) < 0 || (maxB != null && balAfter.compareTo(maxB) > 0)) {
            BigDecimal flipped = delta.negate();
            BigDecimal flippedAfter = balBefore.add(flipped).setScale(acc.scale, RoundingMode.HALF_UP);
            if (flippedAfter.compareTo(minB) >= 0 && (maxB == null || flippedAfter.compareTo(maxB) <= 0)) {
                delta = flipped;
                balAfter = flippedAfter;
            } else {
                balAfter = clampBd(balAfter, minB, maxB);
                delta = balAfter.subtract(balBefore).setScale(acc.scale, RoundingMode.HALF_UP);
            }
        }

        writeOutputs(acc, rowValues,
                toTypedNumeric(delta, acc.deltaCol),
                acc.beforeCol != null ? toTypedNumeric(balBefore, acc.beforeCol) : null,
                toTypedNumeric(balAfter, acc.afterCol));
        return new PendingSlot(idx, ord, mapKey, 0L, balAfter, false);
    }

    private static void writeOutputs(
            CompiledAccumulator acc, IndexedRow rowValues, Object deltaVal, Object beforeVal, Object afterVal
    ) {
        if (acc.deltaIdx >= 0) rowValues.putByIndex(acc.deltaIdx, deltaVal);
        else rowValues.put(acc.deltaCol.name(), deltaVal);

        if (acc.beforeCol != null) {
            if (acc.beforeIdx >= 0) rowValues.putByIndex(acc.beforeIdx, beforeVal);
            else rowValues.put(acc.beforeCol.name(), beforeVal);
        }

        if (acc.afterIdx >= 0) rowValues.putByIndex(acc.afterIdx, afterVal);
        else rowValues.put(acc.afterCol.name(), afterVal);
    }

    private static long resolveDeltaLong(CompiledAccumulator acc, IndexedRow rowValues, RandomGenerator rng) {
        if (acc.hasExplicitDeltaRule && acc.deltaIdx >= 0 && rowValues.isSet(acc.deltaIdx)) {
            Object raw = rowValues.getByIndex(acc.deltaIdx);
            if (raw != null) {
                BigDecimal bd = toBigDecimal(raw);
                if (bd != null) return toUnitsExact(bd, acc.scale);
            }
        }
        double lo = acc.config.getDeltaMin() != null ? acc.config.getDeltaMin().doubleValue() : -500.0;
        double hi = acc.config.getDeltaMax() != null ? acc.config.getDeltaMax().doubleValue() : 500.0;
        if (lo > hi) { double tmp = lo; lo = hi; hi = tmp; }
        double sampled = (lo == hi) ? lo : lo + rng.nextDouble() * (hi - lo);
        return Math.round(sampled * acc.unitFactor);
    }

    private static BigDecimal resolveDeltaBd(CompiledAccumulator acc, IndexedRow rowValues, RandomGenerator rng) {
        if (acc.hasExplicitDeltaRule && acc.deltaIdx >= 0 && rowValues.isSet(acc.deltaIdx)) {
            Object raw = rowValues.getByIndex(acc.deltaIdx);
            if (raw != null) {
                BigDecimal bd = toBigDecimal(raw);
                if (bd != null) return bd.setScale(acc.scale, RoundingMode.HALF_UP);
            }
        }
        double lo = acc.config.getDeltaMin() != null ? acc.config.getDeltaMin().doubleValue() : -500.0;
        double hi = acc.config.getDeltaMax() != null ? acc.config.getDeltaMax().doubleValue() : 500.0;
        if (lo > hi) { double tmp = lo; lo = hi; hi = tmp; }
        double sampled = (lo == hi) ? lo : lo + rng.nextDouble() * (hi - lo);
        return BigDecimal.valueOf(sampled).setScale(acc.scale, RoundingMode.HALF_UP);
    }

    private static long resolveBoundLong(
            String expr, BigDecimal literal, BigDecimal defaultVal, int scale,
            IndexedRow rowValues, ParentContext parentCtx
    ) {
        if (expr != null && !expr.isBlank()) {
            Object raw = evaluateBoundExpr(expr, rowValues, parentCtx);
            BigDecimal bd = toBigDecimal(raw);
            if (bd != null) return toUnitsExact(bd, scale);
        }
        if (literal != null) return toUnitsExact(literal, scale);
        if (defaultVal != null) return toUnitsExact(defaultVal, scale);
        return Long.MAX_VALUE / 4;
    }

    private static BigDecimal resolveBoundBd(
            String expr, BigDecimal literal, BigDecimal defaultVal, int scale,
            IndexedRow rowValues, ParentContext parentCtx
    ) {
        if (expr != null && !expr.isBlank()) {
            Object raw = evaluateBoundExpr(expr, rowValues, parentCtx);
            BigDecimal bd = toBigDecimal(raw);
            if (bd != null) return bd.setScale(scale, RoundingMode.HALF_UP);
        }
        if (literal != null) return literal.setScale(scale, RoundingMode.HALF_UP);
        return defaultVal != null ? defaultVal.setScale(scale, RoundingMode.HALF_UP) : null;
    }

    private static Object evaluateBoundExpr(String expr, IndexedRow rowValues, ParentContext parentCtx) {
        String trimmed = expr.trim();
        String lower = trimmed.toLowerCase(Locale.ROOT);
        if (lower.startsWith("parent.") || lower.startsWith("fk.")) {
            return parentCtx != null ? parentCtx.resolvePath(trimmed) : null;
        }
        return SpelExpressionEvaluator.SHARED.evaluate(trimmed, rowValues, parentCtx);
    }

    private static String buildCompositeKey(CompiledAccumulator acc, IndexedRow rowValues, ParentContext parentCtx) {
        List<String> cols = acc.config.getPartitionColumns();
        if (cols.isEmpty()) {
            if (parentCtx != null && !parentCtx.drivingParent().isEmpty()) {
                return String.valueOf(parentCtx.drivingParent().values());
            }
            return "__GLOBAL__";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < cols.size(); i++) {
            if (i > 0) sb.append('|');
            String ref = cols.get(i).trim();
            Object v = (ref.toLowerCase(Locale.ROOT).startsWith("parent.") || ref.toLowerCase(Locale.ROOT).startsWith("fk."))
                    ? (parentCtx != null ? parentCtx.resolvePath(ref) : null)
                    : rowValues.getIgnoreCase(ref);
            sb.append(v == null ? "__NULL__" : v.toString());
        }
        return sb.toString();
    }

    private static BigDecimal clampBd(BigDecimal v, BigDecimal min, BigDecimal max) {
        if (min != null && v.compareTo(min) < 0) return min;
        if (max != null && v.compareTo(max) > 0) return max;
        return v;
    }

    private static BigDecimal toBigDecimal(Object raw) {
        if (raw instanceof BigDecimal bd) return bd;
        if (raw instanceof Long l) return BigDecimal.valueOf(l);
        if (raw instanceof Integer i) return BigDecimal.valueOf(i);
        if (raw instanceof Number n) {
            double d = n.doubleValue();
            return Double.isFinite(d) ? BigDecimal.valueOf(d) : null;
        }
        if (raw != null) {
            try { return new BigDecimal(raw.toString().trim()); } catch (NumberFormatException ignored) {}
        }
        return null;
    }

    private static Object toTypedNumeric(BigDecimal bd, ColumnDef col) {
        if (col == null) return bd;
        return switch (col.logicalType()) {
            case INTEGER -> bd.setScale(0, RoundingMode.HALF_UP).intValue();
            case BIGINT -> bd.setScale(0, RoundingMode.HALF_UP).longValue();
            case DOUBLE -> bd.doubleValue();
            case DECIMAL -> {
                int s = col.scale() != null ? col.scale() : bd.scale();
                yield bd.setScale(s, RoundingMode.HALF_UP);
            }
            default -> bd.toPlainString();
        };
    }

    private static long toUnitsExact(BigDecimal bd, int scale) {
        return bd.setScale(scale, RoundingMode.HALF_UP).movePointRight(scale).longValueExact();
    }

    private static int resolveScale(LedgerAccumulatorConfig cfg, ColumnDef afterCol, ColumnDef deltaCol) {
        if (cfg.getScale() != null) return Math.max(0, cfg.getScale());
        if (afterCol.logicalType() == LogicalType.INTEGER || afterCol.logicalType() == LogicalType.BIGINT) return 0;
        if (afterCol.scale() != null) return afterCol.scale();
        if (deltaCol.scale() != null) return deltaCol.scale();
        return 2;
    }

    private static int resolvePrecision(ColumnDef afterCol, ColumnDef deltaCol, ColumnDef beforeCol) {
        int maxP = 18;
        if (afterCol.precision() != null) maxP = afterCol.precision();
        if (deltaCol.precision() != null) maxP = Math.max(maxP, deltaCol.precision());
        if (beforeCol != null && beforeCol.precision() != null) maxP = Math.max(maxP, beforeCol.precision());
        return maxP;
    }

    private static long pow10(int scale) {
        long r = 1L;
        for (int i = 0; i < scale; i++) r *= 10L;
        return r;
    }
}
