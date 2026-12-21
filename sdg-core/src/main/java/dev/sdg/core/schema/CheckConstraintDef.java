package dev.sdg.core.schema;

import java.math.BigDecimal;
import java.util.List;
import java.util.Objects;

/**
 * Parsed SQL CHECK constraint, capturing both the raw expression and any automatically extracted
 * allowed-value list (IN / ENUM), numeric range (BETWEEN / >= / <=), or two-column comparison
 * (e.g. {@code promised_date >= order_date}).
 */
public record CheckConstraintDef(
        String name,
        String expression,
        String columnName,
        List<String> allowedValues,
        BigDecimal minValue,
        BigDecimal maxValue,
        String comparedColumn,
        String comparisonOp
) {
    public CheckConstraintDef(
            String name,
            String expression,
            String columnName,
            List<String> allowedValues,
            BigDecimal minValue,
            BigDecimal maxValue
    ) {
        this(name, expression, columnName, allowedValues, minValue, maxValue, null, null);
    }

    public CheckConstraintDef {
        Objects.requireNonNull(expression, "expression must not be null");
        allowedValues = allowedValues == null ? List.of() : List.copyOf(allowedValues);
        name = (name == null || name.isBlank()) ? "CK_" + (expression.hashCode() & 0x7fffffff) : name;
    }

    public boolean hasAllowedValues() {
        return !allowedValues.isEmpty();
    }

    public boolean hasNumericRange() {
        return minValue != null || maxValue != null;
    }

    public boolean hasColumnComparison() {
        return comparedColumn != null && !comparedColumn.isBlank()
                && comparisonOp != null && !comparisonOp.isBlank();
    }
}
