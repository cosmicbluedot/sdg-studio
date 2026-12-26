package dev.sdg.exporters.parquet;

import dev.sdg.core.generator.GeneratedRow;
import dev.sdg.core.schema.ColumnDef;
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
import org.apache.parquet.schema.Types;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Map;

/**
 * Zero-Avro direct Parquet {@link WriteSupport} streaming {@link GeneratedRow} values straight
 * into Parquet's {@link RecordConsumer} without allocating intermediate Avro records or compiling
 * per-cell column-name sanitization regexes.
 */
final class GeneratedRowWriteSupport extends WriteSupport<GeneratedRow> {

    enum FieldEncoding {
        INT32, INT64, DOUBLE, BOOLEAN, BINARY, STRING,
        DEC_INT32, DEC_INT64, DEC_BINARY,
        DATE_INT32, TIME_MICROS, TIMESTAMP_MICROS
    }

    private final MessageType schema;
    private final String[] sourceNames;
    private final String[] fieldNames;
    private final FieldEncoding[] encodings;
    private final int[] decimalScales;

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
        this.sourceNames = new String[n];
        this.fieldNames = new String[n];
        this.encodings = new FieldEncoding[n];
        this.decimalScales = new int[n];

        Types.MessageTypeBuilder builder = Types.buildMessage();
        for (int i = 0; i < n; i++) {
            ColumnDef col = cols.get(i);
            String fieldName = sanitizeFieldName(col.name());
            sourceNames[i] = col.name();
            fieldNames[i] = fieldName;
            FieldEncoding enc = selectEncoding(col, typeMode, downgradeTemporalToString);
            encodings[i] = enc;
            decimalScales[i] = resolveScale(col);
            addField(builder, fieldName, enc, col, decimalScales[i]);
        }
        this.schema = builder.named(sanitizeFieldName(table.id().name()));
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
        for (int i = 0; i < sourceNames.length; i++) {
            Object val = row.get(sourceNames[i]);
            if (val == null) continue;
            rc.startField(fieldNames[i], i);
            writeValue(rc, encodings[i], decimalScales[i], val);
            rc.endField(fieldNames[i], i);
        }
        rc.endMessage();
    }

    private static void writeValue(RecordConsumer rc, FieldEncoding enc, int scale, Object val) {
        switch (enc) {
            case INT32 -> rc.addInteger(val instanceof Number n ? n.intValue() : Integer.parseInt(val.toString()));
            case INT64 -> rc.addLong(val instanceof Number n ? n.longValue() : Long.parseLong(val.toString()));
            case DOUBLE -> rc.addDouble(val instanceof Number n ? n.doubleValue() : Double.parseDouble(val.toString()));
            case BOOLEAN -> rc.addBoolean(val instanceof Boolean b ? b : Boolean.parseBoolean(val.toString()));
            case BINARY -> {
                byte[] bytes = val instanceof byte[] b ? b : val.toString().getBytes(StandardCharsets.UTF_8);
                rc.addBinary(Binary.fromReusedByteArray(bytes));
            }
            case STRING -> {
                String text = val instanceof BigDecimal bd ? bd.toPlainString() : val.toString();
                rc.addBinary(Binary.fromString(text));
            }
            case DEC_INT32 -> {
                try {
                    rc.addInteger(toScaledDecimal(val, scale).unscaledValue().intValueExact());
                } catch (ArithmeticException ex) {
                    rc.addInteger(0);
                }
            }
            case DEC_INT64 -> {
                try {
                    rc.addLong(toScaledDecimal(val, scale).unscaledValue().longValueExact());
                } catch (ArithmeticException ex) {
                    rc.addLong(0L);
                }
            }
            case DEC_BINARY -> rc.addBinary(Binary.fromReusedByteArray(
                    toScaledDecimal(val, scale).unscaledValue().toByteArray()));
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

    private static BigDecimal toScaledDecimal(Object val, int scale) {
        BigDecimal bd = val instanceof BigDecimal b ? b : new BigDecimal(val.toString());
        return bd.setScale(scale, RoundingMode.HALF_UP);
    }

    private static FieldEncoding selectEncoding(
            ColumnDef col,
            ParquetExporter.ParquetTypeMode typeMode,
            boolean downgradeTemporalToString
    ) {
        LogicalType lt = col.logicalType();
        if (typeMode == ParquetExporter.ParquetTypeMode.NATIVE_LOGICAL) {
            if (lt == LogicalType.DECIMAL && col.precision() != null && col.precision() >= 1) {
                int p = col.precision();
                if (p <= 9) return FieldEncoding.DEC_INT32;
                if (p <= 18) return FieldEncoding.DEC_INT64;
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

    private static void addField(
            Types.MessageTypeBuilder builder,
            String name,
            FieldEncoding enc,
            ColumnDef col,
            int scale
    ) {
        switch (enc) {
            case INT32 -> builder.optional(PrimitiveTypeName.INT32).named(name);
            case INT64 -> builder.optional(PrimitiveTypeName.INT64).named(name);
            case DOUBLE -> builder.optional(PrimitiveTypeName.DOUBLE).named(name);
            case BOOLEAN -> builder.optional(PrimitiveTypeName.BOOLEAN).named(name);
            case BINARY -> builder.optional(PrimitiveTypeName.BINARY).named(name);
            case STRING -> builder.optional(PrimitiveTypeName.BINARY)
                    .as(LogicalTypeAnnotation.stringType()).named(name);
            case DEC_INT32 -> builder.optional(PrimitiveTypeName.INT32)
                    .as(LogicalTypeAnnotation.decimalType(scale, col.precision())).named(name);
            case DEC_INT64 -> builder.optional(PrimitiveTypeName.INT64)
                    .as(LogicalTypeAnnotation.decimalType(scale, col.precision())).named(name);
            case DEC_BINARY -> builder.optional(PrimitiveTypeName.BINARY)
                    .as(LogicalTypeAnnotation.decimalType(scale, col.precision())).named(name);
            case DATE_INT32 -> builder.optional(PrimitiveTypeName.INT32)
                    .as(LogicalTypeAnnotation.dateType()).named(name);
            case TIME_MICROS -> builder.optional(PrimitiveTypeName.INT64)
                    .as(LogicalTypeAnnotation.timeType(false, LogicalTypeAnnotation.TimeUnit.MICROS)).named(name);
            case TIMESTAMP_MICROS -> builder.optional(PrimitiveTypeName.INT64)
                    .as(LogicalTypeAnnotation.timestampType(false, LogicalTypeAnnotation.TimeUnit.MICROS)).named(name);
        }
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
