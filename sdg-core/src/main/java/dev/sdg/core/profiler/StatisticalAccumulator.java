package dev.sdg.core.profiler;

import dev.sdg.core.config.ColumnRuleConfig;
import dev.sdg.core.generator.DataMasker;
import dev.sdg.core.profiler.StatisticalProfile.*;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.ForeignKeyDef;
import dev.sdg.core.schema.LogicalType;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.stats.DifferentialPrivacy;
import dev.sdg.core.stats.DistributionFitter;
import dev.sdg.core.stats.EmpiricalQuantileDistribution;
import dev.sdg.core.stats.StatisticalFidelityMonitor;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Timestamp;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.*;
import java.util.random.RandomGenerator;

/**
 * Shared bounded-memory streaming statistical accumulator used by both {@link ZeroPiiJdbcProfiler}
 * and {@link CsvProfileExtractor}.
 * <p>
 * Maintains exact counters, bounded distinct/frequency maps, temporal seasonality histograms, a
 * deterministic Algorithm-R row reservoir for quantile/correlation/co-null/CPT/lag-1 estimation,
 * and a tiny in-memory sample list (max 200 strings per text column) strictly for content-based
 * {@link PiiClassifier} detection. All raw buffers are discarded when {@link #finish(List)} returns.
 */
final class StatisticalAccumulator {

    private static final int MAX_DISTINCT_TRACKED = 10_000;
    private static final int MAX_FREQ_TRACKED = 256;
    private static final int MAX_CATEGORY_VALUE_LEN = 80;
    private static final int MAX_PII_SAMPLES = 200;
    private static final int MAX_CORR_COLUMNS = 16;
    private static final int MAX_CAT_DEP_COLUMNS = 12;

    private static final double[] QUANTILE_GRID = {
            0.0, 0.01, 0.05, 0.10, 0.20, 0.30, 0.40, 0.50, 0.60, 0.70, 0.80, 0.90, 0.95, 0.99, 1.0
    };

    private static final DateTimeFormatter[] EXTRA_DATE_FORMATS = {
            DateTimeFormatter.ISO_LOCAL_DATE,
            DateTimeFormatter.ofPattern("yyyy/MM/dd"),
            DateTimeFormatter.ofPattern("MM/dd/yyyy"),
            DateTimeFormatter.ofPattern("dd-MMM-yyyy", Locale.ROOT)
    };

    private static final DateTimeFormatter[] EXTRA_TS_FORMATS = {
            DateTimeFormatter.ISO_LOCAL_DATE_TIME,
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"),
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS"),
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSSSSS")
    };

    record FinishedTable(TableStatProfile profile, List<PiiFinding> piiFindings, int suppressedHistograms) {}

    private final TableDef table;
    private final List<ColumnDef> columns;
    private final PrivacySettings privacy;
    private final int reservoirCap;
    private final RandomGenerator rng;
    private final Set<Integer> keyColIndices = new HashSet<>();

    private long observedRows = 0L;
    private Long exactTotalRowCountOverride;
    private int reservoirSize = 0;

    private final ColState[] states;
    private final int partitionColIdx;
    private final int orderColIdx;
    private final long[] reservoirPartHash;
    private final double[] reservoirOrderKey;

    private static final class ColState {
        final ColumnDef col;
        final boolean numeric;
        final boolean temporal;
        final boolean text;
        final boolean booleanCol;
        final boolean intLike;

        long nonNull = 0L;
        long zeros = 0L;
        double rawMin = Double.POSITIVE_INFINITY;
        double rawMax = Double.NEGATIVE_INFINITY;
        double welfordMean = 0.0;
        double welfordM2 = 0.0;

        LocalDate minDate;
        LocalDate maxDate;
        final long[] dowCounts = new long[7];
        final long[] monthCounts = new long[12];
        final long[] hourCounts = new long[24];
        boolean hasTimeComponent = false;

        final Set<String> distinctSeen = new HashSet<>();
        boolean distinctOverflow = false;
        final Map<String, Long> freq = new LinkedHashMap<>();
        boolean freqOverflow = false;
        final List<String> piiSamples = new ArrayList<>();

        // Reservoir-aligned buffers (length = reservoirCap when used)
        final BitSet nullBits;
        final double[] numericReservoir;
        final String[] catReservoir;

        ColState(ColumnDef col, int cap) {
            this.col = col;
            LogicalType lt = col.logicalType();
            this.numeric = lt == LogicalType.INTEGER || lt == LogicalType.BIGINT
                    || lt == LogicalType.DECIMAL || lt == LogicalType.DOUBLE;
            this.intLike = lt == LogicalType.INTEGER || lt == LogicalType.BIGINT;
            this.temporal = lt == LogicalType.DATE || lt == LogicalType.TIMESTAMP;
            this.text = lt == LogicalType.STRING || lt == LogicalType.CHAR || lt == LogicalType.CLOB;
            this.booleanCol = lt == LogicalType.BOOLEAN;
            this.nullBits = new BitSet(cap);
            this.numericReservoir = (numeric || temporal) ? new double[cap] : null;
            if (this.numericReservoir != null) Arrays.fill(this.numericReservoir, Double.NaN);
            this.catReservoir = (text || booleanCol) ? new String[cap] : null;
        }
    }

