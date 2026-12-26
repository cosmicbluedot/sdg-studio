package dev.sdg.core.generator;

import dev.sdg.core.planner.TablePlan;
import dev.sdg.core.schema.ForeignKeyDef;
import dev.sdg.core.schema.TableId;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Pre-flattens dotted {@code m}-hop ancestor attribute paths (e.g. {@code fk.a.b.c.org_id} or
 * {@code parent.b.c.org_id}) into {@code O(1)} direct-parent lookup tables at table setup time
 * so row generation never performs runtime multi-table joins.
 */
final class MultiHopPathResolver {

    record HopStep(ForeignKeyDef fk, TableId targetTable) {}

    record ParsedChain(List<HopStep> hops, String terminalAttr) {}

    record CompiledMultiHopLookup(
            ForeignKeyDef firstFk,
            Map<String, Object> valueByFirstTargetKey
    ) {
        Object resolveFromFirstParent(Map<String, Object> firstParentRow) {
            if (firstParentRow == null || firstParentRow.isEmpty()) return null;
            String key = compositeKey(firstParentRow, firstFk.targetColumns());
            return key != null ? valueByFirstTargetKey.get(key) : null;
        }
    }

    private final Map<String, CompiledMultiHopLookup> lookupsByLowerPath;
    private final Map<String, String> firstHopKeyByLowerPath;

    static final MultiHopPathResolver EMPTY = new MultiHopPathResolver(Map.of(), Map.of());

    private MultiHopPathResolver(
            Map<String, CompiledMultiHopLookup> lookupsByLowerPath,
            Map<String, String> firstHopKeyByLowerPath
    ) {
        this.lookupsByLowerPath = lookupsByLowerPath;
        this.firstHopKeyByLowerPath = firstHopKeyByLowerPath;
    }

    boolean isEmpty() {
        return lookupsByLowerPath.isEmpty();
    }

    Object resolve(String path, ParentContext parentCtx) {
        if (path == null || lookupsByLowerPath.isEmpty() || parentCtx == null) return null;
        String lower = path.trim().toLowerCase(Locale.ROOT);
        CompiledMultiHopLookup lookup = lookupsByLowerPath.get(lower);
        if (lookup == null) return null;
        String firstKey = firstHopKeyByLowerPath.get(lower);
        Map<String, Object> firstParent = "parent".equals(firstKey)
                ? parentCtx.drivingParent()
                : parentCtx.fkParentRow(firstKey);
        if (firstParent == null || firstParent.isEmpty()) {
            firstParent = parentCtx.fkParentRow(lookup.firstFk().targetTable().qualifiedName());
        }
        return lookup.resolveFromFirstParent(firstParent);
    }

    static MultiHopPathResolver buildForPaths(
            TablePlan startTp,
            ForeignKeyDef drivingFk,
            Iterable<String> paths,
            Map<TableId, TablePlan> plansById,
            Map<TableId, List<Map<String, Object>>> parentPools
    ) {
        if (startTp == null || plansById == null || plansById.isEmpty() || paths == null) {
            return EMPTY;
        }
        Map<String, CompiledMultiHopLookup> lookups = new HashMap<>();
        Map<String, String> firstKeys = new HashMap<>();
        for (String rawPath : paths) {
            if (rawPath == null || rawPath.isBlank()) continue;
            String trimmed = rawPath.trim();
            String lower = trimmed.toLowerCase(Locale.ROOT);
            if (lookups.containsKey(lower)) continue;
            ParsedChain chain = parseChain(startTp, drivingFk, trimmed, plansById);
            if (chain == null || chain.hops().size() < 2) continue;
            CompiledMultiHopLookup compiled = compileChain(chain, parentPools);
            if (compiled != null) {
                lookups.put(lower, compiled);
                firstKeys.put(lower, extractFirstHopKey(lower));
            }
        }
        return lookups.isEmpty() ? EMPTY : new MultiHopPathResolver(Map.copyOf(lookups), Map.copyOf(firstKeys));
    }

