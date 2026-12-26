package dev.sdg.core.generator;

import dev.sdg.core.config.DagEdgeConfig;
import dev.sdg.core.config.ScopedForeignKeyConfig;
import dev.sdg.core.config.TableConfig;
import dev.sdg.core.planner.TablePlan;
import dev.sdg.core.schema.ForeignKeyDef;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.schema.TableId;

import java.util.*;
import java.util.random.RandomGenerator;

/**
 * Constructive, retry-safe acyclic directed-graph (DAG) edge enforcer for {@code dagEdges}.
 * <p>
 * Enforces {@code u_ordinal < v_ordinal}, packed-64-bit {@code (u, v)} edge uniqueness,
 * bounded in/out-degrees, and active {@link ScopedForeignKeyConfig} scopes via
 * {@link #previewForRow} / {@link #commit} so failed retry attempts never leak ghost edges
 * or break tenant/owner isolation.
 */
final class DagEdgeEnforcer {

    static final DagEdgeEnforcer EMPTY = new DagEdgeEnforcer(List.of());

    private static final class CompiledRule {
        final DagEdgeConfig config;
        final TableExecutionContext.CompiledFkPlan srcFk;
        final TableExecutionContext.CompiledFkPlan tgtFk;
        final int srcFkIdx;
        final int tgtFkIdx;
        final int maxNodeCount;
        final int[] outDegree;
        final int[] inDegree;
        final Set<Long> seenEdges;

        final ScopedForeignKeyConfig srcOwnCfg;
        final String[] srcOwnKeyByOrd;
        final Map<String, int[]> srcOwnOrdsByKey;

        final ScopedForeignKeyConfig tgtOwnCfg;
        final String[] tgtOwnKeyByOrd;
        final Map<String, int[]> tgtOwnOrdsByKey;

        final boolean tgtScopedToSrc;
        final String[] srcCrossKeyByOrd;
        final Map<String, int[]> srcCrossOrdsByKey;
        final List<String> tgtToSrcSharedKeys;

        final boolean srcScopedToTgt;
        final String[] tgtCrossKeyByOrd;
        final Map<String, int[]> tgtCrossOrdsByKey;
        final List<String> srcToTgtSharedKeys;

