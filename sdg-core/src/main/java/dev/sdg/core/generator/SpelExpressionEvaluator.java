package dev.sdg.core.generator;

import org.springframework.expression.Expression;
import org.springframework.expression.ExpressionParser;
import org.springframework.expression.spel.standard.SpelExpressionParser;
import org.springframework.expression.spel.support.SimpleEvaluationContext;

import java.util.LinkedHashMap;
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
 * standalone sandbox. Expressions are cached in a bounded LRU cache (default 8,192 entries) with a
 * 4,096-character expression cap, and pure read-only {@code #row}/{@code #parent} predicates and
 * arithmetic compile to zero-allocation fast evaluators.
 */
public final class SpelExpressionEvaluator {

    public static final int DEFAULT_MAX_CACHE_ENTRIES = 8_192;
    public static final int MAX_EXPRESSION_LENGTH = 4_096;

    public static final SpelExpressionEvaluator SHARED = new SpelExpressionEvaluator(DEFAULT_MAX_CACHE_ENTRIES);

    private static final Pattern FORBIDDEN_SPEL = Pattern.compile(
            "(?i)(?:\\bT\\s*\\(|\\bnew\\s+|\\bgetClass\\s*\\(|\\bclassLoader\\b|\\bRuntime\\b|\\bProcessBuilder\\b|\\bSystem\\s*\\.)"
    );

    private record CompiledEntry(Expression spel, FastSpelCompiler.FastEvaluator fast) {}

    private final ExpressionParser parser = new SpelExpressionParser();
    private final int maxCacheEntries;
    private final Map<String, CompiledEntry> cache = new ConcurrentHashMap<>();
    private final LinkedHashMap<String, Boolean> lruOrder = new LinkedHashMap<>(64, 0.75f, true);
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
        CompiledEntry entry = compileSafe(expressionText);
        ParentContext pCtx = parentContext != null ? parentContext : ParentContext.EMPTY;
        if (entry.fast() != null) {
            return entry.fast().eval(currentRow, pCtx);
        }
        SimpleEvaluationContext ctx = SimpleEvaluationContext.forReadOnlyDataBinding().build();
        ctx.setVariable("row", CaseInsensitiveRowView.of(currentRow));
        ctx.setVariable("parent", pCtx.drivingParent());
        ctx.setVariable("fk", pCtx.fkParentsView());
        ctx.setVariable("step", pCtx.stepMetadata());
        return entry.spel().getValue(ctx);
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

    private CompiledEntry compileSafe(String expressionText) {
        CompiledEntry existing = cache.get(expressionText);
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
        FastSpelCompiler.FastEvaluator fast = FastSpelCompiler.tryCompile(expressionText);
        CompiledEntry created = new CompiledEntry(parsed, fast);
        synchronized (evictionLock) {
            CompiledEntry raced = cache.putIfAbsent(expressionText, created);
            if (raced != null) {
                lruOrder.get(expressionText);
                return raced;
            }
            lruOrder.put(expressionText, Boolean.TRUE);
            while (cache.size() > maxCacheEntries && !lruOrder.isEmpty()) {
                var it = lruOrder.keySet().iterator();
                String oldest = it.next();
                it.remove();
                cache.remove(oldest);
            }
        }
        return created;
    }
}
