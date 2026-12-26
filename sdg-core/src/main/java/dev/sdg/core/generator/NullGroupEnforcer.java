package dev.sdg.core.generator;

import dev.sdg.core.config.NullGroupConfig;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.stats.StatisticalFidelityMonitor;

import java.util.*;
import java.util.function.Function;
import java.util.random.RandomGenerator;

/**
 * Enforces correlated nullability ("Blank Together") rules on a single table:
 * <ul>
 *   <li><b>Unconditional groups</b> ({@code when} blank) are rolled once per row attempt in
 *       {@link #preSelect(RandomGenerator)} and merged into {@link ExclusiveGroupEnforcer.Selection}
 *       so FKs, copulas, and column generators honor all-NULL or all-non-NULL in one pass.</li>
 *   <li><b>Conditional groups</b> ({@code when} non-blank) run in {@link #applyConditional}
 *       after columns are generated, forcing all members {@code NULL} together when the guard
 *       matches (at {@code nullRate}, default {@code 1.0}) or regenerating any stray {@code NULL}
 *       when un-triggered and {@code inverseWhenFalse} is enabled.</li>
 * </ul>
 */
final class NullGroupEnforcer {

    private record CompiledGroup(
            List<ColumnDef> columns,
            List<String> columnsUpper,
            Double nullRate,
            String when,
            boolean inverseWhenFalse,
            StatisticalFidelityMonitor.NullGroupHandle fidelityHandle
    ) {}

    private static final NullGroupEnforcer EMPTY = new NullGroupEnforcer(List.of(), List.of());

    private final List<CompiledGroup> unconditional;
    private final List<CompiledGroup> conditional;

    private NullGroupEnforcer(List<CompiledGroup> unconditional, List<CompiledGroup> conditional) {
        this.unconditional = unconditional;
        this.conditional = conditional;
    }

    static NullGroupEnforcer create(TableDef table, List<NullGroupConfig> groups) {
        return create(table, groups, null);
    }

    static NullGroupEnforcer create(TableDef table, List<NullGroupConfig> groups, StatisticalFidelityMonitor monitor) {
        if (groups == null || groups.isEmpty()) return EMPTY;
        List<CompiledGroup> uncond = new ArrayList<>();
        List<CompiledGroup> cond = new ArrayList<>();
        for (NullGroupConfig ng : groups) {
            if (ng == null) continue;
            String when = ng.getWhen() != null ? ng.getWhen().trim() : "";
            int minCols = when.isEmpty() ? 2 : 1;
            if (ng.getColumns().size() < minCols) continue;
            List<ColumnDef> cols = new ArrayList<>();
            List<String> uppers = new ArrayList<>();
            Set<String> seen = new HashSet<>();
            for (String raw : ng.getColumns()) {
                Optional<ColumnDef> maybe = table.findColumn(raw);
                if (maybe.isPresent() && maybe.get().nullable()) {
                    String up = maybe.get().name().toUpperCase(Locale.ROOT);
                    if (seen.add(up)) {
                        cols.add(maybe.get());
                        uppers.add(up);
                    }
                }
            }
            if (cols.size() < minCols) continue;
            double effRate = ng.getNullRate() != null
                    ? Math.clamp(ng.getNullRate(), 0.0, 1.0)
                    : (when.isEmpty() ? 0.30 : 1.0);
            String label = (ng.getName() != null && !ng.getName().isBlank())
                    ? ng.getName()
                    : String.join(" + ", cols.stream().map(ColumnDef::name).toList());
            String targetLbl = when.isEmpty()
                    ? Math.round(effRate * 100) + "% all NULL together"
                    : Math.round(effRate * 100) + "% NULL when matched" + (ng.isInverseWhenFalse() ? " (0% else)" : "");
            StatisticalFidelityMonitor.NullGroupHandle handle = monitor != null
                    ? monitor.registerNullGroup(table.id().qualifiedName(), label, targetLbl, effRate)
                    : null;
            CompiledGroup cg = new CompiledGroup(List.copyOf(cols), List.copyOf(uppers), ng.getNullRate(), when, ng.isInverseWhenFalse(), handle);
            if (when.isEmpty()) uncond.add(cg);
            else cond.add(cg);
        }
        return (uncond.isEmpty() && cond.isEmpty()) ? EMPTY : new NullGroupEnforcer(List.copyOf(uncond), List.copyOf(cond));
    }

