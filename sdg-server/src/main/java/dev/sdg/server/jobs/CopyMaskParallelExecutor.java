package dev.sdg.server.jobs;

import dev.sdg.core.config.MaskingConfig;
import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.TableMode;
import dev.sdg.core.dialect.DialectId;
import dev.sdg.core.generator.DataMasker;
import dev.sdg.core.generator.GeneratedRow;
import dev.sdg.core.generator.RowSink;
import dev.sdg.core.planner.GenerationPlan;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.schema.TableId;
import dev.sdg.core.security.JdbcSecurityValidator;
import dev.sdg.exporters.BulkLoadMode;
import dev.sdg.exporters.BulkLoadOptions;
import dev.sdg.exporters.BulkLoadReport;
import dev.sdg.exporters.BulkLoadStrategy;
import dev.sdg.exporters.BulkTableWriter;
import dev.sdg.exporters.CompositeRowSink;
import dev.sdg.exporters.JdbcBatchExporter;
import dev.sdg.exporters.JdbcCopyAndMaskRunner;
import dev.sdg.exporters.RunManifest;
import dev.sdg.exporters.TargetFkManager;
import dev.sdg.server.ApiDtos;
import dev.sdg.server.security.ServerSecretService;
import dev.sdg.server.storage.RunRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Executes parallel multi-worker Copy &amp; Mask migrations with per-table target JDBC connections,
 * native bulk-loader selection, manifest recording, and worker resource lifecycle management.
 */
final class CopyMaskParallelExecutor {

    private static final Logger log = LoggerFactory.getLogger(CopyMaskParallelExecutor.class);

    private CopyMaskParallelExecutor() {}

    static JdbcCopyAndMaskRunner.CopyMaskSummary execute(
            ServerSecretService secrets,
            RunEventBroadcaster broadcaster,
            RunRecord record, ProjectConfig cfg, ApiDtos.CopyMaskRequest req,
            GenerationPlan plan, JdbcCopyAndMaskRunner.CopyMaskOptions opts,
            Map<String, Map<String, DataMasker.MaskStrategy>> masks, DataMasker masker,
            JdbcCopyAndMaskRunner runner,
            DialectId srcDialect, DialectId tgtDialect, String resolvedSourceUrl, String optimizedTargetUrl,
            boolean hasTargetJdbc, boolean allowPrivateHosts,
            MaskingConfig.FkHandlingMode fkMode, boolean revalidate,
            boolean preserveIds, BulkLoadOptions bulkOpts,
            List<BulkLoadReport.TableLoadStats> parallelStats,
            List<TableId> scopedDeleteOrder, List<RowSink> fileSinks,
            Connection coordTargetConn, Path manifestTarget
    ) throws Exception {
        JdbcSecurityValidator.validateJdbcUrl(resolvedSourceUrl, allowPrivateHosts);
        if (hasTargetJdbc) {
            JdbcSecurityValidator.validateJdbcUrl(optimizedTargetUrl, allowPrivateHosts);
        }
        if (hasTargetJdbc && req.targetLoadMode() == JdbcBatchExporter.LoadMode.CLEAN_AND_LOAD) {
            try (JdbcBatchExporter ignored = new JdbcBatchExporter(
                    coordTargetConn, optimizedTargetUrl, cfg, tgtDialect, plan,
                    JdbcBatchExporter.LoadMode.CLEAN_AND_LOAD,
                    Boolean.TRUE.equals(req.allowProdOverride()),
                    null, req.sourceDataSourceId(), preserveIds, scopedDeleteOrder)) {
                // constructor performs cleanTargetTables
            }
        }

        boolean sessionFkSuspend = hasTargetJdbc
                && fkMode == MaskingConfig.FkHandlingMode.DISABLE_TARGET_FKS
                && (DialectId.MYSQL.equals(tgtDialect) || DialectId.MARIADB.equals(tgtDialect)
                || DialectId.POSTGRESQL.equals(tgtDialect) || DialectId.COCKROACHDB.equals(tgtDialect));

        RunManifest.Writer sharedManifest = hasTargetJdbc
                ? RunManifest.createWriter(manifestTarget, record.runId(), tgtDialect, scopedDeleteOrder)
                : null;

        JdbcCopyAndMaskRunner.TableSinkSupplier targetFactory = hasTargetJdbc ? (table -> {
            JdbcSecurityValidator.validateJdbcUrl(optimizedTargetUrl, allowPrivateHosts);
            Connection workerTgt = DriverManager.getConnection(
                    optimizedTargetUrl,
                    secrets.resolve(req.targetUsername()),
                    secrets.resolve(req.targetPassword()));
            TargetFkManager workerFk = null;
            if (sessionFkSuspend) {
                workerFk = TargetFkManager.forDialect(workerTgt, tgtDialect, List.of(table), revalidate);
                workerFk.suspendForeignKeys();
            }
            BulkLoadStrategy.Selection sel = BulkLoadStrategy.trySelectNative(
                    workerTgt, tgtDialect, table, bulkOpts, null, false, false);
            RowSink writer = sel.writer();
            String loaderName;
            String fallbackReason = sel.fallbackReason();
            if (writer != null) {
                loaderName = sel.writer().loaderName();
            } else {
                if (bulkOpts.mode() == BulkLoadMode.NATIVE_ONLY) {
                    if (workerFk != null) {
                        try { workerFk.close(); } catch (Exception ex) { log.debug("Failed closing worker FK manager: {}", ex.getMessage()); }
                    }
                    try { workerTgt.close(); } catch (Exception ex) { log.debug("Failed closing worker target connection: {}", ex.getMessage()); }
                    throw new IllegalStateException("Native bulk loader required (NATIVE_ONLY) for "
                            + table.id().qualifiedName() + " but unavailable: " + fallbackReason);
                }
                loaderName = BulkLoadOptions.isTunedJdbcUrlForDialect(optimizedTargetUrl, tgtDialect)
                        ? BulkLoadReport.LOADER_JDBC_TUNED : BulkLoadReport.LOADER_JDBC_BATCH;
                writer = new JdbcBatchExporter(
                        workerTgt, optimizedTargetUrl, cfg, tgtDialect, plan,
                        JdbcBatchExporter.LoadMode.APPEND,
                        Boolean.TRUE.equals(req.allowProdOverride()),
                        null, req.sourceDataSourceId(), preserveIds, List.of(table.id()));
            }
            final RowSink delegate = writer;
            final TargetFkManager fkRef = workerFk;
            return new DelegatingCloseableRowSink(delegate, table, sharedManifest, loaderName, fallbackReason, parallelStats, () -> {
                if (delegate instanceof BulkTableWriter btw) {
                    try { btw.releaseResources(); } catch (Exception ex) { log.debug("Failed releasing bulk writer resources: {}", ex.getMessage()); }
                } else if (delegate instanceof AutoCloseable ac) {
                    try { ac.close(); } catch (Exception ex) { log.debug("Failed closing worker sink: {}", ex.getMessage()); }
                }
                if (fkRef != null) {
                    try { fkRef.close(); } catch (Exception ex) { log.debug("Failed closing worker FK manager: {}", ex.getMessage()); }
                }
                try { workerTgt.close(); } catch (Exception ex) { log.debug("Failed closing worker target connection: {}", ex.getMessage()); }
            });
        }) : null;

        try (CompositeRowSink sharedFiles = fileSinks.isEmpty() ? null : new CompositeRowSink(fileSinks)) {
            return runner.executeParallel(
                    () -> {
                        JdbcSecurityValidator.validateJdbcUrl(resolvedSourceUrl, allowPrivateHosts);
                        return DriverManager.getConnection(
                                resolvedSourceUrl,
                                secrets.resolve(req.sourceUsername()),
                                secrets.resolve(req.sourcePassword()));
                    },
                    srcDialect.toLegacyTypeOrGeneric(), plan, opts, masks, masker, targetFactory, sharedFiles,
                    (tbl, rowsSoFar) -> {
                        record.setCurrentTable(tbl);
                        record.rowsEmitted().set(rowsSoFar);
                        broadcaster.broadcast(record);
                    },
                    record::isCancelRequested
            );
        } finally {
            if (sharedManifest != null) {
                try { sharedManifest.close(); } catch (Exception ignored) {}
            }
        }
    }

