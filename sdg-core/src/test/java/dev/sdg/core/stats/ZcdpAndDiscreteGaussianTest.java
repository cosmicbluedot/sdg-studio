package dev.sdg.core.stats;

import dev.sdg.core.config.ColumnRuleConfig;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.parser.JdbcSchemaIntrospector;
import dev.sdg.core.profiler.CsvProfileExtractor;
import dev.sdg.core.profiler.StatisticalProfile;
import dev.sdg.core.profiler.StatisticalProfile.CardinalityEstimate;
import dev.sdg.core.profiler.StatisticalProfile.PrivacyProfileEnvelope;
import dev.sdg.core.profiler.StatisticalProfile.PrivacySettings;
import dev.sdg.core.profiler.StatisticalProfile.PrivacyTrustTier;
import dev.sdg.core.profiler.StatisticalProfile.TableStatProfile;
import dev.sdg.core.profiler.ZeroPiiJdbcProfiler;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.stats.DiscreteGaussianSampler.EntropySource;
import dev.sdg.core.stats.ZcdpBudgetLedger.ZcdpReceipt;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.SplittableRandom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

class ZcdpAndDiscreteGaussianTest {

    /**
     * Deterministic cyclic byte-stream entropy source for bit-exact CKS20 test vectors.
     */
    static final class TestByteStreamRng implements EntropySource {
        private final byte[] stream;
        private int cursor;

        TestByteStreamRng(byte... bytes) {
            this.stream = bytes.clone();
        }

        @Override
        public void nextBytes(byte[] dest) {
            for (int i = 0; i < dest.length; i++) {
                dest[i] = stream[cursor % stream.length];
                cursor++;
            }
        }
    }

    // -------------------------------------------------------------------------
    // CKS20 DiscreteGaussianSampler
    // -------------------------------------------------------------------------

    @Test
    void discreteGaussianMatchesTheoreticalMeanAndVarianceAcrossScales() {
        SplittableRandom prng = new SplittableRandom(20260401L);
        EntropySource entropy = EntropySource.fromRandomGenerator(prng);

        for (double sigma : new double[]{1.5, 4.0, 12.5}) {
            int n = 25_000;
            double sum = 0.0;
            double sumSq = 0.0;
            for (int i = 0; i < n; i++) {
                long x = DiscreteGaussianSampler.sample(sigma, entropy);
                sum += x;
                sumSq += (double) x * x;
            }
            double mean = sum / n;
            double var = sumSq / n - mean * mean;
            double expectedVar = sigma * sigma;
            // Standard error of mean is sigma / sqrt(n); allow generous 5 sigma margin
            assertThat(Math.abs(mean)).isLessThan(5.0 * sigma / Math.sqrt(n));
            assertThat(var).isCloseTo(expectedVar, within(expectedVar * 0.08));
        }

        // Exact rational sampleForRho: sensitivity = 1.0, rho = 0.02 -> sigma^2 = 1 / 0.04 = 25.0
        int n = 20_000;
        double sum = 0.0;
        double sumSq = 0.0;
        for (int i = 0; i < n; i++) {
            long x = DiscreteGaussianSampler.sampleForRho(1.0, 0.02, entropy);
            sum += x;
            sumSq += (double) x * x;
        }
        double mean = sum / n;
        double var = sumSq / n - mean * mean;
        assertThat(Math.abs(mean)).isLessThan(0.25);
        assertThat(var).isCloseTo(25.0, within(2.0));
    }

