package dev.sdg.exporters.parquet;

import dev.sdg.core.config.TableMode;
import dev.sdg.core.generator.GeneratedRow;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.LogicalType;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.schema.TableId;
import org.apache.hadoop.conf.Configuration;
import org.apache.parquet.conf.ParquetConfiguration;
import org.apache.parquet.conf.PlainParquetConfiguration;
import org.apache.parquet.hadoop.ParquetWriter;
import org.apache.parquet.hadoop.api.WriteSupport;
import org.apache.parquet.hadoop.metadata.CompressionCodecName;
import org.apache.parquet.io.LocalOutputFile;
import org.apache.parquet.io.OutputFile;
import org.apache.parquet.io.api.Binary;
import org.apache.parquet.io.api.RecordConsumer;
import org.apache.parquet.schema.LogicalTypeAnnotation;
import org.apache.parquet.schema.MessageType;
import org.apache.parquet.schema.PrimitiveType.PrimitiveTypeName;
import org.apache.parquet.schema.Types;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ParquetPreviewReaderTest {

    @Test
    void readsParquetTypesMetadataLimitClampingAndNestedStructures(@TempDir Path tempDir) throws Exception {
        Path file = tempDir.resolve("nested_and_logical.parquet");
        MessageType schema = Types.buildMessage()
                .required(PrimitiveTypeName.INT32).named("id")
                .required(PrimitiveTypeName.INT32).as(LogicalTypeAnnotation.intType(32, false)).named("u32")
                .required(PrimitiveTypeName.INT64).named("big")
                .required(PrimitiveTypeName.BOOLEAN).named("flag")
                .required(PrimitiveTypeName.FLOAT).named("f32")
                .required(PrimitiveTypeName.DOUBLE).named("f64")
                .required(PrimitiveTypeName.BINARY).as(LogicalTypeAnnotation.stringType()).named("label")
                .required(PrimitiveTypeName.BINARY).named("raw_bin")
                .required(PrimitiveTypeName.BINARY).as(LogicalTypeAnnotation.jsonType()).named("json_col")
                .required(PrimitiveTypeName.BINARY).as(LogicalTypeAnnotation.bsonType()).named("bson_col")
                .required(PrimitiveTypeName.BINARY).as(LogicalTypeAnnotation.enumType()).named("enum_col")
                .required(PrimitiveTypeName.INT32).as(LogicalTypeAnnotation.decimalType(2, 6)).named("dec32")
                .required(PrimitiveTypeName.INT64).as(LogicalTypeAnnotation.decimalType(4, 18)).named("dec64")
                .required(PrimitiveTypeName.INT32).as(LogicalTypeAnnotation.timeType(true, LogicalTypeAnnotation.TimeUnit.MILLIS)).named("t_millis")
                .required(PrimitiveTypeName.INT64).as(LogicalTypeAnnotation.timeType(true, LogicalTypeAnnotation.TimeUnit.NANOS)).named("t_nanos")
                .required(PrimitiveTypeName.INT64).as(LogicalTypeAnnotation.timestampType(true, LogicalTypeAnnotation.TimeUnit.MILLIS)).named("ts_ms")
                .required(PrimitiveTypeName.INT64).as(LogicalTypeAnnotation.timestampType(true, LogicalTypeAnnotation.TimeUnit.MICROS)).named("ts_us")
                .required(PrimitiveTypeName.INT64).as(LogicalTypeAnnotation.timestampType(true, LogicalTypeAnnotation.TimeUnit.NANOS)).named("ts_ns")
                .required(PrimitiveTypeName.INT64).as(LogicalTypeAnnotation.timeType(true, LogicalTypeAnnotation.TimeUnit.MICROS)).named("t_us")
                .requiredList().requiredGroupElement().required(PrimitiveTypeName.BINARY).as(LogicalTypeAnnotation.stringType()).named("k").named("struct_list")
                .repeated(PrimitiveTypeName.INT32).named("rep_ints")
                .requiredList().requiredElement(PrimitiveTypeName.BINARY).as(LogicalTypeAnnotation.stringType()).named("tags")
                .requiredMap().key(PrimitiveTypeName.BINARY).as(LogicalTypeAnnotation.stringType())
                .requiredValue(PrimitiveTypeName.INT32).named("attrs")
                .requiredGroup().required(PrimitiveTypeName.BINARY).as(LogicalTypeAnnotation.stringType()).named("code").named("meta")
                .named("nested_rec");

        WriteSupport<Integer> support = new WriteSupport<>() {
            private RecordConsumer out;

            @Override
            public WriteContext init(Configuration c) { return new WriteContext(schema, Map.of()); }

            @Override
            public WriteContext init(ParquetConfiguration c) { return new WriteContext(schema, Map.of()); }

            @Override
            public void prepareForWrite(RecordConsumer rc) { this.out = rc; }

            @Override
            public void write(Integer i) {
                out.startMessage();
                field(0, "id", () -> out.addInteger(i));
                field(1, "u32", () -> out.addInteger(-1));
                field(2, "big", () -> out.addLong(10_000_000_000L + i));
                field(3, "flag", () -> out.addBoolean(i % 2 == 0));
                field(4, "f32", () -> out.addFloat(i == 1 ? Float.NaN : 1.5f + i));
                field(5, "f64", () -> out.addDouble(i == 1 ? Double.POSITIVE_INFINITY : 2.25d + i));
                field(6, "label", () -> out.addBinary(Binary.fromString("row-" + i)));
                field(7, "raw_bin", () -> out.addBinary(Binary.fromConstantByteArray(new byte[]{1, 2, (byte) (int) i})));
                field(8, "json_col", () -> out.addBinary(Binary.fromString("{\"x\":1}")));
                field(9, "bson_col", () -> out.addBinary(Binary.fromConstantByteArray(new byte[]{9, 8})));
                field(10, "enum_col", () -> out.addBinary(Binary.fromString("ACT")));
                field(11, "dec32", () -> out.addInteger(1234));
                field(12, "dec64", () -> out.addLong(1234567890123456L));
                field(13, "t_millis", () -> out.addInteger(34_215_000));
                field(14, "t_nanos", () -> out.addLong(1_000_000_000L));
                field(15, "ts_ms", () -> out.addLong(1_700_000_000_000L));
                field(16, "ts_us", () -> out.addLong(1_700_000_000_000_123L));
                field(17, "ts_ns", () -> out.addLong(1_700_000_000_000_000_123L));
                field(18, "t_us", () -> out.addLong(5_000_000L));
                field(19, "struct_list", () -> {
                    out.startGroup();
                    out.startField("list", 0);
                    out.startGroup();
                    out.startField("element", 0);
                    out.startGroup();
                    field(0, "k", () -> out.addBinary(Binary.fromString("v")));
                    out.endGroup();
                    out.endField("element", 0);
                    out.endGroup();
                    out.endField("list", 0);
                    out.endGroup();
                });
                field(20, "rep_ints", () -> { out.addInteger(1); out.addInteger(2); });
                field(21, "tags", () -> {
                    out.startGroup();
                    out.startField("list", 0);
                    for (String t : List.of("a", "b")) {
                        out.startGroup();
                        out.startField("element", 0);
                        out.addBinary(Binary.fromString(t));
                        out.endField("element", 0);
                        out.endGroup();
                    }
                    out.endField("list", 0);
                    out.endGroup();
                });
                field(22, "attrs", () -> {
                    out.startGroup();
                    out.startField("key_value", 0);
                    out.startGroup();
                    out.startField("key", 0);
                    out.addBinary(Binary.fromString("k1"));
                    out.endField("key", 0);
                    out.startField("value", 1);
                    out.addInteger(i + 10);
                    out.endField("value", 1);
                    out.endGroup();
                    out.endField("key_value", 0);
                    out.endGroup();
                });
                field(23, "meta", () -> {
                    out.startGroup();
                    field(0, "code", () -> out.addBinary(Binary.fromString("M_" + i)));
                    out.endGroup();
                });
                out.endMessage();
            }

            private void field(int idx, String name, Runnable body) {
                out.startField(name, idx);
                body.run();
                out.endField(name, idx);
            }
        };

        try (ParquetWriter<Integer> writer = new DirectTestWriterBuilder(new LocalOutputFile(file), support)
                .withConf(new PlainParquetConfiguration())
                .withCodecFactory(PureJavaCodecFactory.INSTANCE)
                .withCompressionCodec(CompressionCodecName.GZIP)
                .build()) {
            for (int i = 0; i < 6; i++) {
                writer.write(i);
            }
        }

        ByteRangeSource src = fileSource(file);
        ParquetPreviewReader.ParquetPreviewData preview = ParquetPreviewReader.readPreview(src, "nested.parquet", 3);

        assertThat(preview.path()).isEqualTo("nested.parquet");
        assertThat(preview.totalRows()).isEqualTo(6L);
        assertThat(preview.rowGroupCount()).isEqualTo(1);
        assertThat(preview.codec()).isEqualTo("GZIP");
        assertThat(preview.rows()).hasSize(3);
        assertThat(preview.schema()).extracting(ParquetPreviewReader.ParquetColumn::name)
                .contains("id", "tags", "attrs", "meta", "json_col", "enum_col");

        Map<String, Object> first = preview.rows().getFirst();
        assertThat(first.get("id")).isEqualTo(0);
        assertThat(first.get("u32")).isEqualTo(4_294_967_295L);
        assertThat(first.get("big")).isEqualTo(10_000_000_000L);
        assertThat(first.get("flag")).isEqualTo(true);
        assertThat(first.get("label")).isEqualTo("row-0");
        assertThat(first.get("raw_bin")).isEqualTo(Base64.getEncoder().encodeToString(new byte[]{1, 2, 0}));
        assertThat(first.get("tags")).isEqualTo(List.of("a", "b"));
        assertThat(first.get("attrs")).isEqualTo(Map.of("k1", 10));
        assertThat(first.get("meta")).isEqualTo(Map.of("code", "M_0"));

        assertThat(ParquetPreviewReader.readPreview(src, "nested.parquet", 0).rows()).hasSize(1);
    }

    @Test
    void readsSdgExporterLogicalTypesDecimalDateTimeTimestampUuidAndZeroRowFile(@TempDir Path tempDir) throws Exception {
        TableId tableId = TableId.of("public", "events");
        List<ColumnDef> cols = List.of(
                ColumnDef.builder("id", LogicalType.UUID).nullable(false).build(),
                ColumnDef.builder("amt", LogicalType.DECIMAL).precision(18).scale(4).nullable(true).build(),
                ColumnDef.builder("dt", LogicalType.DATE).nullable(true).build(),
                ColumnDef.builder("tm", LogicalType.TIME).nullable(true).build(),
                ColumnDef.builder("ts", LogicalType.TIMESTAMP).nullable(true).build()
        );
        TableDef table = new TableDef(tableId, cols, List.of("id"), List.of(), List.of(), List.of());

        try (ParquetExporter exporter = new ParquetExporter(
                tempDir, CompressionCodecName.SNAPPY, ParquetExporter.ParquetTypeMode.NATIVE_LOGICAL)) {
            UUID u = UUID.fromString("123e4567-e89b-12d3-a456-426614174000");
            exporter.onTableStart(table, TableMode.GENERATE);
            exporter.onRow(new GeneratedRow(tableId, 0, new LinkedHashMap<>(Map.of(
                    "id", u,
                    "amt", new BigDecimal("123456789012.3456"),
                    "dt", LocalDate.of(2026, 3, 15),
                    "tm", LocalTime.of(9, 30, 15),
                    "ts", LocalDateTime.of(2026, 3, 15, 9, 30, 15)
            )), null));
            exporter.onTableEnd(table, 1L);
        }

        Path emptyDir = tempDir.resolve("empty");
        Files.createDirectories(emptyDir);
        try (ParquetExporter emptyExporter = new ParquetExporter(emptyDir)) {
            emptyExporter.onTableStart(table, TableMode.GENERATE);
            emptyExporter.onTableEnd(table, 0L);
        }

        Path exported;
        try (var stream = Files.walk(tempDir)) {
            exported = stream.filter(p -> p.toString().endsWith(".parquet") && !p.startsWith(emptyDir))
                    .findFirst().orElseThrow();
        }

        ParquetPreviewReader.ParquetPreviewData preview = ParquetPreviewReader.readPreview(
                fileSource(exported), "events.parquet", 500);
        assertThat(preview.totalRows()).isEqualTo(1L);
        assertThat(preview.rows()).hasSize(1);
        Map<String, Object> r = preview.rows().getFirst();
        assertThat(r.get("id")).isEqualTo("123e4567-e89b-12d3-a456-426614174000");
        assertThat(r.get("dt")).isEqualTo("2026-03-15");
        assertThat(String.valueOf(r.get("amt"))).contains("123456789012.3456");

        Path emptyFile;
        try (var stream = Files.walk(emptyDir)) {
            emptyFile = stream.filter(p -> p.toString().endsWith(".parquet")).findFirst().orElseThrow();
        }
        ParquetPreviewReader.ParquetPreviewData emptyPreview = ParquetPreviewReader.readPreview(
                fileSource(emptyFile), "empty.parquet", 50);
        assertThat(emptyPreview.totalRows()).isZero();
        assertThat(emptyPreview.rows()).isEmpty();
        assertThat(emptyPreview.schema()).hasSize(5);
    }

    @Test
    void rejectsSmallOrNonParquetArtifactsAndLargeBufferedReads() throws Exception {
        ByteRangeSource tiny = bytesSource("PAR1".getBytes(StandardCharsets.US_ASCII));
        assertThatThrownBy(() -> ParquetPreviewReader.readPreview(tiny, "tiny.parquet", 10))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("too small");

        ByteRangeSource badMagic = bytesSource("NOT_PARQUET_BYTES_HERE".getBytes(StandardCharsets.US_ASCII));
        assertThatThrownBy(() -> ParquetPreviewReader.readPreview(badMagic, "bad.parquet", 10))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("PAR1");

        ByteRangeSource badFooter = bytesSource("PAR1_MIDDLE_JUNK".getBytes(StandardCharsets.US_ASCII));
        assertThatThrownBy(() -> ParquetPreviewReader.readPreview(badFooter, "bad_footer.parquet", 10))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("PAR1");

        ByteRangeSource corruptBody = bytesSource("PAR1_CORRUPT_PAR1".getBytes(StandardCharsets.US_ASCII));
        assertThatThrownBy(() -> ParquetPreviewReader.readPreview(corruptBody, "corrupt_body.parquet", 10))
                .isInstanceOf(IllegalArgumentException.class);

        byte[] large = new byte[RangeArtifactInputFile.BUFFER_SIZE + 512];
        Arrays.fill(large, (byte) 42);
        RangeArtifactInputFile inputFile = new RangeArtifactInputFile(bytesSource(large), large.length);
        try (var s = inputFile.newStream()) {
            assertThat(s.getPos()).isZero();
            assertThat(s.read()).isEqualTo(42);
            assertThat(s.read(new byte[4], 0, 0)).isZero();
            s.seek(RangeArtifactInputFile.BUFFER_SIZE - 10);
            byte[] slice = new byte[32];
            s.readFully(slice);
            assertThat(slice[0]).isEqualTo((byte) 42);
            assertThat(slice[31]).isEqualTo((byte) 42);
            s.seek(large.length);
            assertThat(s.read()).isEqualTo(-1);
            assertThat(s.read(slice, 0, 4)).isEqualTo(-1);
            assertThatThrownBy(() -> s.seek(-1)).isInstanceOf(IOException.class);
            assertThatThrownBy(() -> s.seek(large.length + 5)).isInstanceOf(IOException.class);
            assertThatThrownBy(() -> new RangeArtifactInputFile(bytesSource(large), -1)).isInstanceOf(IllegalArgumentException.class);
        }
        try (var emptyStream = new RangeArtifactInputFile(bytesSource(new byte[0]), 16).newStream()) {
            assertThat(emptyStream.read()).isEqualTo(-1);
            assertThat(emptyStream.read(new byte[4], 0, 4)).isEqualTo(-1);
        }
    }

    private static final class DirectTestWriterBuilder extends ParquetWriter.Builder<Integer, DirectTestWriterBuilder> {
        private final WriteSupport<Integer> support;

        private DirectTestWriterBuilder(OutputFile file, WriteSupport<Integer> support) {
            super(file);
            this.support = support;
        }

        @Override
        protected DirectTestWriterBuilder self() { return this; }

        @Override
        protected WriteSupport<Integer> getWriteSupport(Configuration conf) { return support; }

        @Override
        protected WriteSupport<Integer> getWriteSupport(ParquetConfiguration conf) { return support; }
    }

    private static ByteRangeSource fileSource(Path file) throws IOException {
        long len = Files.size(file);
        return new ByteRangeSource() {
            @Override public long length() { return len; }
            @Override
            public InputStream openRange(long startInclusive, long endInclusive) throws IOException {
                int size = (int) (endInclusive - startInclusive + 1L);
                byte[] buf = new byte[size];
                try (RandomAccessFile raf = new RandomAccessFile(file.toFile(), "r")) {
                    raf.seek(startInclusive);
                    raf.readFully(buf);
                }
                return new ByteArrayInputStream(buf);
            }
        };
    }

    private static ByteRangeSource bytesSource(byte[] bytes) {
        return new ByteRangeSource() {
            @Override public long length() { return bytes.length; }
            @Override
            public InputStream openRange(long startInclusive, long endInclusive) {
                int start = (int) startInclusive;
                int len = (int) Math.min(bytes.length - start, endInclusive - startInclusive + 1L);
                return new ByteArrayInputStream(bytes, start, Math.max(0, len));
            }
        };
    }
}
