package dev.sdg.core.profiler;

import dev.sdg.core.config.CategoricalDependencyConfig;
import dev.sdg.core.config.ColumnRuleConfig;
import dev.sdg.core.config.GeneratorType;
import dev.sdg.core.config.LinkedColumnsConfig;
import dev.sdg.core.config.NullGroupConfig;
import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.TableConfig;
import dev.sdg.core.config.TimeSeriesDriftConfig;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.generator.DataMasker.MaskStrategy;
import dev.sdg.core.profiler.StatisticalProfile.CardinalityEstimate;
import dev.sdg.core.profiler.StatisticalProfile.CategoricalDepEstimate;
import dev.sdg.core.profiler.StatisticalProfile.ColumnStatProfile;
import dev.sdg.core.profiler.StatisticalProfile.CorrelationEstimate;
import dev.sdg.core.profiler.StatisticalProfile.NullGroupEstimate;
import dev.sdg.core.profiler.StatisticalProfile.PiiFinding;
import dev.sdg.core.profiler.StatisticalProfile.PrivacySettings;
import dev.sdg.core.profiler.StatisticalProfile.TableStatProfile;
import dev.sdg.core.profiler.StatisticalProfile.TimeSeriesEstimate;
import dev.sdg.core.schema.CheckConstraintDef;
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
import java.math.BigDecimal;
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
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.SplittableRandom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ProfilerApplierAndPiiMaxCoverageTest {

    // -------------------------------------------------------------------------
    // 1. ProfileApplier: numeric curves, CHECK clamp, zero-inflation, seasonality,
    //    null rates, correlations, null groups, cardinalities, CPT DAG, time series,
    //    PII auto-apply & masking, preserve vs overwrite
    // -------------------------------------------------------------------------

    @Test
    void profileApplierCoversAllDistributionsClampingSeasonalityDependenciesAndOverwrite() {
        TableId custId = TableId.of("APP", "CUSTOMER");
        TableId txId = TableId.of("APP", "TXN");

        TableDef customer = new TableDef(
                custId,
                List.of(ColumnDef.builder("id", LogicalType.BIGINT).nullable(false).identity(true).build()),
                List.of("id"),
                List.of(),
                List.of(),
                List.of()
        );

        TableDef txn = new TableDef(
                txId,
                List.of(
                        ColumnDef.builder("id", LogicalType.BIGINT).nullable(false).identity(true).build(),
                        ColumnDef.builder("customer_id", LogicalType.BIGINT).nullable(false).build(),
                        ColumnDef.builder("poisson_cnt", LogicalType.INTEGER).nullable(true).build(),
                        ColumnDef.builder("negbin_cnt", LogicalType.BIGINT).nullable(true).build(),
                        ColumnDef.builder("negbin_no_sd", LogicalType.INTEGER).nullable(true).build(),
                        ColumnDef.builder("hurdle_amt", LogicalType.DECIMAL).precision(12).scale(2).nullable(true).build(),
                        ColumnDef.builder("impossible_chk", LogicalType.INTEGER).nullable(true).build(),
                        ColumnDef.builder("uniform_val", LogicalType.DOUBLE).nullable(true).build(),
                        ColumnDef.builder("status", LogicalType.STRING).length(20).nullable(true).build(),
                        ColumnDef.builder("suppressed_cat", LogicalType.STRING).length(20).nullable(true).build(),
                        ColumnDef.builder("created_ts", LogicalType.TIMESTAMP).nullable(true).build(),
                        ColumnDef.builder("plain_date", LogicalType.DATE).nullable(true).build(),
                        ColumnDef.builder("email", LogicalType.STRING).length(120).nullable(true).build(),
                        ColumnDef.builder("secret_note", LogicalType.CLOB).nullable(true).build(),
                        ColumnDef.builder("c1", LogicalType.DOUBLE).nullable(true).build(),
                        ColumnDef.builder("c2", LogicalType.DOUBLE).nullable(true).build(),
                        ColumnDef.builder("c3", LogicalType.DOUBLE).nullable(true).build(),
                        ColumnDef.builder("c4", LogicalType.DOUBLE).nullable(true).build(),
                        ColumnDef.builder("ng_a", LogicalType.STRING).length(30).nullable(true).build(),
                        ColumnDef.builder("ng_b", LogicalType.STRING).length(30).nullable(true).build(),
                        ColumnDef.builder("ng_req", LogicalType.STRING).length(30).nullable(false).build(),
                        ColumnDef.builder("cat_a", LogicalType.STRING).length(20).nullable(true).build(),
                        ColumnDef.builder("cat_b", LogicalType.STRING).length(20).nullable(true).build(),
                        ColumnDef.builder("cat_c", LogicalType.STRING).length(20).nullable(true).build(),
                        ColumnDef.builder("balance", LogicalType.DECIMAL).precision(12).scale(2).nullable(true).build()
                ),
                List.of("id"),
                List.of(),
                List.of(new ForeignKeyDef("FK_TXN_CUST", txId, List.of("customer_id"), custId, List.of("id"), false)),
                List.of(
                        new CheckConstraintDef("CK_HURDLE", "hurdle_amt BETWEEN 10 AND 500", "hurdle_amt",
                                List.of(), BigDecimal.TEN, BigDecimal.valueOf(500)),
                        new CheckConstraintDef("CK_IMPOSSIBLE", "impossible_chk >= 500 AND impossible_chk <= 10", "impossible_chk",
                                List.of(), BigDecimal.valueOf(500), BigDecimal.TEN)
                )
        );
        SchemaModel schema = new SchemaModel(DialectType.POSTGRESQL, List.of(customer, txn));

        // Build quantile list including out-of-order point and bounds outside CHECK to exercise clamping
        List<ColumnRuleConfig.QuantilePoint> hurdleQuantiles = List.of(
                new ColumnRuleConfig.QuantilePoint(0.0, 5.0),
                new ColumnRuleConfig.QuantilePoint(0.10, 45.0),
                new ColumnRuleConfig.QuantilePoint(0.25, 40.0), // intentionally below prev to hit v < prev clamp
                new ColumnRuleConfig.QuantilePoint(0.50, 120.0),
                new ColumnRuleConfig.QuantilePoint(0.75, 260.0),
                new ColumnRuleConfig.QuantilePoint(0.90, 420.0),
                new ColumnRuleConfig.QuantilePoint(1.0, 650.0)
        );

        Map<String, Long> statusCounts = new LinkedHashMap<>();
        statusCounts.put("OPEN", 70L);
        statusCounts.put("CLOSED", 30L);
        statusCounts.put("ZERO", 0L);
        statusCounts.put(StatisticalProfile.SUPPRESSED_BUCKET, 8L);

        Map<String, Long> onlySuppressedCounts = new LinkedHashMap<>();
        onlySuppressedCounts.put(StatisticalProfile.SUPPRESSED_BUCKET, 10L);

        List<Double> dow7 = List.of(1.2, 1.3, 1.1, 1.0, 1.2, 0.6, 0.6);
        List<Double> month12 = List.of(0.8, 0.9, 1.0, 1.0, 1.1, 1.2, 1.1, 1.0, 0.9, 1.0, 1.0, 1.0);
        List<Double> hour24 = new ArrayList<>();
        for (int h = 0; h < 24; h++) hour24.add(h >= 9 && h <= 17 ? 1.6 : 0.4);

        List<ColumnStatProfile> cols = List.of(
                colNum("id", "BIGINT", 100, 0.0, 0.0, 1.0, 100.0, 50.0, 28.0, null, "UNIFORM"),
                colNum("customer_id", "BIGINT", 100, 0.0, 0.0, 1.0, 20.0, 10.0, 5.0, null, "UNIFORM"),
                colNum("poisson_cnt", "INTEGER", 100, 0.05, 0.0, 0.2, 12.8, 4.0, 2.0, null, "POISSON"),
                colNum("negbin_cnt", "BIGINT", 100, 0.0, 0.0, 0.0, 50.0, 5.0, 6.0, null, "NEGATIVE_BINOMIAL"),
                colNum("negbin_no_sd", "INTEGER", 100, 0.0, 0.0, 0.0, 30.0, 4.0, null, null, "NEGATIVE_BINOMIAL"),
                colNum("hurdle_amt", "DECIMAL", 100, 0.04, 0.30, 0.0, 700.0, 150.0, 110.0, hurdleQuantiles, "LOGNORMAL"),
                colNum("impossible_chk", "INTEGER", 100, 0.0, 0.0, 1.0, 20.0, 10.0, 5.0, null, "UNIFORM"),
                colNum("uniform_val", "DOUBLE", 100, 0.02, 0.0, 5.0, 5.0, 5.0, 0.0, null, "UNIFORM"),
                new ColumnStatProfile("status", "STRING", 100, 0.02, 3, null, null, null, null, null, null, null, null,
                        statusCounts, null, null, null, null, null, null, false),
                new ColumnStatProfile("suppressed_cat", "STRING", 100, 0.10, 1, null, null, null, null, null, null, null, null,
                        onlySuppressedCounts, null, null, null, null, null, null, false),
                new ColumnStatProfile("created_ts", "TIMESTAMP", 100, 0.01, 90, null, null, null, null, null, null, null, null,
                        null, "2024-01-01", "2024-12-31", dow7, month12, hour24, null, false),
                new ColumnStatProfile("plain_date", "DATE", 100, 0.12, 80, null, null, null, null, null, null, null, null,
                        null, "2024-01-01", "2024-12-31", null, null, null, null, false),
                new ColumnStatProfile("email", "STRING", 100, 0.0, 100, null, null, null, null, null, null, null, null,
                        null, null, null, null, null, null, "EMAIL", true),
                new ColumnStatProfile("secret_note", "CLOB", 100, 0.0, 100, null, null, null, null, null, null, null, null,
                        null, null, null, null, null, null, null, false),
                colNum("missing_col", "INTEGER", 10, 0.0, 0.0, 1.0, 5.0, 3.0, 1.0, null, "UNIFORM")
        );

        // 4-column connected component + crossTable correlation + unknown column correlation
        List<CorrelationEstimate> corrs = List.of(
                new CorrelationEstimate("c1", "c2", 0.72, 100, false),
                new CorrelationEstimate("c2", "c3", 0.64, 100, false),
                new CorrelationEstimate("c3", "c4", 0.58, 100, false),
                new CorrelationEstimate("c1", "other_tbl_col", 0.90, 100, true),
                new CorrelationEstimate("c1", "nonexistent_col", 0.80, 100, false)
        );

        // Null groups (one valid pair + one invalid with non-nullable column)
        List<NullGroupEstimate> nullGroups = List.of(
                new NullGroupEstimate(List.of("ng_a", "ng_b", "ng_req"), 0.25, 0.96, 25),
                new NullGroupEstimate(List.of("ng_req", "missing_col"), 0.20, 0.90, 20)
        );

        // Cardinalities (two entries to exercise parentCount selection and parentTable match)
        List<CardinalityEstimate> cards = List.of(
                new CardinalityEstimate("APP.OTHER_PARENT", List.of("customer_id"), 1, 5, 2.5, 2.6, "POISSON", null, 10),
                new CardinalityEstimate("APP.CUSTOMER", List.of("customer_id"), 1, 20, 4.2, 18.0, "NEGATIVE_BINOMIAL", 1.28, 50)
        );

        // Categorical dependencies: A -> B, B -> C, and C -> A (cycle rejected!), plus self-loop & missing col
        Map<String, Map<String, Long>> condAB = Map.of(
                "X", Map.of("M", 40L, "N", 10L, StatisticalProfile.SUPPRESSED_BUCKET, 2L),
                "Y", Map.of("M", 5L, "N", 45L)
        );
        Map<String, Map<String, Long>> condBC = Map.of(
                "M", Map.of("P", 35L, "Q", 10L),
                "N", Map.of("P", 8L, "Q", 47L)
        );
        Map<String, Map<String, Long>> condCA = Map.of(
                "P", Map.of("X", 38L, "Y", 5L),
                "Q", Map.of("X", 6L, "Y", 51L)
        );
        List<CategoricalDepEstimate> catDeps = List.of(
                new CategoricalDepEstimate(List.of("cat_a"), "cat_b", condAB, 0.72, 100),
                new CategoricalDepEstimate(List.of("cat_b"), "cat_c", condBC, 0.68, 100),
                new CategoricalDepEstimate(List.of("cat_c"), "cat_a", condCA, 0.65, 100), // cycle!
                new CategoricalDepEstimate(List.of("cat_a"), "cat_a", condAB, 0.99, 100), // self-loop!
                new CategoricalDepEstimate(List.of("missing_col"), "cat_b", condAB, 0.50, 100),
                new CategoricalDepEstimate(List.of("cat_a"), "missing_tgt", condAB, 0.50, 100)
        );

        // Time-series estimates (valid numeric + invalid text column)
        List<TimeSeriesEstimate> tsList = List.of(
                new TimeSeriesEstimate("balance", "customer_id", 0.85, 12.5, 4.2, 80),
                new TimeSeriesEstimate("status", "customer_id", 0.75, 0.0, 1.0, 80) // non-numeric ignored
        );

        TableStatProfile txStat = new TableStatProfile(
                "TXN", 100, 100, cols, corrs, nullGroups, cards, catDeps, tsList
        );
        TableStatProfile unknownStat = new TableStatProfile(
                "UNKNOWN_TABLE", 10, 10, List.of(), List.of(), List.of(), List.of(), List.of(), List.of()
        );

        List<PiiFinding> piiFindings = List.of(
                new PiiFinding("APP.TXN", "email", MaskStrategy.EMAIL, "CONTACT", "MEDIUM", 0.96, "NAME_AND_CONTENT", "email", "FAKER", "internet.emailAddress"),
                new PiiFinding("TXN", "secret_note", MaskStrategy.TEXT_REDACT, "CREDENTIAL", "HIGH", 0.92, "NAME", "secret", "STRING", "ALPHANUMERIC")
        );

        StatisticalProfile profile = new StatisticalProfile(
                0, "", "", "POSTGRESQL", PrivacySettings.defaults(),
                List.of(txStat, unknownStat), piiFindings, null
        );
        assertThat(profile.schemaVersion()).isEqualTo(StatisticalProfile.CURRENT_SCHEMA_VERSION);
        assertThat(profile.sourceKind()).isEqualTo("UNKNOWN");

        // Pre-populate source config with one existing column rule, existing linked column, existing null group, existing CPT, existing time-series
        ProjectConfig source = new ProjectConfig();
        TableConfig existingTc = new TableConfig();
        ColumnRuleConfig keepRule = new ColumnRuleConfig();
        keepRule.setType(GeneratorType.CONSTANT);
        keepRule.setConstantValue("KEEP_ME");
        existingTc.getColumns().put("POISSON_CNT", keepRule);

        LinkedColumnsConfig existingLink = new LinkedColumnsConfig();
        existingLink.setColumns(List.of("c1", "c2"));
        existingTc.setLinkedColumns(new ArrayList<>(List.of(existingLink)));

        NullGroupConfig existingNg = new NullGroupConfig();
        existingNg.setColumns(List.of("ng_a", "ng_b"));
        existingNg.setNullRate(0.15);
        existingTc.setNullGroups(new ArrayList<>(List.of(existingNg)));

        CategoricalDependencyConfig existingCpt = new CategoricalDependencyConfig();
        existingCpt.setGivenColumns(List.of("cat_a"));
        existingCpt.setTargetColumn("cat_b");
        existingCpt.setDistributions(Map.of("X", List.of(new ColumnRuleConfig.WeightedValue("M", 100))));
        existingTc.setCategoricalDependencies(new ArrayList<>(List.of(existingCpt)));

        TimeSeriesDriftConfig existingTs = new TimeSeriesDriftConfig();
        existingTs.setColumn("balance");
        existingTs.setAutocorrelation(0.5);
        existingTc.setTimeSeriesDrifts(new ArrayList<>(List.of(existingTs)));

        source.getTables().put("TXN", existingTc);

        // Pass 1: defaults (options == null -> preserve existing rules, masking off)
        ProfileApplier.ApplyProfileResult preserved = ProfileApplier.apply(source, schema, profile, null);
        TableConfig preservedTc = preserved.updatedConfig().getTables().get("TXN");
        assertThat(preservedTc.getColumns().get("POISSON_CNT").getType()).isEqualTo(GeneratorType.CONSTANT);
        assertThat(preservedTc.getColumns().get("negbin_cnt").getDistribution()).isEqualTo("NEGATIVE_BINOMIAL");
        assertThat(preservedTc.getColumns().get("negbin_cnt").getDispersion()).isNotNull();
        assertThat(preservedTc.getColumns().get("negbin_no_sd").getDistribution()).isEqualTo("NEGATIVE_BINOMIAL");
        assertThat(preservedTc.getColumns().get("hurdle_amt").getMin()).isEqualByComparingTo("10");
        assertThat(preservedTc.getColumns().get("hurdle_amt").getMax()).isEqualByComparingTo("500");
        assertThat(preservedTc.getColumns().get("impossible_chk").getMin()).isEqualByComparingTo("1");
        assertThat(preservedTc.getColumns().get("impossible_chk").getMax()).isEqualByComparingTo("20");
        assertThat(preservedTc.getColumns().get("uniform_val").getDistribution()).isEqualTo("UNIFORM");
        assertThat(preservedTc.getColumns().get("status").getType()).isEqualTo(GeneratorType.CODE_SET);
        assertThat(preservedTc.getColumns().get("suppressed_cat").getType()).isEqualTo(GeneratorType.AUTO);
        assertThat(preservedTc.getColumns().get("suppressed_cat").getNullRate()).isEqualTo(0.1);
        assertThat(preservedTc.getColumns().get("created_ts").getDistribution()).isEqualTo("SEASONAL");
        assertThat(preservedTc.getColumns().get("created_ts").getSeasonalPattern().getHourOfDayWeights()).hasSize(24);
        assertThat(preservedTc.getColumns().get("plain_date").getType()).isEqualTo(GeneratorType.AUTO);
        assertThat(preservedTc.getColumns().get("plain_date").getNullRate()).isEqualTo(0.12);
        assertThat(preservedTc.getColumns().get("email").getType()).isEqualTo(GeneratorType.FAKER);
        assertThat(preservedTc.getColumns().get("secret_note").getType()).isEqualTo(GeneratorType.STRING);
        assertThat(preservedTc.getCardinalityDistribution()).isEqualTo("NEGATIVE_BINOMIAL");
        assertThat(preservedTc.getCardinalityDispersion()).isEqualTo(1.28);
        assertThat(preservedTc.getParentTable()).isEqualTo("APP.CUSTOMER");
        // Existing time series & null groups preserved, cycle cat_c -> cat_a blocked
        assertThat(preservedTc.getTimeSeriesDrifts()).hasSize(1);
        assertThat(preservedTc.getTimeSeriesDrifts().getFirst().getAutocorrelation()).isEqualTo(0.5);
        assertThat(preservedTc.getCategoricalDependencies()).hasSize(2); // existing A->B + new B->C; C->A rejected!

        // Pass 2: overwriteExisting = true + applyMaskingPolicy = true + preset parentTable matching POISSON cardinality
        existingTc.setParentTable("APP.OTHER_PARENT");
        ProfileApplier.ApplyOptions overwriteOpts = new ProfileApplier.ApplyOptions(
                true, true, true, true, true, true, true, true, true, true, true, true
        );
        ProfileApplier.ApplyProfileResult overwritten = ProfileApplier.apply(source, schema, profile, overwriteOpts);
        TableConfig overTc = overwritten.updatedConfig().getTables().get("TXN");
        assertThat(overTc.getColumns().get("POISSON_CNT").getDistribution()).isEqualTo("POISSON");
        assertThat(overTc.getLinkedColumns()).hasSize(1);
        assertThat(overTc.getLinkedColumns().getFirst().getColumns()).hasSize(4);
        assertThat(overTc.getLinkedColumns().getFirst().getAutoRepairMatrix()).isTrue();
        assertThat(overTc.getLinkedColumns().getFirst().getName()).contains("(+1)");
        assertThat(overTc.getNullGroups()).hasSize(1);
        assertThat(overTc.getNullGroups().getFirst().getColumns()).containsExactlyInAnyOrder("ng_a", "ng_b");
        assertThat(overTc.getTimeSeriesDrifts()).hasSize(1);
        assertThat(overTc.getTimeSeriesDrifts().getFirst().getAutocorrelation()).isEqualTo(0.85);
        assertThat(overTc.getTimeSeriesDrifts().getFirst().getPartitionBy()).isEqualTo("customer_id");
        assertThat(overTc.getCardinalityDistribution()).isEqualTo("POISSON");
        assertThat(overwritten.countsByKind()).containsKeys("curves", "categories", "seasonality", "nullRates",
                "correlations", "nullGroups", "cardinalities", "categoricalDeps", "timeSeries", "piiRules", "maskingRules");
        assertThat(overwritten.updatedConfig().getMasking()).isNotNull();
        assertThat(overwritten.updatedConfig().getMasking().getTables().get("TXN")).containsKeys("email", "secret_note");

        // Also test null schema graceful handling
        ProfileApplier.ApplyProfileResult noSchemaRes = ProfileApplier.apply(new ProjectConfig(), null, profile, overwriteOpts);
        assertThat(noSchemaRes.remainingIssues()).isEmpty();
        assertThat(noSchemaRes.updatedConfig().getMasking()).isNotNull();
    }

    private static ColumnStatProfile colNum(
            String name, String lt, long nonNull, double nullRate, double zeroRate,
            double min, double max, double mean, Double sd,
            List<ColumnRuleConfig.QuantilePoint> quantiles, String recDist
    ) {
        return new ColumnStatProfile(
                name, lt, nonNull, nullRate, nonNull, zeroRate, min, max, mean, sd,
                quantiles, recDist, 95.0, null, null, null, null, null, null, null, false
        );
    }

    // -------------------------------------------------------------------------
    // 2. PiiClassifier: every name heuristic, PAN false-positive guard,
    //    every content pattern (Luhn, IBAN mod-97, SSN, EIN, email, phone, IPv4, ZIP),
    //    name+content fusion/conflict, and applyAutoPiiRules
    // -------------------------------------------------------------------------

    @Test
    void piiClassifierCoversAllNameHeuristicsContentPatternsConflictsAndAutoApply() {
        assertThat(PiiClassifier.classifySchema(null)).isEmpty();

        TableId tId = TableId.of("PUBLIC", "USERS");
        List<ColumnDef> cols = List.of(
                ColumnDef.builder("id", LogicalType.BIGINT).identity(true).build(),
                ColumnDef.builder("computed_col", LogicalType.STRING).computed(true).build(),
                // Specific expanded patterns in detectByName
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
                // Base DataMasker strategies mapped in PiiClassifier switch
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
                // PAN false-positive words & non-PII columns
                ColumnDef.builder("time_span", LogicalType.STRING).build(),
                ColumnDef.builder("expansion_tier", LogicalType.STRING).build(),
                ColumnDef.builder("panel_id", LogicalType.STRING).build(),
                ColumnDef.builder("japan_code", LogicalType.STRING).build(),
                ColumnDef.builder("generic_code", LogicalType.STRING).build(),
                ColumnDef.builder("quantity", LogicalType.INTEGER).build()
        );
        TableDef users = new TableDef(tId, cols, List.of("id"), List.of(), List.of(), List.of());
        SchemaModel schema = new SchemaModel(DialectType.POSTGRESQL, List.of(users));

        List<PiiFinding> schemaFindings = PiiClassifier.classifySchema(schema);
        Map<String, PiiFinding> byCol = new LinkedHashMap<>();
        for (PiiFinding f : schemaFindings) byCol.put(f.column(), f);

        assertThat(byCol).containsKeys(
                "user_password", "client_secret", "iban_code", "bank_routing_num",
                "passport_no", "driver_license_no", "ein", "mrn", "npi_number",
                "client_ip", "vin", "username", "bank_account",
                "first_name", "last_name", "full_name", "email", "phone_number",
                "ssn", "credit_card_num", "card_pan", "street_address", "city",
                "zip_code", "company_name", "date_of_birth", "salary", "notes"
        );
        assertThat(byCol).doesNotContainKeys("id", "computed_col", "time_span", "expansion_tier", "panel_id", "japan_code", "generic_code", "quantity");

        // Null / identity / non-string content guard
        assertThat(PiiClassifier.classifyColumn(null, users.findColumn("email").orElseThrow(), List.of())).isEmpty();
        assertThat(PiiClassifier.classifyColumn(users, users.findColumn("id").orElseThrow(), List.of("123-45-6789"))).isEmpty();
        assertThat(PiiClassifier.classifyColumn(users, users.findColumn("quantity").orElseThrow(),
                List.of("123-45-6789", "234-56-7890", "345-67-8901"))).isEmpty();

        ColumnDef genericCol = users.findColumn("generic_code").orElseThrow();
        // Content-only detections for every pattern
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
        // Plain 5-digit ZIP without name hint is suppressed; with zip_code name it is boosted to NAME_AND_CONTENT
        assertThat(PiiClassifier.classifyColumn(users, genericCol, List.of("94105", "10001", "60601", "30301"))).isEmpty();
        assertThat(PiiClassifier.classifyColumn(users, users.findColumn("zip_code").orElseThrow(),
                List.of("94105", "10001-1234", "60601", "30301")))
                .get().extracting(PiiFinding::source).isEqualTo("NAME_AND_CONTENT");
        // Conflicting Name + Content (city column containing SSNs -> chooses HIGH sensitivity SSN!)
        assertThat(PiiClassifier.classifyColumn(users, users.findColumn("city").orElseThrow(),
                List.of("123-45-6789", "234-56-7890", "345-67-8901")))
                .get().satisfies(f -> {
                    assertThat(f.strategy()).isEqualTo(MaskStrategy.SSN);
                    assertThat(f.source()).isEqualTo("NAME_AND_CONTENT");
                    assertThat(f.reason()).contains("column name also suggests");
                });
        // Too few valid samples (null, empty, >120 chars ignored)
        assertThat(PiiClassifier.classifyColumn(users, genericCol,
                List.of("", "   ", "x".repeat(130), "a@example.com", "b@example.com"))).isEmpty();

        // Checksum edge cases
        assertThat(PiiClassifier.isValidLuhnCard(null)).isFalse();
        assertThat(PiiClassifier.isValidLuhnCard("1234567890123456")).isFalse(); // prefix '1'
        assertThat(PiiClassifier.isValidLuhnCard("4111-1111-1111-1112")).isFalse(); // bad Luhn
        assertThat(PiiClassifier.isValidLuhnCard("4111-1111-1111-1111")).isTrue();
        assertThat(PiiClassifier.isValidIban(null)).isFalse();
        assertThat(PiiClassifier.isValidIban("DE89370400440532013001")).isFalse(); // bad mod-97
        assertThat(PiiClassifier.isValidIban("DE89 3704 0044 0532 0130 00")).isTrue();

        // applyAutoPiiRules: empty, PATTERN, STRING, FAKER, RANGE, unknown generator type, bare table name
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
    // 3. StatisticalAccumulator, ColumnAccumulator, ColumnProfileBuilder,
    //    MultivariateDependencyEstimator, ProfilerValueParser, PrivacyReleaseSupport
    //    (including AR(1) time-series, composite PK fallback partition, reservoir
    //    eviction, DP=true & DP=false, k-anonymity, DOB year coarsening)
    // -------------------------------------------------------------------------

    @Test
    void accumulatorAndDependencyEstimatorCoverTimeSeriesDpReservoirEvictionAndEdgeTypes() {
        TableId parentId = TableId.of("APP", "ACCOUNT");
        TableId seriesId = TableId.of("APP", "DAILY_METRIC");

        // Composite PK (account_id, as_of_ts) where account_id is also single-column FK -> triggers findFallbackPartitionColumn!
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

        // Run both DP=false and DP=true with maxSampleRowsPerTable=120 and 300 input rows (triggers reservoir eviction + PII sample eviction!)
        for (boolean dp : List.of(false, true)) {
            PrivacySettings privacy = new PrivacySettings(dp, dp ? 3.0 : -1.0, 5, 25, 120, true, 77L);
            if (!dp) assertThat(privacy.epsilon()).isNull();

            StatisticalAccumulator acc = new StatisticalAccumulator(seriesTable, privacy);
            assertThat(acc.trackedColumns()).noneMatch(c -> c.logicalType() == LogicalType.BINARY);

            SplittableRandom rng = new SplittableRandom(12345L);
            double[] prevByAcct = {100.0, 200.0, 300.0, 400.0};
            for (int r = 0; r < 300; r++) {
                int acct = r % 4;
                int step = r / 4;
                // Strongly autocorrelated trending series per partition so lag-1 autocorrelation remains > 0.9 even after reservoir eviction
                double val = prevByAcct[acct] + 5.0 + (rng.nextDouble() - 0.5);
                prevByAcct[acct] = val;

                // Non-zero hour seasonal bias (heavily concentrated at 10:00 and 14:00) with strictly monotonic dates
                int hour = (r % 5 == 0) ? 14 : 10;
                LocalDateTime ts = LocalDateTime.of(2024, 1, 1, hour, 15, 30).plusDays(step);
                boolean coNull = (r % 5 == 0);
                // z_region has 2 values, a_tier has 2 values; "a_tier" < "z_region" alphabetically -> tests tie-break swap in testCategoricalPair!
                String region = (r % 2 == 0) ? "EAST" : "WEST";
                String tier = (r % 2 == 0) ? (r % 10 == 0 ? "GOLD" : "SILVER") : (r % 10 == 1 ? "SILVER" : "GOLD");

                Object metricInput = (r == 7) ? "not-a-number" : val; // hits invalid numeric parse branch
                Object eventDateInput = (r == 8) ? "invalid-date" : ts.toLocalDate().plusDays(1); // hits invalid temporal parse branch
                Object longTextInput = (r == 9) ? "   " : ("L".repeat(90) + r); // whitespace empty + >80 chars freqOverflow!

                Object[] row = new Object[]{
                        (long) (acct + 1),
                        ts,
                        LocalDate.of(1985, 6, 15).plusDays(r),
                        eventDateInput,
                        metricInput,
                        val * 2.0 + 5.0,
                        42,
                        r == 0 ? 99 : null, // single finite value -> sample.length < 2 fallback!
                        (r % 3 == 0) ? Boolean.TRUE : (r % 3 == 1 ? "yes" : "0"),
                        region,
                        tier,
                        longTextInput,
                        "uniq_" + r, // > 256 distinct values -> freqOverflow!
                        coNull ? null : "X",
                        coNull ? null : "Y"
                };
                acc.addRow(row);
            }

            StatisticalAccumulator.FinishedTable done = acc.finish(List.of());
            TableStatProfile tp = done.profile();
            assertThat(tp.profiledRows()).isEqualTo(120);
            assertThat(tp.correlations()).isNotEmpty();
            assertThat(tp.nullGroups()).isNotEmpty();
            assertThat(tp.categoricalDeps()).isNotEmpty();
            assertThat(tp.timeSeries()).isNotEmpty();
            assertThat(tp.timeSeries().getFirst().partitionBy()).isEqualTo("account_id");
            assertThat(Math.abs(tp.timeSeries().getFirst().lag1Autocorrelation())).isGreaterThan(0.45);

            // DOB coarsened to Jan 1 .. Dec 31
            ColumnStatProfile dobProf = tp.columns().stream().filter(c -> c.column().equals("date_of_birth")).findFirst().orElseThrow();
            assertThat(dobProf.minDate()).endsWith("-01-01");
            assertThat(dobProf.maxDate()).endsWith("-12-31");

            // Hour-of-day seasonality emitted for TIMESTAMP
            ColumnStatProfile tsProf = tp.columns().stream().filter(c -> c.column().equals("as_of_ts")).findFirst().orElseThrow();
            assertThat(tsProf.hourOfDayWeights()).hasSize(24);

            // High-cardinality text histogram suppressed
            ColumnStatProfile highCardProf = tp.columns().stream().filter(c -> c.column().equals("high_card")).findFirst().orElseThrow();
            assertThat(highCardProf.histogramSuppressed()).isTrue();
            assertThat(highCardProf.categoryCounts()).isNull();

            // Boolean normalized to true/false
            ColumnStatProfile boolProf = tp.columns().stream().filter(c -> c.column().equals("is_active")).findFirst().orElseThrow();
            assertThat(boolProf.categoryCounts()).containsKeys("true", "false");

            // Single-value numeric column fallback (non-DP has min=99, DP suppresses min/max)
            ColumnStatProfile singleProf = tp.columns().stream().filter(c -> c.column().equals("single_val")).findFirst().orElseThrow();
            if (!dp) {
                assertThat(singleProf.min()).isEqualTo(99.0);
                assertThat(singleProf.recommendedDistribution()).isEqualTo("UNIFORM");
            } else {
                assertThat(singleProf.min()).isNull();
            }
        }
    }

    @Test
    void profilerValueParserAndPrivacyReleaseSupportCoverAllCoercionsAndEdgeBranches() {
        // ProfilerValueParser.toDouble
        assertThat(ProfilerValueParser.toDouble(42)).isEqualTo(42.0);
        assertThat(ProfilerValueParser.toDouble("1,234.50")).isEqualTo(1234.50);
        assertThat(ProfilerValueParser.toDouble("   ")).isNull();
        assertThat(ProfilerValueParser.toDouble("abc")).isNull();

        // ProfilerValueParser.toDateTime across every supported Java/SQL/String type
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

        // ProfilerValueParser.toBoolString & hash64
        assertThat(ProfilerValueParser.toBoolString(Boolean.TRUE)).isEqualTo("true");
        assertThat(ProfilerValueParser.toBoolString(Boolean.FALSE)).isEqualTo("false");
        assertThat(ProfilerValueParser.toBoolString("1")).isEqualTo("true");
        assertThat(ProfilerValueParser.toBoolString("t")).isEqualTo("true");
        assertThat(ProfilerValueParser.toBoolString("YES")).isEqualTo("true");
        assertThat(ProfilerValueParser.toBoolString("y")).isEqualTo("true");
        assertThat(ProfilerValueParser.toBoolString("no")).isEqualTo("false");
        assertThat(ProfilerValueParser.hash64("acct-1")).isEqualTo(ProfilerValueParser.hash64("acct-1"));
        assertThat(ProfilerValueParser.hash64("acct-1")).isNotEqualTo(Long.MIN_VALUE);

        // PrivacyReleaseSupport edge branches (zero denom, negative rawMin, constant sorted array, k-anonymity bucket, uniform seasonal)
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

        // StatisticalProfile JSON error & round-trip
        assertThatThrownBy(() -> StatisticalProfile.fromJson(null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> StatisticalProfile.fromJson("   ")).isInstanceOf(IllegalArgumentException.class);
        StatisticalProfile sp = new StatisticalProfile(1, null, "CSV", "H2", null, List.of(), List.of(), List.of("ok"));
        StatisticalProfile roundTrip = StatisticalProfile.fromJson(sp.toJson());
        assertThat(roundTrip.dialect()).isEqualTo("H2");
        assertThat(roundTrip.notes()).containsExactly("ok");
    }

    // -------------------------------------------------------------------------
    // 4. CsvProfileExtractor: profileFiles, BOM, CRLF, EOF without newline,
    //    empty CSV, schema-less type inference (bool/int/bigint/dec/date/ts/str),
    //    stripCsvExtension
    // -------------------------------------------------------------------------

    @Test
    void csvProfileExtractorHandlesFilesBomCrlfTypeInferenceAndEmptyInputs(@TempDir Path tempDir) throws Exception {
        Path inferredCsv = tempDir.resolve("events.csv");
        StringBuilder sb = new StringBuilder();
        // UTF-8 BOM + blank header + CRLF + every inferred type + quoted newlines & escaped quotes + blank line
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
            // Omit trailing newline on final record to hit EOF branch in CsvReader
            if (i < 11) {
                sb.append("\r\n");
                if (i == 3) sb.append("   ,   \r\n"); // blank record skipped
            }
        }
        Files.writeString(inferredCsv, sb.toString(), StandardCharsets.UTF_8);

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

        // Resolve table by bare name in schema with schema-qualified TableId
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

    // -------------------------------------------------------------------------
    // 5. ZeroPiiJdbcProfiler on real H2: DATE/TIMESTAMP reading, composite FK,
    //    POISSON + NEGATIVE_BINOMIAL cardinalities, DP mode, missing table recovery
    // -------------------------------------------------------------------------

    @Test
    void zeroPiiJdbcProfilerProfilesRealH2SchemaWithCompositeFkCardinalitiesAndDp() throws Exception {
        String url = "jdbc:h2:mem:zeropii_max_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1";
        try (Connection conn = DriverManager.getConnection(url, "sa", "");
             Statement st = conn.createStatement()) {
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
            // Insert children with roughly Poisson-like spread (1, 2, 2, 2, 3, 3, 3, 4, 4, 5) so variance <= mean * 1.35 -> POISSON!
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

            SchemaModel schema = new SchemaModel(DialectType.GENERIC, List.of(parentDef, childDef, ghostDef));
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
            assertThat(childStat.cardinalities()).hasSize(1); // self-ref skipped, composite FK profiled!
            assertThat(childStat.cardinalities().getFirst().recommendedDistribution()).isEqualTo("POISSON");
            assertThat(childStat.cardinalities().getFirst().fkColumns()).containsExactly("TENANT_ID", "PARENT_ID");

            TableStatProfile parentStat = dpProfile.tables().stream()
                    .filter(t -> t.table().equals("PARENT_COMP"))
                    .findFirst().orElseThrow();
            assertThat(parentStat.columns().stream().filter(c -> c.column().equals("CREATED_DT")).findFirst().orElseThrow().minDate())
                    .isNotNull();
            assertThat(parentStat.columns().stream().filter(c -> c.column().equals("UPDATED_TS")).findFirst().orElseThrow().minDate())
                    .isNotNull();
        }
    }
}
