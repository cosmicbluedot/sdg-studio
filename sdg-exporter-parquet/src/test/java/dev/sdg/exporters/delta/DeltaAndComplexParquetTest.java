package dev.sdg.exporters.delta;

import com.sun.net.httpserver.HttpServer;
import dev.sdg.core.config.TableMode;
import dev.sdg.core.generator.GeneratedRow;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.ColumnTypeSpec;
import dev.sdg.core.schema.LogicalType;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.schema.TableId;
import dev.sdg.core.security.AwsSigV4Signer;
import dev.sdg.core.security.s3.S3MultipartClient;
import dev.sdg.exporters.parquet.ByteRangeSource;
import dev.sdg.exporters.parquet.ParquetExporter;
import dev.sdg.exporters.parquet.ParquetPreviewReader;
import org.apache.parquet.ParquetReadOptions;
import org.apache.parquet.conf.PlainParquetConfiguration;
import org.apache.parquet.hadoop.ParquetFileReader;
import org.apache.parquet.hadoop.metadata.CompressionCodecName;
import org.apache.parquet.io.LocalInputFile;
import org.apache.parquet.schema.GroupType;
import org.apache.parquet.schema.LogicalTypeAnnotation;
import org.apache.parquet.schema.MessageType;
import org.apache.parquet.schema.PrimitiveType.PrimitiveTypeName;
import org.apache.parquet.schema.Type;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DeltaAndComplexParquetTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    @TempDir
    Path tempDir;

    private HttpServer mockS3;

    @AfterEach
    void tearDown() {
        if (mockS3 != null) mockS3.stop(0);
    }

    @Test
    void assignsMonotonicFieldIdsAndRoundTripsComplexArrayStructVectorJsonbInParquet() throws Exception {
        TableId tableId = TableId.of("lake", "complex_events");
        ColumnTypeSpec structSpec = ColumnTypeSpec.struct(List.of(
                new ColumnTypeSpec.StructField("code", ColumnTypeSpec.scalar(LogicalType.STRING), true),
                new ColumnTypeSpec.StructField("count", ColumnTypeSpec.scalar(LogicalType.INTEGER), false)
        ));
        List<ColumnDef> cols = List.of(
                ColumnDef.builder("id", LogicalType.INTEGER).nullable(false).build(),
                ColumnDef.builder("tags", LogicalType.ARRAY)
                        .typeSpec(ColumnTypeSpec.array(ColumnTypeSpec.scalar(LogicalType.STRING))).build(),
                ColumnDef.builder("meta", LogicalType.STRUCT).typeSpec(structSpec).build(),
                ColumnDef.builder("fallback_struct", LogicalType.STRUCT)
                        .typeSpec(ColumnTypeSpec.struct(List.of())).build(),
                ColumnDef.builder("embedding", LogicalType.VECTOR)
                        .typeSpec(ColumnTypeSpec.vector(3, "FLOAT")).build(),
                ColumnDef.builder("attrs_jsonb", LogicalType.JSON)
                        .rawSqlType("JSONB").typeSpec(ColumnTypeSpec.jsonb()).build(),
                ColumnDef.builder("raw_array", LogicalType.ARRAY)
                        .typeSpec(new ColumnTypeSpec(ColumnTypeSpec.Kind.ARRAY, LogicalType.ARRAY, null, List.of(), null, null))
                        .build()
        );
        TableDef table = new TableDef(tableId, cols, List.of("id"), List.of(), List.of(), List.of());

        Map<String, Object> r0 = new LinkedHashMap<>();
        r0.put("id", 1);
        r0.put("tags", new LinkedHashSet<>(List.of("alpha", "beta"))); // Collection branch
        r0.put("meta", Map.of("code", "OK", "count", 7));
        r0.put("fallback_struct", Map.of("id", 10L, "label", "lbl"));
        r0.put("embedding", new float[]{0.1f, 0.2f, 0.3f}); // float[] branch
        r0.put("attrs_jsonb", "{\"env\":\"prod\"}");
        r0.put("raw_array", new double[]{1.5, 2.5}); // double[] branch

        Map<String, Object> r1 = new LinkedHashMap<>();
        r1.put("id", 2);
        r1.put("tags", List.of()); // empty list branch
        r1.put("meta", Map.of("code", "ONLY_CODE")); // partial struct null field
        r1.put("fallback_struct", "not-a-map"); // non-Map struct fallback
        r1.put("embedding", Arrays.asList(0.4f, null, 0.6f)); // null element inside list
        r1.put("attrs_jsonb", "{\"env\":\"dev\"}");
        r1.put("raw_array", "single-item"); // scalar fallback toList

        Path nativeDir = tempDir.resolve("native");
        try (ParquetExporter exporter = new ParquetExporter(
                nativeDir, CompressionCodecName.UNCOMPRESSED, ParquetExporter.ParquetTypeMode.NATIVE_LOGICAL)) {
            exporter.onTableStart(table, TableMode.GENERATE);
            exporter.onRow(new GeneratedRow(tableId, 0L, r0, null));
            exporter.onRow(new GeneratedRow(tableId, 1L, r1, null));
            exporter.onTableEnd(table, 2L);
        }

        Path pqFile = nativeDir.resolve("lake.complex_events.parquet");
        try (ParquetFileReader reader = ParquetFileReader.open(
                new LocalInputFile(pqFile),
                ParquetReadOptions.builder(new PlainParquetConfiguration()).build())) {
            MessageType schema = reader.getFooter().getFileMetaData().getSchema();
            List<Integer> ids = collectFieldIds(schema);
            assertThat(ids).containsExactly(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14);

            // Verify 3-level LIST structure on tags and vector FLOAT on embedding
            GroupType tagsGroup = schema.getType("tags").asGroupType();
            assertThat(tagsGroup.getLogicalTypeAnnotation()).isInstanceOf(LogicalTypeAnnotation.ListLogicalTypeAnnotation.class);
            assertThat(tagsGroup.getType(0).getName()).isEqualTo("list");
            assertThat(tagsGroup.getType(0).isRepetition(Type.Repetition.REPEATED)).isTrue();
            assertThat(tagsGroup.getType(0).asGroupType().getType(0).getName()).isEqualTo("element");

            GroupType vecGroup = schema.getType("embedding").asGroupType();
            Type vecElem = vecGroup.getType(0).asGroupType().getType(0);
            assertThat(vecElem.asPrimitiveType().getPrimitiveTypeName()).isEqualTo(PrimitiveTypeName.FLOAT);

            assertThat(schema.getType("attrs_jsonb").getLogicalTypeAnnotation())
                    .isEqualTo(LogicalTypeAnnotation.jsonType());
        }

        ParquetPreviewReader.ParquetPreviewData preview = ParquetPreviewReader.readPreview(
                fileSource(pqFile), "complex.parquet", 10);
        assertThat(preview.totalRows()).isEqualTo(2L);
        Map<String, Object> first = preview.rows().getFirst();
        assertThat(first.get("tags")).isEqualTo(List.of("alpha", "beta"));
        assertThat(first.get("meta")).isEqualTo(Map.of("code", "OK", "count", 7));
        assertThat(first.get("attrs_jsonb")).isEqualTo("{\"env\":\"prod\"}");
        assertThat((List<?>) first.get("embedding")).hasSize(3);

        // STRING_COMPAT maps JSONB -> stringType()
        Path compatDir = tempDir.resolve("compat");
        try (ParquetExporter compatExp = new ParquetExporter(
                compatDir, CompressionCodecName.UNCOMPRESSED, ParquetExporter.ParquetTypeMode.STRING_COMPAT)) {
            compatExp.onTableStart(table, TableMode.GENERATE);
            compatExp.onRow(new GeneratedRow(tableId, 0L, r0, null));
            compatExp.onTableEnd(table, 1L);
        }
        try (ParquetFileReader reader = ParquetFileReader.open(
                new LocalInputFile(compatDir.resolve("lake.complex_events.parquet")),
                ParquetReadOptions.builder(new PlainParquetConfiguration()).build())) {
            MessageType schema = reader.getFooter().getFileMetaData().getSchema();
            assertThat(schema.getType("attrs_jsonb").getLogicalTypeAnnotation())
                    .isEqualTo(LogicalTypeAnnotation.stringType());
        }
    }

    @Test
    void writesLocalDeltaTableWithPureJackson3DeltaLogAndFieldIds() throws Exception {
        TableId tableId = TableId.of("sales", "orders");
        List<ColumnDef> cols = List.of(
                ColumnDef.builder("id", LogicalType.INTEGER).nullable(false).build(),
                ColumnDef.builder("total", LogicalType.DECIMAL).precision(10).scale(2).nullable(false).build(),
                ColumnDef.builder("order_date", LogicalType.DATE).nullable(true).build(),
                ColumnDef.builder("created_at", LogicalType.TIMESTAMP).nullable(true).build(),
                ColumnDef.builder("active", LogicalType.BOOLEAN).nullable(true).build(),
                ColumnDef.builder("payload", LogicalType.BINARY).nullable(true).build(),
                ColumnDef.builder("1note", LogicalType.STRING).nullable(true).build(),
                ColumnDef.builder("tags", LogicalType.ARRAY)
                        .typeSpec(ColumnTypeSpec.array(ColumnTypeSpec.scalar(LogicalType.STRING))).build(),
                ColumnDef.builder("vec", LogicalType.VECTOR)
                        .typeSpec(ColumnTypeSpec.vector(2, "FLOAT")).build(),
                ColumnDef.builder("meta", LogicalType.STRUCT)
                        .typeSpec(ColumnTypeSpec.struct(List.of())).build(),
                ColumnDef.builder("doc", LogicalType.JSON)
                        .rawSqlType("JSONB").typeSpec(ColumnTypeSpec.jsonb()).build()
        );
        TableDef table = new TableDef(tableId, cols, List.of("id"), List.of(), List.of(), List.of());

        Path deltaOut = tempDir.resolve("delta-local");
        try (DeltaLakeExporter exporter = new DeltaLakeExporter(deltaOut)) {
            assertThat(exporter.supportsParallelComponents()).isTrue();
            DeltaLakeExporter forked = (DeltaLakeExporter) exporter.forkForComponent(0);
            forked.onTableStart(table, TableMode.SKIP); // no-op
            forked.onTableStart(table, TableMode.EXISTING_DB); // no-op
            forked.onRow(new GeneratedRow(tableId, 0L, Map.of(), null)); // no-op when no active writer
            forked.onTableEnd(table, 0L);

            forked.onTableStart(table, TableMode.GENERATE);
            Map<String, Object> row0 = new LinkedHashMap<>();
            row0.put("id", 10);
            row0.put("total", new BigDecimal("42.50"));
            row0.put("order_date", LocalDate.of(2026, 5, 1));
            row0.put("created_at", LocalDateTime.of(2026, 5, 1, 12, 0));
            row0.put("active", true);
            row0.put("payload", new byte[]{1, 2});
            row0.put("1note", "a-very-long-note-exceeding-thirty-two-characters-for-stats");
            row0.put("tags", List.of("x", "y"));
            row0.put("vec", List.of(0.5f, 0.25f));
            row0.put("meta", Map.of("id", 1L, "label", "m"));
            row0.put("doc", "{\"a\":1}");
            forked.onRow(new GeneratedRow(tableId, 0L, row0, null));

            Map<String, Object> row1 = new LinkedHashMap<>();
            row1.put("id", 20);
            row1.put("total", new BigDecimal("99.95"));
            row1.put("1note", "short");
            forked.onRow(new GeneratedRow(tableId, 1L, row1, null));
            forked.onTableEnd(table, 2L);
            forked.close();
        }

        Path tableDir = deltaOut.resolve("sales.orders");
        Path commitFile = tableDir.resolve("_delta_log/00000000000000000000.json");
        assertThat(commitFile).exists();

        List<String> lines = Files.readAllLines(commitFile, StandardCharsets.UTF_8);
        assertThat(lines).hasSize(4);

        JsonNode commitInfo = JSON.readTree(lines.get(0)).get("commitInfo");
        assertThat(commitInfo.get("operation").asString()).isEqualTo("WRITE");
        assertThat(commitInfo.get("isBlindAppend").asBoolean()).isTrue();

        JsonNode protocol = JSON.readTree(lines.get(1)).get("protocol");
        assertThat(protocol.get("minReaderVersion").asInt()).isEqualTo(1);
        assertThat(protocol.get("minWriterVersion").asInt()).isEqualTo(2);

        JsonNode metaData = JSON.readTree(lines.get(2)).get("metaData");
        JsonNode schemaNode = JSON.readTree(metaData.get("schemaString").asString());
        assertThat(schemaNode.get("type").asString()).isEqualTo("struct");
        JsonNode fields = schemaNode.get("fields");
        assertThat(fields.get(0).get("metadata").get("parquet.field.id").asInt()).isEqualTo(1);
        assertThat(fields.get(1).get("type").asString()).isEqualTo("decimal(10,2)");
        assertThat(fields.get(6).get("name").asString()).isEqualTo("_1note");

        JsonNode add = JSON.readTree(lines.get(3)).get("add");
        String relPath = add.get("path").asString();
        assertThat(relPath).startsWith("part-00000-").endsWith(".parquet").doesNotContain("/");
        assertThat(add.get("dataChange").asBoolean()).isTrue();
        Path partFile = tableDir.resolve(relPath);
        assertThat(partFile).exists();
        assertThat(add.get("size").asLong()).isEqualTo(Files.size(partFile));

        JsonNode stats = JSON.readTree(add.get("stats").asString());
        assertThat(stats.get("numRecords").asLong()).isEqualTo(2L);
        assertThat(stats.get("minValues").get("id").asInt()).isEqualTo(10);
        assertThat(stats.get("maxValues").get("id").asInt()).isEqualTo(20);
        assertThat(stats.get("maxValues").get("_1note").asString()).isEqualTo("short");
        assertThat(stats.get("nullCount").get("order_date").asLong()).isEqualTo(1L);

        // Verify Parquet part file preview readback
        ParquetPreviewReader.ParquetPreviewData preview = ParquetPreviewReader.readPreview(
                fileSource(partFile), relPath, 10);
        assertThat(preview.totalRows()).isEqualTo(2L);

        // STRING_COMPAT Delta schema mapping + null stats AddEntry coverage + edge-case Decimal/Array/Struct
        TableDef edgeTable = new TableDef(
                new TableId("ds_local", "public", "edge_tbl"),
                List.of(
                        ColumnDef.builder("d_no_prec", LogicalType.DECIMAL).nullable(true).build(),
                        ColumnDef.builder("d_neg_scale", LogicalType.DECIMAL).precision(8).scale(-1).nullable(true).build(),
                        ColumnDef.builder("d_zero_prec", LogicalType.DECIMAL).precision(0).scale(0).nullable(true).build(),
                        ColumnDef.builder("dbl", LogicalType.DOUBLE).nullable(true).build(),
                        ColumnDef.builder("arr_null_elem", LogicalType.ARRAY)
                                .typeSpec(new ColumnTypeSpec(ColumnTypeSpec.Kind.ARRAY, LogicalType.ARRAY, null, List.of(), null, null))
                                .build(),
                        ColumnDef.builder("st_explicit", LogicalType.STRUCT)
                                .typeSpec(ColumnTypeSpec.struct(List.of(
                                        new ColumnTypeSpec.StructField("k", ColumnTypeSpec.scalar(LogicalType.STRING), true))))
                                .build()
                ), List.of(), List.of(), List.of(), List.of());

        String compatNdjson = DeltaLogWriter.buildCommitNdjson(
                edgeTable, ParquetExporter.ParquetTypeMode.STRING_COMPAT,
                List.of(new DeltaLogWriter.AddEntry("part-00000-null.parquet", 128L, 1L, null)),
                1L);
        assertThat(compatNdjson).contains("\\\"parquet.field.id\\\":1").doesNotContain("\"stats\":");
        assertThat(DeltaSchemaMapper.toSchemaString(edgeTable, null)).contains("\"parquet.field.id\":1");
        assertThat(DeltaSchemaMapper.toSchemaString(edgeTable, ParquetExporter.ParquetTypeMode.NATIVE_LOGICAL))
                .contains("decimal(8,0)");

        // Local 3-arg & null defaults + dataSource directory + Double/mixed-type stats + back-to-back onTableStart
        Path localDsDir = tempDir.resolve("delta-ds");
        try (DeltaLakeExporter dsExp = new DeltaLakeExporter(localDsDir, null, null)) {
            dsExp.onTableStart(edgeTable, TableMode.GENERATE);
            dsExp.onRow(new GeneratedRow(edgeTable.id(), 0L, Map.of("dbl", 1.5, "d_no_prec", new BigDecimal("2.5")), null));
            dsExp.onRow(new GeneratedRow(edgeTable.id(), 1L, Map.of("dbl", 0.5, "d_no_prec", new BigDecimal("3.5")), null));
            dsExp.onRow(new GeneratedRow(edgeTable.id(), 2L, Map.of("dbl", 2.5, "d_no_prec", new BigDecimal("1.5")), null));
            // Back-to-back onTableStart closes previous table cleanly before starting next
            dsExp.onTableStart(table, TableMode.GENERATE);
            dsExp.onTableEnd(table, 0L);
        }
        assertThat(localDsDir.resolve("ds_local/public.edge_tbl/_delta_log/00000000000000000000.json")).exists();
        assertThat(localDsDir.resolve("sales.orders/_delta_log/00000000000000000000.json")).exists();
    }

    @Test
    void writesDeltaTableToMockS3AndValidatesErrors() throws Exception {
        Map<String, byte[]> objects = new ConcurrentHashMap<>();
        mockS3 = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        mockS3.createContext("/delta-bucket", ex -> {
            String method = ex.getRequestMethod();
            String path = ex.getRequestURI().getRawPath();
            String key = path.length() > "/delta-bucket/".length()
                    ? URLDecoder.decode(path.substring("/delta-bucket/".length()), StandardCharsets.UTF_8) : "";
            if ("PUT".equals(method)) {
                objects.put(key, ex.getRequestBody().readAllBytes());
                ex.sendResponseHeaders(200, -1);
            } else {
                ex.sendResponseHeaders(405, -1);
            }
            ex.close();
        });
        mockS3.start();

        URI endpoint = URI.create("http://127.0.0.1:" + mockS3.getAddress().getPort());
        S3MultipartClient client = new S3MultipartClient(
                endpoint, "delta-bucket", "us-east-1", true,
                new AwsSigV4Signer.Credentials("AKIA", "SECRET", null),
                true, HttpClient.newHttpClient(), 0, Duration.ofMillis(1));

        TableId dsTableId = new TableId("ds1", "public", "events");
        TableDef dsTable = new TableDef(
                dsTableId,
                List.of(ColumnDef.builder("id", LogicalType.BIGINT).nullable(false).build()),
                List.of("id"), List.of(), List.of(), List.of());

        try (DeltaLakeExporter s3Exp = new DeltaLakeExporter(client, "/lake/run-1/")) {
            DeltaLakeExporter forked = (DeltaLakeExporter) s3Exp.forkForComponent(0);
            forked.onTableStart(dsTable, TableMode.GENERATE);
            forked.onRow(new GeneratedRow(dsTableId, 0L, Map.of("id", 99L), null));
            forked.onTableEnd(dsTable, 1L);
            forked.close();
        }

        assertThat(objects.keySet())
                .anyMatch(k -> k.startsWith("lake/run-1/ds1/public.events/part-00000-") && k.endsWith(".parquet"));
        assertThat(objects).containsKey("lake/run-1/ds1/public.events/_delta_log/00000000000000000000.json");

        String logText = new String(
                objects.get("lake/run-1/ds1/public.events/_delta_log/00000000000000000000.json"),
                StandardCharsets.UTF_8);
        assertThat(logText).contains("\"protocol\":{\"minReaderVersion\":1,\"minWriterVersion\":2}");

        // Empty S3 prefix in DeltaLakeExporter and DeltaLogWriter
        try (DeltaLakeExporter rootS3 = new DeltaLakeExporter(client, null, CompressionCodecName.UNCOMPRESSED, null, null)) {
            rootS3.onTableStart(dsTable, TableMode.GENERATE);
            rootS3.onRow(new GeneratedRow(dsTableId, 0L, Map.of("id", 5L), null));
            rootS3.onTableEnd(dsTable, 1L);
        }
        assertThat(objects).containsKey("ds1/public.events/_delta_log/00000000000000000000.json");
        String emptyPrefixLog = DeltaLogWriter.writeInitialCommit(
                client, "", dsTable, ParquetExporter.ParquetTypeMode.STRING_COMPAT, List.of(), 10L);
        assertThat(emptyPrefixLog).isEqualTo("_delta_log/00000000000000000000.json");

        assertThatThrownBy(() -> new DeltaLakeExporter(client, "", 1024, null, null, null))
                .isInstanceOf(IllegalArgumentException.class);

        S3MultipartClient brokenClient = new S3MultipartClient(
                URI.create("http://127.0.0.1:1"), "b", "us-east-1", true,
                new AwsSigV4Signer.Credentials("A", "B", null),
                true, HttpClient.newHttpClient(), 0, Duration.ofMillis(1));
        DeltaLakeExporter broken = new DeltaLakeExporter(brokenClient, null, CompressionCodecName.UNCOMPRESSED, null, null);
        broken.onTableStart(dsTable, TableMode.GENERATE);
        broken.onRow(new GeneratedRow(dsTableId, 0L, Map.of("id", 1L), null));
        assertThatThrownBy(() -> broken.onTableEnd(dsTable, 1L)).isInstanceOf(UncheckedIOException.class);
    }

    private static List<Integer> collectFieldIds(GroupType group) {
        List<Integer> ids = new ArrayList<>();
        for (Type field : group.getFields()) {
            if (field.getId() != null) {
                ids.add(field.getId().intValue());
            }
            if (!field.isPrimitive()) {
                ids.addAll(collectFieldIds(field.asGroupType()));
            }
        }
        return ids;
    }

    private static ByteRangeSource fileSource(Path file) throws IOException {
        long len = Files.size(file);
        return new ByteRangeSource() {
            @Override
            public long length() {
                return len;
            }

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
}