        CompiledRule(
                DagEdgeConfig config,
                TableExecutionContext.CompiledFkPlan srcFk,
                TableExecutionContext.CompiledFkPlan tgtFk,
                int srcFkIdx,
                int tgtFkIdx,
                ScopedForeignKeyIndex scopedFkIndex,
                Map<TableId, TablePlan> plansById,
                Map<TableId, List<Map<String, Object>>> parentPools
        ) {
            this.config = config;
            this.srcFk = srcFk;
            this.tgtFk = tgtFk;
            this.srcFkIdx = srcFkIdx;
            this.tgtFkIdx = tgtFkIdx;
            this.maxNodeCount = Math.max(srcFk.targetPool.size(), tgtFk.targetPool.size());
            this.outDegree = new int[maxNodeCount];
            this.inDegree = new int[maxNodeCount];
            this.seenEdges = config.isAllowDuplicateEdges() ? null : new HashSet<>();

            ScopedForeignKeyIndex.IndexedScope srcScope = scopedFkIndex != null ? scopedFkIndex.scopeFor(srcFk.fk) : null;
            ScopedForeignKeyIndex.IndexedScope tgtScope = scopedFkIndex != null ? scopedFkIndex.scopeFor(tgtFk.fk) : null;
            this.srcOwnCfg = srcScope != null ? srcScope.config() : null;
            this.srcOwnKeyByOrd = srcScope != null ? srcScope.ownerKeysByOrdinal() : null;
            this.srcOwnOrdsByKey = srcScope != null ? srcScope.ordinalsByOwnerKey() : null;
            this.tgtOwnCfg = tgtScope != null ? tgtScope.config() : null;
            this.tgtOwnKeyByOrd = tgtScope != null ? tgtScope.ownerKeysByOrdinal() : null;
            this.tgtOwnOrdsByKey = tgtScope != null ? tgtScope.ordinalsByOwnerKey() : null;

            String tgtCrossPath = tgtOwnCfg != null ? parseFkRefPath(tgtOwnCfg.getLocalColumn(), srcFk.fk) : null;
            this.tgtScopedToSrc = tgtCrossPath != null && tgtOwnOrdsByKey != null && tgtOwnKeyByOrd != null;
            if (this.tgtScopedToSrc) {
                this.srcCrossKeyByOrd = extractPoolKeys(srcFk.fk, srcFk.targetPool, tgtCrossPath, plansById, parentPools);
                this.srcCrossOrdsByKey = groupOrdinalsByKey(this.srcCrossKeyByOrd);
                this.tgtToSrcSharedKeys = intersectKeys(this.srcCrossOrdsByKey, this.tgtOwnOrdsByKey);
            } else {
                this.srcCrossKeyByOrd = null;
                this.srcCrossOrdsByKey = null;
                this.tgtToSrcSharedKeys = List.of();
            }

            String srcCrossPath = srcOwnCfg != null ? parseFkRefPath(srcOwnCfg.getLocalColumn(), tgtFk.fk) : null;
            this.srcScopedToTgt = !this.tgtScopedToSrc && srcCrossPath != null && srcOwnOrdsByKey != null && srcOwnKeyByOrd != null;
            if (this.srcScopedToTgt) {
                this.tgtCrossKeyByOrd = extractPoolKeys(tgtFk.fk, tgtFk.targetPool, srcCrossPath, plansById, parentPools);
                this.tgtCrossOrdsByKey = groupOrdinalsByKey(this.tgtCrossKeyByOrd);
                this.srcToTgtSharedKeys = intersectKeys(this.srcOwnOrdsByKey, this.tgtCrossOrdsByKey);
            } else {
                this.tgtCrossKeyByOrd = null;
                this.tgtCrossOrdsByKey = null;
                this.srcToTgtSharedKeys = List.of();
            }
        }

        boolean hasScope() {
            return srcOwnCfg != null || tgtOwnCfg != null;
        }
    }

    record PendingEdge(int ruleIdx, int uOrd, int vOrd) {}

    static final class PendingUpdates {
        static final PendingUpdates EMPTY = new PendingUpdates(new PendingEdge[0]);
        final PendingEdge[] edges;

        PendingUpdates(PendingEdge[] edges) {
            this.edges = edges;
        }
    }

    private final List<CompiledRule> rules;

    private DagEdgeEnforcer(List<CompiledRule> rules) {
        this.rules = rules;
    }

    static DagEdgeEnforcer create(
            TablePlan tp,
            TableConfig tc,
            TableExecutionContext.CompiledFkPlan[] activeFkPlans
    ) {
        return create(tp, tc, activeFkPlans, ScopedForeignKeyIndex.EMPTY, Map.of(), Map.of());
    }

    static DagEdgeEnforcer create(
            TablePlan tp,
            TableConfig tc,
            TableExecutionContext.CompiledFkPlan[] activeFkPlans,
            ScopedForeignKeyIndex scopedFkIndex,
            Map<TableId, TablePlan> plansById,
            Map<TableId, List<Map<String, Object>>> parentPools
    ) {
        if (tc == null || tc.getDagEdges().isEmpty() || activeFkPlans == null || activeFkPlans.length == 0) {
            return EMPTY;
        }
        TableDef table = tp.table();
        List<CompiledRule> compiled = new ArrayList<>();
        for (DagEdgeConfig cfg : tc.getDagEdges()) {
            if (cfg == null || cfg.getSourceColumn() == null || cfg.getTargetColumn() == null) continue;
            String srcCanon = TableGenerationPlanner.canonicalName(table, cfg.getSourceColumn());
            String tgtCanon = TableGenerationPlanner.canonicalName(table, cfg.getTargetColumn());
            int srcFkIdx = findFkIndexForCol(activeFkPlans, srcCanon);
            int tgtFkIdx = findFkIndexForCol(activeFkPlans, tgtCanon);
            if (srcFkIdx < 0 || tgtFkIdx < 0) continue;
            compiled.add(new CompiledRule(
                    cfg, activeFkPlans[srcFkIdx], activeFkPlans[tgtFkIdx], srcFkIdx, tgtFkIdx,
                    scopedFkIndex, plansById, parentPools));
        }
        return compiled.isEmpty() ? EMPTY : new DagEdgeEnforcer(List.copyOf(compiled));
    }

