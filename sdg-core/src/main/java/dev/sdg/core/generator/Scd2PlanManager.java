package dev.sdg.core.generator;

import dev.sdg.core.config.TableConfig;
import dev.sdg.core.planner.TablePlan;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.ForeignKeyDef;
import dev.sdg.core.schema.LogicalType;
import dev.sdg.core.schema.TableDef;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.random.RandomGenerator;

/**
 * Plans and applies Slowly Changing Dimension (SCD Type 2) effective-date history chains,
 * ensuring non-overlapping effective/expiration windows and shared entity/FK keys across versions.
 */
final class Scd2PlanManager {

    record Slot(
            int entityIdx,
            boolean isFirstVersion,
            LocalDate effectiveDate,
            LocalDate expirationDate,
            boolean isCurrent
    ) {}

    private final TableConfig.Scd2Config config;
    private final TableDef table;
    private final List<Slot> slots;
    private final Map<Integer, Object> entityKeys = new HashMap<>();
    private final Map<Integer, Map<String, Object>> entityFks = new HashMap<>();

    private Scd2PlanManager(TableConfig.Scd2Config config, TableDef table, List<Slot> slots) {
        this.config = config;
        this.table = table;
        this.slots = slots;
    }

    static Scd2PlanManager createIfConfigured(
            TableConfig.Scd2Config scd2,
            TableDef table,
            int totalRows,
            LocalDate refDate,
            RandomGenerator rng
    ) {
        return createIfConfigured(scd2, table, totalRows, List.of(), refDate, rng);
    }

    static Scd2PlanManager createIfConfigured(
            TableConfig.Scd2Config scd2,
            TableDef table,
            int totalRows,
            List<RowAssignmentPlanner.RowAssignment> assignments,
            LocalDate refDate,
            RandomGenerator rng
    ) {
        if (scd2 == null || totalRows <= 0) return null;
        if (scd2.getEffectiveDateColumn() == null || table.findColumn(scd2.getEffectiveDateColumn()).isEmpty()) return null;
        if (scd2.getExpirationDateColumn() == null || table.findColumn(scd2.getExpirationDateColumn()).isEmpty()) return null;

        LocalDate earliestStart = DynamicDateParser.parseDate(scd2.getStartDate(), refDate);
        LocalDate openEnd = DynamicDateParser.parseDate(scd2.getOpenEndDate(), refDate);
        int minV = scd2.getMinVersions();
        int maxV = scd2.getMaxVersions();

        List<Slot> plan = new ArrayList<>(totalRows);
        int entityIdx = 0;
        int rowCursor = 0;
        while (rowCursor < totalRows) {
            // Respect contiguous driving-parent row slices so SCD2 entity versions never cross
            // parent boundaries and overwrite a different parent's FK values.
            int sliceEnd = computeDrivingParentSliceEnd(assignments, rowCursor, totalRows);
            int sliceRemaining = sliceEnd - rowCursor;
            while (sliceRemaining > 0) {
                int versions = (minV == maxV) ? minV : rng.nextInt(minV, maxV + 1);
                versions = Math.min(versions, sliceRemaining);
                long minWindowDays = Math.max(30L, versions * 25L);
                LocalDate latestStart = refDate.minusDays(minWindowDays);
                LocalDate start = earliestStart.isBefore(latestStart)
                        ? earliestStart.plusDays(rng.nextLong(Math.max(1L, ChronoUnit.DAYS.between(earliestStart, latestStart) + 1L)))
                        : latestStart;

                LocalDate curEff = start;
                for (int v = 0; v < versions; v++) {
                    boolean current = (v == versions - 1);
                    LocalDate curExp;
                    if (current) {
                        curExp = openEnd;
                    } else {
                        long maxStep = Math.max(5L, ChronoUnit.DAYS.between(curEff, refDate.minusDays((versions - 1 - v) * 2L)));
                        long dur = maxStep <= 10L ? Math.max(1L, maxStep) : rng.nextLong(10L, Math.min(120L, maxStep) + 1L);
                        curExp = curEff.plusDays(dur);
                    }
                    plan.add(new Slot(entityIdx, v == 0, curEff, curExp, current));
                    curEff = curExp.plusDays(1);
                }
                entityIdx++;
                sliceRemaining -= versions;
            }
            rowCursor = sliceEnd;
        }
        return new Scd2PlanManager(scd2, table, plan);
    }

