package dev.sdg.core.profiler;

import dev.sdg.core.config.*;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.generator.DataMasker;
import dev.sdg.core.parser.DdlSchemaParser;
import dev.sdg.core.parser.JdbcSchemaIntrospector;
import dev.sdg.core.profiler.StatisticalProfile.*;
import dev.sdg.core.schema.*;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.time.LocalDate;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;

class Phase2ProfilerAndPiiTest {

    private static final String ORDERS_DDL = """
            CREATE TABLE orders (
                order_id BIGINT PRIMARY KEY,
                amount DECIMAL(12,2) NOT NULL,
                tax DECIMAL(12,2) NOT NULL,
                status VARCHAR(32) NOT NULL,
                country VARCHAR(8) NOT NULL,
                currency VARCHAR(8) NOT NULL,
                email VARCHAR(120),
                col_alpha VARCHAR(32),
                col_beta VARCHAR(32),
                col_gamma VARCHAR(40),
                shipped_at DATE,
                carrier VARCHAR(32),
                order_date DATE NOT NULL,
                time_span VARCHAR(32),
                user_id VARCHAR(32)
            );
            """;

    private static String buildSampleCsv() {
        StringBuilder sb = new StringBuilder();
        sb.append("order_id,amount,tax,status,country,currency,email,col_alpha,col_beta,col_gamma,shipped_at,carrier,order_date,time_span,user_id\n");
        Random rng = new Random(12345L);
        String[] countries = {"US", "GB", "DE"};
        String[] currencies = {"USD", "GBP", "EUR"};
        // Valid Luhn test card (4111...) and valid DE IBAN
        String[] cards = {
                "4111111111111111", "4242424242424242", "5555555555554444", "378282246310005", "6011111111111117"
        };
        String[] ibans = {
                "DE89370400440532013000", "GB82WEST12345698765432", "FR1420041010050500013M02606"
        };
        for (int i = 1; i <= 240; i++) {
            double amt = (i % 5 == 0) ? 0.0 : Math.round((50.0 + i * 2.5 + rng.nextGaussian() * 10.0) * 100.0) / 100.0;
            if (amt < 0) amt = 10.0;
            double tax = Math.round((amt * 0.08 + rng.nextGaussian() * 0.5) * 100.0) / 100.0;
            if (tax < 0) tax = 0.0;

            // Only 2 rows get VIP_SECRET_RARE (< k=5), rest are PAID / PENDING
            String status = (i <= 2) ? "VIP_SECRET_RARE" : (i % 3 == 0 ? "PENDING" : "PAID");
            int ci = i % 3;
            String country = countries[ci];
            String currency = currencies[ci];

            // PII values (distinct or repeating, must NEVER leak into profile.json)
            String email = "alice" + (i % 4) + "@secretcorp.example";
            String ssn = "123-45-" + String.format("%04d", 6780 + (i % 4));
            String card = cards[i % cards.length];
            String iban = ibans[i % ibans.length];

            // Blank together on ~33% of rows
            boolean shipped = (i % 3 != 0);
            String shippedAt = shipped ? "2025-11-15" : "";
            String carrier = shipped ? "\"UPS, \"\"Ground\"\"\"" : "";

            // Heavily Q4 weighted (Nov/Dec)
            int month = (i % 6 == 0) ? 1 + (i % 9) : (i % 2 == 0 ? 11 : 12);
            LocalDate od = LocalDate.of(2025, month, 1 + (i % 25));

            String span = "LOW";
            String uid = "u_" + i;

            sb.append(i).append(',')
                    .append(amt).append(',')
                    .append(tax).append(',')
                    .append(status).append(',')
                    .append(country).append(',')
                    .append(currency).append(',')
                    .append(email).append(',')
                    .append(ssn).append(',')
                    .append(card).append(',')
                    .append(iban).append(',')
                    .append(shippedAt).append(',')
                    .append(carrier).append(',')
                    .append(od).append(',')
                    .append(span).append(',')
                    .append(uid).append('\n');
        }
        return sb.toString();
    }

