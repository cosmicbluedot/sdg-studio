package dev.sdg.exporters;

import dev.sdg.core.config.ChaosConfig;

import java.util.Locale;

/**
 * Physical JDBC export guard preventing chaos-mutated row streams (which intentionally inject
 * {@code NULL_NON_NULLABLE}, {@code BAD_DATE_FORMAT}, {@code FK_ORPHAN}, {@code DUPLICATE_ROW},
 * or {@code STRING_TRUNCATE_OVERFLOW}) from failing partway through relational PK/FK database
 * loads unless {@code allowConstraintViolations=true} is explicitly configured.
 */
public final class JdbcChaosGuard {

    private JdbcChaosGuard() {}

    public static boolean isChaosActive(ChaosConfig chaos) {
        return chaos != null
                && chaos.isEnabled()
                && Double.isFinite(chaos.getRate())
                && chaos.getRate() > 0.0;
    }

    public static void assertSafeForJdbc(ChaosConfig chaos) {
        assertSafeForJdbc(chaos, true);
    }

    public static void assertSafeForJdbc(ChaosConfig chaos, boolean hasJdbcSink) {
        if (!hasJdbcSink || !isChaosActive(chaos)) {
            return;
        }
        if (chaos.isAllowConstraintViolations()) {
            return;
        }
        throw new IllegalArgumentException(String.format(
                Locale.ROOT,
                "Refusing to export chaos-mutated rows (rate=%.4f) to a JDBC target because chaos "
                        + "faults intentionally violate PK/FK/NOT NULL/type constraints. "
                        + "Set chaos.allowConstraintViolations=true (or --allow-constraint-violations) "
                        + "to override, or export to SQL/CSV/JSON/NDJSON/PARQUET instead.",
                chaos.getRate()));
    }
}
