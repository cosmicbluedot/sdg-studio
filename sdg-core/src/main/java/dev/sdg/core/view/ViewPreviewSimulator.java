package dev.sdg.core.view;

import dev.sdg.core.config.*;
import dev.sdg.core.generator.*;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.view.ViewSynthesisModels.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.*;
import java.util.concurrent.TimeUnit;

/**
 * Bounded in-memory view execution previewer for {@link ViewConstraintCompiler}.
 * Runs {@link SyntheticDataGenerator} with a 4-second cooperative timeout, executes extracted
 * join edges and {@link PredicateStatus#ENFORCED} predicates in pure Java, and projects output aliases.
 */
final class ViewPreviewSimulator {

    private static final Logger log = LoggerFactory.getLogger(ViewPreviewSimulator.class);
    private static final int MAX_ROWS_PER_TABLE = 500;
    private static final int MAX_TUPLES = 2_000;
    private static final long PREVIEW_TIMEOUT_SECONDS = 4L;

    record SimulationResult(
            List<String> previewColumns,
            List<Map<String, Object>> previewViewRows,
            int matchedRows,
            int evaluatedRows,
            Map<String, List<Map<String, Object>>> previewBaseTableRows
    ) {}

    private ViewPreviewSimulator() {}

    static SimulationResult simulate(
            ViewAnalysis analysis,
            SchemaModel schema,
            ProjectConfig compiledConfig,
            List<String> baseTables,
            ViewSynthesisOptions options,
            List<String> validationIssues,
            ProjectConfigLoader configLoader
    ) {
        List<String> previewColumns = resolvePreviewColumns(analysis);
        if (baseTables.isEmpty() || !validationIssues.isEmpty()) {
            return new SimulationResult(previewColumns, List.of(), 0, 0, Map.of());
        }

        ProjectConfig previewCfg = buildPreviewConfig(compiledConfig, baseTables, options, configLoader);
        BoundedRowSink sink = new BoundedRowSink(MAX_ROWS_PER_TABLE);
        long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(PREVIEW_TIMEOUT_SECONDS);
        SyntheticDataGenerator generator = new SyntheticDataGenerator();
        try {
            generator.generate(schema, previewCfg, sink, null, ExistingKeyProvider.EMPTY,
                    () -> System.nanoTime() > deadlineNanos);
        } catch (RunCancelledException | IOException ex) {
            log.debug("View preview simulation stopped early: {}", ex.getMessage());
        }

        Map<String, List<Map<String, Object>>> captured = sink.rowsByTable;
        Map<String, List<Map<String, Object>>> baseSamples = new LinkedHashMap<>();
        int maxPreview = options.previewRows();
        for (String tableName : baseTables) {
            List<Map<String, Object>> rows = captured.getOrDefault(tableName, List.of());
            baseSamples.put(tableName, rows.size() <= maxPreview ? List.copyOf(rows) : List.copyOf(rows.subList(0, maxPreview)));
        }

        List<Map<String, Map<String, Object>>> joined = executeJoins(baseTables, analysis.joins(), captured);
        int evaluatedRows = joined.size();
        LocalDate refDate = ViewSqlLiterals.resolveReferenceDate(compiledConfig);

        List<Map<String, Map<String, Object>>> matching = new ArrayList<>();
        for (Map<String, Map<String, Object>> tuple : joined) {
            if (matchesEnforcedPredicates(tuple, analysis.predicates(), refDate)) {
                matching.add(tuple);
            }
        }

        if (!analysis.groupByColumns().isEmpty()) {
            List<Map<String, Object>> groupedRows = executeGrouping(
                    matching, analysis.groupByColumns(), analysis.predicates(), analysis.projections());
            int matchedCount = groupedRows.size();
            List<Map<String, Object>> capped = groupedRows.size() <= maxPreview
                    ? groupedRows : groupedRows.subList(0, maxPreview);
            return new SimulationResult(previewColumns, capped, matchedCount, evaluatedRows, baseSamples);
        }

        int matchedCount = matching.size();
        List<Map<String, Object>> projected = new ArrayList<>(Math.min(matchedCount, maxPreview));
        for (int i = 0; i < matching.size() && projected.size() < maxPreview; i++) {
            projected.add(projectTuple(matching.get(i), analysis.projections(), previewColumns));
        }
        return new SimulationResult(previewColumns, projected, matchedCount, evaluatedRows, baseSamples);
    }