    private static final class DelegatingCloseableRowSink implements RowSink, AutoCloseable {
        private final RowSink delegate;
        private final TableDef table;
        private final RunManifest.Writer manifestWriter;
        private final String loaderName;
        private final String fallbackReason;
        private final List<BulkLoadReport.TableLoadStats> statsSink;
        private final Runnable onClose;
        private long startNanos;
        private long rowCount;

        DelegatingCloseableRowSink(
                RowSink delegate,
                TableDef table,
                RunManifest.Writer manifestWriter,
                String loaderName,
                String fallbackReason,
                List<BulkLoadReport.TableLoadStats> statsSink,
                Runnable onClose
        ) {
            this.delegate = delegate;
            this.table = table;
            this.manifestWriter = manifestWriter;
            this.loaderName = loaderName;
            this.fallbackReason = fallbackReason;
            this.statsSink = statsSink;
            this.onClose = onClose;
        }

        @Override
        public void onTableStart(TableDef t, TableMode mode) {
            this.startNanos = System.nanoTime();
            this.rowCount = 0L;
            delegate.onTableStart(t, mode);
        }

        @Override
        public void onRow(GeneratedRow row) {
            delegate.onRow(row);
            rowCount++;
            if (manifestWriter != null && table != null && !table.primaryKeyColumns().isEmpty()) {
                try {
                    Map<String, Object> pk = new LinkedHashMap<>();
                    for (String pkCol : table.primaryKeyColumns()) {
                        pk.put(pkCol, row.get(pkCol));
                    }
                    manifestWriter.recordInsertedPk(table.id(), pk);
                } catch (IOException ignored) {}
            }
        }

        @Override
        public void onTableEnd(TableDef t, long rowsEmitted) {
            try {
                delegate.onTableEnd(t, rowsEmitted);
            } finally {
                if (statsSink != null && table != null) {
                    long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L;
                    statsSink.add(BulkLoadReport.TableLoadStats.of(
                            table.id().qualifiedName(), loaderName, rowCount, elapsedMs, fallbackReason));
                }
            }
        }

        @Override public void close() { onClose.run(); }
    }
}
