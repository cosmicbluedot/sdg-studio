package dev.sdg.core.generator;

import dev.sdg.core.config.CategoricalDependencyConfig;
import dev.sdg.core.config.ColumnRuleConfig;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.stats.StatisticalFidelityMonitor;

import java.time.LocalDateTime;
import java.util.*;
import java.util.random.RandomGenerator;

/**
 * Compiled Conditional Probability Table (CPT) sampler for joint categorical dependencies
 * (e.g. {@code country + plan_tier -> billing_cycle} or {@code parent.plan_tier -> support_sla}).
 * <p>
 * Rules are topologically ordered via Kahn's algorithm so chained rules ({@code A -> B -> C})
 * resolve cleanly in a single pass with zero per-row weight-array allocations.
 */
final class CategoricalDependencySampler {

    private record GivenRef(String name, String upper, boolean isParentRef) {}

    private record WeightedBucket(String[] values, int[] cumWeights, int totalWeight) {
        String sample(RandomGenerator rng) {
            if (values.length == 1) return values[0];
            int roll = rng.nextInt(totalWeight);
            int idx = Arrays.binarySearch(cumWeights, roll + 1);
            if (idx < 0) idx = -idx - 1;
            return values[Math.clamp(idx, 0, values.length - 1)];
        }
    }

    private record CompiledDep(
            ColumnDef target,
            String targetUpper,
            List<GivenRef> givens,
            Map<String, WeightedBucket> exactByKey,
            Map<String, String> canonicalKeyByLower,
            Map<String, WeightedBucket> lowerByKey,
            WeightedBucket wildcard,
            StatisticalFidelityMonitor.CategoricalDepHandle fidelityHandle
    ) {}

    private static final CategoricalDependencySampler EMPTY =
            new CategoricalDependencySampler(List.of(), Map.of());

    private final List<CompiledDep> ordered;
    private final Map<String, CompiledDep> byTargetUpper;

    private CategoricalDependencySampler(List<CompiledDep> ordered, Map<String, CompiledDep> byTargetUpper) {
        this.ordered = ordered;
        this.byTargetUpper = byTargetUpper;
    }

    static CategoricalDependencySampler create(TableDef table, List<CategoricalDependencyConfig> configs) {
        return create(table, configs, null);
    }

