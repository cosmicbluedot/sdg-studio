package dev.sdg.core.security;

import dev.sdg.core.api.PublicApi;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Security validator for user-supplied JDBC connection URLs.
 * <p>
 * Prevents JDBC-based SSRF, local file read, JNDI/LDAP injection, percent-encoding bypasses,
 * and deserialization RCE attacks by enforcing a strict JDBC scheme allowlist, iterative
 * percent-decoding, dangerous driver parameter denylisting, unconditional cloud metadata
 * endpoint blocking, and optional private-network blocking.
 */
@PublicApi
public final class JdbcSecurityValidator {

    private static volatile boolean defaultAllowPrivateNetworks = true;
    private static volatile boolean serverMode = false;

    private static final int MAX_DECODE_PASSES = 3;

    private static final Set<String> BUILTIN_PREFIXES = Set.of(
            "jdbc:postgresql:",
            "jdbc:mysql:",
            "jdbc:mariadb:",
            "jdbc:cockroachdb:",
            "jdbc:sqlserver:",
            "jdbc:db2:",
            "jdbc:oracle:",
            "jdbc:clickhouse:",
            "jdbc:ch:",
            "jdbc:duckdb:"
    );

    private static final Set<String> DENIED_PREFIXES = Set.of(
            "jdbc:h2:",
            "jdbc:sqlite:",
            "jdbc:derby:",
            "jdbc:jndi:",
            "file:"
    );

    private static final Pattern PLUGIN_PREFIX_PATTERN =
            Pattern.compile("^jdbc:[a-z0-9][a-z0-9_-]{1,30}:$");

    private static final Set<String> PLUGIN_PREFIXES = ConcurrentHashMap.newKeySet();

    /**
     * Parameters known to enable code execution, deserialization, local file exfiltration, or
     * arbitrary class instantiation in popular JDBC drivers.
     */
    private static final List<String> FORBIDDEN_TOKENS = List.of(
            "autodeserialize",
            "queryinterceptors",
            "statementinterceptors",
            "connectionlifecycleinterceptors",
            "exceptioninterceptors",
            "allowloadlocalinfile",
            "allowloadlocalinfileinpath",
            "allowurlinlocalinfile",
            "allowmultiqueries",
            "socketfactory",
            "socketfactoryarg",
            "customsocketfactory",
            "sslfactory",
            "sslfactoryarg",
            "sslpasswordcallback",
            "authenticationpluginclassname",
            "sslkey=",
            "sslcert=",
            "sslrootcert=",
            "factory=",
            "loggerfile",
            "loggerlevel=trace",
            "runscript",
            "init=",
            "script=",
            "truststoreurl",
            "javax.naming",
            "org.springframework",
            "jndi:",
            "ldap:",
            "ldaps:",
            "rmi:",
            "gopher:",
            "jar:",
            "file://",
            "allow_unsigned_extensions",
            "enable_external_access",
            "autoinstall",
            "autoload"
    );

    private static final Set<String> METADATA_HOSTS = Set.of(
            "169.254.169.254",
            "169.254.170.2",
            "169.254.169.253",
            "fd00:ec2::254",
            "metadata.google.internal",
            "metadata.goog",
            "metadata.azure.internal"
    );

    private static final Pattern PASSWORD_PARAM_PATTERN = Pattern.compile(
            "(?i)([?&;](?:password|pwd|pass|passwd|userpassword)=)[^&;\\s]+"
    );
    private static final Pattern USERINFO_PATTERN = Pattern.compile(
            "(?i)(jdbc:[a-z0-9]+://[^:/@\\s]+:)[^@\\s]+@"
    );
    private static final Pattern ORACLE_TNS_HOST_PATTERN = Pattern.compile(
            "(?i)\\(\\s*host\\s*=\\s*([^)\\s]+)\\s*\\)"
    );
    private static final Pattern ORACLE_THIN_AT_PATTERN = Pattern.compile(
            "(?i)^jdbc:oracle:thin:@(?:(?:[^/@\\s]+(?:/[^@\\s]*)?)@)?(?!//)(?!\\()(\\[[^\\]]+\\]|[^:/?;\\s]+)"
    );
    private static final Pattern HEX_IPV4_PATTERN = Pattern.compile("(?i)^0x[0-9a-f]{1,8}$");
    private static final Pattern DEC_IPV4_PATTERN = Pattern.compile("^[0-9]{1,10}$");

    private JdbcSecurityValidator() {}

    public static void setDefaultAllowPrivateNetworks(boolean allow) {
        defaultAllowPrivateNetworks = allow;
    }

    public static boolean isDefaultAllowPrivateNetworks() {
        return defaultAllowPrivateNetworks;
    }

    public static void setServerMode(boolean enabled) {
        serverMode = enabled;
    }

