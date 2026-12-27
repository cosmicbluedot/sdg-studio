package dev.sdg.core.security.s3;

import dev.sdg.core.security.AwsSigV4Signer;
import dev.sdg.core.security.JdbcSecurityValidator;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Pure-JDK SigV4 S3 REST client supporting single-PUT, multipart streaming upload, object
 * listing/streaming/range reads, and batch deletion with SSRF host validation and bounded retries.
 */
public final class S3MultipartClient {

    public static final int MIN_PART_SIZE_BYTES = 5 * 1024 * 1024;
    public static final int DEFAULT_PART_SIZE_BYTES = 16 * 1024 * 1024;
    private static final int MAX_DELETE_BATCH_SIZE = 1000;
    private static final int DEFAULT_MAX_RETRIES = 3;
    private static final Duration DEFAULT_RETRY_BASE_DELAY = Duration.ofMillis(50);
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(60);
    private static final String EMPTY_SHA256 =
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855";

    public record DeletedObjectsResult(long filesDeleted, long bytesReclaimed) {}

    @FunctionalInterface
    private interface BodyPublisherFactory {
        HttpRequest.BodyPublisher create() throws IOException;
    }

    private final URI endpoint;
    private final String bucket;
    private final String region;
    private final boolean pathStyle;
    private final AwsSigV4Signer.Credentials credentials;
    private final HttpClient http;
    private final int maxRetries;
    private final Duration retryBaseDelay;

    public S3MultipartClient(
            URI endpoint,
            String bucket,
            String region,
            boolean pathStyle,
            AwsSigV4Signer.Credentials credentials,
            boolean allowPrivateNetworks
    ) {
        this(endpoint, bucket, region, pathStyle, credentials, allowPrivateNetworks,
                HttpClient.newBuilder()
                        .connectTimeout(Duration.ofSeconds(10))
                        .followRedirects(HttpClient.Redirect.NORMAL)
                        .build(),
                DEFAULT_MAX_RETRIES,
                DEFAULT_RETRY_BASE_DELAY);
    }

    public S3MultipartClient(
            URI endpoint,
            String bucket,
            String region,
            boolean pathStyle,
            AwsSigV4Signer.Credentials credentials,
            boolean allowPrivateNetworks,
            HttpClient http
    ) {
        this(endpoint, bucket, region, pathStyle, credentials, allowPrivateNetworks, http,
                DEFAULT_MAX_RETRIES, DEFAULT_RETRY_BASE_DELAY);
    }

