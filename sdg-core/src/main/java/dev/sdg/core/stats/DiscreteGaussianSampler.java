package dev.sdg.core.stats;

import java.math.BigInteger;
import java.security.SecureRandom;
import java.util.Objects;
import java.util.random.RandomGenerator;

/**
 * Exact discrete Gaussian sampler {@code N_Z(0, sigma^2)} implementing Algorithms 1–3 of
 * Canonne, Kamath, and Steinke (NeurIPS 2020), "The Discrete Gaussian for Differential Privacy"
 * (CKS20).
 * <p>
 * All Bernoulli, discrete Laplace, and acceptance steps are evaluated in exact rational
 * {@link BigInteger} arithmetic over an {@link EntropySource} byte stream — completely
 * eliminating IEEE-754 {@code Math.log} / {@code Math.exp} floating-point mantissa leakage.
 * <p>
 * Adding {@code N_Z(0, sigma^2)} to an integer query with L2 sensitivity {@code Delta} satisfies
 * {@code (Delta^2 / (2 * sigma^2))}-zCDP (CKS20 Theorem 4).
 */
public final class DiscreteGaussianSampler {

    private static final BigInteger TWO = BigInteger.TWO;
    private static final BigInteger BIG_LONG_MAX = BigInteger.valueOf(Long.MAX_VALUE);
    private static final BigInteger BIG_LONG_MIN = BigInteger.valueOf(Long.MIN_VALUE);
    private static final SecureRandom SHARED_SECURE_RANDOM = new SecureRandom();
    private static final EntropySource DEFAULT_ENTROPY = SHARED_SECURE_RANDOM::nextBytes;

    private DiscreteGaussianSampler() {}

    /**
     * Minimal byte-stream entropy abstraction. Production callers use {@link #secureRandom()};
     * unit tests can inject deterministic byte streams to verify bit-exact CKS20 vectors.
     */
    @FunctionalInterface
    public interface EntropySource {

        /** Fills {@code dest} with random bytes. */
        void nextBytes(byte[] dest);

        /** Returns the default cryptographically strong {@link SecureRandom}-backed source. */
        static EntropySource secureRandom() {
            return DEFAULT_ENTROPY;
        }

        /** Wraps a caller-provided {@link SecureRandom} instance. */
        static EntropySource fromSecureRandom(SecureRandom secureRandom) {
            Objects.requireNonNull(secureRandom, "secureRandom must not be null");
            return secureRandom::nextBytes;
        }

        /** Wraps any {@link RandomGenerator} via {@link RandomGenerator#nextBytes(byte[])}. */
        static EntropySource fromRandomGenerator(RandomGenerator rng) {
            Objects.requireNonNull(rng, "rng must not be null");
            return rng::nextBytes;
        }
    }

    /** Samples {@code N_Z(0, sigma^2)} using the default {@link SecureRandom} entropy source. */
    public static long sample(double sigma) {
        return sample(sigma, DEFAULT_ENTROPY);
    }

    /** Samples {@code N_Z(0, sigma^2)} using the given {@link RandomGenerator}. */
    public static long sample(double sigma, RandomGenerator rng) {
        return sample(sigma, EntropySource.fromRandomGenerator(rng));
    }

    /**
     * Samples {@code N_Z(0, sigma^2)} by converting {@code sigma} to its exact dyadic rational
     * representation and running CKS20 Algorithm 3 in exact {@link BigInteger} arithmetic.
     */
    public static long sample(double sigma, EntropySource entropy) {
        Objects.requireNonNull(entropy, "entropy must not be null");
        if (!Double.isFinite(sigma) || sigma < 0.0) {
            throw new IllegalArgumentException("sigma must be finite and >= 0");
        }
        if (sigma == 0.0) {
            return 0L;
        }
        BigInteger[] r = toPositiveDyadicRational(sigma);
        BigInteger numSq = r[0].multiply(r[0]);
        BigInteger denSq = r[1].multiply(r[1]);
        return clampToLong(sampleBigInteger(numSq, denSq, entropy));
    }

    /**
     * Samples {@code N_Z(0, sigma^2)} calibrated directly to sensitivity {@code Delta} and
     * zCDP budget {@code rho > 0} using exact rational {@code sigma^2 = Delta^2 / (2 * rho)}.
     */
    public static long sampleForRho(double sensitivity, double rho) {
        return sampleForRho(sensitivity, rho, DEFAULT_ENTROPY);
    }

