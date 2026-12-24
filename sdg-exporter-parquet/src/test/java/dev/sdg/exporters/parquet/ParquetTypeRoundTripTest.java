package dev.sdg.exporters.parquet;

import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.TableMode;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.generator.GeneratedRow;
import dev.sdg.core.generator.RowSink;
import dev.sdg.core.generator.SyntheticDataGenerator;
import dev.sdg.core.parser.DdlSchemaParser;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.LogicalType;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.schema.TableId;
import org.apache.avro.Schema;
import org.apache.avro.generic.GenericData;
import org.apache.avro.generic.GenericRecord;
import org.apache.parquet.avro.AvroParquetReader;
import org.apache.parquet.conf.PlainParquetConfiguration;
import org.apache.parquet.hadoop.ParquetFileReader;
import org.apache.parquet.hadoop.ParquetReader;
import org.apache.parquet.hadoop.metadata.CompressionCodecName;
import org.apache.parquet.io.LocalInputFile;
import org.apache.parquet.schema.LogicalTypeAnnotation;
import org.apache.parquet.schema.MessageType;
import org.apache.parquet.schema.PrimitiveType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TimeZone;

import static org.assertj.core.api.Assertions.assertThat;

class ParquetTypeRoundTripTest {

    @Test
    void roundTripsAllCoreLogicalTypesUnicodeWhitespaceAndNullsWithExactAvroSchema(@TempDir Path tempDir)
            throws Exception {
        TableId tableId = TableId.of("analytics", "type_fidelity");
        List<ColumnDef> cols = List.of(
                ColumnDef.builder("c_int", LogicalType.INTEGER).nullable(true).build(),
                ColumnDef.builder("c_bigint", LogicalType.BIGINT).nullable(true).build(),
                ColumnDef.builder("c_decimal", LogicalType.DECIMAL).precision(12).scale(2).nullable(true).build(),
                ColumnDef.builder("c_double", LogicalType.DOUBLE).nullable(true).build(),
                ColumnDef.builder("c_bool", LogicalType.BOOLEAN).nullable(true).build(),
                ColumnDef.builder("c_date", LogicalType.DATE).nullable(true).build(),
                ColumnDef.builder("c_ts", LogicalType.TIMESTAMP).nullable(true).build(),
                ColumnDef.builder("c_str", LogicalType.STRING).nullable(true).build()
        );
        TableDef table = new TableDef(tableId, cols, List.of("c_int"), List.of(), List.of(), List.of());

        BigDecimal dec0 = new BigDecimal("1234567890.25");
        LocalDate date0 = LocalDate.of(2026, 6, 15);
        LocalDateTime ts0 = LocalDateTime.of(2026, 6, 15, 14, 30, 45);
        String unicodeText = "  leading 🚀 日本語 café\n\"quoted\"\\slash trailing  ";

        Map<String, Object> row0 = new LinkedHashMap<>();
        row0.put("c_int", 42);
        row0.put("c_bigint", 9_876_543_210L);
        row0.put("c_decimal", dec0);
        row0.put("c_double", 3.141592653589793d);
        row0.put("c_bool", Boolean.TRUE);
        row0.put("c_date", date0);
        row0.put("c_ts", ts0);
        row0.put("c_str", unicodeText);

        Map<String, Object> row1 = new LinkedHashMap<>();
        row1.put("c_int", -7);
        row1.put("c_bigint", -9_000_000_000_001L);
        row1.put("c_decimal", new BigDecimal("-0.05"));
        row1.put("c_double", -0.125d);
        row1.put("c_bool", Boolean.FALSE);
        row1.put("c_date", LocalDate.of(1999, 12, 31));
        row1.put("c_ts", LocalDateTime.of(2026, 1, 1, 0, 0, 0));
        row1.put("c_str", "   ");

        Map<String, Object> nullRow = new LinkedHashMap<>();
        for (ColumnDef col : cols) {
            nullRow.put(col.name(), null);
        }

        try (ParquetExporter exporter = new ParquetExporter(tempDir)) {
            exporter.onTableStart(table, TableMode.GENERATE);
            exporter.onRow(new GeneratedRow(tableId, 0, row0, null));
            exporter.onRow(new GeneratedRow(tableId, 1, row1, null));
            exporter.onRow(new GeneratedRow(tableId, 2, nullRow, null));
            exporter.onTableEnd(table, 3);
        }

        Path parquetFile = tempDir.resolve("analytics.type_fidelity.parquet");
        assertThat(parquetFile).exists();

        List<GenericRecord> records = readParquet(parquetFile);
        assertThat(records).hasSize(3);

        // Verify exact Avro schema field types persisted in Parquet metadata
        Schema schema = records.getFirst().getSchema();
        assertNullableAvroType(schema, "c_int", Schema.Type.INT);
        assertNullableAvroType(schema, "c_bigint", Schema.Type.LONG);
        assertNullableAvroType(schema, "c_decimal", Schema.Type.STRING);
        assertNullableAvroType(schema, "c_double", Schema.Type.DOUBLE);
        assertNullableAvroType(schema, "c_bool", Schema.Type.BOOLEAN);
        assertNullableAvroType(schema, "c_date", Schema.Type.STRING);
        assertNullableAvroType(schema, "c_ts", Schema.Type.STRING);
        assertNullableAvroType(schema, "c_str", Schema.Type.STRING);

        // Row 0: exact lossless values including Unicode/emoji/whitespace
        GenericRecord r0 = records.get(0);
        assertThat(r0.get("c_int")).isEqualTo(42);
        assertThat(r0.get("c_bigint")).isEqualTo(9_876_543_210L);
        assertThat(r0.get("c_decimal")).hasToString("1234567890.25");
        assertThat(new BigDecimal(r0.get("c_decimal").toString())).isEqualByComparingTo(dec0);
        assertThat(r0.get("c_double")).isEqualTo(3.141592653589793d);
        assertThat(r0.get("c_bool")).isEqualTo(Boolean.TRUE);
        assertThat(LocalDate.parse(r0.get("c_date").toString())).isEqualTo(date0);
        assertThat(LocalDateTime.parse(r0.get("c_ts").toString())).isEqualTo(ts0);
        assertThat(r0.get("c_str")).hasToString(unicodeText);

        // Row 1: negative values, false boolean, midnight timestamp, whitespace-only string
        GenericRecord r1 = records.get(1);
        assertThat(r1.get("c_int")).isEqualTo(-7);
        assertThat(r1.get("c_bigint")).isEqualTo(-9_000_000_000_001L);
        assertThat(r1.get("c_decimal")).hasToString("-0.05");
        assertThat(r1.get("c_double")).isEqualTo(-0.125d);
        assertThat(r1.get("c_bool")).isEqualTo(Boolean.FALSE);
        assertThat(LocalDate.parse(r1.get("c_date").toString())).isEqualTo(LocalDate.of(1999, 12, 31));
        assertThat(LocalDateTime.parse(r1.get("c_ts").toString())).isEqualTo(LocalDateTime.of(2026, 1, 1, 0, 0, 0));
        assertThat(r1.get("c_str")).hasToString("   ");

        // Row 2: all nulls preserved as null
        GenericRecord r2 = records.get(2);
        for (ColumnDef col : cols) {
            assertThat(r2.get(col.name())).as("Expected null for column %s", col.name()).isNull();
        }
    }

