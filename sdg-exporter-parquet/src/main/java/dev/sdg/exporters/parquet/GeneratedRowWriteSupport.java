package dev.sdg.exporters.parquet;

import dev.sdg.core.generator.GeneratedRow;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.ColumnTypeSpec;
import dev.sdg.core.schema.LogicalType;
import dev.sdg.core.schema.TableDef;
import org.apache.hadoop.conf.Configuration;
import org.apache.parquet.conf.ParquetConfiguration;
import org.apache.parquet.hadoop.api.WriteSupport;
import org.apache.parquet.io.api.Binary;
import org.apache.parquet.io.api.RecordConsumer;
import org.apache.parquet.schema.LogicalTypeAnnotation;
import org.apache.parquet.schema.MessageType;
import org.apache.parquet.schema.PrimitiveType.PrimitiveTypeName;
import org.apache.parquet.schema.Type;
import org.apache.parquet.schema.Types;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * Zero-Avro direct Parquet {@link WriteSupport} streaming {@link GeneratedRow} values straight
 * into Parquet's {@link RecordConsumer} with monotonic 1-based {@code parquet.field.id}
 * assignments ({@code 1..N}) across scalar, {@code JSONB}, 3-level {@code LIST},
 * {@code VECTOR}, and nested {@code STRUCT} columns.
 */
final class GeneratedRowWriteSupport extends WriteSupport<GeneratedRow> {

    enum FieldEncoding {
        INT32, INT64, FLOAT, DOUBLE, BOOLEAN, BINARY, STRING, JSONB_NATIVE,
        DEC_INT32, DEC_INT64, DEC_BINARY,
        DATE_INT32, TIME_MICROS, TIMESTAMP_MICROS,
        LIST, STRUCT
    }

    private record FieldNode(
            String sourceName,
            String parquetName,
            int fieldId,
            FieldEncoding encoding,
            int decimalScale,
            int precision,
            FieldNode elementNode,
            FieldNode[] structChildren
    ) {}

    private final MessageType schema;
    private final FieldNode[] topNodes;

    private RecordConsumer recordConsumer;

    GeneratedRowWriteSupport(TableDef table, List<ColumnDef> cols, ParquetExporter.ParquetTypeMode typeMode) {
        this(table, cols, typeMode, false);
    }

    GeneratedRowWriteSupport(
            TableDef table,
            List<ColumnDef> cols,
            ParquetExporter.ParquetTypeMode typeMode,
            boolean downgradeTemporalToString
    ) {
        int n = cols.size();
        this.topNodes = new FieldNode[n];
        int[] nextId = {1};

        Types.MessageTypeBuilder builder = Types.buildMessage();
        for (int i = 0; i < n; i++) {
            ColumnDef col = cols.get(i);
            String fieldName = sanitizeFieldName(col.name());
            FieldNode node = compileColumnNode(
                    col.name(), fieldName, col.effectiveTypeSpec(), col,
                    typeMode, downgradeTemporalToString, nextId);
            topNodes[i] = node;
            builder.addField(buildParquetType(node));
        }
        this.schema = builder.named(sanitizeFieldName(table.id().name()));
    }

    MessageType schema() {
        return schema;
    }

    @Override
    public WriteContext init(Configuration configuration) {
        return new WriteContext(schema, Map.of());
    }

    @Override
    public WriteContext init(ParquetConfiguration configuration) {
        return new WriteContext(schema, Map.of());
    }

    @Override
    public void prepareForWrite(RecordConsumer recordConsumer) {
        this.recordConsumer = recordConsumer;
    }

    @Override
    public void write(GeneratedRow row) {
        RecordConsumer rc = this.recordConsumer;
        rc.startMessage();
        for (int i = 0; i < topNodes.length; i++) {
            FieldNode node = topNodes[i];
            Object val = row.get(node.sourceName());
            if (val == null) continue;
            rc.startField(node.parquetName(), i);
            writeNodeValue(rc, node, val);
            rc.endField(node.parquetName(), i);
        }
        rc.endMessage();
    }

