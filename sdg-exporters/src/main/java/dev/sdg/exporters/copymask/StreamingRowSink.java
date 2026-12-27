package dev.sdg.exporters.copymask;

import dev.sdg.core.config.TableMode;
import dev.sdg.core.generator.GeneratedRow;
import dev.sdg.core.generator.RowSink;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.schema.TableId;

import java.io.*;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.util.*;

/**
 * Per-table streaming {@link RowSink} adapter for parallel Copy-and-Mask execution.
 *
 * <p>When the underlying sink supports parallel components ({@link RowSink#supportsParallelComponents()},
 * e.g. {@code ParquetExporter}, {@code CsvExporter}, {@code JsonExporter}), forks a dedicated
 * independent writer via {@link RowSink#forkForComponent(int)} so rows stream directly with zero
 * locking and zero interleaving. Otherwise, spills rows cleanly above an in-memory threshold to
 * a bounded temporary binary file and replays atomically under a per-sink lock on table end.
 */
public final class StreamingRowSink implements RowSink, AutoCloseable {

    private static final int DEFAULT_IN_MEMORY_LIMIT = 4_096;

    private static final byte TAG_NULL = 0;
    private static final byte TAG_INT = 1;
    private static final byte TAG_LONG = 2;
    private static final byte TAG_BIGDECIMAL = 3;
    private static final byte TAG_UUID = 4;
    private static final byte TAG_LOCAL_DATE = 5;
    private static final byte TAG_LOCAL_DATETIME = 6;
    private static final byte TAG_LOCAL_TIME = 7;
    private static final byte TAG_BYTES = 8;
    private static final byte TAG_DOUBLE = 9;
    private static final byte TAG_BOOLEAN = 10;
    private static final byte TAG_STRING = 11;
    private static final byte TAG_FLOAT_ARRAY = 12;
    private static final byte TAG_DOUBLE_ARRAY = 13;
    private static final byte TAG_LIST = 14;
    private static final byte TAG_MAP = 15;
    private static final byte TAG_FLOAT = 16;

    private final RowSink forkedSink;
    private final RowSink sharedSink;
    private final Object sharedLock;
    private final int inMemoryLimit;

    private List<GeneratedRow> memBuffer;
    private Path spillFile;
    private DataOutputStream spillOut;
    private TableDef activeTable;
    private TableMode activeMode;

    private StreamingRowSink(RowSink forkedSink, RowSink sharedSink, Object sharedLock, int inMemoryLimit) {
        this.forkedSink = forkedSink;
        this.sharedSink = sharedSink;
        this.sharedLock = sharedLock;
        this.inMemoryLimit = Math.max(1, inMemoryLimit);
    }

    public static StreamingRowSink forParallelTable(RowSink sharedSink, Object sharedLock, int componentIndex) {
        return forParallelTable(sharedSink, sharedLock, componentIndex, DEFAULT_IN_MEMORY_LIMIT);
    }

    public static StreamingRowSink forParallelTable(
            RowSink sharedSink,
            Object sharedLock,
            int componentIndex,
            int inMemoryLimit
    ) {
        if (sharedSink == null) {
            return null;
        }
        if (sharedSink.supportsParallelComponents()) {
            RowSink forked = sharedSink.forkForComponent(componentIndex);
            return new StreamingRowSink(forked, sharedSink, sharedLock, inMemoryLimit);
        }
        return new StreamingRowSink(null, sharedSink, sharedLock != null ? sharedLock : new Object(), inMemoryLimit);
    }

    @Override
    public void onTableStart(TableDef table, TableMode mode) {
        this.activeTable = table;
        this.activeMode = mode;
        if (forkedSink != null) {
            forkedSink.onTableStart(table, mode);
            return;
        }
        this.memBuffer = new ArrayList<>(Math.min(256, inMemoryLimit));
    }

    @Override
    public void onRow(GeneratedRow row) {
        if (forkedSink != null) {
            forkedSink.onRow(row);
            return;
        }
        if (spillOut == null) {
            if (memBuffer.size() < inMemoryLimit) {
                memBuffer.add(row);
                return;
            }
            openSpillAndFlushBuffer();
        }
        writeRow(spillOut, row);
    }

