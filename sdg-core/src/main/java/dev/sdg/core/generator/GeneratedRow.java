package dev.sdg.core.generator;

import dev.sdg.core.schema.TableId;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Single generated (or seeded) table row.
 */
public record GeneratedRow(
        TableId tableId,
        long rowIndex,
        Map<String, Object> values,
        String scenarioName
) {
    public GeneratedRow {
        if (!(values instanceof FrozenIndexedRow)) {
            values = Collections.unmodifiableMap(new LinkedHashMap<>(values));
        }
    }

    public Object get(String columnName) {
        if (values instanceof CaseInsensitiveLookup ci) {
            return ci.getIgnoreCase(columnName);
        }
        if (values.containsKey(columnName)) return values.get(columnName);
        for (Map.Entry<String, Object> e : values.entrySet()) {
            if (e.getKey().equalsIgnoreCase(columnName)) return e.getValue();
        }
        return null;
    }
}