    boolean isEmpty() {
        return rules.isEmpty();
    }

    PendingUpdates previewForRow(
            IndexedRow rowValues,
            int[] pickedParentOrdinals,
            RandomGenerator rng
    ) {
        return previewForRow(rowValues, ParentContext.EMPTY, pickedParentOrdinals, rng);
    }

    PendingUpdates previewForRow(
            IndexedRow rowValues,
            ParentContext parentCtx,
            int[] pickedParentOrdinals,
            RandomGenerator rng
    ) {
        if (rules.isEmpty()) return PendingUpdates.EMPTY;
        PendingEdge[] pending = new PendingEdge[rules.size()];
        for (int i = 0; i < rules.size(); i++) {
            CompiledRule r = rules.get(i);
            int srcSize = r.srcFk.targetPool.size();
            int tgtSize = r.tgtFk.targetPool.size();
            if (srcSize == 0 || tgtSize == 0 || (r.config.isEnforceAcyclic() && Math.min(srcSize, tgtSize) < 2)) {
                continue;
            }
            String fixedSrcKey = (r.srcOwnCfg != null && !r.srcScopedToTgt)
                    ? resolveNonEmptyFixedKey(r.srcOwnCfg, r.srcOwnOrdsByKey, rowValues, parentCtx) : null;
            String fixedTgtKey = (r.tgtOwnCfg != null && !r.tgtScopedToSrc)
                    ? resolveNonEmptyFixedKey(r.tgtOwnCfg, r.tgtOwnOrdsByKey, rowValues, parentCtx) : null;

            int u = (pickedParentOrdinals != null && r.srcFkIdx < pickedParentOrdinals.length)
                    ? pickedParentOrdinals[r.srcFkIdx] : rng.nextInt(srcSize);
            int v = (pickedParentOrdinals != null && r.tgtFkIdx < pickedParentOrdinals.length)
                    ? pickedParentOrdinals[r.tgtFkIdx] : rng.nextInt(tgtSize);

            if (isEdgeAndScopeValid(r, u, v, fixedSrcKey, fixedTgtKey)) {
                // Already valid on both DAG and scoped-FK invariants
            } else if (r.config.isEnforceAcyclic() && u > v && v < srcSize && u < tgtSize
                    && isEdgeAndScopeValid(r, v, u, fixedSrcKey, fixedTgtKey)) {
                int tmp = u;
                u = v;
                v = tmp;
            } else {
                long picked = r.hasScope()
                        ? pickValidScopedEdge(r, u, fixedSrcKey, fixedTgtKey, srcSize, tgtSize, rng)
                        : pickValidEdge(r, srcSize, tgtSize, rng);
                if (picked >= 0L) {
                    u = (int) (picked >>> 32);
                    v = (int) picked;
                }
            }

            writeFkValue(r.srcFk, u, rowValues);
            writeFkValue(r.tgtFk, v, rowValues);
            if (pickedParentOrdinals != null) {
                if (r.srcFkIdx < pickedParentOrdinals.length) pickedParentOrdinals[r.srcFkIdx] = u;
                if (r.tgtFkIdx < pickedParentOrdinals.length) pickedParentOrdinals[r.tgtFkIdx] = v;
            }
            pending[i] = new PendingEdge(i, u, v);
        }
        return new PendingUpdates(pending);
    }

