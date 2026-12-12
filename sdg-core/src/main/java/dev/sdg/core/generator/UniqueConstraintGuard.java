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
        final Set<List<Object>> seen = new HashSet<>();

        Tracker(List<String> columns, boolean primaryKey, String wherePredicate) {
            this.columns = List.copyOf(columns);
            this.primaryKey = primaryKey;
            this.wherePredicate = (wherePredicate != null && !wherePredicate.isBlank()) ? wherePredicate : null;
        }

        boolean applies(Map<String, Object> row) {
            if (wherePredicate == null) return true;
            return SpelExpressionEvaluator.SHARED.evaluateBoolean(wherePredicate, row, ParentContext.EMPTY);
        }

        boolean isAvailable(Map<String, Object> row) {
            if (!applies(row)) return true;
            List<Object> key = extractKey(row);
            if (!primaryKey && key.stream().allMatch(Objects::isNull)) {
                return true; // SQL UNIQUE allows multiple all-NULL tuples
            }
            return !seen.contains(key);
        }

        void record(Map<String, Object> row) {
            if (!applies(row)) return;
            List<Object> key = extractKey(row);
            if (primaryKey || key.stream().anyMatch(Objects::nonNull)) {
                seen.add(key);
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
        for (UniqueConstraintDef uc : table.uniqueConstraints()) {
            all.add(new Tracker(uc.columns(), uc.primaryKey(), null));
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
