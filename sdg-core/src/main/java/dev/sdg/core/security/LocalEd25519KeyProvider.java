package dev.sdg.core.security;

import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermission;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collection;
import java.util.EnumSet;
import java.util.HashSet;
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
    private static final int GCM_IV_BYTES = 12;
    private static final int GCM_TAG_BITS = 128;
    private static final SecureRandom DEK_RNG = new SecureRandom();
    private static final String PEM_PRIVATE_BEGIN = "-----BEGIN PRIVATE KEY-----";
    private static final String PEM_PRIVATE_END = "-----END PRIVATE KEY-----";
    private static final String PEM_PUBLIC_BEGIN = "-----BEGIN PUBLIC KEY-----";
    private static final String PEM_PUBLIC_END = "-----END PUBLIC KEY-----";

    private record KeyEntry(String kid, PrivateKey privateKey, PublicKey publicKey, PublicJwk jwk) {}

    private record ParsedPemBundle(KeyEntry active, List<KeyEntry> retired) {}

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

    private LocalEd25519KeyProvider(ParsedPemBundle bundle, Path persistencePath) {
        Objects.requireNonNull(bundle, "bundle must not be null");
        this.persistencePath = persistencePath;
        this.active = bundle.active();
        this.keysById.put(bundle.active().kid(), bundle.active());
        for (KeyEntry retired : bundle.retired()) {
            if (!this.keysById.containsKey(retired.kid())) {
                this.keysById.put(retired.kid(), retired);
            }
        }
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

    /** Creates a provider from a PEM bundle containing PRIVATE KEY (PKCS#8) and PUBLIC KEY (X.509) blocks. */
    public static LocalEd25519KeyProvider fromPem(String pemBundle) {
        ParsedPemBundle bundle = parsePemBundle(pemBundle);
        return new LocalEd25519KeyProvider(bundle, null);
    }

    /**
     * Loads an Ed25519 PKCS#8/SPKI PEM bundle (including any retired {@code verify-only} public keys)
     * from {@code keyFile} if it exists, or generates a new Ed25519 keypair and persists it to
     * {@code keyFile} with {@code 0600} permissions when supported.
     */
    public static LocalEd25519KeyProvider loadOrGenerate(Path keyFile) {
        Objects.requireNonNull(keyFile, "keyFile must not be null");
        try {
            if (Files.exists(keyFile)) {
                String pem = Files.readString(keyFile, StandardCharsets.UTF_8);
                ParsedPemBundle bundle = parsePemBundle(pem);
                return new LocalEd25519KeyProvider(bundle, keyFile);
            }
            KeyPair generated = generateEd25519KeyPair();
            KeyEntry activeEntry = createActiveEntry(generated);
            persistPemBundle(keyFile, activeEntry, List.of());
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

    @Override
    public WrappedDek issueDataKey(String scope, byte[] aad) {
        KeyEntry activeEntry;
        lock.readLock().lock();
        try {
            activeEntry = this.active;
        } finally {
            lock.readLock().unlock();
        }
        if (activeEntry.privateKey() == null) {
            throw new IllegalStateException("Active key '" + activeEntry.kid() + "' has no private key material.");
        }
        byte[] plaintextDek = new byte[32];
        DEK_RNG.nextBytes(plaintextDek);
        byte[] iv = new byte[GCM_IV_BYTES];
        DEK_RNG.nextBytes(iv);
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, deriveDekWrappingKey(activeEntry), new GCMParameterSpec(GCM_TAG_BITS, iv));
            updateDekAad(cipher, activeEntry.kid(), aad);
            byte[] encrypted = cipher.doFinal(plaintextDek);
            byte[] combined = new byte[iv.length + encrypted.length];
            System.arraycopy(iv, 0, combined, 0, iv.length);
            System.arraycopy(encrypted, 0, combined, iv.length, encrypted.length);
            return new WrappedDek(activeEntry.kid(), "AES-256-GCM", combined, plaintextDek);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Local DEK wrapping failed for kid=" + activeEntry.kid(), e);
        }
    }

    @Override
    public byte[] unwrapDataKey(String kid, byte[] encryptedDek, byte[] aad) {
        if (kid == null || kid.isBlank()) throw new IllegalArgumentException("Wrapping key id (kid) must not be null or blank.");
        if (encryptedDek == null || encryptedDek.length <= GCM_IV_BYTES + 16) throw new IllegalArgumentException("Malformed wrapped DEK payload.");
        KeyEntry entry;
        lock.readLock().lock();
        try {
            entry = keysById.get(kid);
        } finally {
            lock.readLock().unlock();
        }
        if (entry == null) throw new IllegalArgumentException("Unknown wrapping key id: " + kid);
        if (entry.privateKey() == null) throw new IllegalStateException("Key '" + kid + "' is verify-only and cannot unwrap data keys.");
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, deriveDekWrappingKey(entry),
                    new GCMParameterSpec(GCM_TAG_BITS, encryptedDek, 0, GCM_IV_BYTES));
            updateDekAad(cipher, kid, aad);
            return cipher.doFinal(encryptedDek, GCM_IV_BYTES, encryptedDek.length - GCM_IV_BYTES);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Failed to unwrap data key for kid=" + kid, e);
        }
    }

    private static SecretKey deriveDekWrappingKey(KeyEntry entry) throws GeneralSecurityException {
        MessageDigest sha = MessageDigest.getInstance("SHA-256");
        sha.update(("sdg-local-dek-wrap-v1::" + entry.kid() + "::").getBytes(StandardCharsets.UTF_8));
        byte[] keyBytes = sha.digest(entry.privateKey().getEncoded());
        return new SecretKeySpec(keyBytes, "AES");
    }

    private static void updateDekAad(Cipher cipher, String kid, byte[] aad) {
        cipher.updateAAD(("dek:" + kid + ":").getBytes(StandardCharsets.UTF_8));
        if (aad != null && aad.length > 0) {
            cipher.updateAAD(aad);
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
            List<KeyEntry> retiredSnapshot = new ArrayList<>(this.keysById.size());
            for (KeyEntry existing : this.keysById.values()) {
                if (existing.kid().equals(nextEntry.kid())) {
                    continue;
                }
                retiredSnapshot.add(existing.kid().equals(previous.kid()) ? retired : existing);
            }
            if (persistencePath != null) {
                try {
                    persistPemBundle(persistencePath, nextEntry, retiredSnapshot);
                } catch (IOException e) {
                    throw new UncheckedIOException("Failed to persist rotated Ed25519 key", e);
                }
            }
            this.keysById.put(previous.kid(), retired);
            this.keysById.put(nextEntry.kid(), nextEntry);
            this.active = nextEntry;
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

    private static boolean isKeyPairConsistent(KeyPair kp) {
        byte[] probe = "sdg-ed25519-keypair-check".getBytes(StandardCharsets.UTF_8);
        try {
            Signature signer = Signature.getInstance(JCA_ALGORITHM);
            signer.initSign(kp.getPrivate());
            signer.update(probe);
            byte[] sig = signer.sign();

            Signature verifier = Signature.getInstance(JCA_ALGORITHM);
            verifier.initVerify(kp.getPublic());
            verifier.update(probe);
            return verifier.verify(sig);
        } catch (GeneralSecurityException e) {
            throw new IllegalArgumentException("Ed25519 keypair verification failed.", e);
        }
    }

    private static void verifyKeyPairConsistency(KeyPair kp) {
        if (!isKeyPairConsistent(kp)) {
            throw new IllegalArgumentException("Ed25519 private and public keys do not match.");
        }
    }

    private static ParsedPemBundle parsePemBundle(String pem) {
        if (pem == null || pem.isBlank()) {
            throw new IllegalArgumentException("PEM bundle must not be blank.");
        }
        byte[] pkcs8 = extractPemBlock(pem, PEM_PRIVATE_BEGIN, PEM_PRIVATE_END);
        List<byte[]> publicBlocks = extractAllPemBlocks(pem, PEM_PUBLIC_BEGIN, PEM_PUBLIC_END);
        try {
            KeyFactory kf = KeyFactory.getInstance(JCA_ALGORITHM);
            PrivateKey priv = kf.generatePrivate(new PKCS8EncodedKeySpec(pkcs8));
            List<PublicKey> decodedPublicKeys = new ArrayList<>(publicBlocks.size());
            PublicKey activePub = null;
            for (byte[] x509 : publicBlocks) {
                PublicKey pub = kf.generatePublic(new X509EncodedKeySpec(x509));
                decodedPublicKeys.add(pub);
                if (activePub == null && isKeyPairConsistent(new KeyPair(pub, priv))) {
                    activePub = pub;
                }
            }
            if (activePub == null) {
                throw new IllegalArgumentException("Ed25519 private and public keys do not match.");
            }
            KeyEntry activeEntry = createActiveEntry(new KeyPair(activePub, priv));
            LinkedHashMap<String, KeyEntry> retiredByKid = new LinkedHashMap<>();
            for (PublicKey pub : decodedPublicKeys) {
                byte[] rawPub = extractRawPublicKey(pub);
                String x = Base64.getUrlEncoder().withoutPadding().encodeToString(rawPub);
                String kid = computeJwkThumbprint(x);
                if (kid.equals(activeEntry.kid()) || retiredByKid.containsKey(kid)) {
                    continue;
                }
                PublicJwk jwk = new PublicJwk(KTY_OKP, CRV_ED25519, kid, USE_SIG, ALG_EDDSA, x, null, STATUS_VERIFY_ONLY);
                retiredByKid.put(kid, new KeyEntry(kid, null, pub, jwk));
            }
            return new ParsedPemBundle(activeEntry, List.copyOf(retiredByKid.values()));
        } catch (GeneralSecurityException e) {
            throw new IllegalArgumentException("Invalid Ed25519 PKCS#8 / X.509 key encoding.", e);
        }
    }

    private static byte[] extractPemBlock(String pem, String beginMarker, String endMarker) {
        return extractAllPemBlocks(pem, beginMarker, endMarker).get(0);
    }

    private static List<byte[]> extractAllPemBlocks(String pem, String beginMarker, String endMarker) {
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

    private static void persistPemBundle(
            Path keyFile, KeyEntry activeEntry, Collection<KeyEntry> retiredEntries) throws IOException {
        Path parent = keyFile.getParent();
        if (parent != null) Files.createDirectories(parent);
        Base64.Encoder mime = Base64.getMimeEncoder(64, new byte[]{'\n'});
        StringBuilder pem = new StringBuilder();
        pem.append(PEM_PRIVATE_BEGIN).append('\n')
                .append(mime.encodeToString(activeEntry.privateKey().getEncoded())).append('\n')
                .append(PEM_PRIVATE_END).append('\n')
                .append(PEM_PUBLIC_BEGIN).append('\n')
                .append(mime.encodeToString(activeEntry.publicKey().getEncoded())).append('\n')
                .append(PEM_PUBLIC_END).append('\n');

        Set<String> seenKids = new HashSet<>();
        seenKids.add(activeEntry.kid());
        if (retiredEntries != null) {
            for (KeyEntry retired : retiredEntries) {
                if (retired == null || !seenKids.add(retired.kid())) continue;
                pem.append(PEM_PUBLIC_BEGIN).append('\n')
                        .append(mime.encodeToString(retired.publicKey().getEncoded())).append('\n')
                        .append(PEM_PUBLIC_END).append('\n');
            }
        }

        Path targetDir = parent != null ? parent : keyFile.toAbsolutePath().getParent();
        Path tmpFile = targetDir != null
                ? Files.createTempFile(targetDir, ".sdg-key-", ".tmp")
                : Files.createTempFile(".sdg-key-", ".tmp");
        try {
            Files.writeString(tmpFile, pem.toString(), StandardCharsets.UTF_8);
            try {
                Files.setPosixFilePermissions(tmpFile, EnumSet.of(
                        PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));
            } catch (UnsupportedOperationException ignored) {
                // Non-POSIX filesystems (e.g. Windows)
            }
            try {
                Files.move(tmpFile, keyFile, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmpFile, keyFile, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(tmpFile);
        }
    }
}