    private static ProjectConfig buildPreviewConfig(
            ProjectConfig compiledConfig,
            List<String> baseTables,
            ViewSynthesisOptions options,
            ProjectConfigLoader configLoader
    ) {
        ProjectConfig copy = configLoader.parseYaml(configLoader.toYaml(compiledConfig));
        int sampleRows = Math.clamp(options.previewRows(), 5, 50);
        copy.setSeed(options.seed());
        copy.setDefaultRows(sampleRows);
        copy.setSubsetTables(new ArrayList<>(baseTables));
        copy.setIncludeChildTables(false);
        for (TableConfig tc : copy.getTables().values()) {
            if (tc == null) continue;
            if (tc.getMode() == TableMode.EXISTING_DB || tc.getMode() == TableMode.SEED_FILE) {
                tc.setMode(TableMode.GENERATE);
            }
            if (tc.getRows() != null && tc.getRows() > 0) {
                tc.setRows(Math.min(tc.getRows(), Math.max(sampleRows, 25)));
            }
            if (tc.getMaxPerParent() != null) {
                int minP = tc.getMinPerParent() != null ? tc.getMinPerParent() : 1;
                tc.setMaxPerParent(Math.min(tc.getMaxPerParent(), Math.max(minP, 4)));
            }
            for (TableConfig.ScenarioConfig sc : tc.getScenarios()) {
                sc.setCount(Math.min(sc.getCount(), Math.max(1, sampleRows)));
            }
        }
        return copy;
    }

    private static List<Map<String, Map<String, Object>>> executeJoins(
            List<String> baseTables,
            List<ViewJoinEdge> joins,
            Map<String, List<Map<String, Object>>> captured
    ) {
        String first = baseTables.getFirst();
        Set<String> joinedTables = new LinkedHashSet<>();
        joinedTables.add(first);
        List<Map<String, Map<String, Object>>> tuples = new ArrayList<>();
        for (Map<String, Object> row : captured.getOrDefault(first, List.of())) {
            Map<String, Map<String, Object>> t = new LinkedHashMap<>();
            t.put(first, row);
            tuples.add(t);
            if (tuples.size() >= MAX_TUPLES) break;
        }

        List<ViewJoinEdge> remaining = new ArrayList<>(joins);
        boolean progress = true;
        while (!remaining.isEmpty() && progress) {
            progress = false;
            List<ViewJoinEdge> nextRemaining = new ArrayList<>();
            for (ViewJoinEdge edge : remaining) {
                boolean hasL = edge.leftTable() != null && joinedTables.contains(edge.leftTable());
                boolean hasR = edge.rightTable() != null && joinedTables.contains(edge.rightTable());
                if (hasL && hasR) {
                    if (edge.kind() == ViewJoinKind.INNER && edge.leftColumn() != null && edge.rightColumn() != null) {
                        tuples = filterJoinEquality(tuples, edge.leftTable(), edge.leftColumn(), edge.rightTable(), edge.rightColumn());
                    }
                    progress = true;
                } else if (hasL && edge.rightTable() != null) {
                    tuples = applyJoinEdge(tuples, edge.leftTable(), edge.leftColumn(),
                            edge.rightTable(), edge.rightColumn(), edge.kind(),
                            captured.getOrDefault(edge.rightTable(), List.of()));
                    joinedTables.add(edge.rightTable());
                    progress = true;
                } else if (hasR && edge.leftTable() != null) {
                    ViewJoinKind flipped = edge.kind() == ViewJoinKind.LEFT ? ViewJoinKind.RIGHT
                            : (edge.kind() == ViewJoinKind.RIGHT ? ViewJoinKind.LEFT : edge.kind());
                    tuples = applyJoinEdge(tuples, edge.rightTable(), edge.rightColumn(),
                            edge.leftTable(), edge.leftColumn(), flipped,
                            captured.getOrDefault(edge.leftTable(), List.of()));
                    joinedTables.add(edge.leftTable());
                    progress = true;
                } else {
                    nextRemaining.add(edge);
                }
            }
            remaining = nextRemaining;
        }

        for (String tableName : baseTables) {
            if (!joinedTables.contains(tableName)) {
                tuples = applyJoinEdge(tuples, first, null, tableName, null,
                        ViewJoinKind.CROSS, captured.getOrDefault(tableName, List.of()));
                joinedTables.add(tableName);
            }
        }
        return tuples;
    }

