package dev.sdg.core.generator;

import dev.sdg.core.config.FpeColumnConfig;
import dev.sdg.core.generator.DataMasker.MaskStrategy;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class FormatPreservingCipherTest {

    @Test
    void exhaustiveBijectionAndRoundTripAcrossSmallAndOddDomains() {
        FormatPreservingCipher cipher = new FormatPreservingCipher(42L, "secret-key");
        for (long domain : new long[]{2, 7, 10, 17, 100, 1000, 1009}) {
            Set<Long> outputs = new HashSet<>();
            for (long x = 0; x < domain; x++) {
                long y = cipher.encryptIndex(x, domain, "tweak-" + domain);
                assertThat(y).isBetween(0L, domain - 1L);
                assertThat(outputs.add(y)).as("collision at domain=%d x=%d", domain, x).isTrue();
                assertThat(cipher.decryptIndex(y, domain, "tweak-" + domain)).isEqualTo(x);
            }
            assertThat(outputs).hasSize((int) domain);
        }
    }

    @Test
    void bigIntegerDomainExceeding60BitsRoundTripsAndRespectsTweaks() {
        FormatPreservingCipher cipher = new FormatPreservingCipher(99L, "big-secret");
        BigInteger domain = BigInteger.TEN.pow(24);
        BigInteger x = new BigInteger("123456789012345678901234");
        BigInteger y1 = cipher.encryptBigIndex(x, domain, "domain-a");
        BigInteger y2 = cipher.encryptBigIndex(x, domain, "domain-b");
        assertThat(y1).isNotEqualTo(x);
        assertThat(y1).isNotEqualTo(y2);
        assertThat(cipher.decryptBigIndex(y1, domain, "domain-a")).isEqualTo(x);
        assertThat(cipher.decryptBigIndex(y2, domain, "domain-b")).isEqualTo(x);
    }

    @Test
    void mixedRadixFormatPreservesClassesDelimitersAndPrefixSuffixWithoutCollisions() {
        FormatPreservingCipher cipher = new FormatPreservingCipher(7L, "fmt-salt");
        String input = "Cust-AbC-90210";
        String enc = cipher.encryptFormat(input, "acct", 0, 0);
        assertThat(enc).hasSize(input.length());
        assertThat(enc.charAt(4)).isEqualTo('-');
        assertThat(enc.charAt(8)).isEqualTo('-');
        assertThat(Character.isUpperCase(enc.charAt(0))).isTrue();
        assertThat(Character.isLowerCase(enc.charAt(1))).isTrue();
        assertThat(Character.isUpperCase(enc.charAt(5))).isTrue();
        assertThat(Character.isLowerCase(enc.charAt(6))).isTrue();
        assertThat(enc.substring(9)).matches("\\d{5}");
        assertThat(cipher.decryptFormat(enc, "acct", 0, 0)).isEqualTo(input);

        // Preserve prefix "ACC" (3 active chars) and suffix "91" (2 active chars)
        String code = "ACC-0048291";
        String maskedCode = cipher.encryptFormat(code, "acct", 3, 2);
        assertThat(maskedCode).startsWith("ACC-").endsWith("91");
        assertThat(cipher.decryptFormat(maskedCode, "acct", 3, 2)).isEqualTo(code);

        // Exhaustive bijection over 1,000 3-digit codes
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < 1000; i++) {
            String raw = String.format("X-%03d", i);
            String m = cipher.encryptFormat(raw, "short-code", 1, 0);
            assertThat(m).startsWith("X-");
            assertThat(seen.add(m)).isTrue();
            assertThat(cipher.decryptFormat(m, "short-code", 1, 0)).isEqualTo(raw);
        }
    }

    @Test
    void creditCardFpePreservesBinDelimitersLuhnAndRoundTrips() {
        DataMasker masker = new DataMasker(42L, Locale.US, "pci-salt");
        FpeColumnConfig cfg = FpeColumnConfig.of("pan-v1", 6, 0);
        String[] cards = {
                "4111-1111-1111-1111",
                "4242 4242 4242 4242",
                "5555555555554444"
        };
        for (String card : cards) {
            String masked = (String) masker.maskValue(card, null, MaskStrategy.FPE_CREDIT_CARD, cfg);
            assertThat(masked).hasSize(card.length());
            assertThat(masked).isNotEqualTo(card);
            String digitsOnly = masked.replaceAll("[^0-9]", "");
            assertThat(digitsOnly.substring(0, 6)).isEqualTo(card.replaceAll("[^0-9]", "").substring(0, 6));
            assertThat(RegulatoryIdGenerator.isValidLuhn(digitsOnly)).isTrue();
            assertThat(masker.unmaskValue(masked, MaskStrategy.FPE_CREDIT_CARD, cfg)).isEqualTo(card);
        }
    }

    @Test
    void ibanFpePreservesCountrySpacingMod97AndRoundTrips() {
        DataMasker masker = new DataMasker(42L, Locale.US, "sepa-salt");
        FpeColumnConfig cfg = FpeColumnConfig.of("iban-v1", null, null);
        String[] ibans = {
                "DE89 3704 0044 0532 0130 00",
                "GB82 WEST 1234 5698 7654 32"
        };
        for (String iban : ibans) {
            String masked = (String) masker.maskValue(iban, null, MaskStrategy.FPE_IBAN, cfg);
            assertThat(masked).hasSize(iban.length()).startsWith(iban.substring(0, 2));
            assertThat(masked).isNotEqualTo(iban);
            assertThat(RegulatoryIdGenerator.isValidIban(masked)).isTrue();
            assertThat(masker.unmaskValue(masked, MaskStrategy.FPE_IBAN, cfg)).isEqualTo(iban);
        }
    }

    @Test
    void integerFpeMaintainsCrossTypeParityAndRangeBijection() {
        DataMasker masker = new DataMasker(123L, Locale.US, "id-salt");
        FpeColumnConfig cfg = FpeColumnConfig.of("cust_id", null, null);

        Integer mInt = (Integer) masker.maskValue(1042, null, MaskStrategy.FPE_INTEGER, cfg);
        Long mLong = (Long) masker.maskValue(1042L, null, MaskStrategy.FPE_INTEGER, cfg);
        BigDecimal mDec = (BigDecimal) masker.maskValue(new BigDecimal("1042"), null, MaskStrategy.FPE_INTEGER, cfg);
        String mStr = (String) masker.maskValue("1042", null, MaskStrategy.FPE_INTEGER, cfg);

        assertThat(mInt.longValue()).isEqualTo(mLong);
        assertThat(mDec.longValueExact()).isEqualTo(mLong);
        assertThat(Long.parseLong(mStr)).isEqualTo(mLong);
        assertThat(mInt).isBetween(1000, 9999).isNotEqualTo(1042);
        assertThat(masker.unmaskValue(mInt, MaskStrategy.FPE_INTEGER, cfg)).isEqualTo(1042);
        assertThat(masker.unmaskValue(mLong, MaskStrategy.FPE_INTEGER, cfg)).isEqualTo(1042L);

        // Short 5-digit safety (<= 32767)
        Short mShort = (Short) masker.maskValue((short) 25000, null, MaskStrategy.FPE_INTEGER, cfg);
        assertThat(mShort).isBetween((short) 10000, Short.MAX_VALUE);
        assertThat(masker.unmaskValue(mShort, MaskStrategy.FPE_INTEGER, cfg)).isEqualTo((short) 25000);

        // Explicit range bijection
        FpeColumnConfig ranged = FpeColumnConfig.of("seq", null, null);
        ranged.setMinValue(1000L);
        ranged.setMaxValue(1499L);
        Set<Long> seen = new HashSet<>();
        for (long v = 1000L; v <= 1499L; v++) {
            Long enc = (Long) masker.maskValue(v, null, MaskStrategy.FPE_INTEGER, ranged);
            assertThat(enc).isBetween(1000L, 1499L);
            assertThat(seen.add(enc)).isTrue();
            assertThat(masker.unmaskValue(enc, MaskStrategy.FPE_INTEGER, ranged)).isEqualTo(v);
        }

        // One-way strategy cannot be unmasked
        assertThatThrownBy(() -> masker.unmaskValue("foo@example.test", MaskStrategy.EMAIL, null))
                .isInstanceOf(UnsupportedOperationException.class);
    }
}
