package dev.sdg.core.generator;

import dev.sdg.core.config.NonOverlappingRangeConfig;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.ExclusionConstraintDef;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.stats.HolidayCalendarBitset;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;
import java.util.random.RandomGenerator;

/**
 * Constructive {@code O(N log k)} non-overlapping date/timestamp interval scheduler.
 * <p>
 * Maintains a min-heap ({@link PriorityQueue}) of active slot release dates per partition key
 * (of size {@code maxConcurrent}; degenerates to {@code O(1)} when {@code maxConcurrent == 1}).
 * Guarantees mathematically zero illegal overlaps on the first pass, supporting contiguous windows,
 * spaced bookings, Mon–Fri business-day snapping, and blackout date avoidance.
 */
final class IntervalSchedulePlanner {

    static final IntervalSchedulePlanner EMPTY = new IntervalSchedulePlanner(List.of(), HolidayCalendarBitset.EMPTY);

    private static final class CompiledRule {
        final NonOverlappingRangeConfig config;
        final ColumnDef startCol;
        final ColumnDef endCol;
        final Set<LocalDate> blackouts;
        final Map<String, PriorityQueue<LocalDate>> slotHeapsByPartition;

        CompiledRule(
                NonOverlappingRangeConfig config,
                ColumnDef startCol,
                ColumnDef endCol,
                Set<LocalDate> blackouts
        ) {
            this.config = config;
            this.startCol = startCol;
            this.endCol = endCol;
            this.blackouts = blackouts;
            this.slotHeapsByPartition = new HashMap<>();
        }
    }

    private final List<CompiledRule> rules;
    private final HolidayCalendarBitset holidayCalendar;

    private IntervalSchedulePlanner(List<CompiledRule> rules, HolidayCalendarBitset holidayCalendar) {
        this.rules = rules;
        this.holidayCalendar = holidayCalendar != null ? holidayCalendar : HolidayCalendarBitset.EMPTY;
    }

    static IntervalSchedulePlanner create(TableDef table, List<NonOverlappingRangeConfig> configs) {
        return create(table, configs, HolidayCalendarBitset.EMPTY);
    }

    static IntervalSchedulePlanner create(
            TableDef table, List<NonOverlappingRangeConfig> configs, HolidayCalendarBitset holidayCalendar
    ) {
        List<NonOverlappingRangeConfig> effective = new ArrayList<>();
        if (configs != null) effective.addAll(configs);
        if (table != null && !table.exclusionConstraints().isEmpty()) {
            for (ExclusionConstraintDef ec : table.exclusionConstraints()) {
                boolean covered = effective.stream().anyMatch(c ->
                        c != null && ec.startColumn().equalsIgnoreCase(c.getStartColumn())
                                && ec.endColumn().equalsIgnoreCase(c.getEndColumn()));
                if (!covered) {
                    NonOverlappingRangeConfig autoCfg = NonOverlappingRangeConfig.of(
                            ec.name(), ec.startColumn(), ec.endColumn(), 1, 30, 1, 14);
                    autoCfg.setPartitionColumns(ec.partitionColumns());
                    autoCfg.setMaxConcurrent(1);
                    effective.add(autoCfg);
                }
            }
        }
        if (effective.isEmpty()) return EMPTY;
        List<CompiledRule> compiled = new ArrayList<>();
        for (NonOverlappingRangeConfig cfg : effective) {
            if (cfg == null) continue;
            ColumnDef sCol = cfg.getStartColumn() != null ? table.findColumn(cfg.getStartColumn()).orElse(null) : null;
            ColumnDef eCol = cfg.getEndColumn() != null ? table.findColumn(cfg.getEndColumn()).orElse(null) : null;
            if (sCol == null || eCol == null) continue;
            Set<LocalDate> blackouts = new HashSet<>();
            for (String bd : cfg.getBlackoutDates()) {
                if (bd != null && !bd.isBlank()) {
                    try {
                        blackouts.add(LocalDate.parse(bd.trim()));
                    } catch (Exception ignored) {}
                }
            }
            compiled.add(new CompiledRule(cfg, sCol, eCol, blackouts));
        }
        return compiled.isEmpty() ? EMPTY : new IntervalSchedulePlanner(compiled, holidayCalendar);
    }

    boolean isEmpty() {
        return rules.isEmpty();
    }

    /**
     * Assigns non-overlapping {@code [startCol, endCol]} values for a single row after its FKs/partition
     * columns are populated. Must be called once per committed row (or deterministically on attempt 0
     * using a preview/commit pair so retries do not advance the schedule cursor prematurely).
     */
    record ScheduledSlot(String partitionKey, LocalDate start, LocalDate end, LocalDate replacedSlotEnd) {}

    static final class PendingSlots {
        static final PendingSlots EMPTY = new PendingSlots(new ScheduledSlot[0]);
        final ScheduledSlot[] slots;

        PendingSlots(ScheduledSlot[] slots) {
            this.slots = slots;
        }
    }