    private static FieldNode compileColumnNode(
            String sourceName,
            String parquetName,
            ColumnTypeSpec spec,
            ColumnDef col,
            ParquetExporter.ParquetTypeMode typeMode,
            boolean downgradeTemporalToString,
            int[] nextId
    ) {
        int fieldId = nextId[0]++;
        return switch (spec.kind()) {
            case ARRAY -> {
                ColumnTypeSpec elemSpec = spec.elementType() != null
                        ? spec.elementType()
                        : ColumnTypeSpec.scalar(LogicalType.STRING);
                FieldNode elemNode = compileColumnNode(
                        "element", "element", elemSpec, null, typeMode, downgradeTemporalToString, nextId);
                yield new FieldNode(sourceName, parquetName, fieldId, FieldEncoding.LIST, 0, 0, elemNode, null);
            }
            case VECTOR -> {
                int elemId = nextId[0]++;
                FieldNode elemNode = new FieldNode(
                        "element", "element", elemId, FieldEncoding.FLOAT, 0, 0, null, null);
                yield new FieldNode(sourceName, parquetName, fieldId, FieldEncoding.LIST, 0, 0, elemNode, null);
            }
            case STRUCT -> {
                List<ColumnTypeSpec.StructField> fields = spec.fields().isEmpty()
                        ? List.of(
                                new ColumnTypeSpec.StructField("id", ColumnTypeSpec.scalar(LogicalType.BIGINT), true),
                                new ColumnTypeSpec.StructField("label", ColumnTypeSpec.scalar(LogicalType.STRING), true))
                        : spec.fields();
                FieldNode[] children = new FieldNode[fields.size()];
                for (int i = 0; i < fields.size(); i++) {
                    ColumnTypeSpec.StructField sf = fields.get(i);
                    children[i] = compileColumnNode(
                            sf.name(), sanitizeFieldName(sf.name()), sf.type(), null,
                            typeMode, downgradeTemporalToString, nextId);
                }
                yield new FieldNode(sourceName, parquetName, fieldId, FieldEncoding.STRUCT, 0, 0, null, children);
            }
            case JSONB -> {
                FieldEncoding enc = typeMode == ParquetExporter.ParquetTypeMode.NATIVE_LOGICAL
                        ? FieldEncoding.JSONB_NATIVE
                        : FieldEncoding.STRING;
                yield new FieldNode(sourceName, parquetName, fieldId, enc, 0, 0, null, null);
            }
            case SCALAR -> {
                LogicalType lt = spec.scalarType() != null
                        ? spec.scalarType()
                        : (col != null ? col.logicalType() : LogicalType.STRING);
                Integer precision = col != null ? col.precision() : null;
                int scale = col != null ? resolveScale(col) : 0;
                FieldEncoding enc = selectEncoding(lt, precision, typeMode, downgradeTemporalToString);
                yield new FieldNode(sourceName, parquetName, fieldId, enc, scale,
                        precision != null ? precision : 0, null, null);
            }
        };
    }

