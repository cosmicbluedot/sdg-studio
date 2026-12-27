package dev.sdg.server.observability;

import dev.sdg.core.config.TableMode;
import dev.sdg.core.dialect.DialectId;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.generator.GeneratedRow;
import dev.sdg.core.generator.RowSink;
import dev.sdg.core.schema.TableDef;
import dev.sdg.exporters.ExportFormat;
import dev.sdg.server.storage.RunRecord;
import io.micrometer.common.KeyValue;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import org.slf4j.MDC;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Objects;
import java.util.stream.Collectors;

/**
 * Micrometer {@link Observation} and SLF4J MDC telemetry helper for SDG Studio generation runs.
 *
 * <p>Emits structured OpenTelemetry spans and RED metrics for:
 * <ul>
 *   <li>{@code sdg.run} — end-to-end generation run</li>
 *   <li>{@code sdg.table} — individual table generation phase</li>
 *   <li>{@code sdg.export} — post-generation artifact export, bulk scripts, verification &amp; publishing</li>
 * </ul>
 * Uses bounded low-cardinality tags ({@code project}, {@code dialect}, {@code format}, {@code status})
 * while attaching high-cardinality identifiers ({@code run.id}, {@code table}) as span-only attributes.
 */
@Component
public class RunTelemetry {

    public static final String OBS_RUN = "sdg.run";
    public static final String OBS_TABLE = "sdg.table";
    public static final String OBS_EXPORT = "sdg.export";

    public static final String TAG_PROJECT = "project";
    public static final String TAG_DIALECT = "dialect";
    public static final String TAG_FORMAT = "format";
    public static final String TAG_STATUS = "status";
    public static final String ATTR_RUN_ID = "run.id";
    public static final String ATTR_TABLE = "table";
    public static final String ATTR_TABLE_MODE = "table.mode";
    public static final String ATTR_ROWS = "rows";

    private static final RunTelemetry NOOP = new RunTelemetry(ObservationRegistry.NOOP);

    private final ObservationRegistry observationRegistry;

    @Autowired
    public RunTelemetry(ObjectProvider<ObservationRegistry> registryProvider) {
        this(registryProvider != null ? registryProvider.getIfAvailable(() -> ObservationRegistry.NOOP) : ObservationRegistry.NOOP);
    }

    public RunTelemetry(ObservationRegistry observationRegistry) {
        this.observationRegistry = observationRegistry != null ? observationRegistry : ObservationRegistry.NOOP;
    }

    public static RunTelemetry noop() {
        return NOOP;
    }

    @FunctionalInterface
    public interface ThrowingRunnable {
        void run() throws Exception;
    }

    /**
     * Wraps a full generation run in an {@code sdg.run} Micrometer {@link Observation} and binds
     * {@code project} and {@code runId} in SLF4J MDC for the duration of the run.
     */
    public void observeRun(
            RunRecord record,
            DialectType dialect,
            List<ExportFormat> formats,
            Runnable action
    ) {
        observeRun(record, dialect != null ? DialectId.from(dialect) : null, formats, action);
    }

    public void observeRun(
            RunRecord record,
            DialectId dialect,
            List<ExportFormat> formats,
            Runnable action
    ) {
        Objects.requireNonNull(record, "record");
        Objects.requireNonNull(action, "action");

        String project = normalizeTag(record.workspace());
        String dialectTag = dialect != null ? dialect.id() : "UNKNOWN";
        String formatTag = formatLabel(formats);

        Observation obs = Observation.createNotStarted(OBS_RUN, observationRegistry)
                .contextualName("sdg.run")
                .lowCardinalityKeyValue(TAG_PROJECT, project)
                .lowCardinalityKeyValue(TAG_DIALECT, dialectTag)
                .lowCardinalityKeyValue(TAG_FORMAT, formatTag)
                .highCardinalityKeyValue(ATTR_RUN_ID, record.runId());

        String prevProject = MDC.get(RequestCorrelationFilter.MDC_PROJECT_KEY);
        String prevRunId = MDC.get(RequestCorrelationFilter.MDC_RUN_ID_KEY);
        MDC.put(RequestCorrelationFilter.MDC_PROJECT_KEY, record.workspace());
        MDC.put(RequestCorrelationFilter.MDC_RUN_ID_KEY, record.runId());

        obs.start();
        try (Observation.Scope ignored = obs.openScope()) {
            action.run();
            obs.lowCardinalityKeyValue(KeyValue.of(TAG_STATUS, normalizeTag(record.status())));
            obs.highCardinalityKeyValue(ATTR_ROWS, String.valueOf(record.rowsEmitted().get()));
        } catch (RuntimeException | Error ex) {
            obs.lowCardinalityKeyValue(KeyValue.of(TAG_STATUS, "FAILED"));
            obs.error(ex);
            throw ex;
        } finally {
            obs.stop();
            restoreMdc(RequestCorrelationFilter.MDC_PROJECT_KEY, prevProject);
            restoreMdc(RequestCorrelationFilter.MDC_RUN_ID_KEY, prevRunId);
        }
    }

