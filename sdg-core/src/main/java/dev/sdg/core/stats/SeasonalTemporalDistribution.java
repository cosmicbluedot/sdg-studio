package dev.sdg.core.stats;

import dev.sdg.core.config.SeasonalPatternConfig;
import dev.sdg.core.generator.DynamicDateParser;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.random.RandomGenerator;

/**
 * Exact, bounded seasonal temporal distribution for {@code DATE}, {@code TIMESTAMP}, and
 * {@code LEGACY_DATE} columns. Combines day-of-week, month-of-year, annual growth trend,
 * month-end surge, anomaly windows, optional business-days-only filtering, and 24-hour
 * intraday weights (for timestamps).
 * <p>
 * Supports {@link #cdf(LocalDate)} and {@link #inverseCdfDate(double)} so seasonal dates
 * can also participate seamlessly in {@link ConditionalGaussianCopula} cross-column links.
 */
public final class SeasonalTemporalDistribution {

    private static final int MAX_DIRECT_DAYS = 36_525; // ~100 years exact per-day CDF
    private static final int BUCKETED_SLOTS = 4_000;

    private record ResolvedWindow(long startEpoch, long endEpoch, double multiplier) {}

    private final LocalDate start;
    private final LocalDate end;
    private final long spanDays;
    private final int slotCount;
    private final double[] slotCdf;
    private final double[] hourCdf; // length 24, normalized cumulative weights

    private SeasonalTemporalDistribution(
            LocalDate start,
            LocalDate end,
            int slotCount,
            double[] slotCdf,
            double[] hourCdf
    ) {
        this.start = start;
        this.end = end;
        this.spanDays = ChronoUnit.DAYS.between(start, end) + 1L;
        this.slotCount = slotCount;
        this.slotCdf = slotCdf;
        this.hourCdf = hourCdf;
    }

    public static SeasonalTemporalDistribution create(
            LocalDate rawStart,
            LocalDate rawEnd,
            SeasonalPatternConfig config,
            boolean businessDaysOnly,
            LocalDate referenceDate
    ) {
        return create(rawStart, rawEnd, config, businessDaysOnly, referenceDate, HolidayCalendarBitset.EMPTY);
    }