    static ParsedChain parseChain(
            TablePlan startTp,
            ForeignKeyDef drivingFk,
            String path,
            Map<TableId, TablePlan> plansById
    ) {
        if (startTp == null || path == null || path.isBlank() || plansById == null) return null;
        String trimmed = path.trim();
        String lower = trimmed.toLowerCase(Locale.ROOT);
        String[] segments;
        ForeignKeyDef firstFk;
        int startSegIdx;

        if (lower.startsWith("parent.")) {
            if (drivingFk == null) return null;
            segments = trimmed.substring("parent.".length()).split("\\.");
            if (segments.length < 2) return null;
            firstFk = drivingFk;
            startSegIdx = 0;
        } else if (lower.startsWith("fk.")) {
            segments = trimmed.substring("fk.".length()).split("\\.");
            if (segments.length < 3) return null;
            firstFk = resolveFkByKey(startTp, segments[0]);
            if (firstFk == null) return null;
            startSegIdx = 1;
        } else {
            segments = trimmed.split("\\.");
            if (segments.length < 2) return null;
            firstFk = resolveFkByKey(startTp, segments[0]);
            if (firstFk == null) return null;
            startSegIdx = 1;
        }

        List<HopStep> hops = new ArrayList<>();
        hops.add(new HopStep(firstFk, firstFk.targetTable()));
        TablePlan curTp = plansById.get(firstFk.targetTable());
        for (int i = startSegIdx; i < segments.length - 1; i++) {
            if (curTp == null) return null;
            ForeignKeyDef nextFk = resolveFkByKey(curTp, segments[i]);
            if (nextFk == null) return null;
            hops.add(new HopStep(nextFk, nextFk.targetTable()));
            curTp = plansById.get(nextFk.targetTable());
        }
        String terminalAttr = segments[segments.length - 1];
        if (terminalAttr.isBlank()) return null;
        return new ParsedChain(List.copyOf(hops), terminalAttr);
    }

    static CompiledMultiHopLookup compileChain(
            ParsedChain chain,
            Map<TableId, List<Map<String, Object>>> parentPools
    ) {
        List<HopStep> hops = chain.hops();
        if (hops.isEmpty()) return null;
        HopStep last = hops.getLast();
        List<Map<String, Object>> lastPool = parentPools.getOrDefault(last.targetTable(), List.of());
        Map<String, Object> curValues = HashMap.newHashMap(Math.max(4, lastPool.size()));
        for (Map<String, Object> row : lastPool) {
            String key = compositeKey(row, last.fk().targetColumns());
            if (key != null) {
                Object val = CaseInsensitiveRowView.getCI(row, chain.terminalAttr());
                if (val != null) curValues.putIfAbsent(key, val);
            }
        }
        for (int h = hops.size() - 2; h >= 0; h--) {
            HopStep step = hops.get(h);
            HopStep next = hops.get(h + 1);
            List<Map<String, Object>> pool = parentPools.getOrDefault(step.targetTable(), List.of());
            Map<String, Object> nextValues = HashMap.newHashMap(Math.max(4, pool.size()));
            for (Map<String, Object> row : pool) {
                String myKey = compositeKey(row, step.fk().targetColumns());
                String nextKey = compositeKey(row, next.fk().sourceColumns());
                if (myKey != null && nextKey != null) {
                    Object val = curValues.get(nextKey);
                    if (val != null) nextValues.putIfAbsent(myKey, val);
                }
            }
            curValues = nextValues;
        }
        return new CompiledMultiHopLookup(hops.getFirst().fk(), Map.copyOf(curValues));
    }

    static ForeignKeyDef resolveFkByKey(TablePlan tp, String fkKey) {
        if (tp == null || fkKey == null || fkKey.isBlank()) return null;
        for (ForeignKeyDef fk : tp.activeForeignKeys()) {
            for (String srcCol : fk.sourceColumns()) {
                if (srcCol.equalsIgnoreCase(fkKey)) return fk;
            }
            if (fk.targetTable().name().equalsIgnoreCase(fkKey)
                    || fk.targetTable().sqlName().equalsIgnoreCase(fkKey)
                    || fk.targetTable().qualifiedName().equalsIgnoreCase(fkKey)) {
                return fk;
            }
        }
        return null;
    }

    static String compositeKey(Map<String, Object> row, List<String> cols) {
        if (row == null || cols == null || cols.isEmpty()) return null;
        if (cols.size() == 1) {
            Object v = CaseInsensitiveRowView.getCI(row, cols.getFirst());
            return v != null ? String.valueOf(v).trim() : null;
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < cols.size(); i++) {
            Object v = CaseInsensitiveRowView.getCI(row, cols.get(i));
            if (v == null) return null;
            if (i > 0) sb.append('\u0000');
            sb.append(String.valueOf(v).trim());
        }
        return sb.toString();
    }

    private static String extractFirstHopKey(String lowerPath) {
        if (lowerPath.startsWith("parent.")) return "parent";
        if (lowerPath.startsWith("fk.")) {
            String rest = lowerPath.substring("fk.".length());
            int dot = rest.indexOf('.');
            return dot > 0 ? rest.substring(0, dot) : rest;
        }
        int dot = lowerPath.indexOf('.');
        return dot > 0 ? lowerPath.substring(0, dot) : lowerPath;
    }
}
