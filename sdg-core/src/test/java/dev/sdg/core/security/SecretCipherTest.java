package dev.sdg.core.security;

import org.junit.jupiter.api.Test;

import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SecretCipherTest {

    @Test
    void encryptsAndDecryptsWithFreshNoncesAndAadBinding() {
        SecretCipher cipher = SecretCipher.fromKeyMaterial("super-strong-enterprise-master-passphrase");
        assertThat(cipher.isEnabled()).isTrue();

        String ct1 = cipher.encrypt("whsec_abc1234567890", "banking:wh-1");
        String ct2 = cipher.encrypt("whsec_abc1234567890", "banking:wh-1");

        assertThat(ct1).startsWith(SecretCipher.PREFIX_V1);
        assertThat(ct1).isNotEqualTo(ct2); // fresh 96-bit IV every encryption
        assertThat(cipher.decrypt(ct1, "banking:wh-1")).isEqualTo("whsec_abc1234567890");
        assertThat(cipher.decrypt(ct2, "banking:wh-1")).isEqualTo("whsec_abc1234567890");

        // Swapping ciphertext to another record's AAD must fail authentication
        assertThatThrownBy(() -> cipher.decrypt(ct1, "other-project:wh-2"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("decrypt");

        // Wrong key fails authentication
        SecretCipher wrongKey = SecretCipher.fromKeyMaterial("different-key");
        assertThatThrownBy(() -> wrongKey.decrypt(ct1, "banking:wh-1"))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void supportsExact256BitBase64KeysAndLegacyPlaintextReads() {
        byte[] raw32 = new byte[32];
        for (int i = 0; i < 32; i++) raw32[i] = (byte) (i + 7);
        SecretCipher cipher = SecretCipher.fromKeyMaterial("base64:" + Base64.getEncoder().encodeToString(raw32));

        String ct = cipher.encrypt("whsec_live_secret", "proj:1");
        assertThat(cipher.decrypt(ct, "proj:1")).isEqualTo("whsec_live_secret");
        // Legacy unencrypted row remains transparently readable
        assertThat(cipher.decrypt("whsec_legacy_plaintext", "proj:1")).isEqualTo("whsec_legacy_plaintext");

        // Noop cipher fails loudly if asked to decrypt enc:v1: payload
        assertThat(SecretCipher.noop().isEnabled()).isFalse();
        assertThat(SecretCipher.noop().encrypt("whsec_plain", "p:1")).isEqualTo("whsec_plain");
        assertThatThrownBy(() -> SecretCipher.noop().decrypt(ct, "proj:1"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("SDG_ENCRYPTION_KEY");
    }
}
