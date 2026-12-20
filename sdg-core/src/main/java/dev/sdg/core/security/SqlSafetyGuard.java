package dev.sdg.core.security;

import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Validates optional user-supplied SQL {@code WHERE} filter predicates used in read-only
 * Copy-and-Mask subsetting queries.
 * <p>
 * Rejects statement terminators, SQL comments, UNION/subquery exfiltration, DML/DDL keywords,
 * timing/file functions, and unbalanced delimiters.
 */
public final class SqlSafetyGuard {

    private static final int MAX_WHERE_LENGTH = 512;

    private static final Pattern FORBIDDEN_SQL_KEYWORDS = Pattern.compile(
            "(?i)\\b(SELECT|INSERT|UPDATE|DELETE|DROP|ALTER|TRUNCATE|CREATE|MERGE|GRANT|REVOKE|"
                    + "EXEC|EXECUTE|CALL|UNION|INTO|LOAD_FILE|OUTFILE|DUMPFILE|"
                    + "WAITFOR|SLEEP|PG_SLEEP|BENCHMARK|SHUTDOWN|BACKUP|RESTORE|"
                    + "XP_[A-Z0-9_]+|SP_[A-Z0-9_]+|SYS\\.)\\b"
    );

    private static final Pattern DOLLAR_QUOTE = Pattern.compile("\\$[A-Za-z0-9_]*\\$");

    private SqlSafetyGuard() {}

    /**
     * Validates and trims an optional SQL {@code WHERE} predicate (without leading {@code WHERE}).
     *
     * @return {@code null} if blank, otherwise the trimmed safe predicate.
     * @throws SecurityException if any unsafe construct is detected.
     */
    public static String validateReadOnlyWhereClause(String rawWhere) {
        if (rawWhere == null || rawWhere.isBlank()) {
            return null;
        }
        String trimmed = rawWhere.trim();
        if (trimmed.toUpperCase(Locale.ROOT).startsWith("WHERE ")) {
            trimmed = trimmed.substring(6).trim();
        }
        if (trimmed.isEmpty()) return null;

        if (trimmed.length() > MAX_WHERE_LENGTH) {
            throw new SecurityException("WHERE filter exceeds maximum allowed length (" + MAX_WHERE_LENGTH + " chars)");
        }
        if (trimmed.contains(";") || trimmed.contains("--") || trimmed.contains("/*") || trimmed.contains("*/")) {
            throw new SecurityException("WHERE filter must not contain statement terminators (;) or SQL comments (--, /* */)");
        }
        if (trimmed.indexOf('\0') >= 0) {
            throw new SecurityException("WHERE filter contains disallowed NUL bytes");
        }

        // Strip string literals before keyword scanning so e.g. STATUS = 'DELETE_PENDING' isn't falsely flagged,
        // while verifying quotes and parentheses are strictly balanced and rejecting dialect-specific bypasses.
        String withoutLiterals = stripSingleQuotedLiteralsAndVerifyBalance(trimmed);

        if (DOLLAR_QUOTE.matcher(withoutLiterals).find()) {
            throw new SecurityException("WHERE filter must not contain PostgreSQL dollar-quoted strings ($$)");
        }
        if (withoutLiterals.indexOf('#') >= 0) {
            throw new SecurityException("WHERE filter must not contain MySQL hash comments (#)");
        }
        if (FORBIDDEN_SQL_KEYWORDS.matcher(withoutLiterals).find()) {
            throw new SecurityException(
                    "WHERE filter contains a disallowed SQL keyword (only read-only filter expressions are allowed)");
        }
        return trimmed;
    }

    private static String stripSingleQuotedLiteralsAndVerifyBalance(String sql) {
        StringBuilder outside = new StringBuilder(sql.length());
        boolean inQuote = false;
        int parenDepth = 0;

        for (int i = 0; i < sql.length(); i++) {
            char c = sql.charAt(i);
            if (inQuote && c == '\\') {
                throw new SecurityException(
                        "WHERE filter must not contain backslash escapes inside string literals (use standard '' quote doubling)");
            }
            if (c == '\'') {
                if (inQuote && i + 1 < sql.length() && sql.charAt(i + 1) == '\'') {
                    // Escaped single quote inside SQL literal ('')
                    i++;
                    continue;
                }
                inQuote = !inQuote;
                outside.append(' ');
                continue;
            }
            if (!inQuote) {
                if (c == '(') parenDepth++;
                else if (c == ')') {
                    parenDepth--;
                    if (parenDepth < 0) {
                        throw new SecurityException("WHERE filter has unbalanced closing parenthesis ')'");
                    }
                }
                outside.append(c);
            }
        }
        if (inQuote) {
            throw new SecurityException("WHERE filter has an unclosed string literal");
        }
        if (parenDepth != 0) {
            throw new SecurityException("WHERE filter has unbalanced parentheses");
        }
        return outside.toString();
    }
}
