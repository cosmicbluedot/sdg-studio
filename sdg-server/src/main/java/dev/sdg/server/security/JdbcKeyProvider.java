package dev.sdg.server.security;

import dev.sdg.core.security.KeyProvider;
import dev.sdg.core.security.LocalEd25519KeyProvider;
import dev.sdg.core.security.SecretCipher;
import dev.sdg.server.storage.DistributedLockStore;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.*;
import java.security.interfaces.ECPublicKey;
import java.security.spec.*;
import java.sql.Types;
import java.time.Clock;
import java.time.Duration;
import java.util.*;

/**
 * Database-backed {@link KeyProvider} persisting the active signing key and retired
 * {@code verify-only} JWKS ring in {@code sdg_crypto_keys} across horizontally scaled replicas.
 *
 * <p>Supports {@code EdDSA} (Ed25519) and {@code ES256} (ECDSA P-256) keys, encrypts private keys
 * at rest via {@link SecretCipher} with scope/key-bound AAD, coordinates bootstrap and rotation
 * across pods with {@link DistributedLockStore}, and refreshes on cache TTL expiry or unknown-kid
 * verification misses.</p>
 */
public final class JdbcKeyProvider implements KeyProvider {

    public static final String DEFAULT_SCOPE = "compliance-attestation";
    public static final Duration DEFAULT_CACHE_TTL = Duration.ofSeconds(30);

    private static final String ALG_EDDSA = "EdDSA";
    private static final String ALG_ES256 = "ES256";
    private static final Duration LOCK_TTL = Duration.ofSeconds(15);
    private static final long BOOTSTRAP_WAIT_MS = 5_000L;
    private static final long BOOTSTRAP_POLL_MS = 50L;
    private static final String PEM_PRIVATE_BEGIN = "-----BEGIN PRIVATE KEY-----";
    private static final String PEM_PRIVATE_END = "-----END PRIVATE KEY-----";
    private static final String PEM_PUBLIC_BEGIN = "-----BEGIN PUBLIC KEY-----";
    private static final String PEM_PUBLIC_END = "-----END PUBLIC KEY-----";
    private static final JsonMapper JSON_MAPPER = JsonMapper.builder().build();

    private record KeyRow(String keyId, String algorithm, String keyStatus,
                          String publicJwkJson, String privateKeyEnc, long createdAt) {}
    private record KeyEntry(String kid, String alg, PrivateKey privateKey, PublicKey publicKey, PublicJwk jwk) {}
    private record KeyRingSnapshot(KeyEntry active, Map<String, KeyEntry> byKid,
                                   List<PublicJwk> verificationKeys, long loadedAtMs) {}

    private final JdbcClient jdbc;
    private final TransactionTemplate txTemplate;
    private final DistributedLockStore lockStore;
    private final SecretCipher secretCipher;
    private final String scope;
    private final Path seedPemPath;
    private final long cacheTtlMs;
    private final Clock clock;
    private final String ownerId = "kp-" + UUID.randomUUID();
    private final Object refreshLock = new Object();
    private volatile KeyRingSnapshot snapshot;

    public JdbcKeyProvider(
            JdbcClient jdbc, TransactionTemplate txTemplate, DistributedLockStore lockStore,
            SecretCipher secretCipher, String attestationKeyPath) {
        this(jdbc, txTemplate, lockStore, secretCipher, DEFAULT_SCOPE,
                attestationKeyPath != null && !attestationKeyPath.isBlank()
                        ? Path.of(attestationKeyPath.trim()) : null,
                DEFAULT_CACHE_TTL, Clock.systemUTC());
    }

    public JdbcKeyProvider(
            JdbcClient jdbc, TransactionTemplate txTemplate, DistributedLockStore lockStore,
            SecretCipher secretCipher, String scope, Path seedPemPath, Duration cacheTtl) {
        this(jdbc, txTemplate, lockStore, secretCipher, scope, seedPemPath, cacheTtl, Clock.systemUTC());
    }