    public static boolean isServerMode() {
        return serverMode;
    }

    /**
     * Registers a validated JDBC URL scheme prefix contributed by a {@code DatabaseDialect} plugin.
     */
    public static void registerPluginPrefix(String prefix) {
        if (prefix == null || prefix.isBlank()) {
            throw new IllegalArgumentException("JDBC plugin prefix must not be blank");
        }
        String normalized = prefix.trim().toLowerCase(Locale.ROOT);
        if (DENIED_PREFIXES.contains(normalized) || !PLUGIN_PREFIX_PATTERN.matcher(normalized).matches()) {
            throw new SecurityException("Disallowed or invalid JDBC plugin prefix: " + prefix);
        }
        PLUGIN_PREFIXES.add(normalized);
    }

    public static void clearPluginPrefixes() {
        PLUGIN_PREFIXES.clear();
    }

    /**
     * Validates a JDBC URL using the configured default private-network policy.
     */
    public static void validateJdbcUrl(String jdbcUrl) {
        validateJdbcUrl(jdbcUrl, defaultAllowPrivateNetworks);
    }

    /**
     * Validates a JDBC URL against the approved scheme allowlist, forbidden parameter denylist
     * (checked across the raw URL and up to three percent-decoded layers), unconditional cloud
     * metadata endpoint blocks, and optional private/loopback network restrictions.
     *
     * @throws SecurityException if the URL is null, uses a disallowed driver scheme, contains
     *                           a dangerous driver property, or targets a blocked host.
     */
    public static void validateJdbcUrl(String jdbcUrl, boolean allowPrivateNetworks) {
        if (jdbcUrl == null || jdbcUrl.isBlank()) {
            throw new SecurityException("JDBC URL must not be blank");
        }
        String trimmed = jdbcUrl.trim();
        if (trimmed.length() > 2048) {
            throw new SecurityException("JDBC URL exceeds maximum allowed length (2048 characters)");
        }
        rejectControlChars(trimmed);

        String lower = trimmed.toLowerCase(Locale.ROOT);
        if (DENIED_PREFIXES.stream().anyMatch(lower::startsWith)) {
            throw new SecurityException("Explicitly denied JDBC URL scheme: " + redactJdbcUrl(trimmed));
        }
        boolean allowedScheme = BUILTIN_PREFIXES.stream().anyMatch(lower::startsWith)
                || PLUGIN_PREFIXES.stream().anyMatch(lower::startsWith);
        if (!allowedScheme) {
            throw new SecurityException(
                    "Unsupported or disallowed JDBC scheme. Allowed schemes: PostgreSQL, MySQL, MariaDB, "
                            + "CockroachDB, SQL Server, IBM DB2, Oracle, ClickHouse, DuckDB, or registered dialect plugins.");
        }

        // Inspect raw URL plus up to MAX_DECODE_PASSES percent-decoded layers (preserving '+')
        List<String> layers = new ArrayList<>(MAX_DECODE_PASSES + 1);
        layers.add(trimmed);
        String current = trimmed;
        for (int pass = 0; pass < MAX_DECODE_PASSES; pass++) {
            String decoded = percentDecode(current);
            if (decoded.equals(current)) {
                break;
            }
            rejectControlChars(decoded);
            layers.add(decoded);
            current = decoded;
        }

        for (String layer : layers) {
            String layerLower = layer.toLowerCase(Locale.ROOT);
            if (DENIED_PREFIXES.stream().anyMatch(layerLower::startsWith)) {
                throw new SecurityException("Explicitly denied JDBC URL scheme after decoding.");
            }
            for (String forbidden : FORBIDDEN_TOKENS) {
                if (layerLower.contains(forbidden)) {
                    throw new SecurityException(
                            "JDBC URL contains a blocked security-sensitive parameter ('" + forbidden + "').");
                }
            }
            for (String meta : METADATA_HOSTS) {
                if (layerLower.contains(meta)) {
                    throw new SecurityException(
                            "JDBC URL targets a blocked cloud metadata endpoint ('" + meta + "').");
                }
            }
            if (layerLower.startsWith("jdbc:duckdb:")) {
                validateDuckDbLayer(layer, serverMode || !allowPrivateNetworks);
            }
        }

        String deepest = layers.getLast();
        for (String host : extractHosts(deepest)) {
            validateHost(host, allowPrivateNetworks);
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
        redacted = redacted.replaceAll(
                "(?i)(password|passwd|pwd|secret|token|x-amz-signature|x-amz-security-token|x-amz-credential|x-vault-token)\\s*[:=]\\s*[^\\s&,;'\"]+",
                "$1=***");
        redacted = redacted.replaceAll(
                "(?i)[a-z0-9._-]+(?::\\d+)?/\\?Action=connect&[^\\s'\"]+",
                "***rds-iam-token***");
        redacted = redacted.replaceAll("(?i)\\b(rds-iam:|vault-db:)[^\\s,;'\"]+", "$1***");
        return redacted;
    }

    private static void validateDuckDbLayer(String layer, boolean effectiveServerMode) {
        String rest = layer.substring("jdbc:duckdb:".length()).trim();
        int q = rest.indexOf('?');
        int semi = rest.indexOf(';');
        int cut = (q >= 0 && semi >= 0) ? Math.min(q, semi) : Math.max(q, semi);
        String target = (cut >= 0 ? rest.substring(0, cut) : rest).trim();
        if (target.isEmpty() || ":memory:".equalsIgnoreCase(target)) {
            return;
        }
        if (effectiveServerMode) {
            throw new SecurityException("File-backed DuckDB JDBC URLs are blocked in server mode");
        }
        String lowerTarget = target.toLowerCase(Locale.ROOT);
        if (lowerTarget.contains("://") || target.startsWith("~") || target.startsWith("/")
                || target.contains("\\") || target.indexOf(':') >= 0 || lowerTarget.contains("..")) {
            throw new SecurityException("Unsafe DuckDB database path: " + target);
        }
        Path candidate = Path.of(target);
        if (candidate.isAbsolute() || !lowerTarget.endsWith(".duckdb")) {
            throw new SecurityException("DuckDB CLI path must be a relative workspace .duckdb file: " + target);
        }
        Path cwd = Path.of("").toAbsolutePath().normalize();
        Path resolved = cwd.resolve(candidate).normalize();
        if (!resolved.startsWith(cwd)) {
            throw new SecurityException("DuckDB database path escapes workspace directory: " + target);
        }
    }

    private static void rejectControlChars(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 0x20 || c == 0x7F) {
                throw new SecurityException("JDBC URL contains disallowed control characters");
            }
        }
    }

    /**
     * Decodes {@code %XX} hex escape sequences without altering {@code +} characters.
     */
    private static String percentDecode(String input) {
        if (input.indexOf('%') < 0) {
            return input;
        }
        StringBuilder out = new StringBuilder(input.length());
        int len = input.length();
        for (int i = 0; i < len; i++) {
            char c = input.charAt(i);
            if (c == '%' && i + 2 < len) {
                int hi = Character.digit(input.charAt(i + 1), 16);
                int lo = Character.digit(input.charAt(i + 2), 16);
                if (hi >= 0 && lo >= 0) {
                    out.append((char) ((hi << 4) | lo));
                    i += 2;
                    continue;
                }
            }
            out.append(c);
        }
        return out.toString();
    }

    static List<String> extractHosts(String jdbcUrl) {
        List<String> hosts = new ArrayList<>();
        int slashSlash = jdbcUrl.indexOf("//");
        if (slashSlash >= 0) {
            int start = slashSlash + 2;
            int end = jdbcUrl.length();
            for (int i = start; i < jdbcUrl.length(); i++) {
                char c = jdbcUrl.charAt(i);
                if (c == '/' || c == '?' || c == ';') {
                    end = i;
                    break;
                }
            }
            String authority = jdbcUrl.substring(start, end);
            int at = authority.lastIndexOf('@');
            if (at >= 0) {
                authority = authority.substring(at + 1);
            }
            for (String segment : authority.split(",")) {
                String h = stripPortAndBrackets(segment.trim());
                if (!h.isEmpty()) {
                    hosts.add(h);
                }
            }
        } else {
            Matcher tns = ORACLE_TNS_HOST_PATTERN.matcher(jdbcUrl);
            while (tns.find()) {
                String h = stripPortAndBrackets(tns.group(1).trim());
                if (!h.isEmpty()) {
                    hosts.add(h);
                }
            }
            if (hosts.isEmpty()) {
                Matcher thin = ORACLE_THIN_AT_PATTERN.matcher(jdbcUrl);
                if (thin.find()) {
                    String h = stripPortAndBrackets(thin.group(1).trim());
                    if (!h.isEmpty()) {
                        hosts.add(h);
                    }
                }
            }
        }
        return hosts;
    }

    private static String stripPortAndBrackets(String segment) {
        if (segment.isEmpty()) return "";
        if (segment.startsWith("[")) {
            int close = segment.indexOf(']');
            return close > 1 ? segment.substring(1, close) : segment.substring(1);
        }
        // Strip SQL Server instance name (host\instance) or :port
        int slash = segment.indexOf('\\');
        if (slash > 0) segment = segment.substring(0, slash);
        int colon = segment.indexOf(':');
        return colon > 0 ? segment.substring(0, colon) : segment;
    }

    public static void validateHost(String rawHost, boolean allowPrivateNetworks) {
        if (rawHost == null || rawHost.isBlank()) return;
        String host = rawHost.trim().toLowerCase(Locale.ROOT);
        while (host.endsWith(".")) {
            host = host.substring(0, host.length() - 1);
        }
        if (host.isEmpty()) return;

        if (METADATA_HOSTS.contains(host)) {
            throw new SecurityException("Target host '" + host + "' is a blocked cloud metadata endpoint.");
        }

        InetAddress literal = parseIpLiteralWithoutDns(host);
        if (literal != null) {
            checkAddress(host, literal, allowPrivateNetworks);
            return;
        }

        if (!allowPrivateNetworks) {
            if ("localhost".equals(host) || host.endsWith(".localhost") || host.endsWith(".local")) {
                throw new SecurityException("Target host '" + host + "' is blocked because private/local JDBC hosts are disabled.");
            }
            try {
                for (InetAddress resolved : InetAddress.getAllByName(host)) {
                    checkAddress(host, resolved, false);
                }
            } catch (UnknownHostException ignored) {
                // Allow unresolvable names during offline validation; actual connection will still fail if unreachable
            }
        }
    }

    private static InetAddress parseIpLiteralWithoutDns(String host) {
        try {
            if (HEX_IPV4_PATTERN.matcher(host).matches()) {
                long v = Long.parseUnsignedLong(host.substring(2), 16);
                if (v <= 0xFFFF_FFFFL) {
                    return ipv4FromInt((int) v);
                }
            } else if (DEC_IPV4_PATTERN.matcher(host).matches()) {
                long v = Long.parseUnsignedLong(host, 10);
                if (v <= 0xFFFF_FFFFL) {
                    return ipv4FromInt((int) v);
                }
            }
            return InetAddress.ofLiteral(host);
        } catch (IllegalArgumentException | UnknownHostException ignored) {
            return null;
        }
    }

    private static InetAddress ipv4FromInt(int v) throws UnknownHostException {
        byte[] b = new byte[] {
                (byte) ((v >>> 24) & 0xFF),
                (byte) ((v >>> 16) & 0xFF),
                (byte) ((v >>> 8) & 0xFF),
                (byte) (v & 0xFF)
        };
        return InetAddress.getByAddress(b);
    }

    private static void checkAddress(String host, InetAddress addr, boolean allowPrivateNetworks) {
        String ip = addr.getHostAddress().toLowerCase(Locale.ROOT);
        if (METADATA_HOSTS.contains(ip) || isAwsIpv6Metadata(addr)) {
            throw new SecurityException("Target host '" + host + "' resolves to a blocked cloud metadata address.");
        }
        if (!allowPrivateNetworks && isPrivateOrLocal(addr)) {
            throw new SecurityException(
                    "Target host '" + host + "' resolves to a private/loopback address and SDG_ALLOW_PRIVATE_JDBC_HOSTS is disabled.");
        }
    }

    private static boolean isAwsIpv6Metadata(InetAddress addr) {
        if (!(addr instanceof Inet6Address)) return false;
        byte[] b = addr.getAddress();
        if (b.length != 16) return false;
        // fd00:0ec2:0000:0000:0000:0000:0000:0254
        return (b[0] & 0xFF) == 0xFD && b[1] == 0x00 && (b[2] & 0xFF) == 0x0E && (b[3] & 0xFF) == 0xC2
                && b[4] == 0 && b[5] == 0 && b[6] == 0 && b[7] == 0
                && b[8] == 0 && b[9] == 0 && b[10] == 0 && b[11] == 0
                && b[12] == 0 && b[13] == 0 && (b[14] & 0xFF) == 0x02 && (b[15] & 0xFF) == 0x54;
    }

    private static boolean isPrivateOrLocal(InetAddress addr) {
        if (addr.isAnyLocalAddress()
                || addr.isLoopbackAddress()
                || addr.isLinkLocalAddress()
                || addr.isSiteLocalAddress()
                || addr.isMulticastAddress()) {
            return true;
        }
        byte[] b = addr.getAddress();
        if (b.length == 4) {
            int first = b[0] & 0xFF;
            int second = b[1] & 0xFF;
            // 100.64.0.0/10 (RFC 6598 CGNAT) and 0.0.0.0/8
            return first == 0 || (first == 100 && second >= 64 && second <= 127);
        }
        if (b.length == 16) {
            // fc00::/7 (IPv6 Unique Local Address)
            return (b[0] & 0xFE) == 0xFC;
        }
        return false;
    }

    private static String normalizeEndpoint(String jdbcUrl) {
        String s = jdbcUrl.trim().toLowerCase(Locale.ROOT);
        int q = s.indexOf('?');
        if (q > 0) s = s.substring(0, q);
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
