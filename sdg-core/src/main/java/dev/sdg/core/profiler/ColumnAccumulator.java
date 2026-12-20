package dev.sdg.core.profiler;

import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.LogicalType;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.random.RandomGenerator;

/**
 * Bounded-memory streaming accumulator for a single table column.
 * <p>
 * Tracks online exact counts, Welford numeric moments, temporal bounds and seasonality histograms,
 * bounded distinct/frequency maps, an Algorithm-R text sample reservoir for content-based PII
 * classification, and table-reservoir-aligned buffers for downstream quantile and dependency
 * estimation.
 */
final class ColumnAccumulator {

    static final int MAX_DISTINCT_TRACKED = 10_000;
    private static final int MAX_FREQ_TRACKED = 256;
    private static final int MAX_CATEGORY_VALUE_LEN = 80;
    private static final int MAX_PII_SAMPLES = 200;

    private final ColumnDef col;
    private final boolean numeric;
    private final boolean temporal;
    private final boolean text;
    private final boolean booleanCol;

    private long nonNull = 0L;
    private long zeros = 0L;
    private double rawMin = Double.POSITIVE_INFINITY;
    private double rawMax = Double.NEGATIVE_INFINITY;
    private double welfordMean = 0.0;
    private double welfordM2 = 0.0;

    private LocalDate minDate;
    private LocalDate maxDate;
    private final long[] dowCounts = new long[7];
    private final long[] monthCounts = new long[12];
    private final long[] hourCounts = new long[24];
    private boolean hasTimeComponent = false;

    private final Set<String> distinctSeen = new HashSet<>();
    private boolean distinctOverflow = false;
    private final Map<String, Long> freq = new LinkedHashMap<>();
    private boolean freqOverflow = false;
    private final List<String> piiSamples = new ArrayList<>();

    // Reservoir-aligned buffers (length = reservoirCap when used)
    private final BitSet nullBits;
    private final double[] numericReservoir;
    private final String[] catReservoir;

    ColumnAccumulator(ColumnDef col, int reservoirCap) {
        this.col = col;
        LogicalType lt = col.logicalType();
        this.numeric = lt == LogicalType.INTEGER || lt == LogicalType.BIGINT
                || lt == LogicalType.DECIMAL || lt == LogicalType.DOUBLE;
        this.temporal = lt == LogicalType.DATE || lt == LogicalType.TIMESTAMP;
        this.text = lt == LogicalType.STRING || lt == LogicalType.CHAR || lt == LogicalType.CLOB;
        this.booleanCol = lt == LogicalType.BOOLEAN;
        this.nullBits = new BitSet(reservoirCap);
        this.numericReservoir = (numeric || temporal) ? new double[reservoirCap] : null;
        if (this.numericReservoir != null) Arrays.fill(this.numericReservoir, Double.NaN);
        this.catReservoir = (text || booleanCol) ? new String[reservoirCap] : null;
    }

    /**
     * Observes one cell value at table row index {@code rowIdx} and reservoir {@code slot}
     * ({@code -1} when the row was not admitted to the table reservoir).
     *
     * @return the fractional epoch-day order key when this column is temporal and parsed cleanly,
     *         otherwise {@link Double#NaN}
     */
    double observe(Object raw, int slot, long rowIdx, RandomGenerator rng) {
        if (raw instanceof String s) {
            if (s.isEmpty() || "NULL".equalsIgnoreCase(s.trim())) raw = null;
        }
        if (raw == null) {
            recordNull(slot);
            return Double.NaN;
        }

        if (slot >= 0) nullBits.set(slot, false);
        nonNull++;

        if (numeric) {
            observeNumeric(raw, slot);
            return Double.NaN;
        }
        if (temporal) {
            return observeTemporal(raw, slot);
        }
        if (booleanCol) {
            observeBoolean(raw, slot);
            return Double.NaN;
        }
        observeTextOrOther(raw, slot, rowIdx, rng);
        return Double.NaN;
    }

    private void recordNull(int slot) {
        if (slot >= 0) {
            nullBits.set(slot, true);
            if (numericReservoir != null) numericReservoir[slot] = Double.NaN;
            if (catReservoir != null) catReservoir[slot] = null;
        }
    }

    private void observeNumeric(Object raw, int slot) {
        Double num = ProfilerValueParser.toDouble(raw);
        if (num != null && Double.isFinite(num)) {
            double v = num;
            if (v == 0.0) zeros++;
            if (v < rawMin) rawMin = v;
            if (v > rawMax) rawMax = v;
            double delta = v - welfordMean;
            welfordMean += delta / nonNull;
            welfordM2 += delta * (v - welfordMean);
            trackDistinct(Long.toString(Double.doubleToLongBits(v)));
            if (slot >= 0 && numericReservoir != null) numericReservoir[slot] = v;
        } else {
            nonNull--;
            if (slot >= 0) {
                nullBits.set(slot, true);
                if (numericReservoir != null) numericReservoir[slot] = Double.NaN;
            }
        }
    }