    @Test
    void generatedMultiTypeDatasetRoundTripsLosslesslyThroughParquet(@TempDir Path tempDir) throws Exception {
        SchemaModel schema = new DdlSchemaParser().parse("""
                CREATE TABLE warehouse.metrics (
                    id           INT PRIMARY KEY,
                    event_id     BIGINT NOT NULL,
                    amount       DECIMAL(12, 2) NOT NULL,
                    score        DOUBLE PRECISION NOT NULL,
                    active       BOOLEAN NOT NULL,
                    event_date   DATE NOT NULL,
                    created_at   TIMESTAMP NOT NULL,
                    label        VARCHAR(80)
                );
                """, DialectType.POSTGRESQL);

        ProjectConfig cfg = new ProjectConfig();
        cfg.setSeed(2026L);
        cfg.setReferenceDate("2026-06-15");
        cfg.setDefaultRows(25);

        List<GeneratedRow> captured = new ArrayList<>();
        try (ParquetExporter exporter = new ParquetExporter(tempDir)) {
            RowSink tee = new RowSink() {
                @Override
                public void onTableStart(TableDef table, TableMode mode) {
                    exporter.onTableStart(table, mode);
                }

                @Override
                public void onRow(GeneratedRow row) {
                    captured.add(row);
                    exporter.onRow(row);
                }

                @Override
                public void onTableEnd(TableDef table, long rowsEmitted) {
                    exporter.onTableEnd(table, rowsEmitted);
                }
            };
            new SyntheticDataGenerator().generate(schema, cfg, tee);
        }

        Path parquetFile = tempDir.resolve("warehouse.metrics.parquet");
        assertThat(parquetFile).exists();

        List<GenericRecord> records = readParquet(parquetFile);
        assertThat(records).hasSize(25).hasSize(captured.size());

        for (int i = 0; i < captured.size(); i++) {
            GeneratedRow src = captured.get(i);
            GenericRecord rec = records.get(i);
            assertThat(rec.get("id")).isEqualTo(src.get("id"));
            assertThat(rec.get("event_id")).isEqualTo(src.get("event_id"));
            assertThat(new BigDecimal(rec.get("amount").toString()))
                    .isEqualByComparingTo((BigDecimal) src.get("amount"));
            assertThat(rec.get("score")).isEqualTo(src.get("score"));
            assertThat(rec.get("active")).isEqualTo(src.get("active"));
            assertThat(LocalDate.parse(rec.get("event_date").toString())).isEqualTo(src.get("event_date"));
            assertThat(LocalDateTime.parse(rec.get("created_at").toString())).isEqualTo(src.get("created_at"));
            Object expectedLabel = src.get("label");
            if (expectedLabel == null) {
                assertThat(rec.get("label")).isNull();
            } else {
                assertThat(rec.get("label")).hasToString(expectedLabel.toString());
            }
        }
    }

