package dev.sdg.core.dialect;

import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.ColumnTypeSpec;
import dev.sdg.core.schema.LogicalType;

import java.util.List;
import java.util.Locale;

/**
 * Maps normalized {@link ColumnDef} + {@link ColumnTypeSpec} metadata into dialect-specific SQL type
 * declarations for {@link DialectDdlGenerator}.
 */
final class DialectColumnTypeMapper {

    private DialectColumnTypeMapper() {}

    static String mapColumnType(DialectId dialectId, ColumnDef col, boolean indexed) {
        String id = dialectId.id();
        return switch (col.logicalType()) {
            case CHAR -> charType(id, col);
            case STRING -> stringType(id, col, indexed);
            case CLOB -> clobType(id, indexed);
            case INTEGER -> switch (id) {
                case "ORACLE" -> "NUMBER(10)";
                case "MYSQL", "MARIADB", "SQL_SERVER" -> "INT";
                case "CLICKHOUSE" -> "Int32";
                default -> "INTEGER";
            };
            case BIGINT -> switch (id) {
                case "ORACLE" -> "NUMBER(19)";
                case "CLICKHOUSE" -> "Int64";
                default -> "BIGINT";
            };
            case DECIMAL -> decimalType(id, col);
            case DOUBLE -> switch (id) {
                case "POSTGRESQL", "COCKROACHDB", "DUCKDB", "GENERIC" -> "DOUBLE PRECISION";
                case "MYSQL", "MARIADB", "DB2_LUW", "DB2_ZOS" -> "DOUBLE";
                case "SQL_SERVER" -> "FLOAT";
                case "ORACLE" -> "BINARY_DOUBLE";
                case "CLICKHOUSE" -> "Float64";
                default -> "DOUBLE PRECISION";
            };
            case BOOLEAN -> switch (id) {
                case "SQL_SERVER" -> "BIT";
                case "ORACLE" -> "NUMBER(1)";
                case "DB2_ZOS" -> "SMALLINT";
                case "CLICKHOUSE" -> "Bool";
                default -> "BOOLEAN";
            };
            case DATE -> "DATE";
            case TIME -> switch (id) {
                case "ORACLE" -> "VARCHAR2(16)";
                case "CLICKHOUSE" -> "String";
                default -> "TIME";
            };
            case TIMESTAMP -> switch (id) {
                case "MYSQL", "MARIADB" -> "DATETIME";
                case "SQL_SERVER" -> "DATETIME2";
                case "CLICKHOUSE" -> "DateTime64(3)";
                default -> "TIMESTAMP";
            };
            case UUID -> switch (id) {
                case "POSTGRESQL", "COCKROACHDB", "DUCKDB", "CLICKHOUSE" -> "UUID";
                case "SQL_SERVER" -> "UNIQUEIDENTIFIER";
                case "MYSQL", "MARIADB", "DB2_LUW", "DB2_ZOS" -> "CHAR(36)";
                case "ORACLE" -> "VARCHAR2(36)";
                default -> "VARCHAR(36)";
            };
            case JSON -> jsonType(id);
            case XML -> switch (id) {
                case "POSTGRESQL", "SQL_SERVER", "DB2_LUW", "DB2_ZOS" -> "XML";
                case "ORACLE" -> "XMLTYPE";
                case "MYSQL", "MARIADB" -> "LONGTEXT";
                case "CLICKHOUSE" -> "String";
                default -> "CLOB";
            };
            case BINARY -> binaryType(id, col, indexed);
            case ARRAY -> arrayType(id, col);
            case STRUCT -> structType(id, col);
            case VECTOR -> vectorType(id, col);
        };
    }

    private static String jsonType(String id) {
        return switch (id) {
            case "POSTGRESQL", "COCKROACHDB" -> "JSONB";
            case "MYSQL", "MARIADB", "DUCKDB", "CLICKHOUSE" -> "JSON";
            case "SQL_SERVER" -> "NVARCHAR(MAX)";
            default -> "CLOB";
        };
    }

