package dev.sdg.core.parser;

import dev.sdg.core.schema.CheckConstraintDef;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Extracts structured enum/code sets and numeric range bounds from SQL CHECK constraint expressions,
 * including DDL syntax as well as native system-catalog forms from PostgreSQL ({@code = ANY (ARRAY[...])},
 * {@code ::type} casts), MySQL ({@code _utf8mb4'...'}), SQL Server ({@code OR} chains), DB2, and Oracle.
 */
public final class CheckConstraintParser {

    // PostgreSQL type casts like ::character varying, ::text[], ::numeric, ::bpchar, ::double precision
    private static final Pattern PG_CAST = Pattern.compile(
            "(?i)::\\s*(?:character\\s+varying|double\\s+precision|time(?:stamp)?\\s+(?:with|without)\\s+time\\s+zone|[A-Za-z_][A-Za-z0-9_]*)(?:\\s*\\[\\s*])?");

    // MySQL charset introducers before string literals like _utf8mb4'OPEN'
    private static final Pattern MYSQL_CHARSET_PREFIX = Pattern.compile("(?i)\\b_[a-z0-9_]+(?=')");

    // Unwrap redundant parens around a single identifier or numeric literal, e.g. (tier) -> tier, (0) -> 0
    private static final Pattern PAREN_SINGLE_TOKEN = Pattern.compile(
            "\\(\\s*(?:\\[|\"|`)?([A-Za-z_][A-Za-z0-9_]*|-?\\d+(?:\\.\\d+)?)(?:\\]|\"|`)?\\s*\\)");

    // Nullable CHECK guards like "TERM_DATE IS NULL OR TERM_DATE >= HIRE_DATE" or "(X >= 0) OR X IS NULL"
    private static final Pattern LEADING_IS_NULL_OR = Pattern.compile(
            "(?i)^\\s*(?:\\[|\"|`)?[A-Za-z_][A-Za-z0-9_]*(?:\\]|\"|`)?\\s+IS\\s+NULL\\s+OR\\s+(.+)$");
    private static final Pattern TRAILING_OR_IS_NULL = Pattern.compile(
            "(?i)^(.+)\\s+OR\\s+(?:\\[|\"|`)?[A-Za-z_][A-Za-z0-9_]*(?:\\]|\"|`)?\\s+IS\\s+NULL\\s*$");

    private static final Pattern IN_PATTERN = Pattern.compile(
            "(?i)(?:\\[|\"|`)?(?<col>[A-Za-z_][A-Za-z0-9_]*)(?:\\]|\"|`)?\\s+IN\\s*\\((?<vals>[^)]+)\\)");

    private static final Pattern PG_ANY_ARRAY_PATTERN = Pattern.compile(
            "(?i)(?:\\[|\"|`)?(?<col>[A-Za-z_][A-Za-z0-9_]*)(?:\\]|\"|`)?\\s*=\\s*ANY\\s*\\(\\s*\\(?\\s*ARRAY\\s*\\[(?<vals>[^\\]]+)]\\s*\\)?\\s*\\)");

    private static final Pattern EQ_LITERAL_PATTERN = Pattern.compile(
            "(?i)^\\s*(?:\\[|\"|`)?(?<col>[A-Za-z_][A-Za-z0-9_]*)(?:\\]|\"|`)?\\s*=\\s*(?:'(?<str>[^']*(?:''[^']*)*)'|(?<num>-?\\d+(?:\\.\\d+)?))\\s*$");

    private static final Pattern BETWEEN_PATTERN = Pattern.compile(
            "(?i)(?:\\[|\"|`)?(?<col>[A-Za-z_][A-Za-z0-9_]*)(?:\\]|\"|`)?\\s+BETWEEN\\s+(?<min>-?\\d+(?:\\.\\d+)?)\\s+AND\\s+(?<max>-?\\d+(?:\\.\\d+)?)");

    private static final Pattern GE_PATTERN = Pattern.compile(
            "(?i)(?:\\[|\"|`)?(?<col>[A-Za-z_][A-Za-z0-9_]*)(?:\\]|\"|`)?\\s*(?<op>>=|>)\\s*(?<min>-?\\d+(?:\\.\\d+)?)");

