package dev.sdg.core.dialect;

/**
 * Supported relational database dialects.
 */
public enum DialectType {
    DB2_ZOS,
    DB2_LUW,
    SQL_SERVER,
    POSTGRESQL,
    MYSQL,
    ORACLE,
    GENERIC;

    public DialectId toDialectId() {
        return DialectId.from(this);
    }
}
