package dev.sdg.core.schema;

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
public record TableId(String dataSource, String schema, String name) implements Comparable<TableId> {

    public TableId(String schema, String name) {
        this(null, schema, name);
    }

    public TableId {
        Objects.requireNonNull(name, "Table name must not be null");
        dataSource = (dataSource == null || dataSource.isBlank()) ? null : stripQuotes(dataSource.trim());
        schema = (schema == null || schema.isBlank()) ? null : stripQuotes(schema.trim());
        name = stripQuotes(name.trim());
        if (name.isEmpty()) {
            throw new IllegalArgumentException("Table name must not be blank");
        }
    }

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
    public String sqlName() {
        return schema == null ? name : schema + "." + name;
    }

    /** Full qualified name including data source prefix when present (e.g. {@code core-db2::CORE.MEMBER}). */
    public String qualifiedName() {
        return dataSource == null ? sqlName() : dataSource + "::" + sqlName();
    }

    public String canonicalKey() {
        return qualifiedName().toUpperCase(Locale.ROOT);
    }

    public boolean matchesIgnoreCase(TableId other) {
        return other != null && canonicalKey().equals(other.canonicalKey());
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof TableId other)) return false;
        return canonicalKey().equals(other.canonicalKey());
    }

    @Override
    public int hashCode() {
        return canonicalKey().hashCode();
    }

    @Override
    public int compareTo(TableId other) {
        return this.canonicalKey().compareTo(other.canonicalKey());
    }

    @Override
    public String toString() {
        return qualifiedName();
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
