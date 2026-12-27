package dev.sdg.exporters.subset;

import java.util.Arrays;
import java.util.NoSuchElementException;
import java.util.PrimitiveIterator;

/**
 * Zero-dependency pure-Java 64-bit Roaring bitmap for bounded-memory primary-key tracking.
 *
 * <p>Splits 64-bit keys into a 48-bit unsigned high prefix ({@code key >>> 16}, ordered with
 * {@link Long#compareUnsigned}) and a 16-bit unsigned low suffix ({@code (char) (key & 0xFFFFL)}).
 * Each 16-bit chunk uses an unsigned {@code char[]} {@code ArrayContainer} up to 4096 entries
 * before promoting to an 8 KiB {@code long[1024]} {@code BitsetContainer}.
 *
 * <p>Note: iteration order is unsigned 64-bit order, NOT SQL signed {@code BIGINT} {@code ORDER BY}
 * order. Callers querying relational tables must use batched {@code WHERE pk IN (...)} predicates
 * rather than assuming unsigned iteration order matches SQL signed sort order.
 */
public final class Roaring64Bitmap {

    static final int ARRAY_LIMIT = 4096;
    static final int BITSET_WORDS = 1024;

    private long[] highs;
    private Container[] containers;
    private int numContainers;
    private long totalSize;

    public Roaring64Bitmap() {
        this.highs = new long[16];
        this.containers = new Container[16];
    }

    public boolean add(long key) {
        long high = key >>> 16;
        char low = (char) (key & 0xFFFFL);
        int idx = binarySearchUnsigned(highs, numContainers, high);
        if (idx >= 0) {
            Container current = containers[idx];
            Container updated = current.add(low);
            if (updated == null) {
                return false;
            }
            containers[idx] = updated;
            totalSize++;
            return true;
        }
        int insertAt = -idx - 1;
        ensureCapacity(numContainers + 1);
        if (insertAt < numContainers) {
            System.arraycopy(highs, insertAt, highs, insertAt + 1, numContainers - insertAt);
            System.arraycopy(containers, insertAt, containers, insertAt + 1, numContainers - insertAt);
        }
        highs[insertAt] = high;
        containers[insertAt] = new ArrayContainer(low);
        numContainers++;
        totalSize++;
        return true;
    }

    public boolean contains(long key) {
        long high = key >>> 16;
        char low = (char) (key & 0xFFFFL);
        int idx = binarySearchUnsigned(highs, numContainers, high);
        return idx >= 0 && containers[idx].contains(low);
    }

    public long sizeLong() {
        return totalSize;
    }

    public int size() {
        return (int) Math.min(Integer.MAX_VALUE, totalSize);
    }

    public boolean isEmpty() {
        return totalSize == 0L;
    }

    public int containerCount() {
        return numContainers;
    }

    public void clear() {
        Arrays.fill(containers, 0, numContainers, null);
        numContainers = 0;
        totalSize = 0L;
    }

    /**
     * Streams all stored 64-bit keys in unsigned ascending order without boxing.
     */
    public PrimitiveIterator.OfLong longIterator() {
        return new RoaringLongIterator();
    }

    private void ensureCapacity(int minCapacity) {
        if (minCapacity <= highs.length) {
            return;
        }
        int newCap = Math.max(minCapacity, highs.length + (highs.length >>> 1));
        highs = Arrays.copyOf(highs, newCap);
        containers = Arrays.copyOf(containers, newCap);
    }

    static int binarySearchUnsigned(long[] a, int toIndex, long key) {
        int low = 0;
        int high = toIndex - 1;
        while (low <= high) {
            int mid = (low + high) >>> 1;
            int cmp = Long.compareUnsigned(a[mid], key);
            if (cmp < 0) {
                low = mid + 1;
            } else if (cmp > 0) {
                high = mid - 1;
            } else {
                return mid;
            }
        }
        return -(low + 1);
    }

    private sealed interface Container permits ArrayContainer, BitsetContainer {
        /** Returns {@code this} or promoted container if added, or {@code null} if already present. */
        Container add(char low);
        boolean contains(char low);
        int cardinality();
        int firstLow();
        int nextLow(int fromLowInclusive);
    }

    private static final class ArrayContainer implements Container {
        private char[] values;
        private int size;

        ArrayContainer(char initial) {
            this.values = new char[8];
            this.values[0] = initial;
            this.size = 1;
        }

