package dev.sdg.core.profiler;

import dev.sdg.core.config.*;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.parser.DdlSchemaParser;
import dev.sdg.core.profiler.StatisticalProfile.*;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.schema.TableId;
import dev.sdg.core.stats.DiscreteGaussianSampler.EntropySource;
import dev.sdg.core.stats.ZcdpBudgetLedger;
import org.junit.jupiter.api.Test;

import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies Student-t tail degrees-of-freedom estimation (DP and non-DP) in
 * {@link TailDependenceEstimator} and {@link ProfileApplier} / {@link ProfileMultivariateApplier}.
 */
class StudentTTailAndProfileApplierTest {

    private final DdlSchemaParser ddlParser = new DdlSchemaParser();

    @Test
    void estimatesStudentTTailNuForHeavyTailsAndRejectsGaussianBaseline() {
        int n = 1000;
        double r = 0.35;
        double nu = 3.0;
        Random rng = new Random(99L);

        double[] xsHeavy = new double[n];
        double[] ysHeavy = new double[n];
        double[] xsGauss = new double[n];
        double[] ysGauss = new double[n];

        for (int i = 0; i < n; i++) {
            double z1 = rng.nextGaussian();
            double z2 = r * z1 + Math.sqrt(1.0 - r * r) * rng.nextGaussian();
            xsGauss[i] = z1;
            ysGauss[i] = z2;

            double chi2 = 0.0;
            for (int k = 0; k < 3; k++) {
                double g = rng.nextGaussian();
                chi2 += g * g;
            }
            double scale = Math.sqrt(nu / Math.max(0.05, chi2));
            xsHeavy[i] = z1 * scale;
            ysHeavy[i] = z2 * scale;
        }

        Double heavyNu = TailDependenceEstimator.estimateTailDegreesOfFreedom(
                xsHeavy, ysHeavy, n, r, false, null, 0.0, "heavy",
                EntropySource.fromRandomGenerator(new Random(1L)));
        assertThat(heavyNu).isNotNull().isBetween(3.0, 30.0);

        Double gaussNu = TailDependenceEstimator.estimateTailDegreesOfFreedom(
                xsGauss, ysGauss, n, r, false, null, 0.0, "gauss",
                EntropySource.fromRandomGenerator(new Random(2L)));
        assertThat(gaussNu).isNull();

        // DP mode draws CKS20 noise strictly from tailRho sub-budget
        ZcdpBudgetLedger ledger = ZcdpBudgetLedger.ofRho(1.0);
        Double dpHeavyNu = TailDependenceEstimator.estimateTailDegreesOfFreedom(
                xsHeavy, ysHeavy, n, r, true, ledger, 0.05, "dp_heavy",
                EntropySource.fromRandomGenerator(new Random(3L)));
        assertThat(ledger.rhoSpent()).isLessThanOrEqualTo(0.05 + 1e-9);
        if (dpHeavyNu != null) {
            assertThat(dpHeavyNu).isBetween(3.0, 30.0);
        }
    }

    @Test
    void profileApplierPropagatesTailDegreesOfFreedomToLinkedColumns() {
        String ddl = """
                CREATE TABLE claims (
                    id INT PRIMARY KEY,
                    severity DOUBLE PRECISION NOT NULL,
                    reserve DOUBLE PRECISION NOT NULL
                );
                """;
        SchemaModel schema = ddlParser.parse(ddl, DialectType.POSTGRESQL);

        CorrelationEstimate corr = new CorrelationEstimate("severity", "reserve", 0.62, 500, false, 4.5);
        TableStatProfile tp = new TableStatProfile(
                "claims", 500L, 500L, List.of(), List.of(corr), List.of(), List.of(), List.of(), List.of());
        StatisticalProfile profile = new StatisticalProfile(
                StatisticalProfile.CURRENT_SCHEMA_VERSION, "2026-01-01T00:00:00Z", "CSV", "POSTGRESQL",
                PrivacySettings.defaults(), List.of(tp), List.of(), List.of());

        ProfileApplier.ApplyProfileResult result = ProfileApplier.apply(
                new ProjectConfig(), schema, profile, ProfileApplier.ApplyOptions.defaults());
        TableId claimsId = schema.findTable("claims").orElseThrow().id();
        LinkedColumnsConfig linked = result.updatedConfig()
                .findTableConfig(claimsId).orElseThrow()
                .getLinkedColumns().getFirst();
        assertThat(linked.getTailDegreesOfFreedom()).isEqualTo(4.5);
        assertThat(result.remainingIssues()).isEmpty();
    }
}
