package dev.sdg.core.security;

import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Security validator for user-supplied JDBC connection URLs.
 * <p>
 * Prevents JDBC-based SSRF, local file read, JNDI/LDAP injection, and deserialization RCE attacks
 * by enforcing a strict JDBC scheme allowlist and rejecting known dangerous driver parameters across
 * PostgreSQL, MySQL, SQL Server, IBM DB2, and Oracle drivers.
 */
public final class JdbcSecurityValidator {

    private static final List<String> ALLOWED_PREFIXES = List.of(
            "jdbc:postgresql:",
            "jdbc:mysql:",
            "jdbc:sqlserver:",
            "jdbc:db2:",
            "jdbc:oracle:"
    );

    /**
     * Parameters known to enable code execution, deserialization, local file exfiltration, or
     * arbitrary class instantiation in popular JDBC drivers.
     */
    private static final List<String> FORBIDDEN_TOKENS = List.of(
            "autodeserialize",
            "queryinterceptors",
            "statementinterceptors",
            "allowloadlocalinfile",
            "allowurlinlocalinfile",
            "socketfactory",
            "socketfactoryarg",
            "sslfactory",
            "sslfactoryarg",
            "loggerfile",
            "loggerlevel=trace",
            "runscript",
            "init=",
            "script=",
            "truststoreurl",
            "jndi:",
            "ldap:",
            "ldaps:",
            "rmi:",
            "file://"
    );

    private static final Pattern PASSWORD_PARAM_PATTERN = Pattern.compile(
            "(?i)([?&;](?:password|pwd|pass|passwd|userpassword)=)[^&;\\s]+"
    );
    private static final Pattern USERINFO_PATTERN = Pattern.compile(
            "(?i)(jdbc:[a-z0-9]+://[^:/@\\s]+:)[^@\\s]+@"
    );

    private JdbcSecurityValidator() {}

    /**
     * Validates a JDBC URL against the approved scheme allowlist and forbidden parameter denylist.
     *
     * @throws SecurityException if the URL is null, uses a disallowed driver scheme, or contains
     *                           a dangerous driver property.
     */
    public static void validateJdbcUrl(String jdbcUrl) {
        if (jdbcUrl == null || jdbcUrl.isBlank()) {
            throw new SecurityException("JDBC URL must not be blank");
        }
        String trimmed = jdbcUrl.trim();
        if (trimmed.length() > 2048) {
            throw new SecurityException("JDBC URL exceeds maximum allowed length (2048 characters)");
        }
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (c < 0x20 || c == 0x7F) {
                throw new SecurityException("JDBC URL contains disallowed control characters");
            }
        }
        String lower = trimmed.toLowerCase(Locale.ROOT);

        boolean allowedScheme = ALLOWED_PREFIXES.stream().anyMatch(lower::startsWith);
        if (!allowedScheme) {
            throw new SecurityException(
                    "Unsupported or disallowed JDBC scheme. Allowed schemes: PostgreSQL, MySQL, SQL Server, IBM DB2, Oracle.");
        }

        for (String forbidden : FORBIDDEN_TOKENS) {
            if (lower.contains(forbidden)) {
                throw new SecurityException(
                        "JDBC URL contains a blocked security-sensitive parameter ('" + forbidden + "').");
            }
        }
    }

    /**
     * Prevents accidental self-overwrite when Source and Target JDBC URLs point to the exact same
     * host, port, and database/catalog during Copy-and-Mask migration.
     */
    public static void assertDistinctSourceAndTarget(
            String sourceJdbcUrl,
            String targetJdbcUrl,
            boolean allowSameDatabase
    ) {
        if (allowSameDatabase || sourceJdbcUrl == null || targetJdbcUrl == null) {
            return;
        }
        String normSource = normalizeEndpoint(sourceJdbcUrl);
        String normTarget = normalizeEndpoint(targetJdbcUrl);
        if (!normSource.isBlank() && normSource.equalsIgnoreCase(normTarget)) {
            throw new SecurityException(
                    "Safety Guard: Source and Target JDBC URLs point to the exact same database ("
                            + redactJdbcUrl(sourceJdbcUrl)
                            + "). Point Target to a separate Dev/QA database or explicitly enable same-database override.");
        }
    }

    /**
     * Redacts embedded passwords from a JDBC URL so secrets are never written to logs, run reports,
     * or HTTP error responses.
     */
    public static String redactJdbcUrl(String jdbcUrl) {
        if (jdbcUrl == null) return "";
        String masked = PASSWORD_PARAM_PATTERN.matcher(jdbcUrl).replaceAll("$1***");
        return USERINFO_PATTERN.matcher(masked).replaceAll("$1***@");
    }

    /**
     * Redacts any JDBC password patterns that might appear inside an arbitrary exception message.
     */
    public static String sanitizeErrorMessage(String message) {
        if (message == null) return "Unexpected error";
        String redacted = redactJdbcUrl(message);
        redacted = redacted.replaceAll("(?i)(password|passwd|pwd|secret|token)\\s*[:=]\\s*[^\\s,;'\"]+", "$1=***");
        return redacted;
    }

    private static String normalizeEndpoint(String jdbcUrl) {
        String s = jdbcUrl.trim().toLowerCase(Locale.ROOT);
        // Strip query parameters after '?' for Postgres/MySQL
        int q = s.indexOf('?');
        if (q > 0) s = s.substring(0, q);
        // For SQL Server keep host:port + databaseName=... only
        if (s.startsWith("jdbc:sqlserver:")) {
            String[] parts = s.split(";");
            String host = parts[0];
            String db = "";
            for (int i = 1; i < parts.length; i++) {
                String p = parts[i].trim();
                if (p.startsWith("databasename=") || p.startsWith("database=")) {
                    db = p.substring(p.indexOf('=') + 1).trim();
                }
            }
            return host + "/" + db;
        }
        // For DB2 strip trailing :options;
        if (s.startsWith("jdbc:db2:")) {
            int semi = s.indexOf(';');
            if (semi > 0) s = s.substring(0, semi);
            int colonOpts = s.lastIndexOf(':');
            if (colonOpts > "jdbc:db2://".length() && s.indexOf('/', "jdbc:db2://".length()) < colonOpts) {
                s = s.substring(0, colonOpts);
            }
        }
        return s.replaceAll("/+$", "");
    }
}