    private double observeTemporal(Object raw, int slot) {
        LocalDateTime ldt = ProfilerValueParser.toDateTime(raw);
        if (ldt != null) {
            LocalDate d = ldt.toLocalDate();
            if (minDate == null || d.isBefore(minDate)) minDate = d;
            if (maxDate == null || d.isAfter(maxDate)) maxDate = d;
            dowCounts[d.getDayOfWeek().getValue() - 1]++;
            monthCounts[d.getMonthValue() - 1]++;
            if (col.logicalType() == LogicalType.TIMESTAMP) {
                hourCounts[ldt.getHour()]++;
                if (ldt.getHour() != 0 || ldt.getMinute() != 0 || ldt.getSecond() != 0) {
                    hasTimeComponent = true;
                }
            }
            double epochDay = d.toEpochDay() + (ldt.toLocalTime().toSecondOfDay() / 86400.0);
            trackDistinct(d.toString());
            if (slot >= 0 && numericReservoir != null) numericReservoir[slot] = epochDay;
            return epochDay;
        } else {
            nonNull--;
            if (slot >= 0) {
                nullBits.set(slot, true);
                if (numericReservoir != null) numericReservoir[slot] = Double.NaN;
            }
            return Double.NaN;
        }
    }

    private void observeBoolean(Object raw, int slot) {
        String norm = ProfilerValueParser.toBoolString(raw);
        trackDistinct(norm);
        trackFreq(norm);
        if (slot >= 0 && catReservoir != null) catReservoir[slot] = norm;
    }

    private void observeTextOrOther(Object raw, int slot, long rowIdx, RandomGenerator rng) {
        String s = raw.toString().trim();
        if (s.isEmpty()) {
            nonNull--;
            if (slot >= 0) {
                nullBits.set(slot, true);
                if (catReservoir != null) catReservoir[slot] = null;
            }
            return;
        }
        trackDistinct(s);
        if (text) {
            if (piiSamples.size() < MAX_PII_SAMPLES) {
                piiSamples.add(s);
            } else if (rowIdx > 0) {
                long pick = rng.nextLong(rowIdx + 1);
                if (pick < MAX_PII_SAMPLES) piiSamples.set((int) pick, s);
            }
        }
        if (s.length() <= MAX_CATEGORY_VALUE_LEN) {
            trackFreq(s);
        } else {
            freqOverflow = true;
        }
        if (slot >= 0 && catReservoir != null) {
            catReservoir[slot] = freqOverflow ? null : s;
        }
    }

    private void trackDistinct(String key) {
        if (distinctOverflow) return;
        distinctSeen.add(key);
        if (distinctSeen.size() > MAX_DISTINCT_TRACKED) {
            distinctOverflow = true;
            distinctSeen.clear();
        }
    }

    private void trackFreq(String key) {
        if (freqOverflow) return;
        freq.merge(key, 1L, Long::sum);
        if (freq.size() > MAX_FREQ_TRACKED) {
            freqOverflow = true;
            freq.clear();
        }
    }

    ColumnDef col() { return col; }
    boolean isNumeric() { return numeric; }
    boolean isTemporal() { return temporal; }
    boolean isText() { return text; }
    boolean isBooleanCol() { return booleanCol; }

    long nonNull() { return nonNull; }
    long zeros() { return zeros; }
    double rawMin() { return rawMin; }
    double rawMax() { return rawMax; }
    double welfordMean() { return welfordMean; }
    double welfordM2() { return welfordM2; }

    LocalDate minDate() { return minDate; }
    LocalDate maxDate() { return maxDate; }
    long[] dowCounts() { return dowCounts; }
    long[] monthCounts() { return monthCounts; }
    long[] hourCounts() { return hourCounts; }
    boolean hasTimeComponent() { return hasTimeComponent; }

    long distinctCount() { return distinctOverflow ? MAX_DISTINCT_TRACKED : distinctSeen.size(); }
    Map<String, Long> freq() { return freq; }
    boolean freqOverflow() { return freqOverflow; }
    List<String> piiSamples() { return piiSamples; }

    BitSet nullBits() { return nullBits; }
    double[] numericReservoir() { return numericReservoir; }
    String[] catReservoir() { return catReservoir; }

    void clearPiiSamples() { piiSamples.clear(); }
    void clearDistinct() { distinctSeen.clear(); }
    void clearFrequencies() { freq.clear(); }

    void clearCatReservoir() {
        if (catReservoir != null) Arrays.fill(catReservoir, null);
    }
}
