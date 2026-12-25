package dev.sdg.core.generator;

import dev.sdg.core.api.PublicApi;
import dev.sdg.core.config.TableMode;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.schema.TableId;

import java.util.*;

/**
 * Streaming sink invoked by {@link SyntheticDataGenerator} as rows are produced.
 * All exporters (Direct JDBC, SQL, CSV, JSON, Parquet) implement this interface.
 */
@PublicApi
public interface RowSink {

    default void onTableStart(TableDef table, TableMode mode) {}

    void onRow(GeneratedRow row);

    default void onDeferredUpdate(TableId tableId, Map<String, Object> pkValues, Map<String, Object> fkUpdates) {}

    default void onTableEnd(TableDef table, long rowsEmitted) {}

    /**
     * Flushes any buffered writes (such as batched deferred cycle or rollup updates) at the end
     * of a generation run before quality reporting returns.
     */
    default void flush() {}

    /**
     * Returns {@code true} if this sink can safely write disjoint weakly-connected schema
     * components concurrently via {@link #forkForComponent(int)}.
     */
    default boolean supportsParallelComponents() {
        return false;
    }

    /**
     * Creates an independent component-scoped sink instance for parallel multi-core component
     * execution. If the returned sink is distinct from {@code this} and implements
     * {@link AutoCloseable}, the generator closes it when that component completes.
     */
    default RowSink forkForComponent(int componentIndex) {
        return this;
    }

    /**
     * Convenience sink retaining generated rows in memory (ideal for previews and tests).
     */
    final class InMemory implements RowSink {
        private final Map<TableId, List<GeneratedRow>> rowsByTable = new LinkedHashMap<>();
        private final List<DeferredUpdateRecord> deferredUpdates = new ArrayList<>();

        public record DeferredUpdateRecord(TableId tableId, Map<String, Object> pkValues, Map<String, Object> fkUpdates) {}

        @Override
        public void onTableStart(TableDef table, TableMode mode) {
            rowsByTable.computeIfAbsent(table.id(), _ -> new ArrayList<>());
        }

        @Override
        public void onRow(GeneratedRow row) {
            rowsByTable.computeIfAbsent(row.tableId(), _ -> new ArrayList<>()).add(row);
        }

        @Override
        public void onDeferredUpdate(TableId tableId, Map<String, Object> pkValues, Map<String, Object> fkUpdates) {
            deferredUpdates.add(new DeferredUpdateRecord(
                    tableId,
                    Collections.unmodifiableMap(new LinkedHashMap<>(pkValues)),
                    Collections.unmodifiableMap(new LinkedHashMap<>(fkUpdates))));
        }

        public List<GeneratedRow> rowsFor(TableId tableId) {
            return rowsByTable.getOrDefault(tableId, List.of());
        }

        public Map<TableId, List<GeneratedRow>> allRows() {
            return Collections.unmodifiableMap(rowsByTable);
        }

        public List<DeferredUpdateRecord> deferredUpdates() {
            return Collections.unmodifiableList(deferredUpdates);
        }
    }
}