    @Override
    public void onTableEnd(TableDef table, long rowsEmitted) {
        if (forkedSink != null) {
            forkedSink.onTableEnd(table, rowsEmitted);
            return;
        }
        closeSpillOutQuietly();
        synchronized (sharedLock) {
            sharedSink.onTableStart(activeTable != null ? activeTable : table,
                    activeMode != null ? activeMode : TableMode.GENERATE);
            if (memBuffer != null) {
                for (GeneratedRow row : memBuffer) {
                    sharedSink.onRow(row);
                }
                memBuffer.clear();
            }
            if (spillFile != null) {
                replaySpillFile(table.id());
            }
            sharedSink.onTableEnd(table, rowsEmitted);
        }
    }

    @Override
    public void close() {
        closeSpillOutQuietly();
        if (spillFile != null) {
            try {
                Files.deleteIfExists(spillFile);
            } catch (IOException ignored) {
                // ignore cleanup failure
            }
            spillFile = null;
        }
        if (forkedSink != null && forkedSink != sharedSink && forkedSink instanceof AutoCloseable ac) {
            try {
                ac.close();
            } catch (Exception ignored) {
                // ignore cleanup failure
            }
        }
    }

    private void openSpillAndFlushBuffer() {
        try {
            spillFile = Files.createTempFile("sdg-cm-sink-", ".rows");
            spillOut = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(spillFile), 65_536));
            for (GeneratedRow r : memBuffer) {
                writeRow(spillOut, r);
            }
            memBuffer.clear();
        } catch (IOException e) {
            throw new UncheckedIOException("Failed creating spill file for StreamingRowSink", e);
        }
    }

    private void replaySpillFile(TableId tableId) {
        try (DataInputStream dis = new DataInputStream(new BufferedInputStream(Files.newInputStream(spillFile), 65_536))) {
            while (true) {
                long rowIndex;
                try {
                    rowIndex = dis.readLong();
                } catch (EOFException eof) {
                    break;
                }
                int colCount = dis.readInt();
                Map<String, Object> vals = new LinkedHashMap<>(colCount * 2);
                for (int i = 0; i < colCount; i++) {
                    String name = readString(dis);
                    Object v = readValue(dis);
                    vals.put(name, v);
                }
                sharedSink.onRow(new GeneratedRow(tableId, rowIndex, vals, "COPY_MASK"));
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Failed replaying spilled rows", e);
        }
    }

    private void closeSpillOutQuietly() {
        if (spillOut != null) {
            try {
                spillOut.close();
            } catch (IOException ignored) {
                // ignore close failure
            }
            spillOut = null;
        }
    }

    private static void writeRow(DataOutputStream dos, GeneratedRow row) {
        try {
            dos.writeLong(row.rowIndex());
            Map<String, Object> vals = row.values();
            dos.writeInt(vals.size());
            for (Map.Entry<String, Object> e : vals.entrySet()) {
                writeString(dos, e.getKey());
                writeValue(dos, e.getValue());
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Failed writing spilled row", e);
        }
    }

    private static void writeString(DataOutputStream dos, String s) throws IOException {
        byte[] bytes = s.getBytes(StandardCharsets.UTF_8);
        dos.writeInt(bytes.length);
        dos.write(bytes);
    }

    private static String readString(DataInputStream dis) throws IOException {
        return new String(dis.readNBytes(dis.readInt()), StandardCharsets.UTF_8);
    }

    private static void writeValue(DataOutputStream dos, Object v) throws IOException {
        switch (v) {
            case null -> dos.writeByte(TAG_NULL);
            case Integer i -> { dos.writeByte(TAG_INT); dos.writeInt(i); }
            case Long l -> { dos.writeByte(TAG_LONG); dos.writeLong(l); }
            case BigDecimal bd -> {
                dos.writeByte(TAG_BIGDECIMAL);
                dos.writeInt(bd.scale());
                byte[] b = bd.unscaledValue().toByteArray();
                dos.writeInt(b.length);
                dos.write(b);
            }
            case UUID u -> {
                dos.writeByte(TAG_UUID);
                dos.writeLong(u.getMostSignificantBits());
                dos.writeLong(u.getLeastSignificantBits());
            }
            case LocalDate d -> { dos.writeByte(TAG_LOCAL_DATE); dos.writeLong(d.toEpochDay()); }
            case LocalDateTime dt -> {
                dos.writeByte(TAG_LOCAL_DATETIME);
                dos.writeLong(dt.toEpochSecond(ZoneOffset.UTC));
                dos.writeInt(dt.getNano());
            }
            case LocalTime t -> { dos.writeByte(TAG_LOCAL_TIME); dos.writeLong(t.toNanoOfDay()); }
            case byte[] bytes -> {
                dos.writeByte(TAG_BYTES);
                dos.writeInt(bytes.length);
                dos.write(bytes);
            }
            case Double d -> { dos.writeByte(TAG_DOUBLE); dos.writeLong(Double.doubleToRawLongBits(d)); }
            case Float f -> { dos.writeByte(TAG_FLOAT); dos.writeInt(Float.floatToRawIntBits(f)); }
            case Boolean b -> { dos.writeByte(TAG_BOOLEAN); dos.writeBoolean(b); }
            case float[] fa -> {
                dos.writeByte(TAG_FLOAT_ARRAY);
                dos.writeInt(fa.length);
                for (float f : fa) dos.writeFloat(f);
            }
            case double[] da -> {
                dos.writeByte(TAG_DOUBLE_ARRAY);
                dos.writeInt(da.length);
                for (double d : da) dos.writeDouble(d);
            }
            case Collection<?> col -> {
                dos.writeByte(TAG_LIST);
                dos.writeInt(col.size());
                for (Object item : col) writeValue(dos, item);
            }
            case Map<?, ?> map -> {
                dos.writeByte(TAG_MAP);
                dos.writeInt(map.size());
                for (Map.Entry<?, ?> e : map.entrySet()) {
                    writeString(dos, String.valueOf(e.getKey()));
                    writeValue(dos, e.getValue());
                }
            }
            default -> {
                dos.writeByte(TAG_STRING);
                writeString(dos, v.toString());
            }
        }
    }

    private static Object readValue(DataInputStream dis) throws IOException {
        return switch (dis.readByte()) {
            case TAG_NULL -> null;
            case TAG_INT -> dis.readInt();
            case TAG_LONG -> dis.readLong();
            case TAG_BIGDECIMAL -> {
                int scale = dis.readInt();
                yield new BigDecimal(new BigInteger(dis.readNBytes(dis.readInt())), scale);
            }
            case TAG_UUID -> new UUID(dis.readLong(), dis.readLong());
            case TAG_LOCAL_DATE -> LocalDate.ofEpochDay(dis.readLong());
            case TAG_LOCAL_DATETIME -> LocalDateTime.ofEpochSecond(dis.readLong(), dis.readInt(), ZoneOffset.UTC);
            case TAG_LOCAL_TIME -> LocalTime.ofNanoOfDay(dis.readLong());
            case TAG_BYTES -> dis.readNBytes(dis.readInt());
            case TAG_DOUBLE -> Double.longBitsToDouble(dis.readLong());
            case TAG_FLOAT -> Float.intBitsToFloat(dis.readInt());
            case TAG_BOOLEAN -> dis.readBoolean();
            case TAG_STRING -> readString(dis);
            case TAG_FLOAT_ARRAY -> {
                int n = dis.readInt();
                float[] fa = new float[n];
                for (int i = 0; i < n; i++) fa[i] = dis.readFloat();
                yield fa;
            }
            case TAG_DOUBLE_ARRAY -> {
                int n = dis.readInt();
                double[] da = new double[n];
                for (int i = 0; i < n; i++) da[i] = dis.readDouble();
                yield da;
            }
            case TAG_LIST -> {
                int n = dis.readInt();
                List<Object> list = new ArrayList<>(n);
                for (int i = 0; i < n; i++) list.add(readValue(dis));
                yield list;
            }
            case TAG_MAP -> {
                int n = dis.readInt();
                Map<String, Object> map = new LinkedHashMap<>(n * 2);
                for (int i = 0; i < n; i++) map.put(readString(dis), readValue(dis));
                yield map;
            }
            default -> throw new IOException("Unknown row value tag");
        };
    }
}
