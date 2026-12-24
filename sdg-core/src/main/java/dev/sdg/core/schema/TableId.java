package dev.sdg.core.schema;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.Locale;
import java.util.Objects;

/**
 * Schema- and optionally data-source-qualified table identifier:
 * <ul>
 *   <li>Single-source: {@code CORE.MEMBER}, {@code dbo.Customer}, {@code orders}</li>
 *   <li>Multi-source: {@code core-db2::CORE.MEMBER}, {@code claims-mssql::dbo.Claim}</li>
 * </ul>
 * Comparisons are case-insensitive using canonical upper-case keys while preserving display names.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public final class TableId implements Comparable<TableId> {

    private final String dataSource;
    private final String schema;
    private final String name;
    private final String sqlName;
    private final String qualifiedName;
    private final String canonicalKey;
    private final int hash;

    public TableId(String schema, String name) {
        this(null, schema, name);
    }

    @JsonCreator
    public TableId(
            @JsonProperty("dataSource") String dataSource,
            @JsonProperty("schema") String schema,
            @JsonProperty("name") String name) {
        Objects.requireNonNull(name, "Table name must not be null");
        String normDs = (dataSource == null || dataSource.isBlank()) ? null : stripQuotes(dataSource.trim());
        String normSchema = (schema == null || schema.isBlank()) ? null : stripQuotes(schema.trim());
        String normName = stripQuotes(name.trim());
        if (normName.isEmpty()) {
            throw new IllegalArgumentException("Table name must not be blank");
        }
        this.dataSource = normDs;
        this.schema = normSchema;
        this.name = normName;
        this.sqlName = normSchema == null ? normName : normSchema + "." + normName;
        this.qualifiedName = normDs == null ? this.sqlName : normDs + "::" + this.sqlName;
        this.canonicalKey = this.qualifiedName.toUpperCase(Locale.ROOT);
        this.hash = this.canonicalKey.hashCode();
    }

    @JsonProperty("dataSource")
    public String dataSource() { return dataSource; }

    @JsonProperty("schema")
    public String schema() { return schema; }

    @JsonProperty("name")
    public String name() { return name; }

    public static TableId of(String name) {
        return parse(name, null);
    }

    public static TableId of(String schema, String name) {
        return new TableId(null, schema, name);
    }

    public static TableId of(String dataSource, String schema, String name) {
        return new TableId(dataSource, schema, name);
    }

    public static TableId parse(String raw, String defaultSchema) {
        return parse(raw, null, defaultSchema);
    }

    public static TableId parse(String raw, String defaultDataSource, String defaultSchema) {
        Objects.requireNonNull(raw, "Raw table name must not be null");
        String trimmed = raw.trim();
        String ds = defaultDataSource;
        int sep = trimmed.indexOf("::");
        if (sep > 0 && sep < trimmed.length() - 2) {
            ds = trimmed.substring(0, sep).trim();
            trimmed = trimmed.substring(sep + 2).trim();
        }
        int dot = trimmed.indexOf('.');
        if (dot > 0 && dot < trimmed.length() - 1) {
            return new TableId(ds, trimmed.substring(0, dot), trimmed.substring(dot + 1));
        }
        return new TableId(ds, defaultSchema, trimmed);
    }

    public TableId withDataSource(String ds) {
        return new TableId(ds, schema, name);
    }

    /** Schema-qualified SQL table name without data source prefix (e.g. {@code CORE.MEMBER}). */
    @JsonIgnore
    public String sqlName() {
        return sqlName;
    }

    /** Full qualified name including data source prefix when present (e.g. {@code core-db2::CORE.MEMBER}). */
    @JsonIgnore
    public String qualifiedName() {
        return qualifiedName;
    }

    @JsonIgnore
    public String canonicalKey() {
        return canonicalKey;
    }

    public boolean matchesIgnoreCase(TableId other) {
        return other != null && canonicalKey.equals(other.canonicalKey);
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof TableId other)) return false;
        return hash == other.hash && canonicalKey.equals(other.canonicalKey);
    }

    @Override
    public int hashCode() {
        return hash;
    }

    @Override
    public int compareTo(TableId other) {
        return this.canonicalKey.compareTo(other.canonicalKey);
    }

    @Override
    public String toString() {
        return qualifiedName;
    }

    private static String stripQuotes(String value) {
        if (value.length() >= 2) {
            char first = value.charAt(0);
            char last = value.charAt(value.length() - 1);
            if ((first == '"' && last == '"')
                    || (first == '`' && last == '`')
                    || (first == '[' && last == ']')) {
                return value.substring(1, value.length() - 1).trim();
            }
        }
        return value;
    }
}
