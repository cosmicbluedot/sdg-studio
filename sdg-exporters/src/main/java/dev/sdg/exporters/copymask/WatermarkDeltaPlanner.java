package dev.sdg.exporters.copymask;

import dev.sdg.core.dialect.DatabaseDialect;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.TableDef;
import dev.sdg.exporters.subset.SubsetSqlSupport;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;

/**
 * Plans parameterized incremental watermark delta queries for Copy-and-Mask runs.
 * Validates watermark columns via {@link TableDef#findColumn(String)} and quotes them via
 * {@link DatabaseDialect#quoteIdentifier(String)}. Resolves {@code since="AUTO"} strictly from
 * {@link CopyMaskCheckpointStore.TableStatus#COMPLETED} checkpoints.
 */
public final class WatermarkDeltaPlanner {

    public static final String AUTO_SINCE = "AUTO";

    public record WatermarkSpec(
            String column,
            String sinceInclusive,
            String untilInclusive,
            boolean inclusiveLower
    ) {
        public WatermarkSpec(String column, String sinceInclusive, String untilInclusive) {
            this(column, sinceInclusive, untilInclusive, true);
        }
    }

    public record PlannedDeltaPredicate(
            ColumnDef watermarkColumn,
            String whereClause,
            List<Object> parameters,
            List<ColumnDef> paramColumns,
            String resolvedSince
    ) {}

    private WatermarkDeltaPlanner() {}

    public static Optional<String> resolveEffectiveSince(
            TableDef table,
            WatermarkSpec spec,
            CopyMaskCheckpointStore checkpointStore
    ) {
        if (spec == null || spec.sinceInclusive() == null || spec.sinceInclusive().isBlank()) {
            return Optional.empty();
        }
        String raw = spec.sinceInclusive().trim();
        if (!AUTO_SINCE.equalsIgnoreCase(raw)) {
            return Optional.of(raw);
        }
        if (checkpointStore == null) {
            return Optional.empty();
        }
        return checkpointStore.findLatestCompleted(table.id().qualifiedName())
                .filter(cp -> cp.tableStatus() == CopyMaskCheckpointStore.TableStatus.COMPLETED)
                .map(CopyMaskCheckpointStore.TableCheckpoint::lastWatermark)
                .filter(wm -> wm != null && !wm.isBlank());
    }

    public static Optional<PlannedDeltaPredicate> plan(
            DatabaseDialect dialect,
            TableDef table,
            WatermarkSpec spec,
            CopyMaskCheckpointStore checkpointStore,
            List<ColumnDef> pkCols,
            List<Object> tieBreakerPkCursor
    ) {
        if (spec == null || spec.column() == null || spec.column().isBlank()) {
            return Optional.empty();
        }
        ColumnDef wmCol = table.findColumn(spec.column())
                .orElseThrow(() -> new IllegalArgumentException(
                        "Incremental watermark column '" + spec.column()
                                + "' not found on table " + table.id().qualifiedName()));

        Optional<String> effectiveSinceOpt = resolveEffectiveSince(table, spec, checkpointStore);
        String sinceStr = effectiveSinceOpt.orElse(null);
        String untilStr = (spec.untilInclusive() != null && !spec.untilInclusive().isBlank())
                ? spec.untilInclusive().trim() : null;

        if (sinceStr == null && untilStr == null) {
            return Optional.empty();
        }

        String quotedWm = dialect.quoteIdentifier(wmCol.name());
        List<Object> params = new ArrayList<>();
        List<ColumnDef> paramCols = new ArrayList<>();
        StringBuilder where = new StringBuilder();

        if (sinceStr != null) {
            Object sinceVal = parseTypedValue(sinceStr, wmCol);
            if (tieBreakerPkCursor != null && !tieBreakerPkCursor.isEmpty()
                    && pkCols != null && pkCols.size() == tieBreakerPkCursor.size()) {
                String pkPred = SubsetSqlSupport.buildLexicographicalCursorPredicate(dialect, pkCols);
                where.append("((").append(quotedWm).append(" > ?) OR (")
                        .append(quotedWm).append(" = ? AND (").append(pkPred).append(")))");
                params.add(sinceVal);
                paramCols.add(wmCol);
                params.add(sinceVal);
                paramCols.add(wmCol);
                int n = pkCols.size();
                for (int i = 0; i < n; i++) {
                    for (int j = 0; j <= i; j++) {
                        params.add(tieBreakerPkCursor.get(j));
                        paramCols.add(pkCols.get(j));
                    }
                }
            } else {
                where.append('(').append(quotedWm)
                        .append(spec.inclusiveLower() ? " >= ?)" : " > ?)");
                params.add(sinceVal);
                paramCols.add(wmCol);
            }
        }

        if (untilStr != null) {
            if (!where.isEmpty()) {
                where.append(" AND ");
            }
            where.append('(').append(quotedWm).append(" <= ?)");
            params.add(parseTypedValue(untilStr, wmCol));
            paramCols.add(wmCol);
        }

        return Optional.of(new PlannedDeltaPredicate(wmCol, where.toString(), params, paramCols, sinceStr));
    }

    public static String formatWatermarkValue(Object value) {
        if (value == null) return null;
        if (value instanceof Timestamp ts) {
            return ts.toLocalDateTime().toString();
        }
        if (value instanceof java.sql.Date d) {
            return d.toLocalDate().toString();
        }
        return value.toString();
    }

    public static Object parseTypedValue(String raw, ColumnDef col) {
        if (raw == null) return null;
        String trimmed = raw.trim();
        if (col == null || col.logicalType() == null) return trimmed;
        return switch (col.logicalType()) {
            case INTEGER -> Integer.valueOf(trimmed);
            case BIGINT -> Long.valueOf(trimmed);
            case DECIMAL -> new BigDecimal(trimmed);
            case DOUBLE -> Double.valueOf(trimmed);
            case BOOLEAN -> Boolean.valueOf(trimmed.toLowerCase(Locale.ROOT));
            case DATE -> LocalDate.parse(trimmed.length() >= 10 ? trimmed.substring(0, 10) : trimmed);
            case TIME -> LocalTime.parse(trimmed);
            case TIMESTAMP -> parseLocalDateTime(trimmed);
            case UUID -> UUID.fromString(trimmed);
            default -> trimmed;
        };
    }

    private static LocalDateTime parseLocalDateTime(String s) {
        if (s.endsWith("Z") || s.matches(".*[+-]\\d{2}:?\\d{2}$")) {
            return LocalDateTime.ofInstant(Instant.parse(s), ZoneOffset.UTC);
        }
        return LocalDateTime.parse(s.replace(' ', 'T'));
    }
}
