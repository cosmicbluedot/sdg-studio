package dev.sdg.exporters.subset;

import dev.sdg.core.planner.CompositeKey;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.LogicalType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.*;

/**
 * Bounded-memory {@link Set} of {@link CompositeKey}s supporting:
 * <ol>
 *   <li>A zero-overhead {@link Roaring64Bitmap} fast path for single-column integral primary keys.</li>
 *   <li>An explicit tagged-type sorted binary disk-spill path for composite, {@code UUID},
 *       {@code BigDecimal}, date/time, and large {@code String} keys above {@code spillThresholdKeys}.</li>
 * </ol>
 * Always wrap in {@code try-with-resources} so temporary {@code .run} files are deleted on exit.
 */
public final class SpillableKeySet extends AbstractSet<CompositeKey> implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(SpillableKeySet.class);
    public static final int DEFAULT_SPILL_THRESHOLD = 250_000;
    private static final int INDEX_STRIDE = 128;

    private record IndexEntry(byte[] firstKeyBytes, long fileOffset) {}

    private record SpillRun(Path path, List<IndexEntry> index) {}

    private final int spillThreshold;
    private final boolean preserveOrder;
    private final LogicalType singleIntegralType;
    private Roaring64Bitmap roaring;
    private Roaring64Bitmap hashFilter;
    private Set<CompositeKey> memBuffer;
    private final List<SpillRun> spillRuns = new ArrayList<>();
    private final List<Closeable> openStreams = new ArrayList<>();
    private long totalSize;
    private boolean closed;

    public SpillableKeySet() {
        this(List.of(), DEFAULT_SPILL_THRESHOLD, false);
    }

    public SpillableKeySet(int spillThreshold) {
        this(List.of(), spillThreshold, false);
    }

    public SpillableKeySet(List<ColumnDef> keyColumns, int spillThreshold, boolean preserveOrder) {
        this.spillThreshold = Math.max(1, spillThreshold);
        this.preserveOrder = preserveOrder;
        if (!preserveOrder && keyColumns != null && keyColumns.size() == 1) {
            LogicalType lt = keyColumns.getFirst().logicalType();
            if (lt == LogicalType.INTEGER || lt == LogicalType.BIGINT) {
                this.singleIntegralType = lt;
                this.roaring = new Roaring64Bitmap();
                return;
            }
        }
        this.singleIntegralType = null;
        this.memBuffer = new LinkedHashSet<>();
    }

    public boolean isUsingRoaring() {
        return roaring != null;
    }

    public int spillFileCount() {
        return spillRuns.size();
    }

    public boolean addLong(long value) {
        if (roaring != null) {
            boolean added = roaring.add(value);
            if (added) totalSize++;
            return added;
        }
        Object boxed = (singleIntegralType == LogicalType.INTEGER && value >= Integer.MIN_VALUE && value <= Integer.MAX_VALUE)
                ? (Object) Integer.valueOf((int) value) : Long.valueOf(value);
        return add(CompositeKey.ofSingle(boxed));
    }

    public boolean containsLong(long value) {
        if (roaring != null) {
            return roaring.contains(value);
        }
        return contains(CompositeKey.ofSingle(value));
    }

    @Override
    public boolean add(CompositeKey key) {
        Objects.requireNonNull(key, "key must not be null");
        if (closed) throw new IllegalStateException("SpillableKeySet has been closed");
        if (roaring != null) {
            Long integral = TaggedKeyCodec.extractIntegral(key);
            if (integral != null) {
                boolean added = roaring.add(integral);
                if (added) totalSize++;
                return added;
            }
            promoteRoaringToGeneric();
        }
        if (memBuffer.contains(key)) return false;
        long h = TaggedKeyCodec.hashKey(key);
        if (!spillRuns.isEmpty() && hashFilter != null && hashFilter.contains(h) && findInRuns(key)) {
            return false;
        }
        if (!preserveOrder && memBuffer.size() >= spillThreshold) {
            spillMemoryBuffer();
        }
        if (hashFilter != null) hashFilter.add(h);
        memBuffer.add(key);
        totalSize++;
        return true;
    }

    @Override
    public boolean contains(Object o) {
        if (!(o instanceof CompositeKey key)) return false;
        if (roaring != null) {
            Long integral = TaggedKeyCodec.extractIntegral(key);
            return integral != null && roaring.contains(integral);
        }
        if (memBuffer.contains(key)) return true;
        if (spillRuns.isEmpty()) return false;
        if (hashFilter != null && !hashFilter.contains(TaggedKeyCodec.hashKey(key))) return false;
        return findInRuns(key);
    }

    @Override
    public int size() {
        return (int) Math.min(Integer.MAX_VALUE, totalSize);
    }

    public long sizeLong() {
        return totalSize;
    }

    @Override
    public boolean isEmpty() {
        return totalSize == 0L;
    }

    @Override
    public Iterator<CompositeKey> iterator() {
        if (roaring != null) {
            PrimitiveIterator.OfLong it = roaring.longIterator();
            boolean asInt = singleIntegralType == LogicalType.INTEGER;
            return new Iterator<>() {
                @Override public boolean hasNext() { return it.hasNext(); }
                @Override public CompositeKey next() {
                    long v = it.nextLong();
                    Object val = (asInt && v >= Integer.MIN_VALUE && v <= Integer.MAX_VALUE)
                            ? (Object) Integer.valueOf((int) v) : Long.valueOf(v);
                    return CompositeKey.ofSingle(val);
                }
            };
        }
        if (spillRuns.isEmpty()) return Collections.unmodifiableSet(memBuffer).iterator();
        return new MergingRunIterator();
    }

    @Override
    public void close() {
        closed = true;
        for (Closeable c : openStreams) {
            try {
                c.close();
            } catch (IOException e) {
                log.debug("Failed closing spill stream: {}", e.getMessage());
            }
        }
        openStreams.clear();
        for (SpillRun run : spillRuns) {
            try {
                Files.deleteIfExists(run.path());
            } catch (IOException e) {
                log.debug("Failed deleting spill file {}: {}", run.path(), e.getMessage());
            }
        }
        spillRuns.clear();
        if (memBuffer != null) memBuffer.clear();
        if (roaring != null) roaring.clear();
        if (hashFilter != null) hashFilter.clear();
    }

    private void promoteRoaringToGeneric() {
        memBuffer = new LinkedHashSet<>(Math.min(roaring.size(), spillThreshold));
        PrimitiveIterator.OfLong it = roaring.longIterator();
        boolean asInt = singleIntegralType == LogicalType.INTEGER;
        while (it.hasNext()) {
            long v = it.nextLong();
            Object val = (asInt && v >= Integer.MIN_VALUE && v <= Integer.MAX_VALUE)
                    ? (Object) Integer.valueOf((int) v) : Long.valueOf(v);
            memBuffer.add(CompositeKey.ofSingle(val));
        }
        roaring = null;
    }

    private void spillMemoryBuffer() {
        if (memBuffer.isEmpty()) return;
        if (hashFilter == null) {
            hashFilter = new Roaring64Bitmap();
            for (CompositeKey existing : memBuffer) hashFilter.add(TaggedKeyCodec.hashKey(existing));
        }
        List<byte[]> encoded = new ArrayList<>(memBuffer.size());
        for (CompositeKey k : memBuffer) encoded.add(TaggedKeyCodec.encodeKey(k));
        encoded.sort(Arrays::compareUnsigned);
        try {
            Path runFile = Files.createTempFile("sdg-subset-", ".run");
            List<IndexEntry> index = new ArrayList<>();
            try (CountingOutputStream cos = new CountingOutputStream(
                    new BufferedOutputStream(Files.newOutputStream(runFile), 65_536));
                 DataOutputStream dos = new DataOutputStream(cos)) {
                int count = 0;
                for (byte[] rec : encoded) {
                    if (count % INDEX_STRIDE == 0) {
                        dos.flush();
                        index.add(new IndexEntry(rec, cos.bytesWritten()));
                    }
                    dos.writeInt(rec.length);
                    dos.write(rec);
                    count++;
                }
            }
            spillRuns.add(new SpillRun(runFile, index));
            memBuffer.clear();
        } catch (IOException e) {
            throw new UncheckedIOException("Failed spilling subset keys to disk", e);
        }
    }

    private boolean findInRuns(CompositeKey target) {
        byte[] targetBytes = TaggedKeyCodec.encodeKey(target);
        for (SpillRun run : spillRuns) {
            if (findInRun(run, targetBytes, target)) return true;
        }
        return false;
    }

    private boolean findInRun(SpillRun run, byte[] targetBytes, CompositeKey target) {
        List<IndexEntry> idx = run.index();
        if (idx.isEmpty()) return false;
        int lo = 0, hi = idx.size() - 1, block = -1;
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            if (Arrays.compareUnsigned(idx.get(mid).firstKeyBytes(), targetBytes) <= 0) {
                block = mid;
                lo = mid + 1;
            } else {
                hi = mid - 1;
            }
        }
        if (block < 0) return scanRunSequentialFallback(run, target);
        try (FileChannel ch = FileChannel.open(run.path(), StandardOpenOption.READ);
             DataInputStream dis = new DataInputStream(new BufferedInputStream(new ChannelInputStream(ch), 16_384))) {
            ch.position(idx.get(block).fileOffset());
            for (int i = 0; i < INDEX_STRIDE; i++) {
                int len;
                try { len = dis.readInt(); } catch (EOFException eof) { break; }
                byte[] rec = dis.readNBytes(len);
                int cmp = Arrays.compareUnsigned(rec, targetBytes);
                if (cmp == 0 || TaggedKeyCodec.decodeKey(rec).equals(target)) return true;
                if (cmp > 0) break;
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Failed reading spilled key run", e);
        }
        return false;
    }

    private boolean scanRunSequentialFallback(SpillRun run, CompositeKey target) {
        try (DataInputStream dis = new DataInputStream(new BufferedInputStream(Files.newInputStream(run.path()), 16_384))) {
            while (true) {
                int len;
                try { len = dis.readInt(); } catch (EOFException eof) { break; }
                if (TaggedKeyCodec.decodeKey(dis.readNBytes(len)).equals(target)) return true;
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Failed scanning spilled key run", e);
        }
        return false;
    }

    private final class MergingRunIterator implements Iterator<CompositeKey> {
        private final PriorityQueue<RunCursor> pq = new PriorityQueue<>(
                Comparator.comparing(RunCursor::currentBytes, Arrays::compareUnsigned));
        private byte[] lastEmitted;

        MergingRunIterator() {
            if (!memBuffer.isEmpty()) {
                List<byte[]> memSorted = new ArrayList<>(memBuffer.size());
                for (CompositeKey k : memBuffer) memSorted.add(TaggedKeyCodec.encodeKey(k));
                memSorted.sort(Arrays::compareUnsigned);
                pq.add(new RunCursor(memSorted.iterator(), null));
            }
            for (SpillRun run : spillRuns) {
                try {
                    DataInputStream dis = new DataInputStream(
                            new BufferedInputStream(Files.newInputStream(run.path()), 16_384));
                    openStreams.add(dis);
                    RunCursor cursor = new RunCursor(null, dis);
                    if (cursor.advance()) pq.add(cursor);
                    else dis.close();
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            }
            advancePastDuplicates();
        }

        private void advancePastDuplicates() {
            while (!pq.isEmpty() && lastEmitted != null && Arrays.equals(pq.peek().currentBytes(), lastEmitted)) {
                RunCursor top = pq.poll();
                if (top.advance()) pq.add(top);
            }
        }

        @Override public boolean hasNext() { return !pq.isEmpty(); }

        @Override public CompositeKey next() {
            if (pq.isEmpty()) throw new NoSuchElementException();
            RunCursor top = pq.poll();
            byte[] cur = top.currentBytes();
            lastEmitted = cur;
            if (top.advance()) pq.add(top);
            advancePastDuplicates();
            return TaggedKeyCodec.decodeKey(cur);
        }
    }

    private static final class RunCursor {
        private final Iterator<byte[]> memIt;
        private final DataInputStream dis;
        private byte[] current;

        RunCursor(Iterator<byte[]> memIt, DataInputStream dis) {
            this.memIt = memIt;
            this.dis = dis;
            if (memIt != null) advance();
        }

        byte[] currentBytes() { return current; }

        boolean advance() {
            if (memIt != null) {
                if (memIt.hasNext()) { current = memIt.next(); return true; }
                current = null;
                return false;
            }
            try {
                current = dis.readNBytes(dis.readInt());
                return true;
            } catch (EOFException eof) {
                current = null;
                try {
                    dis.close();
                } catch (IOException e) {
                    log.debug("Failed closing exhausted spill cursor: {}", e.getMessage());
                }
                return false;
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
    }

    private static final class CountingOutputStream extends FilterOutputStream {
        private long count;
        CountingOutputStream(OutputStream out) { super(out); }
        @Override public void write(int b) throws IOException { out.write(b); count++; }
        @Override public void write(byte[] b, int off, int len) throws IOException { out.write(b, off, len); count += len; }
        long bytesWritten() { return count; }
    }

    private static final class ChannelInputStream extends InputStream {
        private final FileChannel ch;
        ChannelInputStream(FileChannel ch) { this.ch = ch; }
        @Override public int read() throws IOException {
            ByteBuffer bb = ByteBuffer.allocate(1);
            return ch.read(bb) <= 0 ? -1 : (bb.get(0) & 0xFF);
        }
        @Override public int read(byte[] b, int off, int len) throws IOException {
            return ch.read(ByteBuffer.wrap(b, off, len));
        }
    }
}