    public S3MultipartClient(
            URI endpoint,
            String bucket,
            String region,
            boolean pathStyle,
            AwsSigV4Signer.Credentials credentials,
            boolean allowPrivateNetworks,
            HttpClient http,
            int maxRetries,
            Duration retryBaseDelay
    ) {
        this.endpoint = Objects.requireNonNull(endpoint, "endpoint must not be null");
        if (endpoint.getHost() == null || endpoint.getHost().isBlank()) {
            throw new IllegalArgumentException("S3 endpoint must include a host.");
        }
        String scheme = endpoint.getScheme() == null ? "" : endpoint.getScheme().toLowerCase();
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            throw new IllegalArgumentException("S3 endpoint scheme must be http or https: " + scheme);
        }
        JdbcSecurityValidator.validateHost(endpoint.getHost(), allowPrivateNetworks);
        this.bucket = validateBucketName(bucket);
        if (!pathStyle) {
            JdbcSecurityValidator.validateHost(this.bucket + "." + endpoint.getHost(), allowPrivateNetworks);
        }
        this.region = (region == null || region.isBlank()) ? "us-east-1" : region.trim();
        this.pathStyle = pathStyle;
        this.credentials = Objects.requireNonNull(credentials, "credentials must not be null");
        this.http = Objects.requireNonNull(http, "http must not be null");
        this.maxRetries = Math.max(0, maxRetries);
        this.retryBaseDelay = retryBaseDelay != null ? retryBaseDelay : DEFAULT_RETRY_BASE_DELAY;
    }

    public String bucket() {
        return bucket;
    }

    public URI endpoint() {
        return endpoint;
    }

    public String createMultipartUpload(String key, String contentType) throws IOException {
        URI uri = buildObjectUri(key, "uploads");
        Map<String, String> headers = (contentType == null || contentType.isBlank())
                ? Map.of()
                : Map.of("Content-Type", contentType);
        HttpResponse<String> resp = sendWithRetries("POST", uri, EMPTY_SHA256, headers,
                HttpRequest.BodyPublishers::noBody, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            throw new IOException("S3 CreateMultipartUpload failed for key '" + key
                    + "' (HTTP " + resp.statusCode() + ")");
        }
        return S3XmlHelper.parseInitiateMultipartUploadId(resp.body());
    }

    public String uploadPart(
            String key,
            String uploadId,
            int partNumber,
            byte[] data,
            int offset,
            int length
    ) throws IOException {
        Objects.requireNonNull(data, "data must not be null");
        Objects.checkFromIndexSize(offset, length, data.length);
        if (partNumber < 1 || partNumber > 10_000) {
            throw new IllegalArgumentException("S3 partNumber must be between 1 and 10000: " + partNumber);
        }
        if (uploadId == null || uploadId.isBlank()) {
            throw new IllegalArgumentException("uploadId must not be blank.");
        }
        String query = "partNumber=" + partNumber + "&uploadId=" + AwsSigV4Signer.uriEncode(uploadId);
        URI uri = buildObjectUri(key, query);
        String sha256 = AwsSigV4Signer.sha256Hex(data, offset, length);
        HttpResponse<String> resp = sendWithRetries("PUT", uri, sha256, Map.of(),
                () -> HttpRequest.BodyPublishers.ofByteArray(data, offset, length),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            throw new IOException("S3 UploadPart " + partNumber + " failed for key '" + key
                    + "' (HTTP " + resp.statusCode() + ")");
        }
        String etag = resp.headers().firstValue("etag")
                .or(() -> resp.headers().firstValue("ETag"))
                .orElse(null);
        if (etag == null || etag.isBlank()) {
            throw new IOException("S3 UploadPart " + partNumber + " response missing ETag for key '" + key + "'");
        }
        return etag.trim();
    }

    public void completeMultipartUpload(
            String key,
            String uploadId,
            List<S3XmlHelper.CompletedPart> parts
    ) throws IOException {
        String xml = S3XmlHelper.buildCompleteMultipartUploadXml(parts);
        byte[] body = xml.getBytes(StandardCharsets.UTF_8);
        URI uri = buildObjectUri(key, "uploadId=" + AwsSigV4Signer.uriEncode(uploadId));
        String sha256 = AwsSigV4Signer.sha256Hex(body);
        HttpResponse<String> resp = sendWithRetries("POST", uri, sha256,
                Map.of("Content-Type", "application/xml"),
                () -> HttpRequest.BodyPublishers.ofByteArray(body),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            throw new IOException("S3 CompleteMultipartUpload failed for key '" + key
                    + "' (HTTP " + resp.statusCode() + ")");
        }
        String xmlError = S3XmlHelper.parseFirstErrorMessage(resp.body());
        if (xmlError != null) {
            throw new IOException("S3 CompleteMultipartUpload error for key '" + key + "': " + xmlError);
        }
    }

    public void abortMultipartUpload(String key, String uploadId) throws IOException {
        if (uploadId == null || uploadId.isBlank()) {
            return;
        }
        URI uri = buildObjectUri(key, "uploadId=" + AwsSigV4Signer.uriEncode(uploadId));
        HttpResponse<Void> resp = sendWithRetries("DELETE", uri, EMPTY_SHA256, Map.of(),
                HttpRequest.BodyPublishers::noBody, HttpResponse.BodyHandlers.discarding());
        if (resp.statusCode() != 204 && resp.statusCode() != 200 && resp.statusCode() != 404) {
            throw new IOException("S3 AbortMultipartUpload failed for key '" + key
                    + "' (HTTP " + resp.statusCode() + ")");
        }
    }

    public void putObject(String key, byte[] data, int offset, int length, String contentType) throws IOException {
        Objects.requireNonNull(data, "data must not be null");
        Objects.checkFromIndexSize(offset, length, data.length);
        URI uri = buildObjectUri(key, null);
        String sha256 = length == 0 ? EMPTY_SHA256 : AwsSigV4Signer.sha256Hex(data, offset, length);
        Map<String, String> headers = (contentType == null || contentType.isBlank())
                ? Map.of()
                : Map.of("Content-Type", contentType);
        HttpResponse<String> resp = sendWithRetries("PUT", uri, sha256, headers,
                () -> length == 0
                        ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofByteArray(data, offset, length),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            throw new IOException("S3 PUT failed for key '" + key + "' (HTTP " + resp.statusCode() + ")");
        }
    }

    public void putObject(String key, Path file, String contentType) throws IOException {
        Objects.requireNonNull(file, "file must not be null");
        URI uri = buildObjectUri(key, null);
        String sha256 = sha256HexFile(file);
        Map<String, String> headers = (contentType == null || contentType.isBlank())
                ? Map.of()
                : Map.of("Content-Type", contentType);
        HttpResponse<String> resp = sendWithRetries("PUT", uri, sha256, headers,
                () -> HttpRequest.BodyPublishers.ofFile(file),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            throw new IOException("S3 PUT failed for key '" + key + "' (HTTP " + resp.statusCode() + ")");
        }
    }

    public void uploadFileMultipart(String key, Path file, String contentType, int partSizeBytes) throws IOException {
        int effectivePartSize = Math.max(MIN_PART_SIZE_BYTES, partSizeBytes);
        String uploadId = createMultipartUpload(key, contentType);
        List<S3XmlHelper.CompletedPart> completedParts = new ArrayList<>();
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.READ)) {
            byte[] buf = new byte[effectivePartSize];
            int partNumber = 1;
            while (true) {
                int filled = readFullyChunk(channel, buf);
                if (filled <= 0) {
                    break;
                }
                String etag = uploadPart(key, uploadId, partNumber, buf, 0, filled);
                completedParts.add(new S3XmlHelper.CompletedPart(partNumber, etag));
                partNumber++;
            }
            if (completedParts.isEmpty()) {
                abortQuietly(key, uploadId);
                putObject(key, new byte[0], 0, 0, contentType);
                return;
            }
            completeMultipartUpload(key, uploadId, completedParts);
        } catch (IOException | RuntimeException e) {
            abortQuietly(key, uploadId);
            throw e;
        }
    }

    public HttpResponse<Void> headBucket() throws IOException {
        return sendWithRetries("HEAD", buildBucketUri(null), EMPTY_SHA256, Map.of(),
                HttpRequest.BodyPublishers::noBody, HttpResponse.BodyHandlers.discarding());
    }

    public HttpResponse<Void> headObject(String key) throws IOException {
        return sendWithRetries("HEAD", buildObjectUri(key, null), EMPTY_SHA256, Map.of(),
                HttpRequest.BodyPublishers::noBody, HttpResponse.BodyHandlers.discarding());
    }

    public HttpResponse<InputStream> getObject(String key, Map<String, String> extraHeaders) throws IOException {
        return sendWithRetries("GET", buildObjectUri(key, null), EMPTY_SHA256, extraHeaders,
                HttpRequest.BodyPublishers::noBody, HttpResponse.BodyHandlers.ofInputStream());
    }

    public List<S3XmlHelper.S3ObjectSummary> listObjectsV2(String keyPrefix) throws IOException {
        List<S3XmlHelper.S3ObjectSummary> all = new ArrayList<>();
        String continuationToken = null;
        while (true) {
            StringBuilder q = new StringBuilder("list-type=2&prefix=")
                    .append(AwsSigV4Signer.uriEncode(keyPrefix == null ? "" : keyPrefix));
            if (continuationToken != null && !continuationToken.isEmpty()) {
                q.append("&continuation-token=").append(AwsSigV4Signer.uriEncode(continuationToken));
            }
            HttpResponse<String> resp = sendWithRetries("GET", buildBucketUri(q.toString()), EMPTY_SHA256, Map.of(),
                    HttpRequest.BodyPublishers::noBody, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() == 404) {
                return List.of();
            }
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                throw new IOException("S3 ListObjectsV2 failed for prefix '" + keyPrefix
                        + "' (HTTP " + resp.statusCode() + ")");
            }
            S3XmlHelper.ListObjectsResult page = S3XmlHelper.parseListObjectsV2(resp.body());
            all.addAll(page.objects());
            if (!page.truncated() || page.nextContinuationToken() == null || page.nextContinuationToken().isBlank()) {
                break;
            }
            continuationToken = page.nextContinuationToken();
        }
        return List.copyOf(all);
    }

    public void deleteObject(String key) throws IOException {
        HttpResponse<Void> resp = sendWithRetries("DELETE", buildObjectUri(key, null), EMPTY_SHA256, Map.of(),
                HttpRequest.BodyPublishers::noBody, HttpResponse.BodyHandlers.discarding());
        if (resp.statusCode() != 204 && resp.statusCode() != 200 && resp.statusCode() != 404) {
            throw new IOException("S3 DELETE failed for key '" + key + "' (HTTP " + resp.statusCode() + ")");
        }
    }

    public void deleteObjects(List<String> keys) throws IOException {
        if (keys == null || keys.isEmpty()) {
            return;
        }
        for (int start = 0; start < keys.size(); start += MAX_DELETE_BATCH_SIZE) {
            List<String> batch = keys.subList(start, Math.min(keys.size(), start + MAX_DELETE_BATCH_SIZE));
            byte[] xmlBytes = S3XmlHelper.buildDeleteObjectsXml(batch).getBytes(StandardCharsets.UTF_8);
            String sha256Hex = AwsSigV4Signer.sha256Hex(xmlBytes);
            String sha256B64 = sha256Base64(xmlBytes);
            Map<String, String> headers = new LinkedHashMap<>();
            headers.put("Content-Type", "application/xml");
            headers.put("x-amz-checksum-sha256", sha256B64);

            HttpResponse<String> resp = sendWithRetries("POST", buildBucketUri("delete"), sha256Hex, headers,
                    () -> HttpRequest.BodyPublishers.ofByteArray(xmlBytes),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() == 405 || resp.statusCode() == 501) {
                for (String key : batch) {
                    deleteObject(key);
                }
                continue;
            }
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                throw new IOException("S3 DeleteObjects failed (HTTP " + resp.statusCode() + ")");
            }
            String xmlError = S3XmlHelper.parseFirstErrorMessage(resp.body());
            if (xmlError != null) {
                throw new IOException("S3 DeleteObjects error: " + xmlError);
            }
        }
    }

    public DeletedObjectsResult deleteObjectsByPrefix(String keyPrefix) throws IOException {
        List<S3XmlHelper.S3ObjectSummary> objects = listObjectsV2(keyPrefix);
        if (objects.isEmpty()) {
            return new DeletedObjectsResult(0L, 0L);
        }
        long bytesReclaimed = 0L;
        List<String> keys = new ArrayList<>(objects.size());
        for (S3XmlHelper.S3ObjectSummary obj : objects) {
            keys.add(obj.key());
            bytesReclaimed += Math.max(0L, obj.sizeBytes());
        }
        deleteObjects(keys);
        return new DeletedObjectsResult(keys.size(), bytesReclaimed);
    }

    private <T> HttpResponse<T> sendWithRetries(
            String method,
            URI uri,
            String payloadSha256Hex,
            Map<String, String> extraHeaders,
            BodyPublisherFactory bodyFactory,
            HttpResponse.BodyHandler<T> handler
    ) throws IOException {
        IOException lastIo = null;
        for (int attempt = 0; attempt <= maxRetries; attempt++) {
            Map<String, String> signed = AwsSigV4Signer.sign(
                    method, uri, region, "s3", credentials, payloadSha256Hex, extraHeaders);
            HttpRequest.Builder req = HttpRequest.newBuilder(uri).timeout(REQUEST_TIMEOUT);
            signed.forEach(req::header);
            req.method(method, bodyFactory.create());
            try {
                HttpResponse<T> resp = http.send(req.build(), handler);
                if (!isRetryableStatus(resp.statusCode()) || attempt == maxRetries) {
                    return resp;
                }
                closeIfStream(resp.body());
            } catch (IOException e) {
                lastIo = e;
                if (attempt == maxRetries) {
                    throw e;
                }
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted during S3 " + method + " " + uri, ie);
            }
            sleepBackoff(attempt);
        }
        throw lastIo != null ? lastIo : new IOException("S3 request failed after retries: " + method + " " + uri);
    }

    private void sleepBackoff(int attempt) throws IOException {
        long delayMs = retryBaseDelay.toMillis() * (1L << Math.min(attempt, 6));
        if (delayMs <= 0L) {
            return;
        }
        try {
            Thread.sleep(delayMs);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted during S3 retry backoff", ie);
        }
    }

    private static boolean isRetryableStatus(int status) {
        return status == 429 || status == 500 || status == 502 || status == 503 || status == 504;
    }

    private static void closeIfStream(Object body) {
        if (body instanceof InputStream in) {
            try {
                in.close();
            } catch (IOException ignored) {
            }
        }
    }

    private void abortQuietly(String key, String uploadId) {
        try {
            abortMultipartUpload(key, uploadId);
        } catch (IOException ignored) {
        }
    }

    private URI buildBucketUri(String rawQuery) {
        String base = pathStyle
                ? trimTrailingSlash(endpoint.toString()) + "/" + AwsSigV4Signer.uriEncode(bucket)
                : endpoint.getScheme() + "://" + bucket + "." + endpoint.getAuthority();
        return URI.create(rawQuery == null || rawQuery.isBlank() ? base + "/" : base + "/?" + rawQuery);
    }

    private URI buildObjectUri(String key, String rawQuery) {
        String encodedKey = encodeKeyPath(key);
        String base = pathStyle
                ? trimTrailingSlash(endpoint.toString()) + "/" + AwsSigV4Signer.uriEncode(bucket) + "/" + encodedKey
                : endpoint.getScheme() + "://" + bucket + "." + endpoint.getAuthority() + "/" + encodedKey;
        return URI.create(rawQuery == null || rawQuery.isBlank() ? base : base + "?" + rawQuery);
    }

    private static String encodeKeyPath(String key) {
        if (key == null || key.isBlank()) {
            throw new IllegalArgumentException("S3 object key must not be blank.");
        }
        String clean = key;
        while (clean.startsWith("/")) {
            clean = clean.substring(1);
        }
        String[] parts = clean.split("/", -1);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < parts.length; i++) {
            if (i > 0) sb.append('/');
            sb.append(AwsSigV4Signer.uriEncode(parts[i]));
        }
        return sb.toString();
    }

    private static String validateBucketName(String rawBucket) {
        if (rawBucket == null || rawBucket.isBlank()) {
            throw new IllegalArgumentException("S3 bucket must not be blank.");
        }
        String trimmed = rawBucket.trim();
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (c <= 0x20 || c == 0x7F || Character.isWhitespace(c)
                    || c == '@' || c == '/' || c == '\\' || c == '?' || c == '#' || c == ':') {
                throw new IllegalArgumentException("Invalid S3 bucket name: contains disallowed character.");
            }
        }
        return trimmed;
    }

    private static String trimTrailingSlash(String s) {
        return s.endsWith("/") ? s.substring(0, s.length() - 1) : s;
    }

    private static int readFullyChunk(FileChannel channel, byte[] target) throws IOException {
        ByteBuffer bb = ByteBuffer.wrap(target);
        while (bb.hasRemaining()) {
            int n = channel.read(bb);
            if (n < 0) {
                break;
            }
        }
        return bb.position();
    }

    private static String sha256HexFile(Path file) throws IOException {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            ByteBuffer buf = ByteBuffer.allocate(64 * 1024);
            try (FileChannel channel = FileChannel.open(file, StandardOpenOption.READ)) {
                while (channel.read(buf) >= 0) {
                    buf.flip();
                    md.update(buf);
                    buf.clear();
                }
            }
            byte[] digest = md.digest();
            char[] hexChars = "0123456789abcdef".toCharArray();
            char[] out = new char[digest.length * 2];
            for (int i = 0; i < digest.length; i++) {
                int b = digest[i] & 0xFF;
                out[i * 2] = hexChars[b >>> 4];
                out[i * 2 + 1] = hexChars[b & 0x0F];
            }
            return new String(out);
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static String sha256Base64(byte[] bytes) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
            return Base64.getEncoder().encodeToString(digest);
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
