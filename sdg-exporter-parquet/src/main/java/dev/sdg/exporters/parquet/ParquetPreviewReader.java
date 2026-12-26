package dev.sdg.exporters.parquet;

import org.apache.parquet.ParquetReadOptions;
import org.apache.parquet.column.page.PageReadStore;
import org.apache.parquet.conf.PlainParquetConfiguration;
import org.apache.parquet.hadoop.ParquetFileReader;
import org.apache.parquet.hadoop.metadata.BlockMetaData;
import org.apache.parquet.io.ColumnIOFactory;
import org.apache.parquet.io.MessageColumnIO;
import org.apache.parquet.io.RecordReader;
import org.apache.parquet.io.api.Binary;
import org.apache.parquet.io.api.Converter;
import org.apache.parquet.io.api.GroupConverter;
import org.apache.parquet.io.api.PrimitiveConverter;
import org.apache.parquet.io.api.RecordMaterializer;
import org.apache.parquet.schema.GroupType;
import org.apache.parquet.schema.LogicalTypeAnnotation;
import org.apache.parquet.schema.LogicalTypeAnnotation.*;
import org.apache.parquet.schema.MessageType;
import org.apache.parquet.schema.PrimitiveType;
import org.apache.parquet.schema.Type;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.*;
import java.util.function.Consumer;

/**
 * Pure-Java range-backed Parquet preview reader. Reads footer metadata and bounded sample rows
 * via {@link ByteRangeSource} without downloading full Parquet artifacts into memory.
 */
public final class ParquetPreviewReader {

    public static final int DEFAULT_LIMIT = 50;
    public static final int MAX_LIMIT = 200;
    private static final byte[] PAR1_MAGIC = "PAR1".getBytes(StandardCharsets.US_ASCII);

    public record ParquetColumn(String name, String type, boolean nullable) {}

    public record ParquetPreviewData(
            String path,
            long totalRows,
            int rowGroupCount,
            String codec,
            List<ParquetColumn> schema,
            List<Map<String, Object>> rows
    ) {}

    private ParquetPreviewReader() {}

    public static ParquetPreviewData readPreview(ByteRangeSource source, String path, int limit) throws IOException {
        Objects.requireNonNull(source, "source");
        long len = source.length();
        if (len < 12L) {
            throw new IllegalArgumentException("Artifact is too small to be a valid Parquet file (" + len + " bytes): " + path);
        }
        byte[] header = readExact(source, 0L, 4);
        byte[] footer = readExact(source, len - 4L, 4);
        if (!Arrays.equals(header, PAR1_MAGIC) || !Arrays.equals(footer, PAR1_MAGIC)) {
            throw new IllegalArgumentException("Invalid Parquet PAR1 header or footer magic bytes: " + path);
        }
        int clampedLimit = Math.clamp(limit, 1, MAX_LIMIT);
        ParquetReadOptions readOptions = ParquetReadOptions.builder(new PlainParquetConfiguration())
                .withCodecFactory(PureJavaCodecFactory.INSTANCE)
                .build();
        try (ParquetFileReader reader = new ParquetFileReader(new RangeArtifactInputFile(source, len), readOptions)) {
            MessageType schemaType = reader.getFooter().getFileMetaData().getSchema();
            long totalRows = reader.getRecordCount();
            List<BlockMetaData> rowGroups = reader.getRowGroups();
            int rowGroupCount = rowGroups.size();
            String codec = resolveCodec(rowGroups);
            List<ParquetColumn> columns = extractColumns(schemaType);
            List<Map<String, Object>> rows = new ArrayList<>();
            if (totalRows > 0L && rowGroupCount > 0) {
                MessageColumnIO columnIO = new ColumnIOFactory().getColumnIO(schemaType);
                RowMaterializer materializer = new RowMaterializer(schemaType);
                PageReadStore pages;
                while (rows.size() < clampedLimit && (pages = reader.readNextRowGroup()) != null) {
                    long groupRows = pages.getRowCount();
                    if (groupRows <= 0L) {
                        continue;
                    }
                    RecordReader<Map<String, Object>> recordReader = columnIO.getRecordReader(pages, materializer);
                    for (long r = 0L; r < groupRows && rows.size() < clampedLimit; r++) {
                        Map<String, Object> row = recordReader.read();
                        if (row != null) {
                            rows.add(row);
                        }
                    }
                }
            }
            return new ParquetPreviewData(path, totalRows, rowGroupCount, codec, List.copyOf(columns), List.copyOf(rows));
        } catch (NoSuchElementException e) {
            throw e;
        } catch (EOFException | RuntimeException e) {
            throw new IllegalArgumentException("Corrupt or unreadable Parquet artifact '" + path + "': " + e.getMessage(), e);
        }
    }