    private static Type buildParquetType(FieldNode node) {
        return switch (node.encoding()) {
            case LIST -> Types.optionalList()
                    .id(node.fieldId())
                    .element(buildParquetType(node.elementNode()))
                    .named(node.parquetName());
            case STRUCT -> {
                Types.GroupBuilder<org.apache.parquet.schema.GroupType> gb =
                        Types.optionalGroup().id(node.fieldId());
                for (FieldNode child : node.structChildren()) {
                    gb = gb.addField(buildParquetType(child));
                }
                yield gb.named(node.parquetName());
            }
            case INT32 -> Types.optional(PrimitiveTypeName.INT32).id(node.fieldId()).named(node.parquetName());
            case INT64 -> Types.optional(PrimitiveTypeName.INT64).id(node.fieldId()).named(node.parquetName());
            case FLOAT -> Types.optional(PrimitiveTypeName.FLOAT).id(node.fieldId()).named(node.parquetName());
            case DOUBLE -> Types.optional(PrimitiveTypeName.DOUBLE).id(node.fieldId()).named(node.parquetName());
            case BOOLEAN -> Types.optional(PrimitiveTypeName.BOOLEAN).id(node.fieldId()).named(node.parquetName());
            case BINARY -> Types.optional(PrimitiveTypeName.BINARY).id(node.fieldId()).named(node.parquetName());
            case STRING -> Types.optional(PrimitiveTypeName.BINARY).id(node.fieldId())
                    .as(LogicalTypeAnnotation.stringType()).named(node.parquetName());
            case JSONB_NATIVE -> Types.optional(PrimitiveTypeName.BINARY).id(node.fieldId())
                    .as(LogicalTypeAnnotation.jsonType()).named(node.parquetName());
            case DEC_INT32 -> Types.optional(PrimitiveTypeName.INT32).id(node.fieldId())
                    .as(LogicalTypeAnnotation.decimalType(node.decimalScale(), node.precision()))
                    .named(node.parquetName());
            case DEC_INT64 -> Types.optional(PrimitiveTypeName.INT64).id(node.fieldId())
                    .as(LogicalTypeAnnotation.decimalType(node.decimalScale(), node.precision()))
                    .named(node.parquetName());
            case DEC_BINARY -> Types.optional(PrimitiveTypeName.BINARY).id(node.fieldId())
                    .as(LogicalTypeAnnotation.decimalType(node.decimalScale(), node.precision()))
                    .named(node.parquetName());
            case DATE_INT32 -> Types.optional(PrimitiveTypeName.INT32).id(node.fieldId())
                    .as(LogicalTypeAnnotation.dateType()).named(node.parquetName());
            case TIME_MICROS -> Types.optional(PrimitiveTypeName.INT64).id(node.fieldId())
                    .as(LogicalTypeAnnotation.timeType(false, LogicalTypeAnnotation.TimeUnit.MICROS))
                    .named(node.parquetName());
            case TIMESTAMP_MICROS -> Types.optional(PrimitiveTypeName.INT64).id(node.fieldId())
                    .as(LogicalTypeAnnotation.timestampType(false, LogicalTypeAnnotation.TimeUnit.MICROS))
                    .named(node.parquetName());
        };
    }

    private static void writeNodeValue(RecordConsumer rc, FieldNode node, Object val) {
        switch (node.encoding()) {
            case LIST -> writeListValue(rc, node.elementNode(), val);
            case STRUCT -> writeStructValue(rc, node.structChildren(), val);
            case INT32 -> rc.addInteger(val instanceof Number n ? n.intValue() : Integer.parseInt(val.toString()));
            case INT64 -> rc.addLong(val instanceof Number n ? n.longValue() : Long.parseLong(val.toString()));
            case FLOAT -> rc.addFloat(val instanceof Number n ? n.floatValue() : Float.parseFloat(val.toString()));
            case DOUBLE -> rc.addDouble(val instanceof Number n ? n.doubleValue() : Double.parseDouble(val.toString()));
            case BOOLEAN -> rc.addBoolean(val instanceof Boolean b ? b : Boolean.parseBoolean(val.toString()));
            case BINARY -> {
                byte[] bytes = val instanceof byte[] b ? b : val.toString().getBytes(StandardCharsets.UTF_8);
                rc.addBinary(Binary.fromReusedByteArray(bytes));
            }
            case STRING, JSONB_NATIVE -> {
                String text = val instanceof BigDecimal bd ? bd.toPlainString() : val.toString();
                rc.addBinary(Binary.fromString(text));
            }
            case DEC_INT32 -> {
                try {
                    rc.addInteger(toScaledDecimal(val, node.decimalScale()).unscaledValue().intValueExact());
                } catch (ArithmeticException ex) {
                    rc.addInteger(0);
                }
            }
            case DEC_INT64 -> {
                try {
                    rc.addLong(toScaledDecimal(val, node.decimalScale()).unscaledValue().longValueExact());
                } catch (ArithmeticException ex) {
                    rc.addLong(0L);
                }
            }
            case DEC_BINARY -> rc.addBinary(Binary.fromReusedByteArray(
                    toScaledDecimal(val, node.decimalScale()).unscaledValue().toByteArray()));
            case DATE_INT32 -> {
                try {
                    LocalDate d = val instanceof LocalDate ld ? ld : LocalDate.parse(val.toString());
                    rc.addInteger(Math.toIntExact(d.toEpochDay()));
                } catch (DateTimeParseException ex) {
                    rc.addInteger(0);
                }
            }
            case TIME_MICROS -> {
                try {
                    LocalTime t = val instanceof LocalTime lt ? lt : LocalTime.parse(val.toString());
                    rc.addLong(t.toNanoOfDay() / 1_000L);
                } catch (DateTimeParseException ex) {
                    rc.addLong(0L);
                }
            }
            case TIMESTAMP_MICROS -> {
                try {
                    LocalDateTime dt = val instanceof LocalDateTime ldt ? ldt : LocalDateTime.parse(val.toString());
                    long micros = Math.addExact(Math.multiplyExact(dt.toEpochSecond(ZoneOffset.UTC), 1_000_000L),
                            dt.getNano() / 1_000L);
                    rc.addLong(micros);
                } catch (DateTimeParseException ex) {
                    rc.addLong(0L);
                }
            }
        }
    }

