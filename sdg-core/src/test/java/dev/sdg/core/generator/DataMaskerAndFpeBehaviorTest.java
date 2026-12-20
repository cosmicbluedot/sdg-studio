package dev.sdg.core.generator;

import dev.sdg.core.config.FpeColumnConfig;
import dev.sdg.core.generator.DataMasker.MaskStrategy;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.LogicalType;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.schema.TableId;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DataMaskerAndFpeBehaviorTest {

    private static final ColumnDef STR_COL = ColumnDef.builder("val", LogicalType.STRING).length(60).nullable(true).build();
    private static final ColumnDef SHORT_COL = ColumnDef.builder("short_val", LogicalType.STRING).length(4).nullable(false).build();
    private static final ColumnDef DEC_COL = ColumnDef.builder("amt", LogicalType.DECIMAL).precision(12).scale(2).nullable(true).build();

    @Test
    void masksAllOneWayStringStrategiesDeterministicallyWithTruncationAndFallbacks() {
        DataMasker masker = new DataMasker(101L, Locale.US, "unit-test-secret");
        DataMasker sameMasker = new DataMasker(101L, Locale.US, "unit-test-secret");
        assertThat(masker.fpeCipher()).isNotNull();

        // Null, blank, null-strategy passthrough, and unmask guard
        assertThat(masker.maskValue(null, STR_COL, MaskStrategy.EMAIL)).isNull();
        assertThat(masker.maskValue("abc", STR_COL, null)).isEqualTo("abc");
        assertThat(masker.maskValue("   ", STR_COL, MaskStrategy.FIRST_NAME)).isEqualTo("   ");
        assertThat(masker.unmaskValue(null, MaskStrategy.FPE_FORMAT, null)).isNull();
        assertThatThrownBy(() -> masker.unmaskValue("abc", MaskStrategy.EMAIL, null))
                .isInstanceOf(UnsupportedOperationException.class);

        for (MaskStrategy st : List.of(
                MaskStrategy.FIRST_NAME, MaskStrategy.LAST_NAME, MaskStrategy.FULL_NAME,
                MaskStrategy.EMAIL, MaskStrategy.EMAIL_PRESERVE_DOMAIN, MaskStrategy.PHONE,
                MaskStrategy.SSN, MaskStrategy.ADDRESS, MaskStrategy.CITY, MaskStrategy.ZIP,
                MaskStrategy.COMPANY, MaskStrategy.ACCOUNT_CODE, MaskStrategy.HASH_PRESERVE_FORMAT,
                MaskStrategy.CREDIT_CARD, MaskStrategy.TEXT_REDACT
        )) {
            String input = st == MaskStrategy.EMAIL_PRESERVE_DOMAIN ? "alice@acme.org" : "AbC-1234-xyz";
            Object m1 = masker.maskValue(input, STR_COL, st);
            Object m2 = sameMasker.maskValue(input, STR_COL, st);
            assertThat(m1).isInstanceOf(String.class).isEqualTo(m2);
            if (st == MaskStrategy.EMAIL_PRESERVE_DOMAIN) {
                assertThat(m1.toString()).endsWith("@acme.org");
            }
            if (st == MaskStrategy.HASH_PRESERVE_FORMAT) {
                assertThat(m1.toString()).matches("[A-Z][a-z][A-Z]-\\d{4}-[a-z]{3}");
            }
        }

        // EMAIL_PRESERVE_DOMAIN without '@' falls back to example.test; short column truncates output
        assertThat(masker.maskValue("no-at-sign", STR_COL, MaskStrategy.EMAIL_PRESERVE_DOMAIN).toString())
                .endsWith("@example.test");
        assertThat(masker.maskValue("Alice Johnson", SHORT_COL, MaskStrategy.FULL_NAME).toString()).hasSize(4);
    }

    @Test
    void appliesNullifyConstantDateShiftNumericNoiseAndPiiDetection() {
        DataMasker masker = new DataMasker(101L, Locale.US, "unit-test-secret");

        // NULLIFY (nullable vs NOT NULL) & CONSTANT across types
        assertThat(masker.maskValue("secret", STR_COL, MaskStrategy.NULLIFY)).isNull();
        assertThat(masker.maskValue("secret", SHORT_COL, MaskStrategy.NULLIFY)).isEqualTo("REDA");
        assertThat(masker.maskValue(42, DEC_COL, MaskStrategy.CONSTANT)).isEqualTo(0);
        assertThat(masker.maskValue(LocalDate.of(2025, 5, 1), STR_COL, MaskStrategy.CONSTANT))
                .isEqualTo(LocalDate.of(2000, 1, 1));
        assertThat(masker.maskValue(LocalDateTime.of(2025, 5, 1, 9, 0), STR_COL, MaskStrategy.CONSTANT))
                .isEqualTo(LocalDateTime.of(2000, 1, 1, 0, 0));
        assertThat(masker.maskValue(UUID.randomUUID(), STR_COL, MaskStrategy.CONSTANT)).isEqualTo("REDACTED");

        // DATE_SHIFT across LocalDate, LocalDateTime, ISO String, unparseable String
        LocalDate d0 = LocalDate.of(1990, 6, 15);
        LocalDateTime dt0 = LocalDateTime.of(1990, 6, 15, 14, 30);
        assertThat(masker.maskValue(d0, STR_COL, MaskStrategy.DATE_SHIFT)).isInstanceOf(LocalDate.class).isNotEqualTo(d0);
        assertThat(masker.maskValue(dt0, STR_COL, MaskStrategy.DATE_SHIFT)).isInstanceOf(LocalDateTime.class).isNotEqualTo(dt0);
        assertThat(masker.maskValue("1990-06-15", STR_COL, MaskStrategy.DATE_SHIFT)).isInstanceOf(String.class).isNotEqualTo("1990-06-15");
        assertThat(masker.maskValue("bad", STR_COL, MaskStrategy.DATE_SHIFT)).isEqualTo("bad");

        // NUMERIC_NOISE across BigDecimal, Integer, Long, Double, non-number
        assertThat(masker.maskValue(new BigDecimal("1000.00"), DEC_COL, MaskStrategy.NUMERIC_NOISE))
                .isInstanceOf(BigDecimal.class).isNotEqualTo(new BigDecimal("1000.00"));
        assertThat(masker.maskValue(500, DEC_COL, MaskStrategy.NUMERIC_NOISE)).isInstanceOf(Integer.class).isNotEqualTo(500);
        assertThat(masker.maskValue(500L, DEC_COL, MaskStrategy.NUMERIC_NOISE)).isInstanceOf(Long.class).isNotEqualTo(500L);
        assertThat(masker.maskValue(500.25d, DEC_COL, MaskStrategy.NUMERIC_NOISE)).isInstanceOf(Double.class).isNotEqualTo(500.25d);
        assertThat(masker.maskValue("non-num", DEC_COL, MaskStrategy.NUMERIC_NOISE)).isEqualTo("non-num");

        // DataMasker.detectPiiColumns
        TableDef piiTbl = new TableDef(
                TableId.of("PII_T"),
                List.of(
                        ColumnDef.builder("dob", LogicalType.DATE).build(),
                        ColumnDef.builder("salary", LogicalType.DECIMAL).build(),
                        ColumnDef.builder("email", LogicalType.STRING).build(),
                        ColumnDef.builder("qty", LogicalType.INTEGER).build()
                ),
                List.of(), List.of(), List.of(), List.of()
        );
        assertThat(DataMasker.detectPiiColumns(List.of(piiTbl))).hasSize(3);
    }

    @Test
    void roundTripsFormatSsnCreditCardAndShortIbanFpeStrategies() {
        DataMasker masker = new DataMasker(101L, Locale.US, "unit-test-secret");

        FpeColumnConfig preSuf = FpeColumnConfig.of("tw-fmt", 2, 2);
        String fmtEnc = (String) masker.maskValue("AB-1234-cd", STR_COL, MaskStrategy.FPE_FORMAT, preSuf);
        assertThat(fmtEnc).startsWith("AB-").endsWith("cd");
        assertThat(masker.unmaskValue(fmtEnc, MaskStrategy.FPE_FORMAT, preSuf)).isEqualTo("AB-1234-cd");

        FpeColumnConfig ssnCfg = FpeColumnConfig.of("tw-ssn", 0, 4);
        String ssnEnc = (String) masker.maskValue("123-45-6789", STR_COL, MaskStrategy.FPE_SSN, ssnCfg);
        assertThat(ssnEnc).endsWith("-6789");
        assertThat(masker.unmaskValue(ssnEnc, MaskStrategy.FPE_SSN, ssnCfg)).isEqualTo("123-45-6789");

        FpeColumnConfig noCheck = FpeColumnConfig.of("tw-cc", 4, 4);
        noCheck.setPreserveCheckDigit(false);
        String ccNoChk = (String) masker.maskValue("4111-1111-1111-1111", STR_COL, MaskStrategy.FPE_CREDIT_CARD, noCheck);
        assertThat(masker.unmaskValue(ccNoChk, MaskStrategy.FPE_CREDIT_CARD, noCheck)).isEqualTo("4111-1111-1111-1111");

        String ibanShort = (String) masker.maskValue("1234", STR_COL, MaskStrategy.FPE_IBAN, null);
        assertThat(masker.unmaskValue(ibanShort, MaskStrategy.FPE_IBAN, null)).isEqualTo("1234");
    }

    @Test
    void roundTripsFpeIntegerAcrossPrimitiveWrapperAndStringTypes() {
        DataMasker masker = new DataMasker(101L, Locale.US, "unit-test-secret");
        FpeColumnConfig rangeCfg = FpeColumnConfig.of("tw-int", null, null);
        rangeCfg.setMinValue(100L);
        rangeCfg.setMaxValue(999L);

        int encInt = (int) masker.maskValue(543, STR_COL, MaskStrategy.FPE_INTEGER, rangeCfg);
        assertThat(encInt).isBetween(100, 999);
        assertThat(masker.unmaskValue(encInt, MaskStrategy.FPE_INTEGER, rangeCfg)).isEqualTo(543);

        long encLong = (long) masker.maskValue(543L, STR_COL, MaskStrategy.FPE_INTEGER, rangeCfg);
        assertThat(masker.unmaskValue(encLong, MaskStrategy.FPE_INTEGER, rangeCfg)).isEqualTo(543L);

        assertThat(masker.maskValue((short) 0, STR_COL, MaskStrategy.FPE_INTEGER, null)).isEqualTo((short) 0);
        assertThat(masker.maskValue(Short.MIN_VALUE, STR_COL, MaskStrategy.FPE_INTEGER, null)).isEqualTo(Short.MIN_VALUE);

        short encShortRanged = (short) masker.maskValue((short) 543, STR_COL, MaskStrategy.FPE_INTEGER, rangeCfg);
        assertThat(masker.unmaskValue(encShortRanged, MaskStrategy.FPE_INTEGER, rangeCfg)).isEqualTo((short) 543);
        short encShortSmall = (short) masker.maskValue((short) -456, STR_COL, MaskStrategy.FPE_INTEGER, null);
        assertThat(masker.unmaskValue(encShortSmall, MaskStrategy.FPE_INTEGER, null)).isEqualTo((short) -456);
        short encShortLarge = (short) masker.maskValue((short) 21_500, STR_COL, MaskStrategy.FPE_INTEGER, null);
        assertThat(masker.unmaskValue(encShortLarge, MaskStrategy.FPE_INTEGER, null)).isEqualTo((short) 21_500);

        String encStrInt = (String) masker.maskValue("543", STR_COL, MaskStrategy.FPE_INTEGER, rangeCfg);
        assertThat(masker.unmaskValue(encStrInt, MaskStrategy.FPE_INTEGER, rangeCfg)).isEqualTo("543");
        String encStrFmt = (String) masker.maskValue("ID-9988", STR_COL, MaskStrategy.FPE_INTEGER, null);
        assertThat(masker.unmaskValue(encStrFmt, MaskStrategy.FPE_INTEGER, null)).isEqualTo("ID-9988");
    }

    @Test
    void roundTripsFpeIntegerAcrossRangedScaledAndHugeBigDecimals() {
        DataMasker masker = new DataMasker(101L, Locale.US, "unit-test-secret");
        FpeColumnConfig rangeCfg = FpeColumnConfig.of("tw-int", null, null);
        rangeCfg.setMinValue(100L);
        rangeCfg.setMaxValue(999L);

        BigDecimal encBdRanged = (BigDecimal) masker.maskValue(new BigDecimal("543"), DEC_COL, MaskStrategy.FPE_INTEGER, rangeCfg);
        assertThat((BigDecimal) masker.unmaskValue(encBdRanged, MaskStrategy.FPE_INTEGER, rangeCfg)).isEqualByComparingTo("543");

        BigDecimal encBdScaled = (BigDecimal) masker.maskValue(new BigDecimal("123.45"), DEC_COL, MaskStrategy.FPE_INTEGER, null);
        assertThat((BigDecimal) masker.unmaskValue(encBdScaled, MaskStrategy.FPE_INTEGER, null)).isEqualByComparingTo("123.45");

        BigDecimal hugeBd = new BigDecimal("1234567890123456789012345");
        BigDecimal encHuge = (BigDecimal) masker.maskValue(hugeBd, DEC_COL, MaskStrategy.FPE_INTEGER, null);
        assertThat(encHuge).isNotNull();
        BigDecimal decHuge = (BigDecimal) masker.unmaskValue(encHuge, MaskStrategy.FPE_INTEGER, null);
        assertThat(decHuge).isNotNull();
        if (encHuge.toPlainString().length() == hugeBd.toPlainString().length()) {
            assertThat(decHuge).isEqualByComparingTo(hugeBd);
        }
    }

    @Test
    void enforcesFormatPreservingCipherDomainBoundsAndLargeDomainTweakIsolation() {
        DataMasker masker = new DataMasker(101L, Locale.US, "unit-test-secret");
        FormatPreservingCipher fpe = masker.fpeCipher();

        assertThat(fpe.encryptIndex(0L, 1L, "t")).isZero();
        assertThat(fpe.decryptIndex(0L, 1L, "t")).isZero();
        assertThatThrownBy(() -> fpe.encryptIndex(-1L, 10L, "t")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> fpe.decryptIndex(10L, 10L, "t")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> fpe.encryptBigIndex(BigInteger.valueOf(-1), BigInteger.TEN, "t")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> fpe.decryptBigIndex(BigInteger.TEN, BigInteger.TEN, "t")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> fpe.encryptRange(5L, 10L, 1L, "t")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> fpe.decryptRange(5L, 10L, 1L, "t")).isInstanceOf(IllegalArgumentException.class);
        assertThat(fpe.encryptRange(999L, 1L, 10L, "t")).isEqualTo(999L);
        assertThat(fpe.decryptRange(999L, 1L, 10L, "t")).isEqualTo(999L);
        assertThat(FormatPreservingCipher.effectiveTweak(null, null)).isEqualTo("FPE");

        long hugeDomain = (1L << 61) + 7L;
        long encHugeIdx = fpe.encryptIndex(123_456_789L, hugeDomain, "t1");
        long encHugeIdxT2 = fpe.encryptIndex(123_456_789L, hugeDomain, "t2");
        assertThat(encHugeIdx).isNotEqualTo(encHugeIdxT2);
        assertThat(fpe.decryptIndex(encHugeIdx, hugeDomain, "t1")).isEqualTo(123_456_789L);
    }
}