    private static int computeDrivingParentSliceEnd(
            List<RowAssignmentPlanner.RowAssignment> assignments,
            int startIdx,
            int totalRows
    ) {
        if (assignments == null || startIdx >= assignments.size()) {
            return totalRows;
        }
        Map<String, Object> drivingParent = assignments.get(startIdx).drivingParentRow();
        if (drivingParent == null) {
            return totalRows;
        }
        int end = startIdx + 1;
        while (end < totalRows && end < assignments.size()
                && assignments.get(end).drivingParentRow() == drivingParent) {
            end++;
        }
        return end;
    }

    Slot slotForRow(int rowIndex) {
        return slots.get(rowIndex);
    }

    void applyPreFields(Slot slot, Map<String, Object> rowValues) {
        table.findColumn(config.getEffectiveDateColumn()).ifPresent(c ->
                rowValues.put(c.name(), toDateOrTimestamp(slot.effectiveDate(), c, LocalTime.MIN)));
        table.findColumn(config.getExpirationDateColumn()).ifPresent(c ->
                rowValues.put(c.name(), toDateOrTimestamp(slot.expirationDate(), c, LocalTime.of(23, 59, 59))));
        if (config.getCurrentFlagColumn() != null && !config.getCurrentFlagColumn().isBlank()) {
            table.findColumn(config.getCurrentFlagColumn()).ifPresent(c -> {
                Object flagVal = switch (c.logicalType()) {
                    case BOOLEAN -> slot.isCurrent();
                    case INTEGER -> slot.isCurrent() ? 1 : 0;
                    case BIGINT -> slot.isCurrent() ? 1L : 0L;
                    default -> slot.isCurrent() ? config.getCurrentFlagTrue() : config.getCurrentFlagFalse();
                };
                rowValues.put(c.name(), flagVal);
            });
        }
        if (!slot.isFirstVersion() && config.getEntityKeyColumn() != null && entityKeys.containsKey(slot.entityIdx())) {
            table.findColumn(config.getEntityKeyColumn()).ifPresent(c ->
                    rowValues.put(c.name(), entityKeys.get(slot.entityIdx())));
        }
    }

    boolean applySharedEntityFksIfSubsequent(Slot slot, Map<String, Object> rowValues) {
        if (!slot.isFirstVersion() && entityFks.containsKey(slot.entityIdx())) {
            rowValues.putAll(entityFks.get(slot.entityIdx()));
            return true;
        }
        return false;
    }

    void recordFirstVersionState(TablePlan tp, Slot slot, Map<String, Object> rowValues) {
        if (slot.isFirstVersion()) {
            if (config.getEntityKeyColumn() != null && !config.getEntityKeyColumn().isBlank()) {
                table.findColumn(config.getEntityKeyColumn()).ifPresent(c -> {
                    if (rowValues.containsKey(c.name())) {
                        entityKeys.put(slot.entityIdx(), rowValues.get(c.name()));
                    }
                });
            }
            if (!tp.activeForeignKeys().isEmpty()) {
                Map<String, Object> fkSnap = new LinkedHashMap<>();
                for (ForeignKeyDef fk : tp.activeForeignKeys()) {
                    for (String srcCol : fk.sourceColumns()) {
                        table.findColumn(srcCol).ifPresent(c -> {
                            if (rowValues.containsKey(c.name())) {
                                fkSnap.put(c.name(), rowValues.get(c.name()));
                            }
                        });
                    }
                }
                if (!fkSnap.isEmpty()) entityFks.put(slot.entityIdx(), fkSnap);
            }
        }
        // Evict entity state once the final/current version of this entity has been emitted (O(1) live memory)
        if (slot.isCurrent()) {
            entityKeys.remove(slot.entityIdx());
            entityFks.remove(slot.entityIdx());
        }
    }

    private static Object toDateOrTimestamp(LocalDate date, ColumnDef col, LocalTime time) {
        return col.logicalType() == LogicalType.TIMESTAMP ? LocalDateTime.of(date, time) : date;
    }
}