    /**
     * Samples {@code N_Z(0, sigma^2)} calibrated to {@code sensitivity} and {@code rho > 0}
     * over the supplied {@link EntropySource} without calling {@code Math.sqrt} or {@code Math.log}.
     */
    public static long sampleForRho(double sensitivity, double rho, EntropySource entropy) {
        Objects.requireNonNull(entropy, "entropy must not be null");
        if (!Double.isFinite(sensitivity) || sensitivity < 0.0) {
            throw new IllegalArgumentException("sensitivity must be finite and >= 0");
        }
        if (!Double.isFinite(rho) || rho <= 0.0) {
            throw new IllegalArgumentException("rho must be finite and > 0");
        }
        if (sensitivity == 0.0) {
            return 0L;
        }
        BigInteger[] s = toPositiveDyadicRational(sensitivity);
        BigInteger[] r = toPositiveDyadicRational(rho);
        // sigma^2 = (sNum/sDen)^2 / (2 * rNum/rDen) = (sNum^2 * rDen) / (2 * sDen^2 * rNum)
        BigInteger num = s[0].multiply(s[0]).multiply(r[1]);
        BigInteger den = TWO.multiply(s[1]).multiply(s[1]).multiply(r[0]);
        BigInteger gcd = num.gcd(den);
        return clampToLong(sampleBigInteger(num.divide(gcd), den.divide(gcd), entropy));
    }

    /**
     * Exact CKS20 Algorithm 3: samples {@code X ~ N_Z(0, sigmaSqNum / sigmaSqDen)} for exact
     * positive rational variance {@code sigma^2 = sigmaSqNum / sigmaSqDen}.
     */
    public static BigInteger sampleBigInteger(
            BigInteger sigmaSqNum,
            BigInteger sigmaSqDen,
            EntropySource entropy
    ) {
        Objects.requireNonNull(sigmaSqNum, "sigmaSqNum must not be null");
        Objects.requireNonNull(sigmaSqDen, "sigmaSqDen must not be null");
        Objects.requireNonNull(entropy, "entropy must not be null");
        if (sigmaSqNum.signum() <= 0 || sigmaSqDen.signum() <= 0) {
            throw new IllegalArgumentException("sigma^2 rational numerator and denominator must be > 0");
        }
        BigInteger gcd = sigmaSqNum.gcd(sigmaSqDen);
        BigInteger sNum = sigmaSqNum.divide(gcd);
        BigInteger sDen = sigmaSqDen.divide(gcd);

        // Exact t = floor(sigma) + 1 using integer sqrt: floor(sqrt(floor(sNum/sDen))) == floor(sqrt(sNum/sDen))
        BigInteger t = sNum.divide(sDen).sqrt().add(BigInteger.ONE);
        BigInteger tTimesSDen = t.multiply(sDen);
        BigInteger acceptDen = TWO.multiply(sNum).multiply(sDen).multiply(t).multiply(t);

        while (true) {
            BigInteger y = sampleDiscreteLaplace(t, entropy);
            BigInteger absY = y.abs();
            // gamma = (|y| - sigma^2 / t)^2 / (2 * sigma^2) = (|y| * t * sDen - sNum)^2 / (2 * sNum * sDen * t^2)
            BigInteger diff = absY.multiply(tTimesSDen).subtract(sNum);
            BigInteger acceptNum = diff.multiply(diff);
            if (sampleBernoulliExp(acceptNum, acceptDen, entropy)) {
                return y;
            }
        }
    }

    /**
     * Exact CKS20 Algorithm 2: samples {@code Y ~ Lap_Z(t)} for positive integer scale {@code t >= 1}
     * with {@code Pr[Y = y] proportional to exp(-|y| / t)}.
     */
    public static BigInteger sampleDiscreteLaplace(BigInteger t, EntropySource entropy) {
        Objects.requireNonNull(t, "t must not be null");
        Objects.requireNonNull(entropy, "entropy must not be null");
        if (t.signum() <= 0) {
            throw new IllegalArgumentException("t must be > 0");
        }
        while (true) {
            BigInteger u = uniformBigInteger(t, entropy);
            if (!sampleBernoulliExpUnit(u, t, entropy)) {
                continue;
            }
            BigInteger v = BigInteger.ZERO;
            while (sampleBernoulliExpOne(entropy)) {
                v = v.add(BigInteger.ONE);
            }
            BigInteger x = u.add(t.multiply(v));
            boolean negative = nextBit(entropy);
            if (negative && x.signum() == 0) {
                continue;
            }
            return negative ? x.negate() : x;
        }
    }

