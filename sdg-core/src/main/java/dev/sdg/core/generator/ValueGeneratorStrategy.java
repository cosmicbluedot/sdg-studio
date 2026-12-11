package dev.sdg.core.generator;

/**
 * Strategy interface for generating a single column value for a given {@link ValueGenerationContext}.
 */
@FunctionalInterface
public interface ValueGeneratorStrategy {
    Object generate(ValueGenerationContext context);
}
