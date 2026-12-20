package dev.sdg.core.generator;

import org.springframework.expression.Expression;
import org.springframework.expression.ExpressionParser;
import org.springframework.expression.spel.standard.SpelExpressionParser;
import org.springframework.expression.spel.support.SimpleEvaluationContext;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * Sandboxed, compiled Spring Expression Language (SpEL) evaluator restricted to read-only
 * data binding over {@code #row}, {@code #parent}, {@code #fk}, and {@code #step}.
 * <p>
 * <strong>Security boundary:</strong> Spring's {@link SimpleEvaluationContext#forReadOnlyDataBinding()}
 * is the sole runtime security boundary (it omits {@code TypeLocator}, {@code ConstructorResolver},
 * and {@code MethodResolver}, preventing type lookups, constructor calls, and arbitrary method
 * invocation regardless of syntax). {@code FORBIDDEN_SPEL} is an early-validation ergonomic check
 * that produces clearer error messages for obvious unsafe constructs and is not relied upon as a
 * standalone sandbox. Expressions are cached in a bounded, lock-free-read cache (default 1,024
 * entries) with a 4,096-character expression cap.
 */
public final class SpelExpressionEvaluator {

    public static final int DEFAULT_MAX_CACHE_ENTRIES = 1_024;
    public static final int MAX_EXPRESSION_LENGTH = 4_096;

    public static final SpelExpressionEvaluator SHARED = new SpelExpressionEvaluator(DEFAULT_MAX_CACHE_ENTRIES);

    private static final Pattern FORBIDDEN_SPEL = Pattern.compile(
            "(?i)(?:\\bT\\s*\\(|\\bnew\\s+|\\bgetClass\\s*\\(|\\bclassLoader\\b|\\bRuntime\\b|\\bProcessBuilder\\b|\\bSystem\\s*\\.)"
    );

    private final ExpressionParser parser = new SpelExpressionParser();
    private final int maxCacheEntries;
    private final Map<String, Expression> cache = new ConcurrentHashMap<>();
    private final Deque<String> insertionOrder = new ArrayDeque<>();
    private final Object evictionLock = new Object();

    public SpelExpressionEvaluator() {
        this(DEFAULT_MAX_CACHE_ENTRIES);
    }

    public SpelExpressionEvaluator(int maxCacheEntries) {
        if (maxCacheEntries < 1) {
            throw new IllegalArgumentException("maxCacheEntries must be >= 1");
        }
        this.maxCacheEntries = maxCacheEntries;
    }

    public int cacheSize() {
        return cache.size();
    }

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
     * {@link SimpleEvaluationContext#forReadOnlyDataBinding()} and {@link #compileSafe(String)}).
     */
    public Optional<String> validateParseOnly(String expressionText) {
        if (expressionText == null || expressionText.isBlank()) return Optional.empty();
        if (expressionText.length() > MAX_EXPRESSION_LENGTH) {
            return Optional.of("SpEL expression exceeds maximum length (" + MAX_EXPRESSION_LENGTH + " chars)");
        }
        try {
            parser.parseExpression(expressionText);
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
        if (expressionText.length() > MAX_EXPRESSION_LENGTH) {
            return Optional.of("SpEL expression exceeds maximum length (" + MAX_EXPRESSION_LENGTH + " chars)");
        }
        if (FORBIDDEN_SPEL.matcher(expressionText).find()) {
            return Optional.of("Forbidden SpEL construct (type/reflection/constructor calls are not allowed)");
        }
        return validateParseOnly(expressionText);
    }

    private Expression compileSafe(String expressionText) {
        Expression existing = cache.get(expressionText);
        if (existing != null) {
            return existing;
        }
        if (expressionText.length() > MAX_EXPRESSION_LENGTH) {
            throw new SecurityException("SpEL expression exceeds maximum allowed length (" + MAX_EXPRESSION_LENGTH + " chars)");
        }
        if (FORBIDDEN_SPEL.matcher(expressionText).find()) {
            throw new SecurityException("Forbidden SpEL construct (type/reflection/constructor calls are not allowed)");
        }
        Expression parsed = parser.parseExpression(expressionText);
        synchronized (evictionLock) {
            Expression raced = cache.putIfAbsent(expressionText, parsed);
            if (raced != null) {
                return raced;
            }
            insertionOrder.addLast(expressionText);
            while (cache.size() > maxCacheEntries && !insertionOrder.isEmpty()) {
                String oldest = insertionOrder.pollFirst();
                if (oldest != null) {
                    cache.remove(oldest);
                }
            }
        }
        return parsed;
    }
}