        @Override
        public Container add(char low) {
            int pos = binarySearchChar(values, size, low);
            if (pos >= 0) {
                return null;
            }
            if (size >= ARRAY_LIMIT) {
                BitsetContainer bitset = toBitset();
                bitset.add(low);
                return bitset;
            }
            int insertAt = -pos - 1;
            if (size == values.length) {
                int newLen = Math.min(ARRAY_LIMIT, Math.max(8, values.length * 2));
                values = Arrays.copyOf(values, newLen);
            }
            if (insertAt < size) {
                System.arraycopy(values, insertAt, values, insertAt + 1, size - insertAt);
            }
            values[insertAt] = low;
            size++;
            return this;
        }

        @Override
        public boolean contains(char low) {
            return binarySearchChar(values, size, low) >= 0;
        }

        @Override
        public int cardinality() {
            return size;
        }

        @Override
        public int firstLow() {
            return size == 0 ? -1 : values[0];
        }

        @Override
        public int nextLow(int fromLowInclusive) {
            if (fromLowInclusive > 0xFFFF || size == 0) {
                return -1;
            }
            int pos = binarySearchChar(values, size, (char) fromLowInclusive);
            int idx = pos >= 0 ? pos : (-pos - 1);
            return idx < size ? values[idx] : -1;
        }

        private BitsetContainer toBitset() {
            long[] words = new long[BITSET_WORDS];
            for (int i = 0; i < size; i++) {
                int v = values[i];
                words[v >>> 6] |= (1L << (v & 63));
            }
            return new BitsetContainer(words, size);
        }

        private static int binarySearchChar(char[] a, int toIndex, char key) {
            int low = 0;
            int high = toIndex - 1;
            while (low <= high) {
                int mid = (low + high) >>> 1;
                char midVal = a[mid];
                if (midVal < key) {
                    low = mid + 1;
                } else if (midVal > key) {
                    high = mid - 1;
                } else {
                    return mid;
                }
            }
            return -(low + 1);
        }
    }

    private static final class BitsetContainer implements Container {
        private final long[] words;
        private int cardinality;

        BitsetContainer(long[] words, int cardinality) {
            this.words = words;
            this.cardinality = cardinality;
        }

        @Override
        public Container add(char low) {
            int wordIdx = low >>> 6;
            long mask = 1L << (low & 63);
            long prev = words[wordIdx];
            if ((prev & mask) != 0L) {
                return null;
            }
            words[wordIdx] = prev | mask;
            cardinality++;
            return this;
        }

        @Override
        public boolean contains(char low) {
            return (words[low >>> 6] & (1L << (low & 63))) != 0L;
        }

        @Override
        public int cardinality() {
            return cardinality;
        }

        @Override
        public int firstLow() {
            return nextLow(0);
        }

        @Override
        public int nextLow(int fromLowInclusive) {
            if (fromLowInclusive > 0xFFFF) {
                return -1;
            }
            int wordIdx = fromLowInclusive >>> 6;
            long word = words[wordIdx] & (~0L << (fromLowInclusive & 63));
            while (true) {
                if (word != 0L) {
                    return (wordIdx << 6) + Long.numberOfTrailingZeros(word);
                }
                wordIdx++;
                if (wordIdx >= BITSET_WORDS) {
                    return -1;
                }
                word = words[wordIdx];
            }
        }
    }

    private final class RoaringLongIterator implements PrimitiveIterator.OfLong {
        private int containerIdx;
        private int nextLow;

        RoaringLongIterator() {
            this.containerIdx = 0;
            this.nextLow = numContainers > 0 ? containers[0].firstLow() : -1;
            advanceToValidContainer();
        }

        private void advanceToValidContainer() {
            while (nextLow < 0 && containerIdx + 1 < numContainers) {
                containerIdx++;
                nextLow = containers[containerIdx].firstLow();
            }
        }

        @Override
        public boolean hasNext() {
            return containerIdx < numContainers && nextLow >= 0;
        }

        @Override
        public long nextLong() {
            if (!hasNext()) {
                throw new NoSuchElementException();
            }
            long result = (highs[containerIdx] << 16) | (nextLow & 0xFFFFL);
            nextLow = containers[containerIdx].nextLow(nextLow + 1);
            if (nextLow < 0) {
                advanceToValidContainer();
            }
            return result;
        }
    }
}
