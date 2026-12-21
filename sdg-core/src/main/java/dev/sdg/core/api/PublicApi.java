package dev.sdg.core.api;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Marks a type or method as part of {@code sdg-core}'s stable, supported public API contract.
 * <p>
 * Annotated types and methods follow semantic versioning compatibility guarantees for external
 * embedders, CLI tools, exporters, and Spring Boot integrations. Unannotated classes in
 * {@code sdg-core} may evolve or be refactored between minor releases.
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.TYPE, ElementType.METHOD})
public @interface PublicApi {
}
