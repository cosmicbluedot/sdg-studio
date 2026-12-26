package dev.sdg.core.stats;

import dev.sdg.core.config.HolidayCalendarConfig;
import dev.sdg.core.generator.CounterRng;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.temporal.TemporalAdjusters;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Compact 2.4 KB ({@code 314 × 8B} bitset) business-holiday calendar covering {@code 1995-01-01..2049-12-31}
 * with an overflow {@link Set} outside those bounds, deterministic preset computation
 * ({@code NYSE}, {@code TARGET2}, {@code US_FEDERAL}, {@code UK_BANK}), and a stable 64-bit
 * {@link #fingerprint()} for cache-key isolation.
 */
public final class HolidayCalendarBitset {

    static final int MIN_YEAR = 1995;
    static final int MAX_YEAR = 2049;
    private static final long MIN_EPOCH_DAY = LocalDate.of(MIN_YEAR, 1, 1).toEpochDay();
    private static final long MAX_EPOCH_DAY = LocalDate.of(MAX_YEAR, 12, 31).toEpochDay();
    private static final int TOTAL_DAYS = (int) (MAX_EPOCH_DAY - MIN_EPOCH_DAY + 1L);
    private static final int WORD_COUNT = (TOTAL_DAYS + 63) >>> 6; // 314 longs = 2,512 bytes

    public static final HolidayCalendarBitset EMPTY = new HolidayCalendarBitset(new long[0], Set.of(), 0L);

    private final long[] words;
    private final Set<LocalDate> overflowHolidays;
    private final long fingerprint;

    private HolidayCalendarBitset(long[] words, Set<LocalDate> overflowHolidays, long fingerprint) {
        this.words = words;
        this.overflowHolidays = overflowHolidays;
        this.fingerprint = fingerprint;
    }

    public static HolidayCalendarBitset fromConfig(HolidayCalendarConfig config) {
        if (config == null) {
            return EMPTY;
        }
        List<HolidayCalendarConfig.HolidayPreset> presets = config.getPresets();
        List<String> custom = config.getCustomDates();
        List<String> excluded = config.getExcludeDates();
        boolean hasPreset = presets.stream().anyMatch(p -> p != null && p != HolidayCalendarConfig.HolidayPreset.NONE);
        if (!hasPreset && custom.isEmpty()) {
            return EMPTY;
        }

        long[] words = new long[WORD_COUNT];
        Set<LocalDate> overflow = new HashSet<>();

        for (HolidayCalendarConfig.HolidayPreset preset : presets) {
            if (preset == null || preset == HolidayCalendarConfig.HolidayPreset.NONE) continue;
            for (int y = MIN_YEAR; y <= MAX_YEAR; y++) {
                populatePresetForYear(preset, y, words);
            }
        }

        for (String raw : custom) {
            LocalDate d = tryParseDate(raw);
            if (d != null) {
                setHoliday(d, words, overflow);
            }
        }

        for (String raw : excluded) {
            LocalDate d = tryParseDate(raw);
            if (d != null) {
                clearHoliday(d, words, overflow);
            }
        }

        long fp = computeFingerprint(presets, custom, excluded, words, overflow);
        if (fp == 0L) {
            fp = 1L;
        }
        return new HolidayCalendarBitset(words, overflow.isEmpty() ? Set.of() : Collections.unmodifiableSet(overflow), fp);
    }

    public boolean isEmpty() {
        return words.length == 0 && overflowHolidays.isEmpty();
    }

    public long fingerprint() {
        return fingerprint;
    }

    public int bitsetByteSize() {
        return words.length * Long.BYTES;
    }

    public boolean isHoliday(LocalDate date) {
        if (date == null) return false;
        long ep = date.toEpochDay();
        if (ep >= MIN_EPOCH_DAY && ep <= MAX_EPOCH_DAY) {
            if (words.length == 0) return false;
            int idx = (int) (ep - MIN_EPOCH_DAY);
            return (words[idx >>> 6] & (1L << (idx & 63))) != 0L;
        }
        return overflowHolidays.contains(date);
    }

    public boolean isBusinessDay(LocalDate date) {
        if (date == null) return false;
        DayOfWeek dow = date.getDayOfWeek();
        return dow != DayOfWeek.SATURDAY && dow != DayOfWeek.SUNDAY && !isHoliday(date);
    }

    public LocalDate snapForwardToBusinessDay(LocalDate date) {
        LocalDate cur = date;
        int guard = 0;
        while (guard++ < 366 && !isBusinessDay(cur)) {
            cur = cur.plusDays(1);
        }
        return cur;
    }

    public LocalDate snapToBusinessDay(LocalDate d, LocalDate min, LocalDate max) {
        if (isBusinessDay(d)) return d;
        for (int delta = 1; delta <= 31; delta++) {
            LocalDate back = d.minusDays(delta);
            if (!back.isBefore(min) && isBusinessDay(back)) return back;
            LocalDate fwd = d.plusDays(delta);
            if (!fwd.isAfter(max) && isBusinessDay(fwd)) return fwd;
        }
        return d;
    }

    public boolean hasAtLeastOneBusinessDay(LocalDate start, LocalDate end) {
        LocalDate lo = start.isAfter(end) ? end : start;
        LocalDate hi = start.isAfter(end) ? start : end;
        for (LocalDate d = lo; !d.isAfter(hi); d = d.plusDays(1)) {
            if (isBusinessDay(d)) return true;
        }
        return false;
    }

    private static void populatePresetForYear(HolidayCalendarConfig.HolidayPreset preset, int y, long[] words) {
        LocalDate easter = easterSunday(y);
        switch (preset) {
            case NONE -> { }
            case TARGET2 -> {
                markInRange(LocalDate.of(y, 1, 1), words);
                markInRange(easter.minusDays(2), words);
                markInRange(easter.plusDays(1), words);
                markInRange(LocalDate.of(y, 5, 1), words);
                markInRange(LocalDate.of(y, 12, 25), words);
                markInRange(LocalDate.of(y, 12, 26), words);
            }
            case US_FEDERAL -> {
                markInRange(observedUs(LocalDate.of(y, 1, 1)), words);
                markInRange(nthWeekday(y, 1, DayOfWeek.MONDAY, 3), words);
                markInRange(nthWeekday(y, 2, DayOfWeek.MONDAY, 3), words);
                markInRange(lastWeekday(y, 5, DayOfWeek.MONDAY), words);
                if (y >= 2021) markInRange(observedUs(LocalDate.of(y, 6, 19)), words);
                markInRange(observedUs(LocalDate.of(y, 7, 4)), words);
                markInRange(nthWeekday(y, 9, DayOfWeek.MONDAY, 1), words);
                markInRange(nthWeekday(y, 10, DayOfWeek.MONDAY, 2), words);
                markInRange(observedUs(LocalDate.of(y, 11, 11)), words);
                markInRange(nthWeekday(y, 11, DayOfWeek.THURSDAY, 4), words);
                markInRange(observedUs(LocalDate.of(y, 12, 25)), words);
            }
            case NYSE -> {
                LocalDate jan1 = LocalDate.of(y, 1, 1);
                if (jan1.getDayOfWeek() == DayOfWeek.SUNDAY) markInRange(jan1.plusDays(1), words);
                else if (jan1.getDayOfWeek() != DayOfWeek.SATURDAY) markInRange(jan1, words);
                if (y >= 1998) markInRange(nthWeekday(y, 1, DayOfWeek.MONDAY, 3), words);
                markInRange(nthWeekday(y, 2, DayOfWeek.MONDAY, 3), words);
                markInRange(easter.minusDays(2), words);
                markInRange(lastWeekday(y, 5, DayOfWeek.MONDAY), words);
                if (y >= 2022) markInRange(observedUs(LocalDate.of(y, 6, 19)), words);
                markInRange(observedUs(LocalDate.of(y, 7, 4)), words);
                markInRange(nthWeekday(y, 9, DayOfWeek.MONDAY, 1), words);
                markInRange(nthWeekday(y, 11, DayOfWeek.THURSDAY, 4), words);
                markInRange(observedUs(LocalDate.of(y, 12, 25)), words);
            }
            case UK_BANK -> {
                markInRange(substituteUk(LocalDate.of(y, 1, 1)), words);
                markInRange(easter.minusDays(2), words);
                markInRange(easter.plusDays(1), words);
                markInRange(nthWeekday(y, 5, DayOfWeek.MONDAY, 1), words);
                markInRange(lastWeekday(y, 5, DayOfWeek.MONDAY), words);
                markInRange(lastWeekday(y, 8, DayOfWeek.MONDAY), words);
                LocalDate xmas = LocalDate.of(y, 12, 25);
                LocalDate boxing = LocalDate.of(y, 12, 26);
                if (xmas.getDayOfWeek() == DayOfWeek.SATURDAY) {
                    markInRange(xmas.plusDays(2), words);
                    markInRange(boxing.plusDays(2), words);
                } else if (xmas.getDayOfWeek() == DayOfWeek.SUNDAY) {
                    markInRange(xmas.plusDays(2), words);
                    markInRange(boxing, words);
                } else {
                    markInRange(xmas, words);
                    markInRange(boxing.getDayOfWeek() == DayOfWeek.SATURDAY ? boxing.plusDays(2) : boxing, words);
                }
            }
        }
    }

    private static LocalDate observedUs(LocalDate d) {
        return switch (d.getDayOfWeek()) {
            case SATURDAY -> d.minusDays(1);
            case SUNDAY -> d.plusDays(1);
            default -> d;
        };
    }

    private static LocalDate substituteUk(LocalDate d) {
        return switch (d.getDayOfWeek()) {
            case SATURDAY -> d.plusDays(2);
            case SUNDAY -> d.plusDays(1);
            default -> d;
        };
    }

    private static LocalDate nthWeekday(int year, int month, DayOfWeek dow, int n) {
        return LocalDate.of(year, month, 1).with(TemporalAdjusters.dayOfWeekInMonth(n, dow));
    }

    private static LocalDate lastWeekday(int year, int month, DayOfWeek dow) {
        return LocalDate.of(year, month, 1).with(TemporalAdjusters.lastInMonth(dow));
    }

    static LocalDate easterSunday(int year) {
        int a = year % 19;
        int b = year / 100;
        int c = year % 100;
        int d = b / 4;
        int e = b % 4;
        int f = (b + 8) / 25;
        int g = (b - f + 1) / 3;
        int h = (19 * a + b - d - g + 15) % 30;
        int i = c / 4;
        int k = c % 4;
        int l = (32 + 2 * e + 2 * i - h - k) % 7;
        int m = (a + 11 * h + 22 * l) / 451;
        int month = (h + l - 7 * m + 114) / 31;
        int day = ((h + l - 7 * m + 114) % 31) + 1;
        return LocalDate.of(year, month, day);
    }

    private static void markInRange(LocalDate d, long[] words) {
        long ep = d.toEpochDay();
        if (ep >= MIN_EPOCH_DAY && ep <= MAX_EPOCH_DAY) {
            int idx = (int) (ep - MIN_EPOCH_DAY);
            words[idx >>> 6] |= (1L << (idx & 63));
        }
    }

    private static void setHoliday(LocalDate d, long[] words, Set<LocalDate> overflow) {
        long ep = d.toEpochDay();
        if (ep >= MIN_EPOCH_DAY && ep <= MAX_EPOCH_DAY) {
            int idx = (int) (ep - MIN_EPOCH_DAY);
            words[idx >>> 6] |= (1L << (idx & 63));
        } else {
            overflow.add(d);
        }
    }

    private static void clearHoliday(LocalDate d, long[] words, Set<LocalDate> overflow) {
        long ep = d.toEpochDay();
        if (ep >= MIN_EPOCH_DAY && ep <= MAX_EPOCH_DAY) {
            int idx = (int) (ep - MIN_EPOCH_DAY);
            words[idx >>> 6] &= ~(1L << (idx & 63));
        } else {
            overflow.remove(d);
        }
    }

    private static LocalDate tryParseDate(String raw) {
        if (raw == null || raw.isBlank()) return null;
        try {
            return LocalDate.parse(raw.trim());
        } catch (Exception ignored) {
            return null;
        }
    }

    private static long computeFingerprint(
            List<HolidayCalendarConfig.HolidayPreset> presets,
            List<String> custom,
            List<String> excluded,
            long[] words,
            Set<LocalDate> overflow
    ) {
        long h = 0x517CC1B727220A95L;
        for (HolidayCalendarConfig.HolidayPreset p : presets) {
            if (p != null) {
                h = CounterRng.mix64(h ^ (p.ordinal() + 1L));
            }
        }
        for (long w : words) {
            h = CounterRng.mix64(h + w * 0x9E3779B97F4A7C15L);
        }
        for (LocalDate d : overflow) {
            h = CounterRng.mix64(h ^ d.toEpochDay());
        }
        for (String c : custom) {
            if (c != null) h = CounterRng.mix64(h ^ c.trim().hashCode());
        }
        for (String e : excluded) {
            if (e != null) h = CounterRng.mix64(h ^ (e.trim().hashCode() * 31L));
        }
        return h;
    }
}
