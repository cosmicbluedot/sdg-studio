package dev.sdg.core.generator;

import dev.sdg.core.config.*;
import dev.sdg.core.generator.InMemoryPreviewRunner.PreviewViolation;
import dev.sdg.core.planner.SubsetGraphPlanner;
import dev.sdg.core.planner.TablePlan;
import dev.sdg.core.schema.*;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Post-sink violation inspector over bounded raw typed preview rows captured in
 * {@link BoundedPreviewSink}, reconstructing {@link ParentContext} via FK lookup and
 * emitting exact {@code (table, rowIndex, column, fkParentTable, fkParentRowIndex)}
 * coordinates without touching {@link RowGenerationPipeline}'s hot path.
 */
final class PreviewViolationInspector {

    private static final int MAX_VIOLATIONS = 200;
    private static final Pattern ROW_COL_REF = Pattern.compile(
            "#row\\s*(?:\\[\\s*['\"]([^'\"]+)['\"]\\s*]|\\.([A-Za-z_][A-Za-z0-9_]*))");
    private static final Pattern PARENT_REF = Pattern.compile("#parents?\\b", Pattern.CASE_INSENSITIVE);

    private record FkLink(String parentTable, Integer parentRowIndex) {
        static final FkLink NONE = new FkLink(null, null);
    }

    private record RowContextInfo(ParentContext parentCtx, FkLink primaryFk, boolean missingTruncatedParent) {
        static final RowContextInfo EMPTY = new RowContextInfo(ParentContext.EMPTY, FkLink.NONE, false);
    }

    private PreviewViolationInspector() {}

    static List<PreviewViolation> inspect(SchemaModel enrichedSchema, ProjectConfig previewConfig,
                                          List<TablePlan> orderedPlans, BoundedPreviewSink sink) {
        if (orderedPlans == null || orderedPlans.isEmpty() || previewConfig == null) return List.of();
        Map<TableId, TablePlan> planById = new LinkedHashMap<>();
        for (TablePlan tp : orderedPlans) planById.put(tp.table().id(), tp);
        Map<TableId, List<RowContextInfo>> rowContexts = buildRowContexts(orderedPlans, previewConfig, sink);
        List<PreviewViolation> out = new ArrayList<>();
        for (TablePlan tp : orderedPlans) {
            if (out.size() >= MAX_VIOLATIONS) break;
            BoundedPreviewSink.TableBucket bucket = sink.bucketFor(tp.table().id());
            if (bucket == null || bucket.rawRows.isEmpty()) continue;
            List<RowContextInfo> ctxs = rowContexts.getOrDefault(tp.table().id(), List.of());
            inspectTableLevel(tp, previewConfig, bucket, ctxs, sink, out);
        }
        inspectProjectInvariants(enrichedSchema, previewConfig, planById, rowContexts, sink, out);
        inspectProjectAssertions(enrichedSchema, previewConfig, sink, out);
        return List.copyOf(out);
    }

    private static Map<TableId, List<RowContextInfo>> buildRowContexts(List<TablePlan> orderedPlans, ProjectConfig config, BoundedPreviewSink sink) {
        Map<TableId, List<RowContextInfo>> map = new LinkedHashMap<>();
        for (TablePlan tp : orderedPlans) {
            TableDef table = tp.table();
            BoundedPreviewSink.TableBucket bucket = sink.bucketFor(table.id());
            if (bucket == null || bucket.rawRows.isEmpty()) continue;
            String drivingPref = config.findTableConfig(table.id()).map(TableConfig::getParentTable).orElse(null);
            List<RowContextInfo> list = new ArrayList<>(bucket.rawRows.size());
            for (Map<String, Object> rawRow : bucket.rawRows) {
                ParentContext.Builder pcb = ParentContext.builder();
                FkLink primary = FkLink.NONE;
                boolean missingTruncated = false;
                for (ForeignKeyDef fk : table.foreignKeys()) {
                    if (fk.isSelfReference()) continue;
                    BoundedPreviewSink.TableBucket pBucket = sink.bucketFor(fk.targetTable());
                    if (pBucket == null || pBucket.rawRows.isEmpty()) {
                        if (pBucket != null && pBucket.totalGenerated > 0) missingTruncated = true;
                        continue;
                    }
                    int pIdx = findMatchingParentIndex(rawRow, fk, pBucket.rawRows);
                    if (pIdx < 0) {
                        if (pBucket.totalGenerated > pBucket.rawRows.size()) missingTruncated = true;
                        continue;
                    }
                    Map<String, Object> pRow = pBucket.rawRows.get(pIdx);
                    pcb.registerFkParent(fk, pRow);
                    boolean preferred = drivingPref != null && (fk.targetTable().qualifiedName().equalsIgnoreCase(drivingPref)
                            || fk.targetTable().sqlName().equalsIgnoreCase(drivingPref)
                            || fk.targetTable().name().equalsIgnoreCase(drivingPref));
                    if (preferred) {
                        pcb.drivingParent(pRow);
                        primary = new FkLink(fk.targetTable().qualifiedName(), pIdx);
                    } else if (primary.parentTable() == null) {
                        primary = new FkLink(fk.targetTable().qualifiedName(), pIdx);
                    }
                }
                list.add(new RowContextInfo(pcb.build(), primary, missingTruncated));
            }
            map.put(table.id(), list);
        }
        return map;
    }

