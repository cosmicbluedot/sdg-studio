package dev.sdg.core.schema;

import dev.sdg.core.api.PublicApi;

import java.util.List;

/**
 * Parsed temporal exclusion constraint (e.g. PostgreSQL {@code EXCLUDE USING gist (room_id WITH =, daterange(start_date, end_date, '[)') WITH &&)}).
 */
@PublicApi
public record ExclusionConstraintDef(
        String name,
        List<String> partitionColumns,
        String startColumn,
        String endColumn,
        String rangeExpression
) {
    public ExclusionConstraintDef {
        partitionColumns = partitionColumns == null ? List.of() : List.copyOf(partitionColumns);
    }
}