    @Test
    void csvProfilerSuppressesPiiAndRareValuesWhileCapturingStructure() throws Exception {
        SchemaModel schema = new DdlSchemaParser().parse(ORDERS_DDL, DialectType.POSTGRESQL);
        String csv = buildSampleCsv();
        PrivacySettings privacy = new PrivacySettings(false, null, 5, 25, 5000, true, 42L);

        Map<String, InputStream> streams = Map.of(
                "orders.csv", new ByteArrayInputStream(csv.getBytes(StandardCharsets.UTF_8))
        );
        StatisticalProfile profile = new CsvProfileExtractor().profileStreams(streams, schema, privacy);
        String json = profile.toJson();

        // Zero-PII & k-anonymity hard invariants
        assertThat(json).doesNotContain("VIP_SECRET_RARE");
        assertThat(json).doesNotContain("secretcorp.example");
        assertThat(json).doesNotContain("123-45-678");
        assertThat(json).doesNotContain("4111111111111111");
        assertThat(json).doesNotContain("DE89370400440532013000");

        // Hybrid PII detection (including innocuously named content-only columns)
        Map<String, PiiFinding> byCol = new HashMap<>();
        for (PiiFinding f : profile.piiFindings()) byCol.put(f.column().toLowerCase(Locale.ROOT), f);
        assertThat(byCol).containsKeys("email", "col_alpha", "col_beta", "col_gamma");
        assertThat(byCol.get("email").source()).isEqualTo("NAME_AND_CONTENT");
        assertThat(byCol.get("col_alpha").sensitivity()).isEqualTo("HIGH");
        assertThat(byCol.get("col_alpha").source()).isEqualTo("CONTENT");
        assertThat(byCol.get("col_beta").strategy()).isEqualTo(DataMasker.MaskStrategy.CREDIT_CARD);
        assertThat(byCol.get("col_gamma").suggestedProvider()).isEqualTo("finance.validIban");
        // No false positives on time_span ("pan" substring) or user_id
        assertThat(byCol).doesNotContainKeys("time_span", "user_id");

        // Table-level structural detections
        assertThat(profile.tables()).hasSize(1);
        TableStatProfile tp = profile.tables().getFirst();
        assertThat(tp.rowCount()).isEqualTo(240);

        // Zero-inflation on amount (~20%)
        ColumnStatProfile amtCol = tp.columns().stream().filter(c -> c.column().equals("amount")).findFirst().orElseThrow();
        assertThat(amtCol.zeroRate()).isBetween(0.18, 0.22);

        // Strong correlation between amount and tax
        assertThat(tp.correlations()).anySatisfy(c -> {
            assertThat(Set.of(c.columnA(), c.columnB())).containsExactlyInAnyOrder("amount", "tax");
            assertThat(c.r()).isGreaterThan(0.75);
        });

        // Blank-together null group (shipped_at, carrier)
        assertThat(tp.nullGroups()).anySatisfy(ng -> {
            assertThat(ng.columns()).containsExactlyInAnyOrder("shipped_at", "carrier");
            assertThat(ng.jaccard()).isGreaterThanOrEqualTo(0.95);
        });

        // Quoted RFC-4180 carrier value preserved without corrupting columns
        ColumnStatProfile carrierCol = tp.columns().stream().filter(c -> c.column().equals("carrier")).findFirst().orElseThrow();
        assertThat(carrierCol.categoryCounts()).containsKey("UPS, \"Ground\"");

        // Categorical dependency between country and currency
        assertThat(tp.categoricalDeps()).anySatisfy(cd -> {
            assertThat(cd.cramersV()).isGreaterThan(0.9);
            assertThat(Set.of(cd.givenColumns().getFirst(), cd.targetColumn()))
                    .containsExactlyInAnyOrder("country", "currency");
        });

        // Seasonal Q4 weights on order_date
        ColumnStatProfile dateCol = tp.columns().stream().filter(c -> c.column().equals("order_date")).findFirst().orElseThrow();
        assertThat(dateCol.monthOfYearWeights()).hasSize(12);
        assertThat(dateCol.monthOfYearWeights().get(11)).isGreaterThan(dateCol.monthOfYearWeights().get(0));

        // JSON round-trip
        StatisticalProfile reloaded = StatisticalProfile.fromJson(json);
        assertThat(reloaded.tables()).hasSize(1);
        assertThat(reloaded.piiFindings()).hasSameSizeAs(profile.piiFindings());
    }

