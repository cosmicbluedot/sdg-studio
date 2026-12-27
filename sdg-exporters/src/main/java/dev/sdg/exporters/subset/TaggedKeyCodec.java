package dev.sdg.exporters.subset;

import dev.sdg.core.planner.CompositeKey;

import java.io.*;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Tagged-type binary serializer/deserializer for {@link CompositeKey} instances spilled by
 * {@link SpillableKeySet}, avoiding {@code DataOutput.writeUTF} 65 KB limits and string coercion.
 */
final class TaggedKeyCodec {

    private static final byte TAG_NULL = 0;
    private static final byte TAG_INT = 1;
    private static final byte TAG_LONG = 2;
    private static final byte TAG_BIGDECIMAL = 3;
    private static final byte TAG_UUID = 4;
    private static final byte TAG_LOCAL_DATE = 5;
    private static final byte TAG_LOCAL_DATETIME = 6;
    private static final byte TAG_BYTES = 7;
    private static final byte TAG_STRING = 8;
    private static final byte TAG_DOUBLE = 9;
    private static final byte TAG_BOOLEAN = 10;
    private static final byte TAG_LOCAL_TIME = 11;

    private TaggedKeyCodec() {}

    static Long extractIntegral(CompositeKey key) {
        if (key.size() != 1) return null;
        Object raw = key.rawValues().getFirst();
        if (raw instanceof Integer i) return i.longValue();
        if (raw instanceof Long l) return l;
        if (raw instanceof Short s) return s.longValue();
        if (raw instanceof Byte b) return b.longValue();
        if (raw instanceof BigDecimal bd) {
            try {
                return bd.longValueExact();
            } catch (ArithmeticException ignored) {
                return null;
            }
        }
        return null;
    }

    static long hashKey(CompositeKey key) {
        long h = 0x9E3779B97F4A7C15L;
        for (Object v : key.normalizedValues()) {
            long x = v == null ? 0L : v.hashCode();
            h ^= x + 0x9E3779B97F4A7C15L + (h << 6) + (h >>> 2);
        }
        h = (h ^ (h >>> 30)) * 0xBF58476D1CE4E5B9L;
        h = (h ^ (h >>> 27)) * 0x94D049BB133111EBL;
        return h ^ (h >>> 31);
    }

    static byte[] encodeKey(CompositeKey key) {
        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream(64);
            DataOutputStream dos = new DataOutputStream(baos);
            List<Object> vals = key.rawValues();
            dos.writeInt(vals.size());
            for (Object v : vals) {
                writeTaggedValue(dos, v);
            }
            dos.flush();
            return baos.toByteArray();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    static CompositeKey decodeKey(byte[] bytes) {
        try {
            DataInputStream dis = new DataInputStream(new ByteArrayInputStream(bytes));
            int count = dis.readInt();
            List<Object> vals = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                vals.add(readTaggedValue(dis));
            }
            return CompositeKey.of(vals);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void writeTaggedValue(DataOutputStream dos, Object v) throws IOException {
        switch (v) {
            case null -> dos.writeByte(TAG_NULL);
            case Integer i -> { dos.writeByte(TAG_INT); dos.writeInt(i); }
            case Long l -> { dos.writeByte(TAG_LONG); dos.writeLong(l); }
            case Short s -> { dos.writeByte(TAG_INT); dos.writeInt(s.intValue()); }
            case Byte b -> { dos.writeByte(TAG_INT); dos.writeInt(b.intValue()); }
            case BigDecimal bd -> {
                dos.writeByte(TAG_BIGDECIMAL);
                dos.writeInt(bd.scale());
                byte[] unscaled = bd.unscaledValue().toByteArray();
                dos.writeInt(unscaled.length);
                dos.write(unscaled);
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
            case Boolean b -> { dos.writeByte(TAG_BOOLEAN); dos.writeBoolean(b); }
            default -> {
                byte[] utf8 = v.toString().getBytes(StandardCharsets.UTF_8);
                dos.writeByte(TAG_STRING);
                dos.writeInt(utf8.length);
                dos.write(utf8);
            }
        }
    }

    private static Object readTaggedValue(DataInputStream dis) throws IOException {
        byte tag = dis.readByte();
        return switch (tag) {
            case TAG_NULL -> null;
            case TAG_INT -> dis.readInt();
            case TAG_LONG -> dis.readLong();
            case TAG_BIGDECIMAL -> {
                int scale = dis.readInt();
                int len = dis.readInt();
                yield new BigDecimal(new BigInteger(dis.readNBytes(len)), scale);
            }
            case TAG_UUID -> new UUID(dis.readLong(), dis.readLong());
            case TAG_LOCAL_DATE -> LocalDate.ofEpochDay(dis.readLong());
            case TAG_LOCAL_DATETIME -> LocalDateTime.ofEpochSecond(dis.readLong(), dis.readInt(), ZoneOffset.UTC);
            case TAG_LOCAL_TIME -> LocalTime.ofNanoOfDay(dis.readLong());
            case TAG_BYTES -> dis.readNBytes(dis.readInt());
            case TAG_DOUBLE -> Double.longBitsToDouble(dis.readLong());
            case TAG_BOOLEAN -> dis.readBoolean();
            case TAG_STRING -> new String(dis.readNBytes(dis.readInt()), StandardCharsets.UTF_8);
            default -> throw new IOException("Unknown SpillableKeySet tag: " + tag);
        };
    }
}
