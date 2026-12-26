package dev.sdg.core.packs;

import dev.sdg.core.api.PublicApi;
import dev.sdg.core.config.*;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.schema.TableDef;

import java.util.*;
import java.util.function.Function;

/**
 * Non-destructively merges a {@link DomainPack} onto a {@link ProjectConfig} (with optional
 * {@link SchemaModel} column filtering so unmatched pack columns never cause validation errors).
 */
@PublicApi
public final class DomainPackApplier {

    @PublicApi
    public record ApplyResult(
            ProjectConfig config,
            int tablesUpdated,
            int rulesAdded,
            int rulesOverwritten,
            List<String> appliedSummaries
    ) {}

    private DomainPackApplier() {}

    public static ApplyResult apply(ProjectConfig baseConfig, DomainPack pack, boolean overwriteExisting) {
        return apply(null, baseConfig, pack, overwriteExisting);
    }

    public static ApplyResult apply(
            SchemaModel schema,
            ProjectConfig baseConfig,
            DomainPack pack,
            boolean overwriteExisting
    ) {
        Objects.requireNonNull(pack, "pack must not be null");
        ProjectConfigLoader loader = new ProjectConfigLoader();
        ProjectConfig base = baseConfig != null ? baseConfig : new ProjectConfig();
        ProjectConfig cfg = loader.parseYaml(loader.toYaml(base));
        cfg.setSchemaVersion(ProjectConfig.CURRENT_SCHEMA_VERSION);

        int rulesAdded = 0;
        int rulesOverwritten = 0;
        Set<String> updatedTables = new LinkedHashSet<>();
        List<String> summaries = new ArrayList<>();

        if (pack.getHolidayCalendar() != null) {
            if (cfg.getHolidayCalendar() == null || overwriteExisting) {
                cfg.setHolidayCalendar(pack.getHolidayCalendar());
                summaries.add("Set project holidayCalendar");
            }
        }

        if (!pack.getTemplates().isEmpty()) {
            Map<String, ColumnRuleConfig> existingTpl = new LinkedHashMap<>(cfg.getTemplates());
            for (Map.Entry<String, ColumnRuleConfig> e : pack.getTemplates().entrySet()) {
                boolean present = existingTpl.containsKey(e.getKey());
                if (!present || overwriteExisting) {
                    existingTpl.put(e.getKey(), e.getValue());
                    if (present) rulesOverwritten++; else rulesAdded++;
                }
            }
            cfg.setTemplates(existingTpl);
        }

        for (Map.Entry<String, TableConfig> entry : pack.getTables().entrySet()) {
            String packTableName = entry.getKey();
            TableConfig packTc = entry.getValue();
            if (packTc == null) continue;

            TableDef schemaTable = schema != null ? findSchemaTable(schema, packTableName).orElse(null) : null;
            if (schema != null && schemaTable == null) {
                continue;
            }
            String targetKey = resolveTargetTableKey(cfg, schemaTable, packTableName);
            TableConfig targetTc = cfg.getTables().computeIfAbsent(targetKey, _ -> new TableConfig());
            int[] delta = mergeTableConfig(targetKey, schemaTable, targetTc, packTc, overwriteExisting, summaries);
            if (delta[0] > 0 || delta[1] > 0) {
                updatedTables.add(targetKey);
                rulesAdded += delta[0];
                rulesOverwritten += delta[1];
            }
        }

        for (ProjectConfig.LogicalForeignKeyConfig lfk : pack.getLogicalForeignKeys()) {
            if (schema != null && (findSchemaTable(schema, lfk.getSourceTable()).isEmpty()
                    || findSchemaTable(schema, lfk.getTargetTable()).isEmpty())) {
                continue;
            }
            if (mergeNamedOrKeyed(cfg.getLogicalForeignKeys(), lfk,
                    x -> keyOr(x.getName(), x.getSourceTable() + "->" + x.getTargetTable()),
                    overwriteExisting)) {
                rulesAdded++;
            }
        }

        for (BusinessInvariantConfig inv : pack.getInvariants()) {
            if (schema != null && findSchemaTable(schema, inv.getTable()).isEmpty()) continue;
            if (mergeNamedOrKeyed(cfg.getInvariants(), inv,
                    x -> keyOr(x.getName(), x.getTable() + "::" + x.getType()),
                    overwriteExisting)) {
                rulesAdded++;
            }
        }

        for (ProjectConfig.AssertionConfig qa : pack.getAssertions()) {
            if (schema != null && findSchemaTable(schema, qa.getTable()).isEmpty()) continue;
            if (mergeNamedOrKeyed(cfg.getAssertions(), qa,
                    x -> keyOr(x.getName(), x.getTable() + "::" + x.getColumn()),
                    overwriteExisting)) {
                rulesAdded++;
            }
        }

        return new ApplyResult(cfg, updatedTables.size(), rulesAdded, rulesOverwritten, List.copyOf(summaries));
    }

