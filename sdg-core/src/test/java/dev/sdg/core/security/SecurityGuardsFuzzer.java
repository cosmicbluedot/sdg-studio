package dev.sdg.core.security;

import com.code_intelligence.jazzer.api.FuzzedDataProvider;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.generator.SpelExpressionEvaluator;
import dev.sdg.core.parser.DdlSchemaParser;

import java.util.Map;

/**
 * Jazzer / OSS-Fuzz compatible fuzz target exercising SDG Core's untrusted-input parsers and
 * security guards:
 * <ul>
 *   <li>{@link JdbcSecurityValidator} — JDBC URL &amp; SSRF host validation</li>
 *   <li>{@link SqlSafetyGuard} — read-only SQL {@code WHERE} clause guard</li>
 *   <li>{@link SpelExpressionEvaluator} — sandboxed expression parser &amp; evaluator</li>
 *   <li>{@link DdlSchemaParser} — multi-dialect SQL DDL parser</li>
 * </ul>
 * Invoke standalone via Jazzer CLI with
 * {@code --target_class=dev.sdg.core.security.SecurityGuardsFuzzer}, or via
 * {@link ParserAndSecurityGuardsFuzzTest} during regular {@code mvn verify}.
 */
public final class SecurityGuardsFuzzer {

    private static final SpelExpressionEvaluator SPEL = new SpelExpressionEvaluator(128);
    private static final DdlSchemaParser DDL_PARSER = new DdlSchemaParser();
    private static final DialectType[] DIALECTS = DialectType.values();
    private static final Map<String, Object> SAMPLE_ROW = Map.of(
            "amount", 42,
            "status", "ACTIVE",
            "code", "A1"
    );

    private SecurityGuardsFuzzer() {}

    public static void fuzzerTestOneInput(FuzzedDataProvider data) {
        int target = data.consumeInt(0, 3);
        switch (target) {
            case 0 -> fuzzJdbcSecurityValidator(data);
            case 1 -> fuzzSqlSafetyGuard(data);
            case 2 -> fuzzSpelExpressionEvaluator(data);
            default -> fuzzDdlSchemaParser(data);
        }
    }

    static void fuzzJdbcSecurityValidator(FuzzedDataProvider data) {
        boolean allowPrivate = data.consumeBoolean();
        String url = data.consumeString(512);
        try {
            JdbcSecurityValidator.validateJdbcUrl(url, allowPrivate);
        } catch (IllegalArgumentException | SecurityException expected) {
            // Expected rejection for invalid or disallowed JDBC URLs
        }
        String redacted = JdbcSecurityValidator.redactJdbcUrl(url);
        if (redacted == null) {
            throw new AssertionError("redactJdbcUrl must never return null");
        }
    }

    static void fuzzSqlSafetyGuard(FuzzedDataProvider data) {
        String rawWhere = data.consumeString(512);
        try {
            String validated = SqlSafetyGuard.validateReadOnlyWhereClause(rawWhere);
            if (validated != null) {
                if (validated.contains(";") || validated.contains("--")
                        || validated.contains("/*") || validated.indexOf('\0') >= 0) {
                    throw new AssertionError("Unsafe SQL token survived SqlSafetyGuard: " + validated);
                }
            }
        } catch (IllegalArgumentException | SecurityException expected) {
            // Expected rejection for unsafe SQL predicates
        }
    }

    static void fuzzSpelExpressionEvaluator(FuzzedDataProvider data) {
        String expr = data.consumeString(256);
        SPEL.validateSyntax(expr);
        try {
            SPEL.evaluate(expr, SAMPLE_ROW);
        } catch (RuntimeException expected) {
            // Expected rejection for malformed or disallowed SpEL expressions
        }
    }

    static void fuzzDdlSchemaParser(FuzzedDataProvider data) {
        DialectType dialect = DIALECTS[data.consumeInt(0, DIALECTS.length - 1)];
        String ddl = data.consumeString(1024);
        try {
            if (DDL_PARSER.parse(ddl, dialect) == null) {
                throw new AssertionError("DdlSchemaParser.parse must never return null");
            }
        } catch (RuntimeException expected) {
            // Malformed SQL DDL should reject cleanly without Error/OOM/StackOverflow
        }
    }
}
