package dev.sdg.core.generator;

import dev.sdg.core.config.TableMode;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.schema.TableId;

import java.util.*;

/**
 * Bounded in-memory {@link RowSink} for preview execution, retaining up to {@code maxRows}
 * JSON-safe rows and raw typed row maps per table (updated in lockstep on deferred FK/rollup
 * updates) for post-sink violation inspection.
 */
final class BoundedPreviewSink implements RowSink {

    static final class TableBucket {
        final TableMode mode;
        final List<Map<String, Object>> rows = new ArrayList<>();
        final List<Map<String, Object>> rawRows = new ArrayList<>();
        long totalGenerated;

        TableBucket(TableMode mode) {
            this.mode = mode;
        }
    }

    private final int maxRows;
    private final Map<TableId, TableBucket> buckets = new LinkedHashMap<>();

    BoundedPreviewSink(int maxRows) {
        this.maxRows = maxRows;
    }

    @Override
    public void onTableStart(TableDef table, TableMode mode) {
        buckets.put(table.id(), new TableBucket(mode));
    }

    @Override
    public void onRow(GeneratedRow row) {
        TableBucket bucket = buckets.computeIfAbsent(row.tableId(), _ -> new TableBucket(TableMode.GENERATE));
        bucket.totalGenerated++;
        if (bucket.rows.size() < maxRows) {
            Map<String, Object> rawCopy = new LinkedHashMap<>(row.values());
            Map<String, Object> safeRow = new LinkedHashMap<>(rawCopy.size());
            rawCopy.forEach((k, v) -> safeRow.put(k, toJsonSafe(v)));
            bucket.rawRows.add(rawCopy);
            bucket.rows.add(safeRow);
        }
    }

    @Override
    public void onDeferredUpdate(TableId tableId, Map<String, Object> pkValues, Map<String, Object> fkUpdates) {
        TableBucket bucket = buckets.get(tableId);
        if (bucket == null || pkValues.isEmpty() || fkUpdates.isEmpty()) {
            return;
        }
        for (int i = 0; i < bucket.rows.size(); i++) {
            Map<String, Object> safeRow = bucket.rows.get(i);
            if (matchesPrimaryKey(safeRow, pkValues)) {
                Map<String, Object> rawRow = bucket.rawRows.get(i);
                for (Map.Entry<String, Object> upd : fkUpdates.entrySet()) {
                    String safeKey = findKeyIgnoreCase(safeRow, upd.getKey());
                    safeRow.put(safeKey != null ? safeKey : upd.getKey(), toJsonSafe(upd.getValue()));
                    String rawKey = findKeyIgnoreCase(rawRow, upd.getKey());
                    rawRow.put(rawKey != null ? rawKey : upd.getKey(), upd.getValue());
                }
                break;
            }
        }
    }

    TableBucket bucketFor(TableId tableId) {
        return buckets.get(tableId);
    }

    static List<InMemoryPreviewRunner.TablePreviewData> buildTablePreviews(
            List<dev.sdg.core.planner.TablePlan> orderedPlans,
            dev.sdg.core.config.ProjectConfig config,
            BoundedPreviewSink sink
    ) {
        List<InMemoryPreviewRunner.TablePreviewData> tables = new ArrayList<>(orderedPlans.size());
        for (dev.sdg.core.planner.TablePlan tp : orderedPlans) {
            TableDef table = tp.table();
            TableBucket bucket = sink.bucketFor(table.id());
            if (bucket == null) continue;
            List<dev.sdg.core.schema.ColumnDef> genCols = table.generatableColumns();
            List<String> colNames = genCols.stream().map(dev.sdg.core.schema.ColumnDef::name).toList();
            List<InMemoryPreviewRunner.ColumnRuleHighlight> highlights = buildHighlights(table, genCols, config);
            List<Map<String, Object>> immutableRows = bucket.rows.stream()
                    .map(r -> Collections.unmodifiableMap(new LinkedHashMap<>(r))).toList();
            tables.add(new InMemoryPreviewRunner.TablePreviewData(
                    table.id().qualifiedName(), bucket.mode.name(), colNames, highlights,
                    immutableRows, bucket.totalGenerated, bucket.totalGenerated > bucket.rows.size()));
        }
        return tables;
    }