    private static int[] mergeTableConfig(
            String tableKey,
            TableDef schemaTable,
            TableConfig target,
            TableConfig src,
            boolean overwrite,
            List<String> summaries
    ) {
        int added = 0;
        int replaced = 0;

        if (src.getRows() != null && (target.getRows() == null || overwrite)) {
            target.setRows(src.getRows());
        }
        if (src.getParentTable() != null && (target.getParentTable() == null || overwrite)) {
            target.setParentTable(src.getParentTable());
        }
        if (src.getMinPerParent() != null && (target.getMinPerParent() == null || overwrite)) {
            target.setMinPerParent(src.getMinPerParent());
        }
        if (src.getMaxPerParent() != null && (target.getMaxPerParent() == null || overwrite)) {
            target.setMaxPerParent(src.getMaxPerParent());
        }
        if (src.getLifecycleChain() != null && (target.getLifecycleChain() == null || overwrite)) {
            target.setLifecycleChain(src.getLifecycleChain());
            added++;
            summaries.add(tableKey + ": applied lifecycleChain");
        }
        if (src.getStateMachine() != null && (target.getStateMachine() == null || overwrite)) {
            target.setStateMachine(src.getStateMachine());
            added++;
            summaries.add(tableKey + ": applied stateMachine");
        }

        for (Map.Entry<String, ColumnRuleConfig> e : src.getColumns().entrySet()) {
            String colName = e.getKey();
            if (schemaTable != null) {
                Optional<String> matched = schemaTable.findColumn(colName).map(c -> c.name());
                if (matched.isEmpty()) continue;
                colName = matched.get();
            }
            String existingKey = findCaseInsensitiveKey(target.getColumns(), colName);
            if (existingKey == null) {
                target.getColumns().put(colName, e.getValue());
                added++;
            } else if (overwrite) {
                target.getColumns().put(existingKey, e.getValue());
                replaced++;
            }
        }

        added += mergeList(target.getStateAccumulators(), src.getStateAccumulators(),
                a -> keyOr(a.getName(), a.getDeltaColumn() + "->" + a.getBalanceAfterColumn()), overwrite,
                tableKey, "stateAccumulator", summaries);
        added += mergeList(target.getSiblingSplits(), src.getSiblingSplits(),
                s -> keyOr(s.getName(), s.getColumn()), overwrite, tableKey, "siblingSplit", summaries);
        added += mergeList(target.getNonOverlappingRanges(), src.getNonOverlappingRanges(),
                nr -> keyOr(nr.getName(), nr.getStartColumn() + ".." + nr.getEndColumn()), overwrite,
                tableKey, "nonOverlappingRange", summaries);
        added += mergeList(target.getLinkedColumns(), src.getLinkedColumns(),
                lc -> keyOr(lc.getName(), String.join(",", lc.getColumns())), overwrite,
                tableKey, "linkedColumns", summaries);
        added += mergeList(target.getNullGroups(), src.getNullGroups(),
                ng -> keyOr(ng.getName(), String.join(",", ng.getColumns())), overwrite,
                tableKey, "nullGroup", summaries);
        added += mergeList(target.getCorrelatedGroups(), src.getCorrelatedGroups(),
                cg -> cg.getType() + "::" + String.join(",", cg.getColumns().values()), overwrite,
                tableKey, "correlatedGroup", summaries);
        added += mergeList(target.getDagEdges(), src.getDagEdges(),
                de -> keyOr(de.getName(), de.getSourceColumn() + "->" + de.getTargetColumn()), overwrite,
                tableKey, "dagEdge", summaries);
        added += mergeList(target.getPolymorphicForeignKeys(), src.getPolymorphicForeignKeys(),
                pfk -> pfk.getDiscriminatorColumn() + "->" + pfk.getTargetColumn(), overwrite,
                tableKey, "polymorphicFk", summaries);
        added += mergeList(target.getScopedForeignKeys(), src.getScopedForeignKeys(),
                sfk -> keyOr(sfk.getName(), String.join(",", sfk.getFkColumns())), overwrite,
                tableKey, "scopedFk", summaries);
        added += mergeList(target.getTimeSeriesDrifts(), src.getTimeSeriesDrifts(),
                ts -> keyOr(ts.getName(), ts.getColumn()), overwrite,
                tableKey, "timeSeriesDrift", summaries);

        return new int[]{added, replaced};
    }

