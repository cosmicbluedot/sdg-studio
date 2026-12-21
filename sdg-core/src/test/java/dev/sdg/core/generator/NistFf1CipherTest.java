package dev.sdg.core.generator;

import dev.sdg.core.config.FpeAlgorithm;
import dev.sdg.core.config.FpeColumnConfig;
import dev.sdg.core.generator.DataMasker.MaskStrategy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.dataformat.yaml.YAMLMapper;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Verifies {@link NistFf1Cipher} and {@link FormatPreservingCipher} against official NIST SP 800-38G
 * FF1 (AES-128, AES-192, AES-256) CAVP test vectors, wide-radix encodings, strict bijection,
 * format preservation, and {@link FpeAlgorithm#LEGACY_FEISTEL} backward compatibility.
 */
class NistFf1CipherTest {

    private static final HexFormat HEX = HexFormat.of();

    /**
     * Official NIST SP 800-38G FF1 Sample Vectors 1–9 (AES-128, AES-192, AES-256; radix 10 &amp; radix 36;
     * empty and non-empty tweaks).
     */
    @ParameterizedTest(name = "NIST FF1 {0} (radix={2})")
    @CsvSource({
            "Sample1-AES128-R10-NoTweak,  2B7E151628AED2A6ABF7158809CF4F3C,                                 10, '',                       0123456789,          2433477484",
            "Sample2-AES128-R10-Tweak,    2B7E151628AED2A6ABF7158809CF4F3C,                                 10, 39383736353433323130,     0123456789,          6124200773",
            "Sample3-AES128-R36-Tweak,    2B7E151628AED2A6ABF7158809CF4F3C,                                 36, 3737373770717273373737,   0123456789abcdefghi, a9tv40mll9kdu509eum",
            "Sample4-AES192-R10-NoTweak,  2B7E151628AED2A6ABF7158809CF4F3CEF4359D8D580AA4F,                 10, '',                       0123456789,          2830668132",
            "Sample5-AES192-R10-Tweak,    2B7E151628AED2A6ABF7158809CF4F3CEF4359D8D580AA4F,                 10, 39383736353433323130,     0123456789,          2496655549",
            "Sample6-AES192-R36-Tweak,    2B7E151628AED2A6ABF7158809CF4F3CEF4359D8D580AA4F,                 36, 3737373770717273373737,   0123456789abcdefghi, xbj3kv35jrawxv32ysr",
            "Sample7-AES256-R10-NoTweak,  2B7E151628AED2A6ABF7158809CF4F3CEF4359D8D580AA4F7F036D6F04FC6A94, 10, '',                       0123456789,          6657667009",
            "Sample8-AES256-R10-Tweak,    2B7E151628AED2A6ABF7158809CF4F3CEF4359D8D580AA4F7F036D6F04FC6A94, 10, 39383736353433323130,     0123456789,          1001623463",
            "Sample9-AES256-R36-Tweak,    2B7E151628AED2A6ABF7158809CF4F3CEF4359D8D580AA4F7F036D6F04FC6A94, 36, 3737373770717273373737,   0123456789abcdefghi, xs8a0azh2avyalyzuwd"
    })
    void matchesOfficialNistSp80038gFf1TestVectors(
            String label,
            String keyHex,
            int radix,
            String tweakHex,
            String plaintextStr,
            String expectedCiphertextStr
    ) {
        byte[] key = HEX.parseHex(keyHex);
        byte[] tweak = tweakHex.isEmpty() ? new byte[0] : HEX.parseHex(tweakHex);
        byte[] pt = decodeAlphaNumDigits(plaintextStr, radix);
        byte[] expectedCt = decodeAlphaNumDigits(expectedCiphertextStr, radix);

        NistFf1Cipher cipher = new NistFf1Cipher(key);
        assertThat(cipher.keyBitLength()).isEqualTo(key.length * 8);

        byte[] actualCt = cipher.encryptDigits(radix, pt, tweak);
        assertThat(encodeAlphaNumDigits(actualCt))
                .as("FF1 encrypt vector %s", label)
                .isEqualTo(expectedCiphertextStr);
        assertThat(actualCt).isEqualTo(expectedCt);

        byte[] decrypted = cipher.decryptDigits(radix, actualCt, tweak);
        assertThat(encodeAlphaNumDigits(decrypted))
                .as("FF1 decrypt vector %s", label)
                .isEqualTo(plaintextStr);
        assertThat(decrypted).isEqualTo(pt);

        // Also verify short[] overload produces identical ciphertext on narrow radices
        short[] ptShorts = new short[pt.length];
        for (int i = 0; i < pt.length; i++) ptShorts[i] = (short) (pt[i] & 0xFF);
        short[] ctShorts = cipher.encryptDigits(radix, ptShorts, tweak);
        for (int i = 0; i < ctShorts.length; i++) {
            assertThat(ctShorts[i] & 0xFFFF).isEqualTo(expectedCt[i] & 0xFF);
        }
        assertThat(cipher.decryptDigits(radix, ctShorts, tweak)).isEqualTo(ptShorts);
    }

    @Test
    void supportsWideRadicesUpTo65536AndNullTweaks() {
        byte[] key256 = HEX.parseHex("2B7E151628AED2A6ABF7158809CF4F3CEF4359D8D580AA4F7F036D6F04FC6A94");
        NistFf1Cipher cipher = new NistFf1Cipher(key256);

        // Radix 1000, length 2 (1000^2 = 1,000,000)
        short[] pt1000 = {123, 999};
        short[] ct1000 = cipher.encryptDigits(1000, pt1000, "wide-1000".getBytes(StandardCharsets.UTF_8));
        assertThat(ct1000).hasSize(2).isNotEqualTo(pt1000);
        for (short s : ct1000) {
            assertThat(s & 0xFFFF).isBetween(0, 999);
        }
        assertThat(cipher.decryptDigits(1000, ct1000, "wide-1000".getBytes(StandardCharsets.UTF_8))).isEqualTo(pt1000);

        // Radix 65536, length 4 including high unsigned 16-bit values (> 32767)
        short[] pt65536 = {0, 1, (short) 40_000, (short) 65_535};
        short[] ct65536 = cipher.encryptDigits(65_536, pt65536, null);
        assertThat(ct65536).hasSize(4).isNotEqualTo(pt65536);
        assertThat(cipher.decryptDigits(65_536, ct65536, null)).isEqualTo(pt65536);

        // Radix 256 boundary (unsigned bytes > 127)
        byte[] pt256 = {0, 127, (byte) 200, (byte) 255};
        byte[] ct256 = cipher.encryptDigits(256, pt256, null);
        assertThat(ct256).hasSize(4).isNotEqualTo(pt256);
        assertThat(cipher.decryptDigits(256, ct256, null)).isEqualTo(pt256);
    }

    @Test
    void validatesKeyRadixDomainLengthAndBounds() {
        assertThatThrownBy(() -> new NistFf1Cipher(null)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new NistFf1Cipher(new byte[15])).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new NistFf1Cipher(new byte[20])).isInstanceOf(IllegalArgumentException.class);

        NistFf1Cipher cipher = NistFf1Cipher.fromSeedAndSalt(42L, "unit-salt");
        assertThat(cipher.keyBitLength()).isEqualTo(256);
        assertThat(NistFf1Cipher.meetsMinDomain(1, 10)).isFalse();
        assertThat(NistFf1Cipher.meetsMinDomain(65_537, 2)).isFalse();
        assertThat(NistFf1Cipher.meetsMinDomain(10, 1)).isFalse();
        assertThat(NistFf1Cipher.meetsMinDomain(10, 5)).isFalse();
        assertThat(NistFf1Cipher.meetsMinDomain(10, 6)).isTrue();
        assertThat(NistFf1Cipher.meetsMinDomain(2, 19)).isFalse();
        assertThat(NistFf1Cipher.meetsMinDomain(2, 20)).isTrue();

        assertThatThrownBy(() -> cipher.encryptDigits(1, new byte[]{0, 0}, null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> cipher.encryptDigits(257, new byte[]{0, 0}, null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> cipher.encryptDigits(10, new byte[]{1, 2, 3, 4, 5}, null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> cipher.encryptDigits(10, new byte[]{0, 1, 2, 3, 4, 10}, null)).isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> cipher.encryptDigits(1, new short[]{0, 0}, null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> cipher.encryptDigits(65_537, new short[]{0, 0}, null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> cipher.encryptDigits(10, new short[]{1, 2, 3}, null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> cipher.encryptDigits(10, new short[]{0, 1, 2, 3, 4, 10}, null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> cipher.encryptDigits(1000, new short[]{0, 1000}, null)).isInstanceOf(IllegalArgumentException.class);

        assertThat(cipher.encryptIndex(0L, 1L, null)).isZero();
        assertThat(cipher.decryptIndex(0L, 1L, null)).isZero();
        assertThat(cipher.encryptBigIndex(BigInteger.ZERO, BigInteger.ONE, null)).isEqualTo(BigInteger.ZERO);
        assertThat(cipher.decryptBigIndex(BigInteger.ZERO, BigInteger.ONE, null)).isEqualTo(BigInteger.ZERO);
        assertThatThrownBy(() -> cipher.encryptIndex(-1L, 10L, null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> cipher.encryptIndex(10L, 10L, null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> cipher.encryptBigIndex(BigInteger.valueOf(-1), BigInteger.TEN, null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> cipher.encryptBigIndex(BigInteger.TEN, BigInteger.TEN, null)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void enforcesBijectionAndInvertibilityAcrossSmallLargeAndHugeDomains() {
        byte[] key = HEX.parseHex("2B7E151628AED2A6ABF7158809CF4F3C");
        FormatPreservingCipher cipher = FormatPreservingCipher.ff1(key);
        assertThat(cipher.algorithm()).isEqualTo(FpeAlgorithm.FF1);

        // Exhaustive bijection on small fallback domains (< 1,000,000)
        for (long domain : new long[]{2, 7, 17, 100, 1000}) {
            Set<Long> seen = new HashSet<>();
            for (long x = 0; x < domain; x++) {
                long y = cipher.encryptIndex(x, domain, "small-" + domain);
                assertThat(y).isBetween(0L, domain - 1L);
                assertThat(seen.add(y)).isTrue();
                assertThat(cipher.decryptIndex(y, domain, "small-" + domain)).isEqualTo(x);
            }
            assertThat(seen).hasSize((int) domain);
        }

        // Collision-free sample + parity between long and BigInteger APIs on FF1 cycle-walking domains (>= 1,000,000)
        long ff1Domain = 1_000_003L;
        Set<Long> ff1Seen = new HashSet<>();
        for (long x = 0; x < 2_000; x++) {
            long y = cipher.encryptIndex(x, ff1Domain, "large");
            BigInteger yBig = cipher.encryptBigIndex(BigInteger.valueOf(x), BigInteger.valueOf(ff1Domain), "large");
            assertThat(y).isBetween(0L, ff1Domain - 1L).isEqualTo(yBig.longValueExact());
            assertThat(ff1Seen.add(y)).isTrue();
            assertThat(cipher.decryptIndex(y, ff1Domain, "large")).isEqualTo(x);
        }

        // Huge domain > Long.MAX_VALUE (10^30)
        BigInteger hugeDomain = BigInteger.TEN.pow(30);
        BigInteger hugeVal = new BigInteger("987654321098765432109876543210");
        BigInteger hugeEnc1 = cipher.encryptBigIndex(hugeVal, hugeDomain, "huge-a");
        BigInteger hugeEnc2 = cipher.encryptBigIndex(hugeVal, hugeDomain, "huge-b");
        assertThat(hugeEnc1).isNotEqualTo(hugeVal).isNotEqualTo(hugeEnc2);
        assertThat(hugeEnc1).isGreaterThanOrEqualTo(BigInteger.ZERO).isLessThan(hugeDomain);
        assertThat(cipher.decryptBigIndex(hugeEnc1, hugeDomain, "huge-a")).isEqualTo(hugeVal);
        assertThat(cipher.decryptBigIndex(hugeEnc2, hugeDomain, "huge-b")).isEqualTo(hugeVal);
    }

    @Test
    void preservesFormatsForSsnPanIbanAndMixedAlphanumericWithRawAesKey() {
        byte[] aes256 = HEX.parseHex("2B7E151628AED2A6ABF7158809CF4F3CEF4359D8D580AA4F7F036D6F04FC6A94");
        FormatPreservingCipher cipher = FormatPreservingCipher.ff1(aes256);

        // SSN (9 digits -> native radix-10 FF1)
        String ssn = "123-45-6789";
        String encSsn = cipher.encryptFormat(ssn, "ssn", 0, 0);
        assertThat(encSsn).matches("\\d{3}-\\d{2}-\\d{4}").isNotEqualTo(ssn);
        assertThat(cipher.decryptFormat(encSsn, "ssn", 0, 0)).isEqualTo(ssn);

        // PAN with BIN preserved + Luhn check digit (9 active payload digits -> native radix-10 FF1)
        FpeColumnConfig panCfg = FpeColumnConfig.of("pan", 6, 0);
        String pan = "4111-1111-1111-1111";
        String encPan = cipher.encryptCreditCard(pan, panCfg, "FPE_CREDIT_CARD");
        assertThat(encPan).startsWith("4111-11").hasSize(pan.length()).isNotEqualTo(pan);
        assertThat(RegulatoryIdGenerator.isValidLuhn(encPan.replaceAll("[^0-9]", ""))).isTrue();
        assertThat(cipher.decryptCreditCard(encPan, panCfg, "FPE_CREDIT_CARD")).isEqualTo(pan);

        // IBAN with mod-97 check digits (numeric DE BBAN -> native radix-10 FF1; mixed GB BBAN -> binary FF1)
        for (String iban : new String[]{"DE89 3704 0044 0532 0130 00", "GB82 WEST 1234 5698 7654 32"}) {
            String encIban = cipher.encryptIban(iban, FpeColumnConfig.EMPTY, "FPE_IBAN");
            assertThat(encIban).hasSize(iban.length()).startsWith(iban.substring(0, 2)).isNotEqualTo(iban);
            assertThat(RegulatoryIdGenerator.isValidIban(encIban)).isTrue();
            assertThat(cipher.decryptIban(encIban, FpeColumnConfig.EMPTY, "FPE_IBAN")).isEqualTo(iban);
        }

        // Mixed-radix alphanumeric code (domain > 10^14 -> binary FF1 cycle walking)
        String code = "Cust-AbC-90210";
        String encCode = cipher.encryptFormat(code, "code", 0, 0);
        assertThat(encCode).matches("[A-Z][a-z]{3}-[A-Z][a-z][A-Z]-\\d{5}").isNotEqualTo(code);
        assertThat(cipher.decryptFormat(encCode, "code", 0, 0)).isEqualTo(code);

        // Uniform uppercase letters (6 letters -> 26^6 > 308M -> native radix-26 FF1)
        String alpha = "ABCDEF";
        String encAlpha = cipher.encryptFormat(alpha, "alpha", 0, 0);
        assertThat(encAlpha).matches("[A-Z]{6}").isNotEqualTo(alpha);
        assertThat(cipher.decryptFormat(encAlpha, "alpha", 0, 0)).isEqualTo(alpha);
    }

    @Test
    void preservesLegacyFeistelCompatibilityAndYamlAlgorithmSelection() throws Exception {
        FormatPreservingCipher ff1 = new FormatPreservingCipher(42L, "compat-salt", FpeAlgorithm.FF1);
        FormatPreservingCipher legacy = new FormatPreservingCipher(42L, "compat-salt", FpeAlgorithm.LEGACY_FEISTEL);
        assertThat(ff1.algorithm()).isEqualTo(FpeAlgorithm.FF1);
        assertThat(legacy.algorithm()).isEqualTo(FpeAlgorithm.LEGACY_FEISTEL);
        assertThat(new FormatPreservingCipher(42L, null, null).algorithm()).isEqualTo(FpeAlgorithm.FF1);

        // Exercise ALL legacy code paths: small domain, medium domain (> 2^24), huge BigInteger domain (> 2^60), format, PAN, IBAN
        for (long domain : new long[]{2, 17, 1000, 50_000_000L, (1L << 61) + 7L}) {
            long x = domain > 100 ? 123L : 1L;
            long y = legacy.encryptIndex(x, domain, "tweak");
            assertThat(y).isBetween(0L, domain - 1L);
            assertThat(legacy.decryptIndex(y, domain, "tweak")).isEqualTo(x);
        }
        assertThat(legacy.encryptIndex(0L, 1L, "t")).isZero();
        assertThat(legacy.decryptIndex(0L, 1L, "t")).isZero();
        assertThat(legacy.encryptBigIndex(BigInteger.ZERO, BigInteger.ONE, "t")).isEqualTo(BigInteger.ZERO);
        assertThat(legacy.decryptBigIndex(BigInteger.ZERO, BigInteger.ONE, "t")).isEqualTo(BigInteger.ZERO);
        assertThatThrownBy(() -> legacy.encryptIndex(-1L, 10L, "t")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> legacy.decryptIndex(10L, 10L, "t")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> legacy.encryptBigIndex(BigInteger.valueOf(-1), BigInteger.TEN, "t")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> legacy.decryptBigIndex(BigInteger.TEN, BigInteger.TEN, "t")).isInstanceOf(IllegalArgumentException.class);

        BigInteger bigDomain = BigInteger.TEN.pow(24);
        BigInteger bigX = new BigInteger("123456789012345678901234");
        BigInteger legacyBigY = legacy.encryptBigIndex(bigX, bigDomain, "legacy-big");
        assertThat(legacy.decryptBigIndex(legacyBigY, bigDomain, "legacy-big")).isEqualTo(bigX);
        assertThat(legacyBigY).isNotEqualTo(ff1.encryptBigIndex(bigX, bigDomain, "legacy-big"));

        // DataMasker dispatches per-column algorithm cleanly
        DataMasker masker = new DataMasker(42L, Locale.US, "compat-salt");
        FpeColumnConfig ff1Cfg = FpeColumnConfig.of("ssn-tweak", 0, 0);
        ff1Cfg.setAlgorithm(FpeAlgorithm.FF1);
        FpeColumnConfig legacyCfg = FpeColumnConfig.of("ssn-tweak", 0, 0);
        legacyCfg.setAlgorithm(FpeAlgorithm.LEGACY_FEISTEL);

        String ssn = "123-45-6789";
        String maskedFf1 = (String) masker.maskValue(ssn, null, MaskStrategy.FPE_SSN, ff1Cfg);
        String maskedLegacy = (String) masker.maskValue(ssn, null, MaskStrategy.FPE_SSN, legacyCfg);
        assertThat(maskedFf1).isNotEqualTo(maskedLegacy);
        assertThat(masker.unmaskValue(maskedFf1, MaskStrategy.FPE_SSN, ff1Cfg)).isEqualTo(ssn);
        assertThat(masker.unmaskValue(maskedLegacy, MaskStrategy.FPE_SSN, legacyCfg)).isEqualTo(ssn);
        assertThat(maskedLegacy).isEqualTo(legacy.encryptFormat(ssn, "ssn-tweak#SSN", 0, 0));

        // YAML serialization/deserialization backward compatibility
        YAMLMapper yaml = new YAMLMapper();
        FpeColumnConfig withoutAlgo = yaml.readValue("tweak: card-domain\npreservePrefix: 6\n", FpeColumnConfig.class);
        assertThat(withoutAlgo.getAlgorithm()).isNull();
        assertThat(withoutAlgo.effectiveAlgorithm()).isEqualTo(FpeAlgorithm.FF1);

        FpeColumnConfig withLegacy = yaml.readValue("tweak: legacy-ssn\nalgorithm: LEGACY_FEISTEL\n", FpeColumnConfig.class);
        assertThat(withLegacy.getAlgorithm()).isEqualTo(FpeAlgorithm.LEGACY_FEISTEL);
        assertThat(withLegacy.effectiveAlgorithm()).isEqualTo(FpeAlgorithm.LEGACY_FEISTEL);
    }

    private static byte[] decodeAlphaNumDigits(String s, int radix) {
        byte[] digits = new byte[s.length()];
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            int v = (c >= '0' && c <= '9') ? (c - '0') : (Character.toLowerCase(c) - 'a' + 10);
            if (v < 0 || v >= radix) {
                throw new IllegalArgumentException("Bad char '" + c + "' for radix " + radix);
            }
            digits[i] = (byte) v;
        }
        return digits;
    }

    private static String encodeAlphaNumDigits(byte[] digits) {
        StringBuilder sb = new StringBuilder(digits.length);
        for (byte b : digits) {
            int v = b & 0xFF;
            sb.append(v < 10 ? (char) ('0' + v) : (char) ('a' + v - 10));
        }
        return sb.toString();
    }
}