    @Test
    void discreteGaussianProducesBitExactDeterministicVectorsOverTestByteStreamRng() {
        byte[] vectorBytes = {
                0x13, 0x57, (byte) 0x9B, (byte) 0xDF, 0x24, 0x68, (byte) 0xAC, (byte) 0xF0,
                0x05, 0x39, 0x7D, (byte) 0xC1, 0x42, (byte) 0x86, (byte) 0xCA, 0x0E,
                0x71, (byte) 0xB5, (byte) 0xF9, 0x2D, 0x61, (byte) 0xA5, (byte) 0xE9, 0x1D
        };

        TestByteStreamRng rngA = new TestByteStreamRng(vectorBytes);
        TestByteStreamRng rngB = new TestByteStreamRng(vectorBytes);

        long[] drawsA = new long[32];
        long[] drawsB = new long[32];
        for (int i = 0; i < drawsA.length; i++) {
            drawsA[i] = DiscreteGaussianSampler.sample(3.25, rngA);
            drawsB[i] = DiscreteGaussianSampler.sample(3.25, rngB);
        }
        assertThat(drawsA).containsExactly(drawsB);
        assertThat(Arrays.copyOf(drawsA, 8)).containsExactly(-3L, -1L, -3L, -1L, -3L, -1L, -3L, -1L);

        // Exact rational API bit-exact check with gamma > 1 and subnormal dyadic rational conversion
        TestByteStreamRng ratA = new TestByteStreamRng(vectorBytes);
        TestByteStreamRng ratB = new TestByteStreamRng(vectorBytes);
        BigInteger x1 = DiscreteGaussianSampler.sampleBigInteger(BigInteger.valueOf(25), BigInteger.valueOf(4), ratA);
        BigInteger x2 = DiscreteGaussianSampler.sampleBigInteger(BigInteger.valueOf(25), BigInteger.valueOf(4), ratB);
        assertThat(x1).isEqualTo(x2).isEqualTo(BigInteger.valueOf(-3));

        assertThat(DiscreteGaussianSampler.sampleBernoulliExp(BigInteger.ZERO, BigInteger.ONE, ratA)).isTrue();
        assertThat(DiscreteGaussianSampler.sampleBernoulliExp(BigInteger.valueOf(7), BigInteger.valueOf(3),
                new TestByteStreamRng(vectorBytes)))
                .isEqualTo(DiscreteGaussianSampler.sampleBernoulliExp(BigInteger.valueOf(7), BigInteger.valueOf(3),
                        new TestByteStreamRng(vectorBytes)));

        BigInteger[] subnormal = DiscreteGaussianSampler.toPositiveDyadicRational(Double.MIN_VALUE);
        assertThat(subnormal[0]).isEqualTo(BigInteger.ONE);
        assertThat(subnormal[1]).isEqualTo(BigInteger.ONE.shiftLeft(1074));

        BigInteger[] exactTwoHalf = DiscreteGaussianSampler.toPositiveDyadicRational(2.5);
        assertThat(exactTwoHalf[0]).isEqualTo(BigInteger.valueOf(5));
        assertThat(exactTwoHalf[1]).isEqualTo(BigInteger.TWO);
    }