    public static SeasonalTemporalDistribution create(
            LocalDate rawStart,
            LocalDate rawEnd,
            SeasonalPatternConfig config,
            boolean businessDaysOnly,
            LocalDate referenceDate,
            HolidayCalendarBitset holidays
    ) {
        LocalDate start = rawStart.isAfter(rawEnd) ? rawEnd : rawStart;
        LocalDate end = rawStart.isAfter(rawEnd) ? rawStart : rawEnd;
        LocalDate ref = referenceDate != null ? referenceDate : LocalDate.now();
        HolidayCalendarBitset effectiveHolidays = holidays != null ? holidays : HolidayCalendarBitset.EMPTY;
        if (businessDaysOnly && !hasAtLeastOneBusinessDay(start, end, effectiveHolidays)) {
            throw new IllegalArgumentException(
                    "No business days available in range [" + start + " .. " + end + "] with configured holiday calendar.");
        }

        String preset = (config != null && config.getPreset() != null)
                ? config.getPreset().trim().toUpperCase(Locale.ROOT)
                : "CUSTOM";

        double[] dow = defaultDow(preset);
        double[] month = defaultMonth(preset);
        double[] hour = defaultHour(preset);
        double trendPerYear = defaultTrend(preset);
        double monthEndBoost = defaultMonthEndBoost(preset);
        List<ResolvedWindow> windows = new ArrayList<>();

        if (config != null) {
            overrideWeights(dow, config.getDayOfWeekWeights());
            overrideWeights(month, config.getMonthOfYearWeights());
            overrideWeights(hour, config.getHourOfDayWeights());
            if (config.getTrendPerYear() != null && Double.isFinite(config.getTrendPerYear())) {
                trendPerYear = Math.clamp(config.getTrendPerYear(), -0.95, 10.0);
            }
            if (config.getMonthEndBoost() != null && Double.isFinite(config.getMonthEndBoost())) {
                monthEndBoost = Math.max(0.0, config.getMonthEndBoost());
            }
            for (SeasonalPatternConfig.AnomalyWindow aw : config.getAnomalyWindows()) {
                if (aw == null || aw.getStartDate() == null || aw.getEndDate() == null) continue;
                try {
                    LocalDate ws = DynamicDateParser.parseDate(aw.getStartDate(), ref);
                    LocalDate we = DynamicDateParser.parseDate(aw.getEndDate(), ref);
                    if (ws.isAfter(we)) { LocalDate tmp = ws; ws = we; we = tmp; }
                    windows.add(new ResolvedWindow(ws.toEpochDay(), we.toEpochDay(), Math.max(0.0, aw.getMultiplier())));
                } catch (Exception ignored) {
                    // Invalid dates caught separately by RuleConflictAnalyzer
                }
            }
        }

        if (businessDaysOnly) {
            dow[5] = 0.0; // Saturday
            dow[6] = 0.0; // Sunday
        }

        long span = Math.max(1L, ChronoUnit.DAYS.between(start, end) + 1L);
        int slots = (span <= MAX_DIRECT_DAYS) ? (int) span : BUCKETED_SLOTS;
        double[] cdf = new double[slots];
        double total = 0.0;
        long startEpoch = start.toEpochDay();

        for (int i = 0; i < slots; i++) {
            long dayOffset = (slots == span) ? i : (long) ((i + 0.5) * span / slots);
            LocalDate d = start.plusDays(Math.min(dayOffset, span - 1));
            double w = dow[d.getDayOfWeek().getValue() - 1] * month[d.getMonthValue() - 1];
            if (businessDaysOnly && !effectiveHolidays.isEmpty() && effectiveHolidays.isHoliday(d)) {
                w = 0.0;
            }
            if (w > 0.0 && monthEndBoost != 1.0 && d.getDayOfMonth() > d.lengthOfMonth() - 7) {
                w *= monthEndBoost;
            }
            if (trendPerYear != 0.0) {
                double years = dayOffset / 365.25;
                w *= Math.max(0.01, Math.pow(1.0 + trendPerYear, years));
            }
            long ep = startEpoch + Math.min(dayOffset, span - 1);
            for (ResolvedWindow win : windows) {
                if (ep >= win.startEpoch() && ep <= win.endEpoch()) {
                    w *= win.multiplier();
                }
            }
            total += Math.max(0.0, w);
            cdf[i] = total;
        }

        if (total <= 0.0) {
            for (int i = 0; i < slots; i++) cdf[i] = (i + 1.0) / slots;
        } else {
            for (int i = 0; i < slots; i++) cdf[i] /= total;
            cdf[slots - 1] = 1.0;
        }

        double[] hourCdf = new double[24];
        double hTotal = 0.0;
        for (int h = 0; h < 24; h++) {
            hTotal += Math.max(0.0, hour[h]);
            hourCdf[h] = hTotal;
        }
        if (hTotal <= 0.0) {
            for (int h = 0; h < 24; h++) hourCdf[h] = (h + 1.0) / 24.0;
        } else {
            for (int h = 0; h < 24; h++) hourCdf[h] /= hTotal;
            hourCdf[23] = 1.0;
        }

        return new SeasonalTemporalDistribution(start, end, slots, cdf, hourCdf);
    }

    public LocalDate start() { return start; }
    public LocalDate end() { return end; }

    public LocalDate inverseCdfDate(double u) {
        if (spanDays <= 1) return start;
        double cu = Math.clamp(u, 0.0, 1.0 - 1e-12);
        int idx = Arrays.binarySearch(slotCdf, cu);
        if (idx < 0) idx = -idx - 1;
        idx = Math.clamp(idx, 0, slotCount - 1);
        if (slotCount == spanDays) {
            return start.plusDays(idx);
        }
        double prev = idx == 0 ? 0.0 : slotCdf[idx - 1];
        double frac = slotCdf[idx] > prev ? (cu - prev) / (slotCdf[idx] - prev) : 0.5;
        long offset = (long) Math.floor((idx + frac) * spanDays / slotCount);
        return start.plusDays(Math.clamp(offset, 0L, spanDays - 1));
    }

    public double cdf(LocalDate date) {
        if (date == null || spanDays <= 1) return 0.5;
        long offset = ChronoUnit.DAYS.between(start, date);
        if (offset < 0) return 0.0;
        if (offset >= spanDays) return 1.0;
        int idx = (slotCount == spanDays)
                ? (int) offset
                : Math.clamp((int) (offset * slotCount / spanDays), 0, slotCount - 1);
        double prev = idx == 0 ? 0.0 : slotCdf[idx - 1];
        return 0.5 * (prev + slotCdf[idx]);
    }

    public LocalDate sampleDate(RandomGenerator rng) {
        return inverseCdfDate(rng.nextDouble());
    }

    public LocalTime sampleTime(RandomGenerator rng) {
        double u = rng.nextDouble();
        int hour = Arrays.binarySearch(hourCdf, u);
        if (hour < 0) hour = -hour - 1;
        hour = Math.clamp(hour, 0, 23);
        return LocalTime.of(hour, rng.nextInt(60), rng.nextInt(60));
    }

    public LocalDateTime sampleDateTime(RandomGenerator rng) {
        return LocalDateTime.of(sampleDate(rng), sampleTime(rng));
    }