    private static void inspectTableLevel(TablePlan tp, ProjectConfig config, BoundedPreviewSink.TableBucket bucket,
                                          List<RowContextInfo> ctxs, BoundedPreviewSink sink, List<PreviewViolation> out) {
        TableDef table = tp.table();
        String tblName = table.id().qualifiedName();
        for (ForeignKeyDef fk : tp.activeForeignKeys()) {
            BoundedPreviewSink.TableBucket pBucket = sink.bucketFor(fk.targetTable());
            if (pBucket == null || pBucket.totalGenerated > pBucket.rawRows.size()) continue;
            String col = fk.sourceColumns().isEmpty() ? null : fk.sourceColumns().getFirst();
            for (int r = 0; r < bucket.rawRows.size() && out.size() < MAX_VIOLATIONS; r++) {
                List<Object> fkTuple = InvariantEvaluator.extractTuple(bucket.rawRows.get(r), fk.sourceColumns());
                if (fkTuple.stream().noneMatch(Objects::isNull) && findMatchingParentIndex(bucket.rawRows.get(r), fk, pBucket.rawRows) < 0) {
                    emit(out, tblName, r, col, fk.name(), "FOREIGN_KEY", "Foreign key " + fk.name() + " references missing parent in " + fk.targetTable().qualifiedName(), new FkLink(fk.targetTable().qualifiedName(), null));
                }
            }
        }
        if (!table.checkConstraints().isEmpty()) {
            for (int r = 0; r < bucket.rawRows.size() && out.size() < MAX_VIOLATIONS; r++) {
                Map<String, Object> row = bucket.rawRows.get(r);
                FkLink fk = ctxAt(ctxs, r).primaryFk();
                for (CheckConstraintDef ck : table.checkConstraints()) {
                    if (!checkSatisfied(ck, row)) emit(out, tblName, r, ck.columnName(), ck.name(), "CHECK_CONSTRAINT", "Row violated CHECK constraint: " + ck.expression(), fk);
                }
            }
        }
        TableConfig tc = config.findTableConfig(table.id()).orElse(null);
        if (tc == null) return;
        for (RowInvariantConfig ri : tc.getRowInvariants()) {
            if (ri.getExpression() == null || ri.getExpression().isBlank()) continue;
            String col = extractFirstColumn(table, ri.getExpression());
            String ruleId = (ri.getName() != null && !ri.getName().isBlank()) ? ri.getName() : ri.getExpression();
            for (int r = 0; r < bucket.rawRows.size() && out.size() < MAX_VIOLATIONS; r++) {
                RowContextInfo ctx = ctxAt(ctxs, r);
                if (canEvaluateExpr(ri.getExpression(), ctx)
                        && !SpelExpressionEvaluator.SHARED.evaluateBoolean(ri.getExpression(), bucket.rawRows.get(r), ctx.parentCtx())) {
                    emit(out, tblName, r, col, ruleId, "ROW_INVARIANT", "Row violated rowInvariant '" + ruleId + "' (" + ri.getExpression() + ")", ctx.primaryFk());
                }
            }
        }
    }

    private static boolean checkSatisfied(CheckConstraintDef ck, Map<String, Object> row) {
        if (ck.columnName() == null) return true;
        Object val = CaseInsensitiveRowView.getCI(row, ck.columnName());
        if (val == null) return true;
        if (ck.hasAllowedValues() && !ck.allowedValues().contains(val.toString())) return false;
        if (ck.hasNumericRange()) {
            BigDecimal bd = InvariantEvaluator.toBigDecimal(val);
            if (bd != null && ((ck.minValue() != null && bd.compareTo(ck.minValue()) < 0)
                    || (ck.maxValue() != null && bd.compareTo(ck.maxValue()) > 0))) return false;
        }
        if (ck.hasColumnComparison()) {
            Object rhs = CaseInsensitiveRowView.getCI(row, ck.comparedColumn());
            if (rhs != null) {
                int cmp = InvariantEvaluator.compareFlexible(val, rhs);
                return switch (ck.comparisonOp()) {
                    case ">=" -> cmp >= 0; case "<=" -> cmp <= 0; case ">" -> cmp > 0;
                    case "<" -> cmp < 0; case "=", "==" -> cmp == 0; case "!=", "<>" -> cmp != 0;
                    default -> true;
                };
            }
        }
        return true;
    }

