package dev.sdg.core.view;

import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.generator.DynamicDateParser;
import net.sf.jsqlparser.expression.BooleanValue;
import net.sf.jsqlparser.expression.CastExpression;
import net.sf.jsqlparser.expression.DateTimeLiteralExpression;
import net.sf.jsqlparser.expression.DateValue;
import net.sf.jsqlparser.expression.DoubleValue;
import net.sf.jsqlparser.expression.Expression;
import net.sf.jsqlparser.expression.Function;
import net.sf.jsqlparser.expression.IntervalExpression;
import net.sf.jsqlparser.expression.LongValue;
import net.sf.jsqlparser.expression.SignedExpression;
import net.sf.jsqlparser.expression.StringValue;
import net.sf.jsqlparser.expression.TimeKeyExpression;
import net.sf.jsqlparser.expression.TimestampValue;
import net.sf.jsqlparser.expression.operators.arithmetic.Addition;
import net.sf.jsqlparser.expression.operators.arithmetic.Subtraction;
import net.sf.jsqlparser.expression.operators.relational.ParenthesedExpressionList;
import net.sf.jsqlparser.schema.Column;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeParseException;
import java.util.Locale;

/**
 * Shared SQL literal extraction, identifier cleaning, value comparison, and wildcard matching
 * utilities for {@code dev.sdg.core.view}. Uses linear scans only (no backtracking regexes).
 */
final class ViewSqlLiterals {

    private ViewSqlLiterals() {}

    static Expression unwrapParens(Expression expr) {
        Expression cur = expr;
        while (cur instanceof ParenthesedExpressionList<?> pel && pel.size() == 1
                && pel.getFirst() instanceof Expression inner) {
            cur = inner;
        }
        return cur;
    }

    static Expression unwrapCasts(Expression expr) {
        Expression cur = unwrapParens(expr);
        while (cur instanceof CastExpression cast) {
            cur = unwrapParens(cast.getLeftExpression());
        }
        return cur;
    }

    static String extractNumericLiteral(Expression raw) {
        Expression cur = unwrapCasts(raw);
        if (cur instanceof LongValue lv) return lv.getStringValue();
        if (cur instanceof DoubleValue dv) return BigDecimal.valueOf(dv.getValue()).stripTrailingZeros().toPlainString();
        if (cur instanceof SignedExpression se) {
            String inner = extractNumericLiteral(se.getExpression());
            if (inner == null) return null;
            return se.getSign() == '-' ? (inner.startsWith("-") ? inner.substring(1) : "-" + inner) : inner;
        }
        return null;
    }

    static String extractLiteral(Expression raw) {
        Expression cur = unwrapCasts(raw);
        if (cur == null) return null;
        String num = extractNumericLiteral(cur);
        if (num != null) return num;
        if (cur instanceof StringValue sv) return sv.getValue();
        if (cur instanceof BooleanValue bv) return Boolean.toString(bv.getValue());
        if (cur instanceof DateValue dv && dv.getValue() != null) return dv.getValue().toLocalDate().toString();
        if (cur instanceof TimestampValue tv && tv.getValue() != null) return tv.getValue().toLocalDateTime().toString();
        if (cur instanceof DateTimeLiteralExpression dt && dt.getValue() != null) return stripSingleQuotes(dt.getValue().trim());
        if (cur instanceof TimeKeyExpression tk && tk.getStringValue() != null) return normalizeDateAnchor(tk.getStringValue());
        if (cur instanceof Function fn && (fn.getParameters() == null || fn.getParameters().isEmpty())) {
            return normalizeDateAnchor(fn.getName());
        }
        if (cur instanceof Addition add) return extractDateArithmetic(add.getLeftExpression(), add.getRightExpression(), '+');
        if (cur instanceof Subtraction sub) return extractDateArithmetic(sub.getLeftExpression(), sub.getRightExpression(), '-');
        if (cur instanceof Column col && col.getTable() == null && col.getColumnName() != null) {
            String upper = col.getUnquotedColumnName().trim().toUpperCase(Locale.ROOT);
            if ("TRUE".equals(upper) || "FALSE".equals(upper)) return upper.toLowerCase(Locale.ROOT);
            return normalizeDateAnchor(upper);
        }
        return null;
    }

    private static String extractDateArithmetic(Expression leftExpr, Expression rightExpr, char sign) {
        String anchor = extractLiteral(leftExpr);
        if (!"TODAY".equals(anchor) && !"NOW".equals(anchor)) return null;
        Expression rhs = unwrapCasts(rightExpr);
        if (rhs instanceof LongValue lv) return anchor + sign + lv.getValue() + "d";
        if (rhs instanceof IntervalExpression iv) {
            String qty = iv.getParameter() != null ? iv.getParameter()
                    : (iv.getExpression() != null ? extractLiteral(iv.getExpression()) : null);
            String unit = iv.getIntervalType() != null ? iv.getIntervalType()
                    : (iv.getIntervalQualifier() != null ? iv.getIntervalQualifier().toString() : null);
            if (qty != null) {
                String clean = stripSingleQuotes(qty.trim());
                int space = clean.indexOf(' ');
                String amount = space > 0 ? clean.substring(0, space).trim() : clean;
                if (unit == null && space > 0) unit = clean.substring(space + 1).trim();
                String suffix = mapIntervalUnit(unit);
                if (isDigits(amount) && suffix != null) return anchor + sign + amount + suffix;
            }
        }
        return null;
    }

