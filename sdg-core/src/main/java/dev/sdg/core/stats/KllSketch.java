package dev.sdg.core.stats;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import dev.sdg.core.api.PublicApi;
import tools.jackson.databind.json.JsonMapper;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.SplittableRandom;

/**
 * Deterministic, mergeable Karnin-Lang-Liberty (KLL) quantile sketch for bounded-memory
 * streaming quantile estimation and stateless shard reduction.
 */
@PublicApi
public final class KllSketch {

    public static final int DEFAULT_K = 200;
    public static final int MIN_K = 8;
    private static final byte[] MAGIC = "KLL1".getBytes(StandardCharsets.US_ASCII);
    private static final long DEFAULT_SEED = 0x9E3779B97F4A7C15L;
    private static final JsonMapper JSON_MAPPER = JsonMapper.builder().build();

    private final int k;
    private final long seed;
    private SplittableRandom rng;
    private final List<DoubleBuffer> levels = new ArrayList<>();
    private long count;
    private double min = Double.POSITIVE_INFINITY;
    private double max = Double.NEGATIVE_INFINITY;

    public KllSketch() {
        this(DEFAULT_K, DEFAULT_SEED);
    }

    public KllSketch(int k) {
        this(k, DEFAULT_SEED);
    }

    public KllSketch(int k, long seed) {
        if (k < MIN_K) {
            throw new IllegalArgumentException("k must be >= " + MIN_K + ", got " + k);
        }
        this.k = k;
        this.seed = seed;
        this.rng = new SplittableRandom(seed);
        this.levels.add(new DoubleBuffer(Math.max(8, k)));
    }

    public void add(double value) {
        if (!Double.isFinite(value)) {
            return;
        }
        count++;
        if (value < min) min = value;
        if (value > max) max = value;
        levels.getFirst().add(value);
        if (levels.getFirst().size > levelCapacity(0)) {
            compactFrom(0);
        }
    }

    public void merge(KllSketch other) {
        if (other == null || other.count == 0L) {
            return;
        }
        this.count += other.count;
        if (other.min < this.min) this.min = other.min;
        if (other.max > this.max) this.max = other.max;
        while (this.levels.size() < other.levels.size()) {
            this.levels.add(new DoubleBuffer(8));
        }
        for (int h = 0; h < other.levels.size(); h++) {
            DoubleBuffer src = other.levels.get(h);
            DoubleBuffer dst = this.levels.get(h);
            for (int i = 0; i < src.size; i++) {
                dst.add(src.data[i]);
            }
        }
        compactAll();
    }

    public double quantile(double p) {
        validateProbability(p);
        if (count == 0L) {
            return Double.NaN;
        }
        return quantiles(new double[]{p})[0];
    }

    public double[] quantiles(double[] ps) {
        Objects.requireNonNull(ps, "ps must not be null");
        for (double p : ps) {
            validateProbability(p);
        }
        double[] out = new double[ps.length];
        if (count == 0L) {
            Arrays.fill(out, Double.NaN);
            return out;
        }
        if (min == max) {
            Arrays.fill(out, min);
            return out;
        }
        List<WeightedValue> items = collectSortedItems();
        long totalWeight = 0L;
        for (WeightedValue item : items) {
            totalWeight += item.weight;
        }
        if (totalWeight == 0L) {
            Arrays.fill(out, Double.NaN);
            return out;
        }
        for (int qi = 0; qi < ps.length; qi++) {
            double p = ps[qi];
            if (p <= 0.0) {
                out[qi] = min;
                continue;
            }
            if (p >= 1.0) {
                out[qi] = max;
                continue;
            }
            double targetRank = p * totalWeight;
            long cum = 0L;
            double picked = max;
            for (WeightedValue item : items) {
                cum += item.weight;
                if (cum >= targetRank) {
                    picked = item.value;
                    break;
                }
            }
            out[qi] = Math.clamp(picked, min, max);
        }
        return out;
    }

    public long count() {
        return count;
    }

    public double min() {
        return count == 0L ? Double.NaN : min;
    }

    public double max() {
        return count == 0L ? Double.NaN : max;
    }

    public int k() {
        return k;
    }

    public byte[] toBytes() {
        int totalDoubles = 0;
        for (DoubleBuffer buf : levels) {
            totalDoubles += buf.size;
        }
        int capacity = 4 + 4 + 4 + 8 + 8 + 8 + 8 + 4 + (levels.size() * 4) + (totalDoubles * 8);
        ByteBuffer bb = ByteBuffer.allocate(capacity);
        bb.put(MAGIC);
        bb.putInt(1);
        bb.putInt(k);
        bb.putLong(seed);
        bb.putLong(count);
        bb.putDouble(min);
        bb.putDouble(max);
        bb.putInt(levels.size());
        for (DoubleBuffer buf : levels) {
            bb.putInt(buf.size);
            for (int i = 0; i < buf.size; i++) {
                bb.putDouble(buf.data[i]);
            }
        }
        return bb.array();
    }