    private static void inspectProjectInvariants(SchemaModel schema, ProjectConfig config, Map<TableId, TablePlan> planById,
                                                 Map<TableId, List<RowContextInfo>> rowContexts, BoundedPreviewSink sink, List<PreviewViolation> out) {
        for (BusinessInvariantConfig inv : config.getInvariants()) {
            if (out.size() >= MAX_VIOLATIONS) break;
            TableDef primary = SubsetGraphPlanner.findTable(schema.allTables(), inv.getTable());
            if (primary == null) continue;
            BoundedPreviewSink.TableBucket bucket = sink.bucketFor(primary.id());
            if (bucket == null || bucket.rawRows.isEmpty()) continue;
            List<RowContextInfo> ctxs = rowContexts.getOrDefault(primary.id(), List.of());
            String ruleId = InvariantEvaluator.labelOf(inv);
            TablePlan tp = planById.get(primary.id());
            switch (inv.getType()) {
                case ROW_PREDICATE, LOGICAL_UNIQUE, EXCLUSIVE_GROUP ->
                        inspectSingleTableInv(primary, inv, ruleId, bucket, ctxs, out);
                case PARENT_CHILD_CARDINALITY -> inspectParentChildCardInv(schema, inv, ruleId, primary, bucket, sink, out);
                case SIBLING_SUM -> inspectSiblingSumInv(tp, inv, ruleId, bucket, ctxs, sink, out);
                case LIFECYCLE_ORDER -> inspectLifecycleInv(tp, inv, ruleId, bucket, ctxs, out);
                case STATE_MACHINE -> inspectStateMachineInv(tp, config, inv, ruleId, bucket, ctxs, out);
                case SCOPED_FK -> inspectScopedFkInv(tp, inv, ruleId, bucket, ctxs, out);
                case NON_OVERLAPPING_RANGE -> inspectNonOverlappingInv(tp, inv, ruleId, bucket, ctxs, out);
            }
        }
    }

    private static void inspectSingleTableInv(TableDef table, BusinessInvariantConfig inv, String ruleId,
                                              BoundedPreviewSink.TableBucket bucket, List<RowContextInfo> ctxs, List<PreviewViolation> out) {
        String tbl = table.id().qualifiedName();
        Set<List<Object>> seen = inv.getType() == BusinessInvariantConfig.InvariantType.LOGICAL_UNIQUE ? new HashSet<>() : null;
        boolean reqXor = inv.getRequired() == null || inv.getRequired();
        String firstCol = inv.getColumns().isEmpty() ? null : resolveCol(table, inv.getColumns().getFirst());
        String exprCol = extractFirstColumn(table, inv.getExpression());
        for (int r = 0; r < bucket.rawRows.size() && out.size() < MAX_VIOLATIONS; r++) {
            Map<String, Object> row = bucket.rawRows.get(r);
            RowContextInfo ctx = ctxAt(ctxs, r);
            if ((ctx.missingTruncatedParent() && referencesParent(inv.getWhen()))
                    || !whenMatches(inv.getWhen(), row, ctx.parentCtx())) continue;
            switch (inv.getType()) {
                case ROW_PREDICATE -> {
                    if (canEvaluateExpr(inv.getExpression(), ctx)
                            && !SpelExpressionEvaluator.SHARED.evaluateBoolean(inv.getExpression(), row, ctx.parentCtx()))
                        emit(out, tbl, r, exprCol, ruleId, "INVARIANT", "Failed invariant '" + ruleId + "': " + inv.getExpression(), ctx.primaryFk());
                }
                case LOGICAL_UNIQUE -> {
                    if (!inv.getColumns().isEmpty() && !seen.add(InvariantEvaluator.extractTuple(row, inv.getColumns())))
                        emit(out, tbl, r, firstCol, ruleId, "INVARIANT", "Duplicate key on " + inv.getColumns(), ctx.primaryFk());
                }
                case EXCLUSIVE_GROUP -> {
                    if (inv.getColumns().isEmpty()) break;
                    int nonNull = 0;
                    for (String c : inv.getColumns()) if (CaseInsensitiveRowView.getCI(row, c) != null) nonNull++;
                    if (reqXor ? (nonNull != 1) : (nonNull > 1))
                        emit(out, tbl, r, firstCol, ruleId, "INVARIANT", "Exclusive group " + inv.getColumns() + " had " + nonNull + " non-null values", ctx.primaryFk());
                }
                default -> {}
            }
        }
    }

