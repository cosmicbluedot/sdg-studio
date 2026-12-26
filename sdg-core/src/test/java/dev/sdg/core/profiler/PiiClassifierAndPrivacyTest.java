package dev.sdg.core.profiler;

import dev.sdg.core.config.ColumnRuleConfig;
import dev.sdg.core.config.GeneratorType;
import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.TableConfig;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.generator.DataMasker.MaskStrategy;
import dev.sdg.core.profiler.StatisticalProfile.ColumnStatProfile;
import dev.sdg.core.profiler.StatisticalProfile.PiiFinding;
import dev.sdg.core.profiler.StatisticalProfile.PrivacySettings;
import dev.sdg.core.profiler.StatisticalProfile.TableStatProfile;
import dev.sdg.core.profiler.StatisticalProfile.TimeSeriesEstimate;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.ForeignKeyDef;
import dev.sdg.core.schema.LogicalType;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.schema.TableId;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

class PiiClassifierAndPrivacyTest {

    // -------------------------------------------------------------------------
    // PiiClassifier: name heuristics, content patterns, fusion/conflicts, checksums, auto-apply
    // -------------------------------------------------------------------------

    @Test
    void detectsPiiColumnsByNameAndIgnoresPanFalsePositives() {
        assertThat(PiiClassifier.classifySchema(null)).isEmpty();

        SchemaModel schema = new SchemaModel(DialectType.POSTGRESQL, List.of(buildUsersTable()));
        Map<String, PiiFinding> byCol = indexFindingsByColumn(PiiClassifier.classifySchema(schema));

        assertThat(byCol).containsKeys(
                "user_password", "client_secret", "iban_code", "bank_routing_num",
                "passport_no", "driver_license_no", "ein", "mrn", "npi_number",
                "client_ip", "vin", "username", "bank_account",
                "first_name", "last_name", "full_name", "email", "phone_number",
                "ssn", "credit_card_num", "card_pan", "street_address", "city",
                "zip_code", "company_name", "date_of_birth", "salary", "notes"
        );
        assertThat(byCol).doesNotContainKeys(
                "id", "computed_col", "time_span", "expansion_tier",
                "panel_id", "japan_code", "generic_code", "quantity"
        );
    }

    @Test
    void detectsPiiByContentPatternsAndEnforcesColumnGuards() {
        TableDef users = buildUsersTable();
        ColumnDef genericCol = users.findColumn("generic_code").orElseThrow();

        // Null / identity / non-string / too-few-samples guards
        assertThat(PiiClassifier.classifyColumn(null, users.findColumn("email").orElseThrow(), List.of())).isEmpty();
        assertThat(PiiClassifier.classifyColumn(users, users.findColumn("id").orElseThrow(), List.of("123-45-6789"))).isEmpty();
        assertThat(PiiClassifier.classifyColumn(users, users.findColumn("quantity").orElseThrow(),
                List.of("123-45-6789", "234-56-7890", "345-67-8901"))).isEmpty();
        assertThat(PiiClassifier.classifyColumn(users, genericCol,
                List.of("", "   ", "x".repeat(130), "a@example.com", "b@example.com"))).isEmpty();

        // Content-only detections across all supported formats
        assertThat(PiiClassifier.classifyColumn(users, genericCol, List.of("123-45-6789", "234-56-7890", "345-67-8901")))
                .get().extracting(PiiFinding::strategy, PiiFinding::source).containsExactly(MaskStrategy.SSN, "CONTENT");
        assertThat(PiiClassifier.classifyColumn(users, genericCol, List.of("4532015112830366", "4539148803436467", "4916389098661467")))
                .get().extracting(PiiFinding::strategy).isEqualTo(MaskStrategy.CREDIT_CARD);
        assertThat(PiiClassifier.classifyColumn(users, genericCol, List.of("DE89370400440532013000", "GB29NWBK60161331926819", "FR1420041010050500013M02606")))
                .get().extracting(PiiFinding::strategy).isEqualTo(MaskStrategy.ACCOUNT_CODE);
        assertThat(PiiClassifier.classifyColumn(users, genericCol, List.of("a@example.com", "b@corp.org", "c@test.io")))
                .get().extracting(PiiFinding::strategy).isEqualTo(MaskStrategy.EMAIL);
        assertThat(PiiClassifier.classifyColumn(users, genericCol, List.of("(415) 555-1234", "+1-212-555-0199", "650.555.0188")))
                .get().extracting(PiiFinding::strategy).isEqualTo(MaskStrategy.PHONE);
        assertThat(PiiClassifier.classifyColumn(users, genericCol, List.of("192.168.1.1", "10.0.0.42", "172.16.5.9")))
                .get().extracting(PiiFinding::strategy, PiiFinding::category).containsExactly(MaskStrategy.HASH_PRESERVE_FORMAT, "NETWORK");
        assertThat(PiiClassifier.classifyColumn(users, genericCol, List.of("12-3456789", "98-7654321", "45-1122334")))
                .get().extracting(PiiFinding::strategy, PiiFinding::suggestedProvider).containsExactly(MaskStrategy.SSN, "id.testEin");
        // Plain 5-digit ZIP without name hint is suppressed
        assertThat(PiiClassifier.classifyColumn(users, genericCol, List.of("94105", "10001", "60601", "30301"))).isEmpty();
    }

