package dev.sdg.core.security;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PublicKey;
import java.security.Signature;
import java.util.Base64;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LocalEd25519KeyProviderTest {

    private final JsonMapper mapper = JsonMapper.builder().build();

    @Test
    void generatesEd25519KeyWithExactRawPublicKeyThumbprintAndOfflineJcaVerification() throws Exception {
        LocalEd25519KeyProvider provider = LocalEd25519KeyProvider.ephemeral();
        KeyProvider.SigningKey active = provider.activeSigningKey("compliance-attestation");
        KeyProvider.PublicJwk jwk = active.publicJwk();

        assertThat(active.alg()).isEqualTo("EdDSA");
        assertThat(active.kid()).isEqualTo(jwk.kid()).isNotBlank();
        assertThat(jwk.kty()).isEqualTo("OKP");
        assertThat(jwk.crv()).isEqualTo("Ed25519");
        assertThat(jwk.use()).isEqualTo("sig");
        assertThat(jwk.alg()).isEqualTo("EdDSA");
        assertThat(jwk.y()).isNull();
        assertThat(jwk.status()).isEqualTo(KeyProvider.STATUS_ACTIVE);

        byte[] rawX = Base64.getUrlDecoder().decode(jwk.x());
        assertThat(rawX).hasSize(32);
        assertThat(jwk.kid()).isEqualTo(LocalEd25519KeyProvider.computeJwkThumbprint(jwk.x()));

        // Serialized JWK omits null 'y' and never contains private key material ('d')
        JsonNode jwkJson = mapper.readTree(mapper.writeValueAsString(jwk));
        assertThat(jwkJson.has("y")).isFalse();
        assertThat(jwkJson.has("d")).isFalse();
        assertThat(jwkJson.get("kty").asString()).isEqualTo("OKP");
        assertThat(jwkJson.get("crv").asString()).isEqualTo("Ed25519");

        // Sign and verify both via provider and offline via reconstructed JCA PublicKey from JWK x
        byte[] payload = "{\"attestationId\":\"att_1\",\"schemaVersion\":2}".getBytes(StandardCharsets.UTF_8);
        byte[] sig = provider.sign(active.kid(), payload);
        assertThat(sig).hasSize(64);
        assertThat(provider.verify(active.kid(), payload, sig)).isTrue();

        PublicKey reconstructed = LocalEd25519KeyProvider.publicKeyFromBase64UrlX(jwk.x());
        Signature offlineVerifier = Signature.getInstance("Ed25519");
        offlineVerifier.initVerify(reconstructed);
        offlineVerifier.update(payload);
        assertThat(offlineVerifier.verify(sig)).isTrue();

        // Tampered payload, mutated signature, or unknown/null inputs must fail verification
        byte[] tampered = "{\"attestationId\":\"att_2\",\"schemaVersion\":2}".getBytes(StandardCharsets.UTF_8);
        assertThat(provider.verify(active.kid(), tampered, sig)).isFalse();
        byte[] badSig = sig.clone();
        badSig[0] ^= 0x01;
        assertThat(provider.verify(active.kid(), payload, badSig)).isFalse();
        assertThat(provider.verify("unknown-kid", payload, sig)).isFalse();
        assertThat(provider.verify(null, payload, sig)).isFalse();
        assertThat(provider.verify(active.kid(), null, sig)).isFalse();
        assertThat(provider.verify(active.kid(), payload, new byte[0])).isFalse();
    }

    @Test
    void extractsExactLast32BytesOfEd25519SubjectPublicKeyInfo() throws Exception {
        KeyPair kp = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        byte[] spki = kp.getPublic().getEncoded();
        assertThat(spki).hasSize(44);

        byte[] raw = LocalEd25519KeyProvider.extractRawPublicKey(kp.getPublic());
        assertThat(raw).hasSize(32);
        byte[] expectedLast32 = new byte[32];
        System.arraycopy(spki, spki.length - 32, expectedLast32, 0, 32);
        assertThat(raw).isEqualTo(expectedLast32);

        // Deterministic kid across two instances constructed from the same KeyPair
        LocalEd25519KeyProvider p1 = LocalEd25519KeyProvider.fromKeyPair(kp);
        LocalEd25519KeyProvider p2 = LocalEd25519KeyProvider.fromKeyPair(kp);
        assertThat(p1.activeSigningKey("a").kid()).isEqualTo(p2.activeSigningKey("b").kid());
    }

    @Test
    void rotatesKeyMovesPreviousKeyToVerifyOnlyAndPreservesVerification() {
        LocalEd25519KeyProvider provider = LocalEd25519KeyProvider.ephemeral();
        KeyProvider.SigningKey firstKey = provider.activeSigningKey("attestation");
        byte[] oldPayload = "old-attestation-canonical-json".getBytes(StandardCharsets.UTF_8);
        byte[] oldSig = provider.sign(firstKey.kid(), oldPayload);

        KeyProvider.SigningKey secondKey = provider.rotateKey();
        assertThat(secondKey.kid()).isNotEqualTo(firstKey.kid());
        assertThat(provider.activeSigningKey("attestation").kid()).isEqualTo(secondKey.kid());

        List<KeyProvider.PublicJwk> keys = provider.verificationKeys();
        assertThat(keys).hasSize(2);
        assertThat(keys.get(0).kid()).isEqualTo(secondKey.kid());
        assertThat(keys.get(0).status()).isEqualTo(KeyProvider.STATUS_ACTIVE);
        assertThat(keys.get(1).kid()).isEqualTo(firstKey.kid());
        assertThat(keys.get(1).status()).isEqualTo(KeyProvider.STATUS_VERIFY_ONLY);

        // Old signatures continue to verify after rotation
        assertThat(provider.verify(firstKey.kid(), oldPayload, oldSig)).isTrue();
        // New signatures verify under new key (and fail under old key)
        byte[] newPayload = "new-attestation-canonical-json".getBytes(StandardCharsets.UTF_8);
        byte[] newSig = provider.sign(secondKey.kid(), newPayload);
        assertThat(provider.verify(secondKey.kid(), newPayload, newSig)).isTrue();
        assertThat(provider.verify(firstKey.kid(), newPayload, newSig)).isFalse();

        // Retired verify-only key can no longer sign
        assertThatThrownBy(() -> provider.sign(firstKey.kid(), newPayload))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("verify-only");
        assertThatThrownBy(() -> provider.sign("nonexistent-kid", newPayload))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Unknown signing key");
    }

    @Test
    void loadsAndPersistsPkcs8PemKeypairAcrossRestarts(@TempDir Path tempDir) throws Exception {
        Path keyFile = tempDir.resolve("keys").resolve("attestation-ed25519.pem");
        LocalEd25519KeyProvider created = LocalEd25519KeyProvider.loadOrGenerate(keyFile);
        assertThat(Files.exists(keyFile)).isTrue();

        String kid = created.activeSigningKey("attestation").kid();
        byte[] payload = "persisted-key-check".getBytes(StandardCharsets.UTF_8);
        byte[] sig = created.sign(kid, payload);

        LocalEd25519KeyProvider reloaded = LocalEd25519KeyProvider.loadOrGenerate(keyFile);
        assertThat(reloaded.activeSigningKey("attestation").kid()).isEqualTo(kid);
        assertThat(reloaded.verify(kid, payload, sig)).isTrue();

        String pem = Files.readString(keyFile, StandardCharsets.UTF_8);
        LocalEd25519KeyProvider fromPem = LocalEd25519KeyProvider.fromPem(pem);
        assertThat(fromPem.activeSigningKey("attestation").kid()).isEqualTo(kid);
        assertThat(fromPem.verify(kid, payload, sig)).isTrue();

        // Mismatched PKCS#8 private key and X.509 public key are rejected
        KeyPair kp1 = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        KeyPair kp2 = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        assertThatThrownBy(() -> LocalEd25519KeyProvider.fromPkcs8AndX509(
                kp1.getPrivate().getEncoded(), kp2.getPublic().getEncoded()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("do not match");
    }

    @Test
    void defaultKeyProviderMethodsThrowUnsupportedAndLocalProviderWrapsAndUnwrapsDeks() {
        KeyProvider bareProvider = new KeyProvider() {
            @Override public SigningKey activeSigningKey(String scope) { return null; }
            @Override public List<PublicJwk> verificationKeys() { return List.of(); }
            @Override public byte[] sign(String kid, byte[] canonicalBytes) { return new byte[0]; }
            @Override public boolean verify(String kid, byte[] canonicalBytes, byte[] signature) { return false; }
        };
        byte[] aad = "tenant-aad".getBytes(StandardCharsets.UTF_8);
        assertThatThrownBy(() -> bareProvider.issueDataKey("secrets", aad))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> bareProvider.unwrapDataKey("k1", new byte[]{1}, aad))
                .isInstanceOf(UnsupportedOperationException.class);

        LocalEd25519KeyProvider provider = LocalEd25519KeyProvider.ephemeral();
        KeyProvider.WrappedDek wrapped = provider.issueDataKey("secrets", aad);
        assertThat(wrapped.kid()).isEqualTo(provider.activeSigningKey("secrets").kid());
        assertThat(wrapped.algorithm()).isEqualTo("AES-256-GCM");
        assertThat(wrapped.plaintextDek()).hasSize(32);
        assertThat(provider.unwrapDataKey(wrapped.kid(), wrapped.encryptedDek(), aad))
                .isEqualTo(wrapped.plaintextDek());

        // Wrong AAD, unknown kid, and rotated verify-only key fail
        assertThatThrownBy(() -> provider.unwrapDataKey(wrapped.kid(), wrapped.encryptedDek(),
                "wrong-aad".getBytes(StandardCharsets.UTF_8)))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> provider.unwrapDataKey("unknown-kid", wrapped.encryptedDek(), aad))
                .isInstanceOf(IllegalArgumentException.class);
        provider.rotateKey();
        assertThatThrownBy(() -> provider.unwrapDataKey(wrapped.kid(), wrapped.encryptedDek(), aad))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("verify-only");

        byte[] enc = new byte[]{1, 2, 3};
        byte[] plain = new byte[]{4, 5, 6};
        KeyProvider.WrappedDek dek = new KeyProvider.WrappedDek("kms-1", "AES-256-GCM", enc, plain);
        enc[0] = 99;
        plain[0] = 88;
        assertThat(dek.encryptedDek()).containsExactly(1, 2, 3);
        assertThat(dek.plaintextDek()).containsExactly(4, 5, 6);
    }

    @Test
    void retainsRetiredVerifyOnlyPublicKeysAcrossPemRotationsAndRestarts(@TempDir Path tempDir) throws Exception {
        Path keyFile = tempDir.resolve("keys").resolve("attestation-ring.pem");
        LocalEd25519KeyProvider provider = LocalEd25519KeyProvider.loadOrGenerate(keyFile);
        String kid1 = provider.activeSigningKey("attestation").kid();
        byte[] payload1 = "attestation-v1".getBytes(StandardCharsets.UTF_8);
        byte[] sig1 = provider.sign(kid1, payload1);

        String kid2 = provider.rotateKey().kid();
        byte[] payload2 = "attestation-v2".getBytes(StandardCharsets.UTF_8);
        byte[] sig2 = provider.sign(kid2, payload2);

        String kid3 = provider.rotateKey().kid();
        byte[] payload3 = "attestation-v3".getBytes(StandardCharsets.UTF_8);
        byte[] sig3 = provider.sign(kid3, payload3);

        // Reload from disk and verify entire 3-key ring survived restart
        LocalEd25519KeyProvider reloaded = LocalEd25519KeyProvider.loadOrGenerate(keyFile);
        assertThat(reloaded.activeSigningKey("attestation").kid()).isEqualTo(kid3);
        List<KeyProvider.PublicJwk> keys = reloaded.verificationKeys();
        assertThat(keys).hasSize(3);
        assertThat(keys.get(0).kid()).isEqualTo(kid3);
        assertThat(keys.get(0).status()).isEqualTo(KeyProvider.STATUS_ACTIVE);
        assertThat(keys.stream().skip(1).map(KeyProvider.PublicJwk::kid))
                .containsExactlyInAnyOrder(kid1, kid2);
        assertThat(keys.stream().skip(1).map(KeyProvider.PublicJwk::status))
                .containsOnly(KeyProvider.STATUS_VERIFY_ONLY);

        assertThat(reloaded.verify(kid1, payload1, sig1)).isTrue();
        assertThat(reloaded.verify(kid2, payload2, sig2)).isTrue();
        assertThat(reloaded.verify(kid3, payload3, sig3)).isTrue();
        assertThatThrownBy(() -> reloaded.sign(kid1, payload1))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("verify-only");

        // Duplicate PUBLIC KEY block matching the active key must never downgrade active key to verify-only
        String pem = Files.readString(keyFile, StandardCharsets.UTF_8);
        int firstPubStart = pem.indexOf("-----BEGIN PUBLIC KEY-----");
        int firstPubEnd = pem.indexOf("-----END PUBLIC KEY-----") + "-----END PUBLIC KEY-----".length();
        String duplicatedActivePem = pem + "\n" + pem.substring(firstPubStart, firstPubEnd) + "\n";
        LocalEd25519KeyProvider fromDup = LocalEd25519KeyProvider.fromPem(duplicatedActivePem);
        assertThat(fromDup.verificationKeys()).hasSize(3);
        assertThat(fromDup.verificationKeys().get(0).kid()).isEqualTo(kid3);
        assertThat(fromDup.verificationKeys().get(0).status()).isEqualTo(KeyProvider.STATUS_ACTIVE);
        byte[] postDupSig = fromDup.sign(kid3, payload3);
        assertThat(fromDup.verify(kid3, payload3, postDupSig)).isTrue();
    }

    @Test
    void rotateKeyLeavesInMemoryStateIntactWhenPemPersistenceFails(@TempDir Path tempDir) throws Exception {
        Path keyFile = tempDir.resolve("keys").resolve("attestation.pem");
        LocalEd25519KeyProvider provider = LocalEd25519KeyProvider.loadOrGenerate(keyFile);
        String originalKid = provider.activeSigningKey("attestation").kid();

        // Replace file with a non-empty directory so Files.move(..., REPLACE_EXISTING) fails with IOException
        Files.delete(keyFile);
        Files.createDirectories(keyFile);
        Files.writeString(keyFile.resolve("blocker.txt"), "keep-dir-non-empty", StandardCharsets.UTF_8);

        assertThatThrownBy(provider::rotateKey)
                .isInstanceOf(java.io.UncheckedIOException.class);
        assertThat(provider.activeSigningKey("attestation").kid()).isEqualTo(originalKid);
        assertThat(provider.verificationKeys()).hasSize(1);
    }
}
