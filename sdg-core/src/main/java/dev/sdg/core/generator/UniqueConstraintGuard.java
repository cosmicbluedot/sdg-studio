package dev.sdg.core.generator;

import dev.sdg.core.config.LogicalUniqueKeyConfig;
import dev.sdg.core.schema.LogicalType;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.schema.UniqueConstraintDef;

import java.util.*;

/**
 * Tracks Primary Key, physical SQL UNIQUE constraints, and logical / filtered unique keys
 * ({@link LogicalUniqueKeyConfig} with optional SpEL {@code where} predicate) per table,
 * providing deterministic collision fallback when bounded retry attempts are exhausted.
 */
final class UniqueConstraintGuard {

    private static final class Tracker {
        final List<String> columns;
        final boolean primaryKey;
        final String wherePredicate;
        final FastSpelCompiler.FastEvaluator compiledWhere;
        final boolean singleColumn;
        final int singleColIdx;
        final int[] colIndices;

        // O(1)-memory arithmetic progression fast path for sequential single-column Integer/Long keys
        private boolean progressionMode;
        private boolean progIsLong;
        private long progFirst;
        private long progStep;
        private long progMax;
        private long progCount;

        // Spill / general-purpose sets (allocated lazily only when needed)
        private Set<Object> singleSeen;
        private Set<List<Object>> compositeSeen;

        Tracker(List<String> columns, boolean primaryKey, String wherePredicate, TableColumnLayout layout) {
            this.columns = List.copyOf(columns);
            this.primaryKey = primaryKey;
            this.wherePredicate = (wherePredicate != null && !wherePredicate.isBlank()) ? wherePredicate : null;
            this.compiledWhere = (this.wherePredicate != null && layout != null)
                    ? FastSpelCompiler.tryCompileForLayout(this.wherePredicate, layout)
                    : null;
            this.singleColumn = this.columns.size() == 1;
            this.colIndices = new int[this.columns.size()];
            for (int i = 0; i < this.columns.size(); i++) {
                this.colIndices[i] = layout != null ? layout.indexOf(this.columns.get(i)) : -1;
            }
            this.singleColIdx = this.singleColumn ? this.colIndices[0] : -1;
            this.progressionMode = this.singleColumn && this.wherePredicate == null;
            this.compositeSeen = this.singleColumn ? null : new HashSet<>();
        }

        boolean applies(Map<String, Object> row) {
            if (wherePredicate == null) return true;
            if (compiledWhere != null) {
                Object val = compiledWhere.eval(row, ParentContext.EMPTY);
                if (val instanceof Boolean b) return b;
                if (val instanceof Number n) return n.doubleValue() != 0.0;
                if (val instanceof String s) return Boolean.parseBoolean(s.trim());
                return false;
            }
            return SpelExpressionEvaluator.SHARED.evaluateBoolean(wherePredicate, row, ParentContext.EMPTY);
        }

        private Object readColumn(Map<String, Object> row, int colIdx, String colName) {
            if (colIdx >= 0 && row instanceof IndexedRow ir) {
                return ir.getByIndex(colIdx);
            }
            return CaseInsensitiveRowView.getCI(row, colName);
        }

        boolean isAvailable(Map<String, Object> row) {
            if (!applies(row)) return true;
            if (singleColumn) {
                Object val = readColumn(row, singleColIdx, columns.getFirst());
                if (!primaryKey && val == null) {
                    return true; // SQL UNIQUE allows multiple NULLs
                }
                if (progressionMode) {
                    return isAvailableInProgression(val);
                }
                return singleSeen == null || !singleSeen.contains(val);
            }
            List<Object> key = extractKey(row);
            if (!primaryKey && allNull(key)) {
                return true; // SQL UNIQUE allows multiple all-NULL tuples
            }
            return !compositeSeen.contains(key);
        }

        void record(Map<String, Object> row) {
            if (!applies(row)) return;
            if (singleColumn) {
                Object val = readColumn(row, singleColIdx, columns.getFirst());
                if (!primaryKey && val == null) {
                    return;
                }
                if (progressionMode && tryRecordProgression(val)) {
                    return;
                }
                if (progressionMode) {
                    spillProgressionToSingleSet();
                } else if (singleSeen == null) {
                    singleSeen = new HashSet<>();
                }
                singleSeen.add(val);
                return;
            }
            List<Object> key = extractKey(row);
            if (primaryKey || !allNull(key)) {
                compositeSeen.add(key);
            }
        }

        private static boolean allNull(List<Object> key) {
            for (int i = 0; i < key.size(); i++) {
                if (key.get(i) != null) return false;
            }
            return true;
        }

        private boolean isAvailableInProgression(Object val) {
            if (progCount == 0L) return true;
            if (!matchesProgressionType(val)) return true;
            long v = ((Number) val).longValue();
            if (progCount == 1L) {
                return v != progFirst;
            }
            if (v < progFirst || v > progMax) {
                return true;
            }
            return (v - progFirst) % progStep != 0L;
        }