    @Test
    void fusesNameAndContentSignalsAndResolvesConflictsByHigherSensitivity() {
        TableDef users = buildUsersTable();

        assertThat(PiiClassifier.classifyColumn(users, users.findColumn("zip_code").orElseThrow(),
                List.of("94105", "10001-1234", "60601", "30301")))
                .get().extracting(PiiFinding::source).isEqualTo("NAME_AND_CONTENT");

        // Conflicting name (city) vs HIGH-sensitivity SSN content -> chooses SSN
        assertThat(PiiClassifier.classifyColumn(users, users.findColumn("city").orElseThrow(),
                List.of("123-45-6789", "234-56-7890", "345-67-8901")))
                .get().satisfies(f -> {
                    assertThat(f.strategy()).isEqualTo(MaskStrategy.SSN);
                    assertThat(f.source()).isEqualTo("NAME_AND_CONTENT");
                    assertThat(f.reason()).contains("column name also suggests");
                });
    }

    @Test
    void validatesLuhnCreditCardAndIbanChecksums() {
        assertThat(PiiClassifier.isValidLuhnCard(null)).isFalse();
        assertThat(PiiClassifier.isValidLuhnCard("1234567890123456")).isFalse(); // invalid prefix '1'
        assertThat(PiiClassifier.isValidLuhnCard("4111-1111-1111-1112")).isFalse(); // invalid Luhn digit
        assertThat(PiiClassifier.isValidLuhnCard("4111-1111-1111-1111")).isTrue();

        assertThat(PiiClassifier.isValidIban(null)).isFalse();
        assertThat(PiiClassifier.isValidIban("DE89370400440532013001")).isFalse(); // invalid mod-97
        assertThat(PiiClassifier.isValidIban("DE89 3704 0044 0532 0130 00")).isTrue();
    }

    @Test
    void appliesAutoPiiRulesByGeneratorTypeAndResolvesBareTableNames() {
        SchemaModel schema = new SchemaModel(DialectType.POSTGRESQL, List.of(buildUsersTable()));
        Map<String, PiiFinding> byCol = indexFindingsByColumn(PiiClassifier.classifySchema(schema));

        assertThat(PiiClassifier.applyAutoPiiRules(new ProjectConfig(), schema, List.of(), true, true, false).generationRulesAdded())
                .isZero();
        assertThat(PiiClassifier.buildSyntheticRule(
                new PiiFinding("USERS", "x", MaskStrategy.HASH_PRESERVE_FORMAT, "ID", "LOW", 0.5, "NAME", "r", "UNKNOWN_TYPE", null)
        )).isNull();

        List<PiiFinding> mixed = List.of(
                byCol.get("passport_no"),     // PATTERN
                byCol.get("user_password"),   // STRING
                byCol.get("email"),           // FAKER
                byCol.get("date_of_birth"),   // RANGE (skipped for gen rule, applied for masking)
                new PiiFinding("USERS", "mrn", MaskStrategy.HASH_PRESERVE_FORMAT, "HEALTH", "HIGH", 0.9, "NAME", "r", "PATTERN", "MRN-########")
        );
        PiiClassifier.AutoPiiResult applied = PiiClassifier.applyAutoPiiRules(new ProjectConfig(), schema, mixed, true, true, false);
        assertThat(applied.generationRulesAdded()).isEqualTo(4);
        assertThat(applied.maskingRulesAdded()).isEqualTo(5);

        TableConfig utc = applied.config().getTables().get("PUBLIC.USERS");
        assertThat(utc.getColumns().get("passport_no").getType()).isEqualTo(GeneratorType.PATTERN);
        assertThat(utc.getColumns().get("user_password").getType()).isEqualTo(GeneratorType.STRING);
        assertThat(utc.getColumns().get("email").getType()).isEqualTo(GeneratorType.FAKER);
        assertThat(utc.getColumns()).doesNotContainKey("date_of_birth");
    }

    // -------------------------------------------------------------------------
    // StatisticalAccumulator, ProfilerValueParser, PrivacyReleaseSupport
    // -------------------------------------------------------------------------

    @Test
    void accumulatesDependenciesTimeSeriesAndReservoirEvictionWithoutDifferentialPrivacy() {
        PrivacySettings privacy = new PrivacySettings(false, -1.0, 5, 25, 120, true, 77L);
        assertThat(privacy.epsilon()).isNull();

        TableStatProfile tp = runSeriesAccumulator(privacy);
        assertCommonSeriesProfileAssertions(tp);

        ColumnStatProfile singleProf = findColumn(tp, "single_val");
        assertThat(singleProf.min()).isEqualTo(99.0);
        assertThat(singleProf.recommendedDistribution()).isEqualTo("UNIFORM");
    }

