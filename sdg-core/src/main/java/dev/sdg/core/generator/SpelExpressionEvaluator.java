package dev.sdg.core.generator;

import org.springframework.expression.Expression;
import org.springframework.expression.ExpressionParser;
import org.springframework.expression.spel.standard.SpelExpressionParser;
import org.springframework.expression.spel.support.SimpleEvaluationContext;

import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Sandboxed, compiled Spring Expression Language (SpEL) evaluator restricted to read-only
 * data binding over the current row map ({@code #row['COLUMN']}).
 */
final class SpelExpressionEvaluator {

    private final ExpressionParser parser = new SpelExpressionParser();
    private final Map<String, Expression> cache = new ConcurrentHashMap<>();

    Object evaluate(String expressionText, Map<String, Object> currentRow) {
        Expression expr = cache.computeIfAbsent(expressionText, parser::parseExpression);
        SimpleEvaluationContext ctx = SimpleEvaluationContext.forReadOnlyDataBinding().build();
        Map<String, Object> rowView = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        if (currentRow != null) {
            rowView.putAll(currentRow);
        }
        ctx.setVariable("row", rowView);
        return expr.getValue(ctx);
    }
}
