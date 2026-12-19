package dev.sdg.core.security;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.*;

/**
 * Pure-Java, zero-dependency AWS Signature Version 4 ({@code AWS4-HMAC-SHA256}) request signer.
 *
 * <p>Shared by S3-compatible object storage ({@code S3ArtifactStore}: AWS S3, MinIO, Cloudflare R2,
 * GCS S3-compat, Ceph) and AWS Secrets Manager ({@code SecretReferenceResolver}), keeping runtime
 * footprint small and 100% GraalVM native-image friendly.</p>
 */
public final class AwsSigV4Signer {

    private static final DateTimeFormatter AMZ_DATE_FMT =
            DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);
    private static final DateTimeFormatter DATE_STAMP_FMT =
            DateTimeFormatter.ofPattern("yyyyMMdd").withZone(ZoneOffset.UTC);

    public record Credentials(String accessKey, String secretKey, String sessionToken) {
        public Credentials {
            accessKey = accessKey == null ? "" : accessKey.trim();
            secretKey = secretKey == null ? "" : secretKey.trim();
            sessionToken = (sessionToken == null || sessionToken.isBlank()) ? null : sessionToken.trim();
        }
    }

    private AwsSigV4Signer() {}

    /**
     * Computes SigV4 headers ({@code Host}, {@code x-amz-date}, {@code x-amz-content-sha256},
     * optional {@code x-amz-security-token}, and {@code Authorization}) merged with {@code extraHeaders}.
     */
    public static Map<String, String> signHeaders(
            String method,
            URI uri,
            String region,
            String service,
            Credentials credentials,
            byte[] payload,
            Map<String, String> extraHeaders
    ) {
        return signHeaders(method, uri, region, service, credentials, payload, extraHeaders, Clock.systemUTC());
    }

    public static Map<String, String> signHeaders(
            String method,
            URI uri,
            String region,
            String service,
            Credentials credentials,
            byte[] payload,
            Map<String, String> extraHeaders,
            Clock clock
    ) {
        Objects.requireNonNull(method, "HTTP method required");
        Objects.requireNonNull(uri, "URI required");
        Objects.requireNonNull(credentials, "AWS credentials required");
        if (credentials.accessKey().isBlank() || credentials.secretKey().isBlank()) {
            throw new IllegalStateException("AWS accessKey and secretKey must be configured for SigV4 signing.");
        }

        Instant now = clock.instant();
        String amzDate = AMZ_DATE_FMT.format(now);
        String dateStamp = DATE_STAMP_FMT.format(now);
        String effRegion = (region == null || region.isBlank()) ? "us-east-1" : region.trim();
        String effService = (service == null || service.isBlank()) ? "s3" : service.trim();
        byte[] body = payload == null ? new byte[0] : payload;
        String payloadHash = sha256Hex(body);

        String hostHeader = formatHost(uri);

        // Lower-case sorted map for canonical headers
        TreeMap<String, String> canonicalMap = new TreeMap<>();
        canonicalMap.put("host", hostHeader);
        canonicalMap.put("x-amz-content-sha256", payloadHash);
        canonicalMap.put("x-amz-date", amzDate);
        if (credentials.sessionToken() != null) {
            canonicalMap.put("x-amz-security-token", credentials.sessionToken());
        }
        if (extraHeaders != null) {
            for (Map.Entry<String, String> e : extraHeaders.entrySet()) {
                if (e.getKey() != null && e.getValue() != null) {
                    canonicalMap.put(e.getKey().trim().toLowerCase(Locale.ROOT), normalizeWhitespace(e.getValue()));
                }
            }
        }

        StringBuilder canonicalHeaders = new StringBuilder();
        StringBuilder signedHeaders = new StringBuilder();
        boolean first = true;
        for (Map.Entry<String, String> e : canonicalMap.entrySet()) {
            canonicalHeaders.append(e.getKey()).append(':').append(e.getValue()).append('\n');
            if (!first) signedHeaders.append(';');
            signedHeaders.append(e.getKey());
            first = false;
        }

        String canonicalUri = encodePath(uri.getRawPath());
        String canonicalQuery = buildCanonicalQueryString(uri.getRawQuery());

        String canonicalRequest = method.toUpperCase(Locale.ROOT) + "\n"
                + canonicalUri + "\n"
                + canonicalQuery + "\n"
                + canonicalHeaders + "\n"
                + signedHeaders + "\n"
                + payloadHash;

        String credentialScope = dateStamp + "/" + effRegion + "/" + effService + "/aws4_request";
        String stringToSign = "AWS4-HMAC-SHA256\n"
                + amzDate + "\n"
                + credentialScope + "\n"
                + sha256Hex(canonicalRequest.getBytes(StandardCharsets.UTF_8));

        byte[] signingKey = deriveSigningKey(credentials.secretKey(), dateStamp, effRegion, effService);
        String signature = hex(hmacSha256(signingKey, stringToSign.getBytes(StandardCharsets.UTF_8)));

        String authorization = "AWS4-HMAC-SHA256 Credential="
                + credentials.accessKey() + "/" + credentialScope
                + ", SignedHeaders=" + signedHeaders
                + ", Signature=" + signature;

        // Return headers to set on HttpRequest (Java HttpClient manages Host automatically, so omit "host")
        Map<String, String> out = new LinkedHashMap<>();
        out.put("x-amz-date", amzDate);
        out.put("x-amz-content-sha256", payloadHash);
        if (credentials.sessionToken() != null) {
            out.put("x-amz-security-token", credentials.sessionToken());
        }
        if (extraHeaders != null) {
            for (Map.Entry<String, String> e : extraHeaders.entrySet()) {
                if (e.getKey() != null && e.getValue() != null
                        && !"host".equalsIgnoreCase(e.getKey().trim())) {
                    out.put(e.getKey().trim(), e.getValue().trim());
                }
            }
        }
        out.put("Authorization", authorization);
        return out;
    }

    public static String sha256Hex(byte[] data) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return hex(md.digest(data));
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    public static String uriEncode(String input) {
        if (input == null) return "";
        return URLEncoder.encode(input, StandardCharsets.UTF_8)
                .replace("+", "%20")
                .replace("*", "%2A")
                .replace("%7E", "~");
    }

    private static String encodePath(String rawPath) {
        if (rawPath == null || rawPath.isEmpty()) return "/";
        // Preserve already-encoded path segments while normalizing unencoded segments
        StringBuilder sb = new StringBuilder();
        String[] segments = rawPath.split("/", -1);
        for (int i = 0; i < segments.length; i++) {
            if (i > 0) sb.append('/');
            String seg = segments[i];
            if (!seg.isEmpty()) {
                // Decode then canonical-encode so spaces and special characters always match SigV4
                String decoded = java.net.URLDecoder.decode(seg.replace("+", "%2B"), StandardCharsets.UTF_8);
                sb.append(uriEncode(decoded));
            }
        }
        String result = sb.toString();
        return result.startsWith("/") ? result : "/" + result;
    }

    private static String buildCanonicalQueryString(String rawQuery) {
        if (rawQuery == null || rawQuery.isBlank()) return "";
        List<String[]> pairs = new ArrayList<>();
        for (String param : rawQuery.split("&")) {
            if (param.isEmpty()) continue;
            int eq = param.indexOf('=');
            String rawK = eq >= 0 ? param.substring(0, eq) : param;
            String rawV = eq >= 0 ? param.substring(eq + 1) : "";
            String k = uriEncode(java.net.URLDecoder.decode(rawK.replace("+", "%2B"), StandardCharsets.UTF_8));
            String v = uriEncode(java.net.URLDecoder.decode(rawV.replace("+", "%2B"), StandardCharsets.UTF_8));
            pairs.add(new String[]{k, v});
        }
        pairs.sort(Comparator.comparing((String[] a) -> a[0]).thenComparing(a -> a[1]));
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < pairs.size(); i++) {
            if (i > 0) sb.append('&');
            sb.append(pairs.get(i)[0]).append('=').append(pairs.get(i)[1]);
        }
        return sb.toString();
    }

    private static String formatHost(URI uri) {
        String host = uri.getHost().toLowerCase(Locale.ROOT);
        int port = uri.getPort();
        boolean defaultPort = port < 0
                || ("http".equalsIgnoreCase(uri.getScheme()) && port == 80)
                || ("https".equalsIgnoreCase(uri.getScheme()) && port == 443);
        return defaultPort ? host : host + ":" + port;
    }

    private static byte[] deriveSigningKey(String secretKey, String dateStamp, String region, String service) {
        byte[] kSecret = ("AWS4" + secretKey).getBytes(StandardCharsets.UTF_8);
        byte[] kDate = hmacSha256(kSecret, dateStamp.getBytes(StandardCharsets.UTF_8));
        byte[] kRegion = hmacSha256(kDate, region.getBytes(StandardCharsets.UTF_8));
        byte[] kService = hmacSha256(kRegion, service.getBytes(StandardCharsets.UTF_8));
        return hmacSha256(kService, "aws4_request".getBytes(StandardCharsets.UTF_8));
    }

    private static byte[] hmacSha256(byte[] key, byte[] data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(data);
        } catch (Exception e) {
            throw new IllegalStateException("HmacSHA256 unavailable", e);
        }
    }

    private static String normalizeWhitespace(String v) {
        return v.trim().replaceAll("\\s+", " ");
    }

    private static String hex(byte[] bytes) {
        char[] hexChars = "0123456789abcdef".toCharArray();
        char[] out = new char[bytes.length * 2];
        for (int i = 0; i < bytes.length; i++) {
            int b = bytes[i] & 0xFF;
            out[i * 2] = hexChars[b >>> 4];
            out[i * 2 + 1] = hexChars[b & 0x0F];
        }
        return new String(out);
    }
}
