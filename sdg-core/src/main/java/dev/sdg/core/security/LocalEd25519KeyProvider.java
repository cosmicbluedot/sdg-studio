package dev.sdg.core.security;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermission;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * Local JDK 25 JCA Ed25519 {@link KeyProvider} implementation.
 *
 * <p>Generates or loads Ed25519 keypairs via standard JCA ({@code Ed25519}), exports RFC 8037
 * {@code OKP} public JWKs with deterministic RFC 7638 Base64URL SHA-256 thumbprint {@code kid}s,
 * and supports zero-downtime key rotation via {@link #rotateKey()} by retaining retired public
 * keys in {@link KeyProvider#STATUS_VERIFY_ONLY} state while dropping their private key material.</p>
 */
public final class LocalEd25519KeyProvider implements KeyProvider {

    public static final String KTY_OKP = "OKP";
    public static final String CRV_ED25519 = "Ed25519";
    public static final String ALG_EDDSA = "EdDSA";
    public static final String USE_SIG = "sig";

    private static final String JCA_ALGORITHM = "Ed25519";
    private static final int RAW_PUBLIC_KEY_LENGTH = 32;
    /** RFC 8410 ASN.1 DER SubjectPublicKeyInfo header for Ed25519 (OID 1.3.101.112). */
    private static final byte[] ED25519_SPKI_PREFIX = {
            0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x70, 0x03, 0x21, 0x00
    };
    private static final int EXPECTED_SPKI_LENGTH = ED25519_SPKI_PREFIX.length + RAW_PUBLIC_KEY_LENGTH;
    private static final String PEM_PRIVATE_BEGIN = "-----BEGIN PRIVATE KEY-----";
    private static final String PEM_PRIVATE_END = "-----END PRIVATE KEY-----";
    private static final String PEM_PUBLIC_BEGIN = "-----BEGIN PUBLIC KEY-----";
    private static final String PEM_PUBLIC_END = "-----END PUBLIC KEY-----";

    private record KeyEntry(String kid, PrivateKey privateKey, PublicKey publicKey, PublicJwk jwk) {}

    private final ReentrantReadWriteLock lock = new ReentrantReadWriteLock();
    private final LinkedHashMap<String, KeyEntry> keysById = new LinkedHashMap<>();
    private final Path persistencePath;
    private KeyEntry active;

    /** Creates an ephemeral in-memory Ed25519 key provider with a freshly generated keypair. */
    public LocalEd25519KeyProvider() {
        this(generateEd25519KeyPair(), null);
    }

    private LocalEd25519KeyProvider(KeyPair initialKeyPair, Path persistencePath) {
        Objects.requireNonNull(initialKeyPair, "initialKeyPair must not be null");
        this.persistencePath = persistencePath;
        KeyEntry entry = createActiveEntry(initialKeyPair);
        this.active = entry;
        this.keysById.put(entry.kid(), entry);
    }

    /** Creates an ephemeral in-memory provider backed by a fresh Ed25519 keypair. */
    public static LocalEd25519KeyProvider ephemeral() {
        return new LocalEd25519KeyProvider();
    }

    /** Creates a provider initialized with an existing Ed25519 {@link KeyPair}. */
    public static LocalEd25519KeyProvider fromKeyPair(KeyPair keyPair) {
        return new LocalEd25519KeyProvider(keyPair, null);
    }

    /** Creates a provider from raw PKCS#8 private key bytes and X.509 SPKI public key bytes. */
    public static LocalEd25519KeyProvider fromPkcs8AndX509(byte[] pkcs8PrivateKey, byte[] x509PublicKey) {
        Objects.requireNonNull(pkcs8PrivateKey, "pkcs8PrivateKey must not be null");
        Objects.requireNonNull(x509PublicKey, "x509PublicKey must not be null");
        KeyPair kp = decodeKeyPair(pkcs8PrivateKey, x509PublicKey);
        verifyKeyPairConsistency(kp);
        return new LocalEd25519KeyProvider(kp, null);
    }

    /** Creates a provider from a PEM bundle containing both PRIVATE KEY (PKCS#8) and PUBLIC KEY (X.509). */
    public static LocalEd25519KeyProvider fromPem(String pemBundle) {
        KeyPair kp = parsePemBundle(pemBundle);
        verifyKeyPairConsistency(kp);
        return new LocalEd25519KeyProvider(kp, null);
    }

    /**
     * Loads an Ed25519 PKCS#8/SPKI PEM bundle from {@code keyFile} if it exists, or generates a
     * new Ed25519 keypair and persists it to {@code keyFile} with {@code 0600} permissions when supported.
     */
    public static LocalEd25519KeyProvider loadOrGenerate(Path keyFile) {
        Objects.requireNonNull(keyFile, "keyFile must not be null");
        try {
            if (Files.exists(keyFile)) {
                String pem = Files.readString(keyFile, StandardCharsets.UTF_8);
                KeyPair kp = parsePemBundle(pem);
                verifyKeyPairConsistency(kp);
                return new LocalEd25519KeyProvider(kp, keyFile);
            }
            KeyPair generated = generateEd25519KeyPair();
            persistPemBundle(keyFile, generated);
            return new LocalEd25519KeyProvider(generated, keyFile);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to load or persist Ed25519 key at " + keyFile, e);
        }
    }

    @Override
    public SigningKey activeSigningKey(String scope) {
        lock.readLock().lock();
        try {
            return new SigningKey(active.kid(), ALG_EDDSA, active.jwk());
        } finally {
            lock.readLock().unlock();
        }
    }

    @Override
    public List<PublicJwk> verificationKeys() {
        lock.readLock().lock();
        try {
            List<PublicJwk> result = new ArrayList<>(keysById.size());
            result.add(active.jwk());
            for (KeyEntry entry : keysById.values()) {
                if (!entry.kid().equals(active.kid())) {
                    result.add(entry.jwk());
                }
            }
            return List.copyOf(result);
        } finally {
            lock.readLock().unlock();
        }
    }

    @Override
    public byte[] sign(String kid, byte[] canonicalBytes) {
        if (kid == null || kid.isBlank()) {
            throw new IllegalArgumentException("Signing key id (kid) must not be null or blank.");
        }
        Objects.requireNonNull(canonicalBytes, "canonicalBytes must not be null");

        PrivateKey signingKey;
        lock.readLock().lock();
        try {
            KeyEntry entry = keysById.get(kid);
            if (entry == null) {
                throw new IllegalArgumentException("Unknown signing key id: " + kid);
            }
            if (entry.privateKey() == null) {
                throw new IllegalStateException("Key '" + kid + "' is verify-only and cannot sign.");
            }
            signingKey = entry.privateKey();
        } finally {
            lock.readLock().unlock();
        }

        try {
            Signature sig = Signature.getInstance(JCA_ALGORITHM);
            sig.initSign(signingKey);
            sig.update(canonicalBytes);
            return sig.sign();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Ed25519 signing failed for kid=" + kid, e);
        }
    }

    @Override
    public boolean verify(String kid, byte[] canonicalBytes, byte[] signature) {
        if (kid == null || kid.isBlank() || canonicalBytes == null || signature == null || signature.length == 0) {
            return false;
        }
        PublicKey verifyKey;
        lock.readLock().lock();
        try {
            KeyEntry entry = keysById.get(kid);
            if (entry == null) {
                return false;
            }
            verifyKey = entry.publicKey();
        } finally {
            lock.readLock().unlock();
        }

        try {
            Signature sig = Signature.getInstance(JCA_ALGORITHM);
            sig.initVerify(verifyKey);
            sig.update(canonicalBytes);
            return sig.verify(signature);
        } catch (GeneralSecurityException e) {
            return false;
        }
    }

    /**
     * Rotates to a freshly generated Ed25519 keypair. The previously active key transitions to
     * {@link KeyProvider#STATUS_VERIFY_ONLY} (its private key reference is cleared so it can no
     * longer sign, while its public key remains published for verifying prior attestations).
     */
    public SigningKey rotateKey() {
        KeyPair nextPair = generateEd25519KeyPair();
        KeyEntry nextEntry = createActiveEntry(nextPair);
        lock.writeLock().lock();
        try {
            KeyEntry previous = this.active;
            KeyEntry retired = new KeyEntry(
                    previous.kid(),
                    null,
                    previous.publicKey(),
                    previous.jwk().withStatus(STATUS_VERIFY_ONLY)
            );
            this.keysById.put(previous.kid(), retired);
            this.keysById.put(nextEntry.kid(), nextEntry);
            this.active = nextEntry;
            if (persistencePath != null) {
                try {
                    persistPemBundle(persistencePath, nextPair);
                } catch (IOException e) {
                    throw new UncheckedIOException("Failed to persist rotated Ed25519 key", e);
                }
            }
            return new SigningKey(nextEntry.kid(), ALG_EDDSA, nextEntry.jwk());
        } finally {
            lock.writeLock().unlock();
        }
    }

    /**
     * Extracts the exact 32-byte raw Ed25519 public key from a JDK X.509 SubjectPublicKeyInfo encoding.
     */
    public static byte[] extractRawPublicKey(PublicKey publicKey) {
        Objects.requireNonNull(publicKey, "publicKey must not be null");
        byte[] spki = publicKey.getEncoded();
        if (spki == null || spki.length != EXPECTED_SPKI_LENGTH
                || !Arrays.equals(spki, 0, ED25519_SPKI_PREFIX.length,
                        ED25519_SPKI_PREFIX, 0, ED25519_SPKI_PREFIX.length)) {
            throw new IllegalArgumentException("Public key is not a valid Ed25519 X.509 SubjectPublicKeyInfo.");
        }
        return Arrays.copyOfRange(spki, spki.length - RAW_PUBLIC_KEY_LENGTH, spki.length);
    }

    /**
     * Reconstructs a JCA Ed25519 {@link PublicKey} from a Base64URL-encoded 32-byte {@code x} value.
     */
    public static PublicKey publicKeyFromBase64UrlX(String xBase64Url) {
        if (xBase64Url == null || xBase64Url.isBlank()) {
            throw new IllegalArgumentException("JWK 'x' parameter must not be null or blank.");
        }
        byte[] raw = Base64.getUrlDecoder().decode(xBase64Url);
        if (raw.length != RAW_PUBLIC_KEY_LENGTH) {
            throw new IllegalArgumentException("Ed25519 public key 'x' must decode to exactly 32 bytes.");
        }
        byte[] spki = new byte[EXPECTED_SPKI_LENGTH];
        System.arraycopy(ED25519_SPKI_PREFIX, 0, spki, 0, ED25519_SPKI_PREFIX.length);
        System.arraycopy(raw, 0, spki, ED25519_SPKI_PREFIX.length, RAW_PUBLIC_KEY_LENGTH);
        try {
            return KeyFactory.getInstance(JCA_ALGORITHM).generatePublic(new X509EncodedKeySpec(spki));
        } catch (GeneralSecurityException e) {
            throw new IllegalArgumentException("Failed to decode Ed25519 public key from JWK x.", e);
        }
    }

    /**
     * Computes the deterministic RFC 7638 / RFC 8037 Base64URL SHA-256 JWK thumbprint for an Ed25519 key.
     */
    public static String computeJwkThumbprint(String xBase64Url) {
        Objects.requireNonNull(xBase64Url, "xBase64Url must not be null");
        String canonicalJwk = "{\"crv\":\"" + CRV_ED25519 + "\",\"kty\":\"" + KTY_OKP + "\",\"x\":\"" + xBase64Url + "\"}";
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(canonicalJwk.getBytes(StandardCharsets.UTF_8));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(digest);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("SHA-256 unavailable in JVM", e);
        }
    }

    private static KeyPair generateEd25519KeyPair() {
        try {
            return KeyPairGenerator.getInstance(JCA_ALGORITHM).generateKeyPair();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Ed25519 KeyPairGenerator unavailable in JVM", e);
        }
    }

    private static KeyEntry createActiveEntry(KeyPair pair) {
        byte[] rawPub = extractRawPublicKey(pair.getPublic());
        String x = Base64.getUrlEncoder().withoutPadding().encodeToString(rawPub);
        String kid = computeJwkThumbprint(x);
        PublicJwk jwk = new PublicJwk(KTY_OKP, CRV_ED25519, kid, USE_SIG, ALG_EDDSA, x, null, STATUS_ACTIVE);
        return new KeyEntry(kid, pair.getPrivate(), pair.getPublic(), jwk);
    }

    private static KeyPair decodeKeyPair(byte[] pkcs8, byte[] x509) {
        try {
            KeyFactory kf = KeyFactory.getInstance(JCA_ALGORITHM);
            PrivateKey priv = kf.generatePrivate(new PKCS8EncodedKeySpec(pkcs8));
            PublicKey pub = kf.generatePublic(new X509EncodedKeySpec(x509));
            return new KeyPair(pub, priv);
        } catch (GeneralSecurityException e) {
            throw new IllegalArgumentException("Invalid Ed25519 PKCS#8 / X.509 key encoding.", e);
        }
    }

    private static void verifyKeyPairConsistency(KeyPair kp) {
        byte[] probe = "sdg-ed25519-keypair-check".getBytes(StandardCharsets.UTF_8);
        try {
            Signature signer = Signature.getInstance(JCA_ALGORITHM);
            signer.initSign(kp.getPrivate());
            signer.update(probe);
            byte[] sig = signer.sign();

            Signature verifier = Signature.getInstance(JCA_ALGORITHM);
            verifier.initVerify(kp.getPublic());
            verifier.update(probe);
            if (!verifier.verify(sig)) {
                throw new IllegalArgumentException("Ed25519 private and public keys do not match.");
            }
        } catch (GeneralSecurityException e) {
            throw new IllegalArgumentException("Ed25519 keypair verification failed.", e);
        }
    }

    private static KeyPair parsePemBundle(String pem) {
        if (pem == null || pem.isBlank()) {
            throw new IllegalArgumentException("PEM bundle must not be blank.");
        }
        byte[] pkcs8 = extractPemBlock(pem, PEM_PRIVATE_BEGIN, PEM_PRIVATE_END);
        byte[] x509 = extractPemBlock(pem, PEM_PUBLIC_BEGIN, PEM_PUBLIC_END);
        return decodeKeyPair(pkcs8, x509);
    }

    private static byte[] extractPemBlock(String pem, String beginMarker, String endMarker) {
        int start = pem.indexOf(beginMarker);
        int end = pem.indexOf(endMarker);
        if (start < 0 || end <= start) {
            throw new IllegalArgumentException("Missing PEM block: " + beginMarker);
        }
        String b64 = pem.substring(start + beginMarker.length(), end).replaceAll("\\s+", "");
        return Base64.getDecoder().decode(b64);
    }

    private static void persistPemBundle(Path keyFile, KeyPair pair) throws IOException {
        Path parent = keyFile.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Base64.Encoder mime = Base64.getMimeEncoder(64, new byte[]{'\n'});
        String pem = PEM_PRIVATE_BEGIN + "\n"
                + mime.encodeToString(pair.getPrivate().getEncoded()) + "\n"
                + PEM_PRIVATE_END + "\n"
                + PEM_PUBLIC_BEGIN + "\n"
                + mime.encodeToString(pair.getPublic().getEncoded()) + "\n"
                + PEM_PUBLIC_END + "\n";
        Files.writeString(
                keyFile, pem, StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE
        );
        try {
            Set<PosixFilePermission> ownerOnly = EnumSet.of(
                    PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE);
            Files.setPosixFilePermissions(keyFile, ownerOnly);
        } catch (UnsupportedOperationException ignored) {
            // Non-POSIX filesystems (e.g. Windows)
        }
    }
}