    private static List<Map<String, Map<String, Object>>> filterJoinEquality(
            List<Map<String, Map<String, Object>>> tuples, String lt, String lc, String rt, String rc
    ) {
        List<Map<String, Map<String, Object>>> out = new ArrayList<>();
        for (Map<String, Map<String, Object>> tuple : tuples) {
            if (ViewSqlLiterals.valuesEqual(getCell(tuple, lt, lc), getCell(tuple, rt, rc))) out.add(tuple);
        }
        return out;
    }

    private static List<Map<String, Map<String, Object>>> applyJoinEdge(
            List<Map<String, Map<String, Object>>> leftTuples,
            String leftTable, String leftCol,
            String rightTable, String rightCol,
            ViewJoinKind kind,
            List<Map<String, Object>> rightRows
    ) {
        List<Map<String, Map<String, Object>>> out = new ArrayList<>();
        boolean[] rightMatched = new boolean[rightRows.size()];

        for (Map<String, Map<String, Object>> lt : leftTuples) {
            if (out.size() >= MAX_TUPLES) break;
            if (kind == ViewJoinKind.CROSS || leftCol == null || rightCol == null) {
                for (Map<String, Object> rr : rightRows) {
                    if (out.size() >= MAX_TUPLES) break;
                    Map<String, Map<String, Object>> merged = new LinkedHashMap<>(lt);
                    merged.put(rightTable, rr);
                    out.add(merged);
                }
                continue;
            }

            Object lVal = getCell(lt, leftTable, leftCol);
            boolean matchedAny = false;
            for (int rIdx = 0; rIdx < rightRows.size(); rIdx++) {
                Map<String, Object> rr = rightRows.get(rIdx);
                if (ViewSqlLiterals.valuesEqual(lVal, getFromRow(rr, rightCol))) {
                    matchedAny = true;
                    rightMatched[rIdx] = true;
                    if (kind != ViewJoinKind.ANTI_LEFT && out.size() < MAX_TUPLES) {
                        Map<String, Map<String, Object>> merged = new LinkedHashMap<>(lt);
                        merged.put(rightTable, rr);
                        out.add(merged);
                    }
                }
            }
            if (!matchedAny && (kind == ViewJoinKind.LEFT || kind == ViewJoinKind.FULL || kind == ViewJoinKind.ANTI_LEFT)) {
                Map<String, Map<String, Object>> merged = new LinkedHashMap<>(lt);
                merged.put(rightTable, null);
                out.add(merged);
            }
        }

        if (kind == ViewJoinKind.RIGHT || kind == ViewJoinKind.FULL) {
            for (int rIdx = 0; rIdx < rightRows.size() && out.size() < MAX_TUPLES; rIdx++) {
                if (!rightMatched[rIdx]) {
                    Map<String, Map<String, Object>> orphan = new LinkedHashMap<>();
                    orphan.put(rightTable, rightRows.get(rIdx));
                    out.add(orphan);
                }
            }
        }
        return out;
    }

    private static boolean matchesEnforcedPredicates(
            Map<String, Map<String, Object>> tuple, List<ViewPredicate> predicates, LocalDate refDate
    ) {
        for (ViewPredicate p : predicates) {
            if (p.status() != PredicateStatus.ENFORCED || p.targetTable() == null || p.targetColumn() == null) continue;
            String op = p.operator();
            if ("ANTI_JOIN_IS_NULL".equals(op)) continue;
            if (p.rhsTable() != null && !p.rhsTable().equalsIgnoreCase(p.targetTable()) && "=".equals(op)) continue;

            Object lhs = getCell(tuple, p.targetTable(), p.targetColumn());
            if ("IS NULL".equals(op)) {
                if (lhs != null) return false;
                continue;
            }
            if ("IS NOT NULL".equals(op)) {
                if (lhs == null) return false;
                continue;
            }
            if (lhs == null) return false;

            if (p.rhsTable() != null && p.rhsColumn() != null) {
                Object rhs = getCell(tuple, p.rhsTable(), p.rhsColumn());
                if (rhs == null || !compareWithOp(lhs, rhs, op, refDate)) return false;
                continue;
            }
            if ("IN".equals(op)) {
                if (!matchesAnyLiteral(lhs, p.literalValues(), refDate)) return false;
            } else if ("NOT IN".equals(op)) {
                if (matchesAnyLiteral(lhs, p.literalValues(), refDate)) return false;
            } else if ("BETWEEN".equals(op) && p.literalValues().size() == 2) {
                if (!compareWithOp(lhs, p.literalValues().get(0), ">=", refDate)
                        || !compareWithOp(lhs, p.literalValues().get(1), "<=", refDate)) return false;
            } else if ("LIKE".equals(op) && !p.literalValues().isEmpty()) {
                if (!ViewSqlLiterals.sqlLikeMatches(lhs.toString(), p.literalValues().getFirst())) return false;
            } else if (!p.literalValues().isEmpty()) {
                if (!compareWithOp(lhs, p.literalValues().getFirst(), op, refDate)) return false;
            }
        }
        return true;
    }