    @Test
    void accumulatesSameDatasetWithDifferentialPrivacyAndSuppressesSingleValueBounds() {
        PrivacySettings privacy = new PrivacySettings(true, 3.0, 5, 25, 120, true, 77L);

        TableStatProfile tp = runSeriesAccumulator(privacy);
        assertCommonSeriesProfileAssertions(tp);

        ColumnStatProfile singleProf = findColumn(tp, "single_val");
        assertThat(singleProf.min()).isNull();
    }

    @Test
    void dpTimeSeriesPostProcessesQuantilesAndSetsZeroMeanDeltaWithoutRawOutlierLeak() {
        TableId parentId = TableId.of("APP", "ACCOUNT");
        TableId seriesId = TableId.of("APP", "TS_OUTLIER");

        TableDef seriesTable = new TableDef(
                seriesId,
                List.of(
                        ColumnDef.builder("account_id", LogicalType.BIGINT).nullable(false).build(),
                        ColumnDef.builder("as_of_ts", LogicalType.TIMESTAMP).nullable(false).build(),
                        ColumnDef.builder("metric_val", LogicalType.DOUBLE).nullable(false).build()
                ),
                List.of("account_id", "as_of_ts"),
                List.of(),
                List.of(new ForeignKeyDef("FK_TS_ACCT", seriesId, List.of("account_id"), parentId, List.of("id"), false)),
                List.of()
        );

        // Build identical series with 3 consecutive extreme outliers (1_000_000.0) on account 0
        // so raw variance and raw delta are huge while bulk IQR stays ~185.
        PrivacySettings rawSettings = new PrivacySettings(false, null, 5, 25, 300, true, 77L);
        PrivacySettings dpSettings = PrivacySettings.withDifferentialPrivacy(3.0, 5, 300, 77L);
        StatisticalAccumulator rawAcc = new StatisticalAccumulator(seriesTable, rawSettings);
        StatisticalAccumulator dpAcc = new StatisticalAccumulator(seriesTable, dpSettings);

        for (int r = 0; r < 300; r++) {
            int acct = r % 4;
            int step = r / 4;
            double val = (acct == 0 && step >= 72) ? 1_000_000.0 : (100.0 + step * 5.0 + acct * 2.0);
            LocalDateTime ts = LocalDateTime.of(2024, 1, 1, 10, 0, 0).plusDays(step);
            rawAcc.addRow(new Object[]{(long) (acct + 1), ts, val});
            dpAcc.addRow(new Object[]{(long) (acct + 1), ts, val});
        }

        TableStatProfile rawProfile = rawAcc.finish(List.of()).profile();
        TableStatProfile dpProfile = dpAcc.finish(List.of()).profile();

        TimeSeriesEstimate rawTs = rawProfile.timeSeries().getFirst();
        assertThat(rawTs.meanDelta()).isGreaterThan(1_000.0);
        assertThat(rawTs.shockStdDev()).isGreaterThan(10_000.0);

        assertThat(dpProfile.timeSeries()).hasSize(1);
        TimeSeriesEstimate dpTs = dpProfile.timeSeries().getFirst();
        assertThat(dpTs.meanDelta()).isZero();
        assertThat(dpTs.shockStdDev()).isBetween(0.0, 500.0);

        ColumnStatProfile metricCol = findColumn(dpProfile, "metric_val");
        double q25 = interpolateQuantileForTest(metricCol.quantiles(), 0.25);
        double q75 = interpolateQuantileForTest(metricCol.quantiles(), 0.75);
        double sigmaY = (q75 - q25) / 1.349;
        if (!Double.isFinite(sigmaY) || sigmaY <= 0.0) {
            sigmaY = metricCol.stdDev() != null ? metricCol.stdDev() : 0.0;
        }
        double expectedShock = Math.round(sigmaY * Math.sqrt(Math.max(0.0, 1.0 - dpTs.lag1Autocorrelation() * dpTs.lag1Autocorrelation())) * 10000.0) / 10000.0;
        assertThat(dpTs.shockStdDev()).isCloseTo(expectedShock, within(1e-3));
    }

    private static double interpolateQuantileForTest(List<ColumnRuleConfig.QuantilePoint> quantiles, double targetP) {
        ColumnRuleConfig.QuantilePoint prev = null;
        for (ColumnRuleConfig.QuantilePoint cur : quantiles) {
            if (cur.getP() >= targetP) {
                if (prev == null || cur.getP() <= prev.getP()) {
                    return cur.getValue();
                }
                double frac = (targetP - prev.getP()) / (cur.getP() - prev.getP());
                return prev.getValue() + frac * (cur.getValue() - prev.getValue());
            }
            prev = cur;
        }
        return prev != null ? prev.getValue() : Double.NaN;
    }

