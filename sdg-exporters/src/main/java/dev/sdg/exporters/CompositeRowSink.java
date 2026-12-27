package dev.sdg.exporters;

import dev.sdg.core.config.TableMode;
import dev.sdg.core.generator.GeneratedRow;
import dev.sdg.core.generator.RowSink;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.schema.TableId;

import java.util.List;
import java.util.Map;

/**
 * Fans out generated rows to multiple {@link RowSink} writers in a single streaming pass.
 */
public final class CompositeRowSink implements RowSink, AutoCloseable {

    private final List<RowSink> delegates;

    public CompositeRowSink(List<RowSink> delegates) {
        this.delegates = List.copyOf(delegates);
    }

    public List<RowSink> delegates() {
        return delegates;
    }

    @Override
    public void onTableStart(TableDef table, TableMode mode) {
        for (RowSink sink : delegates) sink.onTableStart(table, mode);
    }

    @Override
    public void onRow(GeneratedRow row) {
        for (RowSink sink : delegates) sink.onRow(row);
    }

    @Override
    public void onDeferredUpdate(TableId tableId, Map<String, Object> pkValues, Map<String, Object> fkUpdates) {
        for (RowSink sink : delegates) sink.onDeferredUpdate(tableId, pkValues, fkUpdates);
    }

    @Override
    public void onTableEnd(TableDef table, long rowsEmitted) {
        for (RowSink sink : delegates) sink.onTableEnd(table, rowsEmitted);
    }

    @Override
    public void flush() {
        for (RowSink sink : delegates) sink.flush();
    }

    @Override
    public boolean supportsParallelComponents() {
        if (delegates.isEmpty()) return false;
        for (RowSink sink : delegates) {
            if (!sink.supportsParallelComponents()) return false;
        }
        return true;
    }

    @Override
    public RowSink forkForComponent(int componentIndex) {
        if (!supportsParallelComponents()) return this;
        List<RowSink> forked = new java.util.ArrayList<>(delegates.size());
        for (RowSink sink : delegates) {
            forked.add(sink.forkForComponent(componentIndex));
        }
        return new CompositeRowSink(forked);
    }

    @Override
    public void close() throws Exception {
        Exception first = null;
        for (RowSink sink : delegates) {
            if (sink instanceof AutoCloseable ac) {
                try {
                    ac.close();
                } catch (Exception e) {
                    if (first == null) first = e;
                    else first.addSuppressed(e);
                }
            }
        }
        if (first != null) throw first;
    }
}