    StatisticalAccumulator(TableDef table, PrivacySettings privacy) {
        this.table = Objects.requireNonNull(table, "table must not be null");
        this.privacy = privacy == null ? PrivacySettings.defaults() : privacy;
        this.reservoirCap = this.privacy.maxSampleRowsPerTable();
        long tableSeed = this.privacy.seed() ^ (table.id().qualifiedName().hashCode() * 0x9E3779B97F4A7C15L);
        this.rng = new SplittableRandom(tableSeed);

        List<ColumnDef> cols = new ArrayList<>();
        for (ColumnDef c : table.generatableColumns()) {
            if (c.logicalType() == LogicalType.BINARY) continue;
            cols.add(c);
        }
        this.columns = cols;
        this.states = new ColState[cols.size()];

        Set<String> fkNames = new HashSet<>();
        for (ForeignKeyDef fk : table.foreignKeys()) {
            for (String sc : fk.sourceColumns()) fkNames.add(sc.toUpperCase(Locale.ROOT));
        }

        int partIdx = -1;
        int ordIdx = -1;
        for (int i = 0; i < cols.size(); i++) {
            ColumnDef c = cols.get(i);
            states[i] = new ColState(c, reservoirCap);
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
        // Fallback: first single-column FK even if part of composite PK (e.g. account_id + as_of_date)
        if (partIdx < 0 && !table.foreignKeys().isEmpty()) {
            for (ForeignKeyDef fk : table.foreignKeys()) {
                if (fk.sourceColumns().size() == 1 && !fk.isSelfReference()) {
                    String target = fk.sourceColumns().getFirst();
                    for (int i = 0; i < cols.size(); i++) {
                        if (cols.get(i).name().equalsIgnoreCase(target)) {
                            partIdx = i;
                            break;
                        }
                    }
                    if (partIdx >= 0) break;
                }
            }
        }
        this.partitionColIdx = partIdx;
        this.orderColIdx = ordIdx;
        this.reservoirPartHash = (partIdx >= 0 && ordIdx >= 0) ? new long[reservoirCap] : null;
        this.reservoirOrderKey = (partIdx >= 0 && ordIdx >= 0) ? new double[reservoirCap] : null;
        if (this.reservoirOrderKey != null) Arrays.fill(this.reservoirOrderKey, Double.NaN);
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
            reservoirPartHash[slot] = pv == null ? Long.MIN_VALUE : hash64(pv.toString().trim());
            reservoirOrderKey[slot] = Double.NaN;
        }

        for (int i = 0; i < states.length; i++) {
            ColState st = states[i];
            Object raw = (i < values.length) ? values[i] : null;
            if (raw instanceof String s) {
                if (s.isEmpty() || "NULL".equalsIgnoreCase(s.trim())) raw = null;
            }
            if (raw == null) {
                if (slot >= 0) {
                    st.nullBits.set(slot, true);
                    if (st.numericReservoir != null) st.numericReservoir[slot] = Double.NaN;
                    if (st.catReservoir != null) st.catReservoir[slot] = null;
                }
                continue;
            }

            if (slot >= 0) st.nullBits.set(slot, false);
            st.nonNull++;

            if (st.numeric) {
                Double num = toDouble(raw);
                if (num != null && Double.isFinite(num)) {
                    double v = num;
                    if (v == 0.0) st.zeros++;
                    if (v < st.rawMin) st.rawMin = v;
                    if (v > st.rawMax) st.rawMax = v;
                    double delta = v - st.welfordMean;
                    st.welfordMean += delta / st.nonNull;
                    st.welfordM2 += delta * (v - st.welfordMean);
                    trackDistinct(st, Long.toString(Double.doubleToLongBits(v)));
                    if (slot >= 0 && st.numericReservoir != null) st.numericReservoir[slot] = v;
                } else {
                    st.nonNull--;
                    if (slot >= 0) {
                        st.nullBits.set(slot, true);
                        if (st.numericReservoir != null) st.numericReservoir[slot] = Double.NaN;
                    }
                }
            } else if (st.temporal) {
                LocalDateTime ldt = toDateTime(raw);
                if (ldt != null) {
                    LocalDate d = ldt.toLocalDate();
                    if (st.minDate == null || d.isBefore(st.minDate)) st.minDate = d;
                    if (st.maxDate == null || d.isAfter(st.maxDate)) st.maxDate = d;
                    st.dowCounts[d.getDayOfWeek().getValue() - 1]++;
                    st.monthCounts[d.getMonthValue() - 1]++;
                    if (st.col.logicalType() == LogicalType.TIMESTAMP) {
                        st.hourCounts[ldt.getHour()]++;
                        if (ldt.getHour() != 0 || ldt.getMinute() != 0 || ldt.getSecond() != 0) {
                            st.hasTimeComponent = true;
                        }
                    }
                    double epochDay = d.toEpochDay() + (ldt.toLocalTime().toSecondOfDay() / 86400.0);
                    trackDistinct(st, d.toString());
                    if (slot >= 0 && st.numericReservoir != null) st.numericReservoir[slot] = epochDay;
                    if (slot >= 0 && i == orderColIdx && reservoirOrderKey != null) {
                        reservoirOrderKey[slot] = epochDay;
                    }
                } else {
                    st.nonNull--;
                    if (slot >= 0) {
                        st.nullBits.set(slot, true);
                        if (st.numericReservoir != null) st.numericReservoir[slot] = Double.NaN;
                    }
                }
            } else if (st.booleanCol) {
                String norm = toBoolString(raw);
                trackDistinct(st, norm);
                trackFreq(st, norm);
                if (slot >= 0 && st.catReservoir != null) st.catReservoir[slot] = norm;
            } else {
                String s = raw.toString();
                if (st.col.logicalType() == LogicalType.CHAR) s = s.trim();
                else s = s.trim();
                if (s.isEmpty()) {
                    st.nonNull--;
                    if (slot >= 0) {
                        st.nullBits.set(slot, true);
                        if (st.catReservoir != null) st.catReservoir[slot] = null;
                    }
                    continue;
                }
                trackDistinct(st, s);
                if (st.text) {
                    if (st.piiSamples.size() < MAX_PII_SAMPLES) {
                        st.piiSamples.add(s);
                    } else if (rowIdx > 0) {
                        long pick = rng.nextLong(rowIdx + 1);
                        if (pick < MAX_PII_SAMPLES) st.piiSamples.set((int) pick, s);
                    }
                }
                if (s.length() <= MAX_CATEGORY_VALUE_LEN) {
                    trackFreq(st, s);
                } else {
                    st.freqOverflow = true;
                }
                if (slot >= 0 && st.catReservoir != null) {
                    st.catReservoir[slot] = st.freqOverflow ? null : s;
                }
            }
        }
    }