    void commit(PendingUpdates pending) {
        if (pending == null || pending.edges.length == 0) return;
        for (PendingEdge e : pending.edges) {
            if (e == null) continue;
            CompiledRule r = rules.get(e.ruleIdx());
            if (e.uOrd() >= 0 && e.uOrd() < r.maxNodeCount) r.outDegree[e.uOrd()]++;
            if (e.vOrd() >= 0 && e.vOrd() < r.maxNodeCount) r.inDegree[e.vOrd()]++;
            if (r.seenEdges != null) {
                r.seenEdges.add(packEdge(e.uOrd(), e.vOrd()));
            }
        }
    }

    private static boolean isEdgeAndScopeValid(
            CompiledRule r, int u, int v, String fixedSrcKey, String fixedTgtKey
    ) {
        return isEdgeValid(r, u, v) && isScopeValid(r, u, v, fixedSrcKey, fixedTgtKey);
    }

    private static boolean isEdgeValid(CompiledRule r, int u, int v) {
        if (u < 0 || v < 0) return false;
        if (r.config.isEnforceAcyclic() && u >= v) return false;
        if (r.config.getMaxOutDegree() != null && r.outDegree[u] >= r.config.getMaxOutDegree()) return false;
        if (r.config.getMaxInDegree() != null && r.inDegree[v] >= r.config.getMaxInDegree()) return false;
        return r.seenEdges == null || !r.seenEdges.contains(packEdge(u, v));
    }

    private static boolean isScopeValid(
            CompiledRule r, int u, int v, String fixedSrcKey, String fixedTgtKey
    ) {
        if (fixedSrcKey != null && !fixedSrcKey.equals(r.srcOwnKeyByOrd[u])) return false;
        if (fixedTgtKey != null && !fixedTgtKey.equals(r.tgtOwnKeyByOrd[v])) return false;
        if (r.tgtScopedToSrc) {
            String sKey = r.srcCrossKeyByOrd[u];
            if (sKey != null && r.tgtOwnOrdsByKey.containsKey(sKey)) {
                return sKey.equals(r.tgtOwnKeyByOrd[v]);
            }
        }
        if (r.srcScopedToTgt) {
            String tKey = r.tgtCrossKeyByOrd[v];
            if (tKey != null && r.srcOwnOrdsByKey.containsKey(tKey)) {
                return tKey.equals(r.srcOwnKeyByOrd[u]);
            }
        }
        return true;
    }

    private static long pickValidScopedEdge(
            CompiledRule r, int curU, String fixedSrcKey, String fixedTgtKey,
            int srcSize, int tgtSize, RandomGenerator rng
    ) {
        if (r.tgtScopedToSrc) {
            if (curU >= 0 && curU < srcSize && (fixedSrcKey == null || fixedSrcKey.equals(r.srcOwnKeyByOrd[curU]))) {
                String sKey = r.srcCrossKeyByOrd[curU];
                int[] vCands = sKey != null ? r.tgtOwnOrdsByKey.get(sKey) : null;
                if (vCands != null && vCands.length > 0) {
                    long found = pickPartnerForFixedU(r, curU, vCands, fixedSrcKey, fixedTgtKey, rng);
                    if (found >= 0L) return found;
                }
            }
            long found = pickFromSharedBuckets(
                    r, r.tgtToSrcSharedKeys, r.srcCrossOrdsByKey, r.tgtOwnOrdsByKey, fixedSrcKey, fixedTgtKey, rng);
            if (found >= 0L) return found;
        }
        if (r.srcScopedToTgt) {
            long found = pickFromSharedBuckets(
                    r, r.srcToTgtSharedKeys, r.srcOwnOrdsByKey, r.tgtCrossOrdsByKey, fixedSrcKey, fixedTgtKey, rng);
            if (found >= 0L) return found;
        }
        int[] uCands = fixedSrcKey != null ? r.srcOwnOrdsByKey.get(fixedSrcKey) : null;
        int[] vCands = fixedTgtKey != null ? r.tgtOwnOrdsByKey.get(fixedTgtKey) : null;
        if (uCands != null || vCands != null) {
            long found = pickFromArrays(r, uCands, srcSize, vCands, tgtSize, fixedSrcKey, fixedTgtKey, rng);
            if (found >= 0L) return found;
        }
        return pickValidEdge(r, srcSize, tgtSize, rng);
    }