    public static boolean hasAtLeastOneBusinessDay(LocalDate start, LocalDate end) {
        return hasAtLeastOneBusinessDay(start, end, HolidayCalendarBitset.EMPTY);
    }

    public static boolean hasAtLeastOneBusinessDay(LocalDate start, LocalDate end, HolidayCalendarBitset holidays) {
        if (start == null || end == null) return false;
        LocalDate lo = start.isAfter(end) ? end : start;
        LocalDate hi = start.isAfter(end) ? start : end;
        HolidayCalendarBitset cal = holidays != null ? holidays : HolidayCalendarBitset.EMPTY;
        long span = ChronoUnit.DAYS.between(lo, hi) + 1;
        if (cal.isEmpty() && span >= 3) return true; // Any 3 consecutive days contain at least one weekday
        for (LocalDate d = lo; !d.isAfter(hi); d = d.plusDays(1)) {
            if (cal.isBusinessDay(d)) return true;
        }
        return false;
    }

    /** Normalized density buckets across {@code [start, end]} for live UI SVG preview. */
    public List<UnivariateDistribution.CurvePoint> previewBuckets(int buckets) {
        int n = Math.clamp(buckets, 6, 48);
        double[] masses = new double[n];
        double maxMass = 0.0;
        double prevCdf = 0.0;
        for (int i = 0; i < n; i++) {
            int endSlot = (i == n - 1) ? slotCount - 1 : Math.clamp((int) Math.floor(((i + 1.0) * slotCount) / n) - 1, 0, slotCount - 1);
            double cur = slotCdf[endSlot];
            masses[i] = Math.max(0.0, cur - prevCdf);
            if (masses[i] > maxMass) maxMass = masses[i];
            prevCdf = cur;
        }
        double norm = maxMass > 0.0 ? maxMass : 1.0;
        List<UnivariateDistribution.CurvePoint> pts = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            long midOff = (long) Math.floor(((i + 0.5) * spanDays) / n);
            LocalDate d = start.plusDays(Math.clamp(midOff, 0L, Math.max(0L, spanDays - 1)));
            pts.add(new UnivariateDistribution.CurvePoint(
                    d.toEpochDay(),
                    d.toString(),
                    Math.round((masses[i] / norm) * 10_000.0) / 10_000.0
            ));
        }
        return pts;
    }

    private static void overrideWeights(double[] target, List<Double> override) {
        if (override == null || override.size() != target.length) return;
        for (int i = 0; i < target.length; i++) {
            Double v = override.get(i);
            target[i] = (v != null && Double.isFinite(v) && v >= 0.0) ? v : 0.0;
        }
    }

    private static double[] defaultDow(String preset) {
        return switch (preset) {
            case "BUSINESS_HOURS" -> new double[]{1.0, 1.15, 1.2, 1.15, 1.0, 0.12, 0.08};
            case "WEEKEND_HEAVY" -> new double[]{0.6, 0.6, 0.65, 0.75, 1.15, 1.8, 1.65};
            case "Q4_RETAIL" -> new double[]{0.85, 0.85, 0.9, 1.0, 1.3, 1.45, 1.25};
            default -> new double[]{1, 1, 1, 1, 1, 1, 1};
        };
    }

    private static double[] defaultMonth(String preset) {
        return switch (preset) {
            case "Q4_RETAIL" -> new double[]{0.75, 0.72, 0.85, 0.9, 0.95, 1.0, 1.0, 1.05, 1.1, 1.35, 2.2, 2.8};
            default -> new double[]{1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1};
        };
    }

    private static double[] defaultHour(String preset) {
        return switch (preset) {
            case "BUSINESS_HOURS" -> new double[]{
                    0.05, 0.03, 0.02, 0.02, 0.03, 0.08, 0.25, 0.6,
                    1.2, 1.8, 2.1, 2.0, 1.4, 1.8, 2.1, 1.9,
                    1.5, 0.9, 0.45, 0.25, 0.15, 0.12, 0.08, 0.06
            };
            case "WEEKEND_HEAVY", "Q4_RETAIL" -> new double[]{
                    0.35, 0.2, 0.12, 0.1, 0.1, 0.15, 0.3, 0.55,
                    0.85, 1.1, 1.3, 1.45, 1.5, 1.45, 1.4, 1.45,
                    1.55, 1.7, 1.85, 2.0, 1.9, 1.5, 1.0, 0.6
            };
            default -> {
                double[] h = new double[24];
                Arrays.fill(h, 1.0);
                yield h;
            }
        };
    }

    private static double defaultTrend(String preset) {
        return "GROWTH_TREND".equals(preset) ? 0.35 : 0.0;
    }

    private static double defaultMonthEndBoost(String preset) {
        return "MONTH_END_SURGE".equals(preset) ? 3.2 : 1.0;
    }
}