    private static void trackDistinct(ColState st, String key) {
        if (st.distinctOverflow) return;
        st.distinctSeen.add(key);
        if (st.distinctSeen.size() > MAX_DISTINCT_TRACKED) {
            st.distinctOverflow = true;
            st.distinctSeen.clear();
        }
    }

    private static void trackFreq(ColState st, String key) {
        if (st.freqOverflow) return;
        st.freq.merge(key, 1L, Long::sum);
        if (st.freq.size() > MAX_FREQ_TRACKED) {
            st.freqOverflow = true;
            st.freq.clear();
        }
    }

    FinishedTable finish(List<CardinalityEstimate> cardinalities) {
        boolean dp = privacy.differentialPrivacyEnabled();
        double eps = privacy.effectiveEpsilon();
        int k = privacy.kAnonymityThreshold();
        int maxEnum = privacy.maxEnumCardinality();

        long rawRowCount = exactTotalRowCountOverride != null ? exactTotalRowCountOverride : observedRows;
        long releasedRowCount = dp ? noisedCount(rawRowCount, eps) : rawRowCount;

        List<ColumnStatProfile> colProfiles = new ArrayList<>(states.length);
        List<PiiFinding> findings = new ArrayList<>();
        Set<Integer> suppressedPiiIndices = new HashSet<>();
        int suppressedCount = 0;

        for (int i = 0; i < states.length; i++) {
            ColState st = states[i];
            Optional<PiiFinding> maybePii = PiiClassifier.classifyColumn(table, st.col, st.piiSamples);
            // Immediately discard raw in-memory PII samples after classification
            st.piiSamples.clear();

            DataMasker.MaskStrategy piiStrategy = null;
            if (maybePii.isPresent()) {
                PiiFinding f = maybePii.get();
                findings.add(f);
                piiStrategy = f.strategy();
            }

            long releasedNonNull = dp ? Math.min(releasedRowCount, noisedCount(st.nonNull, eps)) : st.nonNull;
            double nullRate = observedRows > 0
                    ? Math.clamp((double) (observedRows - st.nonNull) / observedRows, 0.0, 1.0)
                    : 0.0;
            if (dp && observedRows > 0) {
                nullRate = Math.clamp(nullRate + DifferentialPrivacy.laplaceNoise(1.0 / observedRows, eps, rng), 0.0, 1.0);
            }
            nullRate = round4(nullRate);

            long rawDistinct = st.distinctOverflow ? MAX_DISTINCT_TRACKED : st.distinctSeen.size();
            long releasedDistinct = dp ? noisedCount(rawDistinct, eps) : rawDistinct;
            st.distinctSeen.clear();

            Double zeroRate = null;
            Double min = null, max = null, mean = null, stdDev = null;
            List<ColumnRuleConfig.QuantilePoint> quantiles = null;
            String recDist = null;
            Double fitScore = null;
            Map<String, Long> categoryCounts = null;
            String minDateStr = null, maxDateStr = null;
            List<Double> dowW = null, monthW = null, hourW = null;
            boolean histSuppressed = false;

            if (st.numeric && st.nonNull > 0 && st.numericReservoir != null) {
                double[] sample = extractFinite(st.numericReservoir, reservoirSize);
                double rawZeroRate = (double) st.zeros / st.nonNull;
                zeroRate = dp
                        ? round4(Math.clamp(rawZeroRate + DifferentialPrivacy.laplaceNoise(1.0 / st.nonNull, eps, rng), 0.0, 1.0))
                        : round4(rawZeroRate);

                if (sample.length >= 2) {
                    boolean hurdle = rawZeroRate >= 0.15 && rawZeroRate < 1.0;
                    double[] active = hurdle ? Arrays.stream(sample).filter(v -> v != 0.0).sorted().toArray() : sample;
                    Arrays.sort(sample);
                    if (active.length >= 2) {
                        double[] qVals = new double[QUANTILE_GRID.length];
                        for (int qi = 0; qi < QUANTILE_GRID.length; qi++) {
                            qVals[qi] = sortedPercentile(active, QUANTILE_GRID[qi]);
                        }
                        if (dp) {
                            // Winsorize outer bounds using exact order statistics (trimming at least max(k, 1%)
                            // from each tail when enough samples exist) so extreme outlier(s) never leak.
                            int trim = Math.max(1, (int) Math.ceil(active.length * 0.01));
                            if (active.length >= k * 3 + 10) {
                                trim = Math.max(trim, k);
                            }
                            trim = Math.min(trim, (active.length - 1) / 3);
                            double pLo = active[trim];
                            double pHi = active[active.length - 1 - trim];
                            double pad = Math.max(0.0, (pHi - pLo) * 0.05);
                            double lo = pLo - pad;
                            double hi = pHi + pad;
                            if (st.rawMin >= 0.0) lo = Math.max(0.0, lo);
                            if (hi <= lo) hi = lo + 1.0;
                            for (int qi = 0; qi < qVals.length; qi++) {
                                qVals[qi] = Math.clamp(qVals[qi], lo, hi);
                            }
                            double smoothSens = Math.max(1e-6, (hi - lo) * Math.min(0.15, 2.0 / Math.max(20.0, active.length)));
                            qVals = DifferentialPrivacy.privatizeQuantiles(qVals, smoothSens, eps, lo, hi, rng);
                        }
                        List<ColumnRuleConfig.QuantilePoint> qList = new ArrayList<>(QUANTILE_GRID.length);
                        for (int qi = 0; qi < QUANTILE_GRID.length; qi++) {
                            qList.add(new ColumnRuleConfig.QuantilePoint(QUANTILE_GRID[qi], round4(qVals[qi])));
                        }
                        quantiles = qList;

                        if (dp) {
                            min = round4(qVals[0]);
                            max = round4(qVals[qVals.length - 1]);
                            double sum = 0.0, sumSq = 0.0;
                            for (double v : qVals) { sum += v; sumSq += v * v; }
                            double m = sum / qVals.length;
                            double sd = Math.sqrt(Math.max(0.0, sumSq / qVals.length - m * m));
                            mean = round4(m);
                            stdDev = round4(sd);
                        } else {
                            min = round4(st.rawMin);
                            max = round4(st.rawMax);
                            mean = round4(st.welfordMean);
                            stdDev = round4(st.nonNull > 1 ? Math.sqrt(st.welfordM2 / (st.nonNull - 1)) : 0.0);
                        }

                        // Fit curve from privatized quantiles when DP enabled so fit cannot leak raw outliers
                        DistributionFitter.FitResult fit;
                        if (dp) {
                            List<EmpiricalQuantileDistribution.Quantile> eqs = new ArrayList<>(qList.size());
                            for (ColumnRuleConfig.QuantilePoint qp : qList) {
                                eqs.add(new EmpiricalQuantileDistribution.Quantile(qp.getP(), qp.getValue()));
                            }
                            fit = DistributionFitter.fitFromQuantiles(eqs, hurdle ? zeroRate : 0.0);
                        } else {
                            fit = DistributionFitter.fitFromSamples(sample, false);
                        }
                        recDist = fit.recommendedDistribution();
                        fitScore = fit.fitScorePct();
                    } else if (!dp) {
                        min = round4(st.rawMin);
                        max = round4(st.rawMax);
                        mean = round4(st.welfordMean);
                        stdDev = 0.0;
                        recDist = "UNIFORM";
                        fitScore = 100.0;
                    }
                } else if (!dp) {
                    min = round4(st.rawMin);
                    max = round4(st.rawMax);
                    mean = round4(st.welfordMean);
                    stdDev = 0.0;
                    recDist = "UNIFORM";
                    fitScore = 100.0;
                }
            } else if (st.temporal && st.nonNull > 0 && st.minDate != null && st.maxDate != null) {
                LocalDate dMin = st.minDate;
                LocalDate dMax = st.maxDate;
                if (piiStrategy == DataMasker.MaskStrategy.DATE_SHIFT) {
                    // Coarsen DOB bounds to full year boundaries so individual birthdays never leak
                    dMin = LocalDate.of(dMin.getYear(), 1, 1);
                    dMax = LocalDate.of(dMax.getYear(), 12, 31);
                } else if (dp) {
                    long s1 = Math.round(Math.clamp(DifferentialPrivacy.laplaceNoise(1.0, eps * 0.5, rng), -14, 14));
                    long s2 = Math.round(Math.clamp(DifferentialPrivacy.laplaceNoise(1.0, eps * 0.5, rng), -14, 14));
                    dMin = dMin.plusDays(s1);
                    dMax = dMax.plusDays(s2);
                    if (dMax.isBefore(dMin)) dMax = dMin;
                }
                minDateStr = dMin.toString();
                maxDateStr = dMax.toString();
                if (st.nonNull >= 50) {
                    dowW = normalizeSeasonal(st.dowCounts, dp, eps, 1.25);
                    monthW = normalizeSeasonal(st.monthCounts, dp, eps, 1.25);
                    if (st.hasTimeComponent) {
                        hourW = normalizeSeasonal(st.hourCounts, dp, eps, 1.35);
                    }
                }
            } else if ((st.text || st.booleanCol) && st.nonNull > 0) {
                boolean isPii = piiStrategy != null;
                if (isPii && privacy.suppressPiiHistograms()) {
                    histSuppressed = true;
                    suppressedPiiIndices.add(i);
                    suppressedCount++;
                } else if (!st.freqOverflow && !st.freq.isEmpty() && st.freq.size() <= maxEnum) {
                    Map<String, Long> privatized = privatizeCounts(st.freq, dp, eps, k);
                    if (!privatized.isEmpty()) {
                        categoryCounts = privatized;
                    }
                } else if (st.freqOverflow || st.freq.size() > maxEnum) {
                    // High-cardinality text — never emit raw values
                    histSuppressed = true;
                }
                st.freq.clear();
            }

            colProfiles.add(new ColumnStatProfile(
                    st.col.name(),
                    st.col.logicalType().name(),
                    releasedNonNull,
                    nullRate,
                    releasedDistinct,
                    zeroRate,
                    min, max, mean, stdDev,
                    quantiles,
                    recDist, fitScore,
                    categoryCounts,
                    minDateStr, maxDateStr,
                    dowW, monthW, hourW,
                    piiStrategy != null ? piiStrategy.name() : null,
                    histSuppressed
            ));
        }

        List<CorrelationEstimate> correlations = computeCorrelations(dp, eps);
        List<NullGroupEstimate> nullGroups = computeNullGroups(k);
        List<CategoricalDepEstimate> catDeps = computeCategoricalDeps(suppressedPiiIndices, colProfiles, dp, eps, k, maxEnum);
        List<TimeSeriesEstimate> timeSeries = computeTimeSeries(dp, eps);

        // Clear all reservoir string buffers before returning
        for (ColState st : states) {
            if (st.catReservoir != null) Arrays.fill(st.catReservoir, null);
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
                timeSeries
        );
        return new FinishedTable(profile, findings, suppressedCount);
    }

