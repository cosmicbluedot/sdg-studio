package dev.sdg.server.security;

import dev.sdg.core.security.JdbcSecurityValidator;
import dev.sdg.core.security.KeyProvider;
import dev.sdg.core.security.LocalEd25519KeyProvider;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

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
import java.security.spec.ECPoint;
import java.security.spec.X509EncodedKeySpec;
import java.time.Duration;
import java.util.*;

/**
 * HashiCorp Vault Transit {@link KeyProvider} using pure JDK {@link HttpClient} and Jackson 3.
 *
 * <p>Supports {@code ed25519} ({@code EdDSA}) and {@code ecdsa-p256} ({@code ES256}) asymmetric
 * signing/verification, multi-version JWKS export, and Transit envelope data-key issuance/decryption
 * ({@code datakey/plaintext} + {@code decrypt}) with SSRF host validation.</p>
 */
public final class VaultTransitKeyProvider implements KeyProvider {

    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private record KeyVersion(int version, PublicJwk jwk) {}

    private record RingSnapshot(
            String keyType,
            KeyVersion active,
            List<PublicJwk> jwks,
            Map<String, KeyVersion> byKid,
            Map<Integer, String> kidByVersion
    ) {}

    private final String vaultAddr;
    private final String vaultToken;
    private final String vaultNamespace;
    private final String transitMount;
    private final String keyName;
    private final HttpClient http;
    private final Object refreshLock = new Object();
    private volatile RingSnapshot cachedSnapshot;

