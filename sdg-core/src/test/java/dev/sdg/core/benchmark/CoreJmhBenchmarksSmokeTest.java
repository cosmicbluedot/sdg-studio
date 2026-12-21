package dev.sdg.core.benchmark;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Fast unit smoke test ensuring every JMH benchmark method in {@link CoreJmhBenchmarks}
 * compiles and executes cleanly on every standard {@code mvn verify} run.
 */
class CoreJmhBenchmarksSmokeTest {

    @Test
    void allCoreJmhBenchmarkMethodsExecuteCleanly() {
        CoreJmhBenchmarks bench = new CoreJmhBenchmarks();
        bench.setUp();

        Object spelVal = bench.spelExpressionEvaluate();
        assertThat(spelVal).isInstanceOf(Number.class);
        assertThat(((Number) spelVal).doubleValue()).isGreaterThan(0.0);

        double norm = bench.distributionSampleNormal();
        double logNorm = bench.distributionSampleLogNormal();
        double zipf = bench.distributionSampleZipf();
        assertThat(norm).isBetween(0.0, 10_000.0);
        assertThat(logNorm).isBetween(1.0, 100_000.0);
        assertThat(zipf).isBetween(1.0, 100_000.0);

        String ff1 = bench.fpeEncryptFf1();
        String legacy = bench.fpeEncryptLegacyFeistel();
        assertThat(ff1).matches("\\d{3}-\\d{2}-\\d{4}");
        assertThat(legacy).matches("\\d{3}-\\d{2}-\\d{4}");
        assertThat(ff1).isNotEqualTo(legacy);

        assertThat(bench.columnarRowPoolAppendBatch()).isEqualTo(256);
        Object fkVal = bench.columnarRowPoolIndexedFkLookup();
        assertThat(fkVal).isInstanceOf(Integer.class);
        assertThat((Integer) fkVal).isBetween(1, 100_000);
    }
}