    private List<CorrelationEstimate> computeCorrelations(boolean dp, double eps) {
        if (reservoirSize < 30) return List.of();
        List<Integer> candidates = new ArrayList<>();
        for (int i = 0; i < states.length && candidates.size() < MAX_CORR_COLUMNS; i++) {
            ColState st = states[i];
            if (keyColIndices.contains(i)) continue;
            if (st.numericReservoir == null || st.nonNull < 30) continue;
            if (st.numeric && st.rawMax <= st.rawMin) continue;
            if (st.temporal && (st.minDate == null || st.minDate.equals(st.maxDate))) continue;
            candidates.add(i);
        }
        if (candidates.size() < 2) return List.of();

        double[] xs = new double[reservoirSize];
        double[] ys = new double[reservoirSize];
        List<CorrelationEstimate> out = new ArrayList<>();
        for (int a = 0; a < candidates.size(); a++) {
            int ia = candidates.get(a);
            double[] ra = states[ia].numericReservoir;
            for (int b = a + 1; b < candidates.size(); b++) {
                int ib = candidates.get(b);
                double[] rb = states[ib].numericReservoir;
                int n = 0;
                for (int r = 0; r < reservoirSize; r++) {
                    if (Double.isFinite(ra[r]) && Double.isFinite(rb[r])) {
                        xs[n] = ra[r];
                        ys[n] = rb[r];
                        n++;
                    }
                }
                if (n < 30) continue;
                double estR = StatisticalFidelityMonitor.estimateGaussianCorrelation(xs, ys, n);
                if (!Double.isFinite(estR)) continue;
                if (dp) {
                    estR = Math.clamp(estR + DifferentialPrivacy.laplaceNoise(2.0 / n, eps, rng), -0.98, 0.98);
                }
                if (Math.abs(estR) >= 0.25) {
                    out.add(new CorrelationEstimate(states[ia].col.name(), states[ib].col.name(), estR, n, false));
                }
            }
        }
        out.sort(Comparator.comparingDouble((CorrelationEstimate c) -> Math.abs(c.r())).reversed());
        return out;
    }