    private static final Pattern LE_PATTERN = Pattern.compile(
            "(?i)(?:\\[|\"|`)?(?<col>[A-Za-z_][A-Za-z0-9_]*)(?:\\]|\"|`)?\\s*(?<op><=|<)\\s*(?<max>-?\\d+(?:\\.\\d+)?)");

    private static final Pattern COL_COMPARISON_PATTERN = Pattern.compile(
            "(?i)^\\s*(?:\\[|\"|`)?(?<lhs>[A-Za-z_][A-Za-z0-9_]*)(?:\\]|\"|`)?\\s*(?<op>>=|<=|>|<)\\s*(?:\\[|\"|`)?(?<rhs>[A-Za-z_][A-Za-z0-9_]*)(?:\\]|\"|`)?\\s*$");

    private static final java.util.Set<String> SQL_LITERAL_KEYWORDS = java.util.Set.of(
            "NULL", "TRUE", "FALSE", "CURRENT_DATE", "CURRENT_TIMESTAMP", "CURRENT_TIME", "NOW"
    );

    private static final Pattern QUOTED_OR_NUM = Pattern.compile("'([^']*(?:''[^']*)*)'|(-?\\d+(?:\\.\\d+)?)");

    private CheckConstraintParser() {}

    public static CheckConstraintDef parse(String name, String rawExpression) {
        String raw = stripOuterParens(rawExpression == null ? "" : rawExpression.trim());
        String expr = normalizeCatalogExpression(raw);

        // 1. Standard SQL IN (...)
        Matcher inMatcher = IN_PATTERN.matcher(expr);
        if (inMatcher.find()) {
            String col = inMatcher.group("col");
            List<String> values = extractLiterals(inMatcher.group("vals"));
            if (!values.isEmpty()) {
                return new CheckConstraintDef(name, raw, col, values, null, null);
            }
        }

        // 2. PostgreSQL catalog form: col = ANY (ARRAY['A', 'B', ...])
        Matcher pgAnyMatcher = PG_ANY_ARRAY_PATTERN.matcher(expr);
        if (pgAnyMatcher.find()) {
            String col = pgAnyMatcher.group("col");
            List<String> values = extractLiterals(pgAnyMatcher.group("vals"));
            if (!values.isEmpty()) {
                return new CheckConstraintDef(name, raw, col, values, null, null);
            }
        }

        // 3. SQL Server / generic OR chain: col = 'A' OR col = 'B' ...
        CheckConstraintDef orChain = tryParseOrEqualityChain(name, raw, expr);
        if (orChain != null) {
            return orChain;
        }

        // 4. BETWEEN min AND max
        Matcher betweenMatcher = BETWEEN_PATTERN.matcher(expr);
        if (betweenMatcher.find()) {
            String col = betweenMatcher.group("col");
            BigDecimal min = new BigDecimal(betweenMatcher.group("min"));
            BigDecimal max = new BigDecimal(betweenMatcher.group("max"));
            return new CheckConstraintDef(name, raw, col, List.of(), min, max);
        }

        // 5. Two-column comparison: e.g. promised_date >= order_date, end_ts > start_ts
        Matcher colCmp = COL_COMPARISON_PATTERN.matcher(expr);
        if (colCmp.matches()) {
            String lhs = colCmp.group("lhs");
            String rhs = colCmp.group("rhs");
            String op = colCmp.group("op");
            if (!lhs.equalsIgnoreCase(rhs)
                    && !SQL_LITERAL_KEYWORDS.contains(lhs.toUpperCase(java.util.Locale.ROOT))
                    && !SQL_LITERAL_KEYWORDS.contains(rhs.toUpperCase(java.util.Locale.ROOT))) {
                return new CheckConstraintDef(name, raw, lhs, List.of(), null, null, rhs, op);
            }
        }

        // 6. Numeric lower/upper comparisons (>=, >, <=, <)
        String col = null;
        BigDecimal min = null;
        boolean minStrict = false;
        BigDecimal max = null;
        boolean maxStrict = false;

        Matcher geMatcher = GE_PATTERN.matcher(expr);
        if (geMatcher.find()) {
            col = geMatcher.group("col");
            min = new BigDecimal(geMatcher.group("min"));
            minStrict = ">".equals(geMatcher.group("op"));
        }
        Matcher leMatcher = LE_PATTERN.matcher(expr);
        if (leMatcher.find()) {
            String leCol = leMatcher.group("col");
            if (col == null || col.equalsIgnoreCase(leCol)) {
                col = leCol;
                max = new BigDecimal(leMatcher.group("max"));
                maxStrict = "<".equals(leMatcher.group("op"));
            }
        }

        // Nudge strict > / < bounds inward so edge-case boundary generation never violates strict inequality
        if (min != null && minStrict) {
            BigDecimal step = (max != null && max.subtract(min).compareTo(BigDecimal.ONE) <= 0)
                    ? new BigDecimal("0.01")
                    : BigDecimal.ONE;
            min = min.add(step);
        }
        if (max != null && maxStrict) {
            BigDecimal step = (min != null && max.subtract(min).compareTo(BigDecimal.ONE) <= 0)
                    ? new BigDecimal("0.01")
                    : BigDecimal.ONE;
            max = max.subtract(step);
        }

        return new CheckConstraintDef(name, raw, col, List.of(), min, max);
    }