    private static String arrayType(String id, ColumnDef col) {
        ColumnTypeSpec spec = col.effectiveTypeSpec();
        String elemType = scalarElementSql(id, spec.elementType());
        return switch (id) {
            case "POSTGRESQL", "COCKROACHDB", "DUCKDB" -> elemType + "[]";
            case "CLICKHOUSE" -> "Array(" + elemType + ")";
            case "MYSQL", "MARIADB" -> "JSON";
            case "SQL_SERVER" -> "NVARCHAR(MAX)";
            default -> "CLOB";
        };
    }

    private static String structType(String id, ColumnDef col) {
        ColumnTypeSpec spec = col.effectiveTypeSpec();
        List<ColumnTypeSpec.StructField> fields = spec.fields();
        if ("DUCKDB".equals(id) && !fields.isEmpty()) {
            StringBuilder sb = new StringBuilder("STRUCT(");
            for (int i = 0; i < fields.size(); i++) {
                if (i > 0) sb.append(", ");
                ColumnTypeSpec.StructField f = fields.get(i);
                sb.append(f.name()).append(' ').append(scalarElementSql(id, f.type()));
            }
            return sb.append(')').toString();
        }
        if ("CLICKHOUSE".equals(id) && !fields.isEmpty()) {
            StringBuilder sb = new StringBuilder("Tuple(");
            for (int i = 0; i < fields.size(); i++) {
                if (i > 0) sb.append(", ");
                ColumnTypeSpec.StructField f = fields.get(i);
                sb.append(f.name()).append(' ').append(scalarElementSql(id, f.type()));
            }
            return sb.append(')').toString();
        }
        return jsonType(id);
    }

    private static String vectorType(String id, ColumnDef col) {
        ColumnTypeSpec spec = col.effectiveTypeSpec();
        int dims = spec.vectorDimensions() != null && spec.vectorDimensions() > 0 ? spec.vectorDimensions() : 128;
        return switch (id) {
            case "POSTGRESQL", "MARIADB" -> "VECTOR(" + dims + ")";
            case "DUCKDB" -> "FLOAT[" + dims + "]";
            case "CLICKHOUSE" -> "Array(Float32)";
            case "COCKROACHDB" -> "FLOAT8[]";
            case "MYSQL" -> "JSON";
            case "SQL_SERVER" -> "NVARCHAR(MAX)";
            default -> "CLOB";
        };
    }

    private static String scalarElementSql(String id, ColumnTypeSpec elem) {
        LogicalType lt = (elem == null || elem.scalarType() == null) ? LogicalType.STRING : elem.scalarType();
        if ("CLICKHOUSE".equals(id)) {
            return switch (lt) {
                case INTEGER -> "Int32";
                case BIGINT -> "Int64";
                case DOUBLE -> "Float64";
                case BOOLEAN -> "Bool";
                case DATE -> "Date";
                case TIMESTAMP -> "DateTime64(3)";
                case UUID -> "UUID";
                default -> "String";
            };
        }
        return switch (lt) {
            case INTEGER -> "INTEGER";
            case BIGINT -> "BIGINT";
            case DOUBLE -> "DOUBLE PRECISION";
            case DECIMAL -> "DECIMAL(18, 2)";
            case BOOLEAN -> "BOOLEAN";
            case DATE -> "DATE";
            case TIMESTAMP -> "TIMESTAMP";
            case UUID -> "UUID";
            default -> "VARCHAR(255)";
        };
    }

    private static String charType(String id, ColumnDef col) {
        int maxLen = switch (id) {
            case "SQL_SERVER" -> 4_000;
            case "ORACLE" -> 2_000;
            case "DB2_LUW", "DB2_ZOS" -> 254;
            default -> 255;
        };
        int len = (col.length() != null && col.length() > 0) ? Math.min(col.length(), maxLen) : 1;
        if ("CLICKHOUSE".equals(id)) {
            return "FixedString(" + len + ")";
        }
        return ("SQL_SERVER".equals(id) ? "NCHAR(" : "CHAR(") + len + ")";
    }

