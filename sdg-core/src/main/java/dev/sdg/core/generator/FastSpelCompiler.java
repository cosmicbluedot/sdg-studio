package dev.sdg.core.generator;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Zero-allocation, strictly read-only fast-path compiler for common safe SpEL expressions over
 * {@code #row['col']} and {@code #parent['col']}.
 * <p>
 * Any expression outside this pure read-only subset returns {@code null} and falls back to
 * Spring's compiled {@link org.springframework.expression.Expression} evaluated with
 * {@code SimpleEvaluationContext.forReadOnlyDataBinding()}.
 */
final class FastSpelCompiler {

    @FunctionalInterface
    interface FastEvaluator {
        Object eval(Map<String, Object> row, ParentContext parentCtx);
    }

    private static final String REF_GROUP = "#(row|parent)\\s*\\[\\s*['\"]([A-Za-z0-9_\\-.]+)['\"]\\s*\\]";
    private static final Pattern SINGLE_REF = Pattern.compile("^\\s*" + REF_GROUP + "\\s*$");
    private static final Pattern CMP_REF_STR = Pattern.compile(
            "^\\s*" + REF_GROUP + "\\s*(==|!=)\\s*'([^']*)'\\s*$");
    private static final Pattern CMP_REF_NULL = Pattern.compile(
            "^\\s*" + REF_GROUP + "\\s*(==|!=)\\s*null\\s*$");
    private static final Pattern CMP_REF_NUM = Pattern.compile(
            "^\\s*" + REF_GROUP + "\\s*(==|!=|>=|<=|>|<)\\s*(-?\\d+(?:\\.\\d+)?)\\s*$");
    private static final Pattern CMP_REF_REF = Pattern.compile(
            "^\\s*" + REF_GROUP + "\\s*(==|!=|>=|<=|>|<)\\s*" + REF_GROUP + "\\s*$");
    private static final Pattern ARITH_REF_REF = Pattern.compile(
            "^\\s*" + REF_GROUP + "\\s*([+\\-*])\\s*" + REF_GROUP + "\\s*$");
    private static final Pattern ARITH_REF_NUM = Pattern.compile(
            "^\\s*" + REF_GROUP + "\\s*([+\\-*])\\s*(-?\\d+(?:\\.\\d+)?)\\s*$");

    private FastSpelCompiler() {}

    static FastEvaluator tryCompile(String expressionText) {
        return tryCompileForLayout(expressionText, null);
    }

    /**
     * Compiles a strictly table-scoped ordinal-bound evaluator against {@code layout}.
     * Callers MUST NOT store layout-bound evaluators in any global expression-text cache.
     */
    static FastEvaluator tryCompileForLayout(String expressionText, TableColumnLayout layout) {
        if (expressionText == null) return null;
        String expr = expressionText.trim();
        if (expr.isEmpty()) return null;

        // Conjunctions / disjunctions without parentheses or mixed operators
        boolean hasAnd = expr.contains("&&");
        boolean hasOr = expr.contains("||");
        if (hasAnd && hasOr) return null;
        if (hasAnd || hasOr) {
            if (expr.indexOf('(') >= 0 || expr.indexOf(')') >= 0) return null;
            String op = hasAnd ? "&&" : "||";
            List<String> parts = splitOutsideQuotes(expr, op);
            if (parts.size() < 2) return null;
            FastEvaluator[] compiled = new FastEvaluator[parts.size()];
            for (int i = 0; i < parts.size(); i++) {
                FastEvaluator sub = compileAtom(parts.get(i).trim(), layout);
                if (sub == null) return null;
                compiled[i] = sub;
            }
            if (hasAnd) {
                return (row, pCtx) -> {
                    for (int i = 0; i < compiled.length; i++) {
                        if (!toBool(compiled[i].eval(row, pCtx))) return Boolean.FALSE;
                    }
                    return Boolean.TRUE;
                };
            }
            return (row, pCtx) -> {
                for (int i = 0; i < compiled.length; i++) {
                    if (toBool(compiled[i].eval(row, pCtx))) return Boolean.TRUE;
                }
                return Boolean.FALSE;
            };
        }
        return compileAtom(expr, layout);
    }

    private static FastEvaluator compileAtom(String expr, TableColumnLayout layout) {
        Matcher m = SINGLE_REF.matcher(expr);
        if (m.matches()) {
            boolean fromParent = "parent".equals(m.group(1));
            String col = m.group(2);
            int idx = (!fromParent && layout != null) ? layout.indexOf(col) : -1;
            return (row, pCtx) -> readCol(fromParent, col, idx, row, pCtx);
        }

        m = CMP_REF_STR.matcher(expr);
        if (m.matches()) {
            boolean fromParent = "parent".equals(m.group(1));
            String col = m.group(2);
            int idx = (!fromParent && layout != null) ? layout.indexOf(col) : -1;
            boolean eq = "==".equals(m.group(3));
            String lit = m.group(4);
            return (row, pCtx) -> {
                Object val = readCol(fromParent, col, idx, row, pCtx);
                boolean matched = lit.equals(val);
                return eq ? matched : !matched;
            };
        }

        m = CMP_REF_NULL.matcher(expr);
        if (m.matches()) {
            boolean fromParent = "parent".equals(m.group(1));
            String col = m.group(2);
            int idx = (!fromParent && layout != null) ? layout.indexOf(col) : -1;
            boolean eq = "==".equals(m.group(3));
            return (row, pCtx) -> {
                Object val = readCol(fromParent, col, idx, row, pCtx);
                return eq ? (val == null) : (val != null);
            };
        }

        m = CMP_REF_NUM.matcher(expr);
        if (m.matches()) {
            boolean fromParent = "parent".equals(m.group(1));
            String col = m.group(2);
            int idx = (!fromParent && layout != null) ? layout.indexOf(col) : -1;
            String op = m.group(3);
            BigDecimal rhs = new BigDecimal(m.group(4));
            return (row, pCtx) -> compareWithOp(readCol(fromParent, col, idx, row, pCtx), rhs, op);
        }

        m = CMP_REF_REF.matcher(expr);
        if (m.matches()) {
            boolean lhsParent = "parent".equals(m.group(1));
            String lhsCol = m.group(2);
            int lhsIdx = (!lhsParent && layout != null) ? layout.indexOf(lhsCol) : -1;
            String op = m.group(3);
            boolean rhsParent = "parent".equals(m.group(4));
            String rhsCol = m.group(5);
            int rhsIdx = (!rhsParent && layout != null) ? layout.indexOf(rhsCol) : -1;
            return (row, pCtx) -> compareWithOp(
                    readCol(lhsParent, lhsCol, lhsIdx, row, pCtx),
                    readCol(rhsParent, rhsCol, rhsIdx, row, pCtx),
                    op
            );
        }

        m = ARITH_REF_REF.matcher(expr);
        if (m.matches()) {
            boolean lhsParent = "parent".equals(m.group(1));
            String lhsCol = m.group(2);
            int lhsIdx = (!lhsParent && layout != null) ? layout.indexOf(lhsCol) : -1;
            char op = m.group(3).charAt(0);
            boolean rhsParent = "parent".equals(m.group(4));
            String rhsCol = m.group(5);
            int rhsIdx = (!rhsParent && layout != null) ? layout.indexOf(rhsCol) : -1;
            return (row, pCtx) -> computeArithmetic(
                    readCol(lhsParent, lhsCol, lhsIdx, row, pCtx),
                    readCol(rhsParent, rhsCol, rhsIdx, row, pCtx),
                    op
            );
        }

        m = ARITH_REF_NUM.matcher(expr);
        if (m.matches()) {
            boolean lhsParent = "parent".equals(m.group(1));
            String lhsCol = m.group(2);
            int lhsIdx = (!lhsParent && layout != null) ? layout.indexOf(lhsCol) : -1;
            char op = m.group(3).charAt(0);
            String numText = m.group(4);
            Number rhs = numText.contains(".") ? Double.valueOf(numText) : parseIntOrLong(numText);
            return (row, pCtx) -> computeArithmetic(readCol(lhsParent, lhsCol, lhsIdx, row, pCtx), rhs, op);
        }

        return null;
    }

    private static Object readCol(
            boolean fromParent, String col, int colIdx, Map<String, Object> row, ParentContext pCtx
    ) {
        if (!fromParent && colIdx >= 0) {
            if (row instanceof IndexedRow ir) {
                return ir.getByIndex(colIdx);
            }
            if (row instanceof FrozenIndexedRow fr) {
                return fr.getByIndex(colIdx);
            }
        }
        Map<String, Object> target = fromParent
                ? (pCtx != null ? pCtx.drivingParent() : Map.of())
                : row;
        return CaseInsensitiveRowView.getCI(target, col);
    }

    private static Boolean compareWithOp(Object a, Object b, String op) {
        if ("==".equals(op)) return valuesEqual(a, b);
        if ("!=".equals(op)) return !valuesEqual(a, b);
        if (a == null || b == null) return Boolean.FALSE;
        Integer cmp = compareNonNull(a, b);
        if (cmp == null) return Boolean.FALSE;
        return switch (op) {
            case ">" -> cmp > 0;
            case ">=" -> cmp >= 0;
            case "<" -> cmp < 0;
            case "<=" -> cmp <= 0;
            default -> Boolean.FALSE;
        };
    }

    private static boolean valuesEqual(Object a, Object b) {
        if (a == b) return true;
        if (a == null || b == null) return false;
        if (a instanceof Number na && b instanceof Number nb) {
            if (isIntegral(a) && isIntegral(b)) {
                return na.longValue() == nb.longValue();
            }
            if ((a instanceof Double || a instanceof Float) && (b instanceof Double || b instanceof Float)) {
                return Double.compare(na.doubleValue(), nb.doubleValue()) == 0;
            }
            BigDecimal da = toBigDecimal(a);
            BigDecimal db = toBigDecimal(b);
            if (da != null && db != null) return da.compareTo(db) == 0;
        }
        return a.equals(b);
    }

    @SuppressWarnings("unchecked")
    private static Integer compareNonNull(Object a, Object b) {
        if (a instanceof Number na && b instanceof Number nb) {
            if (isIntegral(a) && isIntegral(b)) {
                return Long.compare(na.longValue(), nb.longValue());
            }
            if ((a instanceof Double || a instanceof Float) && (b instanceof Double || b instanceof Float)) {
                return Double.compare(na.doubleValue(), nb.doubleValue());
            }
            BigDecimal da = toBigDecimal(a);
            BigDecimal db = toBigDecimal(b);
            if (da != null && db != null) return da.compareTo(db);
        }
        if (a instanceof LocalDate la && b instanceof LocalDateTime lb) {
            return la.compareTo(lb.toLocalDate());
        }
        if (a instanceof LocalDateTime la && b instanceof LocalDate lb) {
            return la.toLocalDate().compareTo(lb);
        }
        if (a instanceof Comparable<?> ca && a.getClass().isInstance(b)) {
            return ((Comparable<Object>) ca).compareTo(b);
        }
        return null;
    }

    private static boolean isIntegral(Object val) {
        return val instanceof Integer || val instanceof Long || val instanceof Short || val instanceof Byte;
    }

    private static Object computeArithmetic(Object a, Object b, char op) {
        if (a == null || b == null) {
            if (op == '+' && (a instanceof String || b instanceof String)) {
                return String.valueOf(a) + String.valueOf(b);
            }
            return null;
        }
        if (op == '+' && (a instanceof String || b instanceof String)) {
            return a.toString() + b.toString();
        }
        if (a instanceof BigDecimal || b instanceof BigDecimal) {
            BigDecimal da = toBigDecimal(a);
            BigDecimal db = toBigDecimal(b);
            if (da == null || db == null) return null;
            return switch (op) {
                case '+' -> da.add(db);
                case '-' -> da.subtract(db);
                case '*' -> da.multiply(db);
                default -> null;
            };
        }
        if (a instanceof Double || b instanceof Double || a instanceof Float || b instanceof Float) {
            double da = ((Number) a).doubleValue();
            double db = ((Number) b).doubleValue();
            return switch (op) {
                case '+' -> da + db;
                case '-' -> da - db;
                case '*' -> da * db;
                default -> null;
            };
        }
        if (a instanceof Long || b instanceof Long) {
            long la = ((Number) a).longValue();
            long lb = ((Number) b).longValue();
            return switch (op) {
                case '+' -> la + lb;
                case '-' -> la - lb;
                case '*' -> la * lb;
                default -> null;
            };
        }
        if (a instanceof Number na && b instanceof Number nb) {
            int ia = na.intValue();
            int ib = nb.intValue();
            return switch (op) {
                case '+' -> ia + ib;
                case '-' -> ia - ib;
                case '*' -> ia * ib;
                default -> null;
            };
        }
        return null;
    }

    private static BigDecimal toBigDecimal(Object val) {
        if (val instanceof BigDecimal bd) return bd;
        if (val instanceof Integer i) return BigDecimal.valueOf(i);
        if (val instanceof Long l) return BigDecimal.valueOf(l);
        if (val instanceof Short s) return BigDecimal.valueOf(s);
        if (val instanceof Byte b) return BigDecimal.valueOf(b);
        if (val instanceof Number n) return BigDecimal.valueOf(n.doubleValue());
        return null;
    }

    private static Number parseIntOrLong(String text) {
        long val = Long.parseLong(text);
        if (val >= Integer.MIN_VALUE && val <= Integer.MAX_VALUE) {
            return Integer.valueOf((int) val);
        }
        return Long.valueOf(val);
    }

    private static boolean toBool(Object val) {
        if (val instanceof Boolean b) return b;
        if (val instanceof Number n) return n.doubleValue() != 0.0;
        if (val instanceof String s) return Boolean.parseBoolean(s.trim());
        return false;
    }

    private static List<String> splitOutsideQuotes(String expr, String op) {
        List<String> parts = new ArrayList<>(4);
        boolean inSingle = false;
        boolean inDouble = false;
        int start = 0;
        int len = expr.length();
        for (int i = 0; i < len; i++) {
            char c = expr.charAt(i);
            if (c == '\'' && !inDouble) {
                inSingle = !inSingle;
            } else if (c == '"' && !inSingle) {
                inDouble = !inDouble;
            } else if (!inSingle && !inDouble && i + op.length() <= len && expr.startsWith(op, i)) {
                parts.add(expr.substring(start, i));
                i += op.length() - 1;
                start = i + 1;
            }
        }
        parts.add(expr.substring(start));
        return parts;
    }
}