    static CategoricalDependencySampler create(
            TableDef table, List<CategoricalDependencyConfig> configs, StatisticalFidelityMonitor monitor
    ) {
        if (configs == null || configs.isEmpty()) return EMPTY;
        List<CompiledDep> raw = new ArrayList<>();
        Map<String, CompiledDep> byTarget = new LinkedHashMap<>();

        for (CategoricalDependencyConfig cfg : configs) {
            if (cfg == null || cfg.getTargetColumn() == null || cfg.getTargetColumn().isBlank()) continue;
            if (cfg.getGivenColumns().isEmpty() || cfg.getDistributions().isEmpty()) continue;
            ColumnDef target = table.findColumn(cfg.getTargetColumn()).orElse(null);
            if (target == null) continue;
            String targetUpper = target.name().toUpperCase(Locale.ROOT);
            if (byTarget.containsKey(targetUpper)) continue;

            List<GivenRef> givens = new ArrayList<>();
            for (String g : cfg.getGivenColumns()) {
                if (g == null || g.isBlank()) continue;
                String trimmed = g.trim();
                String lower = trimmed.toLowerCase(Locale.ROOT);
                boolean isParent = lower.startsWith("parent.") || lower.startsWith("fk.");
                String canonical = isParent ? trimmed : table.findColumn(trimmed).map(ColumnDef::name).orElse(trimmed);
                givens.add(new GivenRef(canonical, canonical.toUpperCase(Locale.ROOT), isParent));
            }
            if (givens.isEmpty()) continue;

            Map<String, WeightedBucket> exact = new HashMap<>();
            Map<String, String> canonByLower = new HashMap<>();
            Map<String, WeightedBucket> lowerMap = new HashMap<>();
            Map<String, Map<String, Double>> expectedByKey = new LinkedHashMap<>();
            WeightedBucket wildcard = null;
            for (var e : cfg.getDistributions().entrySet()) {
                WeightedBucket bucket = compileBucket(e.getValue());
                if (bucket == null) continue;
                String key = e.getKey() == null ? "" : e.getKey().trim();
                expectedByKey.put(key, toProbMap(e.getValue()));
                if ("*".equals(key)) {
                    wildcard = bucket;
                } else {
                    exact.put(key, bucket);
                    String kl = key.toLowerCase(Locale.ROOT);
                    lowerMap.putIfAbsent(kl, bucket);
                    canonByLower.putIfAbsent(kl, key);
                }
            }
            if (exact.isEmpty() && wildcard == null) continue;

            String label = (cfg.getName() != null && !cfg.getName().isBlank())
                    ? cfg.getName()
                    : String.join(" + ", cfg.getGivenColumns()) + " → " + target.name();
            String flow = String.join(" + ", cfg.getGivenColumns()) + " → " + target.name();
            StatisticalFidelityMonitor.CategoricalDepHandle handle = monitor != null
                    ? monitor.registerCategoricalDep(table.id().qualifiedName(), label, flow, expectedByKey)
                    : null;

            CompiledDep cd = new CompiledDep(target, targetUpper, List.copyOf(givens), exact, canonByLower, lowerMap, wildcard, handle);
            raw.add(cd);
            byTarget.put(targetUpper, cd);
        }
        if (raw.isEmpty()) return EMPTY;

        // Topological sort (Kahn's algorithm) on local given -> target edges
        Map<String, Integer> inDegree = new HashMap<>();
        Map<String, List<String>> adj = new HashMap<>();
        for (CompiledDep cd : raw) inDegree.put(cd.targetUpper(), 0);
        for (CompiledDep cd : raw) {
            for (GivenRef g : cd.givens()) {
                if (!g.isParentRef() && byTarget.containsKey(g.upper()) && !g.upper().equals(cd.targetUpper())) {
                    adj.computeIfAbsent(g.upper(), _ -> new ArrayList<>()).add(cd.targetUpper());
                    inDegree.merge(cd.targetUpper(), 1, Integer::sum);
                }
            }
        }
        Deque<String> queue = new ArrayDeque<>();
        for (CompiledDep cd : raw) {
            if (inDegree.get(cd.targetUpper()) == 0) queue.add(cd.targetUpper());
        }
        List<CompiledDep> sorted = new ArrayList<>(raw.size());
        Set<String> emitted = new HashSet<>();
        while (!queue.isEmpty()) {
            String cur = queue.poll();
            if (!emitted.add(cur)) continue;
            sorted.add(byTarget.get(cur));
            for (String next : adj.getOrDefault(cur, List.of())) {
                int deg = inDegree.merge(next, -1, Integer::sum);
                if (deg == 0) queue.add(next);
            }
        }
        // Append any remaining entries in declaration order if an unvalidated cycle exists
        for (CompiledDep cd : raw) {
            if (emitted.add(cd.targetUpper())) sorted.add(cd);
        }
        return new CategoricalDependencySampler(List.copyOf(sorted), Map.copyOf(byTarget));
    }

    boolean isEmpty() { return ordered.isEmpty(); }

    boolean isTargetColumn(String colName) {
        return colName != null && byTargetUpper.containsKey(colName.toUpperCase(Locale.ROOT));
    }

    List<ColumnDef> orderedTargetColumns() {
        List<ColumnDef> cols = new ArrayList<>(ordered.size());
        for (CompiledDep cd : ordered) cols.add(cd.target());
        return cols;
    }

    /** Returns true if any local conditioning column (directly or transitively) lies in {@code depColsUpper}. */
    boolean dependsOnAny(String targetColName, Set<String> depColsUpper) {
        CompiledDep cd = byTargetUpper.get(targetColName.toUpperCase(Locale.ROOT));
        if (cd == null || depColsUpper.isEmpty()) return false;
        Deque<CompiledDep> stack = new ArrayDeque<>();
        Set<String> visited = new HashSet<>();
        stack.push(cd);
        while (!stack.isEmpty()) {
            CompiledDep cur = stack.pop();
            if (!visited.add(cur.targetUpper())) continue;
            for (GivenRef g : cur.givens()) {
                if (g.isParentRef()) continue;
                if (depColsUpper.contains(g.upper())) return true;
                CompiledDep upstream = byTargetUpper.get(g.upper());
                if (upstream != null) stack.push(upstream);
            }
        }
        return false;
    }