    private static List<InMemoryPreviewRunner.ColumnRuleHighlight> buildHighlights(
            TableDef table, List<dev.sdg.core.schema.ColumnDef> columns, dev.sdg.core.config.ProjectConfig config
    ) {
        Set<String> fkColsUpper = new HashSet<>();
        table.foreignKeys().forEach(fk -> fk.sourceColumns().forEach(c -> fkColsUpper.add(c.toUpperCase(Locale.ROOT))));
        config.findTableConfig(table.id()).ifPresent(tc -> {
            var pfks = tc.getPolymorphicForeignKeys();
            if (pfks == null) return;
            for (dev.sdg.core.config.TableConfig.PolymorphicForeignKeyConfig pfk : pfks) {
                if (pfk == null) continue;
                if (pfk.getDiscriminatorColumn() != null) fkColsUpper.add(pfk.getDiscriminatorColumn().toUpperCase(Locale.ROOT));
                if (pfk.getTargetColumn() != null) fkColsUpper.add(pfk.getTargetColumn().toUpperCase(Locale.ROOT));
            }
        });
        List<InMemoryPreviewRunner.ColumnRuleHighlight> highlights = new ArrayList<>(columns.size());
        for (dev.sdg.core.schema.ColumnDef col : columns) {
            String genType = config.resolveColumnRule(table.id(), col.name())
                    .map(dev.sdg.core.config.ColumnRuleConfig::getType).map(Enum::name)
                    .orElse(dev.sdg.core.config.GeneratorType.AUTO.name());
            boolean hasCk = !table.checkConstraintsForColumn(col.name()).isEmpty()
                    || table.checkConstraints().stream().anyMatch(ck -> ck.comparedColumn() != null
                    && ck.comparedColumn().equalsIgnoreCase(col.name()));
            highlights.add(new InMemoryPreviewRunner.ColumnRuleHighlight(
                    col.name(), genType, fkColsUpper.contains(col.name().toUpperCase(Locale.ROOT)),
                    table.isPrimaryKeyColumn(col.name()),
                    hasMaskingPolicy(config.getMasking(), table.id(), col.name()), hasCk));
        }
        return highlights;
    }

    private static boolean hasMaskingPolicy(dev.sdg.core.config.MaskingConfig masking, TableId tableId, String columnName) {
        return masking != null && (matchesTableColumnMap(masking.getTables(), tableId, columnName)
                || matchesTableColumnMap(masking.getFpeOptions(), tableId, columnName));
    }

    private static <V> boolean matchesTableColumnMap(
            Map<String, Map<String, V>> tableMap, TableId tableId, String columnName
    ) {
        if (tableMap == null || tableMap.isEmpty()) return false;
        for (Map.Entry<String, Map<String, V>> te : tableMap.entrySet()) {
            String key = te.getKey();
            Map<String, V> colMap = te.getValue();
            if (colMap == null || (!key.equalsIgnoreCase(tableId.qualifiedName())
                    && !key.equalsIgnoreCase(tableId.sqlName()) && !key.equalsIgnoreCase(tableId.name()))) continue;
            for (Map.Entry<String, V> ce : colMap.entrySet()) {
                if (ce.getKey().equalsIgnoreCase(columnName) && ce.getValue() != null) return true;
            }
        }
        return false;
    }

    static Object toJsonSafe(Object value) {
        if (value == null || value instanceof String || value instanceof Boolean) {
            return value;
        }
        if (value instanceof Double d) {
            return Double.isFinite(d) ? d : d.toString();
        }
        if (value instanceof Float f) {
            return Float.isFinite(f) ? f : f.toString();
        }
        if (value instanceof Number) {
            return value;
        }
        if (value instanceof byte[] bytes) {
            return Base64.getEncoder().encodeToString(bytes);
        }
        if (value instanceof Enum<?> e) {
            return e.name();
        }
        return value.toString();
    }

    private static boolean matchesPrimaryKey(Map<String, Object> row, Map<String, Object> pkValues) {
        for (Map.Entry<String, Object> pk : pkValues.entrySet()) {
            String key = findKeyIgnoreCase(row, pk.getKey());
            if (key == null || !Objects.equals(row.get(key), toJsonSafe(pk.getValue()))) {
                return false;
            }
        }
        return true;
    }

    private static String findKeyIgnoreCase(Map<String, Object> row, String target) {
        if (row.containsKey(target)) {
            return target;
        }
        for (String key : row.keySet()) {
            if (key.equalsIgnoreCase(target)) {
                return key;
            }
        }
        return null;
    }
}