    public JdbcKeyProvider(
            JdbcClient jdbc, TransactionTemplate txTemplate, DistributedLockStore lockStore,
            SecretCipher secretCipher, String scope, Path seedPemPath, Duration cacheTtl, Clock clock) {
        this.jdbc = Objects.requireNonNull(jdbc, "jdbc must not be null");
        this.txTemplate = Objects.requireNonNull(txTemplate, "txTemplate must not be null");
        this.lockStore = Objects.requireNonNull(lockStore, "lockStore must not be null");
        this.secretCipher = secretCipher != null ? secretCipher : SecretCipher.noop();
        this.scope = (scope == null || scope.isBlank()) ? DEFAULT_SCOPE : scope.trim();
        this.seedPemPath = seedPemPath;
        this.cacheTtlMs = (cacheTtl == null || cacheTtl.isNegative())
                ? DEFAULT_CACHE_TTL.toMillis() : cacheTtl.toMillis();
        this.clock = clock != null ? clock : Clock.systemUTC();
        ensureInitialized();
    }

    @Override
    public SigningKey activeSigningKey(String ignoredScope) {
        KeyEntry active = currentSnapshot(false).active();
        return new SigningKey(active.kid(), active.alg(), active.jwk());
    }

    @Override
    public List<PublicJwk> verificationKeys() {
        return currentSnapshot(false).verificationKeys();
    }

    @Override
    public byte[] sign(String kid, byte[] canonicalBytes) {
        if (kid == null || kid.isBlank()) {
            throw new IllegalArgumentException("Signing key id (kid) must not be null or blank.");
        }
        Objects.requireNonNull(canonicalBytes, "canonicalBytes must not be null");
        KeyEntry entry = lookupEntry(kid);
        if (entry == null) {
            throw new IllegalArgumentException("Unknown signing key id: " + kid);
        }
        if (entry.privateKey() == null) {
            throw new IllegalStateException("Key '" + kid + "' is verify-only and cannot sign.");
        }
        try {
            Signature sig = Signature.getInstance(jcaSignatureAlgorithm(entry.alg()));
            sig.initSign(entry.privateKey());
            sig.update(canonicalBytes);
            return sig.sign();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Signing failed for kid=" + kid, e);
        }
    }

    @Override
    public boolean verify(String kid, byte[] canonicalBytes, byte[] signature) {
        if (kid == null || kid.isBlank() || canonicalBytes == null || signature == null || signature.length == 0) {
            return false;
        }
        KeyEntry entry = lookupEntry(kid);
        if (entry == null) {
            return false;
        }
        try {
            Signature sig = Signature.getInstance(jcaSignatureAlgorithm(entry.alg()));
            sig.initVerify(entry.publicKey());
            sig.update(canonicalBytes);
            return sig.verify(signature);
        } catch (GeneralSecurityException e) {
            return false;
        }
    }

    @Override
    public WrappedDek issueDataKey(String keyScope, byte[] aad) {
        return JdbcDataKeyHelper.issueDataKey(secretCipher, keyScope, aad);
    }

    @Override
    public byte[] unwrapDataKey(String kid, byte[] encryptedDek, byte[] aad) {
        return JdbcDataKeyHelper.unwrapDataKey(secretCipher, kid, encryptedDek, aad);
    }

    /**
     * Rotates the active key in {@code sdg_crypto_keys} atomically across replicas. Existing active
     * rows transition to {@link KeyProvider#STATUS_VERIFY_ONLY} with private key material cleared.
     */
    public SigningKey rotateKey() {
        String lockKey = "crypto-keys:rotate:" + scope;
        if (!lockStore.tryAcquire(lockKey, ownerId, LOCK_TTL)) {
            throw new IllegalStateException("Could not acquire key rotation lock for scope: " + scope);
        }
        try {
            KeyEntry nextEntry = createActiveEd25519Entry(generateEd25519KeyPair());
            long now = clock.millis();
            String encryptedPriv = encryptPrivateKey(nextEntry.kid(), nextEntry.privateKey());
            String nextJwkJson = JSON_MAPPER.writeValueAsString(nextEntry.jwk());

            txTemplate.executeWithoutResult(_ -> {
                List<Map.Entry<String, String>> activeRows = jdbc.sql(
                        "SELECT key_id, public_jwk_json FROM sdg_crypto_keys WHERE key_scope = :scope AND key_status = 'active'")
                        .param("scope", scope)
                        .query((rs, _) -> Map.entry(rs.getString("key_id"), rs.getString("public_jwk_json")))
                        .list();
                for (Map.Entry<String, String> row : activeRows) {
                    PublicJwk jwk = JSON_MAPPER.readValue(row.getValue(), PublicJwk.class);
                    String verifyOnlyJson = JSON_MAPPER.writeValueAsString(jwk.withStatus(STATUS_VERIFY_ONLY));
                    jdbc.sql("""
                            UPDATE sdg_crypto_keys
                            SET key_status = 'verify-only', private_key_enc = NULL,
                                rotated_at = :rotatedAt, public_jwk_json = :jwkJson
                            WHERE key_id = :keyId AND key_scope = :scope AND key_status = 'active'
                            """)
                            .param("rotatedAt", now).param("jwkJson", verifyOnlyJson)
                            .param("keyId", row.getKey()).param("scope", scope)
                            .update();
                }
                insertKeyRow(nextEntry.kid(), nextEntry.alg(), STATUS_ACTIVE, nextJwkJson, encryptedPriv, now, null);
            });

            KeyRingSnapshot refreshed = loadSnapshotFromDb();
            if (refreshed == null) {
                throw new IllegalStateException("Rotated active key missing from sdg_crypto_keys for scope: " + scope);
            }
            this.snapshot = refreshed;
            return new SigningKey(nextEntry.kid(), nextEntry.alg(), nextEntry.jwk());
        } finally {
            lockStore.release(lockKey, ownerId);
        }
    }

