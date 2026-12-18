package dev.sdg.core.planner;

import java.math.BigDecimal;
import java.sql.Date;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;

/**
 * Canonical, dialect-normalized single or composite PK/FK tuple for exact set membership across
 * mixed JDBC driver types (e.g. {@code Integer(1)}, {@code Long(1L)}, {@code BigDecimal("1.00")}).
 * Retains the original {@link #rawValues()} for typed {@code PreparedStatement} parameter binding.
 */
public final class CompositeKey {

    private final List<Object> normalizedValues;
    private final List<Object> rawValues;
    private final int cachedHash;

    private CompositeKey(List<Object> normalizedValues, List<Object> rawValues) {
        this.normalizedValues = normalizedValues;
        this.rawValues = rawValues;
        this.cachedHash = normalizedValues.hashCode();
    }

    public static CompositeKey of(List<Object> rawValues) {
        Objects.requireNonNull(rawValues, "rawValues must not be null");
        List<Object> norm = new ArrayList<>(rawValues.size());
        List<Object> rawCopy = new ArrayList<>(rawValues.size());
        for (Object v : rawValues) {
            norm.add(normalize(v));
            rawCopy.add(v);
        }
        return new CompositeKey(Collections.unmodifiableList(norm), Collections.unmodifiableList(rawCopy));
    }

    public static CompositeKey ofSingle(Object raw) {
        return of(Collections.singletonList(raw));
    }

    public List<Object> rawValues() {
        return rawValues;
    }

    public List<Object> normalizedValues() {
        return normalizedValues;
    }

    public int size() {
        return rawValues.size();
    }

    public boolean hasAnyNull() {
        for (Object v : rawValues) {
            if (v == null) return true;
        }
        return false;
    }

    public static Object normalize(Object v) {
        if (v == null) return null;
        if (v instanceof Long l) return l;
        if (v instanceof Integer i) return i.longValue();
        if (v instanceof Short s) return s.longValue();
        if (v instanceof Byte b) return b.longValue();
        if (v instanceof BigDecimal bd) {
            BigDecimal stripped = bd.stripTrailingZeros();
            if (stripped.scale() <= 0) {
                try {
                    return stripped.longValueExact();
                } catch (ArithmeticException ignored) {}
            }
            return stripped.toPlainString();
        }
        if (v instanceof Double d) {
            if (Double.isFinite(d) && d == Math.rint(d) && Math.abs(d) < 9e15) return (long) d.doubleValue();
            return d;
        }
        if (v instanceof Float f) {
            if (Float.isFinite(f) && f == Math.rint(f)) return (long) f.floatValue();
            return f.doubleValue();
        }
        if (v instanceof String s) return s.trim();
        if (v instanceof UUID u) return u.toString().toLowerCase(Locale.ROOT);
        if (v instanceof LocalDate d) return d.toString();
        if (v instanceof LocalDateTime dt) return dt.toString();
        if (v instanceof Date sd) return sd.toLocalDate().toString();
        if (v instanceof Timestamp ts) return ts.toLocalDateTime().toString();
        return v.toString().trim();
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof CompositeKey other)) return false;
        return cachedHash == other.cachedHash && normalizedValues.equals(other.normalizedValues);
    }

    @Override
    public int hashCode() {
        return cachedHash;
    }

    @Override
    public String toString() {
        return normalizedValues.toString();
    }
}