    public VaultTransitKeyProvider(
            String vaultAddr,
            String vaultToken,
            String vaultNamespace,
            String transitMount,
            String keyName,
            boolean allowPrivateNetworks
    ) {
        this(vaultAddr, vaultToken, vaultNamespace, transitMount, keyName, allowPrivateNetworks,
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(8)).build());
    }

    public VaultTransitKeyProvider(
            String vaultAddr,
            String vaultToken,
            String vaultNamespace,
            String transitMount,
            String keyName,
            boolean allowPrivateNetworks,
            HttpClient http
    ) {
        if (vaultAddr == null || vaultAddr.isBlank()) {
            throw new IllegalArgumentException("Vault address must not be blank.");
        }
        String normalizedAddr = trimTrailingSlashes(vaultAddr.trim());
        URI uri = URI.create(normalizedAddr);
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if ((!"http".equals(scheme) && !"https".equals(scheme)) || uri.getHost() == null || uri.getHost().isBlank()) {
            throw new IllegalArgumentException("Vault address must be a valid http/https URL.");
        }
        JdbcSecurityValidator.validateHost(uri.getHost(), allowPrivateNetworks);
        if (vaultToken == null || vaultToken.isBlank()) {
            throw new IllegalArgumentException("Vault token must not be blank.");
        }
        if (keyName == null || keyName.isBlank() || !keyName.trim().matches("[A-Za-z0-9._-]+")) {
            throw new IllegalArgumentException("Vault Transit keyName is invalid.");
        }
        String mount = (transitMount == null || transitMount.isBlank())
                ? "transit" : transitMount.trim().replaceAll("^/+|/+$", "");
        if (!mount.matches("[A-Za-z0-9._/-]+") || mount.contains("..")) {
            throw new IllegalArgumentException("Vault Transit mount is invalid.");
        }
        this.vaultAddr = normalizedAddr;
        this.vaultToken = vaultToken.trim();
        this.vaultNamespace = vaultNamespace == null ? "" : vaultNamespace.trim();
        this.transitMount = mount;
        this.keyName = keyName.trim();
        this.http = Objects.requireNonNull(http, "http must not be null");
    }

    @Override
    public SigningKey activeSigningKey(String scope) {
        RingSnapshot snap = snapshot(false);
        KeyVersion active = snap.active();
        return new SigningKey(active.jwk().kid(), active.jwk().alg(), active.jwk());
    }

    @Override
    public List<PublicJwk> verificationKeys() {
        return snapshot(false).jwks();
    }

    @Override
    public byte[] sign(String kid, byte[] canonicalBytes) {
        if (kid == null || kid.isBlank()) {
            throw new IllegalArgumentException("Signing key id (kid) must not be null or blank.");
        }
        Objects.requireNonNull(canonicalBytes, "canonicalBytes must not be null");
        KeyVersion kv = resolveKeyVersion(kid);
        if (kv == null) {
            throw new IllegalArgumentException("Unknown Vault Transit signing key id: " + kid);
        }
        RingSnapshot snap = snapshot(false);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("input", Base64.getEncoder().encodeToString(canonicalBytes));
        if ("ES256".equals(kv.jwk().alg())) {
            body.put("marshaling_algorithm", "jws");
        }
        JsonNode data = postJson("/v1/" + transitMount + "/sign/" + keyName + "/" + kv.version(), body).path("data");
        String vaultSig = data.path("signature").asText("");
        if (vaultSig.isBlank()) {
            throw new IllegalStateException("Vault Transit sign response missing signature for key " + keyName);
        }
        return decodeVaultSignature(vaultSig, snap.keyType());
    }

    @Override
    public boolean verify(String kid, byte[] canonicalBytes, byte[] signature) {
        if (kid == null || kid.isBlank() || canonicalBytes == null || signature == null || signature.length == 0) {
            return false;
        }
        KeyVersion kv = resolveKeyVersion(kid);
        if (kv == null) {
            return false;
        }
        String vaultSig = "vault:v" + kv.version() + ":" + Base64.getEncoder().encodeToString(signature);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("input", Base64.getEncoder().encodeToString(canonicalBytes));
        body.put("signature", vaultSig);
        if ("ES256".equals(kv.jwk().alg())) {
            body.put("marshaling_algorithm", "jws");
        }
        JsonNode data = postJson("/v1/" + transitMount + "/verify/" + keyName, body).path("data");
        return data.path("valid").asBoolean(false);
    }

    @Override
    public WrappedDek issueDataKey(String scope, byte[] aad) {
        Map<String, Object> body = new LinkedHashMap<>();
        if (aad != null && aad.length > 0) {
            body.put("context", Base64.getEncoder().encodeToString(aad));
        }
        JsonNode data = postJson("/v1/" + transitMount + "/datakey/plaintext/" + keyName, body).path("data");
        String ciphertext = data.path("ciphertext").asText("");
        String plaintextB64 = data.path("plaintext").asText("");
        if (ciphertext.isBlank() || plaintextB64.isBlank()) {
            throw new IllegalStateException("Vault Transit datakey/plaintext response missing ciphertext or plaintext.");
        }
        int ver = data.path("key_version").asInt(0);
        String kid = resolveKidForVersion(ver);
        byte[] plaintextDek = Base64.getDecoder().decode(plaintextB64);
        return new WrappedDek(kid, "AES-256-GCM", ciphertext.getBytes(StandardCharsets.UTF_8), plaintextDek);
    }

    @Override
    public byte[] unwrapDataKey(String kid, byte[] encryptedDek, byte[] aad) {
        if (encryptedDek == null || encryptedDek.length == 0) {
            throw new IllegalArgumentException("encryptedDek must not be null or empty.");
        }
        String ciphertext = new String(encryptedDek, StandardCharsets.UTF_8);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ciphertext", ciphertext);
        if (aad != null && aad.length > 0) {
            body.put("context", Base64.getEncoder().encodeToString(aad));
        }
        JsonNode data = postJson("/v1/" + transitMount + "/decrypt/" + keyName, body).path("data");
        String plaintextB64 = data.path("plaintext").asText("");
        if (plaintextB64.isBlank()) {
            throw new IllegalStateException("Vault Transit decrypt response missing plaintext.");
        }
        return Base64.getDecoder().decode(plaintextB64);
    }

    private String resolveKidForVersion(int ver) {
        RingSnapshot snap = cachedSnapshot;
        if (snap != null && ver > 0 && snap.kidByVersion().containsKey(ver)) {
            return snap.kidByVersion().get(ver);
        }
        if (snap != null) {
            return snap.active().jwk().kid();
        }
        return ver > 0 ? keyName + ":v" + ver : keyName;
    }

    private KeyVersion resolveKeyVersion(String kid) {
        KeyVersion kv = snapshot(false).byKid().get(kid);
        return kv != null ? kv : snapshot(true).byKid().get(kid);
    }

    private RingSnapshot snapshot(boolean forceRefresh) {
        RingSnapshot snap = this.cachedSnapshot;
        if (!forceRefresh && snap != null) {
            return snap;
        }
        synchronized (refreshLock) {
            if (!forceRefresh && this.cachedSnapshot != null) {
                return this.cachedSnapshot;
            }
            RingSnapshot loaded = fetchKeyRing();
            this.cachedSnapshot = loaded;
            return loaded;
        }
    }

    private RingSnapshot fetchKeyRing() {
        JsonNode data = getJson("/v1/" + transitMount + "/keys/" + keyName).path("data");
        String type = data.path("type").asText("ed25519").trim().toLowerCase(Locale.ROOT);
        int latestVersion = data.path("latest_version").asInt(1);
        int minDecryptionVersion = data.path("min_decryption_version").asInt(1);
        JsonNode keysNode = data.path("keys");
        if (!keysNode.isObject() || keysNode.isEmpty()) {
            throw new IllegalStateException("Vault Transit key '" + keyName + "' returned no key versions.");
        }
        List<Integer> versions = new ArrayList<>();
        for (String verKey : keysNode.propertyNames()) {
            try {
                int ver = Integer.parseInt(verKey);
                if (ver >= minDecryptionVersion) {
                    versions.add(ver);
                }
            } catch (NumberFormatException ignored) {
            }
        }
        versions.sort(Comparator.reverseOrder());
        LinkedHashMap<String, KeyVersion> byKid = new LinkedHashMap<>();
        Map<Integer, String> kidByVersion = new HashMap<>();
        List<PublicJwk> orderedJwks = new ArrayList<>(versions.size());
        KeyVersion active = null;

        for (int ver : versions) {
            JsonNode verNode = keysNode.path(String.valueOf(ver));
            String pubStr = verNode.path("public_key").asText("");
            if (pubStr.isBlank()) {
                continue;
            }
            String status = ver == latestVersion ? STATUS_ACTIVE : STATUS_VERIFY_ONLY;
            PublicJwk jwk = parsePublicJwk(type, pubStr, status);
            KeyVersion kv = new KeyVersion(ver, jwk);
            byKid.put(jwk.kid(), kv);
            kidByVersion.put(ver, jwk.kid());
            orderedJwks.add(jwk);
            if (ver == latestVersion) {
                active = kv;
            }
        }
        if (active == null) {
            throw new IllegalStateException("Vault Transit key '" + keyName + "' has no active public key for v" + latestVersion);
        }
        return new RingSnapshot(type, active, List.copyOf(orderedJwks), Map.copyOf(byKid), Map.copyOf(kidByVersion));
    }

    private JsonNode getJson(String path) {
        HttpRequest.Builder req = HttpRequest.newBuilder(URI.create(vaultAddr + path))
                .timeout(TIMEOUT)
                .header("X-Vault-Token", vaultToken)
                .header("Accept", "application/json")
                .GET();
        if (!vaultNamespace.isBlank()) {
            req.header("X-Vault-Namespace", vaultNamespace);
        }
        return sendAndParse(req.build(), path);
    }

    private JsonNode postJson(String path, Map<String, Object> body) {
        byte[] payload = MAPPER.writeValueAsBytes(body);
        HttpRequest.Builder req = HttpRequest.newBuilder(URI.create(vaultAddr + path))
                .timeout(TIMEOUT)
                .header("X-Vault-Token", vaultToken)
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(payload));
        if (!vaultNamespace.isBlank()) {
            req.header("X-Vault-Namespace", vaultNamespace);
        }
        return sendAndParse(req.build(), path);
    }

    private JsonNode sendAndParse(HttpRequest request, String path) {
        try {
            HttpResponse<String> resp = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                throw new IllegalStateException(
                        "Vault Transit request " + path + " failed with HTTP " + resp.statusCode());
            }
            return MAPPER.readTree(resp.body());
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted during Vault Transit request " + path);
        } catch (IOException e) {
            throw new IllegalStateException("Vault Transit I/O error on " + path + ": " + e.getMessage());
        }
    }

    private static byte[] decodeVaultSignature(String vaultSig, String keyType) {
        String rawB64 = vaultSig;
        if (vaultSig.startsWith("vault:v")) {
            int lastColon = vaultSig.lastIndexOf(':');
            if (lastColon <= 0 || lastColon >= vaultSig.length() - 1) {
                throw new IllegalStateException("Malformed Vault Transit signature envelope.");
            }
            rawB64 = vaultSig.substring(lastColon + 1);
        }
        return Base64.getDecoder().decode(rawB64);
    }

    private static PublicJwk parsePublicJwk(String keyType, String pubValue, String status) {
        if ("ed25519".equals(keyType) || "eddsa".equals(keyType)) {
            byte[] raw = decodeRawEd25519PublicKey(pubValue.trim());
            String x = Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
            String kid = LocalEd25519KeyProvider.computeJwkThumbprint(x);
            return new PublicJwk(LocalEd25519KeyProvider.KTY_OKP, LocalEd25519KeyProvider.CRV_ED25519,
                    kid, LocalEd25519KeyProvider.USE_SIG, LocalEd25519KeyProvider.ALG_EDDSA, x, null, status);
        }
        if ("ecdsa-p256".equals(keyType) || "es256".equals(keyType)) {
            byte[] spki = decodePemOrBase64(pubValue.trim());
            try {
                ECPublicKey ecPub = (ECPublicKey) KeyFactory.getInstance("EC").generatePublic(new X509EncodedKeySpec(spki));
                ECPoint w = ecPub.getW();
                String x = Base64.getUrlEncoder().withoutPadding().encodeToString(toUnsigned32(w.getAffineX()));
                String y = Base64.getUrlEncoder().withoutPadding().encodeToString(toUnsigned32(w.getAffineY()));
                String canonical = "{\"crv\":\"P-256\",\"kty\":\"EC\",\"x\":\"" + x + "\",\"y\":\"" + y + "\"}";
                String kid = Base64.getUrlEncoder().withoutPadding().encodeToString(
                        MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.UTF_8)));
                return new PublicJwk("EC", "P-256", kid, "sig", "ES256", x, y, status);
            } catch (GeneralSecurityException e) {
                throw new IllegalStateException("Failed to decode Vault ECDSA P-256 public key.", e);
            }
        }
        throw new IllegalArgumentException("Unsupported Vault Transit key type: " + keyType);
    }

    private static byte[] decodeRawEd25519PublicKey(String pubValue) {
        byte[] decoded = decodePemOrBase64(pubValue);
        if (decoded.length == 32) {
            return decoded;
        }
        if (decoded.length == 44) {
            return Arrays.copyOfRange(decoded, 12, 44);
        }
        throw new IllegalStateException("Unexpected Vault Ed25519 public key length: " + decoded.length);
    }

    private static byte[] decodePemOrBase64(String value) {
        String clean = value.replace("-----BEGIN PUBLIC KEY-----", "")
                .replace("-----END PUBLIC KEY-----", "")
                .replaceAll("\\s+", "");
        return Base64.getDecoder().decode(clean);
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

    private static String trimTrailingSlashes(String s) {
        String out = s;
        while (out.endsWith("/")) {
            out = out.substring(0, out.length() - 1);
        }
        return out;
    }
}