        private boolean tryRecordProgression(Object val) {
            if (progCount == 0L) {
                if (val instanceof Integer i && i >= 0) {
                    progIsLong = false;
                    progFirst = i;
                    progMax = i;
                    progCount = 1L;
                    return true;
                }
                if (val instanceof Long l && l >= 0L) {
                    progIsLong = true;
                    progFirst = l;
                    progMax = l;
                    progCount = 1L;
                    return true;
                }
                return false;
            }
            if (!matchesProgressionType(val)) {
                return false;
            }
            long v = ((Number) val).longValue();
            if (progCount == 1L) {
                if (v > progFirst) {
                    progStep = v - progFirst;
                    progMax = v;
                    progCount = 2L;
                    return true;
                }
                return false;
            }
            if (progMax <= Long.MAX_VALUE - progStep && v == progMax + progStep) {
                progMax = v;
                progCount++;
                return true;
            }
            return false;
        }

        private boolean matchesProgressionType(Object val) {
            return progIsLong ? (val instanceof Long) : (val instanceof Integer);
        }

        private void spillProgressionToSingleSet() {
            progressionMode = false;
            singleSeen = new HashSet<>((int) Math.min(Integer.MAX_VALUE, Math.max(16L, progCount * 2L)));
            for (long k = 0L; k < progCount; k++) {
                long v = progFirst + k * progStep;
                if (progIsLong) {
                    singleSeen.add(Long.valueOf(v));
                } else {
                    singleSeen.add(Integer.valueOf((int) v));
                }
            }
        }

        private List<Object> extractKey(Map<String, Object> row) {
            int n = columns.size();
            List<Object> tuple = new ArrayList<>(n);
            for (int i = 0; i < n; i++) {
                tuple.add(readColumn(row, colIndices[i], columns.get(i)));
            }
            return tuple;
        }
    }

    private final Tracker[] trackers;

    UniqueConstraintGuard(TableDef table) {
        this(table, List.of(), null);
    }

    UniqueConstraintGuard(TableDef table, List<LogicalUniqueKeyConfig> logicalUniqueKeys) {
        this(table, logicalUniqueKeys, null);
    }

    UniqueConstraintGuard(TableDef table, List<LogicalUniqueKeyConfig> logicalUniqueKeys, TableColumnLayout layout) {
        List<Tracker> all = new ArrayList<>();
        boolean hasPrimaryKeyTracker = false;
        for (UniqueConstraintDef uc : table.uniqueConstraints()) {
            if (uc.primaryKey()) {
                hasPrimaryKeyTracker = true;
            }
            all.add(new Tracker(uc.columns(), uc.primaryKey(), null, layout));
        }
        if (!hasPrimaryKeyTracker && !table.primaryKeyColumns().isEmpty()) {
            all.add(new Tracker(table.primaryKeyColumns(), true, null, layout));
        }
        if (logicalUniqueKeys != null) {
            for (LogicalUniqueKeyConfig luk : logicalUniqueKeys) {
                if (luk != null && !luk.getColumns().isEmpty()) {
                    all.add(new Tracker(luk.getColumns(), false, luk.getWhere(), layout));
                }
            }
        }
        this.trackers = all.toArray(Tracker[]::new);
    }

    boolean allSatisfied(Map<String, Object> row) {
        for (int i = 0; i < trackers.length; i++) {
            if (!trackers[i].isAvailable(row)) return false;
        }
        return true;
    }

    void record(Map<String, Object> row) {
        for (int i = 0; i < trackers.length; i++) {
            trackers[i].record(row);
        }
    }

    void applyFallback(TableDef table, Map<String, Object> row, long rowIndex) {
        for (int i = 0; i < trackers.length; i++) {
            Tracker t = trackers[i];
            if (!t.isAvailable(row) && !t.columns.isEmpty()) {
                String lastColName = t.columns.getLast();
                table.findColumn(lastColName).ifPresent(col -> {
                    String suffix = Long.toString(rowIndex + 1L);
                    if (col.logicalType() == LogicalType.STRING || col.logicalType() == LogicalType.CHAR) {
                        int maxLen = col.effectiveMaxLength(16);
                        String fallback = suffix.length() > maxLen
                                ? suffix.substring(suffix.length() - maxLen)
                                : "0".repeat(Math.max(0, Math.min(maxLen, 8) - suffix.length())) + suffix;
                        row.put(col.name(), fallback);
                    } else if (col.logicalType() == LogicalType.INTEGER) {
                        row.put(col.name(), (int) (1_000_000L + rowIndex));
                    } else if (col.logicalType() == LogicalType.BIGINT) {
                        row.put(col.name(), 1_000_000_000L + rowIndex);
                    }
                });
            }
        }
    }
}