    /** Forces an immediate reload of the key ring from {@code sdg_crypto_keys}. */
    public void refresh() {
        currentSnapshot(true);
    }

    private KeyEntry lookupEntry(String kid) {
        KeyEntry entry = currentSnapshot(false).byKid().get(kid);
        return entry != null ? entry : currentSnapshot(true).byKid().get(kid);
    }

    private void ensureInitialized() {
        KeyRingSnapshot loaded = loadSnapshotFromDb();
        if (loaded != null) {
            this.snapshot = loaded;
            return;
        }
        String lockKey = "crypto-keys:bootstrap:" + scope;
        long deadline = clock.millis() + BOOTSTRAP_WAIT_MS;
        while (true) {
            if (lockStore.tryAcquire(lockKey, ownerId, LOCK_TTL)) {
                try {
                    KeyRingSnapshot recheck = loadSnapshotFromDb();
                    if (recheck != null) {
                        this.snapshot = recheck;
                        return;
                    }
                    seedOrGenerateInitialKeys();
                    KeyRingSnapshot initialized = loadSnapshotFromDb();
                    if (initialized == null) {
                        throw new IllegalStateException("Bootstrap failed to persist active key for scope: " + scope);
                    }
                    this.snapshot = initialized;
                    return;
                } finally {
                    lockStore.release(lockKey, ownerId);
                }
            }
            if (clock.millis() >= deadline) {
                break;
            }
            try {
                Thread.sleep(BOOTSTRAP_POLL_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted while waiting for key bootstrap for scope: " + scope, e);
            }
            KeyRingSnapshot polled = loadSnapshotFromDb();
            if (polled != null) {
                this.snapshot = polled;
                return;
            }
        }
        throw new IllegalStateException("Timed out waiting for crypto key bootstrap lock for scope: " + scope);
    }

    private void seedOrGenerateInitialKeys() {
        List<KeyEntry> entriesToSeed = loadSeedEntriesOrGenerate();
        long now = clock.millis();
        txTemplate.executeWithoutResult(_ -> {
            for (int i = 0; i < entriesToSeed.size(); i++) {
                KeyEntry entry = entriesToSeed.get(i);
                Integer count = jdbc.sql("SELECT COUNT(*) FROM sdg_crypto_keys WHERE key_id = :keyId")
                        .param("keyId", entry.kid()).query(Integer.class).single();
                if (count != null && count > 0) {
                    continue;
                }
                boolean isActive = entry.privateKey() != null;
                String status = isActive ? STATUS_ACTIVE : STATUS_VERIFY_ONLY;
                String encPriv = isActive ? encryptPrivateKey(entry.kid(), entry.privateKey()) : null;
                String jwkJson = JSON_MAPPER.writeValueAsString(entry.jwk());
                insertKeyRow(entry.kid(), entry.alg(), status, jwkJson, encPriv,
                        now - i, isActive ? null : Long.valueOf(now));
            }
        });
    }

    private List<KeyEntry> loadSeedEntriesOrGenerate() {
        if (seedPemPath != null && Files.isRegularFile(seedPemPath)) {
            try {
                return parseEd25519PemBundle(Files.readString(seedPemPath, StandardCharsets.UTF_8));
            } catch (IOException e) {
                throw new UncheckedIOException("Failed to read seed PEM file " + seedPemPath, e);
            }
        }
        return List.of(createActiveEd25519Entry(generateEd25519KeyPair()));
    }

    private void insertKeyRow(
            String keyId, String alg, String status, String publicJwkJson,
            String privateKeyEnc, long createdAt, Long rotatedAt) {
        jdbc.sql("""
                INSERT INTO sdg_crypto_keys
                  (key_id, key_scope, algorithm, key_status, public_jwk_json, private_key_enc, created_at, rotated_at)
                VALUES
                  (:keyId, :scope, :alg, :status, :jwkJson, :privEnc, :createdAt, :rotatedAt)
                """)
                .param("keyId", keyId).param("scope", scope).param("alg", alg)
                .param("status", status).param("jwkJson", publicJwkJson)
                .param("privEnc", privateKeyEnc, Types.CLOB)
                .param("createdAt", createdAt).param("rotatedAt", rotatedAt, Types.BIGINT)
                .update();
    }

    private KeyRingSnapshot currentSnapshot(boolean forceRefresh) {
        KeyRingSnapshot snap = this.snapshot;
        long now = clock.millis();
        if (!forceRefresh && snap != null && (now - snap.loadedAtMs()) <= cacheTtlMs) {
            return snap;
        }
        synchronized (refreshLock) {
            snap = this.snapshot;
            now = clock.millis();
            if (!forceRefresh && snap != null && (now - snap.loadedAtMs()) <= cacheTtlMs) {
                return snap;
            }
            KeyRingSnapshot refreshed = loadSnapshotFromDb();
            if (refreshed != null) {
                this.snapshot = refreshed;
                return refreshed;
            }
            if (snap != null) {
                return snap;
            }
            throw new IllegalStateException("No active signing key found in sdg_crypto_keys for scope: " + scope);
        }
    }

    private KeyRingSnapshot loadSnapshotFromDb() {
        List<KeyRow> rows = jdbc.sql("""
                SELECT key_id, algorithm, key_status, public_jwk_json, private_key_enc, created_at
                FROM sdg_crypto_keys
                WHERE key_scope = :scope
                ORDER BY created_at DESC, key_id DESC
                """)
                .param("scope", scope)
                .query((rs, _) -> new KeyRow(
                        rs.getString("key_id"), rs.getString("algorithm"), rs.getString("key_status"),
                        rs.getString("public_jwk_json"), rs.getString("private_key_enc"), rs.getLong("created_at")))
                .list();
        KeyRow activeRow = null;
        for (KeyRow row : rows) {
            if (STATUS_ACTIVE.equals(row.keyStatus())) {
                activeRow = row;
                break;
            }
        }
        if (activeRow == null) {
            return null;
        }
        KeyEntry activeEntry = decodeActiveRow(activeRow);
        LinkedHashMap<String, KeyEntry> byKid = new LinkedHashMap<>();
        List<PublicJwk> orderedJwks = new ArrayList<>(rows.size());
        byKid.put(activeEntry.kid(), activeEntry);
        orderedJwks.add(activeEntry.jwk());
        for (KeyRow row : rows) {
            if (row.keyId().equals(activeEntry.kid()) || byKid.containsKey(row.keyId())) {
                continue;
            }
            PublicJwk jwk = JSON_MAPPER.readValue(row.publicJwkJson(), PublicJwk.class).withStatus(STATUS_VERIFY_ONLY);
            KeyEntry retired = new KeyEntry(row.keyId(), jwk.alg(), null, decodePublicKeyFromJwk(jwk), jwk);
            byKid.put(retired.kid(), retired);
            orderedJwks.add(jwk);
        }
        return new KeyRingSnapshot(activeEntry, Map.copyOf(byKid), List.copyOf(orderedJwks), clock.millis());
    }

    private KeyEntry decodeActiveRow(KeyRow row) {
        PublicJwk jwk = JSON_MAPPER.readValue(row.publicJwkJson(), PublicJwk.class).withStatus(STATUS_ACTIVE);
        String alg = jwk.alg() != null ? jwk.alg() : row.algorithm();
        PublicKey pub = decodePublicKeyFromJwk(jwk);
        String decryptedB64 = secretCipher.decrypt(row.privateKeyEnc(), aad(scope, row.keyId()));
        if (decryptedB64 == null || decryptedB64.isBlank()) {
            throw new IllegalStateException("Active key '" + row.keyId() + "' is missing private key material.");
        }
        PrivateKey priv = decodePrivateKey(alg, Base64.getDecoder().decode(decryptedB64.trim()));
        if (!isKeyPairConsistent(alg, pub, priv)) {
            throw new IllegalStateException("Stored private and public keys do not match for kid=" + row.keyId());
        }
        return new KeyEntry(row.keyId(), alg, priv, pub, jwk);
    }

    private String encryptPrivateKey(String kid, PrivateKey privateKey) {
        String pkcs8B64 = Base64.getEncoder().encodeToString(privateKey.getEncoded());
        return secretCipher.encrypt(pkcs8B64, aad(scope, kid));
    }

    private static String aad(String scope, String kid) {
        return "sdg_crypto_keys:" + scope + ":" + kid;
    }

    private static KeyPair generateEd25519KeyPair() {
        try {
            return KeyPairGenerator.getInstance(LocalEd25519KeyProvider.CRV_ED25519).generateKeyPair();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Ed25519 KeyPairGenerator unavailable in JVM", e);
        }
    }

    private static KeyEntry createActiveEd25519Entry(KeyPair pair) {
        String x = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(LocalEd25519KeyProvider.extractRawPublicKey(pair.getPublic()));
        String kid = LocalEd25519KeyProvider.computeJwkThumbprint(x);
        return new KeyEntry(kid, ALG_EDDSA, pair.getPrivate(), pair.getPublic(), ed25519Jwk(kid, x, STATUS_ACTIVE));
    }

    private static PublicJwk ed25519Jwk(String kid, String x, String status) {
        return new PublicJwk(
                LocalEd25519KeyProvider.KTY_OKP, LocalEd25519KeyProvider.CRV_ED25519,
                kid, LocalEd25519KeyProvider.USE_SIG, ALG_EDDSA, x, null, status);
    }

    private static List<KeyEntry> parseEd25519PemBundle(String pem) {
        byte[] pkcs8 = extractPemBlocks(pem, PEM_PRIVATE_BEGIN, PEM_PRIVATE_END).get(0);
        List<byte[]> pubBlocks = extractPemBlocks(pem, PEM_PUBLIC_BEGIN, PEM_PUBLIC_END);
        PrivateKey priv = decodePrivateKey(ALG_EDDSA, pkcs8);
        List<PublicKey> decodedPubs = new ArrayList<>(pubBlocks.size());
        PublicKey activePub = null;
        try {
            KeyFactory kf = KeyFactory.getInstance(LocalEd25519KeyProvider.CRV_ED25519);
            for (byte[] x509 : pubBlocks) {
                PublicKey pub = kf.generatePublic(new X509EncodedKeySpec(x509));
                decodedPubs.add(pub);
                if (activePub == null && isKeyPairConsistent(ALG_EDDSA, pub, priv)) activePub = pub;
            }
        } catch (GeneralSecurityException e) {
            throw new IllegalArgumentException("Invalid seed Ed25519 X.509 public key encoding.", e);
        }
        if (activePub == null) throw new IllegalArgumentException("Seed PEM Ed25519 private and public keys do not match.");
        KeyEntry activeEntry = createActiveEd25519Entry(new KeyPair(activePub, priv));
        LinkedHashMap<String, KeyEntry> ordered = new LinkedHashMap<>();
        ordered.put(activeEntry.kid(), activeEntry);
        for (PublicKey pub : decodedPubs) {
            String x = Base64.getUrlEncoder().withoutPadding()
                    .encodeToString(LocalEd25519KeyProvider.extractRawPublicKey(pub));
            String kid = LocalEd25519KeyProvider.computeJwkThumbprint(x);
            ordered.computeIfAbsent(kid, k -> new KeyEntry(k, ALG_EDDSA, null, pub,
                    ed25519Jwk(k, x, STATUS_VERIFY_ONLY)));
        }
        return List.copyOf(ordered.values());
    }

    private static List<byte[]> extractPemBlocks(String pem, String beginMarker, String endMarker) {
        List<byte[]> blocks = new ArrayList<>();
        int cursor = 0;
        while (true) {
            int start = pem.indexOf(beginMarker, cursor);
            if (start < 0) break;
            int end = pem.indexOf(endMarker, start + beginMarker.length());
            if (end <= start) throw new IllegalArgumentException("Malformed PEM block: missing " + endMarker);
            blocks.add(Base64.getDecoder().decode(
                    pem.substring(start + beginMarker.length(), end).replaceAll("\\s+", "")));
            cursor = end + endMarker.length();
        }
        if (blocks.isEmpty()) throw new IllegalArgumentException("Missing PEM block: " + beginMarker);
        return blocks;
    }

    private static PublicKey decodePublicKeyFromJwk(PublicJwk jwk) {
        if (jwk == null) {
            throw new IllegalArgumentException("PublicJwk must not be null.");
        }
        if (ALG_EDDSA.equals(jwk.alg())) {
            if (!LocalEd25519KeyProvider.KTY_OKP.equals(jwk.kty())
                    || !LocalEd25519KeyProvider.CRV_ED25519.equals(jwk.crv())) {
                throw new IllegalArgumentException("Invalid EdDSA JWK kty/crv: " + jwk.kty() + "/" + jwk.crv());
            }
            return LocalEd25519KeyProvider.publicKeyFromBase64UrlX(jwk.x());
        }
        if (ALG_ES256.equals(jwk.alg())) {
            if (!"EC".equals(jwk.kty()) || !"P-256".equals(jwk.crv())
                    || jwk.x() == null || jwk.x().isBlank() || jwk.y() == null || jwk.y().isBlank()) {
                throw new IllegalArgumentException("Invalid ES256 JWK kty/crv/coordinates.");
            }
            try {
                AlgorithmParameters params = AlgorithmParameters.getInstance("EC");
                params.init(new ECGenParameterSpec("secp256r1"));
                ECParameterSpec ecSpec = params.getParameterSpec(ECParameterSpec.class);
                ECPoint point = new ECPoint(
                        new BigInteger(1, Base64.getUrlDecoder().decode(jwk.x())),
                        new BigInteger(1, Base64.getUrlDecoder().decode(jwk.y())));
                return (ECPublicKey) KeyFactory.getInstance("EC").generatePublic(new ECPublicKeySpec(point, ecSpec));
            } catch (GeneralSecurityException e) {
                throw new IllegalArgumentException("Failed to decode ES256 EC public key from JWK.", e);
            }
        }
        throw new IllegalArgumentException("Unsupported JWK algorithm: " + jwk.alg());
    }

    private static PrivateKey decodePrivateKey(String alg, byte[] pkcs8) {
        String keyFactoryAlg = switch (alg) {
            case ALG_EDDSA -> LocalEd25519KeyProvider.CRV_ED25519;
            case ALG_ES256 -> "EC";
            default -> throw new IllegalArgumentException("Unsupported signing algorithm: " + alg);
        };
        try {
            return KeyFactory.getInstance(keyFactoryAlg).generatePrivate(new PKCS8EncodedKeySpec(pkcs8));
        } catch (GeneralSecurityException e) {
            throw new IllegalArgumentException("Invalid PKCS#8 private key encoding for " + alg, e);
        }
    }

    private static String jcaSignatureAlgorithm(String alg) {
        return switch (alg) {
            case ALG_EDDSA -> LocalEd25519KeyProvider.CRV_ED25519;
            case ALG_ES256 -> "SHA256withECDSAinP1363Format";
            default -> throw new IllegalArgumentException("Unsupported signing algorithm: " + alg);
        };
    }

    private static boolean isKeyPairConsistent(String alg, PublicKey pub, PrivateKey priv) {
        byte[] probe = "sdg-keypair-consistency-check".getBytes(StandardCharsets.UTF_8);
        try {
            String sigAlg = jcaSignatureAlgorithm(alg);
            Signature signer = Signature.getInstance(sigAlg);
            signer.initSign(priv);
            signer.update(probe);
            byte[] sig = signer.sign();

            Signature verifier = Signature.getInstance(sigAlg);
            verifier.initVerify(pub);
            verifier.update(probe);
            return verifier.verify(sig);
        } catch (GeneralSecurityException e) {
            throw new IllegalArgumentException("Keypair consistency verification failed for " + alg, e);
        }
    }
}
