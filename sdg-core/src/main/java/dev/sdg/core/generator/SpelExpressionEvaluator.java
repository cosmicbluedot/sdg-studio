package dev.sdg.core.generator;

import org.springframework.expression.Expression;
import org.springframework.expression.ExpressionParser;
import org.springframework.expression.spel.standard.SpelExpressionParser;
import org.springframework.expression.spel.support.SimpleEvaluationContext;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * Sandboxed, compiled Spring Expression Language (SpEL) evaluator restricted to read-only
 * data binding over {@code #row}, {@code #parent}, {@code #fk}, and {@code #step}.
 * <p>
 * Expressions are parsed once and cached in a thread-safe {@link ConcurrentHashMap};
 * defense-in-depth guards reject type/constructor/reflection syntax alongside Spring's
 * {@link SimpleEvaluationContext#forReadOnlyDataBinding()}.
 */
public final class SpelExpressionEvaluator {

    public static final SpelExpressionEvaluator SHARED = new SpelExpressionEvaluator();

    private static final Pattern FORBIDDEN_SPEL = Pattern.compile(
            "(?i)(?:\\bT\\s*\\(|\\bnew\\s+|\\bgetClass\\s*\\(|\\bclassLoader\\b|\\bRuntime\\b|\\bProcessBuilder\\b|\\bSystem\\s*\\.)"
    );

    private final ExpressionParser parser = new SpelExpressionParser();
    private final Map<String, Expression> cache = new ConcurrentHashMap<>();

    public Object evaluate(String expressionText, Map<String, Object> currentRow) {
        return evaluate(expressionText, currentRow, ParentContext.EMPTY);
    }

    public Object evaluate(String expressionText, Map<String, Object> currentRow, ParentContext parentContext) {
        if (expressionText == null || expressionText.isBlank()) return null;
        Expression expr = compileSafe(expressionText);
        SimpleEvaluationContext ctx = SimpleEvaluationContext.forReadOnlyDataBinding().build();
        ctx.setVariable("row", CaseInsensitiveRowView.of(currentRow));
        ParentContext pCtx = parentContext != null ? parentContext : ParentContext.EMPTY;
        ctx.setVariable("parent", pCtx.drivingParent());
        ctx.setVariable("fk", pCtx.fkParentsView());
        ctx.setVariable("step", pCtx.stepMetadata());
        return expr.getValue(ctx);
    }

    public boolean evaluateBoolean(String expressionText, Map<String, Object> currentRow, ParentContext parentContext) {
        if (expressionText == null || expressionText.isBlank()) return true;
        try {
            Object val = evaluate(expressionText, currentRow, parentContext);
            if (val instanceof Boolean b) return b;
            if (val instanceof Number n) return n.doubleValue() != 0.0;
            if (val instanceof String s) return Boolean.parseBoolean(s.trim());
            return false;
        } catch (RuntimeException ex) {
            return false;
        }
    }

    public static boolean looksLikeSpel(String text) {
        if (text == null || text.isBlank()) return false;
        return text.contains("#parent") || text.contains("#fk") || text.contains("#row") || text.contains("#step");
    }

    /**
     * Validates SpEL expression parse syntax only (runtime sandboxing is still enforced by
     * {@link SimpleEvaluationContext#forReadOnlyDataBinding()}).
     */
    public Optional<String> validateParseOnly(String expressionText) {
        if (expressionText == null || expressionText.isBlank()) return Optional.empty();
        try {
            cache.computeIfAbsent(expressionText, parser::parseExpression);
            return Optional.empty();
        } catch (Exception ex) {
            return Optional.of("Invalid SpEL syntax: " + ex.getMessage());
        }
    }

    /**
     * Validates SpEL expression syntax and security constraints without executing it.
     *
     * @return empty if valid, or a descriptive error message if invalid/unsafe
     */
    public Optional<String> validateSyntax(String expressionText) {
        if (expressionText == null || expressionText.isBlank()) return Optional.empty();
        if (FORBIDDEN_SPEL.matcher(expressionText).find()) {
            return Optional.of("Forbidden SpEL construct (type/reflection/constructor calls are not allowed)");
        }
        return validateParseOnly(expressionText);
    }

    private Expression compileSafe(String expressionText) {
        return cache.computeIfAbsent(expressionText, parser::parseExpression);
    }
}
