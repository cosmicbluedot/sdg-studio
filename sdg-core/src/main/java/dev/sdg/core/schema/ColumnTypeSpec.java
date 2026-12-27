package dev.sdg.core.schema;

import dev.sdg.core.api.PublicApi;

import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * Rich structural type specification for complex SQL types ({@code ARRAY}, {@code STRUCT},
 * {@code JSONB}, {@code VECTOR}) attached optionally to {@link ColumnDef}.
 */
@PublicApi
public record ColumnTypeSpec(
        Kind kind,
        LogicalType scalarType,
        ColumnTypeSpec elementType,
        List<StructField> fields,
        Integer vectorDimensions,
        String vectorElementType
) {
    @PublicApi
    public enum Kind {
        SCALAR,
        ARRAY,
        STRUCT,
        JSONB,
        VECTOR
    }

    @PublicApi
    public record StructField(String name, ColumnTypeSpec type, boolean nullable) {
        public StructField {
            Objects.requireNonNull(name, "StructField name must not be null");
            type = type == null ? ColumnTypeSpec.scalar(LogicalType.STRING) : type;
        }
    }

    public ColumnTypeSpec {
        Objects.requireNonNull(kind, "ColumnTypeSpec.kind must not be null");
        fields = fields == null ? List.of() : List.copyOf(fields);
    }

    public static ColumnTypeSpec scalar(LogicalType scalarType) {
        return new ColumnTypeSpec(
                Kind.SCALAR,
                scalarType == null ? LogicalType.STRING : scalarType,
                null,
                List.of(),
                null,
                null
        );
    }

    public static ColumnTypeSpec jsonb() {
        return new ColumnTypeSpec(Kind.JSONB, LogicalType.JSON, null, List.of(), null, null);
    }

    public static ColumnTypeSpec array(ColumnTypeSpec elementType) {
        return new ColumnTypeSpec(
                Kind.ARRAY,
                LogicalType.ARRAY,
                elementType == null ? scalar(LogicalType.STRING) : elementType,
                List.of(),
                null,
                null
        );
    }

    public static ColumnTypeSpec struct(List<StructField> fields) {
        return new ColumnTypeSpec(Kind.STRUCT, LogicalType.STRUCT, null, fields, null, null);
    }

    public static ColumnTypeSpec vector(Integer dimensions, String elementType) {
        Integer dim = (dimensions != null && dimensions > 0) ? dimensions : 128;
        String elem = (elementType == null || elementType.isBlank()) ? "FLOAT" : elementType.trim().toUpperCase(Locale.ROOT);
        return new ColumnTypeSpec(Kind.VECTOR, LogicalType.VECTOR, null, List.of(), dim, elem);
    }

    public static ColumnTypeSpec deriveFrom(LogicalType logicalType, String rawSqlType) {
        LogicalType lt = logicalType == null ? LogicalType.STRING : logicalType;
        if (lt == LogicalType.JSON && rawSqlType != null && rawSqlType.trim().equalsIgnoreCase("JSONB")) {
            return jsonb();
        }
        return switch (lt) {
            case ARRAY -> array(scalar(LogicalType.STRING));
            case STRUCT -> struct(List.of());
            case VECTOR -> vector(128, "FLOAT");
            default -> scalar(lt);
        };
    }
}
