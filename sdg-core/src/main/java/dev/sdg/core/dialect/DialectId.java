package dev.sdg.core.dialect;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;
import dev.sdg.core.api.PublicApi;

import java.util.Locale;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Immutable, string-backed SQL dialect identifier supporting both built-in engines and
 * external {@code ServiceLoader} / plugin dialects.
 */
@PublicApi
public record DialectId(@JsonValue String id) implements Comparable<DialectId> {

    private static final Pattern VALID_ID = Pattern.compile("^[A-Z0-9_]+$");

    public static final DialectId DB2_ZOS = new DialectId("DB2_ZOS");
    public static final DialectId DB2_LUW = new DialectId("DB2_LUW");
    public static final DialectId SQL_SERVER = new DialectId("SQL_SERVER");
    public static final DialectId POSTGRESQL = new DialectId("POSTGRESQL");
    public static final DialectId MYSQL = new DialectId("MYSQL");
    public static final DialectId ORACLE = new DialectId("ORACLE");
    public static final DialectId GENERIC = new DialectId("GENERIC");
    public static final DialectId MARIADB = new DialectId("MARIADB");
    public static final DialectId COCKROACHDB = new DialectId("COCKROACHDB");
    public static final DialectId DUCKDB = new DialectId("DUCKDB");
    public static final DialectId CLICKHOUSE = new DialectId("CLICKHOUSE");

    public DialectId {
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException("DialectId must not be blank");
        }
        String normalized = id.trim().toUpperCase(Locale.ROOT);
        if (!VALID_ID.matcher(normalized).matches()) {
            throw new IllegalArgumentException(
                    "Invalid DialectId '" + id + "': must match ^[A-Z0-9_]+$");
        }
        id = normalized;
    }

    @JsonCreator
    public static DialectId of(String raw) {
        return new DialectId(raw);
    }

    public static DialectId from(DialectType type) {
        if (type == null) {
            return GENERIC;
        }
        return switch (type) {
            case DB2_ZOS -> DB2_ZOS;
            case DB2_LUW -> DB2_LUW;
            case SQL_SERVER -> SQL_SERVER;
            case POSTGRESQL -> POSTGRESQL;
            case MYSQL -> MYSQL;
            case ORACLE -> ORACLE;
            case GENERIC -> GENERIC;
        };
    }

    public Optional<DialectType> asLegacyType() {
        return switch (id) {
            case "DB2_ZOS" -> Optional.of(DialectType.DB2_ZOS);
            case "DB2_LUW" -> Optional.of(DialectType.DB2_LUW);
            case "SQL_SERVER" -> Optional.of(DialectType.SQL_SERVER);
            case "POSTGRESQL" -> Optional.of(DialectType.POSTGRESQL);
            case "MYSQL" -> Optional.of(DialectType.MYSQL);
            case "ORACLE" -> Optional.of(DialectType.ORACLE);
            case "GENERIC" -> Optional.of(DialectType.GENERIC);
            default -> Optional.empty();
        };
    }

    public DialectType toLegacyTypeOrGeneric() {
        return asLegacyType().orElse(DialectType.GENERIC);
    }

    public boolean matches(DialectType type) {
        return type != null && id.equals(type.name());
    }

    @Override
    public int compareTo(DialectId other) {
        return this.id.compareTo(other.id);
    }

    @Override
    public String toString() {
        return id;
    }
}
