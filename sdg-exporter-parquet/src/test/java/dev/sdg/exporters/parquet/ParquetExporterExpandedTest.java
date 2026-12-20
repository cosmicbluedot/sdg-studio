package dev.sdg.exporters.parquet;

import dev.sdg.core.config.TableMode;
import dev.sdg.core.generator.GeneratedRow;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.LogicalType;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.schema.TableId;
import org.apache.avro.generic.GenericData;
import org.apache.avro.generic.GenericRecord;
import org.apache.parquet.avro.AvroParquetReader;
import org.apache.parquet.conf.PlainParquetConfiguration;
import org.apache.parquet.hadoop.ParquetReader;
import org.apache.parquet.io.LocalInputFile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ParquetExporterExpandedTest {

    @Test
    void writesAllLogicalTypesTypedAndStringCoercedAndNulls(@TempDir Path tempDir) throws Exception {
        TableId tableId = TableId.of("analytics", "all_types");
        List<ColumnDef> cols = List.of(
                ColumnDef.builder("c_int", LogicalType.INTEGER).nullable(true).build(),
                ColumnDef.builder("c_bigint", LogicalType.BIGINT).nullable(true).build(),
                ColumnDef.builder("c_decimal", LogicalType.DECIMAL).precision(12).scale(2).nullable(true).build(),
                ColumnDef.builder("c_double", LogicalType.DOUBLE).nullable(true).build(),
                ColumnDef.builder("c_bool", LogicalType.BOOLEAN).nullable(true).build(),
                ColumnDef.builder("c_date", LogicalType.DATE).nullable(true).build(),
                ColumnDef.builder("c_time", LogicalType.TIME).nullable(true).build(),
                ColumnDef.builder("c_ts", LogicalType.TIMESTAMP).nullable(true).build(),
                ColumnDef.builder("c_uuid", LogicalType.UUID).nullable(true).build(),
                ColumnDef.builder("c_str", LogicalType.STRING).nullable(true).build(),
                ColumnDef.builder("c_char", LogicalType.CHAR).length(4).nullable(true).build(),
                ColumnDef.builder("c_bin", LogicalType.BINARY).nullable(true).build(),
                ColumnDef.builder("c_json", LogicalType.JSON).nullable(true).build(),
                ColumnDef.builder("c_xml", LogicalType.XML).nullable(true).build(),
                ColumnDef.builder("c_clob", LogicalType.CLOB).nullable(true).build()
        );
        TableDef table = new TableDef(tableId, cols, List.of("c_int"), List.of(), List.of(), List.of());

        UUID uuid = UUID.fromString("12345678-1234-5678-1234-567812345678");
        LocalDate date = LocalDate.of(2026, 3, 15);
        LocalTime time = LocalTime.of(14, 30, 45);
        LocalDateTime ts = LocalDateTime.of(2026, 3, 15, 14, 30, 45);
        byte[] rawBytes = "hello-parquet".getBytes(StandardCharsets.UTF_8);

        Map<String, Object> nativeRow = new LinkedHashMap<>();
        nativeRow.put("c_int", 42);
        nativeRow.put("c_bigint", 9_876_543_210L);
        nativeRow.put("c_decimal", new BigDecimal("1234.50"));
        nativeRow.put("c_double", 3.14159d);
        nativeRow.put("c_bool", Boolean.TRUE);
        nativeRow.put("c_date", date);
        nativeRow.put("c_time", time);
        nativeRow.put("c_ts", ts);
        nativeRow.put("c_uuid", uuid);
        nativeRow.put("c_str", "hello");
        nativeRow.put("c_char", "ABCD");
        nativeRow.put("c_bin", rawBytes);
        nativeRow.put("c_json", "{\"k\":\"v\"}");
        nativeRow.put("c_xml", "<tag>ok</tag>");
        nativeRow.put("c_clob", "long clob text");

        // Second row exercises string/fallback coercions in toAvroValue
        Map<String, Object> coercedRow = new LinkedHashMap<>();
        coercedRow.put("c_int", "77");
        coercedRow.put("c_bigint", "1234567890123");
        coercedRow.put("c_decimal", "99.95");
        coercedRow.put("c_double", "2.71828");
        coercedRow.put("c_bool", "true");
        coercedRow.put("c_date", "2026-04-01");
        coercedRow.put("c_time", "09:15:00");
        coercedRow.put("c_ts", "2026-04-01T09:15:00");
        coercedRow.put("c_uuid", uuid.toString());
        coercedRow.put("c_str", "world");
        coercedRow.put("c_char", "WXYZ");
        coercedRow.put("c_bin", "fallback-bytes");
        coercedRow.put("c_json", "[1,2,3]");
        coercedRow.put("c_xml", "<x/>");
        coercedRow.put("c_clob", "second clob");

        // Third row exercises null values for every logical type
        Map<String, Object> nullRow = new LinkedHashMap<>();
        for (ColumnDef col : cols) {
            nullRow.put(col.name(), null);
        }

        try (ParquetExporter exporter = new ParquetExporter(tempDir)) {
            exporter.onTableStart(table, TableMode.GENERATE);
            exporter.onRow(new GeneratedRow(tableId, 0, nativeRow, null));
            exporter.onRow(new GeneratedRow(tableId, 1, coercedRow, "coerced"));
            exporter.onRow(new GeneratedRow(tableId, 2, nullRow, "nulls"));
            exporter.onDeferredUpdate(tableId, Map.of("c_int", 42), Map.of("c_str", "deferred"));
            exporter.onTableEnd(table, 3);
        }

        Path outFile = tempDir.resolve("analytics.all_types.parquet");
        assertThat(outFile).exists();

        List<GenericRecord> records = readParquet(outFile);
        assertThat(records).hasSize(3);

        GenericRecord r0 = records.get(0);
        assertThat(r0.get("c_int")).isEqualTo(42);
        assertThat(r0.get("c_bigint")).isEqualTo(9_876_543_210L);
        assertThat(r0.get("c_decimal")).hasToString("1234.50");
        assertThat((Double) r0.get("c_double")).isCloseTo(3.14159d, org.assertj.core.data.Offset.offset(1e-9));
        assertThat(r0.get("c_bool")).isEqualTo(Boolean.TRUE);
        assertThat(r0.get("c_date")).hasToString(date.toString());
        assertThat(r0.get("c_time")).hasToString(time.toString());
        assertThat(r0.get("c_ts")).hasToString(ts.toString());
        assertThat(r0.get("c_uuid")).hasToString(uuid.toString());
        assertThat(r0.get("c_str")).hasToString("hello");
        assertThat(r0.get("c_char")).hasToString("ABCD");
        assertThat(extractBytes((ByteBuffer) r0.get("c_bin"))).isEqualTo(rawBytes);
        assertThat(r0.get("c_json")).hasToString("{\"k\":\"v\"}");
        assertThat(r0.get("c_xml")).hasToString("<tag>ok</tag>");
        assertThat(r0.get("c_clob")).hasToString("long clob text");

        GenericRecord r1 = records.get(1);
        assertThat(r1.get("c_int")).isEqualTo(77);
        assertThat(r1.get("c_bigint")).isEqualTo(1234567890123L);
        assertThat(r1.get("c_decimal")).hasToString("99.95");
        assertThat((Double) r1.get("c_double")).isCloseTo(2.71828d, org.assertj.core.data.Offset.offset(1e-9));
        assertThat(r1.get("c_bool")).isEqualTo(Boolean.TRUE);
        assertThat(extractBytes((ByteBuffer) r1.get("c_bin")))
                .isEqualTo("fallback-bytes".getBytes(StandardCharsets.UTF_8));

        GenericRecord r2 = records.get(2);
        for (ColumnDef col : cols) {
            assertThat(r2.get(col.name())).isNull();
        }
    }

    @Test
    void handlesDataSourceSubdirSanitizedNamesEmptyTableSkipModesAndClose(@TempDir Path tempDir) throws Exception {
        // Table with data source, schema, digit-prefixed table/column names, and empty column name
        TableId dsTableId = TableId.of("core/db:1", "sales", "2026_orders");
        TableDef dsTable = new TableDef(
                dsTableId,
                List.of(
                        ColumnDef.builder("1st_id", LogicalType.INTEGER).nullable(false).build(),
                        ColumnDef.builder("order-code", LogicalType.STRING).nullable(true).build(),
                        ColumnDef.builder("", LogicalType.STRING).nullable(true).build()
                ),
                List.of("1st_id"),
                List.of(),
                List.of(),
                List.of()
        );

        TableId emptyTableId = TableId.of("sales", "empty_table");
        TableDef emptyTable = new TableDef(
                emptyTableId,
                List.of(ColumnDef.builder("id", LogicalType.INTEGER).nullable(false).build()),
                List.of("id"),
                List.of(),
                List.of(),
                List.of()
        );

        TableId skipTableId = TableId.of("sales", "skipped_table");
        TableDef skipTable = new TableDef(
                skipTableId,
                List.of(ColumnDef.builder("id", LogicalType.INTEGER).nullable(false).build()),
                List.of("id"),
                List.of(),
                List.of(),
                List.of()
        );

        TableId existingTableId = TableId.of("sales", "existing_table");
        TableDef existingTable = new TableDef(
                existingTableId,
                List.of(ColumnDef.builder("id", LogicalType.INTEGER).nullable(false).build()),
                List.of("id"),
                List.of(),
                List.of(),
                List.of()
        );

        try (ParquetExporter exporter = new ParquetExporter(tempDir)) {
            // Calling onRow before onTableStart is safely ignored
            exporter.onRow(new GeneratedRow(dsTableId, 0, Map.of("1st_id", 1), null));

            // SKIP and EXISTING_DB modes do not create files and ignore subsequent rows
            exporter.onTableStart(skipTable, TableMode.SKIP);
            exporter.onRow(new GeneratedRow(skipTableId, 0, Map.of("id", 10), null));
            exporter.onTableEnd(skipTable, 0);

            exporter.onTableStart(existingTable, TableMode.EXISTING_DB);
            exporter.onRow(new GeneratedRow(existingTableId, 0, Map.of("id", 20), null));
            exporter.onTableEnd(existingTable, 0);

            // DataSource-qualified table with sanitized Avro names
            exporter.onTableStart(dsTable, TableMode.GENERATE);
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("1st_id", 101);
            row.put("order-code", "ORD-1");
            row.put("", "empty-col-val");
            exporter.onRow(new GeneratedRow(dsTableId, 0, row, null));

            // Starting another table without explicit onTableEnd closes the previous writer cleanly
            exporter.onTableStart(emptyTable, TableMode.GENERATE);
            // Leave emptyTable open so close() exercises closeActive() on an open writer
        }

        assertThat(tempDir.resolve("sales.skipped_table.parquet")).doesNotExist();
        assertThat(tempDir.resolve("sales.existing_table.parquet")).doesNotExist();

        Path dsOut = tempDir.resolve("core_db_1").resolve("sales.2026_orders.parquet");
        assertThat(dsOut).exists();
        List<GenericRecord> dsRecords = readParquet(dsOut);
        assertThat(dsRecords).hasSize(1);
        assertThat(dsRecords.getFirst().get("_1st_id")).isEqualTo(101);
        assertThat(dsRecords.getFirst().get("order_code")).hasToString("ORD-1");
        assertThat(dsRecords.getFirst().get("_")).hasToString("empty-col-val");

        Path emptyOut = tempDir.resolve("sales.empty_table.parquet");
        assertThat(emptyOut).exists();
        assertThat(readParquet(emptyOut)).isEmpty();
    }

    @Test
    void throwsUncheckedIoExceptionWhenDataSourceDirPathIsBlockedByFile(@TempDir Path tempDir) throws Exception {
        // Place a regular file where the data-source directory would be created
        Files.writeString(tempDir.resolve("blocked_ds"), "not-a-directory");
        TableDef table = new TableDef(
                TableId.of("blocked_ds", "app", "items"),
                List.of(ColumnDef.builder("id", LogicalType.INTEGER).nullable(false).build()),
                List.of("id"),
                List.of(),
                List.of(),
                List.of()
        );

        try (ParquetExporter exporter = new ParquetExporter(tempDir)) {
            assertThatThrownBy(() -> exporter.onTableStart(table, TableMode.GENERATE))
                    .isInstanceOf(UncheckedIOException.class);
        }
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

    private static byte[] extractBytes(ByteBuffer buf) {
        byte[] bytes = new byte[buf.remaining()];
        buf.get(bytes);
        return bytes;
    }
}
