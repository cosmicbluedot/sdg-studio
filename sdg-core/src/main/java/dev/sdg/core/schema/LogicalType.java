package dev.sdg.core.schema;

/**
 * Normalized database-agnostic logical column types mapped from dialect-specific SQL types.
 */
public enum LogicalType {
    STRING,
    CHAR,
    INTEGER,
    BIGINT,
    DECIMAL,
    DOUBLE,
    BOOLEAN,
    DATE,
    TIME,
    TIMESTAMP,
    UUID,
    BINARY,
    JSON,
    XML,
    CLOB,
    ARRAY,
    STRUCT,
    VECTOR
}