    private static void inspectParentChildCardInv(SchemaModel schema, BusinessInvariantConfig inv, String ruleId, TableDef parent,
                                                  BoundedPreviewSink.TableBucket pBucket, BoundedPreviewSink sink, List<PreviewViolation> out) {
        TableDef child = SubsetGraphPlanner.findTable(schema.allTables(), inv.getChildTable());
        if (child == null) return;
        ForeignKeyDef fk = child.foreignKeys().stream().filter(f -> f.targetTable().equals(parent.id())).findFirst().orElse(null);
        BoundedPreviewSink.TableBucket cBucket = sink.bucketFor(child.id());
        if (fk == null || cBucket == null) return;
        boolean truncated = cBucket.totalGenerated > cBucket.rawRows.size();
        String col = fk.targetColumns().isEmpty() ? null : fk.targetColumns().getFirst();
        for (int r = 0; r < pBucket.rawRows.size() && out.size() < MAX_VIOLATIONS; r++) {
            Map<String, Object> pRow = pBucket.rawRows.get(r);
            if (!whenMatches(inv.getWhen(), pRow, ParentContext.EMPTY)) continue;
            List<Object> pk = InvariantEvaluator.extractTuple(pRow, fk.targetColumns());
            int cnt = 0;
            for (Map<String, Object> cRow : cBucket.rawRows) if (tuplesEqual(pk, InvariantEvaluator.extractTuple(cRow, fk.sourceColumns()))) cnt++;
            if ((inv.getMaxCount() != null && cnt > inv.getMaxCount()) || (!truncated && inv.getMinCount() != null && cnt < inv.getMinCount())) {
                emit(out, parent.id().qualifiedName(), r, col, ruleId, "INVARIANT", "Parent had " + cnt + " child row(s) in " + child.id().qualifiedName(), FkLink.NONE);
            }
        }
    }

    private static void inspectSiblingSumInv(TablePlan childTp, BusinessInvariantConfig inv, String ruleId,
                                             BoundedPreviewSink.TableBucket bucket, List<RowContextInfo> ctxs, BoundedPreviewSink sink, List<PreviewViolation> out) {
        if (childTp == null || childTp.activeForeignKeys().isEmpty() || bucket.totalGenerated > bucket.rawRows.size()) return;
        ForeignKeyDef fk = pickFk(childTp, inv.getFkColumns());
        if (fk == null) return;
        Map<List<Object>, List<Integer>> byGroup = new LinkedHashMap<>();
        for (int r = 0; r < bucket.rawRows.size(); r++) {
            if (whenMatches(inv.getWhen(), bucket.rawRows.get(r), ctxAt(ctxs, r).parentCtx())) {
                byGroup.computeIfAbsent(InvariantEvaluator.extractTuple(bucket.rawRows.get(r), fk.sourceColumns()), _ -> new ArrayList<>()).add(r);
            }
        }
        BoundedPreviewSink.TableBucket pBucket = sink.bucketFor(fk.targetTable());
        BigDecimal tol = inv.getTolerance() != null ? inv.getTolerance().abs() : new BigDecimal("0.0001");
        for (Map.Entry<List<Object>, List<Integer>> e : byGroup.entrySet()) {
            if (out.size() >= MAX_VIOLATIONS) break;
            BigDecimal sum = BigDecimal.ZERO;
            for (int r : e.getValue()) {
                BigDecimal v = InvariantEvaluator.toBigDecimal(CaseInsensitiveRowView.getCI(bucket.rawRows.get(r), inv.getSumColumn()));
                if (v != null) sum = sum.add(v);
            }
            BigDecimal expected = inv.getExpectedTotal();
            if (pBucket != null && inv.getExpectedTotalExpression() != null && !inv.getExpectedTotalExpression().isBlank()) {
                for (Map<String, Object> pRow : pBucket.rawRows) {
                    if (tuplesEqual(e.getKey(), InvariantEvaluator.extractTuple(pRow, fk.targetColumns()))) {
                        expected = InvariantEvaluator.toBigDecimal(SpelExpressionEvaluator.SHARED.evaluate(
                                inv.getExpectedTotalExpression(), pRow, ParentContext.ofDrivingParent(pRow)));
                        break;
                    }
                }
            }
            if (expected != null && sum.subtract(expected).abs().compareTo(tol) > 0) {
                int firstRow = e.getValue().getFirst();
                emit(out, childTp.table().id().qualifiedName(), firstRow, resolveCol(childTp.table(), inv.getSumColumn()),
                        ruleId, "INVARIANT", "Sibling sum " + sum + " != expected " + expected, ctxAt(ctxs, firstRow).primaryFk());
            }
        }
    }