    private List<NullGroupEstimate> computeNullGroups(int k) {
        if (reservoirSize < Math.max(20, k)) return List.of();
        List<Integer> nullable = new ArrayList<>();
        for (int i = 0; i < states.length; i++) {
            ColState st = states[i];
            if (!st.col.nullable() || keyColIndices.contains(i)) continue;
            int nulls = st.nullBits.cardinality();
            double rate = (double) nulls / reservoirSize;
            if (nulls >= Math.max(5, k) && rate >= 0.02 && rate <= 0.98) {
                nullable.add(i);
            }
        }
        int m = nullable.size();
        if (m < 2) return List.of();

        int[] parent = new int[m];
        for (int i = 0; i < m; i++) parent[i] = i;
        double[][] jaccard = new double[m][m];
        int[][] inter = new int[m][m];
        int minSupport = Math.max(5, k);

        for (int a = 0; a < m; a++) {
            BitSet ba = states[nullable.get(a)].nullBits;
            int ca = ba.cardinality();
            for (int b = a + 1; b < m; b++) {
                BitSet bb = states[nullable.get(b)].nullBits;
                BitSet copy = (BitSet) ba.clone();
                copy.and(bb);
                int both = copy.cardinality();
                int union = ca + bb.cardinality() - both;
                if (both >= minSupport && union > 0) {
                    double j = (double) both / union;
                    jaccard[a][b] = jaccard[b][a] = j;
                    inter[a][b] = inter[b][a] = both;
                    if (j >= 0.85) {
                        union(parent, a, b);
                    }
                }
            }
        }

        Map<Integer, List<Integer>> groups = new LinkedHashMap<>();
        for (int i = 0; i < m; i++) {
            groups.computeIfAbsent(find(parent, i), x -> new ArrayList<>()).add(i);
        }

        List<NullGroupEstimate> out = new ArrayList<>();
        for (List<Integer> members : groups.values()) {
            if (members.size() < 2) continue;
            List<String> names = new ArrayList<>(members.size());
            BitSet allNull = null;
            for (int idx : members) {
                ColState st = states[nullable.get(idx)];
                names.add(st.col.name());
                if (allNull == null) allNull = (BitSet) st.nullBits.clone();
                else allNull.and(st.nullBits);
            }
            double minJ = 1.0;
            for (int a = 0; a < members.size(); a++) {
                for (int b = a + 1; b < members.size(); b++) {
                    double j = jaccard[members.get(a)][members.get(b)];
                    if (j > 0.0) minJ = Math.min(minJ, j);
                }
            }
            int support = allNull != null ? allNull.cardinality() : 0;
            if (support >= minSupport) {
                out.add(new NullGroupEstimate(names, (double) support / reservoirSize, minJ, support));
            }
        }
        return out;
    }