    private static byte[] readExact(ByteRangeSource source, long start, int length) throws IOException {
        byte[] buf = new byte[length];
        try (InputStream in = source.openRange(start, start + length - 1L)) {
            int read = 0;
            while (read < length) {
                int n = in.read(buf, read, length - read);
                if (n < 0) break;
                read += n;
            }
            return read == length ? buf : Arrays.copyOf(buf, read);
        }
    }

    private static String resolveCodec(List<BlockMetaData> rowGroups) {
        if (rowGroups.isEmpty() || rowGroups.getFirst().getColumns().isEmpty()) {
            return "UNCOMPRESSED";
        }
        return rowGroups.getFirst().getColumns().getFirst().getCodec().name();
    }

    private static List<ParquetColumn> extractColumns(MessageType schema) {
        List<ParquetColumn> out = new ArrayList<>();
        for (Type field : schema.getFields()) {
            boolean nullable = field.isRepetition(Type.Repetition.OPTIONAL) || field.isRepetition(Type.Repetition.REPEATED);
            out.add(new ParquetColumn(field.getName(), describeType(field), nullable));
        }
        return out;
    }

    private static String describeType(Type field) {
        LogicalTypeAnnotation lta = field.getLogicalTypeAnnotation();
        if (lta != null) {
            return switch (lta) {
                case StringLogicalTypeAnnotation _ -> "STRING";
                case DecimalLogicalTypeAnnotation d -> "DECIMAL(" + d.getPrecision() + "," + d.getScale() + ")";
                case DateLogicalTypeAnnotation _ -> "DATE";
                case TimeLogicalTypeAnnotation t -> "TIME(" + t.getUnit() + ")";
                case TimestampLogicalTypeAnnotation ts -> "TIMESTAMP(" + ts.getUnit() + ")";
                case UUIDLogicalTypeAnnotation _ -> "UUID";
                case JsonLogicalTypeAnnotation _ -> "JSON";
                case BsonLogicalTypeAnnotation _ -> "BSON";
                case EnumLogicalTypeAnnotation _ -> "ENUM";
                case IntLogicalTypeAnnotation i -> (i.isSigned() ? "INT" : "UINT") + i.getBitWidth();
                case ListLogicalTypeAnnotation _ -> "LIST";
                case MapLogicalTypeAnnotation _ -> "MAP";
                default -> lta.toString();
            };
        }
        if (field.isPrimitive()) {
            return field.asPrimitiveType().getPrimitiveTypeName().name();
        }
        return "STRUCT";
    }

    private static final class RowMaterializer extends RecordMaterializer<Map<String, Object>> {
        private final StructConverter root;

        private RowMaterializer(MessageType schema) {
            this.root = new StructConverter(schema, _ -> {});
        }

        @Override
        public Map<String, Object> getCurrentRecord() {
            return root.current;
        }

        @Override
        public GroupConverter getRootConverter() {
            return root;
        }
    }

    private static Converter converterFor(Type field, Consumer<Object> sink) {
        LogicalTypeAnnotation lta = field.getLogicalTypeAnnotation();
        if (field.isPrimitive()) {
            return new TypedPrimitiveConverter(field.asPrimitiveType(), lta, sink);
        }
        GroupType group = field.asGroupType();
        if (lta instanceof ListLogicalTypeAnnotation) {
            return new ListConverter(group, sink);
        }
        if (lta instanceof MapLogicalTypeAnnotation) {
            return new MapConverter(group, sink);
        }
        return new StructConverter(group, sink);
    }