    private static void inspectLifecycleInv(TablePlan childTp, BusinessInvariantConfig inv, String ruleId,
                                            BoundedPreviewSink.TableBucket bucket, List<RowContextInfo> ctxs, List<PreviewViolation> out) {
        if (childTp == null || childTp.activeForeignKeys().isEmpty() || bucket.totalGenerated > bucket.rawRows.size()) return;
        ForeignKeyDef fk = pickFk(childTp, inv.getFkColumns());
        if (fk == null) return;
        String tbl = childTp.table().id().qualifiedName();
        for (List<Integer> idxs : groupRowsByFk(bucket.rawRows, fk).values()) {
            sortGroup(idxs, bucket.rawRows, inv.getOrderByColumn());
            checkExprEdge(childTp.table(), tbl, idxs.getFirst(), inv.getFirstMatchExpression(), "First", ruleId, bucket, ctxs, out);
            checkExprEdge(childTp.table(), tbl, idxs.getLast(), inv.getLastMatchExpression(), "Last", ruleId, bucket, ctxs, out);
            checkMonotonicDate(childTp.table(), inv.getMonotonicDateColumn(), ruleId, idxs, bucket.rawRows, ctxs, out);
        }
    }

    private static void inspectStateMachineInv(TablePlan childTp, ProjectConfig config, BusinessInvariantConfig inv, String ruleId,
                                               BoundedPreviewSink.TableBucket bucket, List<RowContextInfo> ctxs, List<PreviewViolation> out) {
        if (childTp == null || childTp.activeForeignKeys().isEmpty() || bucket.totalGenerated > bucket.rawRows.size()) return;
        ForeignKeyDef fk = pickFk(childTp, inv.getFkColumns());
        StateMachineConfig sm = config.findTableConfig(childTp.table().id()).map(TableConfig::getStateMachine).orElse(null);
        String stateCol = firstNonBlank(inv.getStateColumn(), sm != null ? sm.getStateColumn() : null);
        if (fk == null || stateCol == null) return;
        String orderCol = firstNonBlank(inv.getOrderByColumn(), sm != null ? sm.getSequenceColumn() : null);
        String dateCol = firstNonBlank(inv.getMonotonicDateColumn(), sm != null ? sm.getDateColumn() : null);
        String init = firstNonBlank(inv.getInitialState(), sm != null ? sm.getInitialState() : null);
        Map<String, Set<String>> allowed = buildAllowedTransitions(inv, sm);
        Set<String> terminals = new HashSet<>();
        for (String t : inv.getTerminalStates()) if (t != null && !t.isBlank()) terminals.add(t.trim().toUpperCase(Locale.ROOT));
        String tbl = childTp.table().id().qualifiedName(), col = resolveCol(childTp.table(), stateCol);
        for (List<Integer> idxs : groupRowsByFk(bucket.rawRows, fk).values()) {
            sortGroup(idxs, bucket.rawRows, orderCol);
            int r0 = idxs.getFirst();
            String s0 = strVal(bucket.rawRows.get(r0), stateCol);
            if (init != null && !s0.equalsIgnoreCase(init)) {
                emit(out, tbl, r0, col, ruleId, "INVARIANT", "Started in '" + s0 + "' instead of '" + init + "'", ctxAt(ctxs, r0).primaryFk());
            }
            for (int i = 1; i < idxs.size() && !allowed.isEmpty(); i++) {
                String prev = strVal(bucket.rawRows.get(idxs.get(i - 1)), stateCol);
                String cur = strVal(bucket.rawRows.get(idxs.get(i)), stateCol);
                if (!allowed.getOrDefault(prev.toUpperCase(Locale.ROOT), Set.of()).contains(cur.toUpperCase(Locale.ROOT))) {
                    int rCur = idxs.get(i);
                    emit(out, tbl, rCur, col, ruleId, "INVARIANT", "Illegal transition " + prev + " -> " + cur, ctxAt(ctxs, rCur).primaryFk());
                }
            }
            checkMonotonicDate(childTp.table(), dateCol, ruleId, idxs, bucket.rawRows, ctxs, out);
            if (!terminals.isEmpty()) {
                int rLast = idxs.getLast();
                String sLast = strVal(bucket.rawRows.get(rLast), stateCol);
                if (!terminals.contains(sLast.toUpperCase(Locale.ROOT))) {
                    emit(out, tbl, rLast, col, ruleId, "INVARIANT", "Ended in non-terminal state '" + sLast + "'", ctxAt(ctxs, rLast).primaryFk());
                }
            }
        }
    }

