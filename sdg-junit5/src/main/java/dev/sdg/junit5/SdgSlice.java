package dev.sdg.junit5;

import org.junit.jupiter.api.extension.ExtendWith;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * JUnit 5 annotation that vends a deterministic synthetic dataset slice before each test method.
 *
 * <p>Operates in dual mode:
 * <ul>
 *   <li><strong>HTTP mode:</strong> When {@link #serverUrl()}, {@code -Dsdg.server.url}, or
 *   {@code SDG_URL} is set, checks out an exclusive scenario lease (when {@link #scenario()} is
 *   provided) or calls stateless {@code /vend}, releasing leases on teardown.</li>
 *   <li><strong>Local mode (default):</strong> Runs {@code LocalSliceVendor} in-process using
 *   {@link #projectFile()} without requiring Spring or an external server.</li>
 * </ul>
 */
@Target({ElementType.TYPE, ElementType.METHOD})
@Retention(RetentionPolicy.RUNTIME)
@Documented
@ExtendWith(SdgSliceExtension.class)
public @interface SdgSlice {

    /** Project name on the SDG Studio server (required in HTTP mode). */
    String project() default "";

    /** Saved scenario slug within the project (optional; triggers lease checkout/release in HTTP mode). */
    String scenario() default "";

    /**
     * Local project YAML path or {@code classpath:...} resource used when {@code SDG_URL} is unset.
     */
    String projectFile() default "sdg-project.yaml";

    /** Number of rows per root table to vend (clamped by LocalSliceVendor / server policy). */
    int rows() default 1;

    /** Optional deterministic seed override ({@link Long#MIN_VALUE} uses the project/scenario default). */
    long seed() default Long.MIN_VALUE;

    /** Optional subset of tables to vend (empty = all tables). */
    String[] tables() default {};

    /** Whether to include child tables when {@link #tables()} is non-empty. */
    boolean includeChildren() default true;

    /** Output format ({@code JSON}, {@code SQL}, or {@code CSV}). */
    String format() default "JSON";

    /** Base URL of the SDG Studio server (falls back to {@code -Dsdg.server.url} or {@code SDG_URL}). */
    String serverUrl() default "";

    /** API key or PAT (falls back to {@code -Dsdg.api.key} or {@code SDG_API_KEY}). */
    String apiKey() default "";

    /** Optional lease TTL in seconds in HTTP scenario checkout mode (0 = server default). */
    int ttlSeconds() default 0;

    /** Whether to burn (consume) an HTTP lease instead of returning it to the pool. */
    boolean burnAfterUse() default false;

    /** Whether to skip surgical DB rollback when releasing an HTTP DB-seeded lease. */
    boolean skipRollback() default false;
}
