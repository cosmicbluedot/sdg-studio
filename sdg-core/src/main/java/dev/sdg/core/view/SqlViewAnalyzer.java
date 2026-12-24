package dev.sdg.core.view;

import dev.sdg.core.api.PublicApi;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.view.ViewPredicateExtractor.ColumnRef;
import dev.sdg.core.view.ViewQueryScope.CteInfo;
import dev.sdg.core.view.ViewQueryScope.QueryResult;
import dev.sdg.core.view.ViewSynthesisModels.PredicateStatus;
import dev.sdg.core.view.ViewSynthesisModels.ViewAnalysis;
import dev.sdg.core.view.ViewSynthesisModels.ViewJoinEdge;
import dev.sdg.core.view.ViewSynthesisModels.ViewJoinKind;
import dev.sdg.core.view.ViewSynthesisModels.ViewPredicate;
import dev.sdg.core.view.ViewSynthesisModels.ViewProjection;
import net.sf.jsqlparser.JSQLParserException;
import net.sf.jsqlparser.expression.AnalyticExpression;
import net.sf.jsqlparser.expression.Expression;
import net.sf.jsqlparser.expression.Function;
import net.sf.jsqlparser.expression.operators.conditional.AndExpression;
import net.sf.jsqlparser.expression.operators.relational.EqualsTo;
import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.schema.Column;
import net.sf.jsqlparser.schema.Table;
import net.sf.jsqlparser.statement.Statement;
import net.sf.jsqlparser.statement.create.view.CreateView;
import net.sf.jsqlparser.statement.select.AllColumns;
import net.sf.jsqlparser.statement.select.AllTableColumns;
import net.sf.jsqlparser.statement.select.FromItem;
import net.sf.jsqlparser.statement.select.GroupByElement;
import net.sf.jsqlparser.statement.select.Join;
import net.sf.jsqlparser.statement.select.ParenthesedFromItem;
import net.sf.jsqlparser.statement.select.ParenthesedSelect;
import net.sf.jsqlparser.statement.select.PlainSelect;
import net.sf.jsqlparser.statement.select.Select;
import net.sf.jsqlparser.statement.select.SelectItem;
import net.sf.jsqlparser.statement.select.SetOperationList;
import net.sf.jsqlparser.statement.select.WithItem;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Read-only SQL View and {@code SELECT} AST analyzer powered by JSqlParser.
 * Resolves base tables, CTEs, joins (including anti-joins), {@code WHERE}/{@code HAVING}
 * predicates, {@code GROUP BY} keys, projections, and unsupported clauses against a {@link SchemaModel}.
 */
@PublicApi
public final class SqlViewAnalyzer {