    private static void inspectScopedFkInv(TablePlan childTp, BusinessInvariantConfig inv, String ruleId,
                                           BoundedPreviewSink.TableBucket bucket, List<RowContextInfo> ctxs, List<PreviewViolation> out) {
        if (childTp == null || childTp.activeForeignKeys().isEmpty()) return;
        ForeignKeyDef fk = pickFk(childTp, inv.getFkColumns());
        if (fk == null || fk.sourceColumns().isEmpty()) return;
        String col = resolveCol(childTp.table(), inv.getLocalColumn());
        for (int r = 0; r < bucket.rawRows.size() && out.size() < MAX_VIOLATIONS; r++) {
            Map<String, Object> row = bucket.rawRows.get(r);
            RowContextInfo ctx = ctxAt(ctxs, r);
            if (!whenMatches(inv.getWhen(), row, ctx.parentCtx()) || fk.sourceColumns().stream().allMatch(c -> CaseInsensitiveRowView.getCI(row, c) == null)) continue;
            Map<String, Object> pRow = ctx.parentCtx().fkParentRow(fk.sourceColumns().getFirst());
            if (pRow == null) continue;
            Object lv = CaseInsensitiveRowView.getCI(row, inv.getLocalColumn()), pv = CaseInsensitiveRowView.getCI(pRow, inv.getMatchColumn());
            if (lv == null || pv == null || !ScopedForeignKeyIndex.normalizeKey(lv).equals(ScopedForeignKeyIndex.normalizeKey(pv))) {
                emit(out, childTp.table().id().qualifiedName(), r, col, ruleId, "INVARIANT",
                        inv.getLocalColumn() + "=" + lv + " != " + fk.targetTable().name() + "." + inv.getMatchColumn() + "=" + pv, ctx.primaryFk());
            }
        }
    }

    private static void inspectNonOverlappingInv(TablePlan tp, BusinessInvariantConfig inv, String ruleId,
                                                 BoundedPreviewSink.TableBucket bucket, List<RowContextInfo> ctxs, List<PreviewViolation> out) {
        if (tp == null) return;
        List<String> partCols = !inv.getColumns().isEmpty() ? inv.getColumns() : inv.getFkColumns();
        int maxConc = inv.getMaxConcurrent() != null ? Math.max(1, inv.getMaxConcurrent()) : 1;
        record IntervalRow(int rowIdx, LocalDate start, LocalDate end) {}
        Map<List<Object>, List<IntervalRow>> byPart = new LinkedHashMap<>();
        String startCol = resolveCol(tp.table(), inv.getStartColumn()), endCol = resolveCol(tp.table(), inv.getEndColumn());
        String tbl = tp.table().id().qualifiedName();
        for (int r = 0; r < bucket.rawRows.size() && out.size() < MAX_VIOLATIONS; r++) {
            Map<String, Object> row = bucket.rawRows.get(r);
            RowContextInfo ctx = ctxAt(ctxs, r);
            if (!whenMatches(inv.getWhen(), row, ctx.parentCtx())) continue;
            LocalDate s = RowAssignmentPlanner.toLocalDate(CaseInsensitiveRowView.getCI(row, inv.getStartColumn()));
            LocalDate e = RowAssignmentPlanner.toLocalDate(CaseInsensitiveRowView.getCI(row, inv.getEndColumn()));
            if (s == null || e == null) continue;
            if (e.isBefore(s)) {
                emit(out, tbl, r, endCol, ruleId, "INVARIANT", inv.getEndColumn() + " < " + inv.getStartColumn(), ctx.primaryFk());
                continue;
            }
            List<Object> key = partCols.isEmpty() ? List.of("__GLOBAL__") : InvariantEvaluator.extractTuple(row, partCols);
            byPart.computeIfAbsent(key, _ -> new ArrayList<>()).add(new IntervalRow(r, s, e));
        }
        for (List<IntervalRow> ivs : byPart.values()) {
            ivs.sort(Comparator.comparing(IntervalRow::start).thenComparing(IntervalRow::end));
            PriorityQueue<LocalDate> active = new PriorityQueue<>();
            for (IntervalRow iv : ivs) {
                while (!active.isEmpty() && active.peek().isBefore(iv.start())) active.poll();
                active.offer(iv.end());
                if (active.size() > maxConc) {
                    emit(out, tbl, iv.rowIdx(), startCol, ruleId, "INVARIANT",
                            "Overlapping interval [" + iv.start() + ".." + iv.end() + "] (" + active.size() + " > " + maxConc + ")",
                            ctxAt(ctxs, iv.rowIdx()).primaryFk());
                }
            }
        }
    }