    private static String mapIntervalUnit(String rawUnit) {
        if (rawUnit == null || rawUnit.isBlank()) return "d";
        return switch (rawUnit.trim().toUpperCase(Locale.ROOT)) {
            case "DAY", "DAYS", "D" -> "d";
            case "WEEK", "WEEKS", "W" -> "w";
            case "MONTH", "MONTHS", "MON", "M" -> "m";
            case "YEAR", "YEARS", "YR", "Y" -> "y";
            case "HOUR", "HOURS", "HR", "H" -> "h";
            case "MINUTE", "MINUTES", "MIN" -> "min";
            default -> null;
        };
    }

    private static String normalizeDateAnchor(String rawName) {
        if (rawName == null) return null;
        return switch (rawName.trim().toUpperCase(Locale.ROOT)) {
            case "CURRENT_DATE", "CURDATE", "SYSDATE", "TODAY" -> "TODAY";
            case "CURRENT_TIMESTAMP", "NOW", "GETDATE", "LOCALTIMESTAMP" -> "NOW";
            default -> null;
        };
    }

    static String cleanIdentifier(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        if (s.length() >= 2) {
            char f = s.charAt(0);
            char l = s.charAt(s.length() - 1);
            if ((f == '"' && l == '"') || (f == '`' && l == '`') || (f == '[' && l == ']')) {
                return s.substring(1, s.length() - 1).trim();
            }
        }
        return s;
    }