    private static final class StructConverter extends GroupConverter {
        private final GroupType groupType;
        private final Consumer<Object> parentSink;
        private final Converter[] fieldConverters;
        private Map<String, Object> current;

        private StructConverter(GroupType groupType, Consumer<Object> parentSink) {
            this.groupType = groupType;
            this.parentSink = parentSink;
            List<Type> fields = groupType.getFields();
            this.fieldConverters = new Converter[fields.size()];
            for (int i = 0; i < fields.size(); i++) {
                Type f = fields.get(i);
                String name = f.getName();
                boolean repeated = f.isRepetition(Type.Repetition.REPEATED);
                this.fieldConverters[i] = converterFor(f, val -> assignField(name, repeated, val));
            }
        }

        @SuppressWarnings("unchecked")
        private void assignField(String name, boolean repeated, Object val) {
            if (!repeated) {
                current.put(name, val);
                return;
            }
            Object existing = current.get(name);
            List<Object> list;
            if (existing instanceof List<?> prev) {
                list = (List<Object>) prev;
            } else {
                list = new ArrayList<>();
                current.put(name, list);
            }
            list.add(val);
        }

        @Override
        public Converter getConverter(int fieldIndex) {
            return fieldConverters[fieldIndex];
        }

        @Override
        public void start() {
            current = new LinkedHashMap<>();
            for (Type f : groupType.getFields()) {
                current.put(f.getName(), f.isRepetition(Type.Repetition.REPEATED) ? new ArrayList<>() : null);
            }
        }

        @Override
        public void end() {
            parentSink.accept(Collections.unmodifiableMap(current));
        }
    }

    private static final class ListConverter extends GroupConverter {
        private final Consumer<Object> parentSink;
        private final GroupConverter elementWrapper;
        private List<Object> items;

        private ListConverter(GroupType group, Consumer<Object> parentSink) {
            this.parentSink = parentSink;
            GroupType innerGroup = group.getType(0).asGroupType();
            Converter elemConverter = innerGroup.getFieldCount() == 1
                    ? converterFor(innerGroup.getType(0), v -> items.add(v))
                    : new StructConverter(innerGroup, v -> items.add(v));
            this.elementWrapper = new GroupConverter() {
                @Override public Converter getConverter(int idx) { return elemConverter; }
                @Override public void start() {}
                @Override public void end() {}
            };
        }

        @Override public Converter getConverter(int fieldIndex) { return elementWrapper; }
        @Override public void start() { items = new ArrayList<>(); }
        @Override public void end() { parentSink.accept(Collections.unmodifiableList(items)); }
    }

    private static final class MapConverter extends GroupConverter {
        private final Consumer<Object> parentSink;
        private final GroupConverter entryWrapper;
        private Map<String, Object> map;

        private MapConverter(GroupType group, Consumer<Object> parentSink) {
            this.parentSink = parentSink;
            GroupType entryType = group.getType(0).asGroupType();
            this.entryWrapper = new MapEntryConverter(entryType, (k, v) -> map.put(k, v));
        }

        @Override
        public Converter getConverter(int fieldIndex) { return entryWrapper; }
        @Override
        public void start() { map = new LinkedHashMap<>(); }
        @Override
        public void end() { parentSink.accept(Collections.unmodifiableMap(map)); }
    }

    private static final class MapEntryConverter extends GroupConverter {
        private final Converter keyConv;
        private final Converter valConv;
        private final java.util.function.BiConsumer<String, Object> entrySink;
        private Object key;
        private Object value;

        private MapEntryConverter(GroupType entryType, java.util.function.BiConsumer<String, Object> entrySink) {
            this.entrySink = entrySink;
            this.keyConv = converterFor(entryType.getType(0), k -> this.key = k);
            this.valConv = entryType.getFieldCount() > 1 ? converterFor(entryType.getType(1), v -> this.value = v) : null;
        }

