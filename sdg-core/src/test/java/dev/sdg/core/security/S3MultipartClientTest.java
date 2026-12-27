package dev.sdg.core.security;

import com.sun.net.httpserver.HttpServer;
import dev.sdg.core.security.s3.S3MultipartClient;
import dev.sdg.core.security.s3.S3XmlHelper;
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
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class S3MultipartClientTest {

    @TempDir
    Path tempDir;

    private HttpServer mockS3;

    @AfterEach
    void tearDown() {
        if (mockS3 != null) mockS3.stop(0);
    }

    @Test
    void streamsMultipartUploadWithRetriesListsDeletesAndValidatesXxeAndSsrf() throws Exception {
        Map<String, byte[]> objects = new ConcurrentHashMap<>();
        Map<String, Map<Integer, byte[]>> uploads = new ConcurrentHashMap<>();
        AtomicInteger partAttempts = new AtomicInteger();
        AtomicInteger uploadSeq = new AtomicInteger();

        mockS3 = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        mockS3.createContext("/sdg-bucket", ex -> {
            String method = ex.getRequestMethod();
            String path = ex.getRequestURI().getRawPath();
            String query = ex.getRequestURI().getRawQuery();
            String key = path.length() > "/sdg-bucket/".length()
                    ? URLDecoder.decode(path.substring("/sdg-bucket/".length()), StandardCharsets.UTF_8) : "";

            if ("HEAD".equals(method)) {
                if (key.isEmpty() || objects.containsKey(key)) {
                    if (!key.isEmpty()) ex.getResponseHeaders().set("Content-Length", String.valueOf(objects.get(key).length));
                    ex.sendResponseHeaders(200, -1);
                } else {
                    ex.sendResponseHeaders(404, -1);
                }
                ex.close();
                return;
            }
            if ("POST".equals(method) && "uploads".equals(query)) {
                String uploadId = "up-" + uploadSeq.incrementAndGet();
                uploads.put(uploadId, new TreeMap<>());
                byte[] xml = ("<InitiateMultipartUploadResult><UploadId>" + uploadId + "</UploadId></InitiateMultipartUploadResult>")
                        .getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(200, xml.length);
                ex.getResponseBody().write(xml);
                ex.close();
                return;
            }
            if ("PUT".equals(method) && query != null && query.contains("uploadId=")) {
                if (partAttempts.incrementAndGet() == 1) {
                    ex.sendResponseHeaders(503, -1);
                    ex.close();
                    return;
                }
                Map<String, String> qp = parseQuery(query);
                int partNum = Integer.parseInt(qp.get("partNumber"));
                byte[] partBytes = ex.getRequestBody().readAllBytes();
                uploads.get(qp.get("uploadId")).put(partNum, partBytes);
                ex.getResponseHeaders().set("ETag", "\"etag-" + partNum + "\"");
                ex.sendResponseHeaders(200, -1);
                ex.close();
                return;
            }
            if ("POST".equals(method) && query != null && query.startsWith("uploadId=")) {
                String uploadId = parseQuery(query).get("uploadId");
                String reqXml = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                assertThat(reqXml).contains("<CompleteMultipartUpload>");
                ByteArrayOutputStream assembled = new ByteArrayOutputStream();
                for (byte[] p : uploads.remove(uploadId).values()) assembled.writeBytes(p);
                objects.put(key, assembled.toByteArray());
                byte[] ok = "<CompleteMultipartUploadResult><ETag>\"final\"</ETag></CompleteMultipartUploadResult>"
                        .getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(200, ok.length);
                ex.getResponseBody().write(ok);
                ex.close();
                return;
            }
            if ("DELETE".equals(method) && query != null && query.startsWith("uploadId=")) {
                uploads.remove(parseQuery(query).get("uploadId"));
                ex.sendResponseHeaders(204, -1);
                ex.close();
                return;
            }
            if ("PUT".equals(method)) {
                objects.put(key, ex.getRequestBody().readAllBytes());
                ex.sendResponseHeaders(200, -1);
                ex.close();
                return;
            }
            if ("POST".equals(method) && "delete".equals(query)) {
                String reqXml = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                List<String> keysToDelete = extractTags(reqXml, "Key");
                keysToDelete.forEach(objects::remove);
                byte[] ok = "<DeleteResult></DeleteResult>".getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(200, ok.length);
                ex.getResponseBody().write(ok);
                ex.close();
                return;
            }
            if ("GET".equals(method) && key.isEmpty()) {
                Map<String, String> qp = parseQuery(query);
                String prefix = qp.getOrDefault("prefix", "");
                List<Map.Entry<String, byte[]>> matches = new TreeMap<>(objects).entrySet().stream()
                        .filter(e -> e.getKey().startsWith(prefix)).toList();
                int offset = qp.containsKey("continuation-token") ? Integer.parseInt(qp.get("continuation-token")) : 0;
                int end = Math.min(matches.size(), offset + 1);
                boolean truncated = end < matches.size();
                StringBuilder xml = new StringBuilder("<ListBucketResult><IsTruncated>").append(truncated).append("</IsTruncated>");
                if (truncated) xml.append("<NextContinuationToken>").append(end).append("</NextContinuationToken>");
                for (int i = offset; i < end; i++) {
                    xml.append("<Contents><Key>").append(S3XmlHelper.escapeXml(matches.get(i).getKey()))
                            .append("</Key><Size>").append(matches.get(i).getValue().length).append("</Size></Contents>");
                }
                xml.append("</ListBucketResult>");
                byte[] out = xml.toString().getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(200, out.length);
                ex.getResponseBody().write(out);
                ex.close();
                return;
            }
            if ("DELETE".equals(method)) {
                objects.remove(key);
                ex.sendResponseHeaders(204, -1);
                ex.close();
                return;
            }
            ex.sendResponseHeaders(405, -1);
            ex.close();
        });
        mockS3.start();

        URI endpoint = URI.create("http://127.0.0.1:" + mockS3.getAddress().getPort());
        AwsSigV4Signer.Credentials creds = new AwsSigV4Signer.Credentials("AKIA", "SECRET", null);
        S3MultipartClient client = new S3MultipartClient(
                endpoint, "sdg-bucket", "us-east-1", true, creds, true, HttpClient.newHttpClient(), 2, Duration.ofMillis(5));

        assertThat(client.headBucket().statusCode()).isEqualTo(200);
        client.putObject("small/hello.txt", "hello".getBytes(StandardCharsets.UTF_8), 0, 5, "text/plain");
        assertThat(client.headObject("small/hello.txt").statusCode()).isEqualTo(200);

        Path largeFile = tempDir.resolve("large.bin");
        byte[] largeData = new byte[S3MultipartClient.MIN_PART_SIZE_BYTES + 1024];
        Arrays.fill(largeData, (byte) 0x5A);
        Files.write(largeFile, largeData);
        client.uploadFileMultipart("run1/large.bin", largeFile, "application/octet-stream", S3MultipartClient.MIN_PART_SIZE_BYTES);
        assertThat(partAttempts.get()).isEqualTo(3); // 1 transient 503 + 2 successful parts
        assertThat(objects.get("run1/large.bin")).hasSize(largeData.length);

        // Paginated ListObjectsV2 + batch DeleteObjectsByPrefix
        List<S3XmlHelper.S3ObjectSummary> listed = client.listObjectsV2("");
        assertThat(listed).hasSize(2);
        S3MultipartClient.DeletedObjectsResult deleted = client.deleteObjectsByPrefix("run1/");
        assertThat(deleted.filesDeleted()).isEqualTo(1L);
        assertThat(deleted.bytesReclaimed()).isEqualTo(largeData.length);
        assertThat(objects).containsOnlyKeys("small/hello.txt");

        // Abort cleans up multipart upload
        String abortedId = client.createMultipartUpload("run1/aborted.bin", null);
        client.abortMultipartUpload("run1/aborted.bin", abortedId);
        assertThat(uploads).doesNotContainKey(abortedId);

        // SSRF protection blocks metadata and private endpoints when allowPrivateNetworks=false
        assertThatThrownBy(() -> new S3MultipartClient(
                URI.create("http://169.254.169.254:9000"), "b", "us-east-1", true, creds, true))
                .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> new S3MultipartClient(
                endpoint, "b", "us-east-1", true, creds, false))
                .isInstanceOf(SecurityException.class);

        // XXE protection rejects DOCTYPE entities
        assertThatThrownBy(() -> S3XmlHelper.parseInitiateMultipartUploadId(
                "<?xml version=\"1.0\"?><!DOCTYPE foo [<!ENTITY xxe SYSTEM \"file:///etc/passwd\">]><InitiateMultipartUploadResult><UploadId>&xxe;</UploadId></InitiateMultipartUploadResult>"))
                .isInstanceOf(IOException.class);
    }

    @Test
    void coversErrorPathsFallbacksVirtualStyleAndXmlHelpers() throws Exception {
        Map<String, byte[]> objects = new ConcurrentHashMap<>();
        AtomicInteger mode = new AtomicInteger();

        mockS3 = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        mockS3.createContext("/", ex -> {
            String method = ex.getRequestMethod();
            String query = ex.getRequestURI().getRawQuery();
            String path = ex.getRequestURI().getRawPath();
            String key = path.contains("/b/") ? path.substring(path.indexOf("/b/") + 3) : path.substring(1);

            if ("POST".equals(method) && "delete".equals(query)) {
                int m = mode.get();
                if (m == 1) {
                    ex.sendResponseHeaders(405, -1);
                } else if (m == 2) {
                    byte[] err = "<DeleteResult><Error><Code>AccessDenied</Code><Message>Denied</Message></Error></DeleteResult>"
                            .getBytes(StandardCharsets.UTF_8);
                    ex.sendResponseHeaders(200, err.length);
                    ex.getResponseBody().write(err);
                } else {
                    ex.sendResponseHeaders(500, -1);
                }
                ex.close();
                return;
            }
            if ("POST".equals(method) && "uploads".equals(query)) {
                if (mode.get() == 3) {
                    ex.sendResponseHeaders(500, -1);
                    ex.close();
                    return;
                }
                byte[] ok = "<InitiateMultipartUploadResult><UploadId>up-1</UploadId></InitiateMultipartUploadResult>"
                        .getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(200, ok.length);
                ex.getResponseBody().write(ok);
                ex.close();
                return;
            }
            if ("PUT".equals(method) && query != null && query.contains("uploadId=")) {
                if (mode.get() == 4) {
                    ex.sendResponseHeaders(200, -1); // missing ETag
                    ex.close();
                    return;
                }
                ex.getRequestBody().readAllBytes();
                ex.getResponseHeaders().set("ETag", "\"e1\"");
                ex.sendResponseHeaders(200, -1);
                ex.close();
                return;
            }
            if ("POST".equals(method) && query != null && query.startsWith("uploadId=")) {
                ex.getRequestBody().readAllBytes();
                byte[] err = "<Error><Code>InternalError</Code><Message>boom</Message></Error>".getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(200, err.length);
                ex.getResponseBody().write(err);
                ex.close();
                return;
            }
            if ("DELETE".equals(method) && query != null && query.startsWith("uploadId=")) {
                ex.sendResponseHeaders(mode.get() == 5 ? 500 : 404, -1);
                ex.close();
                return;
            }
            if ("PUT".equals(method)) {
                if (mode.get() == 6) {
                    ex.sendResponseHeaders(403, -1);
                    ex.close();
                    return;
                }
                objects.put(key, ex.getRequestBody().readAllBytes());
                ex.sendResponseHeaders(200, -1);
                ex.close();
                return;
            }
            if ("GET".equals(method) && query != null && query.startsWith("list-type=2")) {
                ex.sendResponseHeaders(mode.get() == 7 ? 404 : 500, -1);
                ex.close();
                return;
            }
            if ("GET".equals(method)) {
                byte[] data = objects.get(key);
                if (data == null) {
                    ex.sendResponseHeaders(404, -1);
                } else {
                    ex.sendResponseHeaders(200, data.length);
                    ex.getResponseBody().write(data);
                }
                ex.close();
                return;
            }
            if ("DELETE".equals(method)) {
                if (mode.get() == 8) {
                    ex.sendResponseHeaders(403, -1);
                } else {
                    objects.remove(key);
                    ex.sendResponseHeaders(204, -1);
                }
                ex.close();
                return;
            }
            ex.sendResponseHeaders(405, -1);
            ex.close();
        });
        mockS3.start();

        URI endpoint = URI.create("http://127.0.0.1:" + mockS3.getAddress().getPort());
        AwsSigV4Signer.Credentials creds = new AwsSigV4Signer.Credentials("AKIA", "SECRET", null);
        S3MultipartClient client = new S3MultipartClient(
                endpoint, "b", "us-east-1", true, creds, true, HttpClient.newHttpClient(), 1, Duration.ofMillis(1));
        assertThat(client.bucket()).isEqualTo("b");
        assertThat(client.endpoint()).isEqualTo(endpoint);

        // 0-byte putObject + Path putObject + getObject + 0-byte uploadFileMultipart
        client.putObject("zero.bin", new byte[0], 0, 0, null);
        assertThat(objects.get("zero.bin")).isEmpty();
        Path emptyFile = tempDir.resolve("empty.bin");
        Files.write(emptyFile, new byte[0]);
        client.uploadFileMultipart("empty-mp.bin", emptyFile, null, S3MultipartClient.MIN_PART_SIZE_BYTES);
        assertThat(objects.get("empty-mp.bin")).isEmpty();

        Path smallFile = tempDir.resolve("small.txt");
        Files.writeString(smallFile, "abc");
        client.putObject("small.txt", smallFile, "text/plain");
        try (var resp = client.getObject("small.txt", Map.of()).body()) {
            assertThat(new String(resp.readAllBytes(), StandardCharsets.UTF_8)).isEqualTo("abc");
        }

        // deleteObjects 405 fallback -> individual deleteObject
        mode.set(1);
        client.deleteObjects(List.of("small.txt", "zero.bin"));
        assertThat(objects).doesNotContainKeys("small.txt", "zero.bin");
        client.deleteObjects(List.of());
        mode.set(7);
        assertThat(client.deleteObjectsByPrefix("missing/").filesDeleted()).isZero();

        // DeleteObjects XML error & HTTP 500
        mode.set(2);
        assertThatThrownBy(() -> client.deleteObjects(List.of("x"))).isInstanceOf(IOException.class);
        mode.set(0);
        assertThatThrownBy(() -> client.deleteObjects(List.of("x"))).isInstanceOf(IOException.class);

        // CreateMultipartUpload 500, UploadPart missing ETag, CompleteMultipartUpload XML Error, Abort 500
        mode.set(3);
        assertThatThrownBy(() -> client.createMultipartUpload("k", "text/plain")).isInstanceOf(IOException.class);
        mode.set(4);
        assertThatThrownBy(() -> client.uploadPart("k", "up-1", 1, new byte[10], 0, 10)).isInstanceOf(IOException.class);
        mode.set(0);
        assertThatThrownBy(() -> client.completeMultipartUpload("k", "up-1", List.of(new S3XmlHelper.CompletedPart(1, "\"e1\""))))
                .isInstanceOf(IOException.class).hasMessageContaining("InternalError");
        client.abortMultipartUpload("k", "");
        client.abortMultipartUpload("k", "up-1"); // 404 accepted
        mode.set(5);
        assertThatThrownBy(() -> client.abortMultipartUpload("k", "up-1")).isInstanceOf(IOException.class);

        // PUT error, ListObjectsV2 404 vs 500, DELETE 403
        mode.set(6);
        assertThatThrownBy(() -> client.putObject("k", smallFile, "text/plain")).isInstanceOf(IOException.class);
        mode.set(7);
        assertThat(client.listObjectsV2("p/")).isEmpty();
        mode.set(0);
        assertThatThrownBy(() -> client.listObjectsV2("p/")).isInstanceOf(IOException.class);
        mode.set(8);
        assertThatThrownBy(() -> client.deleteObject("k")).isInstanceOf(IOException.class);

        // Constructor & XML helper validations
        assertThatThrownBy(() -> new S3MultipartClient(URI.create("ftp://s3.example.com"), "b", "", true, creds, true))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new S3MultipartClient(URI.create("https://s3.example.com"), " ", "", true, creds, true))
                .isInstanceOf(IllegalArgumentException.class);
        for (String badBucket : List.of(
                "evil@attacker.com", "b/sub", "b\\sub", "b?x=1", "b#frag", "bad bucket", "b\u0000c", "b:80")) {
            assertThatThrownBy(() -> new S3MultipartClient(
                    URI.create("https://s3.example.com"), badBucket, "", false, creds, true))
                    .as("Expected invalid bucket rejected: %s", badBucket)
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> client.putObject(" ", new byte[1], 0, 1, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> client.uploadPart("k", "up", 0, new byte[1], 0, 1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> client.uploadPart("k", " ", 1, new byte[1], 0, 1))
                .isInstanceOf(IllegalArgumentException.class);

        assertThat(S3XmlHelper.escapeXml("a&b<c>\"d'e")).isEqualTo("a&amp;b&lt;c&gt;&quot;d&apos;e");
        assertThat(S3XmlHelper.parseFirstErrorMessage("<Ok/>")).isNull();
        assertThat(S3XmlHelper.parseFirstErrorMessage("<Error><Message>m</Message></Error>")).isEqualTo("m");
        assertThatThrownBy(() -> S3XmlHelper.parseInitiateMultipartUploadId(" "))
                .isInstanceOf(IOException.class);
        assertThatThrownBy(() -> S3XmlHelper.parseInitiateMultipartUploadId("<InitiateMultipartUploadResult/>"))
                .isInstanceOf(IOException.class);
        assertThatThrownBy(() -> S3XmlHelper.parseListObjectsV2("<ListBucketResult><Contents><Key>k</Key><Size>NaN</Size></Contents></ListBucketResult>"))
                .isInstanceOf(IOException.class);
        assertThatThrownBy(() -> S3XmlHelper.buildCompleteMultipartUploadXml(List.of()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> S3XmlHelper.buildDeleteObjectsXml(List.of()))
                .isInstanceOf(IllegalArgumentException.class);

        // Virtual-hosted style client + 429/500/502/504 retry exhaustion + IOException retry
        S3MultipartClient vhost = new S3MultipartClient(
                URI.create("https://s3.example.com"), "mybucket", "", false, creds, true);
        assertThat(vhost.bucket()).isEqualTo("mybucket");
        assertThatThrownBy(() -> new S3MultipartClient(
                URI.create("https://s3.example.com:443"), "b", "us-east-1", true, creds, true,
                HttpClient.newHttpClient(), 0, null).headBucket())
                .isInstanceOf(IOException.class);

        // Retry exhaustion on 429 / 502 / 504
        AtomicInteger retryMode = new AtomicInteger(429);
        HttpServer retryServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        retryServer.createContext("/b", ex -> {
            ex.sendResponseHeaders(retryMode.get(), -1);
            ex.close();
        });
        retryServer.start();
        try {
            S3MultipartClient retryClient = new S3MultipartClient(
                    URI.create("http://127.0.0.1:" + retryServer.getAddress().getPort()),
                    "b", "us-east-1", true, creds, true, HttpClient.newHttpClient(), 1, Duration.ofMillis(1));
            assertThat(retryClient.headBucket().statusCode()).isEqualTo(429);
            retryMode.set(502);
            assertThat(retryClient.headBucket().statusCode()).isEqualTo(502);
            retryMode.set(504);
            assertThat(retryClient.headBucket().statusCode()).isEqualTo(504);
        } finally {
            retryServer.stop(0);
        }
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

    private static List<String> extractTags(String xml, String tag) {
        List<String> out = new ArrayList<>();
        String open = "<" + tag + ">";
        String close = "</" + tag + ">";
        int idx = 0;
        while ((idx = xml.indexOf(open, idx)) >= 0) {
            int end = xml.indexOf(close, idx + open.length());
            if (end < 0) break;
            out.add(xml.substring(idx + open.length(), end));
            idx = end + close.length();
        }
        return out;
    }
}