    @Test
    void differentialPrivacyProducesMonotonicQuantilesAndWinsorizesOutliers() throws Exception {
        StringBuilder csv = new StringBuilder("x,tag\n");
        for (int i = 1; i <= 500; i++) {
            double x = (i == 500) ? 999_999_999.0 : (10.0 + (i % 90));
            String tag = (i <= 3) ? "RARE_TAG_XYZ" : (i % 2 == 0 ? "A" : "B");
            csv.append(x).append(',').append(tag).append('\n');
        }
        PrivacySettings dp = PrivacySettings.withDifferentialPrivacy(2.0, 5, 5000, 99L);
        StatisticalProfile profile = new CsvProfileExtractor().profileStreams(
                Map.of("metrics.csv", new ByteArrayInputStream(csv.toString().getBytes(StandardCharsets.UTF_8))),
                null,
                dp
        );
        String json = profile.toJson();
        assertThat(json).doesNotContain("RARE_TAG_XYZ");

        TableStatProfile tp = profile.tables().getFirst();
        assertThat(tp.rowCount()).isGreaterThanOrEqualTo(0);
        ColumnStatProfile xCol = tp.columns().stream().filter(c -> c.column().equals("x")).findFirst().orElseThrow();
        assertThat(xCol.max()).isLessThan(1_000.0); // single 999M outlier never leaks
        assertThat(xCol.quantiles()).isNotEmpty();
        double prev = Double.NEGATIVE_INFINITY;
        for (ColumnRuleConfig.QuantilePoint qp : xCol.quantiles()) {
            assertThat(qp.getValue()).isGreaterThanOrEqualTo(prev);
            prev = qp.getValue();
        }
    }

    @Test
    void profileApplierIsNonDestructiveSkipsCptCyclesAndProducesValidConfig() throws Exception {
        SchemaModel schema = new DdlSchemaParser().parse(ORDERS_DDL, DialectType.POSTGRESQL);
        String csv = buildSampleCsv();
        StatisticalProfile profile = new CsvProfileExtractor().profileStreams(
                Map.of("orders.csv", new ByteArrayInputStream(csv.getBytes(StandardCharsets.UTF_8))),
                schema,
                PrivacySettings.defaults()
        );

        // Pre-populate a custom status rule that must be preserved when overwriteExisting = false
        ProjectConfig base = new ProjectConfig();
        TableConfig tc = new TableConfig();
        ColumnRuleConfig customStatus = new ColumnRuleConfig();
        customStatus.setType(GeneratorType.CONSTANT);
        customStatus.setConstantValue("CUSTOM_KEEP");
        tc.getColumns().put("status", customStatus);
        base.getTables().put("public.orders", tc);

        ProfileApplier.ApplyProfileResult kept = ProfileApplier.apply(base, schema, profile, ProfileApplier.ApplyOptions.defaults());
        TableConfig keptTc = kept.updatedConfig().findTableConfig(schema.findTable("orders").orElseThrow().id()).orElseThrow();
        assertThat(keptTc.getColumns().get("status").getConstantValue()).isEqualTo("CUSTOM_KEEP");
        // PII email bound to FAKER, not CODE_SET
        assertThat(keptTc.getColumns().get("email").getType()).isEqualTo(GeneratorType.FAKER);
        assertThat(keptTc.getColumns().get("email").getProvider()).isEqualTo("internet.emailAddress");
        // No validation ERRORs
        assertThat(kept.remainingIssues())
                .noneMatch(i -> i.severity() == ValidationIssue.Severity.ERROR);

        // Overwrite = true replaces custom status rule
        ProfileApplier.ApplyOptions overwriteOpts = new ProfileApplier.ApplyOptions(
                true, true, true, true, true, true, true, true, true, true, true, true
        );
        ProfileApplier.ApplyProfileResult overwritten = ProfileApplier.apply(base, schema, profile, overwriteOpts);
        TableConfig owTc = overwritten.updatedConfig().findTableConfig(schema.findTable("orders").orElseThrow().id()).orElseThrow();
        assertThat(owTc.getColumns().get("status").getType()).isEqualTo(GeneratorType.CODE_SET);
        assertThat(overwritten.updatedConfig().getMasking().getTables().get("public.orders"))
                .containsEntry("email", DataMasker.MaskStrategy.EMAIL);
        // Caller's original config remains untouched
        assertThat(base.getTables().get("public.orders").getColumns().get("status").getConstantValue()).isEqualTo("CUSTOM_KEEP");

        // Cyclic CPT input: A -> B and B -> A -> only first accepted
        CategoricalDepEstimate ab = new CategoricalDepEstimate(
                List.of("country"), "currency",
                Map.of("US", Map.of("USD", 50L), "GB", Map.of("GBP", 50L)), 0.9, 100
        );
        CategoricalDepEstimate ba = new CategoricalDepEstimate(
                List.of("currency"), "country",
                Map.of("USD", Map.of("US", 50L), "GBP", Map.of("GB", 50L)), 0.9, 100
        );
        StatisticalProfile cyclic = new StatisticalProfile(
                1, null, "CSV", "POSTGRESQL", PrivacySettings.defaults(),
                List.of(new TableStatProfile("public.orders", 100, 100, List.of(), List.of(), List.of(), List.of(), List.of(ab, ba), List.of())),
                List.of(), List.of()
        );
        ProfileApplier.ApplyProfileResult cycRes = ProfileApplier.apply(new ProjectConfig(), schema, cyclic, ProfileApplier.ApplyOptions.defaults());
        TableConfig cycTc = cycRes.updatedConfig().findTableConfig(schema.findTable("orders").orElseThrow().id()).orElseThrow();
        assertThat(cycTc.getCategoricalDependencies()).hasSize(1);
    }

