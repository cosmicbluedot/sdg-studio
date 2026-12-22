package dev.sdg.core.view;

import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.view.ViewSynthesisModels.PredicateStatus;
import dev.sdg.core.view.ViewSynthesisModels.ViewPredicate;
import net.sf.jsqlparser.expression.AnalyticExpression;
import net.sf.jsqlparser.expression.AnyComparisonExpression;
import net.sf.jsqlparser.expression.CaseExpression;
import net.sf.jsqlparser.expression.Expression;
import net.sf.jsqlparser.expression.Function;
import net.sf.jsqlparser.expression.NotExpression;
import net.sf.jsqlparser.expression.StringValue;
import net.sf.jsqlparser.expression.operators.conditional.AndExpression;
import net.sf.jsqlparser.expression.operators.conditional.OrExpression;
import net.sf.jsqlparser.expression.operators.relational.Between;
import net.sf.jsqlparser.expression.operators.relational.ComparisonOperator;
import net.sf.jsqlparser.expression.operators.relational.EqualsTo;
import net.sf.jsqlparser.expression.operators.relational.ExistsExpression;
import net.sf.jsqlparser.expression.operators.relational.ExpressionList;
import net.sf.jsqlparser.expression.operators.relational.GreaterThan;
import net.sf.jsqlparser.expression.operators.relational.GreaterThanEquals;
import net.sf.jsqlparser.expression.operators.relational.InExpression;
import net.sf.jsqlparser.expression.operators.relational.IsBooleanExpression;
import net.sf.jsqlparser.expression.operators.relational.IsNullExpression;
import net.sf.jsqlparser.expression.operators.relational.LikeExpression;
import net.sf.jsqlparser.expression.operators.relational.MinorThan;
import net.sf.jsqlparser.expression.operators.relational.MinorThanEquals;
import net.sf.jsqlparser.expression.operators.relational.NotEqualsTo;
import net.sf.jsqlparser.schema.Column;
import net.sf.jsqlparser.statement.select.AllColumns;
import net.sf.jsqlparser.statement.select.Select;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Recursive JSqlParser {@code WHERE} and {@code HAVING} predicate decomposer used by
 * {@link SqlViewAnalyzer}. Classifies every clause into {@link PredicateStatus#ENFORCED},
 * {@link PredicateStatus#APPROXIMATED}, or {@link PredicateStatus#UNSUPPORTED_MANUAL}.
 */
final class ViewPredicateExtractor {

    record ColumnRef(TableDef table, ColumnDef column) {
        String tableName() {
            return table.id().qualifiedName();
        }

        String columnName() {
            return column.name();
        }
    }

    interface ScopeResolver {
        ColumnRef resolveColumn(Column col);
        void addImplicitInnerJoin(ColumnRef left, ColumnRef right, String rawCondition);
        String resolveChildTableForCount();
        void addWarning(String warning);
    }

    private ViewPredicateExtractor() {}

    static void extractWhere(Expression rawExpr, ScopeResolver resolver, List<ViewPredicate> out) {
        Expression expr = ViewSqlLiterals.unwrapParens(rawExpr);
        if (expr == null) return;

        if (expr instanceof AndExpression and) {
            extractWhere(and.getLeftExpression(), resolver, out);
            extractWhere(and.getRightExpression(), resolver, out);
        } else if (expr instanceof OrExpression or) {
            handleOr(or, resolver, out);
        } else if (expr instanceof NotExpression not) {
            handleNot(not, resolver, out);
        } else if (expr instanceof ComparisonOperator cmp) {
            handleComparison(cmp, cmpOperatorSymbol(cmp), resolver, out);
        } else if (expr instanceof InExpression in) {
            handleIn(in, in.isNot(), resolver, out);
        } else if (expr instanceof Between between) {
            handleBetween(between, resolver, out);
        } else if (expr instanceof IsNullExpression isNull) {
            handleIsNull(isNull, isNull.isNot(), resolver, out);
        } else if (expr instanceof IsBooleanExpression isBool) {
            handleIsBoolean(isBool, resolver, out);
        } else if (expr instanceof LikeExpression like) {
            handleLike(like, like.isNot(), resolver, out);
        } else if (expr instanceof ExistsExpression) {
            out.add(unsupported(expr.toString(), "EXISTS", "Subquery EXISTS predicate requires manual rule authoring"));
        } else if (expr instanceof Select) {
            out.add(unsupported(expr.toString(), "SUBQUERY", "Subquery predicate requires manual rule authoring"));
        } else if (expr instanceof AnalyticExpression) {
            out.add(unsupported(expr.toString(), "WINDOW", "Window function predicate requires manual rule authoring"));
        } else {
            out.add(unsupported(expr.toString(), "EXPR", "Unsupported WHERE expression requires manual rule authoring"));
        }
    }

    static void extractHaving(Expression rawExpr, ScopeResolver resolver, List<ViewPredicate> out) {
        Expression expr = ViewSqlLiterals.unwrapParens(rawExpr);
        if (expr == null) return;

        if (expr instanceof AndExpression and) {
            extractHaving(and.getLeftExpression(), resolver, out);
            extractHaving(and.getRightExpression(), resolver, out);
            return;
        }
        if (expr instanceof ComparisonOperator cmp) {
            String op = cmpOperatorSymbol(cmp);
            Expression lhs = ViewSqlLiterals.unwrapCasts(cmp.getLeftExpression());
            Expression rhs = ViewSqlLiterals.unwrapCasts(cmp.getRightExpression());
            if (lhs instanceof Function fn) {
                String num = ViewSqlLiterals.extractNumericLiteral(rhs);
                if (num != null && handleAggregateHaving(cmp.toString(), fn, op, num, resolver, out)) return;
            } else if (rhs instanceof Function fn) {
                String num = ViewSqlLiterals.extractNumericLiteral(lhs);
                if (num != null && handleAggregateHaving(cmp.toString(), fn, flipOperator(op), num, resolver, out)) return;
            }
        }
        out.add(unsupported(expr.toString(), "HAVING", "Complex HAVING clause requires manual rule authoring"));
    }

    private static boolean handleAggregateHaving(
            String rawSql, Function fn, String op, String numericLiteral,
            ScopeResolver resolver, List<ViewPredicate> out
    ) {
        String name = fn.getName() == null ? "" : fn.getName().trim().toUpperCase(Locale.ROOT);
        BigDecimal threshold;
        try {
            threshold = new BigDecimal(numericLiteral);
        } catch (NumberFormatException ex) {
            return false;
        }

        if ("COUNT".equals(name) && (">=".equals(op) || ">".equals(op) || "=".equals(op))) {
            String targetTable = null;
            String targetCol = "*";
            if (!fn.isAllColumns() && fn.getParameters() != null && fn.getParameters().size() == 1) {
                Expression arg = ViewSqlLiterals.unwrapCasts(fn.getParameters().getFirst());
                if (arg instanceof Column col) {
                    ColumnRef ref = resolver.resolveColumn(col);
                    if (ref != null) {
                        targetTable = ref.tableName();
                        targetCol = ref.columnName();
                    }
                } else if (!(arg instanceof AllColumns)) {
                    return false;
                }
            }
            if (targetTable == null) targetTable = resolver.resolveChildTableForCount();
            if (targetTable == null) return false;

            int minCount = ">".equals(op)
                    ? Math.max(1, threshold.intValue() + 1)
                    : Math.max(1, (int) Math.ceil(threshold.doubleValue()));
            out.add(new ViewPredicate(rawSql, targetTable, targetCol, "HAVING_COUNT",
                    List.of(Integer.toString(minCount)), null, null, PredicateStatus.APPROXIMATED,
                    "Approximate HAVING COUNT with minPerParent >= " + minCount + " on " + targetTable));
            return true;
        }

        if ("SUM".equals(name) && (">=".equals(op) || ">".equals(op))) {
            if (fn.getParameters() == null || fn.getParameters().size() != 1) return false;
            Expression arg = ViewSqlLiterals.unwrapCasts(fn.getParameters().getFirst());
            if (!(arg instanceof Column col)) return false;
            ColumnRef ref = resolver.resolveColumn(col);
            if (ref == null) return false;
            String valStr = threshold.stripTrailingZeros().toPlainString();
            out.add(new ViewPredicate(rawSql, ref.tableName(), ref.columnName(), "HAVING_SUM",
                    List.of(op, valStr), null, null, PredicateStatus.APPROXIMATED,
                    "Approximate HAVING SUM(" + ref.columnName() + ") " + op + " " + valStr
                            + " via child cardinality and positive RANGE floor"));
            return true;
        }
        return false;
    }

    private static void handleOr(OrExpression or, ScopeResolver resolver, List<ViewPredicate> out) {
        List<Expression> branches = new ArrayList<>();
        collectOrBranches(or, branches);

        ColumnRef commonCol = null;
        List<String> values = new ArrayList<>();
        boolean collapsible = branches.size() >= 2;
        for (Expression branch : branches) {
            if (!(ViewSqlLiterals.unwrapParens(branch) instanceof EqualsTo eq)) {
                collapsible = false;
                break;
            }
            ColumnRef leftCol = resolveAsColumn(eq.getLeftExpression(), resolver);
            ColumnRef rightCol = resolveAsColumn(eq.getRightExpression(), resolver);
            ColumnRef resolved = null;
            String literal = null;
            if (leftCol != null && rightCol == null) {
                resolved = leftCol;
                literal = ViewSqlLiterals.extractLiteral(eq.getRightExpression());
            } else if (rightCol != null && leftCol == null) {
                resolved = rightCol;
                literal = ViewSqlLiterals.extractLiteral(eq.getLeftExpression());
            }
            if (resolved == null || literal == null) {
                collapsible = false;
                break;
            }
            if (commonCol == null) {
                commonCol = resolved;
            } else if (!commonCol.table().id().equals(resolved.table().id())
                    || !commonCol.columnName().equalsIgnoreCase(resolved.columnName())) {
                collapsible = false;
                break;
            }
            if (!values.contains(literal)) values.add(literal);
        }

        if (collapsible && commonCol != null && !values.isEmpty()) {
            out.add(new ViewPredicate(or.toString(), commonCol.tableName(), commonCol.columnName(), "IN",
                    values, null, null, PredicateStatus.ENFORCED, "Collapsed OR equalities into CODE_SET " + values));
            return;
        }

        ScopeResolver probe = new ScopeResolver() {
            @Override public ColumnRef resolveColumn(Column col) { return resolver.resolveColumn(col); }
            @Override public void addImplicitInnerJoin(ColumnRef l, ColumnRef r, String raw) {}
            @Override public String resolveChildTableForCount() { return resolver.resolveChildTableForCount(); }
            @Override public void addWarning(String warning) {}
        };
        for (Expression branch : branches) {
            List<ViewPredicate> candidate = new ArrayList<>();
            extractWhere(branch, probe, candidate);
            boolean usable = candidate.stream()
                    .anyMatch(p -> p.status() != PredicateStatus.UNSUPPORTED_MANUAL && p.targetTable() != null);
            if (usable) {
                resolver.addWarning("OR disjunction approximated using first satisfiable branch: " + branch);
                for (ViewPredicate p : candidate) {
                    if (p.status() != PredicateStatus.UNSUPPORTED_MANUAL) {
                        out.add(new ViewPredicate(or.toString(), p.targetTable(), p.targetColumn(), p.operator(),
                                p.literalValues(), p.rhsTable(), p.rhsColumn(), PredicateStatus.APPROXIMATED,
                                "Approximated OR branch (" + p.compiledRuleSummary() + ")"));
                    }
                }
                return;
            }
        }
        out.add(unsupported(or.toString(), "OR", "Complex OR disjunction requires manual rule authoring"));
    }

    private static void collectOrBranches(Expression expr, List<Expression> out) {
        Expression unwrapped = ViewSqlLiterals.unwrapParens(expr);
        if (unwrapped instanceof OrExpression or) {
            collectOrBranches(or.getLeftExpression(), out);
            collectOrBranches(or.getRightExpression(), out);
        } else if (unwrapped != null) {
            out.add(unwrapped);
        }
    }

    private static void handleNot(NotExpression not, ScopeResolver resolver, List<ViewPredicate> out) {
        Expression inner = ViewSqlLiterals.unwrapParens(not.getExpression());
        if (inner instanceof IsNullExpression isNull) handleIsNull(isNull, !isNull.isNot(), resolver, out);
        else if (inner instanceof EqualsTo eq) handleComparison(eq, "!=", resolver, out);
        else if (inner instanceof NotEqualsTo neq) handleComparison(neq, "=", resolver, out);
        else if (inner instanceof InExpression in) handleIn(in, !in.isNot(), resolver, out);
        else if (inner instanceof GreaterThan gt) handleComparison(gt, "<=", resolver, out);
        else if (inner instanceof GreaterThanEquals gte) handleComparison(gte, "<", resolver, out);
        else if (inner instanceof MinorThan lt) handleComparison(lt, ">=", resolver, out);
        else if (inner instanceof MinorThanEquals lte) handleComparison(lte, ">", resolver, out);
        else out.add(unsupported(not.toString(), "NOT", "Negated expression requires manual rule authoring"));
    }

    private static void handleComparison(
            ComparisonOperator cmp, String op, ScopeResolver resolver, List<ViewPredicate> out
    ) {
        String rawSql = cmp.toString();
        Expression left = ViewSqlLiterals.unwrapCasts(cmp.getLeftExpression());
        Expression right = ViewSqlLiterals.unwrapCasts(cmp.getRightExpression());
        if (isUnsupportedExpr(left) || isUnsupportedExpr(right)) {
            out.add(unsupported(rawSql, op, "Comparison with subquery/window/function requires manual rule authoring"));
            return;
        }
        ColumnRef leftCol = resolveAsColumn(left, resolver);
        ColumnRef rightCol = resolveAsColumn(right, resolver);

        if (leftCol != null && rightCol != null) {
            if (leftCol.table().id().equals(rightCol.table().id())) {
                out.add(new ViewPredicate(rawSql, leftCol.tableName(), leftCol.columnName(), op, List.of(),
                        rightCol.tableName(), rightCol.columnName(), PredicateStatus.ENFORCED,
                        "Row invariant: " + leftCol.columnName() + " " + op + " " + rightCol.columnName()));
            } else if ("=".equals(op)) {
                resolver.addImplicitInnerJoin(leftCol, rightCol, rawSql);
                out.add(new ViewPredicate(rawSql, leftCol.tableName(), leftCol.columnName(), "=", List.of(),
                        rightCol.tableName(), rightCol.columnName(), PredicateStatus.ENFORCED,
                        "Implicit INNER JOIN " + leftCol.tableName() + "." + leftCol.columnName()
                                + " = " + rightCol.tableName() + "." + rightCol.columnName()));
            } else {
                out.add(unsupported(rawSql, op, "Cross-table non-equality comparison requires manual rule authoring"));
            }
            return;
        }

        if (leftCol != null) {
            String literal = ViewSqlLiterals.extractLiteral(right);
            if (literal != null) {
                out.add(new ViewPredicate(rawSql, leftCol.tableName(), leftCol.columnName(), op, List.of(literal),
                        null, null, PredicateStatus.ENFORCED, summarizeLiteral(leftCol.columnName(), op, literal)));
                return;
            }
        } else if (rightCol != null) {
            String literal = ViewSqlLiterals.extractLiteral(left);
            if (literal != null) {
                String flipped = flipOperator(op);
                out.add(new ViewPredicate(rawSql, rightCol.tableName(), rightCol.columnName(), flipped, List.of(literal),
                        null, null, PredicateStatus.ENFORCED, summarizeLiteral(rightCol.columnName(), flipped, literal)));
                return;
            }
        }
        out.add(unsupported(rawSql, op, "Unresolved or computed comparison requires manual rule authoring"));
    }

    private static void handleIn(InExpression in, boolean negated, ScopeResolver resolver, List<ViewPredicate> out) {
        String rawSql = in.toString();
        String op = negated ? "NOT IN" : "IN";
        Expression right = in.getRightExpression();
        if (right instanceof Select) {
            out.add(unsupported(rawSql, op, "Subquery in " + op + " clause requires manual rule authoring"));
            return;
        }
        ColumnRef leftCol = resolveAsColumn(in.getLeftExpression(), resolver);
        if (leftCol == null || !(right instanceof ExpressionList<?> list) || list.isEmpty()) {
            out.add(unsupported(rawSql, op, "Unresolved " + op + " expression requires manual rule authoring"));
            return;
        }
        List<String> values = new ArrayList<>(list.size());
        for (Expression item : list) {
            String lit = ViewSqlLiterals.extractLiteral(item);
            if (lit == null) {
                out.add(unsupported(rawSql, op, "Non-literal item in " + op + " requires manual rule authoring"));
                return;
            }
            values.add(lit);
        }
        String summary = negated ? "Exclude values " + values + " on " + leftCol.columnName()
                : "CODE_SET " + values + " on " + leftCol.columnName();
        out.add(new ViewPredicate(rawSql, leftCol.tableName(), leftCol.columnName(), op, values,
                null, null, PredicateStatus.ENFORCED, summary));
    }

    private static void handleBetween(Between between, ScopeResolver resolver, List<ViewPredicate> out) {
        String rawSql = between.toString();
        if (between.isNot()) {
            out.add(unsupported(rawSql, "NOT BETWEEN", "NOT BETWEEN requires manual rule authoring"));
            return;
        }
        ColumnRef leftCol = resolveAsColumn(between.getLeftExpression(), resolver);
        String start = ViewSqlLiterals.extractLiteral(between.getBetweenExpressionStart());
        String end = ViewSqlLiterals.extractLiteral(between.getBetweenExpressionEnd());
        if (leftCol == null || start == null || end == null) {
            out.add(unsupported(rawSql, "BETWEEN", "Unresolved BETWEEN predicate requires manual rule authoring"));
            return;
        }
        out.add(new ViewPredicate(rawSql, leftCol.tableName(), leftCol.columnName(), "BETWEEN",
                List.of(start, end), null, null, PredicateStatus.ENFORCED,
                "RANGE [" + start + ", " + end + "] on " + leftCol.columnName()));
    }

    private static void handleIsNull(
            IsNullExpression isNull, boolean notNull, ScopeResolver resolver, List<ViewPredicate> out
    ) {
        String rawSql = isNull.toString();
        String op = notNull ? "IS NOT NULL" : "IS NULL";
        ColumnRef col = resolveAsColumn(isNull.getLeftExpression(), resolver);
        if (col == null) {
            out.add(unsupported(rawSql, op, "Unresolved " + op + " predicate requires manual rule authoring"));
            return;
        }
        out.add(new ViewPredicate(rawSql, col.tableName(), col.columnName(), op, List.of(), null, null,
                PredicateStatus.ENFORCED, (notNull ? "Set nullRate = 0.0 on " : "Set nullRate = 1.0 on ") + col.columnName()));
    }

    private static void handleIsBoolean(IsBooleanExpression isBool, ScopeResolver resolver, List<ViewPredicate> out) {
        String rawSql = isBool.toString();
        ColumnRef col = resolveAsColumn(isBool.getLeftExpression(), resolver);
        if (col == null) {
            out.add(unsupported(rawSql, "IS BOOLEAN", "Unresolved boolean predicate requires manual rule authoring"));
            return;
        }
        String lit = Boolean.toString(isBool.isNot() != isBool.isTrue());
        out.add(new ViewPredicate(rawSql, col.tableName(), col.columnName(), "=", List.of(lit), null, null,
                PredicateStatus.ENFORCED, "CONSTANT " + lit + " on " + col.columnName()));
    }

    private static void handleLike(
            LikeExpression like, boolean negated, ScopeResolver resolver, List<ViewPredicate> out
    ) {
        String rawSql = like.toString();
        if (negated) {
            out.add(unsupported(rawSql, "NOT LIKE", "NOT LIKE predicate requires manual rule authoring"));
            return;
        }
        ColumnRef col = resolveAsColumn(like.getLeftExpression(), resolver);
        Expression rhs = ViewSqlLiterals.unwrapCasts(like.getRightExpression());
        String pattern = rhs instanceof StringValue sv ? sv.getValue() : null;
        if (col == null || pattern == null) {
            out.add(unsupported(rawSql, "LIKE", "Unresolved LIKE predicate requires manual rule authoring"));
            return;
        }
        boolean exact = !pattern.contains("%") && !pattern.contains("_");
        boolean purePrefix = pattern.endsWith("%")
                && pattern.indexOf('%') == pattern.length() - 1
                && !pattern.contains("_");
        PredicateStatus status = (exact || purePrefix) ? PredicateStatus.ENFORCED : PredicateStatus.APPROXIMATED;
        String summary = exact
                ? "CONSTANT '" + pattern + "' on " + col.columnName()
                : (purePrefix ? "PATTERN prefix '" + pattern.substring(0, pattern.length() - 1) + "' on " + col.columnName()
                        : "Approximate PATTERN for LIKE '" + pattern + "' on " + col.columnName());
        out.add(new ViewPredicate(rawSql, col.tableName(), col.columnName(), "LIKE", List.of(pattern),
                null, null, status, summary));
    }

    private static ColumnRef resolveAsColumn(Expression raw, ScopeResolver resolver) {
        return ViewSqlLiterals.unwrapCasts(raw) instanceof Column col ? resolver.resolveColumn(col) : null;
    }

    private static boolean isUnsupportedExpr(Expression expr) {
        return expr instanceof Select || expr instanceof ExistsExpression
                || expr instanceof AnalyticExpression || expr instanceof AnyComparisonExpression
                || expr instanceof CaseExpression;
    }

    private static String cmpOperatorSymbol(ComparisonOperator cmp) {
        if (cmp instanceof EqualsTo) return "=";
        if (cmp instanceof NotEqualsTo) return "!=";
        if (cmp instanceof GreaterThan) return ">";
        if (cmp instanceof GreaterThanEquals) return ">=";
        if (cmp instanceof MinorThan) return "<";
        if (cmp instanceof MinorThanEquals) return "<=";
        return cmp.getStringExpression();
    }

    private static String flipOperator(String op) {
        return switch (op) {
            case ">" -> "<";
            case ">=" -> "<=";
            case "<" -> ">";
            case "<=" -> ">=";
            default -> op;
        };
    }

    private static String summarizeLiteral(String col, String op, String literal) {
        return switch (op) {
            case "=" -> "CONSTANT '" + literal + "' on " + col;
            case "!=" -> "Exclude '" + literal + "' on " + col;
            default -> "RANGE bound " + col + " " + op + " " + literal;
        };
    }

    static ViewPredicate unsupported(String rawSql, String op, String summary) {
        return new ViewPredicate(rawSql, null, null, op, List.of(), null, null, PredicateStatus.UNSUPPORTED_MANUAL, summary);
    }
}