    @Test
    void parsesNumericTemporalBooleanAndHashValuesInProfilerValueParser() {
        assertThat(ProfilerValueParser.toDouble(42)).isEqualTo(42.0);
        assertThat(ProfilerValueParser.toDouble("1,234.50")).isEqualTo(1234.50);
        assertThat(ProfilerValueParser.toDouble("   ")).isNull();
        assertThat(ProfilerValueParser.toDouble("abc")).isNull();

        LocalDateTime now = LocalDateTime.of(2025, 3, 15, 14, 30, 0);
        assertThat(ProfilerValueParser.toDateTime(now)).isEqualTo(now);
        assertThat(ProfilerValueParser.toDateTime(LocalDate.of(2025, 3, 15))).isEqualTo(LocalDateTime.of(2025, 3, 15, 0, 0));
        assertThat(ProfilerValueParser.toDateTime(OffsetDateTime.of(now, ZoneOffset.UTC))).isEqualTo(now);
        assertThat(ProfilerValueParser.toDateTime(Instant.parse("2025-03-15T14:30:00Z"))).isEqualTo(now);
        assertThat(ProfilerValueParser.toDateTime(Timestamp.valueOf(now))).isEqualTo(now);
        assertThat(ProfilerValueParser.toDateTime(java.sql.Date.valueOf("2025-03-15"))).isEqualTo(LocalDateTime.of(2025, 3, 15, 0, 0));
        assertThat(ProfilerValueParser.toDateTime(Date.from(Instant.parse("2025-03-15T14:30:00Z")))).isEqualTo(now);
        assertThat(ProfilerValueParser.toDateTime("2025-03-15T14:30:00Z")).isEqualTo(now);
        assertThat(ProfilerValueParser.toDateTime("2025-03-15T14:30:00+02:00")).isEqualTo(now);
        assertThat(ProfilerValueParser.toDateTime("2025-03-15 14:30:00.123")).isEqualTo(LocalDateTime.of(2025, 3, 15, 14, 30, 0, 123_000_000));
        assertThat(ProfilerValueParser.toDateTime("2025/03/15")).isEqualTo(LocalDateTime.of(2025, 3, 15, 0, 0));
        assertThat(ProfilerValueParser.toDateTime("03/15/2025")).isEqualTo(LocalDateTime.of(2025, 3, 15, 0, 0));
        assertThat(ProfilerValueParser.toDateTime("15-Mar-2025")).isEqualTo(LocalDateTime.of(2025, 3, 15, 0, 0));
        assertThat(ProfilerValueParser.toDateTime("   ")).isNull();
        assertThat(ProfilerValueParser.toDateTime("not-a-date")).isNull();

        assertThat(ProfilerValueParser.toBoolString(Boolean.TRUE)).isEqualTo("true");
        assertThat(ProfilerValueParser.toBoolString(Boolean.FALSE)).isEqualTo("false");
        assertThat(ProfilerValueParser.toBoolString("1")).isEqualTo("true");
        assertThat(ProfilerValueParser.toBoolString("t")).isEqualTo("true");
        assertThat(ProfilerValueParser.toBoolString("YES")).isEqualTo("true");
        assertThat(ProfilerValueParser.toBoolString("y")).isEqualTo("true");
        assertThat(ProfilerValueParser.toBoolString("no")).isEqualTo("false");
        assertThat(ProfilerValueParser.hash64("acct-1")).isEqualTo(ProfilerValueParser.hash64("acct-1"));
        assertThat(ProfilerValueParser.hash64("acct-1")).isNotEqualTo(Long.MIN_VALUE);
    }