    /**
     * Wraps the export/publish phase of a run in an {@code sdg.export} {@link Observation}.
     */
    public void observeExport(
            RunRecord record,
            DialectType dialect,
            List<ExportFormat> formats,
            ThrowingRunnable action
    ) throws Exception {
        observeExport(record, dialect != null ? DialectId.from(dialect) : null, formats, action);
    }

    public void observeExport(
            RunRecord record,
            DialectId dialect,
            List<ExportFormat> formats,
            ThrowingRunnable action
    ) throws Exception {
        Objects.requireNonNull(record, "record");
        Objects.requireNonNull(action, "action");

        Observation obs = Observation.createNotStarted(OBS_EXPORT, observationRegistry)
                .contextualName("sdg.export")
                .lowCardinalityKeyValue(TAG_PROJECT, normalizeTag(record.workspace()))
                .lowCardinalityKeyValue(TAG_DIALECT, dialect != null ? dialect.id() : "UNKNOWN")
                .lowCardinalityKeyValue(TAG_FORMAT, formatLabel(formats))
                .highCardinalityKeyValue(ATTR_RUN_ID, record.runId());

        obs.start();
        try (Observation.Scope ignored = obs.openScope()) {
            action.run();
            obs.lowCardinalityKeyValue(KeyValue.of(TAG_STATUS, "COMPLETED"));
        } catch (Exception ex) {
            obs.lowCardinalityKeyValue(KeyValue.of(TAG_STATUS, "FAILED"));
            obs.error(ex);
            throw ex;
        } finally {
            obs.stop();
        }
    }

    /**
     * Creates a {@link RowSink} that records an {@code sdg.table} {@link Observation} span
     * around each table generated during a run, safely closing any open span on cancellation or error.
     */
    public RowSink tableObservationSink(RunRecord record, DialectType dialect, List<ExportFormat> formats) {
        return tableObservationSink(record, dialect != null ? DialectId.from(dialect) : null, formats);
    }

    public RowSink tableObservationSink(RunRecord record, DialectId dialect, List<ExportFormat> formats) {
        return new ObservingTableRowSink(
                observationRegistry,
                normalizeTag(record.workspace()),
                record.runId(),
                dialect != null ? dialect.id() : "UNKNOWN",
                formatLabel(formats)
        );
    }

    public static String formatLabel(List<ExportFormat> formats) {
        if (formats == null || formats.isEmpty()) {
            return "NONE";
        }
        return formats.stream()
                .filter(Objects::nonNull)
                .map(Enum::name)
                .distinct()
                .sorted()
                .collect(Collectors.joining(","));
    }

    private static String normalizeTag(String value) {
        if (value == null || value.isBlank()) {
            return "unknown";
        }
        String trimmed = value.trim();
        return trimmed.length() <= 64 ? trimmed : trimmed.substring(0, 64);
    }

    private static void restoreMdc(String key, String previous) {
        if (previous == null) {
            MDC.remove(key);
        } else {
            MDC.put(key, previous);
        }
    }

    private static final class ObservingTableRowSink implements RowSink, AutoCloseable {
        private final ObservationRegistry registry;
        private final String project;
        private final String runId;
        private final String dialect;
        private final String format;

        private Observation currentObservation;
        private Observation.Scope currentScope;
        private long tableRows;

        ObservingTableRowSink(
                ObservationRegistry registry,
                String project,
                String runId,
                String dialect,
                String format
        ) {
            this.registry = registry;
            this.project = project;
            this.runId = runId;
            this.dialect = dialect;
            this.format = format;
        }

        @Override
        public void onTableStart(TableDef table, TableMode mode) {
            closeActive("ABORTED");
            tableRows = 0L;
            Observation obs = Observation.createNotStarted(OBS_TABLE, registry)
                    .contextualName("sdg.table")
                    .lowCardinalityKeyValue(TAG_PROJECT, project)
                    .lowCardinalityKeyValue(TAG_DIALECT, dialect)
                    .lowCardinalityKeyValue(TAG_FORMAT, format)
                    .highCardinalityKeyValue(ATTR_RUN_ID, runId)
                    .highCardinalityKeyValue(ATTR_TABLE, table.id().qualifiedName())
                    .highCardinalityKeyValue(ATTR_TABLE_MODE, mode != null ? mode.name() : "UNKNOWN");
            obs.start();
            this.currentObservation = obs;
            this.currentScope = obs.openScope();
        }

        @Override
        public void onRow(GeneratedRow row) {
            tableRows++;
        }

        @Override
        public void onTableEnd(TableDef table, long rowsEmitted) {
            if (currentObservation != null) {
                currentObservation.highCardinalityKeyValue(ATTR_ROWS, String.valueOf(Math.max(tableRows, rowsEmitted)));
            }
            closeActive("COMPLETED");
        }

        @Override
        public void close() {
            closeActive("ABORTED");
        }

        private void closeActive(String finalStatus) {
            if (currentScope != null) {
                try {
                    currentScope.close();
                } finally {
                    currentScope = null;
                }
            }
            if (currentObservation != null) {
                try {
                    currentObservation.lowCardinalityKeyValue(KeyValue.of(TAG_STATUS, finalStatus));
                    currentObservation.stop();
                } finally {
                    currentObservation = null;
                }
            }
        }
    }
}
