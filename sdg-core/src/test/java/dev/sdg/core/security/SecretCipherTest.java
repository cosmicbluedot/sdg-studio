package dev.sdg.core.security;

import org.junit.jupiter.api.Test;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SecretCipherTest {

    @Test
    void encryptsWithVersionedV2EnvelopeFreshNoncesAndAadBinding() {
        SecretCipher cipher = SecretCipher.fromKeyMaterial("super-strong-enterprise-master-passphrase");
        assertThat(cipher.isEnabled()).isTrue();
        assertThat(cipher.keyId()).isEqualTo(SecretCipher.DEFAULT_KEY_ID);

        String ct1 = cipher.encrypt("whsec_abc1234567890", "banking:wh-1");
        String ct2 = cipher.encrypt("whsec_abc1234567890", "banking:wh-1");

        assertThat(ct1).startsWith(SecretCipher.PREFIX_V2 + SecretCipher.DEFAULT_KEY_ID + ":");
        assertThat(SecretCipher.isEncrypted(ct1)).isTrue();
        assertThat(SecretCipher.extractKeyId(ct1)).isEqualTo(SecretCipher.DEFAULT_KEY_ID);
        assertThat(ct1).isNotEqualTo(ct2); // fresh 96-bit IV every encryption
        assertThat(cipher.decrypt(ct1, "banking:wh-1")).isEqualTo("whsec_abc1234567890");
        assertThat(cipher.decrypt(ct2, "banking:wh-1")).isEqualTo("whsec_abc1234567890");

        // Swapping ciphertext to another record's AAD must fail authentication
        assertThatThrownBy(() -> cipher.decrypt(ct1, "other-project:wh-2"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("decrypt");

        // Tampering with envelope kid in enc:v2:<kid>:<b64> must fail GCM authentication
        String tamperedKid = ct1.replaceFirst(SecretCipher.DEFAULT_KEY_ID, "spoofed-kid");
        assertThatThrownBy(() -> cipher.decrypt(tamperedKid, "banking:wh-1"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("decrypt");

        // Wrong key fails authentication
        SecretCipher wrongKey = SecretCipher.fromKeyMaterial("different-key");
        assertThatThrownBy(() -> wrongKey.decrypt(ct1, "banking:wh-1"))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void supportsCustomKeyIdAndRejectsInvalidKeyIds() {
        SecretCipher cipher = SecretCipher.fromKeyMaterial("passphrase-for-kms", "kms-prod-2026.v1");
        assertThat(cipher.keyId()).isEqualTo("kms-prod-2026.v1");

        String ct = cipher.encrypt("db-password-secret", "proj:db");
        assertThat(ct).startsWith("enc:v2:kms-prod-2026.v1:");
        assertThat(SecretCipher.extractKeyId(ct)).isEqualTo("kms-prod-2026.v1");
        assertThat(cipher.decrypt(ct, "proj:db")).isEqualTo("db-password-secret");

        assertThatThrownBy(() -> SecretCipher.fromKeyMaterial("passphrase", "bad:kid"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("keyId");
    }

    @Test
    void remainsFullyBackwardCompatibleDecryptingLegacyV1Ciphertexts() throws Exception {
        String passphrase = "legacy-enterprise-passphrase";
        SecretCipher cipher = SecretCipher.fromKeyMaterial(passphrase);

        // Construct an authentic legacy enc:v1:<b64> payload using v1 key derivation and AAD layout
        MessageDigest sha = MessageDigest.getInstance("SHA-256");
        sha.update("sdg-envelope-aes256-gcm-v1::".getBytes(StandardCharsets.UTF_8));
        byte[] rawKey = sha.digest(passphrase.getBytes(StandardCharsets.UTF_8));

        String legacyV1WithAad = encryptLegacyV1(rawKey, "whsec_legacy_v1_secret", "banking:wh-legacy");
        String legacyV1NoAad = encryptLegacyV1(rawKey, "whsec_legacy_no_aad", null);

        assertThat(SecretCipher.isEncrypted(legacyV1WithAad)).isTrue();
        assertThat(SecretCipher.extractKeyId(legacyV1WithAad)).isNull();
        assertThat(cipher.encrypt(legacyV1WithAad, "banking:wh-legacy")).isEqualTo(legacyV1WithAad);
        assertThat(cipher.decrypt(legacyV1WithAad, "banking:wh-legacy")).isEqualTo("whsec_legacy_v1_secret");
        assertThat(cipher.decrypt(legacyV1NoAad, null)).isEqualTo("whsec_legacy_no_aad");

        // Wrong AAD on legacy v1 still fails authentication
        assertThatThrownBy(() -> cipher.decrypt(legacyV1WithAad, "wrong:aad"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("decrypt");

        // Noop cipher fails loudly on legacy v1 as well as v2
        assertThatThrownBy(() -> SecretCipher.noop().decrypt(legacyV1WithAad, "banking:wh-legacy"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("SDG_ENCRYPTION_KEY");
    }

    @Test
    void supportsExact256BitBase64KeysLegacyPlaintextAndRejectsMalformedV2() {
        byte[] raw32 = new byte[32];
        for (int i = 0; i < 32; i++) raw32[i] = (byte) (i + 7);
        SecretCipher cipher = SecretCipher.fromKeyMaterial("base64:" + Base64.getEncoder().encodeToString(raw32));

        String ct = cipher.encrypt("whsec_live_secret", "proj:1");
        assertThat(ct).startsWith("enc:v2:local-aes256-v1:");
        assertThat(cipher.decrypt(ct, "proj:1")).isEqualTo("whsec_live_secret");
        assertThat(cipher.decrypt("whsec_legacy_plaintext", "proj:1")).isEqualTo("whsec_legacy_plaintext");

        assertThat(SecretCipher.noop().isEnabled()).isFalse();
        assertThat(SecretCipher.noop().keyId()).isNull();
        assertThat(SecretCipher.noop().encrypt("whsec_plain", "p:1")).isEqualTo("whsec_plain");
        assertThatThrownBy(() -> SecretCipher.noop().decrypt(ct, "proj:1"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("SDG_ENCRYPTION_KEY");

        assertThatThrownBy(() -> cipher.decrypt("enc:v2:missing-colon", "p:1"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Malformed");
        assertThatThrownBy(() -> cipher.decrypt("enc:v2::abc", "p:1"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Malformed");
        assertThatThrownBy(() -> cipher.decrypt("enc:v2:k1:!!!not-base64!!!", "p:1"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Malformed");
    }

    @Test
    void supportsMultiKeyRotationDecryptingRetiredKeysAndLegacyV1Ciphertexts() throws Exception {
        byte[] key1 = new byte[32];
        byte[] key2 = new byte[32];
        for (int i = 0; i < 32; i++) {
            key1[i] = (byte) (i + 1);
            key2[i] = (byte) (i + 101);
        }
        SecretCipher v1Ring = SecretCipher.fromKeyring("k-2025", Map.of("k-2025", key1));
        String ctOld = v1Ring.encrypt("retired-db-secret", "proj:db");
        String legacyV1 = encryptLegacyV1(key1, "legacy-v1-secret", "proj:db");
        assertThat(ctOld).startsWith("enc:v2:k-2025:");

        // Rotate active key to k-2026 while retaining k-2025 for decryption
        SecretCipher rotated = SecretCipher.fromKeyring("k-2026", Map.of("k-2025", key1, "k-2026", key2));
        assertThat(rotated.keyId()).isEqualTo("k-2026");
        assertThat(rotated.keyIds()).containsExactlyInAnyOrder("k-2025", "k-2026");

        String ctNew = rotated.encrypt("active-db-secret", "proj:db");
        assertThat(ctNew).startsWith("enc:v2:k-2026:");
        assertThat(rotated.decrypt(ctNew, "proj:db")).isEqualTo("active-db-secret");
        assertThat(rotated.decrypt(ctOld, "proj:db")).isEqualTo("retired-db-secret");
        assertThat(rotated.decrypt(legacyV1, "proj:db")).isEqualTo("legacy-v1-secret");

        // Keyring spec parser supports base64:, hex:, raw base64, and passphrase:
        String spec = "k-2026=hex:" + HexFormat.of().formatHex(key2)
                + ",k-2025=base64:" + Base64.getEncoder().encodeToString(key1)
                + ",k-raw=" + Base64.getEncoder().encodeToString(key1);
        SecretCipher fromSpec = SecretCipher.fromKeyringSpec(spec);
        assertThat(fromSpec.keyId()).isEqualTo("k-2026");
        assertThat(fromSpec.decrypt(ctOld, "proj:db")).isEqualTo("retired-db-secret");
        assertThat(fromSpec.decrypt(ctNew, "proj:db")).isEqualTo("active-db-secret");

        assertThatThrownBy(() -> rotated.decrypt("enc:v2:missing-kid:" + Base64.getEncoder().encodeToString(new byte[36]), "proj:db"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("unknown key id");
        assertThatThrownBy(() -> SecretCipher.fromKeyringSpec("bad-entry-without-equals"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> SecretCipher.fromKeyringSpec("k1=base64:AAAA"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> SecretCipher.fromKeyring("missing", Map.of("k-2025", key1)))
                .isInstanceOf(IllegalArgumentException.class);

        // Additional keyring edge branches: empty/blank, duplicate, passphrase:, hex mismatch, config fallback
        assertThat(SecretCipher.fromKeyringSpec("   ").isEnabled()).isFalse();
        assertThat(SecretCipher.fromConfigOrEnv("fallback-passphrase", "").keyId())
                .isEqualTo(SecretCipher.DEFAULT_KEY_ID);
        assertThat(SecretCipher.fromConfigOrEnv("ignored", "k-p=passphrase:my-passphrase").keyId())
                .isEqualTo("k-p");
        assertThatThrownBy(() -> SecretCipher.fromKeyring("", Map.of("k1", key1)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> SecretCipher.fromKeyring("k1", Map.of()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> SecretCipher.fromKeyring("k1", Map.of("k1", new byte[16])))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> SecretCipher.fromKeyringSpec("k1=hex:deadbeef"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> SecretCipher.fromKeyringSpec("k1=base64:" + Base64.getEncoder().encodeToString(key1)
                + ";k1=base64:" + Base64.getEncoder().encodeToString(key2)))
                .isInstanceOf(IllegalArgumentException.class);

        // Legacy enc:v1 encrypted with key1 decrypts even when key2 is active in keyring
        SecretCipher rotatedV1 = SecretCipher.fromKeyring("k-2026", Map.of("k-2026", key2, "k-2025", key1));
        assertThat(rotatedV1.decrypt(legacyV1, "proj:db")).isEqualTo("legacy-v1-secret");
        assertThatThrownBy(() -> rotatedV1.decrypt(legacyV1, "wrong-aad"))
                .isInstanceOf(IllegalStateException.class);
    }

    private static String encryptLegacyV1(byte[] rawKey, String plaintext, String aad) throws Exception {
        byte[] iv = new byte[]{1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12};
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(rawKey, "AES"), new GCMParameterSpec(128, iv));
        if (aad != null && !aad.isEmpty()) {
            c.updateAAD(aad.getBytes(StandardCharsets.UTF_8));
        }
        byte[] enc = c.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
        byte[] combined = new byte[iv.length + enc.length];
        System.arraycopy(iv, 0, combined, 0, iv.length);
        System.arraycopy(enc, 0, combined, iv.length, enc.length);
        return SecretCipher.PREFIX_V1 + Base64.getEncoder().encodeToString(combined);
    }
}