    public static KllSketch fromBytes(byte[] bytes) {
        Objects.requireNonNull(bytes, "bytes must not be null");
        if (bytes.length < 48) {
            throw new IllegalArgumentException("Invalid KLL byte payload: too short");
        }
        ByteBuffer bb = ByteBuffer.wrap(bytes);
        byte[] magic = new byte[4];
        bb.get(magic);
        if (!Arrays.equals(magic, MAGIC)) {
            throw new IllegalArgumentException("Invalid KLL byte payload magic header");
        }
        int version = bb.getInt();
        if (version != 1) {
            throw new IllegalArgumentException("Unsupported KLL payload version: " + version);
        }
        int k = bb.getInt();
        long seed = bb.getLong();
        long count = bb.getLong();
        double min = bb.getDouble();
        double max = bb.getDouble();
        int numLevels = bb.getInt();
        if (numLevels < 1 || numLevels > 64 || count < 0L) {
            throw new IllegalArgumentException("Invalid KLL metadata in payload");
        }
        KllSketch sketch = new KllSketch(k, seed);
        sketch.levels.clear();
        sketch.count = count;
        sketch.min = min;
        sketch.max = max;
        for (int h = 0; h < numLevels; h++) {
            if (bb.remaining() < 4) {
                throw new IllegalArgumentException("Truncated KLL level header");
            }
            int size = bb.getInt();
            if (size < 0 || bb.remaining() < (long) size * 8L) {
                throw new IllegalArgumentException("Truncated KLL level data");
            }
            DoubleBuffer buf = new DoubleBuffer(Math.max(8, size));
            for (int i = 0; i < size; i++) {
                buf.add(bb.getDouble());
            }
            sketch.levels.add(buf);
        }
        return sketch;
    }

    public String toJson() {
        List<double[]> levelArrays = new ArrayList<>(levels.size());
        for (DoubleBuffer buf : levels) {
            levelArrays.add(Arrays.copyOf(buf.data, buf.size));
        }
        Snapshot snap = new Snapshot(k, count, count == 0L ? null : min, count == 0L ? null : max, seed, levelArrays);
        return JSON_MAPPER.writeValueAsString(snap);
    }

    public static KllSketch fromJson(String json) {
        if (json == null || json.isBlank()) {
            throw new IllegalArgumentException("KLL JSON must not be blank");
        }
        Snapshot snap = JSON_MAPPER.readValue(json, Snapshot.class);
        KllSketch sketch = new KllSketch(snap.k() > 0 ? snap.k() : DEFAULT_K, snap.seed());
        sketch.levels.clear();
        sketch.count = Math.max(0L, snap.count());
        sketch.min = snap.min() != null ? snap.min() : Double.POSITIVE_INFINITY;
        sketch.max = snap.max() != null ? snap.max() : Double.NEGATIVE_INFINITY;
        if (snap.levels() == null || snap.levels().isEmpty()) {
            sketch.levels.add(new DoubleBuffer(8));
        } else {
            for (double[] arr : snap.levels()) {
                DoubleBuffer buf = new DoubleBuffer(arr == null ? 8 : Math.max(8, arr.length));
                if (arr != null) {
                    for (double v : arr) {
                        buf.add(v);
                    }
                }
                sketch.levels.add(buf);
            }
        }
        return sketch;
    }

    private void compactAll() {
        for (int h = 0; h < levels.size(); h++) {
            if (levels.get(h).size > levelCapacity(h)) {
                compactOneLevel(h);
            }
        }
    }

    private void compactFrom(int startLevel) {
        for (int h = startLevel; h < levels.size(); h++) {
            if (levels.get(h).size <= levelCapacity(h)) {
                break;
            }
            compactOneLevel(h);
        }
    }

    private void compactOneLevel(int h) {
        DoubleBuffer buf = levels.get(h);
        int m = buf.size;
        if (m < 2) {
            return;
        }
        Arrays.sort(buf.data, 0, m);
        if (h + 1 >= levels.size()) {
            levels.add(new DoubleBuffer(Math.max(8, k)));
        }
        DoubleBuffer next = levels.get(h + 1);
        int evenCount = m & ~1;
        int offset = rng.nextInt(2);
        for (int i = offset; i < evenCount; i += 2) {
            next.add(buf.data[i]);
        }
        if ((m & 1) == 1) {
            buf.data[0] = buf.data[m - 1];
            buf.size = 1;
        } else {
            buf.size = 0;
        }
    }

    private int levelCapacity(int level) {
        int depth = levels.size() - 1 - level;
        double scaled = k * Math.pow(2.0 / 3.0, Math.max(0, depth));
        return Math.max(2, (int) Math.ceil(scaled));
    }

    private List<WeightedValue> collectSortedItems() {
        int totalItems = 0;
        for (DoubleBuffer buf : levels) {
            totalItems += buf.size;
        }
        List<WeightedValue> items = new ArrayList<>(totalItems);
        for (int h = 0; h < levels.size(); h++) {
            long weight = 1L << Math.min(62, h);
            DoubleBuffer buf = levels.get(h);
            for (int i = 0; i < buf.size; i++) {
                items.add(new WeightedValue(buf.data[i], weight));
            }
        }
        items.sort(Comparator.comparingDouble(WeightedValue::value));
        return items;
    }

    private static void validateProbability(double p) {
        if (!Double.isFinite(p) || p < 0.0 || p > 1.0) {
            throw new IllegalArgumentException("Probability p must be finite and in [0, 1], got " + p);
        }
    }

    private record WeightedValue(double value, long weight) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonIgnoreProperties(ignoreUnknown = true)
    private record Snapshot(
            int k,
            long count,
            Double min,
            Double max,
            long seed,
            List<double[]> levels
    ) {}

    private static final class DoubleBuffer {
        double[] data;
        int size;

        DoubleBuffer(int initialCap) {
            this.data = new double[Math.max(4, initialCap)];
        }

        void add(double v) {
            if (size == data.length) {
                data = Arrays.copyOf(data, data.length * 2);
            }
            data[size++] = v;
        }
    }
}