    private static <T> int mergeList(
            List<T> target,
            List<T> src,
            Function<T, String> keyFn,
            boolean overwrite,
            String tableKey,
            String kind,
            List<String> summaries
    ) {
        int count = 0;
        for (T item : src) {
            if (item == null) continue;
            if (mergeNamedOrKeyed(target, item, keyFn, overwrite)) {
                count++;
                summaries.add(tableKey + ": added " + kind + " (" + keyFn.apply(item) + ")");
            }
        }
        return count;
    }

    private static <T> boolean mergeNamedOrKeyed(
            List<T> list,
            T candidate,
            Function<T, String> keyFn,
            boolean overwrite
    ) {
        String candKey = keyFn.apply(candidate).toLowerCase(Locale.ROOT);
        for (int i = 0; i < list.size(); i++) {
            String existingKey = keyFn.apply(list.get(i)).toLowerCase(Locale.ROOT);
            if (existingKey.equals(candKey)) {
                if (overwrite) {
                    list.set(i, candidate);
                }
                return false;
            }
        }
        list.add(candidate);
        return true;
    }

    private static Optional<TableDef> findSchemaTable(SchemaModel schema, String name) {
        if (name == null || name.isBlank()) return Optional.empty();
        Optional<TableDef> direct = schema.findTable(name);
        if (direct.isPresent()) return direct;
        int dot = name.lastIndexOf('.');
        if (dot > 0 && dot < name.length() - 1) {
            return schema.findTable(name.substring(dot + 1));
        }
        return Optional.empty();
    }

    private static String resolveTargetTableKey(ProjectConfig cfg, TableDef schemaTable, String packTableName) {
        for (String existingKey : cfg.getTables().keySet()) {
            if (existingKey.equalsIgnoreCase(packTableName)) return existingKey;
            if (schemaTable != null && (existingKey.equalsIgnoreCase(schemaTable.id().qualifiedName())
                    || existingKey.equalsIgnoreCase(schemaTable.id().sqlName())
                    || existingKey.equalsIgnoreCase(schemaTable.id().name()))) {
                return existingKey;
            }
        }
        return schemaTable != null ? schemaTable.id().qualifiedName() : packTableName;
    }

    private static String findCaseInsensitiveKey(Map<String, ?> map, String name) {
        for (String k : map.keySet()) {
            if (k.equalsIgnoreCase(name)) return k;
        }
        return null;
    }

    private static String keyOr(String name, String fallback) {
        return (name != null && !name.isBlank()) ? name.trim() : fallback;
    }
}