    private static String stringType(String id, ColumnDef col, boolean indexed) {
        int len = (col.length() != null && col.length() > 0) ? col.length() : 255;
        return switch (id) {
            case "POSTGRESQL", "COCKROACHDB", "DUCKDB" ->
                    (len > 65_535 && !indexed) ? "TEXT" : "VARCHAR(" + Math.min(len, 65_535) + ")";
            case "CLICKHOUSE" -> "String";
            case "MYSQL", "MARIADB" -> len > 16_383
                    ? (indexed ? "VARCHAR(255)" : "TEXT")
                    : "VARCHAR(" + (indexed ? Math.min(len, 255) : len) + ")";
            case "SQL_SERVER" -> len > 4_000
                    ? (indexed ? "NVARCHAR(450)" : "NVARCHAR(MAX)")
                    : "NVARCHAR(" + (indexed ? Math.min(len, 450) : len) + ")";
            case "ORACLE" -> len > 4_000
                    ? (indexed ? "VARCHAR2(4000)" : "CLOB")
                    : "VARCHAR2(" + len + ")";
            case "DB2_LUW", "DB2_ZOS" -> len > 32_672
                    ? (indexed ? "VARCHAR(255)" : "CLOB")
                    : "VARCHAR(" + len + ")";
            default -> (indexed && len > 32_672)
                    ? "VARCHAR(255)"
                    : (len > 65_535 ? "CLOB" : "VARCHAR(" + len + ")");
        };
    }

    private static String clobType(String id, boolean indexed) {
        return switch (id) {
            case "POSTGRESQL", "COCKROACHDB", "DUCKDB" -> "TEXT";
            case "CLICKHOUSE" -> "String";
            case "MYSQL", "MARIADB" -> indexed ? "VARCHAR(255)" : "LONGTEXT";
            case "SQL_SERVER" -> indexed ? "NVARCHAR(450)" : "NVARCHAR(MAX)";
            case "ORACLE" -> indexed ? "VARCHAR2(4000)" : "CLOB";
            default -> indexed ? "VARCHAR(255)" : "CLOB";
        };
    }

    private static String decimalType(String id, ColumnDef col) {
        int maxPrecision = switch (id) {
            case "MYSQL", "MARIADB" -> 65;
            case "DB2_LUW", "DB2_ZOS" -> 31;
            default -> 38;
        };
        int precision = (col.precision() != null && col.precision() > 0)
                ? Math.min(col.precision(), maxPrecision) : 18;
        int scale = (col.scale() != null && col.scale() >= 0)
                ? Math.min(col.scale(), precision) : 2;
        String sqlName = switch (id) {
            case "POSTGRESQL", "COCKROACHDB" -> "NUMERIC";
            case "ORACLE" -> "NUMBER";
            case "CLICKHOUSE" -> "Decimal";
            default -> "DECIMAL";
        };
        return sqlName + "(" + precision + ", " + scale + ")";
    }

    private static String binaryType(String id, ColumnDef col, boolean indexed) {
        int len = (col.length() != null && col.length() > 0) ? col.length() : 0;
        return switch (id) {
            case "POSTGRESQL", "COCKROACHDB" -> "BYTEA";
            case "CLICKHOUSE" -> "String";
            case "MYSQL", "MARIADB" -> (len > 0 && len <= 65_535)
                    ? "VARBINARY(" + (indexed ? Math.min(len, 255) : len) + ")"
                    : (indexed ? "VARBINARY(255)" : "LONGBLOB");
            case "SQL_SERVER" -> (len > 0 && len <= 8_000)
                    ? "VARBINARY(" + (indexed ? Math.min(len, 900) : len) + ")"
                    : (indexed ? "VARBINARY(900)" : "VARBINARY(MAX)");
            default -> "BLOB";
        };
    }

    static String buildIdentityClause(DialectId dialectId, ColumnDef col) {
        if (!col.identity()) {
            return "";
        }
        LogicalType lt = col.logicalType();
        if (lt != LogicalType.INTEGER && lt != LogicalType.BIGINT && lt != LogicalType.DECIMAL) {
            return "";
        }
        return switch (dialectId.id()) {
            case "SQL_SERVER" -> " IDENTITY(1,1)";
            case "MYSQL", "MARIADB" -> " AUTO_INCREMENT";
            case "CLICKHOUSE" -> "";
            default -> " GENERATED BY DEFAULT AS IDENTITY";
        };
    }
}