    private List<CategoricalDepEstimate> computeCategoricalDeps(
            Set<Integer> suppressedPiiIndices,
            List<ColumnStatProfile> colProfiles,
            boolean dp,
            double eps,
            int k,
            int maxEnum
    ) {
        if (reservoirSize < Math.max(40, k * 4)) return List.of();
        int capEnum = Math.min(12, maxEnum);
        List<Integer> cats = new ArrayList<>();
        for (int i = 0; i < states.length && cats.size() < MAX_CAT_DEP_COLUMNS; i++) {
            if (keyColIndices.contains(i) || suppressedPiiIndices.contains(i)) continue;
            ColState st = states[i];
            if (st.catReservoir == null) continue;
            ColumnStatProfile cp = colProfiles.get(i);
            if (cp.histogramSuppressed() || cp.categoryCounts() == null) continue;
            int card = cp.categoryCounts().size();
            if (card >= 2 && card <= capEnum) {
                cats.add(i);
            }
        }
        if (cats.size() < 2) return List.of();

        List<CategoricalDepEstimate> out = new ArrayList<>();
        for (int a = 0; a < cats.size(); a++) {
            int ia = cats.get(a);
            for (int b = a + 1; b < cats.size(); b++) {
                int ib = cats.get(b);
                CategoricalDepEstimate est = testCategoricalPair(ia, ib, colProfiles, dp, eps, k);
                if (est != null) out.add(est);
            }
        }
        out.sort(Comparator.comparingDouble(CategoricalDepEstimate::cramersV).reversed());
        return out;
    }