    static BigDecimal tryBigDecimal(Object val) {
        if (val == null) return null;
        if (val instanceof BigDecimal bd) return bd;
        if (val instanceof Integer i) return BigDecimal.valueOf(i);
        if (val instanceof Long l) return BigDecimal.valueOf(l);
        if (val instanceof Number n) return BigDecimal.valueOf(n.doubleValue());
        String s = val.toString().trim();
        if (s.isEmpty()) return null;
        try {
            return new BigDecimal(s);
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    static LocalDate parseDateSafe(Object val, LocalDate refDate) {
        if (val == null) return null;
        if (val instanceof LocalDate ld) return ld;
        if (val instanceof LocalDateTime ldt) return ldt.toLocalDate();
        String s = val.toString().trim();
        if (!DynamicDateParser.isValid(s)) return null;
        try {
            return DynamicDateParser.parseDate(s, refDate);
        } catch (IllegalArgumentException | DateTimeParseException ignored) {
            return null;
        }
    }

    static LocalDateTime parseDateTimeSafe(Object val, LocalDate refDate) {
        if (val == null) return null;
        if (val instanceof LocalDateTime ldt) return ldt;
        if (val instanceof LocalDate ld) return ld.atStartOfDay();
        String s = val.toString().trim();
        if (!DynamicDateParser.isValid(s)) return null;
        try {
            return DynamicDateParser.parseDateTime(s, LocalDateTime.of(refDate, LocalTime.NOON), LocalTime.MIDNIGHT);
        } catch (IllegalArgumentException | DateTimeParseException ignored) {
            return null;
        }
    }

    static LocalDate resolveReferenceDate(ProjectConfig config) {
        if (config != null && config.getReferenceDate() != null && !config.getReferenceDate().isBlank()
                && DynamicDateParser.isValid(config.getReferenceDate())) {
            return DynamicDateParser.parseDate(config.getReferenceDate(), LocalDate.now());
        }
        return LocalDate.now();
    }

    static boolean valuesEqual(Object a, Object b) {
        return a != null && b != null && compareValues(a, b, LocalDate.now()) == 0;
    }

    static int compareValues(Object a, Object b, LocalDate refDate) {
        BigDecimal na = tryBigDecimal(a);
        BigDecimal nb = tryBigDecimal(b);
        if (na != null && nb != null) return na.compareTo(nb);

        if (a instanceof LocalDateTime ldtA) {
            LocalDateTime ldtB = parseDateTimeSafe(b, refDate);
            if (ldtB != null) return ldtA.compareTo(ldtB);
        }
        if (a instanceof LocalDate ldA) {
            LocalDate ldB = parseDateSafe(b, refDate);
            if (ldB != null) return ldA.compareTo(ldB);
        }
        if (a instanceof Boolean boolA) {
            return Boolean.compare(boolA, Boolean.parseBoolean(b.toString().trim()));
        }
        return a.toString().compareTo(b.toString());
    }

    static boolean sqlLikeMatches(String text, String pattern) {
        int ti = 0, pi = 0, starPi = -1, starTi = 0;
        int tLen = text.length(), pLen = pattern.length();
        while (ti < tLen) {
            if (pi < pLen && (pattern.charAt(pi) == '_' || pattern.charAt(pi) == text.charAt(ti))) {
                pi++;
                ti++;
            } else if (pi < pLen && pattern.charAt(pi) == '%') {
                starPi = pi++;
                starTi = ti;
            } else if (starPi != -1) {
                pi = starPi + 1;
                ti = ++starTi;
            } else {
                return false;
            }
        }
        while (pi < pLen && pattern.charAt(pi) == '%') pi++;
        return pi == pLen;
    }

    static int findKeyword(String upper, String kw, int start) {
        int len = kw.length();
        int idx = upper.indexOf(kw, start);
        while (idx >= 0) {
            boolean leftOk = idx == 0 || !isIdentChar(upper.charAt(idx - 1));
            boolean rightOk = idx + len >= upper.length() || !isIdentChar(upper.charAt(idx + len));
            if (leftOk && rightOk) return idx;
            idx = upper.indexOf(kw, idx + 1);
        }
        return -1;
    }

    static boolean isIdentChar(char c) {
        return Character.isLetterOrDigit(c) || c == '_';
    }

    static String normalizeCreateViewSql(String sql) {
        String upper = sql.toUpperCase(Locale.ROOT);
        if (!upper.startsWith("CREATE ")) return null;
        int viewIdx = findKeyword(upper, "VIEW", 6);
        if (viewIdx < 0) return null;
        int asIdx = findKeyword(upper, "AS", viewIdx + 4);
        if (asIdx < 0) return null;

        String nameAndCols = sql.substring(viewIdx + 4, asIdx).trim();
        if (nameAndCols.toUpperCase(Locale.ROOT).startsWith("IF NOT EXISTS ")) {
            nameAndCols = nameAndCols.substring("IF NOT EXISTS ".length()).trim();
        }
        String body = stripTrailingViewOptions(sql.substring(asIdx + 2).trim());
        return "CREATE VIEW " + nameAndCols + " AS " + body;
    }

    private static String stripTrailingViewOptions(String body) {
        String trimmed = body.trim();
        String upper = trimmed.toUpperCase(Locale.ROOT);
        String[] suffixes = {
                "WITH CASCADED CHECK OPTION", "WITH LOCAL CHECK OPTION", "WITH CHECK OPTION",
                "WITH READ ONLY", "WITH NO DATA", "WITH DATA"
        };
        for (String suffix : suffixes) {
            if (upper.endsWith(suffix)) {
                return trimmed.substring(0, trimmed.length() - suffix.length()).trim();
            }
        }
        return trimmed;
    }

    static String extractSingleStatement(String sql) {
        boolean inSingle = false;
        int end = sql.length();
        for (int i = 0; i < sql.length(); i++) {
            char c = sql.charAt(i);
            if (c == '\'') {
                inSingle = !inSingle;
            } else if (c == ';' && !inSingle) {
                String rest = sql.substring(i + 1).trim();
                if (!rest.isEmpty() && !rest.equals(";")) {
                    throw new IllegalArgumentException(
                            "Multiple SQL statements are not allowed; provide a single SELECT or CREATE VIEW statement");
                }
                end = i;
                break;
            }
        }
        String single = sql.substring(0, end).trim();
        if (single.isEmpty()) throw new IllegalArgumentException("View SQL must not be blank");
        return single;
    }

    static String stripComments(String sql) {
        StringBuilder sb = new StringBuilder(sql.length());
        boolean inSingle = false;
        int n = sql.length();
        for (int i = 0; i < n; i++) {
            char c = sql.charAt(i);
            if (c == '\'') {
                inSingle = !inSingle;
                sb.append(c);
            } else if (!inSingle && c == '-' && i + 1 < n && sql.charAt(i + 1) == '-') {
                i += 2;
                while (i < n && sql.charAt(i) != '\n' && sql.charAt(i) != '\r') i++;
                sb.append(' ');
            } else if (!inSingle && c == '/' && i + 1 < n && sql.charAt(i + 1) == '*') {
                i += 2;
                while (i + 1 < n && !(sql.charAt(i) == '*' && sql.charAt(i + 1) == '/')) i++;
                i++;
                sb.append(' ');
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    static boolean containsWithRecursive(String sql) {
        String upper = sql.toUpperCase(Locale.ROOT);
        int idx = findKeyword(upper, "WITH", 0);
        if (idx < 0) return false;
        int pos = idx + 4;
        while (pos < upper.length() && Character.isWhitespace(upper.charAt(pos))) pos++;
        return upper.startsWith("RECURSIVE", pos)
                && (pos + 9 == upper.length() || !isIdentChar(upper.charAt(pos + 9)));
    }

    static boolean referencesIdentifier(String sql, String ident) {
        return sql != null && ident != null && !ident.isBlank()
                && findKeyword(sql.toUpperCase(Locale.ROOT), ident.toUpperCase(Locale.ROOT), 0) >= 0;
    }

    private static String stripSingleQuotes(String s) {
        return (s.length() >= 2 && s.charAt(0) == '\'' && s.charAt(s.length() - 1) == '\'')
                ? s.substring(1, s.length() - 1)
                : s;
    }

    private static boolean isDigits(String s) {
        if (s == null || s.isEmpty()) return false;
        for (int i = 0; i < s.length(); i++) {
            if (!Character.isDigit(s.charAt(i))) return false;
        }
        return true;
    }
}
