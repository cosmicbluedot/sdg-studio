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
        final boolean singleColumn;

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

        Tracker(List<String> columns, boolean primaryKey, String wherePredicate) {
            this.columns = List.copyOf(columns);
            this.primaryKey = primaryKey;
            this.wherePredicate = (wherePredicate != null && !wherePredicate.isBlank()) ? wherePredicate : null;
            this.singleColumn = this.columns.size() == 1;
            this.progressionMode = this.singleColumn && this.wherePredicate == null;
            this.compositeSeen = this.singleColumn ? null : new HashSet<>();
        }

        boolean applies(Map<String, Object> row) {
            if (wherePredicate == null) return true;
            return SpelExpressionEvaluator.SHARED.evaluateBoolean(wherePredicate, row, ParentContext.EMPTY);
        }

        boolean isAvailable(Map<String, Object> row) {
            if (!applies(row)) return true;
            if (singleColumn) {
                Object val = CaseInsensitiveRowView.getCI(row, columns.getFirst());
                if (!primaryKey && val == null) {
                    return true; // SQL UNIQUE allows multiple NULLs
                }
                if (progressionMode) {
                    return isAvailableInProgression(val);
                }
                return singleSeen == null || !singleSeen.contains(val);
            }
            List<Object> key = extractKey(row);
            if (!primaryKey && key.stream().allMatch(Objects::isNull)) {
                return true; // SQL UNIQUE allows multiple all-NULL tuples
            }
            return !compositeSeen.contains(key);
        }

        void record(Map<String, Object> row) {
            if (!applies(row)) return;
            if (singleColumn) {
                Object val = CaseInsensitiveRowView.getCI(row, columns.getFirst());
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
            if (primaryKey || key.stream().anyMatch(Objects::nonNull)) {
                compositeSeen.add(key);
            }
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
            List<Object> tuple = new ArrayList<>(columns.size());
            for (String col : columns) {
                tuple.add(CaseInsensitiveRowView.getCI(row, col));
            }
            return tuple;
        }
    }

    private final List<Tracker> trackers;

    UniqueConstraintGuard(TableDef table) {
        this(table, List.of());
    }

    UniqueConstraintGuard(TableDef table, List<LogicalUniqueKeyConfig> logicalUniqueKeys) {
        List<Tracker> all = new ArrayList<>();
        boolean hasPrimaryKeyTracker = false;
        for (UniqueConstraintDef uc : table.uniqueConstraints()) {
            if (uc.primaryKey()) {
                hasPrimaryKeyTracker = true;
            }
            all.add(new Tracker(uc.columns(), uc.primaryKey(), null));
        }
        if (!hasPrimaryKeyTracker && !table.primaryKeyColumns().isEmpty()) {
            all.add(new Tracker(table.primaryKeyColumns(), true, null));
        }
        if (logicalUniqueKeys != null) {
            for (LogicalUniqueKeyConfig luk : logicalUniqueKeys) {
                if (luk != null && !luk.getColumns().isEmpty()) {
                    all.add(new Tracker(luk.getColumns(), false, luk.getWhere()));
                }
            }
        }
        this.trackers = List.copyOf(all);
    }

    boolean allSatisfied(Map<String, Object> row) {
        for (Tracker t : trackers) {
            if (!t.isAvailable(row)) return false;
        }
        return true;
    }

    void record(Map<String, Object> row) {
        for (Tracker t : trackers) {
            t.record(row);
        }
    }

    void applyFallback(TableDef table, Map<String, Object> row, int rowIndex) {
        for (Tracker t : trackers) {
            if (!t.isAvailable(row) && !t.columns.isEmpty()) {
                String lastColName = t.columns.getLast();
                table.findColumn(lastColName).ifPresent(col -> {
                    String suffix = Integer.toString(rowIndex + 1);
                    if (col.logicalType() == LogicalType.STRING || col.logicalType() == LogicalType.CHAR) {
                        int maxLen = col.effectiveMaxLength(16);
                        String fallback = suffix.length() > maxLen
                                ? suffix.substring(suffix.length() - maxLen)
                                : "0".repeat(Math.max(0, Math.min(maxLen, 8) - suffix.length())) + suffix;
                        row.put(col.name(), fallback);
                    } else if (col.logicalType() == LogicalType.INTEGER) {
                        row.put(col.name(), 1_000_000 + rowIndex);
                    } else if (col.logicalType() == LogicalType.BIGINT) {
                        row.put(col.name(), 1_000_000_000L + rowIndex);
                    }
                });
            }
        }
    }
}
