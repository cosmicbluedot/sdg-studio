package dev.sdg.exporters.parquet;

import com.sun.net.httpserver.HttpServer;
import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.generator.SyntheticDataGenerator;
import dev.sdg.core.parser.DdlSchemaParser;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.security.AwsSigV4Signer;
import dev.sdg.core.security.s3.S3MultipartClient;
import org.apache.avro.generic.GenericData;
import org.apache.avro.generic.GenericRecord;
import org.apache.parquet.avro.AvroParquetReader;
import org.apache.parquet.conf.PlainParquetConfiguration;
import org.apache.parquet.hadoop.ParquetReader;
import org.apache.parquet.hadoop.metadata.CompressionCodecName;
import org.apache.parquet.io.LocalInputFile;
import org.apache.parquet.io.PositionOutputStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class S3MultipartOutputFileTest {

    @TempDir
    Path tempDir;

    private HttpServer mockS3;

    @AfterEach
    void tearDown() {
        if (mockS3 != null) mockS3.stop(0);
    }

    @Test
    void streamsParquetUnderFiveMibViaSinglePutZeroByteAndMultipartAboveThreshold() throws Exception {
        Map<String, byte[]> objects = new ConcurrentHashMap<>();
        Map<String, Map<Integer, byte[]>> uploads = new ConcurrentHashMap<>();
        List<String> multipartOps = Collections.synchronizedList(new ArrayList<>());
        List<String> abortedIds = Collections.synchronizedList(new ArrayList<>());
        AtomicInteger uploadSeq = new AtomicInteger();
        AtomicBoolean failUploadPart = new AtomicBoolean();
        AtomicBoolean failComplete = new AtomicBoolean();

        mockS3 = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        mockS3.createContext("/parquet-bucket", ex -> {
            String method = ex.getRequestMethod();
            String path = ex.getRequestURI().getRawPath();
            String query = ex.getRequestURI().getRawQuery();
            String key = path.length() > "/parquet-bucket/".length()
                    ? URLDecoder.decode(path.substring("/parquet-bucket/".length()), StandardCharsets.UTF_8) : "";

            if ("POST".equals(method) && "uploads".equals(query)) {
                String uploadId = "up-" + uploadSeq.incrementAndGet();
                uploads.put(uploadId, new TreeMap<>());
                multipartOps.add("CREATE:" + key);
                byte[] xml = ("<InitiateMultipartUploadResult><UploadId>" + uploadId + "</UploadId></InitiateMultipartUploadResult>")
                        .getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(200, xml.length);
                ex.getResponseBody().write(xml);
                ex.close();
                return;
            }
            if ("PUT".equals(method) && query != null && query.contains("uploadId=")) {
                if (failUploadPart.get()) {
                    ex.sendResponseHeaders(400, -1);
                    ex.close();
                    return;
                }
                Map<String, String> qp = parseQuery(query);
                int partNum = Integer.parseInt(qp.get("partNumber"));
                byte[] part = ex.getRequestBody().readAllBytes();
                uploads.get(qp.get("uploadId")).put(partNum, part);
                multipartOps.add("PART:" + partNum + ":" + part.length);
                ex.getResponseHeaders().set("ETag", "\"etag-" + partNum + "\"");
                ex.sendResponseHeaders(200, -1);
                ex.close();
                return;
            }
            if ("POST".equals(method) && query != null && query.startsWith("uploadId=")) {
                if (failComplete.get()) {
                    ex.sendResponseHeaders(400, -1);
                    ex.close();
                    return;
                }
                String uploadId = parseQuery(query).get("uploadId");
                ByteArrayOutputStream assembled = new ByteArrayOutputStream();
                for (byte[] p : uploads.remove(uploadId).values()) assembled.writeBytes(p);
                objects.put(key, assembled.toByteArray());
                multipartOps.add("COMPLETE:" + key);
                byte[] ok = "<CompleteMultipartUploadResult><ETag>\"done\"</ETag></CompleteMultipartUploadResult>"
                        .getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(200, ok.length);
                ex.getResponseBody().write(ok);
                ex.close();
                return;
            }
            if ("DELETE".equals(method) && query != null && query.startsWith("uploadId=")) {
                String uploadId = parseQuery(query).get("uploadId");
                uploads.remove(uploadId);
                abortedIds.add(uploadId);
                multipartOps.add("ABORT:" + key);
                ex.sendResponseHeaders(204, -1);
                ex.close();
                return;
            }
            if ("PUT".equals(method)) {
                objects.put(key, ex.getRequestBody().readAllBytes());
                multipartOps.add("PUT:" + key);
                ex.sendResponseHeaders(200, -1);
                ex.close();
                return;
            }
            ex.sendResponseHeaders(405, -1);
            ex.close();
        });
        mockS3.start();

        URI endpoint = URI.create("http://127.0.0.1:" + mockS3.getAddress().getPort());
        S3MultipartClient client = new S3MultipartClient(
                endpoint, "parquet-bucket", "us-east-1", true,
                new AwsSigV4Signer.Credentials("AKIA", "SECRET", null),
                true, HttpClient.newHttpClient(), 0, Duration.ofMillis(1));

        // 1. Small Parquet export (< 5 MiB) commits as single PutObject (zero createMultipartUpload)
        SchemaModel schema = new DdlSchemaParser().parse("""
                CREATE TABLE analytics.orders (
                    id INT PRIMARY KEY,
                    amount DECIMAL(10, 2) NOT NULL
                );
                """, DialectType.POSTGRESQL);
        ProjectConfig cfg = new ProjectConfig();
        cfg.setDefaultRows(40);

        try (ParquetExporter exporter = new ParquetExporter(client, "/exports/run-1/")) {
            ParquetExporter forked = (ParquetExporter) exporter.forkForComponent(0);
            new SyntheticDataGenerator().generate(schema, cfg, forked);
            forked.close();
        }
        assertThat(objects).containsKey("exports/run-1/analytics.orders.parquet");
        assertThat(multipartOps).containsExactly("PUT:exports/run-1/analytics.orders.parquet");

        // Verify uploaded Parquet bytes are readable by AvroParquetReader
        Path verifyPath = tempDir.resolve("downloaded.parquet");
        Files.write(verifyPath, objects.get("exports/run-1/analytics.orders.parquet"));
        List<GenericRecord> records = new ArrayList<>();
        try (ParquetReader<GenericRecord> reader = AvroParquetReader.<GenericRecord>builder(
                        new LocalInputFile(verifyPath), new PlainParquetConfiguration())
                .withDataModel(GenericData.get())
                .build()) {
            GenericRecord rec;
            while ((rec = reader.read()) != null) records.add(rec);
        }
        assertThat(records).hasSize(40);

        // 2. Zero-byte stream commits as 0-byte PutObject (no empty CompletedParts)
        multipartOps.clear();
        S3MultipartOutputFile zeroOut = new S3MultipartOutputFile(client, "empty/zero.parquet");
        assertThat(zeroOut.supportsBlockSize()).isFalse();
        assertThat(zeroOut.defaultBlockSize()).isEqualTo(S3MultipartClient.DEFAULT_PART_SIZE_BYTES);
        assertThat(zeroOut.getPath()).isEqualTo("s3://parquet-bucket/empty/zero.parquet");
        try (PositionOutputStream os = zeroOut.create(0)) {
            os.write(new byte[0], 0, 0);
            os.flush();
            assertThat(os.getPos()).isZero();
        }
        assertThat(objects.get("empty/zero.parquet")).isEmpty();
        assertThat(multipartOps).containsExactly("PUT:empty/zero.parquet");

        // 3. >= 5 MiB stream switches lazily to multipart upload (3 parts)
        multipartOps.clear();
        int partSize = S3MultipartClient.MIN_PART_SIZE_BYTES;
        S3MultipartOutputFile multiOut = new S3MultipartOutputFile(client, "big/multi.parquet", partSize, null);
        byte[] chunk = new byte[partSize + 100];
        Arrays.fill(chunk, (byte) 0x2A);
        try (PositionOutputStream os = multiOut.createOrOverwrite(partSize)) {
            os.write(new byte[partSize - 1], 0, partSize - 1);
            os.write('H'); // hits buffered == partSizeBytes inside write(int)
            os.write(chunk, 0, chunk.length);
            os.write(new byte[partSize]);
            assertThat(os.getPos()).isEqualTo((long) partSize + chunk.length + partSize);
            // Stream closes cleanly; idempotent second close does nothing
            os.close();
            os.close();
            assertThatThrownBy(() -> os.getPos()).isInstanceOf(IOException.class);
            assertThatThrownBy(() -> os.write('X')).isInstanceOf(IOException.class);
            assertThatThrownBy(() -> os.write(new byte[]{1}, 0, 1)).isInstanceOf(IOException.class);
            assertThatThrownBy(os::flush).isInstanceOf(IOException.class);
        }
        assertThat(objects.get("big/multi.parquet")).hasSize(partSize + chunk.length + partSize);
        assertThat(multipartOps).containsExactly(
                "CREATE:big/multi.parquet",
                "PART:1:" + partSize,
                "PART:2:" + partSize,
                "PART:3:" + partSize,
                "PART:4:100",
                "COMPLETE:big/multi.parquet"
        );

        // 4. Error during uploadPart aborts multipart upload on close without completing
        multipartOps.clear();
        abortedIds.clear();
        failUploadPart.set(true);
        S3MultipartOutputFile failPartOut = new S3MultipartOutputFile(client, "err/part.parquet", partSize);
        PositionOutputStream errStream = failPartOut.create(partSize);
        byte[] onePart = new byte[partSize];
        assertThatThrownBy(() -> errStream.write(onePart, 0, onePart.length))
                .isInstanceOf(IOException.class);
        errStream.close();
        assertThat(abortedIds).hasSize(1);
        assertThat(objects).doesNotContainKey("err/part.parquet");
        failUploadPart.set(false);

        // 5. Error during completeMultipartUpload aborts multipart upload and rethrows (including abort failure suppression)
        abortedIds.clear();
        failComplete.set(true);
        S3MultipartOutputFile failCompOut = new S3MultipartOutputFile(client, "err/complete.parquet", partSize);
        PositionOutputStream compStream = failCompOut.create(partSize);
        compStream.write(onePart, 0, onePart.length);
        compStream.write('Z');
        assertThatThrownBy(compStream::close).isInstanceOf(IOException.class);
        assertThat(abortedIds).hasSize(1);
        failComplete.set(false);

        // Exact multiple of partSizeBytes (buffered == 0 on close) + blank contentType fallback
        multipartOps.clear();
        S3MultipartOutputFile exactOut = new S3MultipartOutputFile(client, "exact/two-parts.parquet", partSize, "  ");
        try (PositionOutputStream exactStream = exactOut.create(partSize)) {
            exactStream.write(onePart, 0, onePart.length);
        }
        assertThat(multipartOps).containsExactly(
                "CREATE:exact/two-parts.parquet",
                "PART:1:" + partSize,
                "COMPLETE:exact/two-parts.parquet"
        );

        // Error during abortQuietly adds suppressed exception when close() fails
        HttpServer abortFailServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        abortFailServer.createContext("/b", ex -> {
            String m = ex.getRequestMethod();
            String q = ex.getRequestURI().getRawQuery();
            if ("POST".equals(m) && "uploads".equals(q)) {
                byte[] xml = "<InitiateMultipartUploadResult><UploadId>up-x</UploadId></InitiateMultipartUploadResult>"
                        .getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(200, xml.length);
                ex.getResponseBody().write(xml);
            } else if ("PUT".equals(m)) {
                ex.getRequestBody().readAllBytes();
                ex.getResponseHeaders().set("ETag", "\"e1\"");
                ex.sendResponseHeaders(200, -1);
            } else {
                ex.sendResponseHeaders(500, -1);
            }
            ex.close();
        });
        abortFailServer.start();
        try {
            S3MultipartClient abortFailClient = new S3MultipartClient(
                    URI.create("http://127.0.0.1:" + abortFailServer.getAddress().getPort()),
                    "b", "us-east-1", true, new AwsSigV4Signer.Credentials("A", "B", null),
                    true, HttpClient.newHttpClient(), 0, Duration.ofMillis(1));
            PositionOutputStream s = new S3MultipartOutputFile(abortFailClient, "k.parquet", partSize).create(partSize);
            s.write(onePart, 0, onePart.length);
            s.write('X');
            assertThatThrownBy(s::close)
                    .isInstanceOf(IOException.class)
                    .satisfies(err -> assertThat(err.getSuppressed()).hasSize(1));
        } finally {
            abortFailServer.stop(0);
        }

        // 6. Constructor validation, S3 URI parsing, 5-arg S3 ParquetExporter, and dataSource key resolution
        assertThatThrownBy(() -> new S3MultipartOutputFile(client, null, partSize))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new S3MultipartOutputFile(client, " ", partSize))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new S3MultipartOutputFile(client, "k", 1024))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ParquetExporter(client, "", 1024,
                CompressionCodecName.UNCOMPRESSED, ParquetExporter.ParquetTypeMode.STRING_COMPAT, null))
                .isInstanceOf(IllegalArgumentException.class);

        ParquetExporter.S3Target parsed = ParquetExporter.parseS3Uri("s3://data-lake/warehouse/run-9/");
        assertThat(parsed.bucket()).isEqualTo("data-lake");
        assertThat(parsed.keyPrefix()).isEqualTo("warehouse/run-9");
        assertThat(ParquetExporter.parseS3Uri("s3://only-bucket").keyPrefix()).isEmpty();
        assertThatThrownBy(() -> ParquetExporter.parseS3Uri(null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ParquetExporter.parseS3Uri("https://not-s3/bucket"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ParquetExporter.parseS3Uri("s3:///no-bucket"))
                .isInstanceOf(IllegalArgumentException.class);

        // 5-arg S3 ParquetExporter with empty prefix and dataSource-scoped TableId
        dev.sdg.core.schema.TableDef dsTable = new dev.sdg.core.schema.TableDef(
                new dev.sdg.core.schema.TableId("ds1", "public", "events"),
                List.of(new dev.sdg.core.schema.ColumnDef("id", "INT", dev.sdg.core.schema.LogicalType.INTEGER,
                        null, null, null, false, null, true, false, false)),
                List.of("id"), List.of(), List.of(), List.of());
        try (ParquetExporter dsExporter = new ParquetExporter(
                client, null, CompressionCodecName.SNAPPY, ParquetExporter.ParquetTypeMode.NATIVE_LOGICAL, null)) {
            assertThat(dsExporter.supportsParallelComponents()).isTrue();
            dsExporter.onTableStart(dsTable, dev.sdg.core.config.TableMode.GENERATE);
            dsExporter.onRow(new dev.sdg.core.generator.GeneratedRow(dsTable.id(), 0L, Map.of("id", 7), null));
            dsExporter.onTableEnd(dsTable, 1L);
        }
        assertThat(objects).containsKey("ds1/public.events.parquet");

        // Null codec/typeMode defaults and onTableEnd UncheckedIOException wrapping
        try (ParquetExporter nullDefaults = new ParquetExporter(client, "", partSize, null, null, null);
             ParquetExporter pathNullDefaults = new ParquetExporter(tempDir.resolve("p-null"), null, null, null)) {
            assertThat(nullDefaults.supportsParallelComponents()).isTrue();
            assertThat(pathNullDefaults.supportsParallelComponents()).isTrue();
        }

        // Error in abortMultipartUpload when createMultipartUpload fails (uploadId == null) & abort throws
        S3MultipartClient brokenClient = new S3MultipartClient(
                URI.create("http://127.0.0.1:1"), "b", "us-east-1", true,
                new AwsSigV4Signer.Credentials("A", "B", null), true, HttpClient.newHttpClient(), 0, Duration.ofMillis(1));
        ParquetExporter brokenExporter = new ParquetExporter(brokenClient, "fail");
        brokenExporter.onTableStart(dsTable, dev.sdg.core.config.TableMode.GENERATE);
        brokenExporter.onRow(new dev.sdg.core.generator.GeneratedRow(dsTable.id(), 0L, Map.of("id", 1), null));
        assertThatThrownBy(() -> brokenExporter.onTableEnd(dsTable, 1L))
                .isInstanceOf(java.io.UncheckedIOException.class);
        S3MultipartOutputFile brokenOut = new S3MultipartOutputFile(brokenClient, "k.parquet", partSize);
        PositionOutputStream brokenStream = brokenOut.create(partSize);
        assertThatThrownBy(() -> brokenStream.write(onePart, 0, onePart.length)).isInstanceOf(IOException.class);
        brokenStream.close();
        assertThatThrownBy(() -> {
            try (PositionOutputStream s = new S3MultipartOutputFile(brokenClient, "k2.parquet", partSize).create(partSize)) {
                s.write('a');
            }
        }).isInstanceOf(IOException.class);
    }

    private static Map<String, String> parseQuery(String q) {
        Map<String, String> map = new LinkedHashMap<>();
        if (q == null || q.isBlank()) return map;
        for (String p : q.split("&")) {
            int eq = p.indexOf('=');
            if (eq > 0) {
                map.put(URLDecoder.decode(p.substring(0, eq), StandardCharsets.UTF_8),
                        URLDecoder.decode(p.substring(eq + 1), StandardCharsets.UTF_8));
            }
        }
        return map;
    }
}