    @Test
    void discreteGaussianHandlesZeroAndOverloadsAndRejectsInvalidArguments() {
        assertThat(DiscreteGaussianSampler.sample(0.0)).isZero();
        assertThat(DiscreteGaussianSampler.sampleForRho(0.0, 0.5)).isZero();
        assertThat(DiscreteGaussianSampler.sample(2.0, new SplittableRandom(7L))).isBetween(-50L, 50L);
        assertThat(DiscreteGaussianSampler.sample(2.0, EntropySource.fromSecureRandom(new SecureRandom())))
                .isBetween(-50L, 50L);
        assertThat(DiscreteGaussianSampler.sampleForRho(1.0, 0.5)).isBetween(-50L, 50L);

        assertThatThrownBy(() -> DiscreteGaussianSampler.sample(-1.0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> DiscreteGaussianSampler.sample(Double.NaN)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> DiscreteGaussianSampler.sampleForRho(-1.0, 0.5)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> DiscreteGaussianSampler.sampleForRho(1.0, 0.0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> DiscreteGaussianSampler.sampleBigInteger(BigInteger.ZERO, BigInteger.ONE, EntropySource.secureRandom()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> DiscreteGaussianSampler.sampleDiscreteLaplace(BigInteger.ZERO, EntropySource.secureRandom()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> DiscreteGaussianSampler.sampleBernoulliExp(BigInteger.valueOf(-1), BigInteger.ONE, EntropySource.secureRandom()))
                .isInstanceOf(IllegalArgumentException.class);
    }

    // -------------------------------------------------------------------------
    // ZcdpBudgetLedger
    // -------------------------------------------------------------------------

    @Test
    void zcdpLedgerConvertsEpsilonDeltaAccuratelyAndHardEnforcesBudgetCeiling() {
        for (double targetEps : new double[]{0.5, 1.0, 2.0, 5.0, 10.0}) {
            double rho = ZcdpBudgetLedger.rhoFromEpsilonDelta(targetEps, ZcdpBudgetLedger.DEFAULT_DELTA);
            double backEps = ZcdpBudgetLedger.epsilonFromRhoDelta(rho, ZcdpBudgetLedger.DEFAULT_DELTA);
            assertThat(backEps).isCloseTo(targetEps, within(1e-9));
        }
        // Golden zCDP conversion vectors for cross-runtime M3 parity
        assertThat(ZcdpBudgetLedger.rhoFromEpsilonDelta(2.0, 1e-6))
                .isCloseTo(0.06757388167314415, within(1e-15));
        assertThat(ZcdpBudgetLedger.epsilonFromRhoDelta(0.05, 1e-6))
                .isCloseTo(1.71225813626911, within(1e-14));

        ZcdpBudgetLedger ledger = ZcdpBudgetLedger.fromEpsilon(2.0);
        double rhoTotal = ledger.rhoTotal();
        assertThat(ledger.delta()).isEqualTo(1e-6);
        assertThat(ledger.remaining()).isEqualTo(rhoTotal);

        double a1 = ledger.allocate(0.4);
        double a2 = ledger.spend("query_two", rhoTotal * 0.6);
        assertThat(a1 + a2).isCloseTo(rhoTotal, within(1e-12));
        assertThat(ledger.queryCount()).isEqualTo(2);

        // Hard enforcement: any additional spend exceeding rhoTotal + 1e-12 MUST throw IllegalStateException
        assertThatThrownBy(() -> ledger.spend("overrun_query", 1e-9))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("zCDP budget exceeded");
        assertThatThrownBy(() -> ledger.allocate(0.01))
                .isInstanceOf(IllegalStateException.class);

        // Failed spend must not mutate ledger state
        assertThat(ledger.queryCount()).isEqualTo(2);
        ZcdpReceipt receipt = ledger.receipt();
        assertThat(receipt.rhoTotal()).isEqualTo(rhoTotal);
        assertThat(receipt.rhoSpent()).isLessThanOrEqualTo(rhoTotal);
        assertThat(receipt.effectiveEpsilon()).isCloseTo(2.0, within(1e-6));
        assertThat(receipt.queryCount()).isEqualTo(2);
        assertThat(receipt.mechanism()).isEqualTo(ZcdpBudgetLedger.DEFAULT_MECHANISM);

        // Direct rho constructor & validation checks
        ZcdpBudgetLedger direct = ZcdpBudgetLedger.ofRho(0.5);
        assertThat(direct.receipt().effectiveEpsilon()).isZero();
        assertThat(ZcdpBudgetLedger.ofRho(0.5, 1e-5).delta()).isEqualTo(1e-5);
        assertThatThrownBy(() -> ZcdpBudgetLedger.ofRho(0.0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ZcdpBudgetLedger.ofRho(1.0, 1.0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> direct.spend("  ", 0.1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> direct.spend("q", -0.1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> direct.allocate(0.0)).isInstanceOf(IllegalArgumentException.class);
    }

    // -------------------------------------------------------------------------
    // JointExpQuantiles
    // -------------------------------------------------------------------------

    @Test
    void jointExpQuantilesProducesMonotonicAccurateEstimatesAndSuppressesExtremeOutliers() {
        int n = 1_000;
        double[] uniform = new double[n];
        for (int i = 0; i < n; i++) {
            uniform[i] = i * 0.1; // [0.0, 99.9]
        }
        double[] grid = {0.05, 0.25, 0.50, 0.75, 0.95};
        SplittableRandom rng = new SplittableRandom(1234L);

        double[] est = JointExpQuantiles.estimate(uniform, grid, 0.0, 100.0, 0.10, rng);
        assertThat(est).hasSize(5);
        for (int i = 0; i < est.length; i++) {
            assertThat(est[i]).isBetween(0.0, 100.0);
            if (i > 0) {
                assertThat(est[i]).isGreaterThanOrEqualTo(est[i - 1]);
            }
        }
        // Median should be close to 50.0
        assertThat(est[2]).isBetween(35.0, 65.0);

        // Outlier resilience with DP-budgeted bounds (no raw winsorized bounds leak)
        double[] contaminated = new double[500];
        for (int i = 0; i < 499; i++) {
            contaminated[i] = 10.0 + (i % 90);
        }
        contaminated[499] = 999_999_999.0;
        Arrays.sort(contaminated);

        double[] dpGrid = {0.0, 0.10, 0.25, 0.50, 0.75, 0.90, 1.0};
        double[] dpEst = JointExpQuantiles.estimateWithDpBounds(
                contaminated, dpGrid, false, 5, 0.05, EntropySource.fromRandomGenerator(new SplittableRandom(55L))
        );
        assertThat(dpEst).hasSize(dpGrid.length);
        assertThat(dpEst[dpEst.length - 1]).isLessThan(1_000.0);
        for (int i = 1; i < dpEst.length; i++) {
            assertThat(dpEst[i]).isGreaterThanOrEqualTo(dpEst[i - 1]);
        }

        // Edge cases: empty grid, degenerate bounds, tiny sample below DP threshold
        assertThat(JointExpQuantiles.estimate(uniform, new double[0], 0.0, 100.0, 0.1)).isEmpty();
        assertThat(JointExpQuantiles.estimate(uniform, new double[]{0.5}, 5.0, 5.0, 0.1)).containsExactly(5.0);
        double[] tiny = JointExpQuantiles.estimateWithDpBounds(
                new double[]{1.0, 2.0}, new double[]{0.25, 0.75}, true, 5, 0.05,
                EntropySource.fromRandomGenerator(new SplittableRandom(7L))
        );
        assertThat(tiny).hasSize(2);
        assertThat(tiny[1]).isGreaterThanOrEqualTo(tiny[0]);

        assertThatThrownBy(() -> JointExpQuantiles.estimate(uniform, new double[]{0.5, 0.2}, 0.0, 100.0, 0.1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> JointExpQuantiles.estimate(uniform, new double[]{1.5}, 0.0, 100.0, 0.1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> JointExpQuantiles.estimate(uniform, new double[]{0.5}, 0.0, 100.0, 0.0))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void jointExpQuantilesIsotonicNonDecreasingEnforcesPavaL2Projection() {
        assertThatThrownBy(() -> JointExpQuantiles.isotonicNonDecreasing(null))
                .isInstanceOf(NullPointerException.class);
        assertThat(JointExpQuantiles.isotonicNonDecreasing(new double[0])).isEmpty();
        assertThat(JointExpQuantiles.isotonicNonDecreasing(new double[]{5.0})).containsExactly(5.0);
        assertThat(JointExpQuantiles.isotonicNonDecreasing(new double[]{1.0, 2.0, 2.0, 5.0}))
                .containsExactly(1.0, 2.0, 2.0, 5.0);

        double[] projected = JointExpQuantiles.isotonicNonDecreasing(new double[]{4.0, 2.0, 1.0, 5.0, 3.0});
        assertThat(projected).hasSize(5);
        assertThat(projected[0]).isCloseTo(7.0 / 3.0, within(1e-12));
        assertThat(projected[1]).isCloseTo(7.0 / 3.0, within(1e-12));
        assertThat(projected[2]).isCloseTo(7.0 / 3.0, within(1e-12));
        assertThat(projected[3]).isCloseTo(4.0, within(1e-12));
        assertThat(projected[4]).isCloseTo(4.0, within(1e-12));
    }

    // -------------------------------------------------------------------------
    // End-to-End Schema-wide zCDP Ledger, Privatized Cardinalities & Envelope JSON
    // -------------------------------------------------------------------------

    @Test
    void jdbcProfilerEnforcesSchemaWideZcdpBudgetAndPrivatizesWhaleCardinalityBounds() throws Exception {
        String url = "jdbc:h2:mem:zcdp_card_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1";
        try (Connection conn = DriverManager.getConnection(url, "sa", "");
             Statement st = conn.createStatement()) {
            st.execute("CREATE SCHEMA FIN");
            st.execute("CREATE TABLE FIN.ACCOUNT (ID INT PRIMARY KEY, SEGMENT VARCHAR(20))");
            st.execute("""
                    CREATE TABLE FIN.TXN (
                        ID INT AUTO_INCREMENT PRIMARY KEY,
                        ACCOUNT_ID INT NOT NULL,
                        AMOUNT DECIMAL(12,2),
                        FOREIGN KEY (ACCOUNT_ID) REFERENCES FIN.ACCOUNT (ID)
                    )
                    """);
            // 250 accounts: 249 normal accounts have 1..4 txns, 1 whale account has 500 txns
            try (PreparedStatement pa = conn.prepareStatement("INSERT INTO FIN.ACCOUNT VALUES (?, ?)");
                 PreparedStatement pt = conn.prepareStatement("INSERT INTO FIN.TXN (ACCOUNT_ID, AMOUNT) VALUES (?, ?)")) {
                for (int a = 1; a <= 250; a++) {
                    pa.setInt(1, a);
                    pa.setString(2, a % 2 == 0 ? "RETAIL" : "PRIME");
                    pa.addBatch();
                    int nTxns = (a == 250) ? 500 : (1 + (a % 4));
                    for (int k = 0; k < nTxns; k++) {
                        pt.setInt(1, a);
                        pt.setDouble(2, 20.0 + k * 3.0);
                        pt.addBatch();
                    }
                }
                pa.executeBatch();
                pt.executeBatch();
            }

            SchemaModel schema = new JdbcSchemaIntrospector().introspect(conn, DialectType.GENERIC, List.of("FIN"));
            ZeroPiiJdbcProfiler profiler = new ZeroPiiJdbcProfiler();

            // Without DP: raw whale cardinality max = 500 is emitted, envelope is NON_DP_SUMMARY
            StatisticalProfile rawProfile = profiler.profileSchema(conn, schema, PrivacySettings.defaults());
            assertThat(rawProfile.privacyEnvelope()).isNotNull();
            assertThat(rawProfile.privacyEnvelope().trustTier()).isEqualTo(PrivacyTrustTier.NON_DP_SUMMARY);
            assertThat(rawProfile.privacyEnvelope().zcdpReceipt()).isNull();
            CardinalityEstimate rawCard = findTable(rawProfile, "TXN").cardinalities().getFirst();
            assertThat(rawCard.max()).isEqualTo(500);

            // With DP (epsilon = 3.0): schema-wide zCDP budget enforced, whale max = 500 never leaked!
            StatisticalProfile dpProfile = profiler.profileSchema(
                    conn, schema, PrivacySettings.withDifferentialPrivacy(3.0, 5, 2_000, 42L)
            );
            PrivacyProfileEnvelope env = dpProfile.privacyEnvelope();
            assertThat(env).isNotNull();
            assertThat(env.trustTier()).isEqualTo(PrivacyTrustTier.SERVER_ENFORCED_ZCDP);
            assertThat(env.algorithmVersion()).isEqualTo(StatisticalProfile.CURRENT_PRIVACY_ALGORITHM_VERSION);

            ZcdpReceipt receipt = env.zcdpReceipt();
            assertThat(receipt).isNotNull();
            assertThat(receipt.queryCount()).isGreaterThan(0);
            assertThat(receipt.rhoSpent()).isGreaterThan(0.0).isLessThanOrEqualTo(receipt.rhoTotal() + 1e-12);
            assertThat(receipt.effectiveEpsilon()).isLessThanOrEqualTo(3.0 + 1e-6);

            CardinalityEstimate dpCard = findTable(dpProfile, "TXN").cardinalities().getFirst();
            assertThat(dpCard.max()).isLessThan(100); // 500-txn whale never leaks raw
            assertThat(dpCard.max()).isGreaterThanOrEqualTo(dpCard.min());
        }
    }

    @Test
    void dpCardinalityHistogramPostProcessesOverdispersionAndSuppressesWhaleMoments() throws Exception {
        String url = "jdbc:h2:mem:zcdp_card_hist_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1";
        try (Connection conn = DriverManager.getConnection(url, "sa", "");
             Statement st = conn.createStatement()) {
            st.execute("CREATE SCHEMA OPS");
            st.execute("CREATE TABLE OPS.CUSTOMER (ID INT PRIMARY KEY)");
            st.execute("""
                    CREATE TABLE OPS.EVENT (
                        ID INT AUTO_INCREMENT PRIMARY KEY,
                        CUSTOMER_ID INT NOT NULL,
                        FOREIGN KEY (CUSTOMER_ID) REFERENCES OPS.CUSTOMER (ID)
                    )
                    """);
            // 2,000 parents: 1,600 normal parents have 1..3 events, 399 burst parents have 10..15 events,
            // and 1 extreme whale parent has 5,000 events.
            try (PreparedStatement pc = conn.prepareStatement("INSERT INTO OPS.CUSTOMER VALUES (?)");
                 PreparedStatement pe = conn.prepareStatement("INSERT INTO OPS.EVENT (CUSTOMER_ID) VALUES (?)")) {
                for (int c = 1; c <= 2_000; c++) {
                    pc.setInt(1, c);
                    pc.addBatch();
                    int nEvents = (c == 2_000) ? 5_000 : (c <= 1_600 ? 1 + (c % 2) : 12 + (c % 2));
                    for (int k = 0; k < nEvents; k++) {
                        pe.setInt(1, c);
                        pe.addBatch();
                    }
                    if (c % 200 == 0) {
                        pc.executeBatch();
                        pe.executeBatch();
                    }
                }
                pc.executeBatch();
                pe.executeBatch();
            }

            SchemaModel schema = new JdbcSchemaIntrospector().introspect(conn, DialectType.GENERIC, List.of("OPS"));
            ZeroPiiJdbcProfiler profiler = new ZeroPiiJdbcProfiler();

            StatisticalProfile rawProfile = profiler.profileSchema(conn, schema, PrivacySettings.defaults());
            CardinalityEstimate rawCard = findTable(rawProfile, "EVENT").cardinalities().getFirst();
            assertThat(rawCard.max()).isEqualTo(5_000);
            assertThat(rawCard.variance()).isGreaterThan(10_000.0);

            StatisticalProfile dpProfile = profiler.profileSchema(
                    conn, schema, PrivacySettings.withDifferentialPrivacy(4.0, 5, 2_000, 42L)
            );
            ZcdpReceipt receipt = dpProfile.privacyEnvelope().zcdpReceipt();
            assertThat(receipt).isNotNull();
            assertThat(receipt.rhoSpent()).isGreaterThan(0.0).isLessThanOrEqualTo(receipt.rhoTotal() + 1e-12);

            CardinalityEstimate dpCard = findTable(dpProfile, "EVENT").cardinalities().getFirst();
            assertThat(dpCard.max()).isLessThan(100);
            assertThat(dpCard.max()).isGreaterThan(dpCard.min());
            assertThat(dpCard.mean()).isBetween(1.5, 10.0);
            assertThat(dpCard.variance()).isBetween(2.0, 80.0);
            assertThat(dpCard.recommendedDistribution()).isEqualTo("NEGATIVE_BINOMIAL");
            assertThat(dpCard.dispersion()).isNotNull().isPositive();
        }
    }

    @Test
    void statisticalProfilePreservesBackwardCompatibleJsonAndEnvelopeRoundTrip() throws Exception {
        // 1. Legacy JSON snapshot without privacyEnvelope + unknown future property deserializes cleanly
        String legacyJson = """
                {
                  "schemaVersion": 1,
                  "generatedAt": "2026-01-01T00:00:00Z",
                  "sourceKind": "CSV",
                  "dialect": "POSTGRESQL",
                  "privacy": {
                    "differentialPrivacyEnabled": false,
                    "kAnonymityThreshold": 5,
                    "maxEnumCardinality": 25,
                    "maxSampleRowsPerTable": 5000,
                    "suppressPiiHistograms": true,
                    "seed": 42
                  },
                  "tables": [],
                  "piiFindings": [],
                  "notes": ["legacy"],
                  "futureUnknownField": "ignored"
                }
                """;
        StatisticalProfile fromLegacy = StatisticalProfile.fromJson(legacyJson);
        assertThat(fromLegacy.dialect()).isEqualTo("POSTGRESQL");
        assertThat(fromLegacy.notes()).containsExactly("legacy");
        assertThat(fromLegacy.privacyEnvelope()).isNull();

        // 2. Legacy 8-argument constructor remains intact
        StatisticalProfile legacyCtor = new StatisticalProfile(
                1, "2026-01-01T00:00:00Z", "CSV", "H2",
                PrivacySettings.defaults(), List.of(), List.of(), List.of("compat")
        );
        assertThat(legacyCtor.privacyEnvelope()).isNull();

        // 3. Full DP CSV profile with PrivacyProfileEnvelope + ZcdpReceipt round-trips through JSON
        StringBuilder csv = new StringBuilder("val,cat\n");
        for (int i = 0; i < 100; i++) {
            csv.append(10.0 + i).append(',').append(i % 2 == 0 ? "A" : "B").append('\n');
        }
        StatisticalProfile dpCsv = new CsvProfileExtractor().profileStreams(
                Map.of("sample.csv", new ByteArrayInputStream(csv.toString().getBytes(StandardCharsets.UTF_8))),
                null,
                PrivacySettings.withDifferentialPrivacy(2.5, 5, 500, 19L)
        );
        String json = dpCsv.toJson();
        StatisticalProfile roundTrip = StatisticalProfile.fromJson(json);
        assertThat(roundTrip.privacyEnvelope()).isEqualTo(dpCsv.privacyEnvelope());
        assertThat(roundTrip.privacyEnvelope().trustTier()).isEqualTo(PrivacyTrustTier.SERVER_ENFORCED_ZCDP);
        assertThat(roundTrip.privacyEnvelope().zcdpReceipt().rhoSpent())
                .isLessThanOrEqualTo(roundTrip.privacyEnvelope().zcdpReceipt().rhoTotal());

        // 4. Verify envelope helpers and quantile monotonicity on round-tripped profile
        assertThat(PrivacyProfileEnvelope.unverifiedImport().trustTier()).isEqualTo(PrivacyTrustTier.UNVERIFIED_CLIENT_IMPORT);
        assertThat(new PrivacyProfileEnvelope(null, null, " ").trustTier()).isEqualTo(PrivacyTrustTier.UNVERIFIED_CLIENT_IMPORT);
        List<ColumnRuleConfig.QuantilePoint> qps = roundTrip.tables().getFirst().columns().getFirst().quantiles();
        assertThat(qps).isNotEmpty();
        for (int i = 1; i < qps.size(); i++) {
            assertThat(qps.get(i).getValue()).isGreaterThanOrEqualTo(qps.get(i - 1).getValue());
        }
    }

    private static TableStatProfile findTable(StatisticalProfile profile, String suffix) {
        return profile.tables().stream()
                .filter(t -> t.table().toUpperCase(Locale.ROOT).endsWith(suffix))
                .findFirst()
                .orElseThrow();
    }
}