    private static long pickPartnerForFixedU(
            CompiledRule r, int u, int[] vCands, String fixedSrcKey, String fixedTgtKey, RandomGenerator rng
    ) {
        if (r.config.getMaxOutDegree() != null && r.outDegree[u] >= r.config.getMaxOutDegree()) {
            return -1L;
        }
        int tries = Math.min(64, vCands.length * 2);
        for (int t = 0; t < tries; t++) {
            int v = vCands[rng.nextInt(vCands.length)];
            if (isEdgeAndScopeValid(r, u, v, fixedSrcKey, fixedTgtKey)) return packEdge(u, v);
        }
        for (int v : vCands) {
            if (isEdgeAndScopeValid(r, u, v, fixedSrcKey, fixedTgtKey)) return packEdge(u, v);
        }
        return -1L;
    }

    private static long pickFromSharedBuckets(
            CompiledRule r, List<String> keys, Map<String, int[]> srcMap, Map<String, int[]> tgtMap,
            String fixedSrcKey, String fixedTgtKey, RandomGenerator rng
    ) {
        if (keys.isEmpty()) return -1L;
        for (int t = 0; t < 256; t++) {
            String key = keys.get(rng.nextInt(keys.size()));
            int[] uArr = srcMap.get(key);
            int[] vArr = tgtMap.get(key);
            if (uArr == null || vArr == null || uArr.length == 0 || vArr.length == 0) continue;
            int u = uArr[rng.nextInt(uArr.length)];
            int v = vArr[rng.nextInt(vArr.length)];
            if (r.config.isEnforceAcyclic() && u > v && v < r.srcFk.targetPool.size() && u < r.tgtFk.targetPool.size()) {
                int tmp = u; u = v; v = tmp;
            }
            if (isEdgeAndScopeValid(r, u, v, fixedSrcKey, fixedTgtKey)) return packEdge(u, v);
        }
        for (String key : keys) {
            int[] uArr = srcMap.get(key);
            int[] vArr = tgtMap.get(key);
            if (uArr == null || vArr == null) continue;
            for (int u : uArr) {
                if (r.config.getMaxOutDegree() != null && r.outDegree[u] >= r.config.getMaxOutDegree()) continue;
                for (int v : vArr) {
                    if (isEdgeAndScopeValid(r, u, v, fixedSrcKey, fixedTgtKey)) return packEdge(u, v);
                }
            }
        }
        return -1L;
    }

    private static long pickFromArrays(
            CompiledRule r, int[] uCands, int srcSize, int[] vCands, int tgtSize,
            String fixedSrcKey, String fixedTgtKey, RandomGenerator rng
    ) {
        int uLen = uCands != null ? uCands.length : srcSize;
        int vLen = vCands != null ? vCands.length : tgtSize;
        if (uLen == 0 || vLen == 0) return -1L;
        for (int t = 0; t < 256; t++) {
            int u = uCands != null ? uCands[rng.nextInt(uLen)] : rng.nextInt(srcSize);
            int v = vCands != null ? vCands[rng.nextInt(vLen)] : rng.nextInt(tgtSize);
            if (isEdgeAndScopeValid(r, u, v, fixedSrcKey, fixedTgtKey)) return packEdge(u, v);
        }
        for (int ui = 0; ui < uLen; ui++) {
            int u = uCands != null ? uCands[ui] : ui;
            if (r.config.getMaxOutDegree() != null && r.outDegree[u] >= r.config.getMaxOutDegree()) continue;
            for (int vi = 0; vi < vLen; vi++) {
                int v = vCands != null ? vCands[vi] : vi;
                if (isEdgeAndScopeValid(r, u, v, fixedSrcKey, fixedTgtKey)) return packEdge(u, v);
            }
        }
        return -1L;
    }