    public ViewAnalysis analyze(String viewSql, SchemaModel schema) {
        Objects.requireNonNull(schema, "schema must not be null");
        if (viewSql == null || viewSql.isBlank()) {
            throw new IllegalArgumentException("View SQL must not be blank");
        }
        String singleStmt = ViewSqlLiterals.extractSingleStatement(ViewSqlLiterals.stripComments(viewSql).trim());
        Statement parsed = parseReadOnlyStatement(singleStmt);

        String viewName;
        List<String> explicitViewColumns = List.of();
        Select rootSelect;
        boolean recursiveHeader = false;

        if (parsed instanceof CreateView cv) {
            viewName = formatViewName(cv.getView());
            explicitViewColumns = extractColumnAliases(cv.getColumnNames());
            rootSelect = cv.getSelect();
            recursiveHeader = cv.isRecursive();
        } else if (parsed instanceof Select sel) {
            viewName = "ad_hoc_view";
            rootSelect = sel;
        } else {
            throw new IllegalArgumentException(
                    "Only read-only SELECT or CREATE VIEW statements are supported; rejected "
                            + parsed.getClass().getSimpleName());
        }
        if (rootSelect == null) {
            throw new IllegalArgumentException("View SQL does not contain a SELECT query");
        }

        List<ViewPredicate> preamblePredicates = new ArrayList<>();
        List<String> preambleWarnings = new ArrayList<>();
        Map<String, CteInfo> cteMap = new LinkedHashMap<>();

        boolean rawHasRecursive = ViewSqlLiterals.containsWithRecursive(singleStmt) || recursiveHeader;
        Select unwrapped = ViewQueryScope.unwrapSelect(rootSelect);
        List<WithItem<?>> withItems = rootSelect.getWithItemsList();
        if ((withItems == null || withItems.isEmpty()) && unwrapped != rootSelect) {
            withItems = unwrapped.getWithItemsList();
        }
        if (withItems != null && !withItems.isEmpty()) {
            analyzeWithItems(withItems, rawHasRecursive, schema, cteMap, preamblePredicates, preambleWarnings);
        }

        if (unwrapped instanceof SetOperationList sol) {
            preamblePredicates.add(ViewPredicateExtractor.unsupported(
                    sol.toString(), "SET_OP", "Set operation (UNION/INTERSECT/EXCEPT) requires manual review"));
            preambleWarnings.add("Set operation detected; analyzed first SELECT branch only.");
            List<Select> selects = sol.getSelects();
            unwrapped = (selects != null && !selects.isEmpty()) ? ViewQueryScope.unwrapSelect(selects.getFirst()) : null;
        }

        if (!(unwrapped instanceof PlainSelect ps)) {
            return new ViewAnalysis(viewName, List.of(), List.of(), List.of(), List.of(),
                    preamblePredicates, List.of(), preambleWarnings);
        }

        QueryResult result = analyzePlainSelect(ps, schema, cteMap);
        List<ViewPredicate> allPreds = new ArrayList<>(preamblePredicates);
        allPreds.addAll(result.predicates());
        List<String> allWarnings = new ArrayList<>(preambleWarnings);
        allWarnings.addAll(result.warnings());
        List<ViewProjection> projections = applyExplicitAliases(result.projections(), explicitViewColumns);

        return new ViewAnalysis(
                viewName,
                new ArrayList<>(result.referencedTables()),
                new ArrayList<>(result.unmappedTables()),
                result.joins(),
                projections,
                allPreds,
                result.groupByColumns(),
                allWarnings
        );
    }

    private void analyzeWithItems(
            List<WithItem<?>> withItems,
            boolean rawHasRecursive,
            SchemaModel schema,
            Map<String, CteInfo> cteMap,
            List<ViewPredicate> outPredicates,
            List<String> outWarnings
    ) {
        for (WithItem<?> wi : withItems) {
            if (!(wi.getStatement() instanceof ParenthesedSelect psWrapper) || psWrapper.getSelect() == null) {
                throw new IllegalArgumentException("Only read-only SELECT CTEs are supported");
            }
            String alias = wi.getUnquotedAliasName() != null ? wi.getUnquotedAliasName() : wi.getAliasName();
            String cteName = ViewSqlLiterals.cleanIdentifier(alias == null ? "cte" : alias);
            Select inner = ViewQueryScope.unwrapSelect(psWrapper.getSelect());

            boolean isRec = wi.isRecursive() || rawHasRecursive || ViewSqlLiterals.referencesIdentifier(inner.toString(), cteName);
            if (isRec) {
                outPredicates.add(ViewPredicateExtractor.unsupported(
                        wi.toString(), "WITH_RECURSIVE",
                        "Recursive CTE '" + cteName + "' requires manual rule authoring"));
                outWarnings.add("Recursive CTE '" + cteName + "' cannot be compiled automatically.");
                continue;
            }

            if (inner instanceof PlainSelect cteSelect) {
                QueryResult cteRes = analyzePlainSelect(cteSelect, schema, cteMap);
                List<String> explicitCols = extractSelectItemNames(wi.getWithItemList());
                List<ViewProjection> cteProjs = applyExplicitAliases(cteRes.projections(), explicitCols);
                TableDef primary = cteRes.referencedTables().isEmpty() ? null
                        : schema.findTable(cteRes.referencedTables().iterator().next()).orElse(null);
                cteMap.put(cteName.toUpperCase(Locale.ROOT), new CteInfo(
                        cteName,
                        new ArrayList<>(cteRes.referencedTables()),
                        new ArrayList<>(cteRes.unmappedTables()),
                        cteRes.joins(),
                        cteRes.predicates(),
                        cteRes.groupByColumns(),
                        cteRes.warnings(),
                        ViewQueryScope.buildCteColumnMap(cteProjs, schema),
                        primary
                ));
            } else {
                outPredicates.add(ViewPredicateExtractor.unsupported(
                        wi.toString(), "CTE_SET_OP", "Non-simple CTE '" + cteName + "' requires manual rule authoring"));
                outWarnings.add("CTE '" + cteName + "' uses a set operation and was not inlined.");
            }
        }
    }