    private CategoricalDepEstimate testCategoricalPair(
            int ia, int ib, List<ColumnStatProfile> colProfiles, boolean dp, double eps, int k
    ) {
        String[] ra = states[ia].catReservoir;
        String[] rb = states[ib].catReservoir;
        Set<String> allowedA = colProfiles.get(ia).categoryCounts().keySet();
        Set<String> allowedB = colProfiles.get(ib).categoryCounts().keySet();

        Map<String, Map<String, Long>> tableAB = new LinkedHashMap<>();
        Map<String, Long> rowSums = new LinkedHashMap<>();
        Map<String, Long> colSums = new LinkedHashMap<>();
        long n = 0L;
        for (int r = 0; r < reservoirSize; r++) {
            String va = ra[r];
            String vb = rb[r];
            if (va == null || vb == null) continue;
            if (!allowedA.contains(va) || !allowedB.contains(vb)) continue;
            tableAB.computeIfAbsent(va, x -> new LinkedHashMap<>()).merge(vb, 1L, Long::sum);
            rowSums.merge(va, 1L, Long::sum);
            colSums.merge(vb, 1L, Long::sum);
            n++;
        }
        if (n < Math.max(40, k * 4) || rowSums.size() < 2 || colSums.size() < 2) return null;

        double chi2 = 0.0;
        for (Map.Entry<String, Long> re : rowSums.entrySet()) {
            Map<String, Long> row = tableAB.get(re.getKey());
            for (Map.Entry<String, Long> ce : colSums.entrySet()) {
                long obs = row.getOrDefault(ce.getKey(), 0L);
                double exp = (double) re.getValue() * ce.getValue() / n;
                if (exp > 0.0) {
                    double diff = obs - exp;
                    chi2 += (diff * diff) / exp;
                }
            }
        }
        int minDim = Math.min(rowSums.size() - 1, colSums.size() - 1);
        double v = Math.sqrt(chi2 / (n * minDim));
        if (!Double.isFinite(v) || v < 0.30) return null;

        // Direct from lower-cardinality column to higher-cardinality column (tie-break by name)
        int givenIdx = ia;
        int targetIdx = ib;
        if (colSums.size() < rowSums.size()
                || (colSums.size() == rowSums.size()
                && states[ib].col.name().compareToIgnoreCase(states[ia].col.name()) < 0)) {
            givenIdx = ib;
            targetIdx = ia;
        }

        Map<String, Map<String, Long>> rawDirected = new LinkedHashMap<>();
        String[] rg = states[givenIdx].catReservoir;
        String[] rt = states[targetIdx].catReservoir;
        Set<String> allowedG = colProfiles.get(givenIdx).categoryCounts().keySet();
        Set<String> allowedT = colProfiles.get(targetIdx).categoryCounts().keySet();
        for (int r = 0; r < reservoirSize; r++) {
            String vg = rg[r];
            String vt = rt[r];
            if (vg == null || vt == null || !allowedG.contains(vg) || !allowedT.contains(vt)) continue;
            rawDirected.computeIfAbsent(vg, x -> new LinkedHashMap<>()).merge(vt, 1L, Long::sum);
        }

        Map<String, Map<String, Long>> released = new LinkedHashMap<>();
        for (Map.Entry<String, Map<String, Long>> e : rawDirected.entrySet()) {
            long total = 0L;
            for (long c : e.getValue().values()) total += c;
            if (total < k) continue; // never release conditioning key below k
            Map<String, Long> priv = privatizeCounts(e.getValue(), dp, eps, k);
            if (!priv.isEmpty()) released.put(e.getKey(), priv);
        }
        if (released.size() < 2) return null;

        return new CategoricalDepEstimate(
                List.of(states[givenIdx].col.name()),
                states[targetIdx].col.name(),
                released,
                v,
                dp ? noisedCount(n, eps) : n
        );
    }

    private List<TimeSeriesEstimate> computeTimeSeries(boolean dp, double eps) {
        if (reservoirPartHash == null || reservoirOrderKey == null || reservoirSize < 40) return List.of();
        Map<Long, List<Integer>> byPart = new LinkedHashMap<>();
        for (int r = 0; r < reservoirSize; r++) {
            if (reservoirPartHash[r] == Long.MIN_VALUE || !Double.isFinite(reservoirOrderKey[r])) continue;
            byPart.computeIfAbsent(reservoirPartHash[r], x -> new ArrayList<>()).add(r);
        }
        if (byPart.isEmpty()) return List.of();
        for (List<Integer> idxs : byPart.values()) {
            if (idxs.size() >= 2) {
                idxs.sort(Comparator.comparingDouble(r -> reservoirOrderKey[r]));
            }
        }

        String partColName = states[partitionColIdx].col.name();
        List<TimeSeriesEstimate> out = new ArrayList<>();
        for (int i = 0; i < states.length; i++) {
            ColState st = states[i];
            if (!st.numeric || keyColIndices.contains(i) || st.numericReservoir == null) continue;
            double[] vals = st.numericReservoir;
            double sumX = 0, sumY = 0, sumXX = 0, sumYY = 0, sumXY = 0, sumDelta = 0;
            int pairs = 0;
            for (List<Integer> idxs : byPart.values()) {
                if (idxs.size() < 3) continue;
                for (int t = 1; t < idxs.size(); t++) {
                    double prev = vals[idxs.get(t - 1)];
                    double cur = vals[idxs.get(t)];
                    if (!Double.isFinite(prev) || !Double.isFinite(cur)) continue;
                    sumX += prev; sumY += cur;
                    sumXX += prev * prev; sumYY += cur * cur; sumXY += prev * cur;
                    sumDelta += (cur - prev);
                    pairs++;
                }
            }
            if (pairs < 25) continue;
            double mx = sumX / pairs;
            double my = sumY / pairs;
            double vx = sumXX / pairs - mx * mx;
            double vy = sumYY / pairs - my * my;
            if (vx <= 1e-9 || vy <= 1e-9) continue;
            double phi = (sumXY / pairs - mx * my) / Math.sqrt(vx * vy);
            if (!Double.isFinite(phi)) continue;
            if (dp) {
                phi = Math.clamp(phi + DifferentialPrivacy.laplaceNoise(2.0 / pairs, eps, rng), -0.98, 0.98);
            }
            if (Math.abs(phi) < 0.45) continue;
            double meanDelta = sumDelta / pairs;
            double residVar = Math.max(0.0, vy * (1.0 - phi * phi));
            double shock = Math.sqrt(residVar);
            out.add(new TimeSeriesEstimate(
                    st.col.name(), partColName, phi, round4(meanDelta), round4(shock),
                    dp ? noisedCount(pairs, eps) : pairs
            ));
        }
        return out;
    }

