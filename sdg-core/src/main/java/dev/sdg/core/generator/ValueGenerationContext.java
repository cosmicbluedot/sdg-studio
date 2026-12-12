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
 * including optional cross-table {@link ParentContext} ({@code #parent}, {@code #fk}, {@code #step}).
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
        LocalDateTime referenceDateTime,
        ParentContext parentContext
) {
    public ValueGenerationContext(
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
        this(table, column, rule, rowIndex, rng, faker, currentRow, defaultEdgeCaseRate,
                referenceDateTime, ParentContext.EMPTY);
    }

    public ValueGenerationContext {
        parentContext = parentContext == null ? ParentContext.EMPTY : parentContext;
    }

    public ValueGenerationContext withRule(ColumnRuleConfig nextRule) {
        return new ValueGenerationContext(
                table, column, nextRule, rowIndex, rng, faker, currentRow,
                defaultEdgeCaseRate, referenceDateTime, parentContext);
    }

    /**
     * Looks up a column value either from cross-table paths ({@code parent.<col>}, {@code fk.<fkCol>.<col>},
     * or SpEL {@code #parent['...']}) or from the current row map (case-insensitive O(1) when wrapped).
     */
    public Object lookupRowValue(String columnRef) {
        if (columnRef == null || columnRef.isBlank()) return null;
        if (SpelExpressionEvaluator.looksLikeSpel(columnRef)) {
            return SpelExpressionEvaluator.SHARED.evaluate(columnRef, currentRow, parentContext);
        }
        Object fromParent = parentContext.resolvePath(columnRef);
        if (fromParent != null) return fromParent;
        return CaseInsensitiveRowView.getCI(currentRow, columnRef);
    }
}
