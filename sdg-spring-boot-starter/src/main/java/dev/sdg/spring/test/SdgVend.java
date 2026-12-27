package dev.sdg.spring.test;

import org.junit.jupiter.api.extension.ExtendWith;

import java.lang.annotation.*;

/**
 * JUnit 5 test annotation that atomically checks out an exclusive TTL-leased dataset slice from
 * an SDG Studio server's Data Vending API before each test and releases it automatically afterward.
 *
 * <p>Declare a {@link VendingLease} parameter on the test method to inspect the leased payload.</p>
 */
@Target({ElementType.TYPE, ElementType.METHOD})
@Retention(RetentionPolicy.RUNTIME)
@Documented
@ExtendWith(SdgVendExtension.class)
public @interface SdgVend {

    /** Project name on the SDG Studio server (required when using HTTP mode). */
    String project() default "";

    /** Saved vending scenario slug within the project (required when using HTTP mode). */
    String scenario() default "";

    /**
     * Optional local project YAML path or {@code classpath:...} resource used as an offline
     * {@code LocalSliceVendor} fallback when {@code serverUrl}, {@code -Dsdg.server.url}, and
     * {@code SDG_URL} are all unset.
     */
    String projectFile() default "";

    /** Number of rows per root table when vending locally via {@link #projectFile()}. */
    int rows() default 1;

    /** Optional seed override when vending locally ({@link Long#MIN_VALUE} = project default). */
    long seed() default Long.MIN_VALUE;

    /** Optional subset of tables when vending locally via {@link #projectFile()}. */
    String[] tables() default {};

    /** Whether to include child tables when {@link #tables()} is non-empty. */
    boolean includeChildren() default true;

    /** Output format ({@code JSON}, {@code SQL}, or {@code CSV}) when vending locally. */
    String format() default "JSON";

    /**
     * Base URL of the SDG Studio server (falls back to system property {@code sdg.server.url}
     * or environment variable {@code SDG_URL}).
     */
    String serverUrl() default "";

    /**
     * API key or PAT (falls back to system property {@code sdg.api.key} or environment variable {@code SDG_API_KEY}).
     */
    String apiKey() default "";

    /** Optional lease TTL in seconds (0 = server/scenario default). */
    int ttlSeconds() default 0;

    /** Whether to burn (consume) the lease instead of returning it to the available pool. */
    boolean burnAfterUse() default false;

    /** Whether to skip surgical DB rollback when releasing a DB-seeded lease. */
    boolean skipRollback() default false;
}