    boolean hasUnconditional() { return !unconditional.isEmpty(); }
    boolean hasConditional() { return !conditional.isEmpty(); }
    boolean isEmpty() { return unconditional.isEmpty() && conditional.isEmpty(); }

    void recordCommitted(Map<String, Object> rowValues, ParentContext parentCtx) {
        if (isEmpty()) return;
        for (CompiledGroup g : unconditional) {
            if (g.fidelityHandle() == null) continue;
            g.fidelityHandle().record(true, countNulls(g, rowValues), g.columns().size(), false);
        }
        for (CompiledGroup g : conditional) {
            if (g.fidelityHandle() == null) continue;
            boolean matched = SpelExpressionEvaluator.SHARED.evaluateBoolean(g.when(), rowValues, parentCtx);
            g.fidelityHandle().record(matched, countNulls(g, rowValues), g.columns().size(), g.inverseWhenFalse());
        }
    }

    private static int countNulls(CompiledGroup g, Map<String, Object> rowValues) {
        int nulls = 0;
        for (ColumnDef col : g.columns()) {
            if (rowValues.get(col.name()) == null) nulls++;
        }
        return nulls;
    }

    /**
     * Rolls all unconditional groups for the current row attempt and merges their suppressed /
     * required-non-null column sets with {@code base} (from XOR exclusive groups).
     */
    ExclusiveGroupEnforcer.Selection mergeUnconditional(ExclusiveGroupEnforcer.Selection base, RandomGenerator rng) {
        if (unconditional.isEmpty()) return base;
        Set<String> suppressed = new HashSet<>(base.suppressedColumnsUpper());
        Set<String> required = new HashSet<>(base.requiredNonNullColumnsUpper());
        for (CompiledGroup g : unconditional) {
            double rate = g.nullRate() != null ? Math.clamp(g.nullRate(), 0.0, 1.0) : 0.30;
            if (rng.nextDouble() < rate) {
                suppressed.addAll(g.columnsUpper());
            } else {
                required.addAll(g.columnsUpper());
            }
        }
        return new ExclusiveGroupEnforcer.Selection(suppressed, required);
    }

    void applyConditional(
            Map<String, Object> rowValues,
            ParentContext parentCtx,
            RandomGenerator rng,
            Function<ColumnDef, Object> nonNullRegenerator
    ) {
        if (conditional.isEmpty()) return;
        for (CompiledGroup g : conditional) {
            boolean matched = SpelExpressionEvaluator.SHARED.evaluateBoolean(g.when(), rowValues, parentCtx);
            if (matched) {
                double rate = g.nullRate() != null ? Math.clamp(g.nullRate(), 0.0, 1.0) : 1.0;
                if (rate >= 1.0 || rng.nextDouble() < rate) {
                    for (ColumnDef col : g.columns()) {
                        rowValues.put(col.name(), null);
                    }
                    continue;
                }
                ensureAllNonNull(g, rowValues, nonNullRegenerator);
            } else if (g.inverseWhenFalse()) {
                ensureAllNonNull(g, rowValues, nonNullRegenerator);
            }
        }
    }

    private static void ensureAllNonNull(
            CompiledGroup g,
            Map<String, Object> rowValues,
            Function<ColumnDef, Object> nonNullRegenerator
    ) {
        for (ColumnDef col : g.columns()) {
            if (rowValues.get(col.name()) == null) {
                Object val = nonNullRegenerator.apply(col);
                if (val != null) {
                    rowValues.put(col.name(), val);
                }
            }
        }
    }
}