    private static void inspectProjectAssertions(SchemaModel schema, ProjectConfig config, BoundedPreviewSink sink, List<PreviewViolation> out) {
        for (ProjectConfig.AssertionConfig a : config.getAssertions()) {
            if (out.size() >= MAX_VIOLATIONS) break;
            TableDef table = SubsetGraphPlanner.findTable(schema.allTables(), a.getTable());
            if (table == null) continue;
            BoundedPreviewSink.TableBucket bucket = sink.bucketFor(table.id());
            if (bucket == null) continue;
            String tbl = table.id().qualifiedName(), label = (a.getName() != null && !a.getName().isBlank()) ? a.getName() : "Assertion on " + tbl;
            String col = a.getColumn() != null ? resolveCol(table, a.getColumn()) : null;
            if (a.getMinRows() != null && bucket.totalGenerated < a.getMinRows()) emit(out, tbl, 0, col, label, "ASSERTION", "rows=" + bucket.totalGenerated + " < minRows=" + a.getMinRows(), FkLink.NONE);
            if (a.getMaxRows() != null && bucket.totalGenerated > a.getMaxRows()) emit(out, tbl, 0, col, label, "ASSERTION", "rows=" + bucket.totalGenerated + " > maxRows=" + a.getMaxRows(), FkLink.NONE);
            if (col != null && !bucket.rawRows.isEmpty()) {
                int nulls = 0, firstNullRow = -1;
                Set<Object> distinct = new HashSet<>();
                for (int r = 0; r < bucket.rawRows.size(); r++) {
                    Object v = CaseInsensitiveRowView.getCI(bucket.rawRows.get(r), col);
                    if (v == null) { nulls++; if (firstNullRow < 0) firstNullRow = r; } else distinct.add(v);
                }
                double nullRate = nulls / (double) bucket.rawRows.size();
                if (a.getMaxNullRate() != null && nullRate > a.getMaxNullRate()) emit(out, tbl, Math.max(0, firstNullRow), col, label, "ASSERTION", col + " nullRate=" + nullRate + " > maxNullRate=" + a.getMaxNullRate(), FkLink.NONE);
                if (a.getMinDistinct() != null && bucket.totalGenerated == bucket.rawRows.size() && distinct.size() < a.getMinDistinct()) emit(out, tbl, 0, col, label, "ASSERTION", col + " distinct=" + distinct.size() + " < minDistinct=" + a.getMinDistinct(), FkLink.NONE);
            }
        }
    }

    private static void checkExprEdge(TableDef table, String tbl, int rowIdx, String expr, String edge, String ruleId,
                                      BoundedPreviewSink.TableBucket bucket, List<RowContextInfo> ctxs, List<PreviewViolation> out) {
        if (expr == null || expr.isBlank()) return;
        RowContextInfo ctx = ctxAt(ctxs, rowIdx);
        if (canEvaluateExpr(expr, ctx) && !SpelExpressionEvaluator.SHARED.evaluateBoolean(expr, bucket.rawRows.get(rowIdx), ctx.parentCtx())) {
            emit(out, tbl, rowIdx, extractFirstColumn(table, expr), ruleId, "INVARIANT", edge + " lifecycle event failed '" + expr + "'", ctx.primaryFk());
        }
    }

    private static void checkMonotonicDate(TableDef table, String dateCol, String ruleId, List<Integer> idxs,
                                           List<Map<String, Object>> rawRows, List<RowContextInfo> ctxs, List<PreviewViolation> out) {
        if (dateCol == null || dateCol.isBlank()) return;
        String resolved = resolveCol(table, dateCol);
        Object prevDate = null;
        for (int r : idxs) {
            Object d = CaseInsensitiveRowView.getCI(rawRows.get(r), dateCol);
            if (prevDate != null && d != null && InvariantEvaluator.compareFlexible(d, prevDate) < 0) {
                emit(out, table.id().qualifiedName(), r, resolved, ruleId, "INVARIANT",
                        "Non-monotonic " + dateCol + " (" + d + " < " + prevDate + ")", ctxAt(ctxs, r).primaryFk());
                break;
            }
            if (d != null) prevDate = d;
        }
    }

    private static int findMatchingParentIndex(Map<String, Object> childRow, ForeignKeyDef fk, List<Map<String, Object>> parentRows) {
        List<Object> fkTuple = InvariantEvaluator.extractTuple(childRow, fk.sourceColumns());
        if (fkTuple.stream().allMatch(Objects::isNull)) return -1;
        for (int i = 0; i < parentRows.size(); i++) {
            if (tuplesEqual(fkTuple, InvariantEvaluator.extractTuple(parentRows.get(i), fk.targetColumns()))) return i;
        }
        return -1;
    }

    private static void emit(List<PreviewViolation> out, String table, int rowIdx, String col,
                             String ruleId, String ruleKind, String msg, FkLink fk) {
        if (out.size() < MAX_VIOLATIONS) {
            out.add(new PreviewViolation(table, rowIdx, col, ruleId, ruleKind, msg, fk.parentTable(), fk.parentRowIndex()));
        }
    }

    private static RowContextInfo ctxAt(List<RowContextInfo> ctxs, int rowIdx) {
        return rowIdx < ctxs.size() ? ctxs.get(rowIdx) : RowContextInfo.EMPTY;
    }

