package dev.sdg.core.generator;

import java.util.random.RandomGenerator;

/**
 * Zero-allocation, counter-based SplitMix64 + Stafford Mix13 PRNG supporting O(1) deterministic
 * reseeding per {@code (tableSeed, lineageUid, childSeq, attempt)} tuple across single-shard,
 * multi-shard, and retry executions.
 *
 * <p>One instance is allocated per {@link TableExecutionContext} and mutated in place on each row
 * for {@code 0 B/row} heap overhead and monomorphic HotSpot C2 compilation.</p>
 */
public final class CounterRng implements RandomGenerator {

    static final long GOLDEN_GAMMA = 0x9E3779B97F4A7C15L;
    private static final long ATTEMPT_GAMMA = 0x517CC1B727220A95L;

    private long state;
    private double nextNextGaussian;
    private boolean haveNextGaussian;

    public CounterRng() {
        this.state = 0L;
    }

    public CounterRng(long rawSeed) {
        reseed(rawSeed);
    }

    /** Stafford variant 13 bit-mixer (SplitMix64 finalizer). */
    public static long mix64(long z) {
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        return z ^ (z >>> 31);
    }

    /** Derives an invariant 64-bit stream key from lineage coordinates and retry attempt. */
    public static long deriveKey(long tableSeed, long lineageUid, long childSeq, int attempt) {
        long h = mix64(tableSeed ^ GOLDEN_GAMMA);
        h = mix64(h ^ lineageUid);
        h = mix64(h + (childSeq + 1L) * GOLDEN_GAMMA);
        return mix64(h + ((long) attempt * ATTEMPT_GAMMA));
    }

    public void reseed(long tableSeed, long lineageUid, long childSeq, int attempt) {
        this.state = deriveKey(tableSeed, lineageUid, childSeq, attempt);
        this.haveNextGaussian = false;
    }

    public void reseed(long rawSeed) {
        this.state = mix64(rawSeed);
        this.haveNextGaussian = false;
    }

    @Override
    public long nextLong() {
        long z = (state += GOLDEN_GAMMA);
        return mix64(z);
    }

    @Override
    public int nextInt() {
        return (int) (nextLong() >>> 32);
    }

    @Override
    public int nextInt(int bound) {
        if (bound <= 0) {
            throw new IllegalArgumentException("bound must be positive: " + bound);
        }
        int r = (int) (nextLong() >>> 33);
        int m = bound - 1;
        if ((bound & m) == 0) {
            return (int) ((bound * (long) r) >> 31);
        }
        for (int u = r; u - (r = u % bound) + m < 0; u = (int) (nextLong() >>> 33)) {
            // reject modulo bias
        }
        return r;
    }

    @Override
    public int nextInt(int origin, int bound) {
        if (origin >= bound) {
            throw new IllegalArgumentException("bound must be greater than origin");
        }
        int n = bound - origin;
        if (n > 0) {
            return nextInt(n) + origin;
        }
        int r;
        do {
            r = nextInt();
        } while (r < origin || r >= bound);
        return r;
    }

    @Override
    public long nextLong(long bound) {
        if (bound <= 0L) {
            throw new IllegalArgumentException("bound must be positive: " + bound);
        }
        long r = nextLong() >>> 1;
        long m = bound - 1L;
        if ((bound & m) == 0L) {
            return r & m;
        }
        for (long u = r; u - (r = u % bound) + m < 0L; u = nextLong() >>> 1) {
            // reject modulo bias
        }
        return r;
    }

    @Override
    public long nextLong(long origin, long bound) {
        if (origin >= bound) {
            throw new IllegalArgumentException("bound must be greater than origin");
        }
        long n = bound - origin;
        long m = n - 1L;
        if ((n & m) == 0L) {
            return (nextLong() & m) + origin;
        }
        if (n > 0L) {
            return nextLong(n) + origin;
        }
        long r;
        do {
            r = nextLong();
        } while (r < origin || r >= bound);
        return r;
    }

    @Override
    public float nextFloat() {
        return (nextLong() >>> 40) * 0x1.0p-24f;
    }

    @Override
    public double nextDouble() {
        return (nextLong() >>> 11) * 0x1.0p-53d;
    }

    @Override
    public boolean nextBoolean() {
        return nextLong() < 0L;
    }

    @Override
    public double nextGaussian() {
        if (haveNextGaussian) {
            haveNextGaussian = false;
            return nextNextGaussian;
        }
        double u1 = Math.max(1e-15, nextDouble());
        double u2 = nextDouble();
        double radius = StrictMath.sqrt(-2.0 * StrictMath.log(u1));
        double theta = 2.0 * Math.PI * u2;
        nextNextGaussian = radius * StrictMath.sin(theta);
        haveNextGaussian = true;
        return radius * StrictMath.cos(theta);
    }

    @Override
    public void nextBytes(byte[] bytes) {
        int i = 0;
        int len = bytes.length;
        while (i < len) {
            long rnd = nextLong();
            for (int n = Math.min(len - i, Long.BYTES); n-- > 0; rnd >>>= Byte.SIZE) {
                bytes[i++] = (byte) rnd;
            }
        }
    }
}