    private static List<Map<String, Object>> executeGrouping(
            List<Map<String, Map<String, Object>>> matching,
            List<String> groupByColumns,
            List<ViewPredicate> predicates,
            List<ViewProjection> projections
    ) {
        Map<List<Object>, List<Map<String, Map<String, Object>>>> groups = new LinkedHashMap<>();
        for (Map<String, Map<String, Object>> tuple : matching) {
            List<Object> key = new ArrayList<>(groupByColumns.size());
            for (String g : groupByColumns) {
                int dot = g.lastIndexOf('.');
                key.add(dot > 0 ? getCell(tuple, g.substring(0, dot), g.substring(dot + 1)) : findCellAcrossTuple(tuple, g));
            }
            groups.computeIfAbsent(key, _ -> new ArrayList<>()).add(tuple);
        }

        List<Map<String, Object>> out = new ArrayList<>();
        for (List<Map<String, Map<String, Object>>> group : groups.values()) {
            if (!satisfiesHaving(group, predicates)) continue;
            Map<String, Object> row = new LinkedHashMap<>();
            Map<String, Map<String, Object>> sample = group.getFirst();
            for (ViewProjection proj : projections) {
                row.put(proj.outputAlias(), evaluateGroupProjection(proj, group, sample));
            }
            out.add(row);
        }
        return out;
    }

    private static boolean satisfiesHaving(
            List<Map<String, Map<String, Object>>> group, List<ViewPredicate> predicates
    ) {
        for (ViewPredicate p : predicates) {
            if ("HAVING_COUNT".equals(p.operator()) && !p.literalValues().isEmpty()) {
                int minCount = Integer.parseInt(p.literalValues().getFirst());
                if (group.size() < minCount) return false;
            } else if ("HAVING_SUM".equals(p.operator()) && p.literalValues().size() == 2) {
                String op = p.literalValues().get(0);
                BigDecimal threshold = new BigDecimal(p.literalValues().get(1));
                BigDecimal sum = sumGroupColumn(group, p.targetTable(), p.targetColumn());
                int cmp = sum.compareTo(threshold);
                if ((">".equals(op) && cmp <= 0) || (">=".equals(op) && cmp < 0)) return false;
            }
        }
        return true;
    }

    private static Object evaluateGroupProjection(
            ViewProjection proj, List<Map<String, Map<String, Object>>> group, Map<String, Map<String, Object>> sample
    ) {
        String upper = proj.rawExpression().trim().toUpperCase(Locale.ROOT);
        if (upper.startsWith("COUNT(")) return group.size();
        if (proj.sourceTable() != null && proj.sourceColumn() != null) {
            if (upper.startsWith("SUM(")) return sumGroupColumn(group, proj.sourceTable(), proj.sourceColumn());
            if (upper.startsWith("AVG(")) {
                return sumGroupColumn(group, proj.sourceTable(), proj.sourceColumn())
                        .divide(BigDecimal.valueOf(Math.max(1, group.size())), 2, RoundingMode.HALF_UP);
            }
            if (upper.startsWith("MIN(") || upper.startsWith("MAX(")) {
                boolean isMin = upper.startsWith("MIN(");
                BigDecimal best = null;
                for (Map<String, Map<String, Object>> tuple : group) {
                    BigDecimal bd = ViewSqlLiterals.tryBigDecimal(getCell(tuple, proj.sourceTable(), proj.sourceColumn()));
                    if (bd != null && (best == null || (isMin ? bd.compareTo(best) < 0 : bd.compareTo(best) > 0))) {
                        best = bd;
                    }
                }
                return best;
            }
            return getCell(sample, proj.sourceTable(), proj.sourceColumn());
        }
        return null;
    }

