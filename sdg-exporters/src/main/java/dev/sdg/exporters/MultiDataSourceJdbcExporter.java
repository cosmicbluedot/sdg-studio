package dev.sdg.exporters;

import dev.sdg.core.config.TableMode;
import dev.sdg.core.generator.GeneratedRow;
import dev.sdg.core.generator.RowSink;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.schema.TableId;

import java.nio.file.Path;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Routes streaming rows and deferred cyclic updates across multiple {@link JdbcBatchExporter}
 * instances—one per named data source—so a single generation run can populate multiple live
 * databases (e.g. PostgreSQL DB1, PostgreSQL DB2, and MySQL) with matching synthetic keys.
 */
public final class MultiDataSourceJdbcExporter implements RowSink, AutoCloseable {

    private final Map<String, JdbcBatchExporter> exportersByDataSource;
    private JdbcBatchExporter activeDelegate;

    public MultiDataSourceJdbcExporter(Map<String, JdbcBatchExporter> exportersByDataSource) {
        this.exportersByDataSource = new LinkedHashMap<>(exportersByDataSource);
    }

    public Map<String, Path> manifestsByDataSource() {
        Map<String, Path> out = new LinkedHashMap<>();
        for (Map.Entry<String, JdbcBatchExporter> e : exportersByDataSource.entrySet()) {
            if (e.getValue().manifestPath() != null) {
                out.put(e.getKey(), e.getValue().manifestPath());
            }
        }
        return Collections.unmodifiableMap(out);
    }

    public BulkLoadReport combinedBulkLoadReport(BulkLoadMode requestedMode) {
        return BulkLoadReport.merge(
                requestedMode,
                exportersByDataSource.values().stream().map(JdbcBatchExporter::bulkLoadReport).toList()
        );
    }

    @Override
    public void onTableStart(TableDef table, TableMode mode) {
        activeDelegate = resolveDelegate(table.id());
        if (activeDelegate != null) {
            activeDelegate.onTableStart(table, mode);
        }
    }

    @Override
    public void onRow(GeneratedRow row) {
        if (activeDelegate != null) {
            activeDelegate.onRow(row);
        }
    }

    @Override
    public void onDeferredUpdate(TableId tableId, Map<String, Object> pkValues, Map<String, Object> fkUpdates) {
        JdbcBatchExporter delegate = resolveDelegate(tableId);
        if (delegate != null) {
            delegate.onDeferredUpdate(tableId, pkValues, fkUpdates);
        }
    }

    @Override
    public void onTableEnd(TableDef table, long rowsEmitted) {
        if (activeDelegate != null) {
            activeDelegate.onTableEnd(table, rowsEmitted);
            activeDelegate = null;
        }
    }

    private JdbcBatchExporter resolveDelegate(TableId tableId) {
        String ds = tableId.dataSource();
        if (ds != null && exportersByDataSource.containsKey(ds)) {
            return exportersByDataSource.get(ds);
        }
        if (exportersByDataSource.size() == 1) {
            return exportersByDataSource.values().iterator().next();
        }
        return null;
    }

    @Override
    public void close() throws Exception {
        Exception first = null;
        for (JdbcBatchExporter exp : exportersByDataSource.values()) {
            try {
                exp.close();
            } catch (Exception e) {
                if (first == null) first = e;
                else first.addSuppressed(e);
            }
        }
        if (first != null) throw first;
    }
}
