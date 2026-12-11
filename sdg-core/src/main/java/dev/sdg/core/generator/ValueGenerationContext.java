package dev.sdg.core.generator;

import dev.sdg.core.config.ColumnRuleConfig;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.TableDef;
import net.datafaker.Faker;

import java.time.LocalDateTime;
import java.util.Map;
import java.util.random.RandomGenerator;

/**
 * Immutable context passed to every {@link ValueGeneratorStrategy} invocation,
 * eliminating long parameter lists across column value generators.
 */
public record ValueGenerationContext(
        TableDef table,
        ColumnDef column,
        ColumnRuleConfig rule,
        long rowIndex,
        RandomGenerator rng,
        Faker faker,
        Map<String, Object> currentRow,
        double defaultEdgeCaseRate,
        LocalDateTime referenceDateTime
) {
    public ValueGenerationContext withRule(ColumnRuleConfig nextRule) {
        return new ValueGenerationContext(
                table, column, nextRule, rowIndex, rng, faker, currentRow, defaultEdgeCaseRate, referenceDateTime);
    }

    public Object lookupRowValue(String columnName) {
        if (currentRow == null || columnName == null) return null;
        if (currentRow.containsKey(columnName)) return currentRow.get(columnName);
        for (Map.Entry<String, Object> e : currentRow.entrySet()) {
            if (e.getKey().equalsIgnoreCase(columnName)) return e.getValue();
        }
        return null;
    }
}