    private static BigDecimal sumGroupColumn(
            List<Map<String, Map<String, Object>>> group, String table, String col
    ) {
        BigDecimal sum = BigDecimal.ZERO;
        for (Map<String, Map<String, Object>> tuple : group) {
            BigDecimal bd = ViewSqlLiterals.tryBigDecimal(getCell(tuple, table, col));
            if (bd != null) sum = sum.add(bd);
        }
        return sum;
    }

    private static Map<String, Object> projectTuple(
            Map<String, Map<String, Object>> tuple, List<ViewProjection> projections, List<String> previewColumns
    ) {
        Map<String, Object> row = new LinkedHashMap<>();
        for (int i = 0; i < projections.size(); i++) {
            ViewProjection p = projections.get(i);
            String alias = i < previewColumns.size() ? previewColumns.get(i) : p.outputAlias();
            Object val = (p.sourceTable() != null && p.sourceColumn() != null)
                    ? getCell(tuple, p.sourceTable(), p.sourceColumn()) : null;
            row.put(alias, val);
        }
        return row;
    }

    private static List<String> resolvePreviewColumns(ViewAnalysis analysis) {
        List<String> cols = new ArrayList<>(analysis.projections().size());
        for (ViewProjection p : analysis.projections()) {
            cols.add(p.outputAlias().isBlank() ? p.rawExpression() : p.outputAlias());
        }
        return cols;
    }

    private static Object getCell(Map<String, Map<String, Object>> tuple, String table, String col) {
        Map<String, Object> row = tuple.get(table);
        if (row == null) {
            for (Map.Entry<String, Map<String, Object>> e : tuple.entrySet()) {
                if (e.getKey().equalsIgnoreCase(table)) {
                    row = e.getValue();
                    break;
                }
            }
        }
        return row == null ? null : getFromRow(row, col);
    }

    private static Object findCellAcrossTuple(Map<String, Map<String, Object>> tuple, String col) {
        for (Map<String, Object> row : tuple.values()) {
            if (row == null) continue;
            Object v = getFromRow(row, col);
            if (v != null) return v;
        }
        return null;
    }

    private static Object getFromRow(Map<String, Object> row, String col) {
        if (row.containsKey(col)) return row.get(col);
        for (Map.Entry<String, Object> e : row.entrySet()) {
            if (e.getKey().equalsIgnoreCase(col)) return e.getValue();
        }
        return null;
    }

    private static boolean matchesAnyLiteral(Object lhs, List<String> literals, LocalDate refDate) {
        for (String lit : literals) {
            if (compareWithOp(lhs, lit, "=", refDate)) return true;
        }
        return false;
    }

    private static boolean compareWithOp(Object lhs, Object rhs, String op, LocalDate refDate) {
        int cmp = ViewSqlLiterals.compareValues(lhs, rhs, refDate);
        return switch (op) {
            case "=" -> cmp == 0;
            case "!=" -> cmp != 0;
            case ">" -> cmp > 0;
            case ">=" -> cmp >= 0;
            case "<" -> cmp < 0;
            case "<=" -> cmp <= 0;
            default -> false;
        };
    }

    private static final class BoundedRowSink implements RowSink {
        private final int maxPerTable;
        final Map<String, List<Map<String, Object>>> rowsByTable = new LinkedHashMap<>();

        BoundedRowSink(int maxPerTable) {
            this.maxPerTable = maxPerTable;
        }

        @Override
        public void onTableStart(TableDef table, TableMode mode) {
            rowsByTable.computeIfAbsent(table.id().qualifiedName(), _ -> new ArrayList<>());
        }

        @Override
        public void onRow(GeneratedRow row) {
            List<Map<String, Object>> list = rowsByTable.computeIfAbsent(
                    row.tableId().qualifiedName(), _ -> new ArrayList<>());
            if (list.size() < maxPerTable) {
                list.add(row.values());
            }
        }
    }
}
