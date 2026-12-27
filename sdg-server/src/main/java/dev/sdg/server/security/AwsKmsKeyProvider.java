package dev.sdg.server.security;

import dev.sdg.core.security.AwsSigV4Signer;
import dev.sdg.core.security.JdbcSecurityValidator;
import dev.sdg.core.security.KeyProvider;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigInteger;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.interfaces.ECPublicKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.ECPoint;
import java.security.spec.X509EncodedKeySpec;
import java.time.Duration;
import java.util.*;

/**
 * AWS KMS {@link KeyProvider} backed by pure JDK {@link HttpClient} + {@link AwsSigV4Signer}
 * (service {@code kms}) and Jackson 3.
 *
 * <p>Uses separate CMKs for asymmetric attestation signing ({@code signingKeyId}: e.g.
 * {@code ECC_NIST_P256} / {@code ES256}) and symmetric envelope data-key operations
 * ({@code dataKeyId}: {@code SYMMETRIC_DEFAULT} for {@code GenerateDataKey} and {@code Decrypt}
 * with {@code EncryptionContext}).</p>
 */
public final class AwsKmsKeyProvider implements KeyProvider {

    private static final String KMS_SERVICE = "kms";
    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private record SigningKeyDescriptor(String kid, String jwaAlg, String kmsSigningAlg, PublicJwk jwk) {}

    private final URI endpoint;
    private final String region;
    private final AwsSigV4Signer.Credentials credentials;
    private final String signingKeyId;
    private final String dataKeyId;
    private final HttpClient http;
    private final Object initLock = new Object();
    private volatile SigningKeyDescriptor cachedSigningKey;