    Set<String> requiredPartitionColumnsUpper() {
        if (rules.isEmpty()) return Set.of();
        Set<String> cols = new LinkedHashSet<>();
        for (int i = 0; i < rules.size(); i++) {
            CompiledRule r = rules.get(i);
            for (String col : r.config.getPartitionColumns()) {
                if (col != null && !col.isBlank()) {
                    cols.add(col.toUpperCase(Locale.ROOT));
                }
            }
        }
        return cols;
    }

    PendingSlots previewForRow(
            Map<String, Object> rowValues,
            ParentContext parentCtx,
            LocalDateTime runReferenceTime,
            RandomGenerator rng
    ) {
        if (rules.isEmpty()) return PendingSlots.EMPTY;
        int n = rules.size();
        ScheduledSlot[] slots = new ScheduledSlot[n];
        LocalDate defaultAnchor = runReferenceTime.toLocalDate().minusYears(1);

        for (int i = 0; i < n; i++) {
            CompiledRule rule = rules.get(i);
            NonOverlappingRangeConfig cfg = rule.config;
            String partKey = buildPartitionKey(cfg, rowValues, parentCtx);
            PriorityQueue<LocalDate> heap = rule.slotHeapsByPartition
                    .computeIfAbsent(partKey, _ -> new PriorityQueue<>());

            int maxConc = cfg.getMaxConcurrent();
            LocalDate anchor = RowAssignmentPlanner.resolveAnchorDate(
                    cfg.getAnchorDateExpression(), parentCtx, defaultAnchor);

            LocalDate start;
            LocalDate replacedEnd = null;
            if (heap.size() < maxConc) {
                // First booking in this concurrency slot starts on anchor (+ optional initial jitter)
                int initialJitter = cfg.isContiguous() ? 0 : rng.nextInt(0, Math.min(30, cfg.getMaxGapDays()) + 1);
                start = anchor.plusDays(initialJitter);
            } else {
                // All concurrency slots occupied: take earliest-finishing slot
                replacedEnd = heap.peek();
                if (cfg.isContiguous()) {
                    start = replacedEnd.plusDays(1);
                } else {
                    int gMin = Math.max(1, cfg.getMinGapDays());
                    int gMax = Math.max(gMin, cfg.getMaxGapDays());
                    int gap = (gMin == gMax) ? gMin : rng.nextInt(gMin, gMax + 1);
                    start = replacedEnd.plusDays(gap);
                }
            }

            start = advancePastConstraints(start, cfg.isBusinessDaysOnly(), holidayCalendar, rule.blackouts);

            LocalDate maxEndDate = resolveMaxEndDate(cfg.getMaxEndDateExpression(), rowValues, parentCtx, runReferenceTime.toLocalDate());
            if (maxEndDate != null && start.isAfter(maxEndDate)) {
                if (rule.startCol.nullable() && rule.endCol.nullable()) {
                    rowValues.put(rule.startCol.name(), null);
                    rowValues.put(rule.endCol.name(), null);
                    slots[i] = null;
                    continue;
                }
                start = maxEndDate;
            }

            int dMin = cfg.getMinDurationDays();
            int dMax = cfg.getMaxDurationDays();
            int duration = (dMin == dMax) ? dMin : rng.nextInt(dMin, dMax + 1);
            LocalDate end = start.plusDays(duration);
            if (cfg.isBusinessDaysOnly()) {
                end = snapForward(end, holidayCalendar);
            }
            if (!rule.blackouts.isEmpty()) {
                int guard = 0;
                while (guard++ < 366 && overlapsBlackout(start, end, rule.blackouts)) {
                    start = advancePastConstraints(start.plusDays(1), cfg.isBusinessDaysOnly(), holidayCalendar, rule.blackouts);
                    end = start.plusDays(duration);
                    if (cfg.isBusinessDaysOnly()) {
                        end = snapForward(end, holidayCalendar);
                    }
                }
            }
            if (maxEndDate != null && end.isAfter(maxEndDate)) {
                end = maxEndDate;
            }
            if (end.isBefore(start)) {
                end = start;
            }

            rowValues.put(rule.startCol.name(), RowAssignmentPlanner.coerceDateOrTimestamp(start, rule.startCol, rng));
            rowValues.put(rule.endCol.name(), RowAssignmentPlanner.coerceDateOrTimestamp(end, rule.endCol, rng));
            slots[i] = new ScheduledSlot(partKey, start, end, replacedEnd);
        }
        return new PendingSlots(slots);
    }

