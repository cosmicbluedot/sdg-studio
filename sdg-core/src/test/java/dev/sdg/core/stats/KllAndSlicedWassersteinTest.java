package dev.sdg.core.stats;

import dev.sdg.core.config.ColumnRuleConfig;
import dev.sdg.core.config.GeneratorType;
import dev.sdg.core.config.LinkedColumnsConfig;
import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.TableConfig;
import dev.sdg.core.dialect.DialectId;
import dev.sdg.core.generator.QualityReport;
import dev.sdg.core.generator.RowSink;
import dev.sdg.core.generator.SyntheticDataGenerator;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.LogicalType;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.schema.TableId;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

class KllAndSlicedWassersteinTest {

    @Test
    void kllSketchAccuratelyEstimatesQuantilesAcrossShardedMergesAndSerialization() {
        KllSketch full = new KllSketch(200, 42L);
        KllSketch[] shards = {
                new KllSketch(200, 1L),
                new KllSketch(200, 2L),
                new KllSketch(200, 3L),
                new KllSketch(200, 4L)
        };

        SplittableRandom rng = new SplittableRandom(99L);
        for (int i = 0; i < 10_000; i++) {
            double v = rng.nextDouble() * 1000.0;
            full.add(v);
            shards[i % 4].add(v);
        }
        full.add(Double.NaN);
        full.add(Double.POSITIVE_INFINITY);

        assertThat(full.count()).isEqualTo(10_000L);
        assertThat(full.k()).isEqualTo(200);
        assertThat(full.quantile(0.50)).isCloseTo(500.0, within(25.0));
        assertThat(full.quantile(0.90)).isCloseTo(900.0, within(25.0));
        assertThat(full.quantile(0.0)).isEqualTo(full.min());
        assertThat(full.quantile(1.0)).isEqualTo(full.max());

        KllSketch merged = new KllSketch();
        merged.merge(null);
        merged.merge(new KllSketch());
        for (KllSketch s : shards) {
            merged.merge(s);
        }
        assertThat(merged.count()).isEqualTo(10_000L);
        assertThat(merged.min()).isEqualTo(full.min());
        assertThat(merged.max()).isEqualTo(full.max());
        assertThat(merged.quantile(0.50)).isCloseTo(500.0, within(30.0));
        assertThat(merged.quantile(0.95)).isCloseTo(950.0, within(30.0));

        // Bytes & JSON roundtrips
        KllSketch fromBytes = KllSketch.fromBytes(merged.toBytes());
        assertThat(fromBytes.count()).isEqualTo(merged.count());
        assertThat(fromBytes.quantiles(new double[]{0.1, 0.5, 0.9}))
                .containsExactly(merged.quantiles(new double[]{0.1, 0.5, 0.9}));

        KllSketch fromJson = KllSketch.fromJson(merged.toJson());
        assertThat(fromJson.count()).isEqualTo(merged.count());
        assertThat(fromJson.quantile(0.5)).isEqualTo(merged.quantile(0.5));
    }