    private static long pickValidEdge(CompiledRule r, int srcSize, int tgtSize, RandomGenerator rng) {
        boolean acyclic = r.config.isEnforceAcyclic();
        int maxTries = Math.min(256, srcSize * tgtSize);
        for (int t = 0; t < maxTries; t++) {
            int u = acyclic ? rng.nextInt(Math.max(1, Math.min(srcSize, tgtSize - 1))) : rng.nextInt(srcSize);
            int vMin = acyclic ? u + 1 : 0;
            if (vMin >= tgtSize) continue;
            int v = (vMin == tgtSize - 1) ? vMin : rng.nextInt(vMin, tgtSize);
            if (isEdgeValid(r, u, v)) {
                return packEdge(u, v);
            }
        }
        int uLimit = acyclic ? Math.min(srcSize, tgtSize - 1) : srcSize;
        for (int u = 0; u < uLimit; u++) {
            if (r.config.getMaxOutDegree() != null && r.outDegree[u] >= r.config.getMaxOutDegree()) continue;
            int vStart = acyclic ? u + 1 : 0;
            for (int v = vStart; v < tgtSize; v++) {
                if (isEdgeValid(r, u, v)) {
                    return packEdge(u, v);
                }
            }
        }
        return -1L;
    }

    private static String resolveNonEmptyFixedKey(
            ScopedForeignKeyConfig cfg, Map<String, int[]> ordsByKey, IndexedRow rowValues, ParentContext parentCtx
    ) {
        if (cfg == null || ordsByKey == null) return null;
        String localRef = cfg.getLocalColumn();
        if (localRef == null || localRef.isBlank()) return null;
        String trimmed = localRef.trim();
        String lower = trimmed.toLowerCase(Locale.ROOT);
        Object val = (lower.startsWith("parent.") || lower.startsWith("fk."))
                ? (parentCtx != null ? parentCtx.resolvePath(trimmed) : null)
                : rowValues.getIgnoreCase(trimmed);
        if (val == null) return null;
        String key = ScopedForeignKeyIndex.normalizeKey(val);
        int[] ords = ordsByKey.get(key);
        return (ords != null && ords.length > 0) ? key : null;
    }

    private static String parseFkRefPath(String localColumn, ForeignKeyDef fk) {
        if (localColumn == null || fk == null) return null;
        String trimmed = localColumn.trim();
        if (!trimmed.toLowerCase(Locale.ROOT).startsWith("fk.")) return null;
        String rest = trimmed.substring(3);
        int dot = rest.indexOf('.');
        if (dot <= 0 || dot >= rest.length() - 1) return null;
        String fkKey = rest.substring(0, dot).trim();
        boolean match = fk.sourceColumns().stream().anyMatch(c -> c.equalsIgnoreCase(fkKey))
                || fk.targetTable().name().equalsIgnoreCase(fkKey)
                || fk.targetTable().sqlName().equalsIgnoreCase(fkKey)
                || fk.targetTable().qualifiedName().equalsIgnoreCase(fkKey);
        return match ? rest.substring(dot + 1).trim() : null;
    }