    private Map<String, Long> privatizeCounts(Map<String, Long> raw, boolean dp, double eps, int k) {
        if (dp) {
            return DifferentialPrivacy.privatizeHistogram(raw, eps, k, StatisticalProfile.SUPPRESSED_BUCKET, rng);
        }
        Map<String, Long> out = new LinkedHashMap<>();
        long other = 0L;
        List<Map.Entry<String, Long>> sorted = new ArrayList<>(raw.entrySet());
        sorted.sort(Map.Entry.<String, Long>comparingByValue().reversed());
        for (Map.Entry<String, Long> e : sorted) {
            long c = e.getValue() == null ? 0L : e.getValue();
            if (c < k) other += c;
            else out.put(e.getKey(), c);
        }
        if (other >= k) out.put(StatisticalProfile.SUPPRESSED_BUCKET, other);
        return out;
    }

    private List<Double> normalizeSeasonal(long[] counts, boolean dp, double eps, double minRatio) {
        double[] vals = new double[counts.length];
        double sum = 0.0;
        for (int i = 0; i < counts.length; i++) {
            double c = counts[i];
            if (dp) c = Math.max(0.0, c + DifferentialPrivacy.laplaceNoise(1.0, eps, rng));
            vals[i] = c;
            sum += c;
        }
        if (sum <= 0.0) return null;
        double mean = sum / vals.length;
        double min = Double.POSITIVE_INFINITY;
        double max = 0.0;
        List<Double> out = new ArrayList<>(vals.length);
        for (double v : vals) {
            double w = round2(v / mean);
            out.add(w);
            if (w < min) min = w;
            if (w > max) max = w;
        }
        if (max <= 0.0) return null;
        double ratio = min > 0.0 ? max / min : Double.POSITIVE_INFINITY;
        return ratio >= minRatio ? out : null;
    }

    private long noisedCount(long raw, double eps) {
        return Math.max(0L, Math.round(raw + DifferentialPrivacy.laplaceNoise(1.0, eps, rng)));
    }

    private static double[] extractFinite(double[] src, int len) {
        double[] tmp = new double[len];
        int n = 0;
        for (int i = 0; i < len; i++) {
            if (Double.isFinite(src[i])) tmp[n++] = src[i];
        }
        return Arrays.copyOf(tmp, n);
    }

    private static Double toDouble(Object raw) {
        if (raw instanceof Number n) return n.doubleValue();
        String s = raw.toString().trim().replace(",", "");
        if (s.isEmpty()) return null;
        try {
            return new BigDecimal(s).doubleValue();
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static LocalDateTime toDateTime(Object raw) {
        if (raw instanceof LocalDateTime ldt) return ldt;
        if (raw instanceof LocalDate d) return d.atStartOfDay();
        if (raw instanceof OffsetDateTime odt) return odt.toLocalDateTime();
        if (raw instanceof Instant inst) return LocalDateTime.ofInstant(inst, ZoneOffset.UTC);
        if (raw instanceof Timestamp ts) return ts.toLocalDateTime();
        if (raw instanceof java.sql.Date sd) return sd.toLocalDate().atStartOfDay();
        if (raw instanceof java.util.Date ud) return LocalDateTime.ofInstant(ud.toInstant(), ZoneOffset.UTC);
        String s = raw.toString().trim();
        if (s.isEmpty()) return null;
        if (s.endsWith("Z") || (s.length() > 19 && (s.charAt(s.length() - 6) == '+' || s.charAt(s.length() - 6) == '-'))) {
            try { return OffsetDateTime.parse(s).toLocalDateTime(); } catch (DateTimeParseException ignored) {}
        }
        for (DateTimeFormatter f : EXTRA_TS_FORMATS) {
            try { return LocalDateTime.parse(s, f); } catch (DateTimeParseException ignored) {}
        }
        for (DateTimeFormatter f : EXTRA_DATE_FORMATS) {
            try { return LocalDate.parse(s, f).atStartOfDay(); } catch (DateTimeParseException ignored) {}
        }
        return null;
    }

    private static String toBoolString(Object raw) {
        if (raw instanceof Boolean b) return b ? "true" : "false";
        String s = raw.toString().trim().toLowerCase(Locale.ROOT);
        return (s.equals("true") || s.equals("1") || s.equals("t") || s.equals("yes") || s.equals("y")) ? "true" : "false";
    }

    private static long hash64(String s) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(s.getBytes(StandardCharsets.UTF_8));
            long h = 0L;
            for (int i = 0; i < 8; i++) h = (h << 8) | (d[i] & 0xFFL);
            return h == Long.MIN_VALUE ? 0L : h;
        } catch (NoSuchAlgorithmException e) {
            return s.hashCode();
        }
    }

    private static int find(int[] p, int x) {
        while (p[x] != x) { p[x] = p[p[x]]; x = p[x]; }
        return x;
    }

    private static void union(int[] p, int a, int b) {
        int ra = find(p, a), rb = find(p, b);
        if (ra != rb) p[rb] = ra;
    }

    private static double sortedPercentile(double[] sorted, double p) {
        if (sorted.length == 0) return 0.0;
        if (sorted.length == 1) return sorted[0];
        double clamped = Math.clamp(p, 0.0, 1.0);
        double pos = clamped * (sorted.length - 1);
        int lo = (int) Math.floor(pos);
        int hi = Math.min(sorted.length - 1, lo + 1);
        double frac = pos - lo;
        return sorted[lo] * (1.0 - frac) + sorted[hi] * frac;
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    private static double round4(double v) {
        return Math.round(v * 10000.0) / 10000.0;
    }
}
