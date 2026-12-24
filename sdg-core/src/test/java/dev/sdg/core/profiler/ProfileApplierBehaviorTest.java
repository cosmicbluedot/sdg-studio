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

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class ProfileApplierBehaviorTest {

    @Test
    void normalizesProfileMetadataSkipsUnknownTablesAndHandlesNullSchemaGracefully() {
        SchemaModel schema = buildTxnSchema();
        StatisticalProfile profile = buildFullProfile();

        assertThat(profile.schemaVersion()).isEqualTo(StatisticalProfile.CURRENT_SCHEMA_VERSION);
        assertThat(profile.sourceKind()).isEqualTo("UNKNOWN");

        ProfileApplier.ApplyProfileResult result = ProfileApplier.apply(new ProjectConfig(), schema, profile, null);
        assertThat(result.updatedConfig().getTables()).doesNotContainKey("UNKNOWN_TABLE");
        TableConfig tc = resolveTxnTable(result.updatedConfig());
        assertThat(tc).isNotNull();
        assertThat(tc.getColumns()).doesNotContainKeys("id", "customer_id", "missing_col");

        ProfileApplier.ApplyOptions overwriteOpts = allEnabledOptions();
        ProfileApplier.ApplyProfileResult noSchemaRes = ProfileApplier.apply(new ProjectConfig(), null, profile, overwriteOpts);
        assertThat(noSchemaRes.remainingIssues()).isEmpty();
        assertThat(noSchemaRes.updatedConfig().getMasking()).isNotNull();
    }

    @Test
    void appliesNumericDistributionsQuantileMonotonicityAndCheckConstraintClamping() {
        SchemaModel schema = buildTxnSchema();
        StatisticalProfile profile = buildFullProfile();

        ProfileApplier.ApplyProfileResult result = ProfileApplier.apply(new ProjectConfig(), schema, profile, null);
        TableConfig tc = resolveTxnTable(result.updatedConfig());

        assertThat(tc.getColumns().get("poisson_cnt").getDistribution()).isEqualTo("POISSON");
        assertThat(tc.getColumns().get("negbin_cnt").getDistribution()).isEqualTo("NEGATIVE_BINOMIAL");
        assertThat(tc.getColumns().get("negbin_cnt").getDispersion()).isNotNull();
        assertThat(tc.getColumns().get("negbin_no_sd").getDistribution()).isEqualTo("NEGATIVE_BINOMIAL");
        assertThat(tc.getColumns().get("hurdle_amt").getMin()).isEqualByComparingTo("10");
        assertThat(tc.getColumns().get("hurdle_amt").getMax()).isEqualByComparingTo("500");
        assertThat(tc.getColumns().get("impossible_chk").getMin()).isEqualByComparingTo("1");
        assertThat(tc.getColumns().get("impossible_chk").getMax()).isEqualByComparingTo("20");
        assertThat(tc.getColumns().get("uniform_val").getDistribution()).isEqualTo("UNIFORM");
    }

    @Test
    void appliesCategoricalHistogramsTemporalSeasonalityAndNullRates() {
        SchemaModel schema = buildTxnSchema();
        StatisticalProfile profile = buildFullProfile();

        ProfileApplier.ApplyProfileResult result = ProfileApplier.apply(new ProjectConfig(), schema, profile, null);
        TableConfig tc = resolveTxnTable(result.updatedConfig());

        assertThat(tc.getColumns().get("status").getType()).isEqualTo(GeneratorType.CODE_SET);
        assertThat(tc.getColumns().get("suppressed_cat").getType()).isEqualTo(GeneratorType.AUTO);
        assertThat(tc.getColumns().get("suppressed_cat").getNullRate()).isEqualTo(0.1);
        assertThat(tc.getColumns().get("created_ts").getDistribution()).isEqualTo("SEASONAL");
        assertThat(tc.getColumns().get("created_ts").getSeasonalPattern().getHourOfDayWeights()).hasSize(24);
        assertThat(tc.getColumns().get("plain_date").getType()).isEqualTo(GeneratorType.AUTO);
        assertThat(tc.getColumns().get("plain_date").getNullRate()).isEqualTo(0.12);
        assertThat(tc.getColumns().get("email").getType()).isEqualTo(GeneratorType.FAKER);
        assertThat(tc.getColumns().get("secret_note").getType()).isEqualTo(GeneratorType.STRING);
    }

    @Test
    void buildsCorrelationComponentsNullGroupsCardinalitiesTimeSeriesAndRejectsCptCycles() {
        SchemaModel schema = buildTxnSchema();
        StatisticalProfile profile = buildFullProfile();

        ProfileApplier.ApplyProfileResult result = ProfileApplier.apply(new ProjectConfig(), schema, profile, null);
        TableConfig tc = resolveTxnTable(result.updatedConfig());

        assertThat(tc.getLinkedColumns()).hasSize(1);
        assertThat(tc.getLinkedColumns().getFirst().getColumns()).hasSize(4);
        assertThat(tc.getLinkedColumns().getFirst().getAutoRepairMatrix()).isTrue();
        assertThat(tc.getLinkedColumns().getFirst().getName()).contains("(+1)");

        assertThat(tc.getNullGroups()).hasSize(1);
        assertThat(tc.getNullGroups().getFirst().getColumns()).containsExactlyInAnyOrder("ng_a", "ng_b");

        assertThat(tc.getCardinalityDistribution()).isEqualTo("NEGATIVE_BINOMIAL");
        assertThat(tc.getCardinalityDispersion()).isEqualTo(1.28);
        assertThat(tc.getParentTable()).isEqualTo("APP.CUSTOMER");

        // A -> B and B -> C accepted; C -> A cycle, self-loop, and missing columns rejected
        assertThat(tc.getCategoricalDependencies()).hasSize(2);

        // Numeric balance time series applied; non-numeric status ignored
        assertThat(tc.getTimeSeriesDrifts()).hasSize(1);
        assertThat(tc.getTimeSeriesDrifts().getFirst().getAutocorrelation()).isEqualTo(0.85);
        assertThat(tc.getTimeSeriesDrifts().getFirst().getPartitionBy()).isEqualTo("customer_id");
    }

    @Test
    void preservesExistingColumnAndStatisticalRulesByDefaultWhenOptionsAreNull() {
        SchemaModel schema = buildTxnSchema();
        StatisticalProfile profile = buildFullProfile();
        ProjectConfig source = buildPrePopulatedConfig();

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
        assertThat(preservedTc.getTimeSeriesDrifts()).hasSize(1);
        assertThat(preservedTc.getTimeSeriesDrifts().getFirst().getAutocorrelation()).isEqualTo(0.5);
        assertThat(preservedTc.getCategoricalDependencies()).hasSize(2); // existing A->B + new B->C; C->A rejected
    }

    @Test
    void overwritesExistingRulesAppliesMaskingPolicyAndHonorsPresetParentTable() {
        SchemaModel schema = buildTxnSchema();
        StatisticalProfile profile = buildFullProfile();
        ProjectConfig source = buildPrePopulatedConfig();
        source.getTables().get("TXN").setParentTable("APP.OTHER_PARENT");

        ProfileApplier.ApplyProfileResult overwritten = ProfileApplier.apply(source, schema, profile, allEnabledOptions());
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
        assertThat(overwritten.countsByKind()).containsKeys(
                "curves", "categories", "seasonality", "nullRates",
                "correlations", "nullGroups", "cardinalities", "categoricalDeps",
                "timeSeries", "piiRules", "maskingRules"
        );
        assertThat(overwritten.updatedConfig().getMasking()).isNotNull();
        assertThat(overwritten.updatedConfig().getMasking().getTables().get("TXN")).containsKeys("email", "secret_note");
    }

    // -------------------------------------------------------------------------
    // Shared fixtures
    // -------------------------------------------------------------------------

    private static ProfileApplier.ApplyOptions allEnabledOptions() {
        return new ProfileApplier.ApplyOptions(
                true, true, true, true, true, true, true, true, true, true, true, true
        );
    }

    private static TableConfig resolveTxnTable(ProjectConfig config) {
        TableConfig tc = config.getTables().get("APP.TXN");
        return tc != null ? tc : config.getTables().get("TXN");
    }

    private static SchemaModel buildTxnSchema() {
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
        return new SchemaModel(DialectType.POSTGRESQL, List.of(customer, txn));
    }

    private static StatisticalProfile buildFullProfile() {
        List<ColumnRuleConfig.QuantilePoint> hurdleQuantiles = List.of(
                new ColumnRuleConfig.QuantilePoint(0.0, 5.0),
                new ColumnRuleConfig.QuantilePoint(0.10, 45.0),
                new ColumnRuleConfig.QuantilePoint(0.25, 40.0), // intentionally below prev to exercise monotonicity clamp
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
        for (int h = 0; h < 24; h++) {
            hour24.add(h >= 9 && h <= 17 ? 1.6 : 0.4);
        }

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

        List<CorrelationEstimate> corrs = List.of(
                new CorrelationEstimate("c1", "c2", 0.72, 100, false),
                new CorrelationEstimate("c2", "c3", 0.64, 100, false),
                new CorrelationEstimate("c3", "c4", 0.58, 100, false),
                new CorrelationEstimate("c1", "other_tbl_col", 0.90, 100, true),
                new CorrelationEstimate("c1", "nonexistent_col", 0.80, 100, false)
        );

        List<NullGroupEstimate> nullGroups = List.of(
                new NullGroupEstimate(List.of("ng_a", "ng_b", "ng_req"), 0.25, 0.96, 25),
                new NullGroupEstimate(List.of("ng_req", "missing_col"), 0.20, 0.90, 20)
        );

        List<CardinalityEstimate> cards = List.of(
                new CardinalityEstimate("APP.OTHER_PARENT", List.of("customer_id"), 1, 5, 2.5, 2.6, "POISSON", null, 10),
                new CardinalityEstimate("APP.CUSTOMER", List.of("customer_id"), 1, 20, 4.2, 18.0, "NEGATIVE_BINOMIAL", 1.28, 50)
        );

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
                new CategoricalDepEstimate(List.of("cat_c"), "cat_a", condCA, 0.65, 100),
                new CategoricalDepEstimate(List.of("cat_a"), "cat_a", condAB, 0.99, 100),
                new CategoricalDepEstimate(List.of("missing_col"), "cat_b", condAB, 0.50, 100),
                new CategoricalDepEstimate(List.of("cat_a"), "missing_tgt", condAB, 0.50, 100)
        );

        List<TimeSeriesEstimate> tsList = List.of(
                new TimeSeriesEstimate("balance", "customer_id", 0.85, 12.5, 4.2, 80),
                new TimeSeriesEstimate("status", "customer_id", 0.75, 0.0, 1.0, 80)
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

        return new StatisticalProfile(
                0, "", "", "POSTGRESQL", PrivacySettings.defaults(),
                List.of(txStat, unknownStat), piiFindings, null
        );
    }

    private static ProjectConfig buildPrePopulatedConfig() {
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
        return source;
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

    @Test
    void deserializesPartialPrivacySettingsAndApplyOptionsWithDefaults() {
        tools.jackson.databind.json.JsonMapper mapper = tools.jackson.databind.json.JsonMapper.builder().build();

        StatisticalProfile.PrivacySettings privacy = mapper.readValue(
                "{\"kAnonymityThreshold\":7,\"maxCategoriesPerColumn\":30,\"differentialPrivacyEpsilon\":1.5}",
                StatisticalProfile.PrivacySettings.class);
        assertThat(privacy.differentialPrivacyEnabled()).isTrue();
        assertThat(privacy.epsilon()).isEqualTo(1.5);
        assertThat(privacy.kAnonymityThreshold()).isEqualTo(7);
        assertThat(privacy.maxEnumCardinality()).isEqualTo(30);
        assertThat(privacy.suppressPiiHistograms()).isTrue();

        ProfileApplier.ApplyOptions opts = mapper.readValue(
                "{\"applyNullRates\":false,\"overwriteExisting\":true}",
                ProfileApplier.ApplyOptions.class);
        assertThat(opts.applyNullRates()).isFalse();
        assertThat(opts.applyCurves()).isTrue();
        assertThat(opts.overwriteExisting()).isTrue();
    }
}