    /**
     * Exact CKS20 Algorithm 1: returns {@code true} with exact probability {@code exp(-num / den)}
     * for non-negative rational {@code num / den}.
     */
    public static boolean sampleBernoulliExp(BigInteger num, BigInteger den, EntropySource entropy) {
        Objects.requireNonNull(num, "num must not be null");
        Objects.requireNonNull(den, "den must not be null");
        Objects.requireNonNull(entropy, "entropy must not be null");
        if (num.signum() < 0 || den.signum() <= 0) {
            throw new IllegalArgumentException("num must be >= 0 and den must be > 0");
        }
        if (num.signum() == 0) {
            return true;
        }
        if (num.compareTo(den) <= 0) {
            return sampleBernoulliExpUnit(num, den, entropy);
        }
        BigInteger[] qr = num.divideAndRemainder(den);
        BigInteger whole = qr[0];
        BigInteger rem = qr[1];
        for (BigInteger i = BigInteger.ZERO; i.compareTo(whole) < 0; i = i.add(BigInteger.ONE)) {
            if (!sampleBernoulliExpOne(entropy)) {
                return false;
            }
        }
        return rem.signum() == 0 || sampleBernoulliExpUnit(rem, den, entropy);
    }

    /** Exact Bernoulli(exp(-1)) via von Neumann / CKS20 Algorithm 1 with gamma = 1. */
    private static boolean sampleBernoulliExpOne(EntropySource entropy) {
        int k = 1;
        while (sampleBernoulli(BigInteger.ONE, BigInteger.valueOf(k), entropy)) {
            k++;
        }
        return (k & 1) == 1;
    }

    /** Exact Bernoulli(exp(-num / den)) for {@code 0 <= num <= den}. */
    private static boolean sampleBernoulliExpUnit(BigInteger num, BigInteger den, EntropySource entropy) {
        if (num.signum() == 0) {
            return true;
        }
        BigInteger k = BigInteger.ONE;
        while (sampleBernoulli(num, den.multiply(k), entropy)) {
            k = k.add(BigInteger.ONE);
        }
        return k.testBit(0);
    }

    /** Exact Bernoulli(num / den) for {@code 0 <= num <= den}. */
    static boolean sampleBernoulli(BigInteger num, BigInteger den, EntropySource entropy) {
        if (num.signum() <= 0) {
            return false;
        }
        if (num.compareTo(den) >= 0) {
            return true;
        }
        return uniformBigInteger(den, entropy).compareTo(num) < 0;
    }

    /** Unbiased uniform integer in {@code [0, bound)} via masked rejection sampling. */
    static BigInteger uniformBigInteger(BigInteger bound, EntropySource entropy) {
        if (bound.compareTo(BigInteger.ONE) <= 0) {
            return BigInteger.ZERO;
        }
        int bits = bound.subtract(BigInteger.ONE).bitLength();
        int byteLen = (bits + 7) >>> 3;
        int excessBits = (byteLen << 3) - bits;
        int topMask = 0xFF >>> excessBits;
        byte[] buf = new byte[byteLen];
        while (true) {
            entropy.nextBytes(buf);
            buf[0] = (byte) (buf[0] & topMask);
            BigInteger candidate = new BigInteger(1, buf);
            if (candidate.compareTo(bound) < 0) {
                return candidate;
            }
        }
    }

    private static boolean nextBit(EntropySource entropy) {
        byte[] b = new byte[1];
        entropy.nextBytes(b);
        return (b[0] & 1) != 0;
    }

    /** Converts a positive finite IEEE-754 double into its exact reduced dyadic rational {@code [num, den]}. */
    static BigInteger[] toPositiveDyadicRational(double value) {
        long bits = Double.doubleToRawLongBits(value);
        int rawExp = (int) ((bits >>> 52) & 0x7FFL);
        long mantissa = bits & 0x000F_FFFF_FFFF_FFFFL;
        long sig;
        int shift;
        if (rawExp == 0) {
            sig = mantissa;
            shift = -1074;
        } else {
            sig = (1L << 52) | mantissa;
            shift = rawExp - 1075;
        }
        int tz = Long.numberOfTrailingZeros(sig);
        sig >>>= tz;
        shift += tz;
        if (shift >= 0) {
            return new BigInteger[]{BigInteger.valueOf(sig).shiftLeft(shift), BigInteger.ONE};
        }
        return new BigInteger[]{BigInteger.valueOf(sig), BigInteger.ONE.shiftLeft(-shift)};
    }

    private static long clampToLong(BigInteger value) {
        if (value.compareTo(BIG_LONG_MAX) > 0) {
            return Long.MAX_VALUE;
        }
        if (value.compareTo(BIG_LONG_MIN) < 0) {
            return Long.MIN_VALUE;
        }
        return value.longValue();
    }
}
