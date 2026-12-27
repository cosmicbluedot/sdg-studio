package dev.sdg.core.profiler;

import dev.sdg.core.profiler.StatisticalProfile.CardinalityEstimate;
import dev.sdg.core.profiler.StatisticalProfile.CategoricalDepEstimate;
import dev.sdg.core.profiler.StatisticalProfile.ColumnStatProfile;
import dev.sdg.core.profiler.StatisticalProfile.CorrelationEstimate;
import dev.sdg.core.profiler.StatisticalProfile.JoinSketchEstimate;
import dev.sdg.core.profiler.StatisticalProfile.NullGroupEstimate;
import dev.sdg.core.profiler.StatisticalProfile.PiiFinding;
import dev.sdg.core.profiler.StatisticalProfile.PrivacySettings;
import dev.sdg.core.profiler.StatisticalProfile.TableStatProfile;
import dev.sdg.core.profiler.StatisticalProfile.TimeSeriesEstimate;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.ForeignKeyDef;
import dev.sdg.core.schema.LogicalType;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.stats.DiscreteGaussianSampler.EntropySource;
import dev.sdg.core.stats.ZcdpBudgetLedger;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.random.RandomGenerator;

/**
 * Shared bounded-memory streaming statistical accumulator used by both {@link ZeroPiiJdbcProfiler}
 * and {@link CsvProfileExtractor}.
 * <p>
 * Coordinates per-column {@link ColumnAccumulator}s, a deterministic Algorithm-R row reservoir for
 * quantile/correlation/co-null/CPT/lag-1 estimation, single-column finalization via
 * {@link ColumnProfileBuilder}, and cross-column dependency estimation via
 * {@link MultivariateDependencyEstimator}. All raw buffers are discarded when {@link #finish(List)}
 * returns.
 */
final class StatisticalAccumulator {

    record FinishedTable(TableStatProfile profile, List<PiiFinding> piiFindings, int suppressedHistograms) {}

    private final TableDef table;
    private final List<ColumnDef> columns;
    private final PrivacySettings privacy;
    private final ZcdpBudgetLedger ledger;
    private final double tableRhoBudget;
    private final EntropySource entropy;
    private final int reservoirCap;
    private final RandomGenerator rng;
    private final Set<Integer> keyColIndices = new HashSet<>();

    private long observedRows = 0L;
    private Long exactTotalRowCountOverride;
    private int reservoirSize = 0;

    private final ColumnAccumulator[] states;
    private final int partitionColIdx;
    private final int orderColIdx;
    private final long[] reservoirPartHash;
    private final double[] reservoirOrderKey;

    StatisticalAccumulator(TableDef table, PrivacySettings privacy) {
        this(table, privacy, createLocalLedger(privacy), localBudget(privacy), EntropySource.secureRandom());
    }

    StatisticalAccumulator(
            TableDef table,
            PrivacySettings privacy,
            ZcdpBudgetLedger ledger,
            double tableRhoBudget,
            EntropySource entropy
    ) {
        this.table = Objects.requireNonNull(table, "table must not be null");
        this.privacy = privacy == null ? PrivacySettings.defaults() : privacy;
        this.ledger = ledger;
        this.tableRhoBudget = Math.max(0.0, tableRhoBudget);
        this.entropy = entropy == null ? EntropySource.secureRandom() : entropy;
        this.reservoirCap = this.privacy.maxSampleRowsPerTable();
        long tableSeed = this.privacy.seed() ^ (table.id().qualifiedName().hashCode() * 0x9E3779B97F4A7C15L);
        this.rng = new SplittableRandom(tableSeed);

        List<ColumnDef> cols = new ArrayList<>();
        for (ColumnDef c : table.generatableColumns()) {
            if (c.logicalType() == LogicalType.BINARY) continue;
            cols.add(c);
        }
        this.columns = cols;
        this.states = new ColumnAccumulator[cols.size()];

        Set<String> fkNames = new HashSet<>();
        for (ForeignKeyDef fk : table.foreignKeys()) {
            for (String sc : fk.sourceColumns()) fkNames.add(sc.toUpperCase(Locale.ROOT));
        }

        int partIdx = -1;
        int ordIdx = -1;
        for (int i = 0; i < cols.size(); i++) {
            ColumnDef c = cols.get(i);
            states[i] = new ColumnAccumulator(c, reservoirCap);
            String up = c.name().toUpperCase(Locale.ROOT);
            boolean isPk = table.isPrimaryKeyColumn(c.name());
            boolean isFk = fkNames.contains(up);
            if (isPk || isFk || c.identity() || c.isSystemManaged()) {
                keyColIndices.add(i);
            }
            if (partIdx < 0 && isFk && !isPk) {
                partIdx = i;
            }
            if (ordIdx < 0 && (c.logicalType() == LogicalType.TIMESTAMP || c.logicalType() == LogicalType.DATE)) {
                ordIdx = i;
            }
        }
        if (partIdx < 0 && !table.foreignKeys().isEmpty()) {
            partIdx = findFallbackPartitionColumn(table, cols);
        }
        this.partitionColIdx = partIdx;
        this.orderColIdx = ordIdx;
        this.reservoirPartHash = (partIdx >= 0 && ordIdx >= 0) ? new long[reservoirCap] : null;
        this.reservoirOrderKey = (partIdx >= 0 && ordIdx >= 0) ? new double[reservoirCap] : null;
        if (this.reservoirOrderKey != null) Arrays.fill(this.reservoirOrderKey, Double.NaN);
    }