    private QueryResult analyzePlainSelect(PlainSelect ps, SchemaModel schema, Map<String, CteInfo> cteMap) {
        ViewQueryScope scope = new ViewQueryScope(schema, cteMap, sub -> analyzePlainSelect(sub, schema, cteMap));
        if (ps.getFromItem() != null) {
            registerFromItemTree(ps.getFromItem(), scope);
        }
        List<Join> joins = ps.getJoins();
        if (joins != null) {
            for (Join join : joins) {
                processJoin(join, scope);
            }
        }

        GroupByElement groupBy = ps.getGroupBy();
        if (groupBy != null && groupBy.getGroupByExpressionList() != null) {
            for (Expression expr : groupBy.getGroupByExpressionList()) {
                Expression unwrapped = ViewSqlLiterals.unwrapCasts(expr);
                if (unwrapped instanceof Column col) {
                    ColumnRef ref = scope.resolveColumn(col);
                    scope.groupByColumns.add(ref != null ? ref.tableName() + "." + ref.columnName() : col.toString());
                } else if (unwrapped != null) {
                    scope.groupByColumns.add(unwrapped.toString());
                }
            }
        }

        if (ps.getWhere() != null) {
            ViewPredicateExtractor.extractWhere(ps.getWhere(), scope, scope.predicates);
        }
        detectAntiJoins(scope);

        if (ps.getHaving() != null) {
            ViewPredicateExtractor.extractHaving(ps.getHaving(), scope, scope.predicates);
        }
        if (ps.getQualify() != null) {
            scope.predicates.add(ViewPredicateExtractor.unsupported(
                    ps.getQualify().toString(), "QUALIFY", "QUALIFY clause requires manual rule authoring"));
            scope.warnings.add("QUALIFY clause is unsupported and requires manual authoring.");
        }

        List<ViewProjection> projections = extractProjections(ps.getSelectItems(), scope);
        return new QueryResult(
                scope.referencedTables, scope.unmappedTables, scope.joins,
                projections, scope.predicates, scope.groupByColumns, scope.warnings
        );
    }

    private static String registerFromItemTree(FromItem item, ViewQueryScope scope) {
        if (item instanceof ParenthesedFromItem pfi && pfi.getFromItem() != null) {
            String primary = registerFromItemTree(pfi.getFromItem(), scope);
            if (pfi.getJoins() != null) {
                for (Join nested : pfi.getJoins()) {
                    processJoin(nested, scope);
                }
            }
            return primary;
        }
        return scope.registerFromItem(item);
    }

    private static void processJoin(Join join, ViewQueryScope scope) {
        FromItem rightItem = join.getFromItem() != null ? join.getFromItem() : join.getRightItem();
        String prevPrimary = scope.primaryTableName();
        String rightTableName = registerFromItemTree(rightItem, scope);
        ViewJoinKind kind = resolveJoinKind(join);
        if (kind == ViewJoinKind.LEFT && rightTableName != null) {
            scope.leftJoinedTables.add(rightTableName);
        }

        int edgesBefore = scope.joins.size();
        Collection<Expression> onExprs = join.getOnExpressions();
        if (onExprs != null && !onExprs.isEmpty()) {
            for (Expression on : onExprs) {
                extractJoinOn(on, kind, scope);
            }
        }
        List<Column> usingCols = join.getUsingColumns();
        if (usingCols != null && !usingCols.isEmpty() && rightTableName != null) {
            TableDef rightTd = scope.schema.findTable(rightTableName).orElse(null);
            for (Column uc : usingCols) {
                String colName = ViewSqlLiterals.cleanIdentifier(uc.getUnquotedColumnName());
                if (rightTd == null) continue;
                Optional<ColumnDef> rightCol = rightTd.findColumn(colName);
                if (rightCol.isEmpty()) continue;
                TableDef leftTd = scope.findOtherTableWithColumn(rightTableName, colName);
                Optional<ColumnDef> leftCol = leftTd != null ? leftTd.findColumn(colName) : Optional.empty();
                if (leftTd != null && leftCol.isPresent()) {
                    scope.joins.add(new ViewJoinEdge(
                            leftTd.id().qualifiedName(), leftCol.get().name(),
                            rightTableName, rightCol.get().name(), kind, "USING (" + colName + ")"));
                }
            }
        }
        if (scope.joins.size() == edgesBefore && kind == ViewJoinKind.CROSS
                && prevPrimary != null && rightTableName != null && !prevPrimary.equals(rightTableName)) {
            scope.joins.add(new ViewJoinEdge(prevPrimary, null, rightTableName, null, ViewJoinKind.CROSS, "CROSS JOIN"));
        }
    }