    @Test
    void jdbcProfilerCapturesSpikyCardinalityAndSuppressesRareCategories() throws Exception {
        String url = "jdbc:h2:mem:sdg_p2_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1";
        try (Connection conn = DriverManager.getConnection(url, "sa", "");
             Statement st = conn.createStatement()) {
            st.execute("CREATE SCHEMA APP");
            st.execute("CREATE TABLE APP.CUSTOMER (ID INT PRIMARY KEY, EMAIL VARCHAR(100))");
            st.execute("""
                    CREATE TABLE APP.ITEM (
                        ID INT AUTO_INCREMENT PRIMARY KEY,
                        CUSTOMER_ID INT NOT NULL,
                        KIND VARCHAR(20),
                        PRICE DECIMAL(10,2),
                        FOREIGN KEY (CUSTOMER_ID) REFERENCES APP.CUSTOMER (ID)
                    )
                    """);
            // 40 customers: 36 have 1 item, 4 whales have 25 items -> high overdispersion (var >> mean)
            try (PreparedStatement pc = conn.prepareStatement("INSERT INTO APP.CUSTOMER VALUES (?, ?)");
                 PreparedStatement pi = conn.prepareStatement("INSERT INTO APP.ITEM (CUSTOMER_ID, KIND, PRICE) VALUES (?, ?, ?)")) {
                for (int c = 1; c <= 40; c++) {
                    pc.setInt(1, c);
                    pc.setString(2, "user" + c + "@private.example");
                    pc.addBatch();
                    int nItems = (c <= 4) ? 25 : 1;
                    for (int k = 0; k < nItems; k++) {
                        pi.setInt(1, c);
                        pi.setString(2, (c == 1 && k == 0) ? "ULTRA_RARE_ONE" : "STD");
                        pi.setBigDecimal(3, BigDecimal.valueOf(10 + k * 5));
                        pi.addBatch();
                    }
                }
                pc.executeBatch();
                pi.executeBatch();
            }

            SchemaModel schema = new JdbcSchemaIntrospector().introspect(conn, DialectType.GENERIC, List.of("APP"));
            StatisticalProfile profile = new ZeroPiiJdbcProfiler().profileSchema(conn, schema, PrivacySettings.defaults());
            String json = profile.toJson();
            assertThat(json).doesNotContain("private.example");
            assertThat(json).doesNotContain("ULTRA_RARE_ONE");

            TableStatProfile item = profile.tables().stream()
                    .filter(t -> t.table().toUpperCase(Locale.ROOT).endsWith("ITEM"))
                    .findFirst().orElseThrow();
            assertThat(item.cardinalities()).singleElement().satisfies(ce -> {
                assertThat(ce.min()).isEqualTo(1);
                assertThat(ce.max()).isEqualTo(25);
                assertThat(ce.recommendedDistribution()).isEqualTo("NEGATIVE_BINOMIAL");
                assertThat(ce.dispersion()).isNotNull().isGreaterThan(0.0);
            });
        }
    }