    public AwsKmsKeyProvider(
            String region,
            AwsSigV4Signer.Credentials credentials,
            String signingKeyId,
            String dataKeyId,
            String endpointOverride,
            boolean allowPrivateNetworks
    ) {
        this(region, credentials, signingKeyId, dataKeyId, endpointOverride, allowPrivateNetworks,
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(8)).build());
    }

    public AwsKmsKeyProvider(
            String region,
            AwsSigV4Signer.Credentials credentials,
            String signingKeyId,
            String dataKeyId,
            String endpointOverride,
            boolean allowPrivateNetworks,
            HttpClient http
    ) {
        this.region = (region == null || region.isBlank()) ? "us-east-1" : region.trim();
        this.credentials = Objects.requireNonNull(credentials, "AWS credentials must not be null");
        if (credentials.accessKey().isBlank() || credentials.secretKey().isBlank()) {
            throw new IllegalArgumentException("AWS KMS accessKey and secretKey must not be blank.");
        }
        this.signingKeyId = signingKeyId == null ? "" : signingKeyId.trim();
        this.dataKeyId = dataKeyId == null ? "" : dataKeyId.trim();
        if (this.signingKeyId.isBlank() && this.dataKeyId.isBlank()) {
            throw new IllegalArgumentException("At least one of signingKeyId or dataKeyId must be configured.");
        }
        if (endpointOverride != null && !endpointOverride.isBlank()) {
            String raw = endpointOverride.trim();
            while (raw.endsWith("/")) raw = raw.substring(0, raw.length() - 1);
            URI uri = URI.create(raw + "/");
            String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
            if ((!"http".equals(scheme) && !"https".equals(scheme)) || uri.getHost() == null) {
                throw new IllegalArgumentException("AWS KMS endpointOverride must be a valid http/https URL.");
            }
            JdbcSecurityValidator.validateHost(uri.getHost(), allowPrivateNetworks);
            this.endpoint = uri;
        } else {
            this.endpoint = URI.create("https://kms." + this.region + ".amazonaws.com/");
        }
        this.http = Objects.requireNonNull(http, "http must not be null");
    }

    @Override
    public SigningKey activeSigningKey(String scope) {
        SigningKeyDescriptor desc = signingKeyDescriptor();
        return new SigningKey(desc.kid(), desc.jwaAlg(), desc.jwk());
    }

    @Override
    public List<PublicJwk> verificationKeys() {
        return List.of(signingKeyDescriptor().jwk());
    }

    @Override
    public byte[] sign(String kid, byte[] canonicalBytes) {
        if (kid == null || kid.isBlank()) {
            throw new IllegalArgumentException("Signing key id (kid) must not be null or blank.");
        }
        Objects.requireNonNull(canonicalBytes, "canonicalBytes must not be null");
        SigningKeyDescriptor desc = signingKeyDescriptor();
        if (!kid.equals(desc.kid()) && !kid.equals(signingKeyId)) {
            throw new IllegalArgumentException("Unknown AWS KMS signing key id: " + kid);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("KeyId", signingKeyId);
        body.put("Message", Base64.getEncoder().encodeToString(canonicalBytes));
        body.put("MessageType", "RAW");
        body.put("SigningAlgorithm", desc.kmsSigningAlg());

        JsonNode resp = callKms("TrentService.Sign", body);
        String sigB64 = resp.path("Signature").asText("");
        if (sigB64.isBlank()) {
            throw new IllegalStateException("AWS KMS Sign response missing Signature.");
        }
        byte[] kmsSig = Base64.getDecoder().decode(sigB64);
        if ("ES256".equals(desc.jwaAlg()) && kmsSig.length != 64) {
            return derToP1363(kmsSig);
        }
        return kmsSig;
    }

    @Override
    public boolean verify(String kid, byte[] canonicalBytes, byte[] signature) {
        if (kid == null || kid.isBlank() || canonicalBytes == null || signature == null || signature.length == 0) {
            return false;
        }
        SigningKeyDescriptor desc = signingKeyDescriptor();
        if (!kid.equals(desc.kid()) && !kid.equals(signingKeyId)) {
            return false;
        }
        byte[] kmsSig = ("ES256".equals(desc.jwaAlg()) && signature.length == 64)
                ? p1363ToDer(signature)
                : signature;
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("KeyId", signingKeyId);
        body.put("Message", Base64.getEncoder().encodeToString(canonicalBytes));
        body.put("MessageType", "RAW");
        body.put("SigningAlgorithm", desc.kmsSigningAlg());
        body.put("Signature", Base64.getEncoder().encodeToString(kmsSig));

        try {
            JsonNode resp = callKms("TrentService.Verify", body);
            return resp.path("SignatureValid").asBoolean(false);
        } catch (KmsClientException ex) {
            if (ex.statusCode() == 400 && ex.responseBody().contains("KMSInvalidSignatureException")) {
                return false;
            }
            throw ex;
        }
    }

    @Override
    public WrappedDek issueDataKey(String scope, byte[] aad) {
        requireDataKeyId();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("KeyId", dataKeyId);
        body.put("KeySpec", "AES_256");
        Map<String, String> ctx = buildEncryptionContext(aad);
        if (!ctx.isEmpty()) {
            body.put("EncryptionContext", ctx);
        }
        JsonNode resp = callKms("TrentService.GenerateDataKey", body);
        String ciphertextB64 = resp.path("CiphertextBlob").asText("");
        String plaintextB64 = resp.path("Plaintext").asText("");
        if (ciphertextB64.isBlank() || plaintextB64.isBlank()) {
            throw new IllegalStateException("AWS KMS GenerateDataKey response missing CiphertextBlob or Plaintext.");
        }
        String resolvedKid = resp.path("KeyId").asText(dataKeyId);
        return new WrappedDek(
                resolvedKid,
                "AES-256-GCM",
                Base64.getDecoder().decode(ciphertextB64),
                Base64.getDecoder().decode(plaintextB64)
        );
    }

    @Override
    public byte[] unwrapDataKey(String kid, byte[] encryptedDek, byte[] aad) {
        requireDataKeyId();
        if (encryptedDek == null || encryptedDek.length == 0) {
            throw new IllegalArgumentException("encryptedDek must not be null or empty.");
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("KeyId", (kid != null && !kid.isBlank()) ? kid : dataKeyId);
        body.put("CiphertextBlob", Base64.getEncoder().encodeToString(encryptedDek));
        Map<String, String> ctx = buildEncryptionContext(aad);
        if (!ctx.isEmpty()) {
            body.put("EncryptionContext", ctx);
        }
        JsonNode resp = callKms("TrentService.Decrypt", body);
        String plaintextB64 = resp.path("Plaintext").asText("");
        if (plaintextB64.isBlank()) {
            throw new IllegalStateException("AWS KMS Decrypt response missing Plaintext.");
        }
        return Base64.getDecoder().decode(plaintextB64);
    }

    private void requireDataKeyId() {
        if (dataKeyId.isBlank()) {
            throw new IllegalStateException(
                    "AWS KMS symmetric dataKeyId must be configured for issueDataKey/unwrapDataKey.");
        }
    }

    private SigningKeyDescriptor signingKeyDescriptor() {
        SigningKeyDescriptor existing = cachedSigningKey;
        if (existing != null) {
            return existing;
        }
        synchronized (initLock) {
            if (cachedSigningKey != null) {
                return cachedSigningKey;
            }
            if (signingKeyId.isBlank()) {
                throw new IllegalStateException("AWS KMS asymmetric signingKeyId must be configured for signing operations.");
            }
            JsonNode resp = callKms("TrentService.GetPublicKey", Map.of("KeyId", signingKeyId));
            String spkiB64 = resp.path("PublicKey").asText("");
            if (spkiB64.isBlank()) {
                throw new IllegalStateException("AWS KMS GetPublicKey response missing PublicKey.");
            }
            String keySpec = resp.path("KeySpec").asText("ECC_NIST_P256").trim();
            byte[] spki = Base64.getDecoder().decode(spkiB64);
            SigningKeyDescriptor loaded = decodeSigningKey(keySpec, spki);
            cachedSigningKey = loaded;
            return loaded;
        }
    }

    private JsonNode callKms(String target, Map<String, Object> body) {
        byte[] payload = MAPPER.writeValueAsBytes(body);
        Map<String, String> headers = AwsSigV4Signer.signHeaders(
                "POST",
                endpoint,
                region,
                KMS_SERVICE,
                credentials,
                payload,
                Map.of(
                        "Content-Type", "application/x-amz-json-1.1",
                        "X-Amz-Target", target
                )
        );
        HttpRequest.Builder req = HttpRequest.newBuilder(endpoint)
                .timeout(TIMEOUT)
                .POST(HttpRequest.BodyPublishers.ofByteArray(payload));
        headers.forEach(req::header);
        try {
            HttpResponse<String> resp = http.send(req.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                throw new KmsClientException(
                        "AWS KMS " + target + " failed with HTTP " + resp.statusCode(),
                        resp.statusCode(),
                        resp.body() == null ? "" : resp.body());
            }
            return MAPPER.readTree(resp.body());
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted during AWS KMS " + target);
        } catch (IOException e) {
            throw new IllegalStateException("AWS KMS I/O error on " + target + ": " + e.getMessage());
        }
    }

    private static Map<String, String> buildEncryptionContext(byte[] aad) {
        if (aad == null || aad.length == 0) {
            return Map.of();
        }
        return Map.of("sdg_aad", Base64.getEncoder().encodeToString(aad));
    }

    private static SigningKeyDescriptor decodeSigningKey(String keySpec, byte[] spki) {
        try {
            if (keySpec.startsWith("ECC_NIST_P256")) {
                ECPublicKey ecPub = (ECPublicKey) KeyFactory.getInstance("EC").generatePublic(new X509EncodedKeySpec(spki));
                ECPoint w = ecPub.getW();
                String x = Base64.getUrlEncoder().withoutPadding().encodeToString(toUnsigned32(w.getAffineX()));
                String y = Base64.getUrlEncoder().withoutPadding().encodeToString(toUnsigned32(w.getAffineY()));
                String canonical = "{\"crv\":\"P-256\",\"kty\":\"EC\",\"x\":\"" + x + "\",\"y\":\"" + y + "\"}";
                String kid = Base64.getUrlEncoder().withoutPadding().encodeToString(
                        MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.UTF_8)));
                PublicJwk jwk = new PublicJwk("EC", "P-256", kid, "sig", "ES256", x, y, STATUS_ACTIVE);
                return new SigningKeyDescriptor(kid, "ES256", "ECDSA_SHA_256", jwk);
            }
            if (keySpec.startsWith("RSA_")) {
                RSAPublicKey rsaPub = (RSAPublicKey) KeyFactory.getInstance("RSA").generatePublic(new X509EncodedKeySpec(spki));
                String n = Base64.getUrlEncoder().withoutPadding().encodeToString(toUnsignedBytes(rsaPub.getModulus()));
                String e = Base64.getUrlEncoder().withoutPadding().encodeToString(toUnsignedBytes(rsaPub.getPublicExponent()));
                String canonical = "{\"e\":\"" + e + "\",\"kty\":\"RSA\",\"n\":\"" + n + "\"}";
                String kid = Base64.getUrlEncoder().withoutPadding().encodeToString(
                        MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.UTF_8)));
                PublicJwk jwk = new PublicJwk("RSA", null, kid, "sig", "PS256", n, e, STATUS_ACTIVE);
                return new SigningKeyDescriptor(kid, "PS256", "RSASSA_PSS_SHA_256", jwk);
            }
            throw new IllegalArgumentException("Unsupported AWS KMS signing KeySpec: " + keySpec);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Failed to decode AWS KMS public key for KeySpec=" + keySpec, e);
        }
    }

    private static byte[] toUnsignedBytes(BigInteger value) {
        byte[] raw = value.toByteArray();
        if (raw.length > 1 && raw[0] == 0) {
            return Arrays.copyOfRange(raw, 1, raw.length);
        }
        return raw;
    }

    private static byte[] toUnsigned32(BigInteger coord) {
        byte[] raw = coord.toByteArray();
        if (raw.length == 32) return raw;
        byte[] out = new byte[32];
        if (raw.length > 32) {
            System.arraycopy(raw, raw.length - 32, out, 0, 32);
        } else {
            System.arraycopy(raw, 0, out, 32 - raw.length, raw.length);
        }
        return out;
    }

    static byte[] derToP1363(byte[] der) {
        if (der.length < 8 || der[0] != 0x30) {
            throw new IllegalStateException("Invalid DER ECDSA signature.");
        }
        int offset = (der[1] & 0x80) == 0 ? 2 : 2 + (der[1] & 0x7F);
        if (der[offset] != 0x02) throw new IllegalStateException("Invalid DER ECDSA r integer.");
        int rLen = der[offset + 1] & 0xFF;
        int rStart = offset + 2;
        int sTag = rStart + rLen;
        if (sTag + 2 >= der.length || der[sTag] != 0x02) throw new IllegalStateException("Invalid DER ECDSA s integer.");
        int sLen = der[sTag + 1] & 0xFF;
        int sStart = sTag + 2;
        byte[] out = new byte[64];
        copyUnsignedFixed32(der, rStart, rLen, out, 0);
        copyUnsignedFixed32(der, sStart, sLen, out, 32);
        return out;
    }

    static byte[] p1363ToDer(byte[] p1363) {
        if (p1363.length != 64) {
            throw new IllegalArgumentException("Expected 64-byte P1363 ES256 signature.");
        }
        byte[] r = new BigInteger(1, Arrays.copyOfRange(p1363, 0, 32)).toByteArray();
        byte[] s = new BigInteger(1, Arrays.copyOfRange(p1363, 32, 64)).toByteArray();
        int seqLen = 2 + r.length + 2 + s.length;
        ByteArrayOutputStream out = new ByteArrayOutputStream(2 + seqLen);
        out.write(0x30);
        out.write(seqLen);
        out.write(0x02);
        out.write(r.length);
        out.write(r, 0, r.length);
        out.write(0x02);
        out.write(s.length);
        out.write(s, 0, s.length);
        return out.toByteArray();
    }

    private static void copyUnsignedFixed32(byte[] src, int srcOff, int len, byte[] dst, int dstOff) {
        int sOff = srcOff;
        int sLen = len;
        while (sLen > 32 && sOff < src.length && src[sOff] == 0) {
            sOff++;
            sLen--;
        }
        if (sLen > 32) {
            throw new IllegalStateException("ECDSA signature component exceeds 32 bytes.");
        }
        System.arraycopy(src, sOff, dst, dstOff + (32 - sLen), sLen);
    }

    private static final class KmsClientException extends IllegalStateException {
        private final int statusCode;
        private final String responseBody;

        KmsClientException(String message, int statusCode, String responseBody) {
            super(message);
            this.statusCode = statusCode;
            this.responseBody = responseBody;
        }

        int statusCode() { return statusCode; }
        String responseBody() { return responseBody; }
    }
}
