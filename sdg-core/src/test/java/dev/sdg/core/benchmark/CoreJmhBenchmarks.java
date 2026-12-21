package dev.sdg.core.benchmark;

import dev.sdg.core.config.ColumnRuleConfig;
import dev.sdg.core.config.FpeAlgorithm;
import dev.sdg.core.generator.ColumnarRowPool;
import dev.sdg.core.generator.DistributionSampler;
import dev.sdg.core.generator.FormatPreservingCipher;
import dev.sdg.core.generator.ParentContext;
import dev.sdg.core.generator.SpelExpressionEvaluator;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.LogicalType;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.schema.TableId;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;
import java.util.concurrent.TimeUnit;

/**
 * JMH micro-benchmarks for {@code sdg-core}'s hottest execution paths:
 * <ol>
 *   <li>{@link SpelExpressionEvaluator} compiled expression evaluation</li>
 *   <li>{@link DistributionSampler} sampling (Normal, LogNormal, Zipf/Pareto)</li>
 *   <li>{@link FormatPreservingCipher} ({@link FpeAlgorithm#FF1} vs {@link FpeAlgorithm#LEGACY_FEISTEL})</li>
 *   <li>{@link ColumnarRowPool} batch append and indexed FK lookup</li>
 * </ol>
 * <p>
 * Execute via: {@code mvn -B -pl sdg-core -Pjmh test-compile exec:exec}
 */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 2, time = 1)
@Measurement(iterations = 3, time = 1)
@Fork(1)
public class CoreJmhBenchmarks {

    private static final int POOL_LOOKUP_ROWS = 100_000;
    private static final int POOL_APPEND_BATCH = 256;

    private SpelExpressionEvaluator spelEvaluator;
    private Map<String, Object> spelRow;
    private ParentContext spelParentCtx;

    private SplittableRandom rng;
    private ColumnRuleConfig normalRule;
    private ColumnRuleConfig logNormalRule;
    private ColumnRuleConfig zipfRule;

    private FormatPreservingCipher ff1Cipher;
    private FormatPreservingCipher legacyCipher;

    private TableDef poolTable;
    private List<String> retainedCols;
    private ColumnarRowPool populatedPool;
    private Map<String, Object>[] appendBatchRows;
    private int lookupCursor;

    @SuppressWarnings("unchecked")
    @Setup(Level.Trial)
    public void setUp() {
        spelEvaluator = new SpelExpressionEvaluator();
        spelRow = new LinkedHashMap<>();
        spelRow.put("qty", 4);
        spelRow.put("unit_price", 49.95);
        spelRow.put("discount", 0.10);
        spelParentCtx = ParentContext.ofDrivingParent(Map.of("tax_rate", 0.0825, "tier", "ENTERPRISE"));

        rng = new SplittableRandom(20261221L);
        normalRule = new ColumnRuleConfig();
        normalRule.setDistribution("NORMAL");
        normalRule.setMean(new BigDecimal("500.0"));
        normalRule.setStdDev(new BigDecimal("120.0"));

        logNormalRule = new ColumnRuleConfig();
        logNormalRule.setDistribution("LOG_NORMAL");
        logNormalRule.setMedian(new BigDecimal("250.0"));
        logNormalRule.setP90(new BigDecimal("1200.0"));

        zipfRule = new ColumnRuleConfig();
        zipfRule.setDistribution("ZIPF");
        zipfRule.setAlpha(1.25);

        ff1Cipher = new FormatPreservingCipher(42L, "jmh-benchmark-secret", FpeAlgorithm.FF1);
        legacyCipher = new FormatPreservingCipher(42L, "jmh-benchmark-secret", FpeAlgorithm.LEGACY_FEISTEL);

        poolTable = new TableDef(
                TableId.of("bench", "customers"),
                List.of(
                        ColumnDef.builder("customer_id", LogicalType.INTEGER).nullable(false).build(),
                        ColumnDef.builder("org_id", LogicalType.BIGINT).nullable(false).build(),
                        ColumnDef.builder("credit_score", LogicalType.DOUBLE).nullable(false).build(),
                        ColumnDef.builder("active", LogicalType.BOOLEAN).nullable(false).build()
                ),
                List.of("customer_id"), List.of(), List.of(), List.of()
        );
        retainedCols = List.of("customer_id", "org_id", "credit_score", "active");
        populatedPool = new ColumnarRowPool(poolTable, retainedCols);
        for (int i = 0; i < POOL_LOOKUP_ROWS; i++) {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("customer_id", i + 1);
            r.put("org_id", 10_000L + (i % 500));
            r.put("credit_score", 600.0 + (i % 250));
            r.put("active", (i & 1) == 0);
            populatedPool.addProjected(r);
        }

        appendBatchRows = new Map[POOL_APPEND_BATCH];
        for (int i = 0; i < POOL_APPEND_BATCH; i++) {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("customer_id", i + 1);
            r.put("org_id", 20_000L + i);
            r.put("credit_score", 720.5);
            r.put("active", Boolean.TRUE);
            appendBatchRows[i] = r;
        }
        lookupCursor = 0;
    }

    @Benchmark
    public Object spelExpressionEvaluate() {
        return spelEvaluator.evaluate(
                "(#row['qty'] * #row['unit_price'] * (1.0 - #row['discount'])) * (1.0 + #parent['tax_rate'])",
                spelRow,
                spelParentCtx
        );
    }

    @Benchmark
    public double distributionSampleNormal() {
        return DistributionSampler.sampleNumericInRange(0.0, 10_000.0, normalRule, rng);
    }

    @Benchmark
    public double distributionSampleLogNormal() {
        return DistributionSampler.sampleNumericInRange(1.0, 100_000.0, logNormalRule, rng);
    }

    @Benchmark
    public double distributionSampleZipf() {
        return DistributionSampler.sampleNumericInRange(1.0, 100_000.0, zipfRule, rng);
    }

    @Benchmark
    public String fpeEncryptFf1() {
        return ff1Cipher.encryptFormat("123-45-6789", "ssn-domain", 0, 0);
    }

    @Benchmark
    public String fpeEncryptLegacyFeistel() {
        return legacyCipher.encryptFormat("123-45-6789", "ssn-domain", 0, 0);
    }

    @Benchmark
    public int columnarRowPoolAppendBatch() {
        ColumnarRowPool pool = new ColumnarRowPool(poolTable, retainedCols);
        for (Map<String, Object> row : appendBatchRows) {
            pool.addProjected(row);
        }
        return pool.size();
    }

    @Benchmark
    public Object columnarRowPoolIndexedFkLookup() {
        int idx = (lookupCursor = (lookupCursor + 7_919) % POOL_LOOKUP_ROWS);
        Map<String, Object> parentRow = populatedPool.get(idx);
        return parentRow.get("customer_id");
    }
}
