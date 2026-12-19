package dev.sdg.spring.test;

import dev.sdg.exporters.BulkLoadMode;
import dev.sdg.exporters.JdbcBatchExporter;
import org.junit.jupiter.api.extension.ExtendWith;

import java.lang.annotation.*;

/**
 * JUnit 5 test annotation that deterministically seeds a Spring {@link javax.sql.DataSource}
 * before a test class or test method using an SDG project YAML, and optionally rolls back
 * only the inserted rows afterward via SDG's PK manifest.
 *
 * <pre>{@code
 * @SpringBootTest
 * @SdgSeed(project = "classpath:sdg/sdg-project.yaml", seed = 42, rollbackAfter = true)
 * class OrderServiceIT { ... }
 * }</pre>
 */
@Target({ElementType.TYPE, ElementType.METHOD})
@Retention(RetentionPolicy.RUNTIME)
@Documented
@ExtendWith(SdgSeedExtension.class)
public @interface SdgSeed {

    /**
     * Location of {@code sdg-project.yaml} (supports {@code classpath:...} or filesystem paths).
     */
    String project();

    /**
     * Optional deterministic seed override (defaults to the seed configured in {@code sdg-project.yaml}).
     */
    long seed() default Long.MIN_VALUE;

    /**
     * Write mode: {@code APPEND} (default, safe with rollback) or {@code CLEAN_AND_LOAD}.
     */
    JdbcBatchExporter.LoadMode loadMode() default JdbcBatchExporter.LoadMode.APPEND;

    /**
     * When {@code true} (default), surgically deletes all rows inserted by this run after the test finishes.
     */
    boolean rollbackAfter() default true;

    /**
     * When {@code true}, introspects the live test {@link javax.sql.DataSource} instead of parsing DDL files.
     */
    boolean introspectLive() default false;

    /**
     * Optional schema filter when {@link #introspectLive()} is {@code true}.
     */
    String[] schemas() default {};

    /**
     * Optional Spring bean name when multiple {@link javax.sql.DataSource} beans exist in the test context.
     */
    String dataSourceBean() default "";

    /**
     * Native bulk load strategy: {@code AUTO} (default), {@code NATIVE_ONLY}, or {@code JDBC_BATCH}.
     */
    BulkLoadMode bulkLoadMode() default BulkLoadMode.AUTO;

    /**
     * Explicit override for ProductionGuard if the test JDBC URL matches a protected hostname pattern.
     */
    boolean allowProdOverride() default false;
}
