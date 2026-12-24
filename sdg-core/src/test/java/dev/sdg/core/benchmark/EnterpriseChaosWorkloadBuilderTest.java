package dev.sdg.core.benchmark;

import dev.sdg.core.config.ProjectConfigLoader;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.generator.ExistingKeyProvider;
import dev.sdg.core.generator.QualityReport;
import dev.sdg.core.generator.RowSink;
import dev.sdg.core.generator.SyntheticDataGenerator;
import dev.sdg.core.planner.DependencyPlanner;
import dev.sdg.core.planner.GenerationPlan;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Verifies the reproducible Enterprise Chaos workload generator across rule coverage,
 * multi-schema topology, multi-dialect validation, deterministic reproducibility, and invariants.
 */
class EnterpriseChaosWorkloadBuilderTest {

    @Test
    void buildsExactTableCountWithRemainderSatellitesAndZeroValidationErrors() {
        var opts = new EnterpriseChaosSpec.Options(33, 2, 1_500L, DialectType.POSTGRESQL, 20260401L, true);
        EnterpriseChaosSpec.Workload workload = EnterpriseChaosWorkloadBuilder.build(opts);

        assertThat(workload.schema().tableCount()).isEqualTo(33);
        assertThat(workload.podCount()).isEqualTo(2);
        assertThat(workload.ruledPodCount()).isEqualTo(2);
        assertThat(workload.totalRuleCount()).isGreaterThanOrEqualTo(40);
        assertThat(workload.invariantCount()).isEqualTo(14);
        assertThat(workload.ruleCountsByType()).containsKeys(
                "parentCardinalityRules", "lifecycleChain", "stateMachine", "siblingSplits",
                "exclusiveGroups", "logicalUniqueKeys", "nonOverlappingRanges", "scopedForeignKeys",
                "filteredForeignKeys", "polymorphicForeignKeys", "selfRefHierarchy", "rollups",
                "scd2", "linkedColumns", "nullGroups", "timeSeriesDrifts",
                "categoricalDependencies", "correlatedGroups", "rowInvariants", "cyclicTableTriads"
        );

        List<String> issues = new ProjectConfigLoader().validate(workload.schema(), workload.config());
        assertThat(issues).isEmpty();

        GenerationPlan plan = new DependencyPlanner().plan(workload.schema(), workload.config());
        assertThat(plan.insertOrder()).hasSize(33);
        assertThat(plan.deferredCycleUpdates()).hasSize(2);
    }

    @Test
    void generatesDeterministicallyAndPassesEveryStreamingInvariant() throws Exception {
        var opts = new EnterpriseChaosSpec.Options(30, 2, 1_200L, DialectType.POSTGRESQL, 991122L, true);
        EnterpriseChaosSpec.Workload workload = EnterpriseChaosWorkloadBuilder.build(opts);

        RowSink.InMemory run1Sink = new RowSink.InMemory();
        RowSink.InMemory run2Sink = new RowSink.InMemory();
        SyntheticDataGenerator gen = new SyntheticDataGenerator();

        QualityReport report1 = gen.generate(workload.schema(), workload.config(), run1Sink, null, ExistingKeyProvider.EMPTY);
        QualityReport report2 = gen.generate(workload.schema(), workload.config(), run2Sink, null, ExistingKeyProvider.EMPTY);

        assertThat(report1.totalRowsGenerated()).isGreaterThan(500L);
        assertThat(report1.allAssertionsPassed())
                .as("Failed invariants: %s", report1.assertions().stream().filter(a -> !a.passed()).toList())
                .isTrue();
        assertThat(report1.assertions()).hasSize(14);
        assertThat(report2.totalRowsGenerated()).isEqualTo(report1.totalRowsGenerated());
        assertThat(report2.allAssertionsPassed()).isTrue();
        assertThat(run2Sink.allRows()).isEqualTo(run1Sink.allRows());
        assertThat(run2Sink.deferredUpdates()).isEqualTo(run1Sink.deferredUpdates());
    }

    @ParameterizedTest
    @EnumSource(value = DialectType.class, names = {"POSTGRESQL", "MYSQL", "SQL_SERVER", "ORACLE", "DB2_LUW"})
    void buildsValidWorkloadAcrossAllEnterpriseDialects(DialectType dialect) {
        var opts = new EnterpriseChaosSpec.Options(15, 1, 500L, dialect, 42L, false);
        EnterpriseChaosSpec.Workload workload = EnterpriseChaosWorkloadBuilder.build(opts);

        assertThat(workload.schema().dialect()).isEqualTo(dialect);
        assertThat(workload.invariantCount()).isZero();
        assertThat(new ProjectConfigLoader().validate(workload.schema(), workload.config())).isEmpty();
    }

    @Test
    void rejectsInvalidChaosOptionsAndSupportsDefaults() {
        var defaults = EnterpriseChaosSpec.Options.enterpriseDefault();
        assertThat(defaults.tableCount()).isEqualTo(3_000);
        assertThat(defaults.rulesPerType()).isEqualTo(100);
        assertThat(defaults.targetRows()).isEqualTo(5_000_000L);

        assertThatThrownBy(() -> new EnterpriseChaosSpec.Options(10, 1, 100L, DialectType.POSTGRESQL, 1L, true))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new EnterpriseChaosSpec.Options(15, -1, 100L, DialectType.POSTGRESQL, 1L, true))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new EnterpriseChaosSpec.Options(15, 1, 5L, DialectType.POSTGRESQL, 1L, true))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