    private static String normalizeCatalogExpression(String raw) {
        String s = PG_CAST.matcher(raw).replaceAll("");
        s = MYSQL_CHARSET_PREFIX.matcher(s).replaceAll("");
        // Iteratively unwrap single-token parens like ((tier)) -> tier and (0) -> 0
        for (int i = 0; i < 4; i++) {
            String next = PAREN_SINGLE_TOKEN.matcher(s).replaceAll("$1");
            if (next.equals(s)) break;
            s = next;
        }
        s = stripOuterParens(s.trim());
        // Strip nullable CHECK guards such as "TERM_DATE IS NULL OR TERM_DATE >= HIRE_DATE"
        Matcher leadNull = LEADING_IS_NULL_OR.matcher(s);
        if (leadNull.matches()) {
            s = stripOuterParens(leadNull.group(1).trim());
        } else {
            Matcher trailNull = TRAILING_OR_IS_NULL.matcher(s);
            if (trailNull.matches()) {
                s = stripOuterParens(trailNull.group(1).trim());
            }
        }
        return s;
    }

    private static List<String> extractLiterals(String valsRaw) {
        List<String> values = new ArrayList<>();
        Matcher valMatcher = QUOTED_OR_NUM.matcher(valsRaw);
        while (valMatcher.find()) {
            if (valMatcher.group(1) != null) {
                values.add(valMatcher.group(1).replace("''", "'"));
            } else if (valMatcher.group(2) != null) {
                values.add(valMatcher.group(2));
            }
        }
        return values;
    }

    private static CheckConstraintDef tryParseOrEqualityChain(String name, String raw, String expr) {
        String[] parts = expr.split("(?i)\\s+OR\\s+");
        if (parts.length < 2) return null;
        String targetCol = null;
        List<String> values = new ArrayList<>();
        for (String part : parts) {
            String cleaned = stripOuterParens(part.trim());
            Matcher m = EQ_LITERAL_PATTERN.matcher(cleaned);
            if (!m.matches()) return null;
            String c = m.group("col");
            if (targetCol == null) {
                targetCol = c;
            } else if (!targetCol.equalsIgnoreCase(c)) {
                return null;
            }
            String val = m.group("str") != null ? m.group("str").replace("''", "'") : m.group("num");
            values.add(val);
        }
        return new CheckConstraintDef(name, raw, targetCol, values, null, null);
    }

    private static String stripOuterParens(String expr) {
        String s = expr;
        while (s.startsWith("(") && s.endsWith(")") && isBalancedOuterParens(s)) {
            s = s.substring(1, s.length() - 1).trim();
        }
        return s;
    }

    private static boolean isBalancedOuterParens(String s) {
        int depth = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '(') depth++;
            else if (c == ')') {
                depth--;
                if (depth == 0 && i < s.length() - 1) {
                    return false;
                }
            }
        }
        return depth == 0;
    }
}