    /** Fallback: first single-column FK even if part of composite PK (e.g. account_id + as_of_date). */
    private static int findFallbackPartitionColumn(TableDef table, List<ColumnDef> cols) {
        for (ForeignKeyDef fk : table.foreignKeys()) {
            if (fk.sourceColumns().size() == 1 && !fk.isSelfReference()) {
                String target = fk.sourceColumns().getFirst();
                for (int i = 0; i < cols.size(); i++) {
                    if (cols.get(i).name().equalsIgnoreCase(target)) {
                        return i;
                    }
                }
            }
        }
        return -1;
    }

    List<ColumnDef> trackedColumns() {
        return columns;
    }

    void setExactTotalRowCount(long totalRows) {
        this.exactTotalRowCountOverride = Math.max(0L, totalRows);
    }

    /** Adds one row aligned with {@link #trackedColumns()}. */
    void addRow(Object[] values) {
        long rowIdx = observedRows++;
        int slot;
        if (reservoirSize < reservoirCap) {
            slot = reservoirSize++;
        } else {
            long pick = rng.nextLong(observedRows);
            slot = (pick < reservoirCap) ? (int) pick : -1;
        }

        if (slot >= 0 && reservoirPartHash != null) {
            Object pv = (partitionColIdx < values.length) ? values[partitionColIdx] : null;
            reservoirPartHash[slot] = pv == null ? Long.MIN_VALUE : ProfilerValueParser.hash64(pv.toString().trim());
            reservoirOrderKey[slot] = Double.NaN;
        }

        for (int i = 0; i < states.length; i++) {
            Object raw = (i < values.length) ? values[i] : null;
            double orderKey = states[i].observe(raw, slot, rowIdx, rng);
            if (slot >= 0 && i == orderColIdx && reservoirOrderKey != null && Double.isFinite(orderKey)) {
                reservoirOrderKey[slot] = orderKey;
            }
        }
    }

    private static ZcdpBudgetLedger createLocalLedger(PrivacySettings privacy) {
        PrivacySettings eff = privacy == null ? PrivacySettings.defaults() : privacy;
        return eff.differentialPrivacyEnabled() ? ZcdpBudgetLedger.fromEpsilon(eff.effectiveEpsilon()) : null;
    }

    private static double localBudget(PrivacySettings privacy) {
        PrivacySettings eff = privacy == null ? PrivacySettings.defaults() : privacy;
        if (!eff.differentialPrivacyEnabled()) return 0.0;
        return ZcdpBudgetLedger.rhoFromEpsilonDelta(eff.effectiveEpsilon(), ZcdpBudgetLedger.DEFAULT_DELTA) * 0.999999;
    }

    FinishedTable finish(List<CardinalityEstimate> cardinalities) {
        return finish(cardinalities, List.of());
    }

    FinishedTable finish(List<CardinalityEstimate> cardinalities, List<JoinSketchEstimate> joinSketches) {
        boolean dp = privacy.differentialPrivacyEnabled();
        double rowRho = dp ? tableRhoBudget * 0.04 : 0.0;
        double mvRho = (dp && reservoirSize >= 30) ? tableRhoBudget * 0.26 : 0.0;
        double colsRho = dp ? (tableRhoBudget - rowRho - mvRho) : 0.0;
        double perColRho = (dp && states.length > 0) ? (colsRho / states.length) : 0.0;

        long rawRowCount = exactTotalRowCountOverride != null ? exactTotalRowCountOverride : observedRows;
        long releasedRowCount = dp
                ? PrivacyReleaseSupport.noisedCount(rawRowCount, ledger, rowRho, table.id().qualifiedName() + ".rowCount", entropy)
                : rawRowCount;

        ColumnProfileBuilder columnBuilder = new ColumnProfileBuilder(table, privacy, ledger, entropy);
        List<ColumnStatProfile> colProfiles = new ArrayList<>(states.length);
        List<PiiFinding> findings = new ArrayList<>();
        Set<Integer> suppressedPiiIndices = new HashSet<>();
        int suppressedCount = 0;

        for (int i = 0; i < states.length; i++) {
            ColumnProfileBuilder.ColumnBuildResult res =
                    columnBuilder.build(states[i], observedRows, releasedRowCount, reservoirSize, perColRho);
            colProfiles.add(res.profile());
            if (res.piiFinding() != null) {
                findings.add(res.piiFinding());
            }
            if (res.piiHistogramSuppressed()) {
                suppressedPiiIndices.add(i);
                suppressedCount++;
            }
        }

        MultivariateDependencyEstimator depEstimator = new MultivariateDependencyEstimator(
                states, keyColIndices, reservoirSize,
                partitionColIdx, reservoirPartHash, reservoirOrderKey,
                privacy, ledger, mvRho, entropy
        );
        List<CorrelationEstimate> correlations = depEstimator.estimateCorrelations();
        List<NullGroupEstimate> nullGroups = depEstimator.estimateNullGroups();
        List<CategoricalDepEstimate> catDeps = depEstimator.estimateCategoricalDeps(suppressedPiiIndices, colProfiles);
        List<TimeSeriesEstimate> timeSeries = depEstimator.estimateTimeSeries(colProfiles);

        // Clear all reservoir string buffers before returning
        for (ColumnAccumulator st : states) {
            st.clearCatReservoir();
        }

        TableStatProfile profile = new TableStatProfile(
                table.id().qualifiedName(),
                releasedRowCount,
                reservoirSize,
                colProfiles,
                correlations,
                nullGroups,
                cardinalities == null ? List.of() : cardinalities,
                catDeps,
                timeSeries,
                joinSketches == null ? List.of() : joinSketches
        );
        return new FinishedTable(profile, findings, suppressedCount);
    }
}
