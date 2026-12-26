package dev.sdg.core.generator;

import java.io.Serial;
import java.util.Objects;
import java.util.Random;

/**
 * {@link java.util.Random} adapter delegating directly to a single mutable {@link CounterRng}
 * without {@code AtomicLong} CAS contention, enabling Datafaker, {@code REGEX}, and
 * {@code AUTO_HEURISTIC} providers to remain bit-exact across shards and retry attempts.
 */
final class ReseedableCounterRandom extends Random {

    @Serial
    private static final long serialVersionUID = 1L;

    private final transient CounterRng delegate;

    ReseedableCounterRandom(CounterRng delegate) {
        super(0L);
        this.delegate = Objects.requireNonNull(delegate, "delegate must not be null");
    }

    CounterRng delegate() {
        return delegate;
    }

    void reseed(long tableSeed, long lineageUid, long childSeq, int attempt) {
        delegate.reseed(tableSeed, lineageUid, childSeq, attempt);
    }

    @Override
    public synchronized void setSeed(long seed) {
        // Guard for super() initialization; runtime reseeds happen via CounterRng delegate.
    }

    @Override
    protected int next(int bits) {
        return (int) (delegate.nextLong() >>> (64 - bits));
    }

    @Override
    public int nextInt() {
        return delegate.nextInt();
    }

    @Override
    public int nextInt(int bound) {
        return delegate.nextInt(bound);
    }

    @Override
    public int nextInt(int origin, int bound) {
        return delegate.nextInt(origin, bound);
    }

    @Override
    public long nextLong() {
        return delegate.nextLong();
    }

    @Override
    public long nextLong(long bound) {
        return delegate.nextLong(bound);
    }

    @Override
    public long nextLong(long origin, long bound) {
        return delegate.nextLong(origin, bound);
    }

    @Override
    public float nextFloat() {
        return delegate.nextFloat();
    }

    @Override
    public double nextDouble() {
        return delegate.nextDouble();
    }

    @Override
    public boolean nextBoolean() {
        return delegate.nextBoolean();
    }

    @Override
    public double nextGaussian() {
        return delegate.nextGaussian();
    }

    @Override
    public void nextBytes(byte[] bytes) {
        delegate.nextBytes(bytes);
    }
}
