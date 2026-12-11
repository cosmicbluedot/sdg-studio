package dev.sdg.core.generator;

import dev.sdg.core.schema.LogicalType;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.schema.UniqueConstraintDef;

import java.util.*;

/**
 * Tracks Primary Key and UNIQUE constraint tuples per table and provides deterministic collision
 * fallback when bounded retry attempts are exhausted.
 */
final class UniqueConstraintGuard {

    private static final class Tracker {
        final UniqueConstraintDef constraint;
        final Set<List<Object>> seen = new HashSet<>();

        Tracker(UniqueConstraintDef constraint) {
            this.constraint = constraint;
        }

        boolean isAvailable(Map<String, Object> row) {
            List<Object> key = extractKey(row);
            if (!constraint.primaryKey() && key.stream().allMatch(Objects::isNull)) {
                return true; // SQL UNIQUE allows multiple NULLs
            }
            return !seen.contains(key);
        }

        void record(Map<String, Object> row) {
            List<Object> key = extractKey(row);
            if (constraint.primaryKey() || key.stream().anyMatch(Objects::nonNull)) {
                seen.add(key);
            }
        }

        private List<Object> extractKey(Map<String, Object> row) {
            List<Object> tuple = new ArrayList<>(constraint.columns().size());
            for (String col : constraint.columns()) {
                tuple.add(lookupCI(row, col));
            }
            return tuple;
        }

        private static Object lookupCI(Map<String, Object> map, String key) {
            if (map.containsKey(key)) return map.get(key);
            for (Map.Entry<String, Object> e : map.entrySet()) {
                if (e.getKey().equalsIgnoreCase(key)) return e.getValue();
            }
            return null;
        }
    }

    private final List<Tracker> trackers;

    UniqueConstraintGuard(TableDef table) {
        this.trackers = table.uniqueConstraints().stream().map(Tracker::new).toList();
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
            if (!t.isAvailable(row)) {
                String lastColName = t.constraint.columns().getLast();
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
