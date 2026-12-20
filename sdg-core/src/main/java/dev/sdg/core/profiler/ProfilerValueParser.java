package dev.sdg.core.profiler;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Locale;

/**
 * Stateless coercion helpers for converting heterogeneous JDBC and CSV cell values into typed
 * numeric, temporal, boolean, and 64-bit hashed partition key representations.
 */
final class ProfilerValueParser {

    private static final DateTimeFormatter[] EXTRA_DATE_FORMATS = {
            DateTimeFormatter.ISO_LOCAL_DATE,
            DateTimeFormatter.ofPattern("yyyy/MM/dd"),
            DateTimeFormatter.ofPattern("MM/dd/yyyy"),
            DateTimeFormatter.ofPattern("dd-MMM-yyyy", Locale.ROOT)
    };

    private static final DateTimeFormatter[] EXTRA_TS_FORMATS = {
            DateTimeFormatter.ISO_LOCAL_DATE_TIME,
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"),
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS"),
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSSSSS")
    };

    private ProfilerValueParser() {}

    static Double toDouble(Object raw) {
        if (raw instanceof Number n) return n.doubleValue();
        String s = raw.toString().trim().replace(",", "");
        if (s.isEmpty()) return null;
        try {
            return new BigDecimal(s).doubleValue();
        } catch (NumberFormatException e) {
            return null;
        }
    }

    static LocalDateTime toDateTime(Object raw) {
        if (raw instanceof LocalDateTime ldt) return ldt;
        if (raw instanceof LocalDate d) return d.atStartOfDay();
        if (raw instanceof OffsetDateTime odt) return odt.toLocalDateTime();
        if (raw instanceof Instant inst) return LocalDateTime.ofInstant(inst, ZoneOffset.UTC);
        if (raw instanceof Timestamp ts) return ts.toLocalDateTime();
        if (raw instanceof java.sql.Date sd) return sd.toLocalDate().atStartOfDay();
        if (raw instanceof java.util.Date ud) return LocalDateTime.ofInstant(ud.toInstant(), ZoneOffset.UTC);
        String s = raw.toString().trim();
        if (s.isEmpty()) return null;
        if (s.endsWith("Z") || (s.length() > 19 && (s.charAt(s.length() - 6) == '+' || s.charAt(s.length() - 6) == '-'))) {
            try { return OffsetDateTime.parse(s).toLocalDateTime(); } catch (DateTimeParseException ignored) {}
        }
        for (DateTimeFormatter f : EXTRA_TS_FORMATS) {
            try { return LocalDateTime.parse(s, f); } catch (DateTimeParseException ignored) {}
        }
        for (DateTimeFormatter f : EXTRA_DATE_FORMATS) {
            try { return LocalDate.parse(s, f).atStartOfDay(); } catch (DateTimeParseException ignored) {}
        }
        return null;
    }

    static String toBoolString(Object raw) {
        if (raw instanceof Boolean b) return b ? "true" : "false";
        String s = raw.toString().trim().toLowerCase(Locale.ROOT);
        return (s.equals("true") || s.equals("1") || s.equals("t") || s.equals("yes") || s.equals("y")) ? "true" : "false";
    }

    /** Computes a deterministic non-sentinel 64-bit SHA-256 prefix hash for partition grouping. */
    static long hash64(String s) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(s.getBytes(StandardCharsets.UTF_8));
            long h = 0L;
            for (int i = 0; i < 8; i++) h = (h << 8) | (d[i] & 0xFFL);
            return h == Long.MIN_VALUE ? 0L : h;
        } catch (NoSuchAlgorithmException e) {
            return s.hashCode();
        }
    }
}