    @Test
    void nativeLogicalModeEmitsStandardParquetDecimalDateTimeTimestampAndCompression(@TempDir Path tempDir)
            throws Exception {
        TimeZone prevTz = TimeZone.getDefault();
        TimeZone.setDefault(TimeZone.getTimeZone("America/New_York"));
        try {
            TableId tableId = TableId.of("lake", "native_logical");
            List<ColumnDef> cols = List.of(
                    ColumnDef.builder("dec_small", LogicalType.DECIMAL).precision(8).scale(2).nullable(true).build(),
                    ColumnDef.builder("dec_med", LogicalType.DECIMAL).precision(14).scale(2).nullable(true).build(),
                    ColumnDef.builder("dec_wide", LogicalType.DECIMAL).precision(28).scale(4).nullable(true).build(),
                    ColumnDef.builder("dec_unbounded", LogicalType.DECIMAL).nullable(true).build(),
                    ColumnDef.builder("d_date", LogicalType.DATE).nullable(true).build(),
                    ColumnDef.builder("t_time", LogicalType.TIME).nullable(true).build(),
                    ColumnDef.builder("ts_ts", LogicalType.TIMESTAMP).nullable(true).build(),
                    ColumnDef.builder("txt", LogicalType.STRING).nullable(true).build()
            );
            TableDef table = new TableDef(tableId, cols, List.of(), List.of(), List.of(), List.of());

            Map<String, Object> r0 = new LinkedHashMap<>();
            r0.put("dec_small", new BigDecimal("10")); // scale 0 -> must rescale to 10.00!
            r0.put("dec_med", new BigDecimal("-123456.78"));
            r0.put("dec_wide", new BigDecimal("-99999999999999999999.1234"));
            r0.put("dec_unbounded", new BigDecimal("42.5"));
            r0.put("d_date", LocalDate.of(1965, 3, 15)); // pre-1970 negative epoch days
            r0.put("t_time", LocalTime.of(14, 30, 45));
            r0.put("ts_ts", LocalDateTime.of(2026, 3, 8, 2, 30, 0)); // US DST gap hour -> UTC invariant!
            r0.put("txt", "gzip-native");

            Map<String, Object> r1 = new LinkedHashMap<>();
            r1.put("dec_small", "12.34");
            r1.put("dec_med", "56.78");
            r1.put("dec_wide", "12345678901234567890.5000");
            r1.put("dec_unbounded", "10.0");
            r1.put("d_date", "2026-06-15");
            r1.put("t_time", "09:15:00");
            r1.put("ts_ts", "2026-06-15T09:15:00");
            r1.put("txt", "parsed-strings");

            try (ParquetExporter exporter = new ParquetExporter(
                    tempDir, CompressionCodecName.SNAPPY, ParquetExporter.ParquetTypeMode.NATIVE_LOGICAL)) {
                exporter.onTableStart(table, TableMode.GENERATE);
                exporter.onRow(new GeneratedRow(tableId, 0, r0, null));
                exporter.onRow(new GeneratedRow(tableId, 1, r1, null));
                exporter.onTableEnd(table, 2);
            }

            Path parquetFile = tempDir.resolve("lake.native_logical.parquet");
            assertThat(parquetFile).exists();

            try (ParquetFileReader reader = ParquetFileReader.open(
                    new LocalInputFile(parquetFile),
                    org.apache.parquet.ParquetReadOptions.builder(new PlainParquetConfiguration())
                            .withCodecFactory(PureJavaCodecFactory.INSTANCE)
                            .build())) {
                MessageType schema = reader.getFooter().getFileMetaData().getSchema();
                assertThat(reader.getRecordCount()).isEqualTo(2L);
                assertThat(reader.getRowGroups().getFirst().getColumns().getFirst().getCodec())
                        .isEqualTo(CompressionCodecName.SNAPPY);

                PrimitiveType decSmall = schema.getType("dec_small").asPrimitiveType();
                assertThat(decSmall.getPrimitiveTypeName()).isEqualTo(PrimitiveType.PrimitiveTypeName.INT32);
                assertThat(decSmall.getLogicalTypeAnnotation()).isEqualTo(LogicalTypeAnnotation.decimalType(2, 8));

                PrimitiveType decMed = schema.getType("dec_med").asPrimitiveType();
                assertThat(decMed.getPrimitiveTypeName()).isEqualTo(PrimitiveType.PrimitiveTypeName.INT64);
                assertThat(decMed.getLogicalTypeAnnotation()).isEqualTo(LogicalTypeAnnotation.decimalType(2, 14));

                PrimitiveType decWide = schema.getType("dec_wide").asPrimitiveType();
                assertThat(decWide.getPrimitiveTypeName()).isEqualTo(PrimitiveType.PrimitiveTypeName.BINARY);
                assertThat(decWide.getLogicalTypeAnnotation()).isEqualTo(LogicalTypeAnnotation.decimalType(4, 28));

                PrimitiveType decUnbounded = schema.getType("dec_unbounded").asPrimitiveType();
                assertThat(decUnbounded.getLogicalTypeAnnotation()).isEqualTo(LogicalTypeAnnotation.stringType());

                assertThat(schema.getType("d_date").asPrimitiveType().getLogicalTypeAnnotation())
                        .isEqualTo(LogicalTypeAnnotation.dateType());
                assertThat(schema.getType("t_time").asPrimitiveType().getLogicalTypeAnnotation())
                        .isEqualTo(LogicalTypeAnnotation.timeType(false, LogicalTypeAnnotation.TimeUnit.MICROS));
                assertThat(schema.getType("ts_ts").asPrimitiveType().getLogicalTypeAnnotation())
                        .isEqualTo(LogicalTypeAnnotation.timestampType(false, LogicalTypeAnnotation.TimeUnit.MICROS));
            }

            // Also verify GZIP and ZSTD round-trip via PureJavaCodecFactory (compress + decompress + ByteBuffer paths)
            for (CompressionCodecName codec : List.of(
                    CompressionCodecName.UNCOMPRESSED,
                    CompressionCodecName.SNAPPY,
                    CompressionCodecName.GZIP,
                    CompressionCodecName.ZSTD)) {
                Path codecDir = tempDir.resolve("codec-" + codec.name().toLowerCase());
                try (ParquetExporter codecExp = new ParquetExporter(
                        codecDir, codec, ParquetExporter.ParquetTypeMode.STRING_COMPAT)) {
                    codecExp.onTableStart(table, TableMode.GENERATE);
                    codecExp.onRow(new GeneratedRow(tableId, 0, r0, null));
                    codecExp.onTableEnd(table, 1);
                }
                Path codecFile = codecDir.resolve("lake.native_logical.parquet");
                try (ParquetFileReader r = ParquetFileReader.open(
                        new LocalInputFile(codecFile),
                        org.apache.parquet.ParquetReadOptions.builder(new PlainParquetConfiguration())
                                .withCodecFactory(PureJavaCodecFactory.INSTANCE)
                                .build())) {
                    assertThat(r.getRowGroups().getFirst().getColumns().getFirst().getCodec()).isEqualTo(codec);
                    assertThat(r.readNextRowGroup()).isNotNull();
                }
                // Exercise both BytesInput and ByteBuffer decompressor overloads
                var comp = PureJavaCodecFactory.INSTANCE.getCompressor(codec);
                var decomp = PureJavaCodecFactory.INSTANCE.getDecompressor(codec);
                byte[] payload = "sdg-studio-parquet-codec-roundtrip-payload-1234567890".getBytes();
                var compressed = comp.compress(org.apache.parquet.bytes.BytesInput.from(payload));
                assertThat(decomp.decompress(compressed, payload.length).toByteArray()).isEqualTo(payload);
                byte[] compBytes = compressed.toByteArray();
                java.nio.ByteBuffer inBuf = java.nio.ByteBuffer.wrap(compBytes);
                java.nio.ByteBuffer outBuf = java.nio.ByteBuffer.allocate(payload.length);
                decomp.decompress(inBuf, compBytes.length, outBuf, payload.length);
                assertThat(outBuf.array()).isEqualTo(payload);
                assertThat(comp.getCodecName()).isEqualTo(codec);
                comp.release();
                decomp.release();
            }
            PureJavaCodecFactory.INSTANCE.release();
            org.assertj.core.api.Assertions.assertThatThrownBy(
                    () -> PureJavaCodecFactory.INSTANCE.getCompressor(CompressionCodecName.LZ4))
                    .isInstanceOf(IllegalArgumentException.class);
            org.assertj.core.api.Assertions.assertThatThrownBy(
                    () -> PureJavaCodecFactory.INSTANCE.getDecompressor(CompressionCodecName.LZ4))
                    .isInstanceOf(IllegalArgumentException.class);
        } finally {
            TimeZone.setDefault(prevTz);
        }
    }

    private static void assertNullableAvroType(Schema schema, String fieldName, Schema.Type expectedType) {
        Schema.Field field = schema.getField(fieldName);
        assertThat(field).as("Avro field %s", fieldName).isNotNull();
        Schema fieldSchema = field.schema();
        assertThat(fieldSchema.getType()).isEqualTo(Schema.Type.UNION);
        List<Schema.Type> unionTypes = fieldSchema.getTypes().stream().map(Schema::getType).toList();
        assertThat(unionTypes).containsExactlyInAnyOrder(Schema.Type.NULL, expectedType);
    }

    private static List<GenericRecord> readParquet(Path parquetFile) throws IOException {
        List<GenericRecord> records = new ArrayList<>();
        try (ParquetReader<GenericRecord> reader = AvroParquetReader.<GenericRecord>builder(
                        new LocalInputFile(parquetFile), new PlainParquetConfiguration())
                .withDataModel(GenericData.get())
                .build()) {
            GenericRecord rec;
            while ((rec = reader.read()) != null) {
                records.add(rec);
            }
        }
        return records;
    }
}