    private static void writeListValue(RecordConsumer rc, FieldNode elemNode, Object val) {
        List<?> items = toList(val);
        rc.startGroup();
        if (!items.isEmpty()) {
            rc.startField("list", 0);
            for (Object item : items) {
                rc.startGroup();
                if (item != null) {
                    rc.startField("element", 0);
                    writeNodeValue(rc, elemNode, item);
                    rc.endField("element", 0);
                }
                rc.endGroup();
            }
            rc.endField("list", 0);
        }
        rc.endGroup();
    }

    private static void writeStructValue(RecordConsumer rc, FieldNode[] children, Object val) {
        Map<?, ?> map = val instanceof Map<?, ?> m ? m : Map.of();
        rc.startGroup();
        for (int fi = 0; fi < children.length; fi++) {
            FieldNode child = children[fi];
            Object childVal = map.get(child.sourceName());
            if (childVal != null) {
                rc.startField(child.parquetName(), fi);
                writeNodeValue(rc, child, childVal);
                rc.endField(child.parquetName(), fi);
            }
        }
        rc.endGroup();
    }

    private static List<?> toList(Object val) {
        if (val instanceof List<?> list) {
            return list;
        }
        if (val instanceof Collection<?> col) {
            return new ArrayList<>(col);
        }
        if (val instanceof float[] fa) {
            List<Float> list = new ArrayList<>(fa.length);
            for (float f : fa) {
                list.add(f);
            }
            return list;
        }
        if (val instanceof double[] da) {
            List<Double> list = new ArrayList<>(da.length);
            for (double d : da) {
                list.add(d);
            }
            return list;
        }
        return List.of(val);
    }

    private static BigDecimal toScaledDecimal(Object val, int scale) {
        BigDecimal bd = val instanceof BigDecimal b ? b : new BigDecimal(val.toString());
        return bd.setScale(scale, RoundingMode.HALF_UP);
    }

    private static FieldEncoding selectEncoding(
            LogicalType lt,
            Integer precision,
            ParquetExporter.ParquetTypeMode typeMode,
            boolean downgradeTemporalToString
    ) {
        if (typeMode == ParquetExporter.ParquetTypeMode.NATIVE_LOGICAL) {
            if (lt == LogicalType.DECIMAL && precision != null && precision >= 1) {
                if (precision <= 9) return FieldEncoding.DEC_INT32;
                if (precision <= 18) return FieldEncoding.DEC_INT64;
                return FieldEncoding.DEC_BINARY;
            }
            if (!downgradeTemporalToString) {
                if (lt == LogicalType.DATE) return FieldEncoding.DATE_INT32;
                if (lt == LogicalType.TIME) return FieldEncoding.TIME_MICROS;
                if (lt == LogicalType.TIMESTAMP) return FieldEncoding.TIMESTAMP_MICROS;
            }
        }
        return switch (lt) {
            case INTEGER -> FieldEncoding.INT32;
            case BIGINT -> FieldEncoding.INT64;
            case DOUBLE -> FieldEncoding.DOUBLE;
            case BOOLEAN -> FieldEncoding.BOOLEAN;
            case BINARY -> FieldEncoding.BINARY;
            default -> FieldEncoding.STRING;
        };
    }

    private static int resolveScale(ColumnDef col) {
        if (col.scale() == null || col.scale() < 0) return 0;
        if (col.precision() != null && col.precision() >= 1) {
            return Math.min(col.scale(), col.precision());
        }
        return col.scale();
    }

    static String sanitizeFieldName(String raw) {
        StringBuilder sb = new StringBuilder(raw.length() + 1);
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            boolean ok = (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_';
            sb.append(ok ? c : '_');
        }
        if (sb.isEmpty() || Character.isDigit(sb.charAt(0))) {
            sb.insert(0, '_');
        }
        return sb.toString();
    }
}