    /**
     * Attempts to sample and store {@code col} from its compiled CPT. Returns {@code false}
     * if {@code col} has no CPT or no key/wildcard matched (caller should fall back to normal rule).
     */
    boolean tryPopulateColumn(
            ColumnDef col,
            Map<String, Object> rowValues,
            ParentContext parentCtx,
            LocalDateTime refTime,
            RandomGenerator rng
    ) {
        CompiledDep cd = byTargetUpper.get(col.name().toUpperCase(Locale.ROOT));
        if (cd == null) return false;
        StringBuilder keyBuilder = new StringBuilder();
        for (int i = 0; i < cd.givens().size(); i++) {
            if (i > 0) keyBuilder.append('|');
            GivenRef g = cd.givens().get(i);
            Object val = g.isParentRef()
                    ? (parentCtx != null ? parentCtx.resolvePath(g.name()) : null)
                    : CaseInsensitiveRowView.getCI(rowValues, g.name());
            keyBuilder.append(val == null ? "NULL" : val.toString());
        }
        String key = keyBuilder.toString();
        WeightedBucket bucket = cd.exactByKey().get(key);
        if (bucket == null) bucket = cd.lowerByKey().get(key.toLowerCase(Locale.ROOT));
        if (bucket == null) bucket = cd.wildcard();
        if (bucket == null) return false;

        String picked = bucket.sample(rng);
        Object coerced = picked == null ? null : DistributionSampler.coerceValue(picked, col, refTime);
        rowValues.put(col.name(), coerced);
        return true;
    }

    void recordCommitted(Map<String, Object> rowValues, ParentContext parentCtx) {
        if (ordered.isEmpty()) return;
        for (CompiledDep cd : ordered) {
            if (cd.fidelityHandle() == null) continue;
            Object obs = rowValues.get(cd.target().name());
            if (obs == null) continue;
            String rawKey = buildKey(cd, rowValues, parentCtx);
            String matchedKey = null;
            if (cd.exactByKey().containsKey(rawKey)) matchedKey = rawKey;
            else if (cd.canonicalKeyByLower().containsKey(rawKey.toLowerCase(Locale.ROOT))) {
                matchedKey = cd.canonicalKeyByLower().get(rawKey.toLowerCase(Locale.ROOT));
            } else if (cd.wildcard() != null) {
                matchedKey = "*";
            }
            if (matchedKey != null) {
                cd.fidelityHandle().record(matchedKey, obs.toString());
            }
        }
    }

    private static String buildKey(CompiledDep cd, Map<String, Object> rowValues, ParentContext parentCtx) {
        StringBuilder keyBuilder = new StringBuilder();
        for (int i = 0; i < cd.givens().size(); i++) {
            if (i > 0) keyBuilder.append('|');
            GivenRef g = cd.givens().get(i);
            Object val = g.isParentRef()
                    ? (parentCtx != null ? parentCtx.resolvePath(g.name()) : null)
                    : CaseInsensitiveRowView.getCI(rowValues, g.name());
            keyBuilder.append(val == null ? "NULL" : val.toString());
        }
        return keyBuilder.toString();
    }

    private static Map<String, Double> toProbMap(List<ColumnRuleConfig.WeightedValue> list) {
        Map<String, Double> probs = new LinkedHashMap<>();
        if (list == null) return probs;
        double sum = 0.0;
        for (var wv : list) {
            if (wv != null && wv.getValue() != null && wv.getWeight() > 0) {
                probs.merge(wv.getValue(), (double) wv.getWeight(), Double::sum);
                sum += wv.getWeight();
            }
        }
        if (sum > 0.0) {
            for (var e : probs.entrySet()) e.setValue(e.getValue() / sum);
        }
        return probs;
    }

    private static WeightedBucket compileBucket(List<ColumnRuleConfig.WeightedValue> list) {
        if (list == null || list.isEmpty()) return null;
        List<String> vals = new ArrayList<>(list.size());
        List<Integer> weights = new ArrayList<>(list.size());
        int total = 0;
        for (ColumnRuleConfig.WeightedValue wv : list) {
            if (wv == null || wv.getWeight() <= 0) continue;
            total += wv.getWeight();
            vals.add(wv.getValue());
            weights.add(total);
        }
        if (vals.isEmpty() || total <= 0) return null;
        int[] cum = new int[weights.size()];
        for (int i = 0; i < cum.length; i++) cum[i] = weights.get(i);
        return new WeightedBucket(vals.toArray(String[]::new), cum, total);
    }
}
