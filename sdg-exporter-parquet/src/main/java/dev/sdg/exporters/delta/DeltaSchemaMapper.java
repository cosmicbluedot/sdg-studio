package dev.sdg.exporters.delta;

import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.ColumnTypeSpec;
import dev.sdg.core.schema.LogicalType;
import dev.sdg.core.schema.TableDef;
import dev.sdg.exporters.parquet.ParquetExporter;
import tools.jackson.databind.json.JsonMapper;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Maps {@link TableDef} columns into Delta Lake {@code schemaString} JSON with monotonic 1-based
 * {@code parquet.field.id} metadata matching {@code GeneratedRowWriteSupport}.
 */
public final class DeltaSchemaMapper {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private DeltaSchemaMapper() {}

    public static String toSchemaString(TableDef table, ParquetExporter.ParquetTypeMode typeMode) {
        ParquetExporter.ParquetTypeMode mode =
                typeMode != null ? typeMode : ParquetExporter.ParquetTypeMode.STRING_COMPAT;
        int[] nextId = {1};
        List<Map<String, Object>> fields = new ArrayList<>();
        for (ColumnDef col : table.generatableColumns()) {
            fields.add(buildStructField(col.name(), col.effectiveTypeSpec(), col, col.nullable(), mode, nextId));
        }
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("type", "struct");
        root.put("fields", fields);
        return JSON.writeValueAsString(root);
    }

    private static Map<String, Object> buildStructField(
            String rawName,
            ColumnTypeSpec spec,
            ColumnDef col,
            boolean nullable,
            ParquetExporter.ParquetTypeMode mode,
            int[] nextId
    ) {
        int fieldId = nextId[0]++;
        Object deltaType = mapType(spec, col, mode, nextId);
        Map<String, Object> field = new LinkedHashMap<>();
        field.put("name", ParquetExporter.sanitizeFieldName(rawName));
        field.put("type", deltaType);
        field.put("nullable", nullable);
        field.put("metadata", Map.of("parquet.field.id", fieldId));
        return field;
    }

    private static Object mapType(
            ColumnTypeSpec spec,
            ColumnDef col,
            ParquetExporter.ParquetTypeMode mode,
            int[] nextId
    ) {
        return switch (spec.kind()) {
            case ARRAY -> {
                ColumnTypeSpec elemSpec = spec.elementType() != null
                        ? spec.elementType()
                        : ColumnTypeSpec.scalar(LogicalType.STRING);
                nextId[0]++; // matches element field ID in GeneratedRowWriteSupport
                Object elemType = mapType(elemSpec, null, mode, nextId);
                Map<String, Object> arr = new LinkedHashMap<>();
                arr.put("type", "array");
                arr.put("elementType", elemType);
                arr.put("containsNull", true);
                yield arr;
            }
            case VECTOR -> {
                nextId[0]++; // matches float element field ID in GeneratedRowWriteSupport
                Map<String, Object> arr = new LinkedHashMap<>();
                arr.put("type", "array");
                arr.put("elementType", "float");
                arr.put("containsNull", true);
                yield arr;
            }
            case STRUCT -> {
                List<ColumnTypeSpec.StructField> structFields = spec.fields().isEmpty()
                        ? List.of(
                                new ColumnTypeSpec.StructField("id", ColumnTypeSpec.scalar(LogicalType.BIGINT), true),
                                new ColumnTypeSpec.StructField("label", ColumnTypeSpec.scalar(LogicalType.STRING), true))
                        : spec.fields();
                List<Map<String, Object>> mapped = new ArrayList<>(structFields.size());
                for (ColumnTypeSpec.StructField sf : structFields) {
                    mapped.add(buildStructField(sf.name(), sf.type(), null, sf.nullable(), mode, nextId));
                }
                Map<String, Object> st = new LinkedHashMap<>();
                st.put("type", "struct");
                st.put("fields", mapped);
                yield st;
            }
            case JSONB -> "string";
            case SCALAR -> {
                LogicalType lt = spec.scalarType() != null ? spec.scalarType() : col.logicalType();
                yield mapScalar(lt, col, mode);
            }
        };
    }

    private static String mapScalar(LogicalType lt, ColumnDef col, ParquetExporter.ParquetTypeMode mode) {
        if (mode == ParquetExporter.ParquetTypeMode.NATIVE_LOGICAL) {
            if (lt == LogicalType.DECIMAL && col != null && col.precision() != null && col.precision() >= 1) {
                int scale = col.scale() == null || col.scale() < 0
                        ? 0
                        : Math.min(col.scale(), col.precision());
                return "decimal(" + col.precision() + "," + scale + ")";
            }
            if (lt == LogicalType.DATE) {
                return "date";
            }
            if (lt == LogicalType.TIMESTAMP) {
                return "timestamp";
            }
        }
        return switch (lt) {
            case INTEGER -> "integer";
            case BIGINT -> "long";
            case DOUBLE -> "double";
            case BOOLEAN -> "boolean";
            case BINARY -> "binary";
            default -> "string";
        };
    }
}
