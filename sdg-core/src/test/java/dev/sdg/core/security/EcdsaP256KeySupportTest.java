package dev.sdg.core.security;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PublicKey;
import java.security.spec.ECGenParameterSpec;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class EcdsaP256KeySupportTest {

    @Test
    void generatesSignsVerifiesDecodesAndValidatesP256Keys() throws Exception {
        KeyPair kp = EcdsaP256KeySupport.generateKeyPair();
        EcdsaP256KeySupport.verifyKeyPairConsistency(kp);

        KeyPair decoded = EcdsaP256KeySupport.decodeKeyPair(
                kp.getPrivate().getEncoded(), kp.getPublic().getEncoded());
        EcdsaP256KeySupport.verifyKeyPairConsistency(decoded);

        KeyProvider.PublicJwk jwk = EcdsaP256KeySupport.toPublicJwk(kp.getPublic(), null);
        assertThat(jwk.kty()).isEqualTo("EC");
        assertThat(jwk.crv()).isEqualTo("P-256");
        assertThat(jwk.alg()).isEqualTo("ES256");
        assertThat(jwk.status()).isEqualTo(KeyProvider.STATUS_ACTIVE);

        PublicKey reconstructed = EcdsaP256KeySupport.publicKeyFromBase64Url(jwk.x(), jwk.y());
        byte[] payload = "p256-attestation".getBytes(StandardCharsets.UTF_8);
        byte[] sig = EcdsaP256KeySupport.sign(kp.getPrivate(), payload);
        assertThat(sig).hasSize(64);
        assertThat(EcdsaP256KeySupport.verify(reconstructed, payload, sig)).isTrue();
        assertThat(EcdsaP256KeySupport.verify(reconstructed, "other".getBytes(StandardCharsets.UTF_8), sig)).isFalse();
        assertThat(EcdsaP256KeySupport.verify(null, payload, sig)).isFalse();
        assertThat(EcdsaP256KeySupport.verify(reconstructed, null, sig)).isFalse();
        assertThat(EcdsaP256KeySupport.verify(reconstructed, payload, null)).isFalse();
        assertThat(EcdsaP256KeySupport.verify(reconstructed, payload, new byte[10])).isFalse();

        // Rejects mismatched keypair and non-P256 / Ed25519 keys
        KeyPair otherKp = EcdsaP256KeySupport.generateKeyPair();
        assertThatThrownBy(() -> EcdsaP256KeySupport.verifyKeyPairConsistency(
                new KeyPair(otherKp.getPublic(), kp.getPrivate())))
                .isInstanceOf(IllegalArgumentException.class);

        KeyPair edKp = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        assertThatThrownBy(() -> EcdsaP256KeySupport.extractCoordinates(edKp.getPublic()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(EcdsaP256KeySupport.verify(edKp.getPublic(), payload, sig)).isFalse();

        KeyPairGenerator p384 = KeyPairGenerator.getInstance("EC");
        p384.initialize(new ECGenParameterSpec("secp384r1"));
        assertThatThrownBy(() -> EcdsaP256KeySupport.extractCoordinates(p384.generateKeyPair().getPublic()))
                .isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> EcdsaP256KeySupport.decodeKeyPair(new byte[]{1}, new byte[]{2}))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> EcdsaP256KeySupport.publicKeyFromBase64Url("", jwk.y()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> EcdsaP256KeySupport.publicKeyFromBase64Url(jwk.x(), " "))
                .isInstanceOf(IllegalArgumentException.class);
        String shortB64 = Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[16]);
        assertThatThrownBy(() -> EcdsaP256KeySupport.publicKeyFromBase64Url(shortB64, jwk.y()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> EcdsaP256KeySupport.computeJwkThumbprint(null, jwk.y()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> EcdsaP256KeySupport.computeJwkThumbprint(jwk.x(), ""))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