    private static boolean whenMatches(String when, Map<String, Object> row, ParentContext parentCtx) {
        return when == null || when.isBlank() || SpelExpressionEvaluator.SHARED.evaluateBoolean(when, row, parentCtx);
    }

    private static boolean canEvaluateExpr(String expr, RowContextInfo ctx) {
        return !(ctx.missingTruncatedParent() && referencesParent(expr));
    }

    private static boolean referencesParent(String expr) {
        return expr != null && PARENT_REF.matcher(expr).find();
    }

    private static Map<List<Object>, List<Integer>> groupRowsByFk(List<Map<String, Object>> rawRows, ForeignKeyDef fk) {
        Map<List<Object>, List<Integer>> groups = new LinkedHashMap<>();
        for (int r = 0; r < rawRows.size(); r++) {
            groups.computeIfAbsent(InvariantEvaluator.extractTuple(rawRows.get(r), fk.sourceColumns()), _ -> new ArrayList<>()).add(r);
        }
        return groups;
    }

    private static void sortGroup(List<Integer> idxs, List<Map<String, Object>> rawRows, String orderCol) {
        if (orderCol == null || orderCol.isBlank()) return;
        idxs.sort((a, b) -> {
            Object va = CaseInsensitiveRowView.getCI(rawRows.get(a), orderCol);
            Object vb = CaseInsensitiveRowView.getCI(rawRows.get(b), orderCol);
            if (va != null && vb != null) {
                int cmp = InvariantEvaluator.compareFlexible(va, vb);
                if (cmp != 0) return cmp;
            }
            return Integer.compare(a, b);
        });
    }

    private static Map<String, Set<String>> buildAllowedTransitions(BusinessInvariantConfig inv, StateMachineConfig sm) {
        Map<String, Set<String>> allowed = new HashMap<>();
        if (!inv.getAllowedTransitions().isEmpty()) {
            inv.getAllowedTransitions().forEach((from, list) -> {
                Set<String> targets = new HashSet<>();
                if (list != null) for (String to : list) if (to != null && !to.isBlank()) targets.add(to.trim().toUpperCase(Locale.ROOT));
                allowed.put(from.trim().toUpperCase(Locale.ROOT), targets);
            });
        } else if (sm != null) {
            for (StateMachineConfig.StateConfig st : sm.getStates()) {
                if (st.getName() == null || st.getName().isBlank()) continue;
                Set<String> targets = new HashSet<>();
                for (StateMachineConfig.TransitionConfig tr : st.getTransitions()) {
                    if (tr.getTo() != null && !tr.getTo().isBlank()) targets.add(tr.getTo().trim().toUpperCase(Locale.ROOT));
                }
                allowed.put(st.getName().trim().toUpperCase(Locale.ROOT), targets);
            }
        }
        return allowed;
    }

    private static ForeignKeyDef pickFk(TablePlan tp, List<String> fkCols) {
        if (fkCols != null && !fkCols.isEmpty()) {
            for (ForeignKeyDef fk : tp.activeForeignKeys()) {
                if (fk.sourceColumns().size() == fkCols.size()) {
                    boolean match = true;
                    for (int i = 0; i < fkCols.size(); i++) if (!fk.sourceColumns().get(i).equalsIgnoreCase(fkCols.get(i))) { match = false; break; }
                    if (match) return fk;
                }
            }
        }
        return tp.activeForeignKeys().isEmpty() ? null : tp.activeForeignKeys().getFirst();
    }

    private static String extractFirstColumn(TableDef table, String expr) {
        if (expr == null || expr.isBlank()) return null;
        Matcher m = ROW_COL_REF.matcher(expr);
        return m.find() ? resolveCol(table, m.group(1) != null ? m.group(1) : m.group(2)) : null;
    }

    private static String resolveCol(TableDef table, String name) { return name == null ? null : table.findColumn(name).map(ColumnDef::name).orElse(name); }
    private static String strVal(Map<String, Object> row, String col) { Object raw = CaseInsensitiveRowView.getCI(row, col); return raw != null ? raw.toString().trim() : ""; }
    private static String firstNonBlank(String a, String b) { return (a != null && !a.isBlank()) ? a : ((b != null && !b.isBlank()) ? b : null); }

    private static boolean tuplesEqual(List<Object> a, List<Object> b) {
        if (a.size() != b.size()) return false;
        for (int i = 0; i < a.size(); i++) {
            Object va = a.get(i), vb = b.get(i);
            if (va != vb && (va == null || vb == null || (!Objects.equals(va, vb) && InvariantEvaluator.compareFlexible(va, vb) != 0))) return false;
        }
        return true;
    }
}