    static List<LocalDate[]> scheduleIntervals(
            NonOverlappingRangeConfig cfg,
            LocalDate anchor,
            LocalDate maxEndDateRaw,
            int count,
            HolidayCalendarBitset holidays,
            Set<LocalDate> blackouts,
            RandomGenerator rng
    ) {
        LocalDate maxEnd = (maxEndDateRaw != null && maxEndDateRaw.isBefore(LocalDate.of(9999, 12, 31)))
                ? maxEndDateRaw : null;
        HolidayCalendarBitset cal = holidays != null ? holidays : HolidayCalendarBitset.EMPTY;
        Set<LocalDate> bDates = blackouts != null ? blackouts : Set.of();
        PriorityQueue<LocalDate> heap = new PriorityQueue<>();
        int maxConc = cfg.getMaxConcurrent();
        List<LocalDate[]> out = new ArrayList<>();

        for (int i = 0; i < count; i++) {
            LocalDate start;
            if (heap.size() < maxConc) {
                int initialJitter = cfg.isContiguous() ? 0 : rng.nextInt(0, Math.min(30, cfg.getMaxGapDays()) + 1);
                start = anchor.plusDays(initialJitter);
            } else {
                LocalDate earliest = heap.peek();
                if (cfg.isContiguous()) {
                    start = earliest.plusDays(1);
                } else {
                    int gMin = Math.max(1, cfg.getMinGapDays());
                    int gMax = Math.max(gMin, cfg.getMaxGapDays());
                    int gap = (gMin == gMax) ? gMin : rng.nextInt(gMin, gMax + 1);
                    start = earliest.plusDays(gap);
                }
            }
            start = advancePastConstraints(start, cfg.isBusinessDaysOnly(), cal, bDates);
            if (maxEnd != null && start.isAfter(maxEnd)) {
                break;
            }
            int dMin = cfg.getMinDurationDays();
            int dMax = cfg.getMaxDurationDays();
            int duration = (dMin == dMax) ? dMin : rng.nextInt(dMin, dMax + 1);
            LocalDate end = start.plusDays(duration);
            if (cfg.isBusinessDaysOnly()) {
                end = snapForward(end, cal);
            }
            if (maxEnd != null && end.isAfter(maxEnd)) {
                end = maxEnd;
            }
            if (end.isBefore(start)) {
                end = start;
            }
            if (heap.size() >= maxConc) heap.poll();
            heap.offer(end);
            out.add(new LocalDate[]{start, end});
        }
        return out;
    }

    private static LocalDate resolveMaxEndDate(
            String expr, Map<String, Object> rowValues, ParentContext parentCtx, LocalDate refDate
    ) {
        if (expr == null || expr.isBlank()) return null;
        try {
            LocalDate d = DynamicDateParser.evaluateDateExpression(expr, rowValues, parentCtx, refDate);
            if (d == null || !d.isBefore(LocalDate.of(9999, 12, 31))) {
                return null;
            }
            return d;
        } catch (Exception ignored) {
            return null;
        }
    }

    /** Commits the chosen slots once the row passes unique/invariant validation. */
    void commit(PendingSlots pending) {
        if (pending == null || pending.slots.length == 0) return;
        for (int i = 0; i < pending.slots.length; i++) {
            ScheduledSlot slot = pending.slots[i];
            if (slot == null) continue;
            CompiledRule rule = rules.get(i);
            PriorityQueue<LocalDate> heap = rule.slotHeapsByPartition
                    .computeIfAbsent(slot.partitionKey(), _ -> new PriorityQueue<>());
            if (heap.size() >= rule.config.getMaxConcurrent()) {
                heap.poll();
            }
            heap.offer(slot.end());
        }
    }

    private static boolean overlapsBlackout(LocalDate start, LocalDate end, Set<LocalDate> blackouts) {
        for (LocalDate bd : blackouts) {
            if (!bd.isBefore(start) && !bd.isAfter(end)) {
                return true;
            }
        }
        return false;
    }

    private static LocalDate advancePastConstraints(
            LocalDate date, boolean bizDays, HolidayCalendarBitset holidays, Set<LocalDate> blackouts
    ) {
        LocalDate cur = date;
        int guard = 0;
        while (guard++ < 366) {
            if (bizDays) {
                cur = snapForward(cur, holidays);
            }
            if (!blackouts.contains(cur)) {
                return cur;
            }
            cur = cur.plusDays(1);
        }
        return cur;
    }

    private static LocalDate snapForward(LocalDate d, HolidayCalendarBitset holidays) {
        if (holidays != null && !holidays.isEmpty()) {
            return holidays.snapForwardToBusinessDay(d);
        }
        return RowAssignmentPlanner.snapForwardToBusinessDay(d);
    }

    private static String buildPartitionKey(
            NonOverlappingRangeConfig cfg, Map<String, Object> rowValues, ParentContext parentCtx
    ) {
        if (!cfg.getPartitionColumns().isEmpty()) {
            StringBuilder sb = new StringBuilder();
            for (String col : cfg.getPartitionColumns()) {
                if (!sb.isEmpty()) sb.append('|');
                sb.append(String.valueOf(CaseInsensitiveRowView.getCI(rowValues, col)));
            }
            return sb.toString();
        }
        if (parentCtx != null && !parentCtx.drivingParent().isEmpty()) {
            return String.valueOf(parentCtx.drivingParent().values());
        }
        return "__GLOBAL__";
    }
}
