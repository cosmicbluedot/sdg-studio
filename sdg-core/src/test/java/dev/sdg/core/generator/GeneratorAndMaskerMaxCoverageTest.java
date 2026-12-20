package dev.sdg.core.generator;

import dev.sdg.core.config.BusinessInvariantConfig;
import dev.sdg.core.config.ColumnRuleConfig;
import dev.sdg.core.config.FpeColumnConfig;
import dev.sdg.core.config.GeneratorType;
import dev.sdg.core.config.LifecycleChainConfig;
import dev.sdg.core.config.LinkedColumnsConfig;
import dev.sdg.core.config.LogicalUniqueKeyConfig;
import dev.sdg.core.config.NonOverlappingRangeConfig;
import dev.sdg.core.config.ParentCardinalityRuleConfig;
import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.RowInvariantConfig;
import dev.sdg.core.config.ScopedForeignKeyConfig;
import dev.sdg.core.config.SeasonalPatternConfig;
import dev.sdg.core.config.SiblingSplitConfig;
import dev.sdg.core.config.StateMachineConfig;
import dev.sdg.core.config.TableConfig;
import dev.sdg.core.config.TableMode;
import dev.sdg.core.config.TimeSeriesDriftConfig;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.generator.DataMasker.MaskStrategy;
import dev.sdg.core.planner.GenerationPlan;
import dev.sdg.core.planner.TablePlan;
import dev.sdg.core.schema.CheckConstraintDef;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.ForeignKeyDef;
import dev.sdg.core.schema.LogicalType;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.schema.TableId;
import dev.sdg.core.schema.UniqueConstraintDef;
import net.datafaker.Faker;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.SplittableRandom;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class GeneratorAndMaskerMaxCoverageTest {

    // -------------------------------------------------------------------------
    // 1. DataMasker & FormatPreservingCipher: every MaskStrategy across all
    //    Java/SQL types, deterministic HMAC, reversible FPE round-trips & edge inputs
    // -------------------------------------------------------------------------

    @Test
    void dataMaskerCoversAllStrategiesDataTypesFpeRoundTripsAndEdgeInputs() {
        DataMasker masker = new DataMasker(101L, Locale.US, "unit-test-secret");
        DataMasker sameMasker = new DataMasker(101L, Locale.US, "unit-test-secret");
        assertThat(masker.fpeCipher()).isNotNull();

        ColumnDef strCol = ColumnDef.builder("val", LogicalType.STRING).length(60).nullable(true).build();
        ColumnDef shortCol = ColumnDef.builder("short_val", LogicalType.STRING).length(4).nullable(false).build();
        ColumnDef decCol = ColumnDef.builder("amt", LogicalType.DECIMAL).precision(12).scale(2).nullable(true).build();

        // Null & blank passthrough
        assertThat(masker.maskValue(null, strCol, MaskStrategy.EMAIL)).isNull();
        assertThat(masker.maskValue("abc", strCol, null)).isEqualTo("abc");
        assertThat(masker.maskValue("   ", strCol, MaskStrategy.FIRST_NAME)).isEqualTo("   ");
        assertThat(masker.unmaskValue(null, MaskStrategy.FPE_FORMAT, null)).isNull();
        assertThatThrownBy(() -> masker.unmaskValue("abc", MaskStrategy.EMAIL, null))
                .isInstanceOf(UnsupportedOperationException.class);

        // All deterministic one-way string strategies
        for (MaskStrategy st : List.of(
                MaskStrategy.FIRST_NAME, MaskStrategy.LAST_NAME, MaskStrategy.FULL_NAME,
                MaskStrategy.EMAIL, MaskStrategy.EMAIL_PRESERVE_DOMAIN, MaskStrategy.PHONE,
                MaskStrategy.SSN, MaskStrategy.ADDRESS, MaskStrategy.CITY, MaskStrategy.ZIP,
                MaskStrategy.COMPANY, MaskStrategy.ACCOUNT_CODE, MaskStrategy.HASH_PRESERVE_FORMAT,
                MaskStrategy.CREDIT_CARD, MaskStrategy.TEXT_REDACT
        )) {
            String input = st == MaskStrategy.EMAIL_PRESERVE_DOMAIN ? "alice@acme.org" : "AbC-1234-xyz";
            Object m1 = masker.maskValue(input, strCol, st);
            Object m2 = sameMasker.maskValue(input, strCol, st);
            assertThat(m1).isInstanceOf(String.class).isEqualTo(m2);
            if (st == MaskStrategy.EMAIL_PRESERVE_DOMAIN) {
                assertThat(m1.toString()).endsWith("@acme.org");
            }
            if (st == MaskStrategy.HASH_PRESERVE_FORMAT) {
                assertThat(m1.toString()).matches("[A-Z][a-z][A-Z]-\\d{4}-[a-z]{3}");
            }
        }
        // EMAIL_PRESERVE_DOMAIN without '@' falls back to example.test; short column truncates replacement
        assertThat(masker.maskValue("no-at-sign", strCol, MaskStrategy.EMAIL_PRESERVE_DOMAIN).toString())
                .endsWith("@example.test");
        assertThat(masker.maskValue("Alice Johnson", shortCol, MaskStrategy.FULL_NAME).toString()).hasSize(4);

        // NULLIFY (nullable vs NOT NULL) & CONSTANT across Number, LocalDate, LocalDateTime, String, UUID
        assertThat(masker.maskValue("secret", strCol, MaskStrategy.NULLIFY)).isNull();
        assertThat(masker.maskValue("secret", shortCol, MaskStrategy.NULLIFY)).isEqualTo("REDA");
        assertThat(masker.maskValue(42, decCol, MaskStrategy.CONSTANT)).isEqualTo(0);
        assertThat(masker.maskValue(LocalDate.of(2025, 5, 1), strCol, MaskStrategy.CONSTANT)).isEqualTo(LocalDate.of(2000, 1, 1));
        assertThat(masker.maskValue(LocalDateTime.of(2025, 5, 1, 9, 0), strCol, MaskStrategy.CONSTANT))
                .isEqualTo(LocalDateTime.of(2000, 1, 1, 0, 0));
        assertThat(masker.maskValue(UUID.randomUUID(), strCol, MaskStrategy.CONSTANT)).isEqualTo("REDACTED");

        // DATE_SHIFT across LocalDate, LocalDateTime, ISO String, unparseable String
        LocalDate d0 = LocalDate.of(1990, 6, 15);
        LocalDateTime dt0 = LocalDateTime.of(1990, 6, 15, 14, 30);
        assertThat(masker.maskValue(d0, strCol, MaskStrategy.DATE_SHIFT)).isInstanceOf(LocalDate.class).isNotEqualTo(d0);
        assertThat(masker.maskValue(dt0, strCol, MaskStrategy.DATE_SHIFT)).isInstanceOf(LocalDateTime.class).isNotEqualTo(dt0);
        assertThat(masker.maskValue("1990-06-15", strCol, MaskStrategy.DATE_SHIFT)).isInstanceOf(String.class).isNotEqualTo("1990-06-15");
        assertThat(masker.maskValue("bad", strCol, MaskStrategy.DATE_SHIFT)).isEqualTo("bad");

        // NUMERIC_NOISE across BigDecimal, Integer, Long, Double, non-number
        assertThat(masker.maskValue(new BigDecimal("1000.00"), decCol, MaskStrategy.NUMERIC_NOISE))
                .isInstanceOf(BigDecimal.class).isNotEqualTo(new BigDecimal("1000.00"));
        assertThat(masker.maskValue(500, decCol, MaskStrategy.NUMERIC_NOISE)).isInstanceOf(Integer.class).isNotEqualTo(500);
        assertThat(masker.maskValue(500L, decCol, MaskStrategy.NUMERIC_NOISE)).isInstanceOf(Long.class).isNotEqualTo(500L);
        assertThat(masker.maskValue(500.25d, decCol, MaskStrategy.NUMERIC_NOISE)).isInstanceOf(Double.class).isNotEqualTo(500.25d);
        assertThat(masker.maskValue("non-num", decCol, MaskStrategy.NUMERIC_NOISE)).isEqualTo("non-num");

        // FPE_FORMAT, FPE_SSN, FPE_CREDIT_CARD (check digit on & off), FPE_IBAN (valid & fallback)
        FpeColumnConfig preSuf = FpeColumnConfig.of("tw-fmt", 2, 2);
        String fmtEnc = (String) masker.maskValue("AB-1234-cd", strCol, MaskStrategy.FPE_FORMAT, preSuf);
        assertThat(fmtEnc).startsWith("AB-").endsWith("cd");
        assertThat(masker.unmaskValue(fmtEnc, MaskStrategy.FPE_FORMAT, preSuf)).isEqualTo("AB-1234-cd");

        String ssnEnc = (String) masker.maskValue("123-45-6789", strCol, MaskStrategy.FPE_SSN, FpeColumnConfig.of("tw-ssn", 0, 4));
        assertThat(ssnEnc).endsWith("-6789");
        assertThat(masker.unmaskValue(ssnEnc, MaskStrategy.FPE_SSN, FpeColumnConfig.of("tw-ssn", 0, 4))).isEqualTo("123-45-6789");

        FpeColumnConfig noCheck = FpeColumnConfig.of("tw-cc", 4, 4);
        noCheck.setPreserveCheckDigit(false);
        String ccNoChk = (String) masker.maskValue("4111-1111-1111-1111", strCol, MaskStrategy.FPE_CREDIT_CARD, noCheck);
        assertThat(masker.unmaskValue(ccNoChk, MaskStrategy.FPE_CREDIT_CARD, noCheck)).isEqualTo("4111-1111-1111-1111");

        String ibanShort = (String) masker.maskValue("1234", strCol, MaskStrategy.FPE_IBAN, null);
        assertThat(masker.unmaskValue(ibanShort, MaskStrategy.FPE_IBAN, null)).isEqualTo("1234");

        // FPE_INTEGER across Integer/Long/Short/BigDecimal (exact, scaled, huge > Long.MAX_VALUE)/String (int & non-int) with & without explicit range
        FpeColumnConfig rangeCfg = FpeColumnConfig.of("tw-int", null, null);
        rangeCfg.setMinValue(100L);
        rangeCfg.setMaxValue(999L);

        int encInt = (int) masker.maskValue(543, strCol, MaskStrategy.FPE_INTEGER, rangeCfg);
        assertThat(encInt).isBetween(100, 999);
        assertThat(masker.unmaskValue(encInt, MaskStrategy.FPE_INTEGER, rangeCfg)).isEqualTo(543);

        long encLong = (long) masker.maskValue(543L, strCol, MaskStrategy.FPE_INTEGER, rangeCfg);
        assertThat(masker.unmaskValue(encLong, MaskStrategy.FPE_INTEGER, rangeCfg)).isEqualTo(543L);

        assertThat(masker.maskValue((short) 0, strCol, MaskStrategy.FPE_INTEGER, null)).isEqualTo((short) 0);
        assertThat(masker.maskValue(Short.MIN_VALUE, strCol, MaskStrategy.FPE_INTEGER, null)).isEqualTo(Short.MIN_VALUE);
        short encShortRanged = (short) masker.maskValue((short) 543, strCol, MaskStrategy.FPE_INTEGER, rangeCfg);
        assertThat(masker.unmaskValue(encShortRanged, MaskStrategy.FPE_INTEGER, rangeCfg)).isEqualTo((short) 543);
        short encShortSmall = (short) masker.maskValue((short) -456, strCol, MaskStrategy.FPE_INTEGER, null);
        assertThat(masker.unmaskValue(encShortSmall, MaskStrategy.FPE_INTEGER, null)).isEqualTo((short) -456);
        short encShortLarge = (short) masker.maskValue((short) 21_500, strCol, MaskStrategy.FPE_INTEGER, null);
        assertThat(masker.unmaskValue(encShortLarge, MaskStrategy.FPE_INTEGER, null)).isEqualTo((short) 21_500);

        BigDecimal encBdRanged = (BigDecimal) masker.maskValue(new BigDecimal("543"), decCol, MaskStrategy.FPE_INTEGER, rangeCfg);
        assertThat((BigDecimal) masker.unmaskValue(encBdRanged, MaskStrategy.FPE_INTEGER, rangeCfg)).isEqualByComparingTo("543");
        BigDecimal encBdScaled = (BigDecimal) masker.maskValue(new BigDecimal("123.45"), decCol, MaskStrategy.FPE_INTEGER, null);
        assertThat((BigDecimal) masker.unmaskValue(encBdScaled, MaskStrategy.FPE_INTEGER, null)).isEqualByComparingTo("123.45");
        BigDecimal hugeBd = new BigDecimal("1234567890123456789012345");
        BigDecimal encHuge = (BigDecimal) masker.maskValue(hugeBd, decCol, MaskStrategy.FPE_INTEGER, null);
        assertThat(encHuge).isNotNull();
        BigDecimal decHuge = (BigDecimal) masker.unmaskValue(encHuge, MaskStrategy.FPE_INTEGER, null);
        assertThat(decHuge).isNotNull();
        if (encHuge.toPlainString().length() == hugeBd.toPlainString().length()) {
            assertThat(decHuge).isEqualByComparingTo(hugeBd);
        }

        String encStrInt = (String) masker.maskValue("543", strCol, MaskStrategy.FPE_INTEGER, rangeCfg);
        assertThat(masker.unmaskValue(encStrInt, MaskStrategy.FPE_INTEGER, rangeCfg)).isEqualTo("543");
        String encStrFmt = (String) masker.maskValue("ID-9988", strCol, MaskStrategy.FPE_INTEGER, null);
        assertThat(masker.unmaskValue(encStrFmt, MaskStrategy.FPE_INTEGER, null)).isEqualTo("ID-9988");

        // DataMasker.detectPiiStrategy & detectPiiColumns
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

        // FormatPreservingCipher edge cases: domainSize <= 1, out-of-range throws, > FAST_DOMAIN_LIMIT, tweak isolation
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

    // -------------------------------------------------------------------------
    // 2. ColumnValueGenerator + AutoValueGenerator + DistributionSampler +
    //    PayloadTemplateRenderer + DynamicDateParser + SpelExpressionEvaluator
    // -------------------------------------------------------------------------

    @Test
    void columnValueGeneratorHelpersCoverAllStrategiesFakerProvidersPayloadsAndDates() {
        ColumnValueGenerator gen = new ColumnValueGenerator();
        SplittableRandom rng = new SplittableRandom(7L);
        Faker faker = new Faker(Locale.US, new Random(7L));
        LocalDateTime ref = LocalDateTime.of(2025, 6, 15, 12, 30, 0);

        TableDef tbl = new TableDef(
                TableId.of("T_VALS"),
                List.of(
                        ColumnDef.builder("int_col", LogicalType.INTEGER).nullable(true).build(),
                        ColumnDef.builder("big_col", LogicalType.BIGINT).nullable(true).build(),
                        ColumnDef.builder("dec_col", LogicalType.DECIMAL).precision(10).scale(2).nullable(true).build(),
                        ColumnDef.builder("dbl_col", LogicalType.DOUBLE).nullable(true).build(),
                        ColumnDef.builder("str_col", LogicalType.STRING).length(120).nullable(true).build(),
                        ColumnDef.builder("req_str", LogicalType.STRING).length(40).nullable(false).build(),
                        ColumnDef.builder("dt_col", LogicalType.DATE).nullable(true).build(),
                        ColumnDef.builder("ts_col", LogicalType.TIMESTAMP).nullable(true).build()
                ),
                List.of(), List.of(), List.of(), List.of()
        );

        // 8-arg generate overload + SEQUENCE across DECIMAL & STRING + PATTERN (#?a*) + REGEX + all charsets
        ColumnRuleConfig seqRule = new ColumnRuleConfig();
        seqRule.setType(GeneratorType.SEQUENCE);
        seqRule.setStart(10L);
        seqRule.setStep(5L);
        assertThat(gen.generate(tbl, tbl.findColumn("dec_col").orElseThrow(), seqRule, 2L, rng, faker, Map.of(), 0.0).value())
                .isEqualTo(BigDecimal.valueOf(20));
        assertThat(gen.generate(tbl, tbl.findColumn("str_col").orElseThrow(), seqRule, 2L, rng, faker, Map.of(), 0.0).value())
                .isEqualTo("20");

        ColumnRuleConfig patRule = new ColumnRuleConfig();
        patRule.setType(GeneratorType.PATTERN);
        patRule.setMask("#?a*-X");
        assertThat(gen.generate(tbl, tbl.findColumn("str_col").orElseThrow(), patRule, 0L, rng, faker, Map.of(), 0.0, ref).value().toString())
                .matches("\\d[A-Z][a-z][A-Z0-9]-X");

        ColumnRuleConfig rxRule = new ColumnRuleConfig();
        rxRule.setType(GeneratorType.REGEX);
        assertThat(gen.generate(tbl, tbl.findColumn("str_col").orElseThrow(), rxRule, 0L, rng, faker, Map.of(), 0.0, ref).value().toString())
                .matches("[A-Z]{3}[0-9]{5}");

        for (String cs : List.of("ALPHA", "UPPERCASE", "LOWERCASE", "NUMERIC", "ALPHANUMERIC_UPPER", "OTHER")) {
            ColumnRuleConfig sr = new ColumnRuleConfig();
            sr.setType(GeneratorType.STRING);
            sr.setCharset(cs);
            sr.setMinLength(6);
            sr.setMaxLength(6);
            assertThat(gen.generate(tbl, tbl.findColumn("str_col").orElseThrow(), sr, 0L, rng, faker, Map.of(), 0.0, ref).value().toString())
                    .hasSize(6);
        }

        // Empty CODE_SET, empty WEIGHTED_MIX, null-rule WEIGHTED_MIX, null-branch CONDITIONAL, blank COMPUTED
        ColumnRuleConfig emptyCodeSet = new ColumnRuleConfig();
        emptyCodeSet.setType(GeneratorType.CODE_SET);
        assertThat(gen.generate(tbl, tbl.findColumn("str_col").orElseThrow(), emptyCodeSet, 0L, rng, faker, Map.of(), 0.0, ref).value()).isNotNull();

        ColumnRuleConfig emptyMix = new ColumnRuleConfig();
        emptyMix.setType(GeneratorType.WEIGHTED_MIX);
        assertThat(gen.generate(tbl, tbl.findColumn("str_col").orElseThrow(), emptyMix, 0L, rng, faker, Map.of(), 0.0, ref).value()).isNotNull();

        ColumnRuleConfig nullVarMix = new ColumnRuleConfig();
        nullVarMix.setType(GeneratorType.WEIGHTED_MIX);
        nullVarMix.setVariants(List.of(ColumnRuleConfig.WeightedVariant.of("v", 1, null)));
        assertThat(gen.generate(tbl, tbl.findColumn("str_col").orElseThrow(), nullVarMix, 0L, rng, faker, Map.of(), 0.0, ref).value()).isNull();
        assertThat(gen.generate(tbl, tbl.findColumn("req_str").orElseThrow(), nullVarMix, 0L, rng, faker, Map.of(), 0.0, ref).value()).isNotNull();

        ColumnRuleConfig condNullBranch = new ColumnRuleConfig();
        condNullBranch.setType(GeneratorType.CONDITIONAL);
        condNullBranch.setWhen("false");
        assertThat(gen.generate(tbl, tbl.findColumn("str_col").orElseThrow(), condNullBranch, 0L, rng, faker, Map.of(), 0.0, ref).value()).isNull();
        assertThat(gen.generate(tbl, tbl.findColumn("req_str").orElseThrow(), condNullBranch, 0L, rng, faker, Map.of(), 0.0, ref).value()).isNotNull();

        ColumnRuleConfig blankComp = new ColumnRuleConfig();
        blankComp.setType(GeneratorType.COMPUTED);
        blankComp.setExpression("   ");
        assertThat(gen.generate(tbl, tbl.findColumn("str_col").orElseThrow(), blankComp, 0L, rng, faker, Map.of(), 0.0, ref).value()).isNull();

        // RANGE: swapped sub-day TIMESTAMP, swapped DATE, swapped numeric + BIGINT/DOUBLE/STRING
        ColumnRuleConfig subDayTs = new ColumnRuleConfig();
        subDayTs.setType(GeneratorType.RANGE);
        subDayTs.setStartDate("NOW");
        subDayTs.setEndDate("NOW-2h"); // intentionally inverted
        assertThat(gen.generate(tbl, tbl.findColumn("ts_col").orElseThrow(), subDayTs, 0L, rng, faker, Map.of(), 0.0, ref).value())
                .isInstanceOf(LocalDateTime.class);

        ColumnRuleConfig invDate = new ColumnRuleConfig();
        invDate.setType(GeneratorType.RANGE);
        invDate.setStartDate("2025-05-10");
        invDate.setEndDate("2025-05-01");
        assertThat(gen.generate(tbl, tbl.findColumn("dt_col").orElseThrow(), invDate, 0L, rng, faker, Map.of(), 0.0, ref).value())
                .isInstanceOf(LocalDate.class);

        ColumnRuleConfig invNum = new ColumnRuleConfig();
        invNum.setType(GeneratorType.RANGE);
        invNum.setMin(BigDecimal.valueOf(50));
        invNum.setMax(BigDecimal.TEN);
        assertThat(gen.generate(tbl, tbl.findColumn("big_col").orElseThrow(), invNum, 0L, rng, faker, Map.of(), 0.0, ref).value()).isInstanceOf(Long.class);
        assertThat(gen.generate(tbl, tbl.findColumn("dbl_col").orElseThrow(), invNum, 0L, rng, faker, Map.of(), 0.0, ref).value()).isInstanceOf(Double.class);

        // RELATIVE_DATE with LocalDateTime & String base + TIMESTAMP target + businessDaysOnly
        ColumnRuleConfig relTs = new ColumnRuleConfig();
        relTs.setType(GeneratorType.RELATIVE_DATE);
        relTs.setAfterColumn("base");
        relTs.setMinDays(1);
        relTs.setMaxDays(5);
        relTs.setBusinessDaysOnly(true);
        assertThat(gen.generate(tbl, tbl.findColumn("ts_col").orElseThrow(), relTs, 0L, rng, faker,
                Map.of("base", LocalDateTime.of(2025, 5, 2, 10, 0)), 0.0, ref).value()).isInstanceOf(LocalDateTime.class);
        assertThat(gen.generate(tbl, tbl.findColumn("dt_col").orElseThrow(), relTs, 0L, rng, faker,
                Map.of("base", "2025-05-02"), 0.0, ref).value()).isInstanceOf(LocalDate.class);

        // LEGACY_DATE across inverted dates + BIGINT / DECIMAL / STRING
        ColumnRuleConfig leg = new ColumnRuleConfig();
        leg.setType(GeneratorType.LEGACY_DATE);
        leg.setStartDate("2025-05-10");
        leg.setEndDate("2025-05-01");
        assertThat(gen.generate(tbl, tbl.findColumn("big_col").orElseThrow(), leg, 0L, rng, faker, Map.of(), 0.0, ref).value()).isInstanceOf(Long.class);
        assertThat(gen.generate(tbl, tbl.findColumn("dec_col").orElseThrow(), leg, 0L, rng, faker, Map.of(), 0.0, ref).value()).isInstanceOf(BigDecimal.class);
        assertThat(gen.generate(tbl, tbl.findColumn("str_col").orElseThrow(), leg, 0L, rng, faker, Map.of(), 0.0, ref).value()).isInstanceOf(String.class);

        // Every FAKER provider switch branch
        for (String p : List.of(
                "name.firstName", "name.lastName", "name.fullName", "internet.emailAddress",
                "company.name", "commerce.productName", "address.city", "address.stateAbbr",
                "address.zipCode", "phone.phoneNumber", "lorem.sentence", "lorem.word",
                "finance.iban", "finance.validIban", "finance.luhnCard", "finance.routingNumber",
                "finance.cusip", "finance.isin", "healthcare.npi", "auto.vin",
                "id.validSsn", "id.testSsn", "id.testEin", "internet.ipV4Address"
        )) {
            ColumnRuleConfig fr = new ColumnRuleConfig();
            fr.setType(GeneratorType.FAKER);
            fr.setProvider(p);
            assertThat(gen.generate(tbl, tbl.findColumn("str_col").orElseThrow(), fr, 0L, rng, faker, Map.of(), 0.0, ref).value())
                    .as("Faker provider %s", p).isNotNull();
        }

        // PayloadTemplateRenderer: default XML, default JSON, and all {{token}} types
        ColumnRuleConfig xmlDef = new ColumnRuleConfig();
        xmlDef.setType(GeneratorType.PAYLOAD);
        xmlDef.setPayloadFormat("XML");
        assertThat(gen.generate(tbl, tbl.findColumn("str_col").orElseThrow(), xmlDef, 0L, rng, faker, Map.of(), 0.0, ref).value().toString())
                .startsWith("<payload>");

        ColumnRuleConfig jsonDef = new ColumnRuleConfig();
        jsonDef.setType(GeneratorType.PAYLOAD);
        assertThat(gen.generate(tbl, tbl.findColumn("str_col").orElseThrow(), jsonDef, 0L, rng, faker, Map.of(), 0.0, ref).value().toString())
                .startsWith("{\"id\":");

        ColumnRuleConfig customPayload = new ColumnRuleConfig();
        customPayload.setType(GeneratorType.PAYLOAD);
        customPayload.setPayloadTemplate("{{enum:A,B}}|{{int:10,12}}|{{int:5}}|{{uuid}}|{{date}}|{{date:TODAY-1d}}|{{row.k}}|{{row.missing}}|{{raw}}");
        String rendered = gen.generate(tbl, tbl.findColumn("str_col").orElseThrow(), customPayload, 0L, rng, faker,
                Map.of("k", "VAL"), 0.0, ref).value().toString();
        assertThat(rendered).contains("|VAL||raw").contains("2025-06-14");

        // Custom strategy override + per-rule edgeCaseRate
        ColumnValueGenerator customGen = new ColumnValueGenerator();
        customGen.registerStrategy(GeneratorType.CONSTANT, c -> "OVERRIDE");
        ColumnRuleConfig constRule = new ColumnRuleConfig();
        constRule.setType(GeneratorType.CONSTANT);
        assertThat(customGen.generate(tbl, tbl.findColumn("str_col").orElseThrow(), constRule, 0L, rng, faker, Map.of(), 0.0, ref).value())
                .isEqualTo("OVERRIDE");
        ColumnRuleConfig edgeRule = new ColumnRuleConfig();
        edgeRule.setType(GeneratorType.STRING);
        edgeRule.setEdgeCaseRate(1.0);
        assertThat(gen.generate(tbl, tbl.findColumn("str_col").orElseThrow(), edgeRule, 0L, rng, faker, Map.of(), 0.0, ref).edgeCase()).isTrue();

        // DynamicDateParser anchors, units & errors
        LocalDate dRef = LocalDate.of(2025, 6, 15);
        assertThat(DynamicDateParser.parseDate("START_OF_MONTH", dRef)).isEqualTo(LocalDate.of(2025, 6, 1));
        assertThat(DynamicDateParser.parseDate("END_OF_MONTH", dRef)).isEqualTo(LocalDate.of(2025, 6, 30));
        assertThat(DynamicDateParser.parseDate("START_OF_YEAR", dRef)).isEqualTo(LocalDate.of(2025, 1, 1));
        assertThat(DynamicDateParser.parseDate("END_OF_YEAR", dRef)).isEqualTo(LocalDate.of(2025, 12, 31));
        assertThat(DynamicDateParser.parseDate("TODAY+2w-48h-1440min", dRef)).isEqualTo(dRef.plusDays(11));
        assertThat(DynamicDateParser.parseDateTime("START_OF_MONTH+1w-1y+3h+15min", ref, LocalTime.NOON))
                .isEqualTo(LocalDateTime.of(2024, 6, 8, 15, 15));
        assertThat(DynamicDateParser.parseDateTime("END_OF_MONTH", ref, LocalTime.MIN)).isEqualTo(LocalDateTime.of(2025, 6, 30, 0, 0));
        assertThat(DynamicDateParser.parseDateTime("START_OF_YEAR", ref, LocalTime.MIN)).isEqualTo(LocalDateTime.of(2025, 1, 1, 0, 0));
        assertThat(DynamicDateParser.parseDateTime("END_OF_YEAR", ref, LocalTime.MIN)).isEqualTo(LocalDateTime.of(2025, 12, 31, 0, 0));
        assertThat(DynamicDateParser.hasTimePrecision("CURRENT_TIMESTAMP")).isTrue();
        assertThat(DynamicDateParser.hasTimePrecision("TODAY+30min")).isTrue();
        assertThatThrownBy(() -> DynamicDateParser.parseDate(" ", dRef)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> DynamicDateParser.parseDateTime(" ", ref, null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> DynamicDateParser.parseDate("TODAY+bad", dRef)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> DynamicDateParser.parseDateTime("NOW+bad", ref, null)).isInstanceOf(IllegalArgumentException.class);

        // DistributionSampler checksums, relative-to-column, snapToBusinessDay, and AutoValueGenerator every LogicalType
        assertThat(DistributionSampler.generateLuhnTestCard(rng)).hasSize(16);
        assertThat(DistributionSampler.generateAbaRoutingNumber(rng)).hasSize(9);
        assertThat(DistributionSampler.sampleDateInRange(dRef, dRef.plusDays(10), "UNIFORM", true, rng).getDayOfWeek())
                .isNotIn(DayOfWeek.SATURDAY, DayOfWeek.SUNDAY);
        assertThat(DistributionSampler.snapToBusinessDay(LocalDate.of(2025, 5, 3), LocalDate.of(2025, 5, 3), LocalDate.of(2025, 5, 4)))
                .isEqualTo(LocalDate.of(2025, 5, 3));
        assertThat(DistributionSampler.generateRelativeToColumn(ColumnDef.builder("t", LogicalType.TIME).build(), LocalTime.NOON, ">", rng))
                .isInstanceOf(LocalTime.class);
        assertThat(DistributionSampler.generateRelativeToColumn(ColumnDef.builder("i", LogicalType.INTEGER).build(), 10, "<", rng))
                .isInstanceOf(Integer.class);
        assertThat(DistributionSampler.generateRelativeToColumn(ColumnDef.builder("b", LogicalType.BIGINT).build(), 10L, ">=", rng))
                .isInstanceOf(Long.class);
        assertThat(DistributionSampler.generateRelativeToColumn(ColumnDef.builder("d", LogicalType.DECIMAL).scale(2).build(), BigDecimal.TEN, ">", rng))
                .isInstanceOf(BigDecimal.class);
        assertThat(DistributionSampler.generateRelativeToColumn(ColumnDef.builder("f", LogicalType.DOUBLE).build(), 10.0, "<=", rng))
                .isInstanceOf(Double.class);
        assertThat(DistributionSampler.generateRelativeToColumn(ColumnDef.builder("s", LogicalType.STRING).build(), 10, ">", rng)).isNull();

        for (LogicalType lt : LogicalType.values()) {
            ColumnDef c = ColumnDef.builder("col_" + lt.name(), lt).length(10).precision(8).scale(2).build();
            assertThat(gen.generate(null, c, null, 0L, rng, faker, Map.of(), 0.0, ref).value()).isNotNull();
        }

        // SpelExpressionEvaluator edge branches
        assertThatThrownBy(() -> new SpelExpressionEvaluator(0)).isInstanceOf(IllegalArgumentException.class);
        SpelExpressionEvaluator smallCache = new SpelExpressionEvaluator(2);
        assertThat(smallCache.evaluateBoolean("5", Map.of(), ParentContext.EMPTY)).isTrue();
        assertThat(smallCache.evaluateBoolean("0", Map.of(), ParentContext.EMPTY)).isFalse();
        assertThat(smallCache.evaluateBoolean("'true'", Map.of(), ParentContext.EMPTY)).isTrue();
        assertThat(smallCache.evaluateBoolean("new Object()", Map.of(), ParentContext.EMPTY)).isFalse();
        assertThat(smallCache.cacheSize()).isLessThanOrEqualTo(2);
        assertThat(new SpelExpressionEvaluator().validateSyntax("1".repeat(5000))).isPresent();
        assertThat(smallCache.validateParseOnly("1".repeat(5000))).isPresent();
        assertThat(smallCache.validateParseOnly("1 + (")).isPresent();
    }

    // -------------------------------------------------------------------------
    // 3. ColumnarRowPool, UniqueConstraintGuard, CorrelatedGroupGenerator,
    //    SeedFileLoader, QualityAssertionEvaluator
    // -------------------------------------------------------------------------

    @Test
    void columnarPoolUniqueGuardCorrelatedGroupsSeedLoaderAndAssertionsCoverEdgePaths(@TempDir Path tempDir) throws Exception {
        TableDef poolTbl = new TableDef(
                TableId.of("POOL_T"),
                List.of(
                        ColumnDef.builder("i", LogicalType.INTEGER).build(),
                        ColumnDef.builder("l", LogicalType.BIGINT).build(),
                        ColumnDef.builder("d", LogicalType.DOUBLE).build(),
                        ColumnDef.builder("b", LogicalType.BOOLEAN).build(),
                        ColumnDef.builder("s", LogicalType.STRING).length(12).build()
                ),
                List.of("i"),
                List.of(
                        new UniqueConstraintDef("UK_S", List.of("s"), false),
                        new UniqueConstraintDef("UK_I", List.of("i"), false),
                        new UniqueConstraintDef("UK_L", List.of("l"), false)
                ),
                List.of(), List.of()
        );

        // ColumnarRowPool typed storage + promotion from INT/LONG/DOUBLE/BOOLEAN -> OBJECT + RowView Map contract
        ColumnarRowPool pool = new ColumnarRowPool(poolTbl, List.of("i", "l", "d", "b", "s"));
        pool.add(Map.of("i", (short) 1, "l", 10L, "d", 1.5, "b", true, "s", "a"));
        pool.add(Map.of("i", (byte) 2, "l", 20L, "d", 2.5, "b", false, "s", "b"));
        Map<String, Object> nullRow = new HashMap<>();
        nullRow.put("i", null);
        pool.add(nullRow);
        // Trigger promotion to OBJECT on every primitive kind!
        pool.add(Map.of("i", "promoted-i", "l", "promoted-l", "d", "promoted-d", "b", "promoted-b", "s", "c"));

        assertThat(pool.columnKind("i")).isEqualTo(ColumnarRowPool.Kind.OBJECT);
        assertThat(pool.columnKind("l")).isEqualTo(ColumnarRowPool.Kind.OBJECT);
        assertThat(pool.columnKind("d")).isEqualTo(ColumnarRowPool.Kind.OBJECT);
        assertThat(pool.columnKind("b")).isEqualTo(ColumnarRowPool.Kind.OBJECT);
        assertThat(pool.getValue(0, 0)).isEqualTo(1);
        assertThat(pool.getValue(1, 0)).isEqualTo(2);
        assertThat(pool.getValue(2, 0)).isNull();
        assertThat(pool.getValue(3, 0)).isEqualTo("promoted-i");
        assertThatThrownBy(() -> pool.get(-1)).isInstanceOf(IndexOutOfBoundsException.class);

        Map<String, Object> rv0 = pool.get(0);
        assertThat(rv0.keySet()).containsExactlyInAnyOrder("i", "l", "d", "b", "s");
        assertThat(rv0.entrySet()).hasSize(5);
        assertThat(rv0.equals(pool.get(0))).isTrue();
        assertThat(rv0.equals(new LinkedHashMap<>(rv0))).isTrue();
        assertThat(rv0.hashCode()).isEqualTo(new LinkedHashMap<>(rv0).hashCode());
        assertThat(rv0.get(123)).isNull();

        // UniqueConstraintGuard: 1-arg constructor + all-NULL non-PK tuple + applyFallback on STRING/INTEGER/BIGINT
        UniqueConstraintGuard guard = new UniqueConstraintGuard(poolTbl);
        Map<String, Object> dupRow = new LinkedHashMap<>();
        dupRow.put("s", "x");
        dupRow.put("i", 1);
        dupRow.put("l", 1L);
        guard.record(dupRow);
        assertThat(guard.allSatisfied(dupRow)).isFalse();
        guard.applyFallback(poolTbl, dupRow, 5);
        assertThat(dupRow.get("s")).isEqualTo("00000006");
        assertThat(dupRow.get("i")).isEqualTo(1_000_005);
        assertThat(dupRow.get("l")).isEqualTo(1_000_000_005L);

        Map<String, Object> allNull = new HashMap<>();
        allNull.put("s", null);
        allNull.put("i", null);
        allNull.put("l", null);
        assertThat(guard.allSatisfied(allNull)).isTrue();

        // CorrelatedGroupGenerator with tight length truncation & unknown type
        TableDef tightTbl = new TableDef(
                TableId.of("TIGHT"),
                List.of(
                        ColumnDef.builder("email", LogicalType.STRING).length(10).build(),
                        ColumnDef.builder("city", LogicalType.STRING).length(3).build(),
                        ColumnDef.builder("zip", LogicalType.STRING).length(5).build()
                ),
                List.of(), List.of(), List.of(), List.of()
        );
        Faker faker = new Faker(Locale.US, new Random(13L));
        SplittableRandom rng = new SplittableRandom(13L);
        Map<String, Object> targetRow = new LinkedHashMap<>();
        TableConfig.CorrelatedGroupConfig pe = new TableConfig.CorrelatedGroupConfig();
        pe.setType("PERSON_EMAIL");
        pe.setColumns(Map.of("email", "email"));
        CorrelatedGroupGenerator.populateGroup(pe, tightTbl, 5L, 2, rng, faker, targetRow);
        assertThat(targetRow.get("email").toString()).hasSizeLessThanOrEqualTo(10);

        TableConfig.CorrelatedGroupConfig addr = new TableConfig.CorrelatedGroupConfig();
        addr.setType("US_ADDRESS");
        addr.setColumns(Map.of("city", "city", "zip", "zip"));
        CorrelatedGroupGenerator.populateGroup(addr, tightTbl, 0L, 0, rng, faker, targetRow);
        assertThat(targetRow.get("city").toString()).hasSizeLessThanOrEqualTo(3);

        TableConfig.CorrelatedGroupConfig unk = new TableConfig.CorrelatedGroupConfig();
        unk.setType("UNKNOWN_GRP");
        CorrelatedGroupGenerator.populateGroup(unk, tightTbl, 0L, 0, rng, faker, targetRow);

        // SeedFileLoader: loadCsv + loadRawCsv + quoted fields + every coerce type
        Path csv = tempDir.resolve("seed.csv");
        Files.writeString(csv, "i,l,d,b,s\n1,100,12.5,1,\"hello \"\"world\"\"\"\n\nNULL,200,1.25,true,plain\n", StandardCharsets.UTF_8);
        List<Map<String, Object>> seeded = SeedFileLoader.loadCsv(csv, poolTbl);
        assertThat(seeded).hasSize(2);
        assertThat(seeded.getFirst().get("b")).isEqualTo(true);
        assertThat(seeded.getFirst().get("s")).isEqualTo("hello \"world\"");
        assertThat(seeded.get(1).get("i")).isNull();
        assertThat(SeedFileLoader.loadRawCsv(csv)).hasSize(2);
        assertThat(SeedFileLoader.coerce("2025-05-01", LogicalType.DATE)).isEqualTo(LocalDate.of(2025, 5, 1));
        assertThat(SeedFileLoader.coerce("2025-05-01T10:15:00", LogicalType.TIMESTAMP))
                .isEqualTo(LocalDateTime.of(2025, 5, 1, 10, 15));

        // QualityAssertionEvaluator: missing table, maxRows fail, missing col, maxNullRate fail, minDistinct fail, pass
        QualityReport.TableQualityStats tStats = new QualityReport.TableQualityStats(
                "APP.POOL_T", TableMode.GENERATE, 10, 0, Map.of(),
                List.of(new QualityReport.ColumnQualityStats("s", 7, 3, 0.30, 2, false, 0, "a", "b"))
        );
        ProjectConfig.AssertionConfig aMissing = new ProjectConfig.AssertionConfig();
        aMissing.setTable("NO_TABLE");
        ProjectConfig.AssertionConfig aBounds = new ProjectConfig.AssertionConfig();
        aBounds.setName("bounds");
        aBounds.setTable("POOL_T");
        aBounds.setMaxRows(5L);
        aBounds.setColumn("s");
        aBounds.setMaxNullRate(0.10);
        aBounds.setMinDistinct(5L);
        ProjectConfig.AssertionConfig aBadCol = new ProjectConfig.AssertionConfig();
        aBadCol.setTable("APP.POOL_T");
        aBadCol.setColumn("no_col");

        List<QualityReport.AssertionResult> aRes = QualityAssertionEvaluator.evaluate(
                List.of(aMissing, aBounds, aBadCol), List.of(tStats));
        assertThat(aRes).hasSize(3).allSatisfy(r -> assertThat(r.passed()).isFalse());
        assertThat(aRes.get(1).details()).contains("maxRows", "maxNullRate", "minDistinct");

        // QualityReport convenience constructors
        QualityReport qr8 = new QualityReport("p", 1L, Instant.now(), 10L, 10L, 1000.0, true, List.of(tStats));
        QualityReport qr10 = new QualityReport("p", 1L, Instant.now(), 10L, 10L, 1000.0, true, List.of(tStats), aRes, false);
        assertThat(qr8.allAssertionsPassed()).isTrue();
        assertThat(qr10.allAssertionsPassed()).isFalse();
    }

    // -------------------------------------------------------------------------
    // 4. InvariantEvaluator, RollupTracker, TimeSeriesDriftTracker,
    //    SyntheticDataGenerator (previewTable, ZIPF, standalone siblingSplits, cancel)
    // -------------------------------------------------------------------------

    @Test
    void invariantEvaluatorRollupTrackerAndDriftTrackerCoverViolationAndEdgeBranches() {
        TableId parentId = TableId.of("APP", "PARENT");
        TableId childId = TableId.of("APP", "CHILD");
        TableDef parent = new TableDef(
                parentId,
                List.of(
                        ColumnDef.builder("id", LogicalType.INTEGER).nullable(false).build(),
                        ColumnDef.builder("tenant_id", LogicalType.INTEGER).nullable(false).build(),
                        ColumnDef.builder("total", LogicalType.DECIMAL).precision(10).scale(2).nullable(true).build(),
                        ColumnDef.builder("avg_v", LogicalType.DOUBLE).nullable(true).build(),
                        ColumnDef.builder("min_v", LogicalType.INTEGER).nullable(false).build(),
                        ColumnDef.builder("max_v", LogicalType.BIGINT).nullable(true).build(),
                        ColumnDef.builder("first_st", LogicalType.STRING).length(20).nullable(true).build(),
                        ColumnDef.builder("last_st", LogicalType.STRING).length(20).nullable(true).build()
                ),
                List.of("id"), List.of(), List.of(), List.of()
        );
        ForeignKeyDef fk = new ForeignKeyDef("FK_C_P", childId, List.of("parent_id"), parentId, List.of("id"), false);
        TableDef child = new TableDef(
                childId,
                List.of(
                        ColumnDef.builder("id", LogicalType.INTEGER).nullable(false).build(),
                        ColumnDef.builder("parent_id", LogicalType.INTEGER).nullable(false).build(),
                        ColumnDef.builder("tenant_id", LogicalType.INTEGER).nullable(false).build(),
                        ColumnDef.builder("seq", LogicalType.INTEGER).nullable(true).build(),
                        ColumnDef.builder("state", LogicalType.STRING).length(20).nullable(true).build(),
                        ColumnDef.builder("evt_dt", LogicalType.DATE).nullable(true).build(),
                        ColumnDef.builder("end_dt", LogicalType.DATE).nullable(true).build(),
                        ColumnDef.builder("amt", LogicalType.DECIMAL).precision(10).scale(2).nullable(true).build(),
                        ColumnDef.builder("arc1", LogicalType.STRING).length(10).nullable(true).build(),
                        ColumnDef.builder("arc2", LogicalType.STRING).length(10).nullable(true).build()
                ),
                List.of("id"), List.of(), List.of(fk), List.of()
        );
        TablePlan parentTp = new TablePlan(parent, TableMode.GENERATE, 2, List.of(), List.of(), List.of());
        TablePlan childTp = new TablePlan(child, TableMode.GENERATE, 4, List.of(fk), List.of(), List.of());
        GenerationPlan plan = new GenerationPlan(List.of(parentTp, childTp), List.of(childId, parentId), List.of());

        ProjectConfig cfg = new ProjectConfig();
        // Configure every InvariantType to deliberately exercise failure/violation & edge paths
        BusinessInvariantConfig invMissing = new BusinessInvariantConfig();
        invMissing.setTable("NO_TABLE");

        BusinessInvariantConfig invCardMissingChild = new BusinessInvariantConfig();
        invCardMissingChild.setType(BusinessInvariantConfig.InvariantType.PARENT_CHILD_CARDINALITY);
        invCardMissingChild.setTable("PARENT");
        invCardMissingChild.setChildTable("NO_CHILD");

        BusinessInvariantConfig invRow = new BusinessInvariantConfig();
        invRow.setType(BusinessInvariantConfig.InvariantType.ROW_PREDICATE);
        invRow.setTable("CHILD");
        invRow.setWhen("#row['id'] > 0");
        invRow.setExpression("#row['amt'] > 100");

        BusinessInvariantConfig invLifecycle = new BusinessInvariantConfig();
        invLifecycle.setType(BusinessInvariantConfig.InvariantType.LIFECYCLE_ORDER);
        invLifecycle.setTable("CHILD");
        invLifecycle.setOrderByColumn("seq");
        invLifecycle.setMonotonicDateColumn("evt_dt");
        invLifecycle.setFirstMatchExpression("#row['state'] == 'INIT'");
        invLifecycle.setLastMatchExpression("#row['state'] == 'DONE'");

        BusinessInvariantConfig invSum = new BusinessInvariantConfig();
        invSum.setType(BusinessInvariantConfig.InvariantType.SIBLING_SUM);
        invSum.setTable("CHILD");
        invSum.setSumColumn("amt");
        invSum.setWhen("#row['id'] > 0");
        invSum.setExpectedTotalExpression("#parent['total']");

        BusinessInvariantConfig invXor = new BusinessInvariantConfig();
        invXor.setType(BusinessInvariantConfig.InvariantType.EXCLUSIVE_GROUP);
        invXor.setTable("CHILD");
        invXor.setWhen("#row['id'] > 0");
        invXor.setColumns(List.of("arc1", "arc2"));
        invXor.setRequired(false);

        BusinessInvariantConfig invScoped = new BusinessInvariantConfig();
        invScoped.setType(BusinessInvariantConfig.InvariantType.SCOPED_FK);
        invScoped.setTable("CHILD");
        invScoped.setWhen("#row['id'] > 0");
        invScoped.setFkColumns(List.of("parent_id"));
        invScoped.setLocalColumn("tenant_id");
        invScoped.setMatchColumn("tenant_id");

        BusinessInvariantConfig invSm = new BusinessInvariantConfig();
        invSm.setType(BusinessInvariantConfig.InvariantType.STATE_MACHINE);
        invSm.setTable("CHILD");
        invSm.setStateColumn("state");
        invSm.setOrderByColumn("seq");
        invSm.setMonotonicDateColumn("evt_dt");
        invSm.setInitialState("INIT");
        invSm.setTerminalStates(List.of("DONE"));
        invSm.setAllowedTransitions(Map.of("INIT", List.of("DONE")));

        BusinessInvariantConfig invRange = new BusinessInvariantConfig();
        invRange.setType(BusinessInvariantConfig.InvariantType.NON_OVERLAPPING_RANGE);
        invRange.setTable("CHILD");
        invRange.setWhen("#row['id'] > 0");
        invRange.setFkColumns(List.of("parent_id"));
        invRange.setStartColumn("evt_dt");
        invRange.setEndColumn("end_dt");

        cfg.setInvariants(List.of(invMissing, invCardMissingChild, invRow, invLifecycle, invSum, invXor, invScoped, invSm, invRange));

        InvariantEvaluator eval = new InvariantEvaluator(plan, cfg);
        Map<String, Object> p1 = Map.of("id", 1, "tenant_id", 10, "total", new BigDecimal("50.00"));
        Map<String, Object> p2 = Map.of("id", 2, "tenant_id", 20, "total", new BigDecimal("50.00"));
        eval.recordRow(parent, p1, ParentContext.EMPTY);
        eval.recordRow(parent, p2, ParentContext.EMPTY);
        eval.recordDeferredUpdate(parentId, Map.of("id", 1), Map.of("total", new BigDecimal("99.00")));

        ParentContext p1Ctx = ParentContext.builder().drivingParent(p1).registerFkParent(fk, p1).build();
        ParentContext p2Ctx = ParentContext.builder().drivingParent(p2).registerFkParent(fk, p2).build();

        // Feed child rows violating: row predicate, lifecycle first/last/monotonic, sibling sum, XOR, scoped FK leak,
        // state machine wrong start/non-terminal/non-monotonic, and non-overlapping range (end < start & overlap!)
        eval.recordRow(child, Map.of("id", 1, "parent_id", 1, "tenant_id", 99, "seq", 1, "state", "BAD_START",
                "evt_dt", LocalDate.of(2025, 5, 10), "end_dt", LocalDate.of(2025, 5, 5), "amt", new BigDecimal("10.00"),
                "arc1", "A", "arc2", "B"), p1Ctx);
        eval.recordRow(child, Map.of("id", 2, "parent_id", 2, "tenant_id", 20, "seq", 1, "state", "INIT",
                "evt_dt", LocalDate.of(2025, 5, 10), "end_dt", LocalDate.of(2025, 5, 20), "amt", new BigDecimal("10.00")), p2Ctx);
        eval.recordRow(child, Map.of("id", 3, "parent_id", 2, "tenant_id", 20, "seq", 2, "state", "DONE",
                "evt_dt", LocalDate.of(2025, 5, 5), "end_dt", LocalDate.of(2025, 5, 15), "amt", new BigDecimal("10.00")), p2Ctx);
        eval.recordRowInvariantExhausted(childId, "custom_row_inv");

        List<QualityReport.AssertionResult> invResults = eval.evaluate();
        assertThat(invResults).hasSize(10).allSatisfy(r -> assertThat(r.passed()).isFalse());

        // RollupTracker covering SUM, AVG, MIN (empty & non-empty), MAX (empty & non-empty), FIRST, LAST + logical childFkColumns
        TableConfig pTc = new TableConfig();
        TableConfig.RollupRuleConfig rAvg = new TableConfig.RollupRuleConfig("avg_v", "CHILD", "amt", "AVG");
        TableConfig.RollupRuleConfig rMin = new TableConfig.RollupRuleConfig("min_v", "CHILD", "amt", "MIN");
        TableConfig.RollupRuleConfig rMax = new TableConfig.RollupRuleConfig("max_v", "CHILD", "amt", "MAX");
        TableConfig.RollupRuleConfig rFirst = new TableConfig.RollupRuleConfig("first_st", "CHILD", "state", "FIRST");
        rFirst.setOrderByColumn("seq");
        TableConfig.RollupRuleConfig rLast = new TableConfig.RollupRuleConfig("last_st", "CHILD", "state", "LAST");
        rLast.setOrderByColumn("seq");
        pTc.setRollups(List.of(rAvg, rMin, rMax, rFirst, rLast));
        cfg.getTables().put("APP.PARENT", pTc);

        // Build child table WITHOUT physical FK so RollupTracker resolves logical FK via childFkColumns!
        TableDef logicalChild = new TableDef(childId, child.columns(), child.primaryKeyColumns(), List.of(), List.of(), List.of());
        rAvg.setChildFkColumns(List.of("parent_id"));
        rMin.setChildFkColumns(List.of("parent_id"));
        rMax.setChildFkColumns(List.of("parent_id"));
        rFirst.setChildFkColumns(List.of("parent_id"));
        rLast.setChildFkColumns(List.of("parent_id"));
        GenerationPlan logicalPlan = new GenerationPlan(
                List.of(parentTp, new TablePlan(logicalChild, TableMode.GENERATE, 2, List.of(), List.of(), List.of())),
                List.of(childId, parentId), List.of()
        );

        RollupTracker tracker = new RollupTracker(logicalPlan, cfg, new HashMap<>());
        tracker.recordRow(parent, p1);
        tracker.recordRow(parent, p2); // p2 has 0 children -> exercises empty MIN/MAX/AVG/FIRST/LAST!
        tracker.recordRow(logicalChild, Map.of("id", 1, "parent_id", 1, "seq", 2, "state", "DONE", "amt", 30));
        tracker.recordRow(logicalChild, Map.of("id", 2, "parent_id", 1, "seq", 1, "state", "INIT", "amt", 10L));

        List<Map<String, Object>> capturedUpdates = new java.util.ArrayList<>();
        RowSink captureSink = new RowSink() {
            @Override public void onRow(GeneratedRow row) {}
            @Override public void onDeferredUpdate(TableId tableId, Map<String, Object> pkValues, Map<String, Object> updates) {
                capturedUpdates.add(new LinkedHashMap<>(updates));
            }
        };
        tracker.emitDeferredUpdates(captureSink, Map.of(), eval);
        assertThat(capturedUpdates).hasSize(2);
        assertThat(capturedUpdates.getFirst())
                .containsEntry("avg_v", 20.0)
                .containsEntry("min_v", 10)
                .containsEntry("max_v", 30L)
                .containsEntry("first_st", "INIT")
                .containsEntry("last_st", "DONE");
        assertThat(capturedUpdates.get(1)).containsEntry("min_v", 0);

        // TimeSeriesDriftTracker: 4-arg overload, statistical curve shock, local partition, parent.* partition, global, initialValue, initialExpression fallback, INT/BIGINT/DOUBLE
        TimeSeriesDriftConfig dInt = new TimeSeriesDriftConfig();
        dInt.setColumn("seq");
        dInt.setPartitionBy("state");
        dInt.setInitialExpression("1 / 0"); // runtime exception falls back cleanly
        dInt.setInitialValue(10.0);
        dInt.setMin(1.0);
        dInt.setMax(50.0);

        TimeSeriesDriftConfig dGlobal = new TimeSeriesDriftConfig();
        dGlobal.setColumn("amt");
        dGlobal.setPartitionBy("parent.tenant_id");
        TimeSeriesDriftTracker tsTracker = TimeSeriesDriftTracker.create(child, List.of(dInt, dGlobal), cfg, null);
        SplittableRandom rng = new SplittableRandom(31L);
        Map<String, Object> rowA = new LinkedHashMap<>();
        rowA.put("state", "OPEN");
        TimeSeriesDriftTracker.PendingUpdates u1 = tsTracker.previewForRow(rowA, p1Ctx, rng);
        tsTracker.commit(u1);
        Map<String, Object> rowB = new LinkedHashMap<>();
        rowB.put("state", "OPEN");
        TimeSeriesDriftTracker.PendingUpdates u2 = tsTracker.previewForRow(rowB, p1Ctx, rng);
        tsTracker.commit(u2);
        assertThat(rowA.get("seq")).isInstanceOf(Integer.class);
        assertThat(rowB.get("amt")).isInstanceOf(BigDecimal.class);
        assertThat(TimeSeriesDriftTracker.reflect(120.0, 0.0, 100.0)).isBetween(0.0, 100.0);
    }

    @Test
    void syntheticDataGeneratorCoversPreviewTableZipfStandaloneSplitsAndCancellation() throws Exception {
        TableId pId = TableId.of("SHOP", "CUSTOMER");
        TableId cId = TableId.of("SHOP", "ALLOCATION");

        TableDef customer = new TableDef(
                pId,
                List.of(
                        ColumnDef.builder("id", LogicalType.BIGINT).identity(true).nullable(false).build(),
                        ColumnDef.builder("tier", LogicalType.STRING).length(20).nullable(false).build()
                ),
                List.of("id"), List.of(), List.of(), List.of()
        );
        TableDef allocation = new TableDef(
                cId,
                List.of(
                        ColumnDef.builder("id", LogicalType.BIGINT).identity(true).nullable(false).build(),
                        ColumnDef.builder("customer_id", LogicalType.BIGINT).nullable(false).build(),
                        ColumnDef.builder("share_amt", LogicalType.DECIMAL).precision(10).scale(2).nullable(false).build(),
                        ColumnDef.builder("evt_date", LogicalType.DATE).nullable(false).build(),
                        ColumnDef.builder("status", LogicalType.STRING).length(20).nullable(false).build()
                ),
                List.of("id"), List.of(),
                List.of(new ForeignKeyDef("FK_ALLOC_CUST", cId, List.of("customer_id"), pId, List.of("id"), false)),
                List.of()
        );
        SchemaModel schema = new SchemaModel(DialectType.POSTGRESQL, List.of(customer, allocation));

        // 1. Standalone table with siblingSplits (rows=12, no minPerParent/maxPerParent) -> hits planStandaloneWithSiblingSplits!
        ProjectConfig splitCfg = new ProjectConfig();
        TableConfig pTc = new TableConfig();
        pTc.setRows(4);
        splitCfg.getTables().put("SHOP.CUSTOMER", pTc);

        TableConfig cTc = new TableConfig();
        cTc.setRows(12);
        SiblingSplitConfig split = new SiblingSplitConfig();
        split.setName("pct100");
        split.setColumn("share_amt");
        split.setTargetTotal(new BigDecimal("100.00"));
        cTc.setSiblingSplits(List.of(split));
        splitCfg.getTables().put("SHOP.ALLOCATION", cTc);

        SyntheticDataGenerator generator = new SyntheticDataGenerator();
        RowSink.InMemory sink = new RowSink.InMemory();
        QualityReport qr = generator.generate(schema, splitCfg, sink);
        assertThat(qr.totalRowsGenerated()).isEqualTo(16);

        // 2. ZIPF fkDistribution with minPerParent / maxPerParent -> hits RowAssignmentPlanner ZIPF branch!
        TableConfig zipfTc = new TableConfig();
        zipfTc.setParentTable("SHOP.CUSTOMER");
        zipfTc.setMinPerParent(1);
        zipfTc.setMaxPerParent(5);
        zipfTc.setFkDistribution("ZIPF");
        ProjectConfig zipfCfg = new ProjectConfig();
        zipfCfg.getTables().put("SHOP.CUSTOMER", pTc);
        zipfCfg.getTables().put("SHOP.ALLOCATION", zipfTc);
        RowSink.InMemory zipfSink = new RowSink.InMemory();
        generator.generate(schema, zipfCfg, zipfSink);
        assertThat(zipfSink.rowsFor(cId)).hasSizeGreaterThanOrEqualTo(4);

        // 3. previewTable exercising TableGenerationPlanner.copyForPreview (scenarios, parentCardinalityRules, stateMachine)
        TableConfig previewTc = new TableConfig();
        previewTc.setRows(100);
        previewTc.setMaxPerParent(10);
        TableConfig.ScenarioConfig sc = new TableConfig.ScenarioConfig();
        sc.setName("edge");
        sc.setCount(20);
        previewTc.setScenarios(List.of(sc));
        StateMachineConfig sm = new StateMachineConfig();
        sm.setStateColumn("status");
        sm.setDateColumn("evt_date");
        sm.setInitialState("NEW");
        sm.setMaxTransitions(12);
        sm.setStates(List.of(
                StateMachineConfig.StateConfig.of("NEW", false, 0, 2, List.of(StateMachineConfig.TransitionConfig.of("DONE", 10))),
                StateMachineConfig.StateConfig.of("DONE", true, 1, 3, List.of())
        ));
        previewTc.setParentCardinalityRules(List.of(ParentCardinalityRuleConfig.of("pcr", "#parent['id'] > 0", 1, 8)));
        previewTc.setStateMachine(sm);
        ProjectConfig previewCfg = new ProjectConfig();
        previewCfg.getTables().put("SHOP.CUSTOMER", pTc);
        previewCfg.getTables().put("SHOP.ALLOCATION", previewTc);

        List<GeneratedRow> previewRows = generator.previewTable(schema, previewCfg, cId, 8, null);
        assertThat(previewRows).isNotEmpty().hasSizeLessThanOrEqualTo(8);

        // Also exercise previewTable with lifecycleChain step maxCount capping
        TableConfig lcPreviewTc = new TableConfig();
        LifecycleChainConfig lcPrev = new LifecycleChainConfig();
        lcPrev.setDateColumn("evt_date");
        lcPrev.setSteps(List.of(LifecycleChainConfig.LifecycleStepConfig.of("created", 1, 10)));
        lcPreviewTc.setLifecycleChain(lcPrev);
        ProjectConfig lcPreviewCfg = new ProjectConfig();
        lcPreviewCfg.getTables().put("SHOP.CUSTOMER", pTc);
        lcPreviewCfg.getTables().put("SHOP.ALLOCATION", lcPreviewTc);
        assertThat(generator.previewTable(schema, lcPreviewCfg, cId, 8, null)).isNotEmpty();

        // 4. Cancellation raises RunCancelledException
        assertThatThrownBy(() -> generator.generate(schema, splitCfg, new RowSink.InMemory(), null, ExistingKeyProvider.EMPTY, () -> true))
                .isInstanceOf(RunCancelledException.class);
    }

    @Test
    void copulaTemporalMarginalsScd2FkSharingAndPipelinePrePopulatedPartitionsWorkEndToEnd() throws Exception {
        TableId acctId = TableId.of("FIN", "ACCOUNT");
        TableId evId = TableId.of("FIN", "EVENTS");
        TableId histId = TableId.of("FIN", "ACCT_HISTORY");

        TableDef acct = new TableDef(
                acctId,
                List.of(
                        ColumnDef.builder("id", LogicalType.BIGINT).identity(true).nullable(false).build(),
                        ColumnDef.builder("tenant_code", LogicalType.STRING).length(10).nullable(false).build(),
                        ColumnDef.builder("credit_score", LogicalType.INTEGER).nullable(false).build()
                ),
                List.of("id"), List.of(), List.of(), List.of()
        );
        TableDef events = new TableDef(
                evId,
                List.of(
                        ColumnDef.builder("id", LogicalType.BIGINT).identity(true).nullable(false).build(),
                        ColumnDef.builder("acct_id", LogicalType.BIGINT).nullable(false).build(),
                        ColumnDef.builder("local_tenant", LogicalType.STRING).length(10).nullable(false).build(),
                        ColumnDef.builder("room_code", LogicalType.STRING).length(10).nullable(false).build(),
                        ColumnDef.builder("drift_group", LogicalType.STRING).length(10).nullable(false).build(),
                        ColumnDef.builder("start_dt", LogicalType.DATE).nullable(false).build(),
                        ColumnDef.builder("end_dt", LogicalType.DATE).nullable(false).build(),
                        ColumnDef.builder("recent_dt", LogicalType.DATE).nullable(false).build(),
                        ColumnDef.builder("seas_ts", LogicalType.TIMESTAMP).nullable(false).build(),
                        ColumnDef.builder("big_metric", LogicalType.BIGINT).nullable(false).build(),
                        ColumnDef.builder("dbl_metric", LogicalType.DOUBLE).nullable(false).build(),
                        ColumnDef.builder("drift_val", LogicalType.DOUBLE).nullable(false).build()
                ),
                List.of("id"), List.of(),
                List.of(new ForeignKeyDef("FK_EV_ACCT", evId, List.of("acct_id"), acctId, List.of("id"), false)),
                List.of()
        );
        TableDef history = new TableDef(
                histId,
                List.of(
                        ColumnDef.builder("id", LogicalType.BIGINT).identity(true).nullable(false).build(),
                        ColumnDef.builder("acct_id", LogicalType.BIGINT).nullable(false).build(),
                        ColumnDef.builder("entity_code", LogicalType.STRING).length(16).nullable(false).build(),
                        ColumnDef.builder("eff_ts", LogicalType.TIMESTAMP).nullable(false).build(),
                        ColumnDef.builder("exp_ts", LogicalType.TIMESTAMP).nullable(false).build(),
                        ColumnDef.builder("is_current", LogicalType.BOOLEAN).nullable(false).build()
                ),
                List.of("id"), List.of(),
                List.of(new ForeignKeyDef("FK_HIST_ACCT", histId, List.of("acct_id"), acctId, List.of("id"), false)),
                List.of()
        );
        SchemaModel schema = new SchemaModel(DialectType.POSTGRESQL, List.of(acct, events, history));

        ProjectConfig cfg = new ProjectConfig();
        TableConfig acctTc = new TableConfig();
        acctTc.setRows(6);
        // AUTO credit_score (no explicit RANGE) forces TableCopulaRuntime empirical parent CDF fallback!
        ColumnRuleConfig tenantRule = new ColumnRuleConfig();
        tenantRule.setType(GeneratorType.CODE_SET);
        tenantRule.setValues(List.of(new ColumnRuleConfig.WeightedValue("T1", 50), new ColumnRuleConfig.WeightedValue("T2", 50)));
        acctTc.getColumns().put("tenant_code", tenantRule);
        cfg.getTables().put("FIN.ACCOUNT", acctTc);

        TableConfig evTc = new TableConfig();
        evTc.setRows(10);
        evTc.getColumns().put("local_tenant", tenantRule);

        ColumnRuleConfig recentRule = new ColumnRuleConfig();
        recentRule.setType(GeneratorType.RANGE);
        recentRule.setDistribution("RECENT_WEIGHTED");
        recentRule.setStartDate("2024-01-01");
        recentRule.setEndDate("2025-01-01");
        evTc.getColumns().put("recent_dt", recentRule);

        ColumnRuleConfig seasRule = new ColumnRuleConfig();
        seasRule.setType(GeneratorType.RANGE);
        seasRule.setDistribution("SEASONAL");
        seasRule.setStartDate("2024-01-01");
        seasRule.setEndDate("2025-01-01");
        SeasonalPatternConfig sp = new SeasonalPatternConfig();
        sp.setPreset("BUSINESS_HOURS");
        seasRule.setSeasonalPattern(sp);
        evTc.getColumns().put("seas_ts", seasRule);

        // Linked columns correlating temporal RECENT_WEIGHTED + SEASONAL + BIGINT + DOUBLE + parent.credit_score
        LinkedColumnsConfig link = new LinkedColumnsConfig();
        link.setName("temporal_and_parent");
        link.setColumns(List.of("recent_dt", "seas_ts", "big_metric", "dbl_metric"));
        link.setParentColumns(List.of("parent.credit_score"));
        link.setCorrelations(List.of(
                new LinkedColumnsConfig.CorrelationPair("recent_dt", "seas_ts", 0.6),
                new LinkedColumnsConfig.CorrelationPair("big_metric", "dbl_metric", 0.7),
                new LinkedColumnsConfig.CorrelationPair("dbl_metric", "parent.credit_score", 0.5)
        ));
        evTc.setLinkedColumns(List.of(link));

        // Scenario overriding big_metric hits TableCopulaRuntime.hasOverride
        TableConfig.ScenarioConfig sc = new TableConfig.ScenarioConfig();
        sc.setName("override_big");
        sc.setCount(2);
        ColumnRuleConfig fixedBig = new ColumnRuleConfig();
        fixedBig.setType(GeneratorType.CONSTANT);
        fixedBig.setConstantValue(777L);
        sc.setColumnOverrides(Map.of("big_metric", fixedBig));
        evTc.setScenarios(List.of(sc));

        // Scoped FK matching on non-FK local_tenant column
        ScopedForeignKeyConfig sfk = ScopedForeignKeyConfig.of("same_tenant", List.of("acct_id"), "tenant_code", "local_tenant");
        sfk.setFallbackPolicy(ScopedForeignKeyConfig.FallbackPolicy.ANY_PARENT);
        evTc.setScopedForeignKeys(List.of(sfk));

        // Non-overlapping range partitioned by non-FK room_code
        NonOverlappingRangeConfig nr = NonOverlappingRangeConfig.of("rooms", "start_dt", "end_dt", 2, 5, 1, 2);
        nr.setPartitionColumns(List.of("room_code"));
        evTc.setNonOverlappingRanges(List.of(nr));

        // Time-series drift partitioned by non-FK drift_group
        TimeSeriesDriftConfig ts = new TimeSeriesDriftConfig();
        ts.setColumn("drift_val");
        ts.setPartitionBy("drift_group");
        evTc.setTimeSeriesDrifts(List.of(ts));

        // Deliberately unsatisfiable rowInvariant with maxRetries=1 to exercise exhaustion tracking
        RowInvariantConfig badRi = RowInvariantConfig.of("always_false", "false");
        badRi.setMaxRetries(1);
        evTc.setRowInvariants(List.of(badRi));
        cfg.getTables().put("FIN.EVENTS", evTc);

        // SCD Type 2 child table with active FK & BOOLEAN currentFlagColumn -> exercises Scd2PlanManager FK sharing & boolean flag
        TableConfig histTc = new TableConfig();
        histTc.setRows(6);
        TableConfig.Scd2Config scd2 = new TableConfig.Scd2Config();
        scd2.setEntityKeyColumn("entity_code");
        scd2.setEffectiveDateColumn("eff_ts");
        scd2.setExpirationDateColumn("exp_ts");
        scd2.setCurrentFlagColumn("is_current");
        scd2.setMinVersions(2);
        scd2.setMaxVersions(2);
        histTc.setScd2(scd2);
        cfg.getTables().put("FIN.ACCT_HISTORY", histTc);

        SyntheticDataGenerator generator = new SyntheticDataGenerator();
        RowSink.InMemory sink = new RowSink.InMemory();
        QualityReport qr = generator.generate(schema, cfg, sink);

        assertThat(sink.rowsFor(evId)).hasSize(10);
        assertThat(sink.rowsFor(evId).getFirst().values().get("big_metric")).isEqualTo(777L);
        assertThat(sink.rowsFor(evId).getFirst().values().get("seas_ts")).isInstanceOf(LocalDateTime.class);
        assertThat(sink.rowsFor(histId)).hasSize(6);
        // Versions of entity 0 share the exact same acct_id FK and entity_code, with boolean current flag false -> true!
        assertThat(sink.rowsFor(histId).get(0).values().get("acct_id"))
                .isEqualTo(sink.rowsFor(histId).get(1).values().get("acct_id"));
        assertThat(sink.rowsFor(histId).get(0).values().get("is_current")).isEqualTo(false);
        assertThat(sink.rowsFor(histId).get(1).values().get("is_current")).isEqualTo(true);
        assertThat(qr.allAssertionsPassed()).isFalse(); // due to always_false rowInvariant exhaustion!
    }
}