    private static void extractJoinOn(Expression rawOn, ViewJoinKind kind, ViewQueryScope scope) {
        Expression expr = ViewSqlLiterals.unwrapParens(rawOn);
        if (expr == null) return;
        if (expr instanceof AndExpression and) {
            extractJoinOn(and.getLeftExpression(), kind, scope);
            extractJoinOn(and.getRightExpression(), kind, scope);
            return;
        }
        if (expr instanceof EqualsTo eq) {
            Expression l = ViewSqlLiterals.unwrapCasts(eq.getLeftExpression());
            Expression r = ViewSqlLiterals.unwrapCasts(eq.getRightExpression());
            if (l instanceof Column lc && r instanceof Column rc) {
                ColumnRef leftRef = scope.resolveColumn(lc);
                ColumnRef rightRef = scope.resolveColumn(rc);
                if (leftRef != null && rightRef != null && !leftRef.table().id().equals(rightRef.table().id())) {
                    if (kind == ViewJoinKind.LEFT && scope.leftJoinedTables.contains(leftRef.tableName())
                            && !scope.leftJoinedTables.contains(rightRef.tableName())) {
                        scope.joins.add(new ViewJoinEdge(rightRef.tableName(), rightRef.columnName(),
                                leftRef.tableName(), leftRef.columnName(), kind, eq.toString()));
                    } else {
                        scope.joins.add(new ViewJoinEdge(leftRef.tableName(), leftRef.columnName(),
                                rightRef.tableName(), rightRef.columnName(), kind, eq.toString()));
                    }
                    return;
                }
            }
        }
        if (kind == ViewJoinKind.INNER) {
            ViewPredicateExtractor.extractWhere(expr, scope, scope.predicates);
        } else {
            scope.warnings.add("Non-key filter inside " + kind + " JOIN ON clause was approximated: " + expr);
        }
    }

    private static void detectAntiJoins(ViewQueryScope scope) {
        if (scope.leftJoinedTables.isEmpty()) return;
        for (int i = 0; i < scope.predicates.size(); i++) {
            ViewPredicate pred = scope.predicates.get(i);
            if (pred.status() != PredicateStatus.ENFORCED || !"IS NULL".equals(pred.operator())) continue;
            if (pred.targetTable() == null || !scope.leftJoinedTables.contains(pred.targetTable())) continue;

            boolean matchedEdge = false;
            for (int j = 0; j < scope.joins.size(); j++) {
                ViewJoinEdge edge = scope.joins.get(j);
                if (edge.kind() == ViewJoinKind.LEFT && pred.targetTable().equalsIgnoreCase(edge.rightTable())) {
                    scope.joins.set(j, new ViewJoinEdge(
                            edge.leftTable(), edge.leftColumn(), edge.rightTable(), edge.rightColumn(),
                            ViewJoinKind.ANTI_LEFT, edge.rawCondition()));
                    matchedEdge = true;
                }
            }
            if (matchedEdge) {
                scope.predicates.set(i, new ViewPredicate(
                        pred.rawSql(), pred.targetTable(), pred.targetColumn(), "ANTI_JOIN_IS_NULL",
                        List.of(), null, null, PredicateStatus.ENFORCED,
                        "Anti-join on " + pred.targetTable() + ": enforce 0 matching child rows (minPerParent=0, maxPerParent=0)"));
            }
        }
    }

