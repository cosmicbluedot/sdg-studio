package dev.sdg.core.generator;

import dev.sdg.core.config.ColumnRuleConfig;
import dev.sdg.core.config.GeneratorType;
import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.TableConfig;
import dev.sdg.core.config.TableMode;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.LogicalType;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.schema.TableId;
import dev.sdg.core.schema.UniqueConstraintDef;
import net.datafaker.Faker;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ColumnGeneratorAndPoolBehaviorTest {

    private static final LocalDateTime REF_DATE_TIME = LocalDateTime.of(2025, 6, 15, 12, 30, 0);

    // -------------------------------------------------------------------------
    // ColumnValueGenerator, PayloadTemplateRenderer, DynamicDateParser,
    // DistributionSampler, AutoValueGenerator, SpelExpressionEvaluator
    // -------------------------------------------------------------------------

    @Test
    void generatesSequencePatternRegexAndAllStringCharsets() {
        ColumnValueGenerator gen = new ColumnValueGenerator();
        SplittableRandom rng = new SplittableRandom(7L);
        Faker faker = new Faker(Locale.US, new Random(7L));
        TableDef tbl = buildValuesTable();

        // 8-arg generate overload + SEQUENCE across DECIMAL & STRING
        ColumnRuleConfig seqRule = new ColumnRuleConfig();
        seqRule.setType(GeneratorType.SEQUENCE);
        seqRule.setStart(10L);
        seqRule.setStep(5L);
        assertThat(gen.generate(tbl, col(tbl, "dec_col"), seqRule, 2L, rng, faker, Map.of(), 0.0).value())
                .isEqualTo(BigDecimal.valueOf(20));
        assertThat(gen.generate(tbl, col(tbl, "str_col"), seqRule, 2L, rng, faker, Map.of(), 0.0).value())
                .isEqualTo("20");

        ColumnRuleConfig patRule = new ColumnRuleConfig();
        patRule.setType(GeneratorType.PATTERN);
        patRule.setMask("#?a*-X");
        assertThat(gen.generate(tbl, col(tbl, "str_col"), patRule, 0L, rng, faker, Map.of(), 0.0, REF_DATE_TIME).value().toString())
                .matches("\\d[A-Z][a-z][A-Z0-9]-X");

        ColumnRuleConfig rxRule = new ColumnRuleConfig();
        rxRule.setType(GeneratorType.REGEX);
        assertThat(gen.generate(tbl, col(tbl, "str_col"), rxRule, 0L, rng, faker, Map.of(), 0.0, REF_DATE_TIME).value().toString())
                .matches("[A-Z]{3}[0-9]{5}");

        for (String cs : List.of("ALPHA", "UPPERCASE", "LOWERCASE", "NUMERIC", "ALPHANUMERIC_UPPER", "OTHER")) {
            ColumnRuleConfig sr = new ColumnRuleConfig();
            sr.setType(GeneratorType.STRING);
            sr.setCharset(cs);
            sr.setMinLength(6);
            sr.setMaxLength(6);
            assertThat(gen.generate(tbl, col(tbl, "str_col"), sr, 0L, rng, faker, Map.of(), 0.0, REF_DATE_TIME).value().toString())
                    .hasSize(6);
        }
    }

    @Test
    void fallsBackCleanlyForEmptyCodeSetWeightedMixConditionalAndBlankComputed() {
        ColumnValueGenerator gen = new ColumnValueGenerator();
        SplittableRandom rng = new SplittableRandom(7L);
        Faker faker = new Faker(Locale.US, new Random(7L));
        TableDef tbl = buildValuesTable();

        ColumnRuleConfig emptyCodeSet = new ColumnRuleConfig();
        emptyCodeSet.setType(GeneratorType.CODE_SET);
        assertThat(gen.generate(tbl, col(tbl, "str_col"), emptyCodeSet, 0L, rng, faker, Map.of(), 0.0, REF_DATE_TIME).value()).isNotNull();

        ColumnRuleConfig emptyMix = new ColumnRuleConfig();
        emptyMix.setType(GeneratorType.WEIGHTED_MIX);
        assertThat(gen.generate(tbl, col(tbl, "str_col"), emptyMix, 0L, rng, faker, Map.of(), 0.0, REF_DATE_TIME).value()).isNotNull();

        ColumnRuleConfig nullVarMix = new ColumnRuleConfig();
        nullVarMix.setType(GeneratorType.WEIGHTED_MIX);
        nullVarMix.setVariants(List.of(ColumnRuleConfig.WeightedVariant.of("v", 1, null)));
        assertThat(gen.generate(tbl, col(tbl, "str_col"), nullVarMix, 0L, rng, faker, Map.of(), 0.0, REF_DATE_TIME).value()).isNull();
        assertThat(gen.generate(tbl, col(tbl, "req_str"), nullVarMix, 0L, rng, faker, Map.of(), 0.0, REF_DATE_TIME).value()).isNotNull();

        ColumnRuleConfig condNullBranch = new ColumnRuleConfig();
        condNullBranch.setType(GeneratorType.CONDITIONAL);
        condNullBranch.setWhen("false");
        assertThat(gen.generate(tbl, col(tbl, "str_col"), condNullBranch, 0L, rng, faker, Map.of(), 0.0, REF_DATE_TIME).value()).isNull();
        assertThat(gen.generate(tbl, col(tbl, "req_str"), condNullBranch, 0L, rng, faker, Map.of(), 0.0, REF_DATE_TIME).value()).isNotNull();

        ColumnRuleConfig blankComp = new ColumnRuleConfig();
        blankComp.setType(GeneratorType.COMPUTED);
        blankComp.setExpression("   ");
        assertThat(gen.generate(tbl, col(tbl, "str_col"), blankComp, 0L, rng, faker, Map.of(), 0.0, REF_DATE_TIME).value()).isNull();
    }

    @Test
    void normalizesInvertedRangesAndSupportsCustomStrategyOverrideAndEdgeCaseRate() {
        ColumnValueGenerator gen = new ColumnValueGenerator();
        SplittableRandom rng = new SplittableRandom(7L);
        Faker faker = new Faker(Locale.US, new Random(7L));
        TableDef tbl = buildValuesTable();

        ColumnRuleConfig subDayTs = new ColumnRuleConfig();
        subDayTs.setType(GeneratorType.RANGE);
        subDayTs.setStartDate("NOW");
        subDayTs.setEndDate("NOW-2h");
        assertThat(gen.generate(tbl, col(tbl, "ts_col"), subDayTs, 0L, rng, faker, Map.of(), 0.0, REF_DATE_TIME).value())
                .isInstanceOf(LocalDateTime.class);

        ColumnRuleConfig invDate = new ColumnRuleConfig();
        invDate.setType(GeneratorType.RANGE);
        invDate.setStartDate("2025-05-10");
        invDate.setEndDate("2025-05-01");
        assertThat(gen.generate(tbl, col(tbl, "dt_col"), invDate, 0L, rng, faker, Map.of(), 0.0, REF_DATE_TIME).value())
                .isInstanceOf(LocalDate.class);

        ColumnRuleConfig invNum = new ColumnRuleConfig();
        invNum.setType(GeneratorType.RANGE);
        invNum.setMin(BigDecimal.valueOf(50));
        invNum.setMax(BigDecimal.TEN);
        assertThat(gen.generate(tbl, col(tbl, "big_col"), invNum, 0L, rng, faker, Map.of(), 0.0, REF_DATE_TIME).value()).isInstanceOf(Long.class);
        assertThat(gen.generate(tbl, col(tbl, "dbl_col"), invNum, 0L, rng, faker, Map.of(), 0.0, REF_DATE_TIME).value()).isInstanceOf(Double.class);

        ColumnValueGenerator customGen = new ColumnValueGenerator();
        customGen.registerStrategy(GeneratorType.CONSTANT, c -> "OVERRIDE");
        ColumnRuleConfig constRule = new ColumnRuleConfig();
        constRule.setType(GeneratorType.CONSTANT);
        assertThat(customGen.generate(tbl, col(tbl, "str_col"), constRule, 0L, rng, faker, Map.of(), 0.0, REF_DATE_TIME).value())
                .isEqualTo("OVERRIDE");

        ColumnRuleConfig edgeRule = new ColumnRuleConfig();
        edgeRule.setType(GeneratorType.STRING);
        edgeRule.setEdgeCaseRate(1.0);
        assertThat(gen.generate(tbl, col(tbl, "str_col"), edgeRule, 0L, rng, faker, Map.of(), 0.0, REF_DATE_TIME).edgeCase()).isTrue();
    }

    @Test
    void generatesRelativeDatesWithBusinessDaysAndLegacyDatesAcrossColumnTypes() {
        ColumnValueGenerator gen = new ColumnValueGenerator();
        SplittableRandom rng = new SplittableRandom(7L);
        Faker faker = new Faker(Locale.US, new Random(7L));
        TableDef tbl = buildValuesTable();

        ColumnRuleConfig relTs = new ColumnRuleConfig();
        relTs.setType(GeneratorType.RELATIVE_DATE);
        relTs.setAfterColumn("base");
        relTs.setMinDays(1);
        relTs.setMaxDays(5);
        relTs.setBusinessDaysOnly(true);
        assertThat(gen.generate(tbl, col(tbl, "ts_col"), relTs, 0L, rng, faker,
                Map.of("base", LocalDateTime.of(2025, 5, 2, 10, 0)), 0.0, REF_DATE_TIME).value()).isInstanceOf(LocalDateTime.class);
        assertThat(gen.generate(tbl, col(tbl, "dt_col"), relTs, 0L, rng, faker,
                Map.of("base", "2025-05-02"), 0.0, REF_DATE_TIME).value()).isInstanceOf(LocalDate.class);

        ColumnRuleConfig leg = new ColumnRuleConfig();
        leg.setType(GeneratorType.LEGACY_DATE);
        leg.setStartDate("2025-05-10");
        leg.setEndDate("2025-05-01");
        assertThat(gen.generate(tbl, col(tbl, "big_col"), leg, 0L, rng, faker, Map.of(), 0.0, REF_DATE_TIME).value()).isInstanceOf(Long.class);
        assertThat(gen.generate(tbl, col(tbl, "dec_col"), leg, 0L, rng, faker, Map.of(), 0.0, REF_DATE_TIME).value()).isInstanceOf(BigDecimal.class);
        assertThat(gen.generate(tbl, col(tbl, "str_col"), leg, 0L, rng, faker, Map.of(), 0.0, REF_DATE_TIME).value()).isInstanceOf(String.class);
    }

    @Test
    void generatesAllFakerProvidersAndPayloadTemplates() {
        ColumnValueGenerator gen = new ColumnValueGenerator();
        SplittableRandom rng = new SplittableRandom(7L);
        Faker faker = new Faker(Locale.US, new Random(7L));
        TableDef tbl = buildValuesTable();
        ColumnDef strCol = col(tbl, "str_col");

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
            assertThat(gen.generate(tbl, strCol, fr, 0L, rng, faker, Map.of(), 0.0, REF_DATE_TIME).value())
                    .as("Faker provider %s", p).isNotNull();
        }

        ColumnRuleConfig xmlDef = new ColumnRuleConfig();
        xmlDef.setType(GeneratorType.PAYLOAD);
        xmlDef.setPayloadFormat("XML");
        assertThat(gen.generate(tbl, strCol, xmlDef, 0L, rng, faker, Map.of(), 0.0, REF_DATE_TIME).value().toString())
                .startsWith("<payload>");

        ColumnRuleConfig jsonDef = new ColumnRuleConfig();
        jsonDef.setType(GeneratorType.PAYLOAD);
        assertThat(gen.generate(tbl, strCol, jsonDef, 0L, rng, faker, Map.of(), 0.0, REF_DATE_TIME).value().toString())
                .startsWith("{\"id\":");

        ColumnRuleConfig customPayload = new ColumnRuleConfig();
        customPayload.setType(GeneratorType.PAYLOAD);
        customPayload.setPayloadTemplate("{{enum:A,B}}|{{int:10,12}}|{{int:5}}|{{uuid}}|{{date}}|{{date:TODAY-1d}}|{{row.k}}|{{row.missing}}|{{raw}}");
        String rendered = gen.generate(tbl, strCol, customPayload, 0L, rng, faker,
                Map.of("k", "VAL"), 0.0, REF_DATE_TIME).value().toString();
        assertThat(rendered).contains("|VAL||raw").contains("2025-06-14");
    }

    @Test
    void parsesDynamicDateAnchorsUnitsAndRejectsInvalidExpressions() {
        LocalDate dRef = LocalDate.of(2025, 6, 15);

        assertThat(DynamicDateParser.parseDate("START_OF_MONTH", dRef)).isEqualTo(LocalDate.of(2025, 6, 1));
        assertThat(DynamicDateParser.parseDate("END_OF_MONTH", dRef)).isEqualTo(LocalDate.of(2025, 6, 30));
        assertThat(DynamicDateParser.parseDate("START_OF_YEAR", dRef)).isEqualTo(LocalDate.of(2025, 1, 1));
        assertThat(DynamicDateParser.parseDate("END_OF_YEAR", dRef)).isEqualTo(LocalDate.of(2025, 12, 31));
        assertThat(DynamicDateParser.parseDate("TODAY+2w-48h-1440min", dRef)).isEqualTo(dRef.plusDays(11));

        assertThat(DynamicDateParser.parseDateTime("START_OF_MONTH+1w-1y+3h+15min", REF_DATE_TIME, LocalTime.NOON))
                .isEqualTo(LocalDateTime.of(2024, 6, 8, 15, 15));
        assertThat(DynamicDateParser.parseDateTime("END_OF_MONTH", REF_DATE_TIME, LocalTime.MIN))
                .isEqualTo(LocalDateTime.of(2025, 6, 30, 0, 0));
        assertThat(DynamicDateParser.parseDateTime("START_OF_YEAR", REF_DATE_TIME, LocalTime.MIN))
                .isEqualTo(LocalDateTime.of(2025, 1, 1, 0, 0));
        assertThat(DynamicDateParser.parseDateTime("END_OF_YEAR", REF_DATE_TIME, LocalTime.MIN))
                .isEqualTo(LocalDateTime.of(2025, 12, 31, 0, 0));

        assertThat(DynamicDateParser.hasTimePrecision("CURRENT_TIMESTAMP")).isTrue();
        assertThat(DynamicDateParser.hasTimePrecision("TODAY+30min")).isTrue();

        assertThatThrownBy(() -> DynamicDateParser.parseDate(" ", dRef)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> DynamicDateParser.parseDateTime(" ", REF_DATE_TIME, null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> DynamicDateParser.parseDate("TODAY+bad", dRef)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> DynamicDateParser.parseDateTime("NOW+bad", REF_DATE_TIME, null)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void samplesRelativeColumnsBusinessDaysAllLogicalTypesAndEvaluatesSpelEdgeCases() {
        ColumnValueGenerator gen = new ColumnValueGenerator();
        SplittableRandom rng = new SplittableRandom(7L);
        Faker faker = new Faker(Locale.US, new Random(7L));
        LocalDate dRef = LocalDate.of(2025, 6, 15);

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
        assertThat(DistributionSampler.generateRelativeToColumn(ColumnDef.builder("s", LogicalType.STRING).build(), 10, ">", rng))
                .isNull();

        for (LogicalType lt : LogicalType.values()) {
            ColumnDef c = ColumnDef.builder("col_" + lt.name(), lt).length(10).precision(8).scale(2).build();
            assertThat(gen.generate(null, c, null, 0L, rng, faker, Map.of(), 0.0, REF_DATE_TIME).value()).isNotNull();
        }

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
    // ColumnarRowPool, UniqueConstraintGuard, CorrelatedGroupGenerator,
    // SeedFileLoader, QualityAssertionEvaluator
    // -------------------------------------------------------------------------

    @Test
    void promotesColumnarRowPoolPrimitiveColumnsToObjectAndSatisfiesMapContract() {
        TableDef poolTbl = buildPoolTable();
        ColumnarRowPool pool = new ColumnarRowPool(poolTbl, List.of("i", "l", "d", "b", "s"));
        pool.add(Map.of("i", (short) 1, "l", 10L, "d", 1.5, "b", true, "s", "a"));
        pool.add(Map.of("i", (byte) 2, "l", 20L, "d", 2.5, "b", false, "s", "b"));
        Map<String, Object> nullRow = new HashMap<>();
        nullRow.put("i", null);
        pool.add(nullRow);
        // Trigger promotion to OBJECT on every primitive kind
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
    }

    @Test
    void enforcesUniqueConstraintGuardFallbacksAndAllNullTuples() {
        TableDef poolTbl = buildPoolTable();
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
    }

    @Test
    void populatesCorrelatedGroupsWithLengthTruncationAndIgnoresUnknownType() {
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
    }

    @Test
    void loadsSeedCsvWithQuotedFieldsNullsAndTemporalCoercion(@TempDir Path tempDir) throws Exception {
        TableDef poolTbl = buildPoolTable();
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
    }

    @Test
    void evaluatesQualityAssertionsAndQualityReportConvenienceConstructors() {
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

        QualityReport qr8 = new QualityReport("p", 1L, Instant.now(), 10L, 10L, 1000.0, true, List.of(tStats));
        QualityReport qr10 = new QualityReport("p", 1L, Instant.now(), 10L, 10L, 1000.0, true, List.of(tStats), aRes, false);
        assertThat(qr8.allAssertionsPassed()).isTrue();
        assertThat(qr10.allAssertionsPassed()).isFalse();
    }

    // -------------------------------------------------------------------------
    // Shared fixtures
    // -------------------------------------------------------------------------

    private static ColumnDef col(TableDef tbl, String name) {
        return tbl.findColumn(name).orElseThrow();
    }

    private static TableDef buildValuesTable() {
        return new TableDef(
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
    }

    @Test
    void autoValueGeneratorHonorsOneSidedCheckBoundsAndDecimalPrecision() throws Exception {
        String ddl = """
                CREATE TABLE employees (
                    employee_id BIGINT PRIMARY KEY,
                    salary_usd NUMERIC(12, 2) NOT NULL CHECK (salary_usd >= 30000.00),
                    tax_rate NUMERIC(5, 4) NOT NULL CHECK (tax_rate >= 0),
                    freezer_temp_c INTEGER NOT NULL CHECK (freezer_temp_c <= -15)
                );
                """;
        dev.sdg.core.schema.SchemaModel schema = new dev.sdg.core.parser.DdlSchemaParser()
                .parse(ddl, dev.sdg.core.dialect.DialectType.POSTGRESQL);
        ProjectConfig cfg = new ProjectConfig();
        cfg.setDialect(dev.sdg.core.dialect.DialectType.POSTGRESQL);
        cfg.setSeed(2026L);
        cfg.setDefaultRows(50);

        RowSink.InMemory sink = new RowSink.InMemory();
        new SyntheticDataGenerator().generate(schema, cfg, sink);

        var rows = sink.rowsFor(schema.findTable("employees").orElseThrow().id());
        assertThat(rows).hasSize(50);
        for (var row : rows) {
            BigDecimal salary = new BigDecimal(row.values().get("salary_usd").toString());
            BigDecimal taxRate = new BigDecimal(row.values().get("tax_rate").toString());
            int temp = ((Number) row.values().get("freezer_temp_c")).intValue();
            assertThat(salary).isGreaterThanOrEqualTo(new BigDecimal("30000.00"));
            assertThat(taxRate).isBetween(BigDecimal.ZERO, new BigDecimal("9.9999"));
            assertThat(temp).isLessThanOrEqualTo(-15);
        }
    }

    private static TableDef buildPoolTable() {
        return new TableDef(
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
    }
}