    private static String[] extractPoolKeys(
            ForeignKeyDef fk, List<Map<String, Object>> pool, String path,
            Map<TableId, TablePlan> plansById, Map<TableId, List<Map<String, Object>>> parentPools
    ) {
        String[] keys = new String[pool.size()];
        MultiHopPathResolver.CompiledMultiHopLookup lookup = null;
        if (path.indexOf('.') >= 0 && plansById != null && !plansById.isEmpty()) {
            TablePlan targetTp = plansById.get(fk.targetTable());
            MultiHopPathResolver.ParsedChain chain = MultiHopPathResolver.parseChain(targetTp, null, path, plansById);
            if (chain != null) {
                lookup = MultiHopPathResolver.compileChain(chain, parentPools);
            }
        }
        for (int i = 0; i < pool.size(); i++) {
            Map<String, Object> row = pool.get(i);
            Object val;
            if (lookup != null) {
                String cKey = MultiHopPathResolver.compositeKey(row, lookup.firstFk().sourceColumns());
                val = cKey != null ? lookup.valueByFirstTargetKey().get(cKey) : null;
            } else {
                val = CaseInsensitiveRowView.getCI(row, path);
            }
            if (val != null) {
                keys[i] = ScopedForeignKeyIndex.normalizeKey(val);
            }
        }
        return keys;
    }

    private static Map<String, int[]> groupOrdinalsByKey(String[] keysByOrd) {
        Map<String, List<Integer>> tmp = new HashMap<>();
        for (int i = 0; i < keysByOrd.length; i++) {
            if (keysByOrd[i] != null) {
                tmp.computeIfAbsent(keysByOrd[i], _ -> new ArrayList<>()).add(i);
            }
        }
        Map<String, int[]> out = HashMap.newHashMap(tmp.size());
        for (Map.Entry<String, List<Integer>> e : tmp.entrySet()) {
            List<Integer> list = e.getValue();
            int[] arr = new int[list.size()];
            for (int i = 0; i < list.size(); i++) arr[i] = list.get(i);
            out.put(e.getKey(), arr);
        }
        return out;
    }

    private static List<String> intersectKeys(Map<String, int[]> a, Map<String, int[]> b) {
        List<String> keys = new ArrayList<>();
        for (Map.Entry<String, int[]> e : a.entrySet()) {
            if (e.getValue().length > 0 && b.containsKey(e.getKey()) && b.get(e.getKey()).length > 0) {
                keys.add(e.getKey());
            }
        }
        return List.copyOf(keys);
    }

    private static void writeFkValue(TableExecutionContext.CompiledFkPlan fkPlan, int ord, IndexedRow rowValues) {
        if (ord < 0 || ord >= fkPlan.targetPool.size()) return;
        if (fkPlan.columnarPool != null) {
            for (int i = 0; i < fkPlan.srcColIndices.length; i++) {
                Object val = fkPlan.columnarPool.getValue(ord, fkPlan.columnarTargetIndices[i]);
                if (fkPlan.srcColIndices[i] >= 0) rowValues.putByIndex(fkPlan.srcColIndices[i], val);
                else rowValues.put(fkPlan.srcColNames[i], val);
            }
        } else {
            Map<String, Object> parent = fkPlan.targetPool.get(ord);
            for (int i = 0; i < fkPlan.srcColIndices.length; i++) {
                Object val = CaseInsensitiveRowView.getCI(parent, fkPlan.targetColNames[i]);
                if (fkPlan.srcColIndices[i] >= 0) rowValues.putByIndex(fkPlan.srcColIndices[i], val);
                else rowValues.put(fkPlan.srcColNames[i], val);
            }
        }
    }

    private static int findFkIndexForCol(TableExecutionContext.CompiledFkPlan[] plans, String colName) {
        for (int i = 0; i < plans.length; i++) {
            for (String src : plans[i].srcColNames) {
                if (src.equalsIgnoreCase(colName)) return i;
            }
        }
        return -1;
    }

    private static long packEdge(int u, int v) {
        return (((long) u) << 32) | (v & 0xFFFFFFFFL);
    }
}