    private static List<ViewProjection> extractProjections(List<SelectItem<?>> items, ViewQueryScope scope) {
        if (items == null || items.isEmpty()) return List.of();
        List<ViewProjection> out = new ArrayList<>();
        for (SelectItem<?> item : items) {
            Expression expr = item.getExpression();
            if (expr instanceof AllTableColumns atc) {
                String alias = atc.getTable() != null ? ViewSqlLiterals.cleanIdentifier(atc.getTable().getUnquotedName()) : null;
                scope.expandStarForAlias(alias, out);
            } else if (expr instanceof AllColumns) {
                scope.expandAllStars(out);
            } else if (expr != null) {
                String raw = expr.toString();
                String explicitAlias = item.getAlias() != null
                        ? ViewSqlLiterals.cleanIdentifier(item.getAlias().getUnquotedName()) : null;
                Expression unwrapped = ViewSqlLiterals.unwrapCasts(expr);
                if (unwrapped instanceof AnalyticExpression) {
                    scope.predicates.add(ViewPredicateExtractor.unsupported(
                            raw, "WINDOW", "Window function projection requires manual review"));
                    scope.warnings.add("Window function in SELECT list is not enforced automatically: " + raw);
                    out.add(new ViewProjection(explicitAlias != null ? explicitAlias : raw, null, null, raw));
                } else if (unwrapped instanceof Column col) {
                    ColumnRef ref = scope.resolveColumn(col);
                    String colAlias = explicitAlias != null ? explicitAlias
                            : (ref != null ? ref.columnName() : ViewSqlLiterals.cleanIdentifier(col.getUnquotedColumnName()));
                    out.add(new ViewProjection(colAlias, ref != null ? ref.tableName() : null,
                            ref != null ? ref.columnName() : ViewSqlLiterals.cleanIdentifier(col.getUnquotedColumnName()), raw));
                } else {
                    String srcTable = null;
                    String srcCol = null;
                    if (unwrapped instanceof Function fn && fn.getParameters() != null && fn.getParameters().size() == 1) {
                        Expression arg = ViewSqlLiterals.unwrapCasts(fn.getParameters().getFirst());
                        if (arg instanceof Column c) {
                            ColumnRef ref = scope.resolveColumn(c);
                            if (ref != null) {
                                srcTable = ref.tableName();
                                srcCol = ref.columnName();
                            }
                        }
                    }
                    out.add(new ViewProjection(explicitAlias != null ? explicitAlias : raw, srcTable, srcCol, raw));
                }
            }
        }
        return out;
    }

    private static List<ViewProjection> applyExplicitAliases(List<ViewProjection> projs, List<String> aliases) {
        if (aliases.isEmpty()) return projs;
        List<ViewProjection> out = new ArrayList<>(projs.size());
        for (int i = 0; i < projs.size(); i++) {
            ViewProjection p = projs.get(i);
            String alias = i < aliases.size() ? aliases.get(i) : p.outputAlias();
            out.add(new ViewProjection(alias, p.sourceTable(), p.sourceColumn(), p.rawExpression()));
        }
        return out;
    }

    private static Statement parseReadOnlyStatement(String sql) {
        try {
            return CCJSqlParserUtil.parse(sql);
        } catch (JSQLParserException primaryEx) {
            String normalized = ViewSqlLiterals.normalizeCreateViewSql(sql);
            if (normalized != null) {
                try {
                    return CCJSqlParserUtil.parse(normalized);
                } catch (JSQLParserException retryEx) {
                    primaryEx.addSuppressed(retryEx);
                }
            }
            throw new IllegalArgumentException("Failed to parse view SQL: " + primaryEx.getMessage(), primaryEx);
        }
    }

    private static ViewJoinKind resolveJoinKind(Join join) {
        if (join.isLeft()) return ViewJoinKind.LEFT;
        if (join.isRight()) return ViewJoinKind.RIGHT;
        if (join.isFull()) return ViewJoinKind.FULL;
        if (join.isCross() || join.isSimple()) return ViewJoinKind.CROSS;
        return ViewJoinKind.INNER;
    }

    private static String formatViewName(Table view) {
        if (view == null || view.getName() == null) return "ad_hoc_view";
        String name = ViewSqlLiterals.cleanIdentifier(view.getUnquotedName());
        String schema = view.getSchemaName() != null ? ViewSqlLiterals.cleanIdentifier(view.getUnquotedSchemaName()) : null;
        return (schema != null && !schema.isBlank()) ? schema + "." + name : name;
    }

    private static List<String> extractColumnAliases(List<Column> cols) {
        if (cols == null || cols.isEmpty()) return List.of();
        List<String> out = new ArrayList<>(cols.size());
        for (Column c : cols) out.add(ViewSqlLiterals.cleanIdentifier(c.getUnquotedColumnName()));
        return out;
    }

    private static List<String> extractSelectItemNames(List<SelectItem<?>> items) {
        if (items == null || items.isEmpty()) return List.of();
        List<String> out = new ArrayList<>(items.size());
        for (SelectItem<?> si : items) out.add(ViewSqlLiterals.cleanIdentifier(si.toString()));
        return out;
    }
}