    @Test
    void enforcesPrivacyReleaseSupportEdgeBranchesAndStatisticalProfileJsonRoundTrip() {
        SplittableRandom rng = new SplittableRandom(99L);

        assertThat(PrivacyReleaseSupport.releaseRate(0.5, 0L, true, 1.0, rng)).isEqualTo(0.5);
        double[] constant = {-5.0, -5.0, -5.0, -5.0, -5.0};
        double[] qOut = PrivacyReleaseSupport.privatizeQuantiles(constant, new double[]{-5.0, -5.0, -5.0}, -5.0, 5, 2.0, rng);
        assertThat(qOut).hasSize(3);

        Map<String, Long> rareMap = new LinkedHashMap<>();
        rareMap.put("COMMON", 20L);
        rareMap.put("RARE1", 3L);
        rareMap.put("RARE2", 3L);
        rareMap.put("NULL_CNT", null);
        Map<String, Long> kFiltered = PrivacyReleaseSupport.privatizeCounts(rareMap, false, 1.0, 5, rng);
        assertThat(kFiltered).containsEntry("COMMON", 20L).containsEntry(StatisticalProfile.SUPPRESSED_BUCKET, 6L);

        assertThat(PrivacyReleaseSupport.normalizeSeasonal(new long[]{0, 0, 0}, false, 1.0, 1.25, rng)).isNull();
        assertThat(PrivacyReleaseSupport.normalizeSeasonal(new long[]{10, 10, 10}, false, 1.0, 1.25, rng)).isNull();
        assertThat(PrivacyReleaseSupport.normalizeSeasonal(new long[]{50, 10, 10}, true, 2.0, 1.25, rng)).isNotNull();

        assertThatThrownBy(() -> StatisticalProfile.fromJson(null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> StatisticalProfile.fromJson("   ")).isInstanceOf(IllegalArgumentException.class);
        StatisticalProfile sp = new StatisticalProfile(1, null, "CSV", "H2", null, List.of(), List.of(), List.of("ok"));
        StatisticalProfile roundTrip = StatisticalProfile.fromJson(sp.toJson());
        assertThat(roundTrip.dialect()).isEqualTo("H2");
        assertThat(roundTrip.notes()).containsExactly("ok");
    }

    // -------------------------------------------------------------------------
    // CsvProfileExtractor & ZeroPiiJdbcProfiler
    // -------------------------------------------------------------------------

    @Test
    void extractsCsvProfilesWithBomCrlfTypeInferenceSchemaMatchAndExtensionStripping(@TempDir Path tempDir) throws Exception {
        Path inferredCsv = writeEventsCsv(tempDir.resolve("events.csv"));
        Path emptyCsv = tempDir.resolve("empty.csv");
        Files.writeString(emptyCsv, "", StandardCharsets.UTF_8);

        CsvProfileExtractor extractor = new CsvProfileExtractor();
        Map<String, Path> files = new LinkedHashMap<>();
        files.put("events.csv", inferredCsv);
        files.put("empty.csv", emptyCsv);

        StatisticalProfile prof = extractor.profileFiles(files, null, null);
        assertThat(prof.tables()).hasSize(1);
        assertThat(prof.notes()).anyMatch(n -> n.contains("Skipped empty CSV"));

        Map<String, String> inferredTypes = new LinkedHashMap<>();
        for (ColumnStatProfile c : prof.tables().getFirst().columns()) {
            inferredTypes.put(c.column(), c.logicalType());
        }
        assertThat(inferredTypes)
                .containsEntry("flag", "BOOLEAN")
                .containsEntry("small_int", "INTEGER")
                .containsEntry("big_id", "BIGINT")
                .containsEntry("price", "DECIMAL")
                .containsEntry("evt_date", "DATE")
                .containsEntry("iso_ts", "TIMESTAMP")
                .containsEntry("sql_ts", "TIMESTAMP")
                .containsEntry("ms_ts", "TIMESTAMP")
                .containsEntry("off_ts", "TIMESTAMP")
                .containsEntry("note", "STRING")
                .containsEntry("col_11", "STRING");

        // Resolve bare filename to schema-qualified TableId with DP enabled
        TableId ordersId = TableId.of("SALES", "ORDERS");
        TableDef ordersDef = new TableDef(
                ordersId,
                List.of(
                        ColumnDef.builder("id", LogicalType.INTEGER).nullable(false).build(),
                        ColumnDef.builder("amount", LogicalType.DECIMAL).nullable(false).build()
                ),
                List.of("id"), List.of(), List.of(), List.of()
        );
        SchemaModel salesSchema = new SchemaModel(DialectType.POSTGRESQL, List.of(ordersDef));
        InputStream ordersStream = new ByteArrayInputStream("id,amount\n1,10.5\n2,20.5\n".getBytes(StandardCharsets.UTF_8));
        StatisticalProfile matched = extractor.profileStreams(
                Map.of("orders.csv", ordersStream), salesSchema, PrivacySettings.withDifferentialPrivacy(2.0, 2, 100, 7L)
        );
        assertThat(matched.tables()).hasSize(1);
        assertThat(matched.tables().getFirst().table()).isEqualTo("SALES.ORDERS");
        assertThat(matched.notes()).anyMatch(n -> n.contains("Differential privacy enabled"));

        assertThat(CsvProfileExtractor.stripCsvExtension(null)).isEqualTo("table");
        assertThat(CsvProfileExtractor.stripCsvExtension("  .csv  ")).isEqualTo("table");
        assertThat(CsvProfileExtractor.stripCsvExtension("C:\\exports\\CUSTOMERS.CSV")).isEqualTo("CUSTOMERS");
    }

    @Test
    void profilesLiveH2DatabaseWithCompositeFkCardinalitiesDpAndMissingTableRecovery() throws Exception {
        String url = "jdbc:h2:mem:zeropii_max_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1";
        try (Connection conn = DriverManager.getConnection(url, "sa", "");
             Statement st = conn.createStatement()) {
            seedH2CompositeFkSchema(st);

            SchemaModel schema = buildH2CompositeFkSchemaModel();
            ZeroPiiJdbcProfiler profiler = new ZeroPiiJdbcProfiler();

            StatisticalProfile dpProfile = profiler.profileSchema(
                    conn, schema, PrivacySettings.withDifferentialPrivacy(2.0, 2, 100, 11L)
            );
            assertThat(dpProfile.sourceKind()).isEqualTo("JDBC");
            assertThat(dpProfile.tables()).hasSize(2); // ghost table gracefully skipped
            assertThat(dpProfile.notes())
                    .anyMatch(n -> n.contains("Skipped table MISSING_TABLE"))
                    .anyMatch(n -> n.contains("Differential privacy enabled"));

            TableStatProfile childStat = dpProfile.tables().stream()
                    .filter(t -> t.table().equals("CHILD_ITEMS"))
                    .findFirst().orElseThrow();
            assertThat(childStat.cardinalities()).hasSize(1); // self-ref skipped, composite FK profiled
            assertThat(childStat.cardinalities().getFirst().recommendedDistribution()).isEqualTo("POISSON");
            assertThat(childStat.cardinalities().getFirst().fkColumns()).containsExactly("TENANT_ID", "PARENT_ID");

            TableStatProfile parentStat = dpProfile.tables().stream()
                    .filter(t -> t.table().equals("PARENT_COMP"))
                    .findFirst().orElseThrow();
            assertThat(findColumn(parentStat, "CREATED_DT").minDate()).isNotNull();
            assertThat(findColumn(parentStat, "UPDATED_TS").minDate()).isNotNull();
        }
    }

    // -------------------------------------------------------------------------
    // Shared fixtures
    // -------------------------------------------------------------------------

    private static TableDef buildUsersTable() {
        TableId tId = TableId.of("PUBLIC", "USERS");
        List<ColumnDef> cols = List.of(
                ColumnDef.builder("id", LogicalType.BIGINT).identity(true).build(),
                ColumnDef.builder("computed_col", LogicalType.STRING).computed(true).build(),
                ColumnDef.builder("user_password", LogicalType.STRING).build(),
                ColumnDef.builder("client_secret", LogicalType.STRING).build(),
                ColumnDef.builder("iban_code", LogicalType.STRING).build(),
                ColumnDef.builder("bank_routing_num", LogicalType.STRING).build(),
                ColumnDef.builder("passport_no", LogicalType.STRING).build(),
                ColumnDef.builder("driver_license_no", LogicalType.STRING).build(),
                ColumnDef.builder("ein", LogicalType.STRING).build(),
                ColumnDef.builder("mrn", LogicalType.STRING).build(),
                ColumnDef.builder("npi_number", LogicalType.STRING).build(),
                ColumnDef.builder("client_ip", LogicalType.STRING).build(),
                ColumnDef.builder("vin", LogicalType.STRING).build(),
                ColumnDef.builder("username", LogicalType.STRING).build(),
                ColumnDef.builder("bank_account", LogicalType.STRING).build(),
                ColumnDef.builder("first_name", LogicalType.STRING).build(),
                ColumnDef.builder("last_name", LogicalType.STRING).build(),
                ColumnDef.builder("full_name", LogicalType.STRING).build(),
                ColumnDef.builder("email", LogicalType.STRING).build(),
                ColumnDef.builder("phone_number", LogicalType.STRING).build(),
                ColumnDef.builder("ssn", LogicalType.STRING).build(),
                ColumnDef.builder("credit_card_num", LogicalType.STRING).build(),
                ColumnDef.builder("card_pan", LogicalType.STRING).build(),
                ColumnDef.builder("street_address", LogicalType.STRING).build(),
                ColumnDef.builder("city", LogicalType.STRING).build(),
                ColumnDef.builder("zip_code", LogicalType.STRING).build(),
                ColumnDef.builder("company_name", LogicalType.STRING).build(),
                ColumnDef.builder("date_of_birth", LogicalType.DATE).build(),
                ColumnDef.builder("salary", LogicalType.DECIMAL).build(),
                ColumnDef.builder("notes", LogicalType.STRING).build(),
                ColumnDef.builder("time_span", LogicalType.STRING).build(),
                ColumnDef.builder("expansion_tier", LogicalType.STRING).build(),
                ColumnDef.builder("panel_id", LogicalType.STRING).build(),
                ColumnDef.builder("japan_code", LogicalType.STRING).build(),
                ColumnDef.builder("generic_code", LogicalType.STRING).build(),
                ColumnDef.builder("quantity", LogicalType.INTEGER).build()
        );
        return new TableDef(tId, cols, List.of("id"), List.of(), List.of(), List.of());
    }

    private static Map<String, PiiFinding> indexFindingsByColumn(List<PiiFinding> findings) {
        Map<String, PiiFinding> byCol = new LinkedHashMap<>();
        for (PiiFinding f : findings) {
            byCol.put(f.column(), f);
        }
        return byCol;
    }

    private static TableStatProfile runSeriesAccumulator(PrivacySettings privacy) {
        TableId parentId = TableId.of("APP", "ACCOUNT");
        TableId seriesId = TableId.of("APP", "DAILY_METRIC");

        TableDef seriesTable = new TableDef(
                seriesId,
                List.of(
                        ColumnDef.builder("account_id", LogicalType.BIGINT).nullable(false).build(),
                        ColumnDef.builder("as_of_ts", LogicalType.TIMESTAMP).nullable(false).build(),
                        ColumnDef.builder("date_of_birth", LogicalType.DATE).nullable(true).build(),
                        ColumnDef.builder("event_date", LogicalType.DATE).nullable(true).build(),
                        ColumnDef.builder("metric_val", LogicalType.DOUBLE).nullable(true).build(),
                        ColumnDef.builder("corr_val", LogicalType.DOUBLE).nullable(true).build(),
                        ColumnDef.builder("const_val", LogicalType.INTEGER).nullable(true).build(),
                        ColumnDef.builder("single_val", LogicalType.INTEGER).nullable(true).build(),
                        ColumnDef.builder("is_active", LogicalType.BOOLEAN).nullable(true).build(),
                        ColumnDef.builder("z_region", LogicalType.STRING).length(20).nullable(true).build(),
                        ColumnDef.builder("a_tier", LogicalType.STRING).length(20).nullable(true).build(),
                        ColumnDef.builder("long_text", LogicalType.STRING).length(200).nullable(true).build(),
                        ColumnDef.builder("high_card", LogicalType.STRING).length(50).nullable(true).build(),
                        ColumnDef.builder("opt_x", LogicalType.STRING).length(20).nullable(true).build(),
                        ColumnDef.builder("opt_y", LogicalType.STRING).length(20).nullable(true).build(),
                        ColumnDef.builder("raw_blob", LogicalType.BINARY).nullable(true).build()
                ),
                List.of("account_id", "as_of_ts"),
                List.of(),
                List.of(new ForeignKeyDef("FK_METRIC_ACCT", seriesId, List.of("account_id"), parentId, List.of("id"), false)),
                List.of()
        );

        StatisticalAccumulator acc = new StatisticalAccumulator(seriesTable, privacy);
        assertThat(acc.trackedColumns()).noneMatch(c -> c.logicalType() == LogicalType.BINARY);

        SplittableRandom rng = new SplittableRandom(12345L);
        double[] prevByAcct = {100.0, 200.0, 300.0, 400.0};
        for (int r = 0; r < 300; r++) {
            int acct = r % 4;
            int step = r / 4;
            double val = prevByAcct[acct] + 5.0 + (rng.nextDouble() - 0.5);
            prevByAcct[acct] = val;

            int hour = (r % 5 == 0) ? 14 : 10;
            LocalDateTime ts = LocalDateTime.of(2024, 1, 1, hour, 15, 30).plusDays(step);
            boolean coNull = (r % 5 == 0);
            String region = (r % 2 == 0) ? "EAST" : "WEST";
            String tier = (r % 2 == 0) ? (r % 10 == 0 ? "GOLD" : "SILVER") : (r % 10 == 1 ? "SILVER" : "GOLD");

            Object metricInput = (r == 7) ? "not-a-number" : val;
            Object eventDateInput = (r == 8) ? "invalid-date" : ts.toLocalDate().plusDays(1);
            Object longTextInput = (r == 9) ? "   " : ("L".repeat(90) + r);

            acc.addRow(new Object[]{
                    (long) (acct + 1),
                    ts,
                    LocalDate.of(1985, 6, 15).plusDays(r),
                    eventDateInput,
                    metricInput,
                    val * 2.0 + 5.0,
                    42,
                    r == 0 ? 99 : null,
                    (r % 3 == 0) ? Boolean.TRUE : (r % 3 == 1 ? "yes" : "0"),
                    region,
                    tier,
                    longTextInput,
                    "uniq_" + r,
                    coNull ? null : "X",
                    coNull ? null : "Y"
            });
        }

        return acc.finish(List.of()).profile();
    }

    private static void assertCommonSeriesProfileAssertions(TableStatProfile tp) {
        assertThat(tp.profiledRows()).isEqualTo(120);
        assertThat(tp.correlations()).isNotEmpty();
        assertThat(tp.nullGroups()).isNotEmpty();
        assertThat(tp.categoricalDeps()).isNotEmpty();
        assertThat(tp.timeSeries()).isNotEmpty();
        assertThat(tp.timeSeries().getFirst().partitionBy()).isEqualTo("account_id");
        assertThat(Math.abs(tp.timeSeries().getFirst().lag1Autocorrelation())).isGreaterThan(0.45);

        ColumnStatProfile dobProf = findColumn(tp, "date_of_birth");
        assertThat(dobProf.minDate()).endsWith("-01-01");
        assertThat(dobProf.maxDate()).endsWith("-12-31");

        assertThat(findColumn(tp, "as_of_ts").hourOfDayWeights()).hasSize(24);

        ColumnStatProfile highCardProf = findColumn(tp, "high_card");
        assertThat(highCardProf.histogramSuppressed()).isTrue();
        assertThat(highCardProf.categoryCounts()).isNull();

        assertThat(findColumn(tp, "is_active").categoryCounts()).containsKeys("true", "false");
    }

    private static ColumnStatProfile findColumn(TableStatProfile tp, String columnName) {
        return tp.columns().stream()
                .filter(c -> c.column().equals(columnName))
                .findFirst()
                .orElseThrow();
    }

    private static Path writeEventsCsv(Path target) throws Exception {
        StringBuilder sb = new StringBuilder();
        sb.append('\uFEFF')
                .append("flag,small_int,big_id,price,evt_date,iso_ts,sql_ts,ms_ts,off_ts,note,\r\n");
        for (int i = 0; i < 12; i++) {
            sb.append(i % 2 == 0 ? "true" : "false").append(',')
                    .append(10 + i).append(',')
                    .append(3_000_000_000L + i).append(',')
                    .append(12.34 + i).append(',')
                    .append("2025-01-").append(String.format("%02d", 10 + i)).append(',')
                    .append("2025-01-10T10:15:30").append(',')
                    .append("2025-01-10 10:15:30").append(',')
                    .append("2025-01-10 10:15:30.456").append(',')
                    .append("2025-01-10T10:15:30+01:00").append(',')
                    .append("\"hello \"\"world\"\"\nline2\"").append(',')
                    .append(i % 3 == 0 ? "NULL" : "tag_" + (i % 2));
            if (i < 11) {
                sb.append("\r\n");
                if (i == 3) {
                    sb.append("   ,   \r\n");
                }
            }
        }
        Files.writeString(target, sb.toString(), StandardCharsets.UTF_8);
        return target;
    }

    private static void seedH2CompositeFkSchema(Statement st) throws Exception {
        st.execute("""
                CREATE TABLE PARENT_COMP (
                    TENANT_ID INT NOT NULL,
                    PARENT_ID INT NOT NULL,
                    EMAIL VARCHAR(120),
                    CREATED_DT DATE,
                    UPDATED_TS TIMESTAMP,
                    PRIMARY KEY (TENANT_ID, PARENT_ID)
                )
                """);
        st.execute("""
                CREATE TABLE CHILD_ITEMS (
                    ID INT PRIMARY KEY,
                    TENANT_ID INT NOT NULL,
                    PARENT_ID INT NOT NULL,
                    SELF_PARENT_ID INT,
                    AMOUNT DECIMAL(10, 2),
                    FOREIGN KEY (TENANT_ID, PARENT_ID) REFERENCES PARENT_COMP(TENANT_ID, PARENT_ID),
                    FOREIGN KEY (SELF_PARENT_ID) REFERENCES CHILD_ITEMS(ID)
                )
                """);
        for (int p = 1; p <= 10; p++) {
            st.execute(String.format(
                    "INSERT INTO PARENT_COMP VALUES (1, %d, 'user%d@example.com', DATE '2025-01-%02d', TIMESTAMP '2025-01-%02d 12:30:00')",
                    p, p, p, p
            ));
        }
        int[] countsPerParent = {1, 2, 2, 2, 3, 3, 3, 4, 4, 5};
        int childId = 1;
        for (int p = 1; p <= 10; p++) {
            for (int c = 0; c < countsPerParent[p - 1]; c++) {
                st.execute(String.format(
                        "INSERT INTO CHILD_ITEMS VALUES (%d, 1, %d, NULL, %.2f)",
                        childId++, p, 10.0 * p + c
                ));
            }
        }
    }

    private static SchemaModel buildH2CompositeFkSchemaModel() {
        TableId pId = TableId.of("PARENT_COMP");
        TableId cId = TableId.of("CHILD_ITEMS");
        TableId ghostId = TableId.of("MISSING_TABLE");

        TableDef parentDef = new TableDef(
                pId,
                List.of(
                        ColumnDef.builder("TENANT_ID", LogicalType.INTEGER).nullable(false).build(),
                        ColumnDef.builder("PARENT_ID", LogicalType.INTEGER).nullable(false).build(),
                        ColumnDef.builder("EMAIL", LogicalType.STRING).length(120).nullable(true).build(),
                        ColumnDef.builder("CREATED_DT", LogicalType.DATE).nullable(true).build(),
                        ColumnDef.builder("UPDATED_TS", LogicalType.TIMESTAMP).nullable(true).build()
                ),
                List.of("TENANT_ID", "PARENT_ID"), List.of(), List.of(), List.of()
        );
        TableDef childDef = new TableDef(
                cId,
                List.of(
                        ColumnDef.builder("ID", LogicalType.INTEGER).nullable(false).build(),
                        ColumnDef.builder("TENANT_ID", LogicalType.INTEGER).nullable(false).build(),
                        ColumnDef.builder("PARENT_ID", LogicalType.INTEGER).nullable(false).build(),
                        ColumnDef.builder("SELF_PARENT_ID", LogicalType.INTEGER).nullable(true).build(),
                        ColumnDef.builder("AMOUNT", LogicalType.DECIMAL).precision(10).scale(2).nullable(true).build()
                ),
                List.of("ID"),
                List.of(),
                List.of(
                        new ForeignKeyDef("FK_COMP", cId, List.of("TENANT_ID", "PARENT_ID"), pId, List.of("TENANT_ID", "PARENT_ID"), false),
                        new ForeignKeyDef("FK_SELF", cId, List.of("SELF_PARENT_ID"), cId, List.of("ID"), false)
                ),
                List.of()
        );
        TableDef ghostDef = new TableDef(
                ghostId,
                List.of(ColumnDef.builder("ID", LogicalType.INTEGER).nullable(false).build()),
                List.of("ID"), List.of(), List.of(), List.of()
        );
        return new SchemaModel(DialectType.GENERIC, List.of(parentDef, childDef, ghostDef));
    }
}