    @Test
    void kllSketchHandlesEdgeCasesAndRejectsInvalidInputs() {
        KllSketch empty = new KllSketch();
        assertThat(empty.quantile(0.5)).isNaN();
        assertThat(empty.min()).isNaN();
        assertThat(empty.max()).isNaN();
        assertThat(KllSketch.fromJson(empty.toJson()).count()).isZero();

        KllSketch constant = new KllSketch(16);
        constant.add(7.5);
        constant.add(7.5);
        assertThat(constant.quantile(0.5)).isEqualTo(7.5);

        assertThatThrownBy(() -> new KllSketch(4)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> empty.quantile(-0.1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> empty.quantile(1.1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> empty.quantile(Double.NaN)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> KllSketch.fromBytes(new byte[10])).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> KllSketch.fromBytes(new byte[64])).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> KllSketch.fromJson("  ")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void slicedWassersteinMetricDistinguishesMatchingAndShiftedMultivariateSamples() {
        SplittableRandom rng = new SplittableRandom(77L);
        double[][] ref = new double[1000][3];
        double[][] same = new double[800][3];
        double[][] shifted = new double[800][3];

        for (int i = 0; i < ref.length; i++) {
            double z0 = rng.nextGaussian();
            double z1 = 0.8 * z0 + 0.6 * rng.nextGaussian();
            double z2 = rng.nextGaussian();
            ref[i] = new double[]{50.0 + 10.0 * z0, 100.0 + 20.0 * z1, 5.0 * z2};
        }
        for (int i = 0; i < same.length; i++) {
            double z0 = rng.nextGaussian();
            double z1 = 0.8 * z0 + 0.6 * rng.nextGaussian();
            double z2 = rng.nextGaussian();
            same[i] = new double[]{50.0 + 10.0 * z0, 100.0 + 20.0 * z1, 5.0 * z2};
            shifted[i] = new double[]{85.0 + 10.0 * z0, 100.0 - 20.0 * z1, 15.0 + 5.0 * z2};
        }

        double swSame1 = SlicedWassersteinMetric.compute(ref, same, 123L);
        double swSame2 = SlicedWassersteinMetric.compute(ref, same, 123L);
        double swShifted = SlicedWassersteinMetric.compute(ref, shifted, 123L);

        assertThat(swSame1).isEqualTo(swSame2).isLessThan(0.25);
        assertThat(swShifted).isGreaterThan(1.5);

        // Constant & empty edge cases + non-finite filtering & unequal sample sizes
        assertThat(SlicedWassersteinMetric.compute(new double[0][0], same)).isZero();
        assertThat(SlicedWassersteinMetric.compute(
                new double[][]{{1.0, 2.0}, {1.0, 2.0}},
                new double[][]{{1.0, 2.0}, {1.0, 2.0}})).isZero();
        assertThat(SlicedWassersteinMetric.compute(
                new double[][]{{1.0, Double.NaN}, {2.0, 3.0}, {3.0, 4.0}},
                new double[][]{{1.0, 2.0}, null, {3.0, 4.0}})).isGreaterThanOrEqualTo(0.0);
        assertThat(SlicedWassersteinMetric.compute(
                new double[][]{{Double.NaN, 1.0}},
                new double[][]{{1.0, 2.0}})).isZero();
        assertThat(SlicedWassersteinMetric.wasserstein2Squared1DSorted(new double[0], new double[]{1.0})).isZero();
        assertThat(SlicedWassersteinMetric.wasserstein2Squared1DSorted(new double[]{1.0, 2.0}, new double[]{1.0, 2.0, 3.0, 4.0}))
                .isPositive();
        assertThatThrownBy(() -> SlicedWassersteinMetric.compute(ref, same, 0, 1L))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void engineComputesMultivariateSw2GateBeforeAssertionsAndSkipsLessThanTwoNumericColumns() throws Exception {
        TableId mvId = TableId.of("analytics", "metrics");
        TableId singleNumId = TableId.of("analytics", "labels");
        SchemaModel schema = new SchemaModel(DialectId.POSTGRESQL, List.of(
                new TableDef(mvId, List.of(
                        ColumnDef.builder("id", LogicalType.BIGINT).identity(true).nullable(false).build(),
                        ColumnDef.builder("x", LogicalType.DOUBLE).nullable(false).build(),
                        ColumnDef.builder("y", LogicalType.DOUBLE).nullable(false).build()
                ), List.of("id"), List.of(), List.of(), List.of()),
                new TableDef(singleNumId, List.of(
                        ColumnDef.builder("id", LogicalType.BIGINT).identity(true).nullable(false).build(),
                        ColumnDef.builder("tag", LogicalType.STRING).nullable(false).build()
                ), List.of("id"), List.of(), List.of(), List.of())
        ));

        ProjectConfig cfg = buildSw2Config(mvId, singleNumId, 0.35);
        QualityReport passReport = new SyntheticDataGenerator().generate(schema, cfg, new RowSink.InMemory());
        assertThat(passReport.allAssertionsPassed()).isTrue();
        assertThat(passReport.statisticalFidelity()).isNotNull();
        assertThat(passReport.statisticalFidelity().multivariateFidelity()).hasSize(1);
        var swf = passReport.statisticalFidelity().multivariateFidelity().getFirst();
        assertThat(swf.columns()).containsExactly("x", "y");
        assertThat(swf.sw2Distance()).isLessThan(0.35);
        assertThat(swf.status()).isEqualTo("PASS");

        QualityReport.AssertionResult skippedRes = passReport.assertions().stream()
                .filter(a -> a.name().equals("sw2_skip"))
                .findFirst().orElseThrow();
        assertThat(skippedRes.passed()).isTrue();
        assertThat(skippedRes.details()).contains("< 2 numeric columns; skipped SW2");
        assertThat(passReport.toMarkdown()).contains("### Multivariate Sliced Wasserstein (SW2) Fidelity");

        // Tight SW2 gate fails cleanly when sw2Distance > maxSlicedWasserstein
        ProjectConfig strictCfg = buildSw2Config(mvId, singleNumId, 0.0001);
        QualityReport failReport = new SyntheticDataGenerator().generate(schema, strictCfg, new RowSink.InMemory());
        assertThat(failReport.allAssertionsPassed()).isFalse();
        QualityReport.AssertionResult failedSw2 = failReport.assertions().stream()
                .filter(a -> a.name().equals("sw2_gate"))
                .findFirst().orElseThrow();
        assertThat(failedSw2.passed()).isFalse();
        assertThat(failedSw2.details()).contains("sw2Distance=").contains("maxSlicedWasserstein=");
    }

    @Test
    void statisticalFidelityMonitorMergeFromPreservesMultivariateTrackers() {
        double[][] ref = new double[60][2];
        for (int i = 0; i < 60; i++) {
            ref[i][0] = i;
            ref[i][1] = i * 2.0;
        }
        StatisticalFidelityMonitor root = new StatisticalFidelityMonitor(10L);
        StatisticalFidelityMonitor c1 = new StatisticalFidelityMonitor(10L);
        StatisticalFidelityMonitor c2 = new StatisticalFidelityMonitor(10L);
        c1.registerMultivariate("public.t", List.of("a", "b"), ref);
        c2.registerMultivariate("public.t", List.of("a", "b"), ref);
        for (int i = 0; i < 30; i++) {
            c1.recordTableRow("public.t", Map.of("a", (double) i, "b", i * 2.0));
        }
        for (int i = 30; i < 60; i++) {
            c2.recordTableRow("public.t", Map.of("a", (double) i, "b", i * 2.0));
        }
        root.mergeFrom(c1);
        root.mergeFrom(c2);
        var summary = root.summarize();
        assertThat(summary.multivariateFidelity()).hasSize(1);
        assertThat(summary.multivariateFidelity().getFirst().sampleCount()).isEqualTo(60L);
        assertThat(summary.multivariateFidelity().getFirst().sw2Distance()).isCloseTo(0.0, within(0.01));

        // Exercise reservoir overflow (> 2048 rows), LOW_SAMPLE, and non-finite filtering
        StatisticalFidelityMonitor large = new StatisticalFidelityMonitor(99L);
        large.registerMultivariate("public.big", List.of("a", "b"), ref);
        for (int i = 0; i < StatisticalFidelityMonitor.RESERVOIR_CAP + 200; i++) {
            large.recordMultivariateRow("public.big", new double[]{i % 60, (i % 60) * 2.0});
        }
        large.recordMultivariateRow("public.big", new double[]{Double.NaN, 1.0});
        assertThat(large.summarize().multivariateFidelity().getFirst().status()).isEqualTo("PASS");

        StatisticalFidelityMonitor low = new StatisticalFidelityMonitor(99L);
        low.registerMultivariate("public.low", List.of("a", "b"), ref);
        for (int i = 0; i < 10; i++) {
            low.recordTableRow("public.low", Map.of("a", (double) i, "b", i * 2.0));
        }
        assertThat(low.summarize().multivariateFidelity().getFirst().status()).isEqualTo("LOW_SAMPLE");
    }

    @Test
    void sequentialAutoNumericColumnsAndParallelWaveSupportSw2Assertion() throws Exception {
        TableId t1 = TableId.of("app", "auto_nums");
        TableId t2 = TableId.of("app", "extra_nums");
        SchemaModel schema = new SchemaModel(DialectId.POSTGRESQL, List.of(
                new TableDef(t1, List.of(
                        ColumnDef.builder("id", LogicalType.INTEGER).identity(true).nullable(false).build(),
                        ColumnDef.builder("c_int", LogicalType.INTEGER).nullable(false).build(),
                        ColumnDef.builder("c_big", LogicalType.BIGINT).nullable(false).build(),
                        ColumnDef.builder("c_dec", LogicalType.DECIMAL).precision(8).scale(2).nullable(false).build(),
                        ColumnDef.builder("c_dbl", LogicalType.DOUBLE).nullable(false).build()
                ), List.of("id"), List.of(), List.of(), List.of()),
                new TableDef(t2, List.of(
                        ColumnDef.builder("id", LogicalType.INTEGER).identity(true).nullable(false).build(),
                        ColumnDef.builder("v1", LogicalType.DOUBLE).nullable(false).build(),
                        ColumnDef.builder("v2", LogicalType.DOUBLE).nullable(false).build()
                ), List.of("id"), List.of(), List.of(), List.of())
        ));

        ProjectConfig cfg = new ProjectConfig();
        cfg.setSeed(77L);
        cfg.setDefaultRows(300);
        cfg.setWorkers(1); // sequential path (covers executeParallelWave for 2 independent tables!)

        ProjectConfig.AssertionConfig a1 = new ProjectConfig.AssertionConfig();
        a1.setName("auto_sw2");
        a1.setTable("app.auto_nums");
        a1.setMaxSlicedWasserstein(0.5);

        ProjectConfig.AssertionConfig a2 = new ProjectConfig.AssertionConfig();
        a2.setName("extra_sw2");
        a2.setTable("app.extra_nums");
        a2.setMaxSlicedWasserstein(0.5);

        cfg.setAssertions(List.of(a1, a2));

        QualityReport report = new SyntheticDataGenerator().generate(schema, cfg, new RowSink.InMemory());
        assertThat(report.allAssertionsPassed()).isTrue();
        assertThat(report.statisticalFidelity().multivariateFidelity()).hasSize(2);
    }

    private static ProjectConfig buildSw2Config(TableId mvId, TableId singleNumId, double maxSw2) {
        ProjectConfig cfg = new ProjectConfig();
        cfg.setSeed(2026L);
        cfg.setDefaultRows(600);
        cfg.setWorkers(2); // exercises parallel component path across the 2 disjoint tables

        TableConfig mvTc = new TableConfig();
        mvTc.setRows(600);
        ColumnRuleConfig rx = new ColumnRuleConfig();
        rx.setType(GeneratorType.RANGE);
        rx.setDistribution("NORMAL");
        rx.setMin(BigDecimal.ZERO);
        rx.setMax(BigDecimal.valueOf(100));
        rx.setMean(BigDecimal.valueOf(50));
        rx.setStdDev(BigDecimal.valueOf(15));
        mvTc.getColumns().put("x", rx);

        ColumnRuleConfig ry = new ColumnRuleConfig();
        ry.setType(GeneratorType.RANGE);
        ry.setDistribution("NORMAL");
        ry.setMin(BigDecimal.ZERO);
        ry.setMax(BigDecimal.valueOf(200));
        ry.setMean(BigDecimal.valueOf(100));
        ry.setStdDev(BigDecimal.valueOf(30));
        mvTc.getColumns().put("y", ry);

        LinkedColumnsConfig lc = new LinkedColumnsConfig();
        lc.setName("xy_corr");
        lc.setColumns(List.of("x", "y"));
        lc.setCorrelations(List.of(new LinkedColumnsConfig.CorrelationPair("x", "y", 0.75)));
        mvTc.setLinkedColumns(List.of(lc));
        cfg.getTables().put(mvId.qualifiedName(), mvTc);

        ProjectConfig.AssertionConfig aMv = new ProjectConfig.AssertionConfig();
        aMv.setName("sw2_gate");
        aMv.setTable(mvId.qualifiedName());
        aMv.setMaxSlicedWasserstein(maxSw2);

        ProjectConfig.AssertionConfig aSkip = new ProjectConfig.AssertionConfig();
        aSkip.setName("sw2_skip");
        aSkip.setTable(singleNumId.qualifiedName());
        aSkip.setMaxSlicedWasserstein(0.01);

        cfg.setAssertions(List.of(aMv, aSkip));
        return cfg;
    }
}
