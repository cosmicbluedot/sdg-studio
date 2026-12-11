package dev.sdg.core.safety;

import java.util.List;
import java.util.regex.Pattern;

/**
 * Prevents accidental writes against production database URLs matching protected host patterns.
 */
public final class ProductionGuard {

    public static final class ProductionSafetyException extends RuntimeException {
        public ProductionSafetyException(String message) {
            super(message);
        }
    }

    private ProductionGuard() {}

    public static void assertSafeTarget(String jdbcUrl, List<String> protectedPatterns, boolean allowOverride) {
        if (allowOverride || jdbcUrl == null || protectedPatterns == null) {
            return;
        }
        for (String regex : protectedPatterns) {
            if (Pattern.compile(regex).matcher(jdbcUrl).matches()) {
                throw new ProductionSafetyException(
                        "Refusing to write to target JDBC URL matching protected production pattern '"
                                + regex + "': " + sanitizeUrl(jdbcUrl)
                                + ". Pass explicit override flag only if intentional.");
            }
        }
    }

    private static String sanitizeUrl(String url) {
        return url.replaceAll("(?i)(password|pwd)=[^;&]+", "$1=***");
    }
}