    @Test
    void schemaDiffDetectsConstraintsAndAutoHealCleansDraftSafely() {
        String v1 = """
                CREATE TABLE orgs (id INT PRIMARY KEY);
                CREATE TABLE legacy_tbl (id INT PRIMARY KEY);
                CREATE TABLE items (
                    id INT PRIMARY KEY,
                    org_id INT REFERENCES orgs(id),
                    code VARCHAR(20),
                    note VARCHAR(50) NULL,
                    price DECIMAL(10,2),
                    old_col INT,
                    CONSTRAINT ck_price CHECK (price > 0)
                );
                """;
        String v2 = """
                CREATE TABLE orgs (id INT PRIMARY KEY);
                CREATE TABLE items (
                    id INT,
                    code VARCHAR(20),
                    org_id INT,
                    note VARCHAR(50) NOT NULL,
                    price VARCHAR(20),
                    PRIMARY KEY (id, code),
                    CONSTRAINT uq_code UNIQUE (code)
                );
                """;
        DdlSchemaParser parser = new DdlSchemaParser();
        SchemaModel s1 = parser.parse(v1, DialectType.POSTGRESQL);
        SchemaModel s2 = parser.parse(v2, DialectType.POSTGRESQL);

        SchemaDiff diff = SchemaDiff.compare(s1, s2);
        assertThat(diff.hasBreakingChanges()).isTrue();
        assertThat(diff.constraintChanges()).extracting(SchemaDiff.ConstraintChange::kind)
                .contains("PK_CHANGED", "FK_REMOVED", "UNIQUE_ADDED", "CHECK_REMOVED");

        ProjectConfig draft = new ProjectConfig();
        draft.getTables().put("public.legacy_tbl", new TableConfig());
        TableConfig itemsTc = new TableConfig();
        ColumnRuleConfig oldRule = new ColumnRuleConfig();
        oldRule.setType(GeneratorType.RANGE);
        oldRule.setMin(BigDecimal.ONE);
        oldRule.setMax(BigDecimal.TEN);
        itemsTc.getColumns().put("old_col", oldRule);
        ColumnRuleConfig noteRule = new ColumnRuleConfig();
        noteRule.setType(GeneratorType.STRING);
        noteRule.setNullRate(0.4);
        itemsTc.getColumns().put("note", noteRule);
        ColumnRuleConfig priceRule = new ColumnRuleConfig();
        priceRule.setType(GeneratorType.RANGE);
        priceRule.setMin(BigDecimal.ONE);
        priceRule.setMax(BigDecimal.valueOf(100));
        itemsTc.getColumns().put("price", priceRule);
        ColumnRuleConfig codeRule = new ColumnRuleConfig();
        codeRule.setType(GeneratorType.PATTERN);
        codeRule.setMask("CD-###");
        itemsTc.getColumns().put("code", codeRule);

        NullGroupConfig ng = new NullGroupConfig();
        ng.setName("g1");
        ng.setColumns(List.of("note", "old_col"));
        itemsTc.setNullGroups(List.of(ng));

        LinkedColumnsConfig lc = new LinkedColumnsConfig();
        lc.setName("corr1");
        lc.setColumns(List.of("price", "old_col"));
        lc.setCorrelations(List.of(new LinkedColumnsConfig.CorrelationPair("price", "old_col", 0.5)));
        itemsTc.setLinkedColumns(List.of(lc));
        draft.getTables().put("public.items", itemsTc);

        List<SchemaDriftAnalyzer.ImpactedRule> impacts = SchemaDriftAnalyzer.analyzeImpact(s2, diff, draft);
        assertThat(impacts).extracting(SchemaDriftAnalyzer.ImpactedRule::ruleKind)
                .contains("TABLE", "COLUMN_RULE", "NULL_GROUP", "LINKED_COLUMNS");

        SchemaDriftAnalyzer.HealResult healed = SchemaDriftAnalyzer.autoHeal(s2, draft);
        assertThat(healed.actionsTaken()).isNotEmpty();
        assertThat(healed.healedConfig().getTables()).doesNotContainKey("public.legacy_tbl");
        TableConfig hItems = healed.healedConfig().getTables().get("public.items");
        assertThat(hItems.getColumns()).doesNotContainKeys("old_col", "price");
        assertThat(hItems.getColumns().get("note").getNullRate()).isEqualTo(0.0);
        assertThat(hItems.getColumns().get("code").getMask()).isEqualTo("CD-###");
        assertThat(hItems.getNullGroups()).isEmpty();
        assertThat(hItems.getLinkedColumns()).isEmpty();

        // Original draft must remain unmutated
        assertThat(draft.getTables()).containsKey("public.legacy_tbl");
        assertThat(draft.getTables().get("public.items").getColumns()).containsKey("old_col");
    }

    @Test
    void piiChecksumValidatorsRejectCorruptedDigits() {
        assertThat(PiiClassifier.isValidLuhnCard("4111-1111-1111-1111")).isTrue();
        assertThat(PiiClassifier.isValidLuhnCard("4111-1111-1111-1112")).isFalse();
        assertThat(PiiClassifier.isValidIban("DE89 3704 0044 0532 0130 00")).isTrue();
        assertThat(PiiClassifier.isValidIban("DE89 3704 0044 0532 0130 01")).isFalse();
    }
}
