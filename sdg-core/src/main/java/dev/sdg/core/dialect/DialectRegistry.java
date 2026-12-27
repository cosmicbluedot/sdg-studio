package dev.sdg.core.dialect;

import dev.sdg.core.api.PublicApi;

import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.ServiceLoader;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Thread-safe registry providing built-in, Tier-A, and {@link ServiceLoader} / plugin
 * {@link DatabaseDialect} implementations keyed by {@link DialectId}.
 */
@PublicApi
public final class DialectRegistry {

    private static final Map<String, DatabaseDialect> DIALECTS = new ConcurrentHashMap<>();

    static {
        register(new BuiltinDialects.Db2ZosDialect());
        register(new BuiltinDialects.Db2LuwDialect());
        register(new BuiltinDialects.SqlServerDialect());
        register(new BuiltinDialects.PostgresDialect());
        register(new BuiltinDialects.MySqlDialect());
        register(new BuiltinDialects.OracleDialect());
        register(new BuiltinDialects.GenericDialect());

        for (DatabaseDialect discovered : ServiceLoader.load(DatabaseDialect.class)) {
            register(discovered);
        }
    }

    private DialectRegistry() {}

    public static void register(DatabaseDialect dialect) {
        Objects.requireNonNull(dialect, "dialect must not be null");
        DialectId id = Objects.requireNonNull(dialect.dialectId(), "dialectId must not be null");
        DIALECTS.put(id.id(), dialect);
    }

    public static DatabaseDialect get(DialectType type) {
        DialectId id = type == null ? DialectId.GENERIC : type.toDialectId();
        return get(id);
    }

    public static DatabaseDialect get(DialectId id) {
        DialectId target = id == null ? DialectId.GENERIC : id;
        DatabaseDialect found = DIALECTS.get(target.id());
        return found != null ? found : DIALECTS.get(DialectId.GENERIC.id());
    }

    public static DatabaseDialect get(String rawId) {
        if (rawId == null || rawId.isBlank()) {
            return get(DialectId.GENERIC);
        }
        String norm = rawId.trim().toUpperCase(Locale.ROOT);
        DatabaseDialect found = DIALECTS.get(norm);
        return found != null ? found : DIALECTS.get(DialectId.GENERIC.id());
    }

    public static List<String> registeredIds() {
        return DIALECTS.keySet().stream().sorted().toList();
    }

    public static Collection<DatabaseDialect> allDialects() {
        return List.copyOf(DIALECTS.values());
    }

    /**
     * Best-effort dialect detection from a JDBC URL returning {@link DialectId}, including Tier-A
     * and dynamically registered dialect plugins.
     */
    public static DialectId detectDialectIdFromJdbcUrl(String jdbcUrl) {
        if (jdbcUrl == null) return DialectId.GENERIC;
        String lower = jdbcUrl.trim().toLowerCase(Locale.ROOT);
        if (lower.startsWith("jdbc:mariadb:")) return DialectId.MARIADB;
        if (lower.startsWith("jdbc:cockroachdb:")) return DialectId.COCKROACHDB;
        if (lower.startsWith("jdbc:duckdb:")) return DialectId.DUCKDB;
        if (lower.startsWith("jdbc:clickhouse:") || lower.startsWith("jdbc:ch:")) return DialectId.CLICKHOUSE;
        if (lower.startsWith("jdbc:db2:")) return DialectId.DB2_LUW;
        if (lower.startsWith("jdbc:sqlserver:")) return DialectId.SQL_SERVER;
        if (lower.startsWith("jdbc:postgresql:")) return DialectId.POSTGRESQL;
        if (lower.startsWith("jdbc:mysql:")) return DialectId.MYSQL;
        if (lower.startsWith("jdbc:oracle:")) return DialectId.ORACLE;

        for (DatabaseDialect dialect : DIALECTS.values()) {
            for (String prefix : dialect.capabilities().jdbcUrlPrefixes()) {
                if (lower.startsWith(prefix.toLowerCase(Locale.ROOT))) {
                    return dialect.dialectId();
                }
            }
        }
        return DialectId.GENERIC;
    }

    /**
     * Legacy best-effort dialect detection from a JDBC URL returning {@link DialectType}.
     * Preserves {@code jdbc:mariadb:} -> {@link DialectType#MYSQL} for backwards compatibility.
     */
    public static DialectType detectFromJdbcUrl(String jdbcUrl) {
        if (jdbcUrl == null) return DialectType.GENERIC;
        String lower = jdbcUrl.toLowerCase(Locale.ROOT);
        if (lower.startsWith("jdbc:db2:")) return DialectType.DB2_LUW;
        if (lower.startsWith("jdbc:sqlserver:")) return DialectType.SQL_SERVER;
        if (lower.startsWith("jdbc:postgresql:")) return DialectType.POSTGRESQL;
        if (lower.startsWith("jdbc:mysql:") || lower.startsWith("jdbc:mariadb:")) return DialectType.MYSQL;
        if (lower.startsWith("jdbc:oracle:")) return DialectType.ORACLE;
        return DialectType.GENERIC;
    }
}