        @Override
        public Converter getConverter(int fieldIndex) { return fieldIndex == 0 ? keyConv : valConv; }
        @Override
        public void start() { key = null; value = null; }
        @Override
        public void end() { entrySink.accept(String.valueOf(key), value); }
    }

    private static final class TypedPrimitiveConverter extends PrimitiveConverter {
        private final PrimitiveType.PrimitiveTypeName prim;
        private final LogicalTypeAnnotation lta;
        private final Consumer<Object> sink;

        private TypedPrimitiveConverter(PrimitiveType type, LogicalTypeAnnotation lta, Consumer<Object> sink) {
            this.prim = type.getPrimitiveTypeName();
            this.lta = lta;
            this.sink = sink;
        }

        @Override
        public void addBoolean(boolean value) { sink.accept(value); }

        @Override
        public void addFloat(float value) { sink.accept(Float.isFinite(value) ? value : String.valueOf(value)); }

        @Override
        public void addDouble(double value) { sink.accept(Double.isFinite(value) ? value : String.valueOf(value)); }

        @Override
        public void addInt(int value) {
            if (lta instanceof DateLogicalTypeAnnotation) {
                sink.accept(LocalDate.ofEpochDay(value).toString());
            } else if (lta instanceof TimeLogicalTypeAnnotation) {
                sink.accept(LocalTime.ofNanoOfDay(Integer.toUnsignedLong(value) * 1_000_000L).toString());
            } else if (lta instanceof DecimalLogicalTypeAnnotation dec) {
                sink.accept(formatDecimal(BigDecimal.valueOf(value, dec.getScale())));
            } else if (lta instanceof IntLogicalTypeAnnotation i && !i.isSigned()) {
                sink.accept(Integer.toUnsignedLong(value));
            } else {
                sink.accept(value);
            }
        }

        @Override
        public void addLong(long value) {
            if (lta instanceof TimeLogicalTypeAnnotation t) {
                long nanos = t.getUnit() == TimeUnit.NANOS ? value : Math.multiplyExact(value, 1_000L);
                sink.accept(LocalTime.ofNanoOfDay(nanos).toString());
            } else if (lta instanceof TimestampLogicalTypeAnnotation ts) {
                sink.accept(toInstant(value, ts.getUnit()).toString());
            } else if (lta instanceof DecimalLogicalTypeAnnotation dec) {
                sink.accept(formatDecimal(BigDecimal.valueOf(value, dec.getScale())));
            } else {
                sink.accept(value);
            }
        }

        @Override
        public void addBinary(Binary value) {
            if (lta instanceof DecimalLogicalTypeAnnotation dec) {
                BigInteger unscaled = new BigInteger(value.getBytes());
                sink.accept(formatDecimal(new BigDecimal(unscaled, dec.getScale())));
            } else if (lta instanceof UUIDLogicalTypeAnnotation) {
                ByteBuffer bb = ByteBuffer.wrap(value.getBytes());
                sink.accept(new UUID(bb.getLong(), bb.getLong()).toString());
            } else if (lta instanceof StringLogicalTypeAnnotation
                    || lta instanceof JsonLogicalTypeAnnotation
                    || lta instanceof EnumLogicalTypeAnnotation) {
                sink.accept(value.toStringUsingUTF8());
            } else {
                sink.accept(Base64.getEncoder().encodeToString(value.getBytes()));
            }
        }

        private static Object formatDecimal(BigDecimal bd) {
            return bd.precision() > 15 ? bd.toPlainString() : bd;
        }

        private static Instant toInstant(long v, TimeUnit unit) {
            return switch (unit) {
                case MILLIS -> Instant.ofEpochMilli(v);
                case MICROS -> Instant.ofEpochSecond(Math.floorDiv(v, 1_000_000L), Math.floorMod(v, 1_000_000L) * 1_000L);
                case NANOS -> Instant.ofEpochSecond(Math.floorDiv(v, 1_000_000_000L), Math.floorMod(v, 1_000_000_000L));
            };
        }
    }
}
