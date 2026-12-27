package dev.sdg.server.storage;

import com.sun.net.httpserver.HttpServer;
import dev.sdg.server.ApiDtos;
import dev.sdg.server.SdgProperties;
import dev.sdg.server.security.ServerSecretService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class S3ArtifactStoreTest {

    @TempDir
    Path tempDir;

    private HttpServer mockS3;
    private Map<String, byte[]> objects;
    private Map<String, Map<Integer, byte[]>> multipartUploads;
    private List<String> multipartCalls;
    private List<String> authHeadersSeen;
    private List<String> rangeHeadersSeen;
    private volatile boolean ignoreRangeHeader;
    private S3ArtifactStore store;

    @BeforeEach
    void setUp() throws IOException {
        objects = new ConcurrentHashMap<>();
        multipartUploads = new ConcurrentHashMap<>();
        multipartCalls = Collections.synchronizedList(new ArrayList<>());
        authHeadersSeen = Collections.synchronizedList(new ArrayList<>());
        rangeHeadersSeen = Collections.synchronizedList(new ArrayList<>());
        ignoreRangeHeader = false;

        mockS3 = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        mockS3.createContext("/sdg-test-bucket", exchange -> {
            String auth = exchange.getRequestHeaders().getFirst("Authorization");
            if (auth != null) authHeadersSeen.add(auth);
            String rangeHdr = exchange.getRequestHeaders().getFirst("Range");
            if (rangeHdr != null) rangeHeadersSeen.add(rangeHdr);

            String method = exchange.getRequestMethod();
            String rawPath = exchange.getRequestURI().getRawPath();
            String rawQuery = exchange.getRequestURI().getRawQuery();
            String key = rawPath.length() > "/sdg-test-bucket/".length()
                    ? URLDecoder.decode(rawPath.substring("/sdg-test-bucket/".length()), StandardCharsets.UTF_8)
                    : "";

            if ("POST".equals(method) && "uploads".equals(rawQuery)) {
                String uploadId = "mp-" + multipartUploads.size() + "-" + System.nanoTime();
                multipartUploads.put(uploadId, new TreeMap<>());
                multipartCalls.add("INIT:" + key);
                byte[] out = ("<InitiateMultipartUploadResult><UploadId>" + uploadId + "</UploadId></InitiateMultipartUploadResult>")
                        .getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, out.length);
                exchange.getResponseBody().write(out);
                exchange.close();
                return;
            }
            if ("POST".equals(method) && rawQuery != null && rawQuery.startsWith("uploadId=")) {
                String uploadId = URLDecoder.decode(rawQuery.substring("uploadId=".length()), StandardCharsets.UTF_8);
                exchange.getRequestBody().readAllBytes();
                ByteArrayOutputStream assembled = new ByteArrayOutputStream();
                for (byte[] p : multipartUploads.remove(uploadId).values()) assembled.writeBytes(p);
                objects.put(key, assembled.toByteArray());
                multipartCalls.add("COMPLETE:" + key);
                byte[] out = "<CompleteMultipartUploadResult><ETag>\"done\"</ETag></CompleteMultipartUploadResult>"
                        .getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, out.length);
                exchange.getResponseBody().write(out);
                exchange.close();
                return;
            }
            if ("POST".equals(method) && "delete".equals(rawQuery)) {
                String bodyXml = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                int idx = 0;
                while ((idx = bodyXml.indexOf("<Key>", idx)) >= 0) {
                    int end = bodyXml.indexOf("</Key>", idx + 5);
                    if (end < 0) break;
                    objects.remove(bodyXml.substring(idx + 5, end));
                    idx = end + 6;
                }
                byte[] out = "<DeleteResult></DeleteResult>".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, out.length);
                exchange.getResponseBody().write(out);
                exchange.close();
                return;
            }
            if ("HEAD".equals(method) && key.isEmpty()) {
                exchange.sendResponseHeaders(200, -1);
                exchange.close();
                return;
            }
            if ("HEAD".equals(method)) {
                byte[] data = objects.get(key);
                if (data == null) {
                    exchange.sendResponseHeaders(404, -1);
                } else {
                    exchange.getResponseHeaders().set("Content-Length", String.valueOf(data.length));
                    exchange.sendResponseHeaders(200, -1);
                }
                exchange.close();
                return;
            }
            if ("PUT".equals(method) && rawQuery != null && rawQuery.contains("uploadId=")) {
                String[] parts = rawQuery.split("&");
                int partNum = 0;
                String uploadId = "";
                for (String p : parts) {
                    if (p.startsWith("partNumber=")) partNum = Integer.parseInt(p.substring(11));
                    if (p.startsWith("uploadId=")) uploadId = URLDecoder.decode(p.substring(9), StandardCharsets.UTF_8);
                }
                byte[] partData = exchange.getRequestBody().readAllBytes();
                multipartUploads.get(uploadId).put(partNum, partData);
                multipartCalls.add("PART:" + partNum + ":" + partData.length);
                exchange.getResponseHeaders().set("ETag", "\"etag-" + partNum + "\"");
                exchange.sendResponseHeaders(200, -1);
                exchange.close();
                return;
            }
            if ("PUT".equals(method)) {
                byte[] body = exchange.getRequestBody().readAllBytes();
                objects.put(key, body);
                exchange.sendResponseHeaders(200, -1);
                exchange.close();
                return;
            }
            if ("DELETE".equals(method)) {
                objects.remove(key);
                exchange.sendResponseHeaders(204, -1);
                exchange.close();
                return;
            }
            if ("GET".equals(method) && key.isEmpty()) {
                String query = exchange.getRequestURI().getRawQuery();
                String prefix = "";
                if (query != null) {
                    for (String p : query.split("&")) {
                        if (p.startsWith("prefix=")) {
                            prefix = URLDecoder.decode(p.substring(7), StandardCharsets.UTF_8);
                        }
                    }
                }
                StringBuilder xml = new StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\"?><ListBucketResult><IsTruncated>false</IsTruncated>");
                for (Map.Entry<String, byte[]> e : new TreeMap<>(objects).entrySet()) {
                    if (e.getKey().startsWith(prefix)) {
                        xml.append("<Contents><Key>").append(e.getKey()).append("</Key><Size>")
                                .append(e.getValue().length).append("</Size></Contents>");
                    }
                }
                xml.append("</ListBucketResult>");
                byte[] out = xml.toString().getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/xml");
                exchange.sendResponseHeaders(200, out.length);
                exchange.getResponseBody().write(out);
                exchange.close();
                return;
            }
            if ("GET".equals(method)) {
                byte[] data = objects.get(key);
                if (data == null) {
                    exchange.sendResponseHeaders(404, -1);
                } else if (rangeHdr != null && !ignoreRangeHeader && rangeHdr.startsWith("bytes=")) {
                    String[] parts = rangeHdr.substring(6).split("-", 2);
                    long start = Long.parseLong(parts[0]);
                    long end = Long.parseLong(parts[1]);
                    if (data.length == 0 || start >= data.length) {
                        exchange.getResponseHeaders().set("Content-Range", "bytes */" + data.length);
                        exchange.sendResponseHeaders(416, -1);
                    } else {
                        int actualEnd = (int) Math.min(data.length - 1L, end);
                        int len = actualEnd - (int) start + 1;
                        exchange.getResponseHeaders().set("Content-Range",
                                "bytes " + start + "-" + actualEnd + "/" + data.length);
                        exchange.sendResponseHeaders(206, len);
                        exchange.getResponseBody().write(data, (int) start, len);
                    }
                } else {
                    exchange.sendResponseHeaders(200, data.length);
                    exchange.getResponseBody().write(data);
                }
                exchange.close();
                return;
            }
            exchange.sendResponseHeaders(405, -1);
            exchange.close();
        });
        mockS3.start();

        String endpoint = "http://127.0.0.1:" + mockS3.getAddress().getPort();
        SdgProperties props = new SdgProperties(
                "SDG Studio",
                tempDir.resolve("ws").toString(),
                tempDir.resolve("drv").toString(),
                tempDir.resolve("out").toString(),
                tempDir.resolve("runs").toString(),
                tempDir.resolve("ex").toString(),
                true, true, false, true, List.of(), 4, 120, "filesystem", null, null, null
        );
        FilesystemArtifactStore local = new FilesystemArtifactStore(props);
        SdgProperties.S3Properties s3Props = new SdgProperties.S3Properties(
                endpoint,
                "sdg-test-bucket",
                "us-east-1",
                "artifacts",
                "TESTACCESS",
                "TESTSECRET",
                "",
                true,
                true
        );
        store = new S3ArtifactStore(local, s3Props);
    }

    @AfterEach
    void tearDown() {
        if (mockS3 != null) mockS3.stop(0);
    }

    @Test
    void publishesListsStreamsZipsAndDeletesRunArtifactsViaSigV4S3() throws IOException {
        assertThat(store.isHealthy()).isTrue();
        assertThat(store.backendLabel()).isEqualTo("S3 (s3://sdg-test-bucket/artifacts)");

        Path runDir = store.allocateOutputDir("acme", "run-001");
        Files.writeString(runDir.resolve("orders.sql"), "INSERT INTO orders VALUES (1);\n");
        Files.createDirectories(runDir.resolve("bulk-loaders"));
        Files.writeString(runDir.resolve("bulk-loaders/load.sh"), "#!/bin/sh\necho ok\n");
        Files.writeString(runDir.resolve(".sdg-run-meta.json"), "{\"hidden\":true}");

        store.publishRunArtifacts("acme", "run-001", runDir);

        // Local scratch directory cleaned up when deleteLocalAfterUpload=true
        assertThat(Files.exists(runDir)).isFalse();
        assertThat(objects).containsKeys(
                "artifacts/acme/run-001/orders.sql",
                "artifacts/acme/run-001/bulk-loaders/load.sh"
        );
        assertThat(objects).doesNotContainKey("artifacts/acme/run-001/.sdg-run-meta.json");
        assertThat(authHeadersSeen).allMatch(h -> h.startsWith("AWS4-HMAC-SHA256 Credential=TESTACCESS/"));

        // Any stateless replica lists artifacts from S3
        List<ApiDtos.ExportedFileInfo> listed = store.listRunArtifacts("acme", "run-001", runDir);
        assertThat(listed).extracting(ApiDtos.ExportedFileInfo::path, ApiDtos.ExportedFileInfo::category)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple("bulk-loaders/load.sh", "BULK_SCRIPT"),
                        org.assertj.core.groups.Tuple.tuple("orders.sql", "SQL")
                );

        // Stream single artifact from S3
        try (ArtifactStore.ArtifactStream s = store.openArtifact("acme", "run-001", runDir, "orders.sql")) {
            assertThat(s.filename()).isEqualTo("orders.sql");
            String body = new String(s.inputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertThat(body).isEqualTo("INSERT INTO orders VALUES (1);\n");
        }

        // Reject path traversal
        assertThatThrownBy(() -> store.openArtifact("acme", "run-001", runDir, "../other/secret.sql"))
                .isInstanceOf(NoSuchElementException.class);

        // Stream full ZIP directly from S3 objects
        ByteArrayOutputStream zipBuf = new ByteArrayOutputStream();
        store.streamRunZip("acme", "run-001", runDir, zipBuf);
        Map<String, String> entries = new LinkedHashMap<>();
        try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(zipBuf.toByteArray()))) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                entries.put(entry.getName(), new String(zis.readAllBytes(), StandardCharsets.UTF_8));
            }
        }
        assertThat(entries).containsOnlyKeys("bulk-loaders/load.sh", "orders.sql");
        assertThat(entries.get("orders.sql")).contains("INSERT INTO orders");

        // Workspace deletion removes S3 objects
        store.deleteWorkspaceOutputs("acme");
        assertThat(objects).isEmpty();
    }

    @Test
    void storageConfigurationResolvesServerSecretReferencesForS3Credentials() throws IOException {
        Path secretsDir = tempDir.resolve("run-secrets");
        Files.createDirectories(secretsDir);
        Files.writeString(secretsDir.resolve("s3-access"), "FILE_ACCESS_KEY\n");
        Files.writeString(secretsDir.resolve("s3-secret"), "FILE_SECRET_KEY\n");

        String endpoint = "http://127.0.0.1:" + mockS3.getAddress().getPort();
        SdgProperties.S3Properties s3Props = new SdgProperties.S3Properties(
                endpoint,
                "sdg-test-bucket",
                "us-east-1",
                "sdg-artifacts",
                "file:s3-access",
                "file:s3-secret",
                "",
                true,
                true
        );
        SdgProperties.SecretProperties secretProps = new SdgProperties.SecretProperties(
                true, List.of("SDG_SECRET_", "SDG_DB_"), true, secretsDir.toString(),
                "", "", "", "us-east-1", "", "", "", ""
        );
        SdgProperties props = new SdgProperties(
                "SDG Studio",
                tempDir.resolve("ws2").toString(),
                tempDir.resolve("drv2").toString(),
                tempDir.resolve("out2").toString(),
                tempDir.resolve("runs2").toString(),
                tempDir.resolve("ex2").toString(),
                true, true, false, true, List.of(), 4, 120, "filesystem",
                null, null, null,
                new SdgProperties.ArtifactProperties("s3", s3Props),
                secretProps,
                ""
        );

        FilesystemArtifactStore local = new FilesystemArtifactStore(props);
        ServerSecretService secretService = new ServerSecretService(props);
        ArtifactStore resolvedStore = new StorageConfiguration().artifactStore(props, local, secretService);

        authHeadersSeen.clear();
        assertThat(resolvedStore.isHealthy()).isTrue();
        assertThat(authHeadersSeen).anyMatch(h -> h.startsWith("AWS4-HMAC-SHA256 Credential=FILE_ACCESS_KEY/"));
    }

    @Test
    void openArtifactRangeUsesHttpRangeAndHandles206_416_404_200AndLocalStaging() throws IOException {
        byte[] payload = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ".getBytes(StandardCharsets.UTF_8);
        objects.put("artifacts/acme/run-rng/big.sql", payload);
        objects.put("artifacts/acme/run-rng/empty.sql", new byte[0]);
        Path missingDir = tempDir.resolve("nonexistent-run-dir");

        // 1. Remote 206 Partial Content slice
        rangeHeadersSeen.clear();
        try (ArtifactStore.ArtifactStream slice = store.openArtifactRange("acme", "run-rng", missingDir, "big.sql", 5L, 14L)) {
            assertThat(slice.filename()).isEqualTo("big.sql");
            assertThat(slice.contentLength()).isEqualTo(10L);
            assertThat(slice.totalLength()).isEqualTo(payload.length);
            assertThat(new String(slice.inputStream().readAllBytes(), StandardCharsets.UTF_8)).isEqualTo("56789ABCDE");
        }
        assertThat(rangeHeadersSeen).containsExactly("bytes=5-14");

        // 2. Remote 416 on empty object (start=0) returns 0-byte stream with totalLength=0
        try (ArtifactStore.ArtifactStream empty = store.openArtifactRange("acme", "run-rng", missingDir, "empty.sql", 0L, 128L)) {
            assertThat(empty.contentLength()).isZero();
            assertThat(empty.totalLength()).isZero();
            assertThat(empty.inputStream().readAllBytes()).isEmpty();
        }

        // 3. Remote 416 when start >= total returns 0-byte stream with totalLength=payload.length
        try (ArtifactStore.ArtifactStream pastEof = store.openArtifactRange("acme", "run-rng", missingDir, "big.sql", 999L, 1100L)) {
            assertThat(pastEof.contentLength()).isZero();
            assertThat(pastEof.totalLength()).isEqualTo(payload.length);
            assertThat(pastEof.inputStream().readAllBytes()).isEmpty();
        }

        // 4. Remote 404 throws NoSuchElementException
        assertThatThrownBy(() -> store.openArtifactRange("acme", "run-rng", missingDir, "missing.sql", 0L, 10L))
                .isInstanceOf(NoSuchElementException.class);

        // 5. Gateway ignoring Range (200 OK) skips startInclusive and caps at requested byte range
        ignoreRangeHeader = true;
        try (ArtifactStore.ArtifactStream fallback = store.openArtifactRange("acme", "run-rng", missingDir, "big.sql", 10L, 15L)) {
            assertThat(fallback.contentLength()).isEqualTo(6L);
            assertThat(fallback.totalLength()).isEqualTo(payload.length);
            assertThat(new String(fallback.inputStream().readAllBytes(), StandardCharsets.UTF_8)).isEqualTo("ABCDEF");
        }
        try (ArtifactStore.ArtifactStream fallbackPast = store.openArtifactRange("acme", "run-rng", missingDir, "big.sql", 500L, 510L)) {
            assertThat(fallbackPast.contentLength()).isZero();
            assertThat(fallbackPast.inputStream().readAllBytes()).isEmpty();
        }
        ignoreRangeHeader = false;

        // 6. Local staging short-circuits S3 HTTP call
        Path localDir = store.allocateOutputDir("acme", "run-local-rng");
        Files.writeString(localDir.resolve("local.sql"), "ABCDEFGHIJ", StandardCharsets.UTF_8);
        rangeHeadersSeen.clear();
        try (ArtifactStore.ArtifactStream localSlice = store.openArtifactRange("acme", "run-local-rng", localDir, "local.sql", 2L, 5L)) {
            assertThat(localSlice.contentLength()).isEqualTo(4L);
            assertThat(localSlice.totalLength()).isEqualTo(10L);
            assertThat(new String(localSlice.inputStream().readAllBytes(), StandardCharsets.UTF_8)).isEqualTo("CDEF");
        }
        assertThat(rangeHeadersSeen).isEmpty();

        // 7. Invalid range rejected
        assertThatThrownBy(() -> store.openArtifactRange("acme", "run-rng", missingDir, "big.sql", -1L, 5L))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> store.openArtifactRange("acme", "run-rng", missingDir, "big.sql", 10L, 5L))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void statArtifactUsesHttpHeadAndHandlesLocalStagingAnd404() throws IOException {
        byte[] payload = "PAR1_MOCK_BYTES_PAR1".getBytes(StandardCharsets.UTF_8);
        objects.put("artifacts/acme/run-stat/data.parquet", payload);
        Path missingDir = tempDir.resolve("no-local-stat-dir");

        ArtifactStore.ArtifactMetadata remoteMeta = store.statArtifact("acme", "run-stat", missingDir, "data.parquet");
        assertThat(remoteMeta.filename()).isEqualTo("data.parquet");
        assertThat(remoteMeta.totalLength()).isEqualTo(payload.length);

        assertThatThrownBy(() -> store.statArtifact("acme", "run-stat", missingDir, "missing.parquet"))
                .isInstanceOf(NoSuchElementException.class);

        Path localDir = store.allocateOutputDir("acme", "run-stat-local");
        Files.write(localDir.resolve("local.parquet"), payload);
        ArtifactStore.ArtifactMetadata localMeta = store.statArtifact("acme", "run-stat-local", localDir, "local.parquet");
        assertThat(localMeta.filename()).isEqualTo("local.parquet");
        assertThat(localMeta.totalLength()).isEqualTo(payload.length);
    }

    @Test
    void streamsMultipartArtifactsAboveThresholdAndDeletesObjectsByPrefix() throws IOException {
        multipartCalls.clear();
        Path runDir = store.allocateOutputDir("acme", "run-mp");
        byte[] largePayload = new byte[dev.sdg.core.security.s3.S3MultipartClient.MIN_PART_SIZE_BYTES + 2048];
        Arrays.fill(largePayload, (byte) 0x4B);
        Files.write(runDir.resolve("huge.parquet"), largePayload);
        Files.writeString(runDir.resolve("small.json"), "{\"ok\":true}");

        store.publishRunArtifacts("acme", "run-mp", runDir);
        assertThat(objects.get("artifacts/acme/run-mp/huge.parquet")).isEqualTo(largePayload);
        assertThat(objects.get("artifacts/acme/run-mp/small.json")).isNotNull();
        assertThat(multipartCalls).contains(
                "INIT:artifacts/acme/run-mp/huge.parquet",
                "COMPLETE:artifacts/acme/run-mp/huge.parquet"
        );

        var deleted = store.deleteObjectsByPrefix(store.runKeyPrefix("acme", "run-mp"));
        assertThat(deleted.filesDeleted()).isEqualTo(2L);
        assertThat(deleted.bytesReclaimed()).isEqualTo(largePayload.length + "{\"ok\":true}".length());
        assertThat(objects).doesNotContainKey("artifacts/acme/run-mp/huge.parquet");
    }
}
