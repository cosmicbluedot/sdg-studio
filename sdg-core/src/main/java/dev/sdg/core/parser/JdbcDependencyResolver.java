package dev.sdg.core.parser;

import dev.sdg.core.dialect.DatabaseDialect;
import dev.sdg.core.schema.TableId;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.*;

/**
 * Capability-driven {@code O(selected)} live catalog FK dependency resolver used by
 * {@link JdbcSchemaIntrospector#resolveTableDependencies}.
 */
final class JdbcDependencyResolver {

    private static final Logger log = LoggerFactory.getLogger(JdbcDependencyResolver.class);

    private JdbcDependencyResolver() {}

    static JdbcSchemaIntrospector.DependencyResolution resolve(
            Connection connection,
            DatabaseDialect dialect,
            List<String> schemaPatterns,
            Collection<String> seedTables,
            boolean includeParents,
            boolean includeChildren,
            int childDepth
    ) throws SQLException {
        if (seedTables == null || seedTables.isEmpty()) {
            return new JdbcSchemaIntrospector.DependencyResolution(
                    List.of(), List.of(), List.of(), Map.of(), List.of());
        }
        DatabaseMetaData meta = connection.getMetaData();
        String defaultCatalog = connection.getCatalog();
        boolean catalogIsSchema = dialect.capabilities().catalogIsSchema();
        Set<String> historyTables = JdbcCatalogMetadataHelper.loadHistoryTables(connection, dialect);

        String fallbackSchema = (schemaPatterns != null && !schemaPatterns.isEmpty() && schemaPatterns.getFirst() != null)
                ? schemaPatterns.getFirst().trim()
                : dialect.defaultSchema();

        Map<String, TableId> selectedByKey = new LinkedHashMap<>();
        for (String raw : seedTables) {
            if (raw == null || raw.isBlank()) continue;
            TableId tid = JdbcCatalogMetadataHelper.parseCatalogTableId(raw.trim(), fallbackSchema, dialect);
            selectedByKey.putIfAbsent(JdbcCatalogMetadataHelper.canonicalKey(tid), tid);
        }

        Map<String, TableId> addedParents = new LinkedHashMap<>();
        Map<String, TableId> addedChildren = new LinkedHashMap<>();
        Map<String, String> reasons = new LinkedHashMap<>();

        if (includeChildren && childDepth > 0) {
            record DepthNode(TableId id, int depth) {}
            Deque<DepthNode> queue = new ArrayDeque<>();
            Set<String> visitedDown = new HashSet<>(selectedByKey.keySet());
            for (TableId seed : selectedByKey.values()) {
                queue.add(new DepthNode(seed, 0));
            }
            while (!queue.isEmpty()) {
                DepthNode cur = queue.poll();
                if (cur.depth() >= childDepth) continue;
                for (TableId child : fetchExportedChildTables(meta, defaultCatalog, catalogIsSchema, dialect, cur.id())) {
                    if (JdbcCatalogMetadataHelper.isSystemSchema(child.schema())
                            || JdbcCatalogMetadataHelper.isHistoryTable(historyTables, child.schema(), child.name())) {
                        continue;
                    }
                    String key = JdbcCatalogMetadataHelper.canonicalKey(child);
                    if (visitedDown.add(key)) {
                        addedChildren.put(key, child);
                        reasons.put(child.sqlName(), "Child of " + cur.id().sqlName());
                        queue.add(new DepthNode(child, cur.depth() + 1));
                    }
                }
            }
        }

        if (includeParents) {
            Deque<TableId> queue = new ArrayDeque<>();
            Set<String> knownKeys = new HashSet<>(selectedByKey.keySet());
            knownKeys.addAll(addedChildren.keySet());
            queue.addAll(selectedByKey.values());
            queue.addAll(addedChildren.values());

            while (!queue.isEmpty()) {
                TableId cur = queue.poll();
                for (TableId parent : fetchImportedParentTables(meta, defaultCatalog, catalogIsSchema, dialect, cur)) {
                    if (JdbcCatalogMetadataHelper.isSystemSchema(parent.schema())
                            || JdbcCatalogMetadataHelper.isHistoryTable(historyTables, parent.schema(), parent.name())) {
                        continue;
                    }
                    String key = JdbcCatalogMetadataHelper.canonicalKey(parent);
                    if (knownKeys.add(key)) {
                        addedParents.put(key, parent);
                        reasons.put(parent.sqlName(), "Required parent of " + cur.sqlName());
                        queue.add(parent);
                    }
                }
            }
        }

        List<String> selectedNames = selectedByKey.values().stream().map(TableId::sqlName).toList();
        List<String> parentNames = addedParents.values().stream().map(TableId::sqlName).toList();
        List<String> childNames = addedChildren.values().stream().map(TableId::sqlName).toList();
        LinkedHashSet<String> merged = new LinkedHashSet<>();
        merged.addAll(selectedNames);
        merged.addAll(parentNames);
        merged.addAll(childNames);

        return new JdbcSchemaIntrospector.DependencyResolution(
                selectedNames, parentNames, childNames, reasons, List.copyOf(merged));
    }

    private static List<TableId> fetchImportedParentTables(
            DatabaseMetaData meta,
            String defaultCatalog,
            boolean catalogIsSchema,
            DatabaseDialect dialect,
            TableId table
    ) {
        List<TableId> parents = new ArrayList<>();
        String catalog = catalogIsSchema ? table.schema() : defaultCatalog;
        String schema = catalogIsSchema ? null : table.schema();
        try (ResultSet rs = meta.getImportedKeys(catalog, schema, table.name())) {
            while (rs.next()) {
                String rawPkSchema = rs.getString("PKTABLE_SCHEM");
                String pkSchema = ((rawPkSchema == null || rawPkSchema.isBlank()) && catalogIsSchema)
                        ? rs.getString("PKTABLE_CAT")
                        : rawPkSchema;
                String pkTable = rs.getString("PKTABLE_NAME");
                if (pkTable == null || pkTable.isBlank()) continue;
                TableId p = TableId.of(pkSchema, pkTable);
                if (!JdbcCatalogMetadataHelper.canonicalKey(p).equals(JdbcCatalogMetadataHelper.canonicalKey(table))
                        && !parents.contains(p)) {
                    parents.add(p);
                }
            }
        } catch (SQLException e) {
            log.debug("getImportedKeys skipped for {} (dialect={}): {}", table, dialect.dialectId(), e.getMessage());
        }
        return parents;
    }

    private static List<TableId> fetchExportedChildTables(
            DatabaseMetaData meta,
            String defaultCatalog,
            boolean catalogIsSchema,
            DatabaseDialect dialect,
            TableId table
    ) {
        List<TableId> children = new ArrayList<>();
        String catalog = catalogIsSchema ? table.schema() : defaultCatalog;
        String schema = catalogIsSchema ? null : table.schema();
        try (ResultSet rs = meta.getExportedKeys(catalog, schema, table.name())) {
            while (rs.next()) {
                String rawFkSchema = rs.getString("FKTABLE_SCHEM");
                String fkSchema = ((rawFkSchema == null || rawFkSchema.isBlank()) && catalogIsSchema)
                        ? rs.getString("FKTABLE_CAT")
                        : rawFkSchema;
                String fkTable = rs.getString("FKTABLE_NAME");
                if (fkTable == null || fkTable.isBlank()) continue;
                TableId c = TableId.of(fkSchema, fkTable);
                if (!JdbcCatalogMetadataHelper.canonicalKey(c).equals(JdbcCatalogMetadataHelper.canonicalKey(table))
                        && !children.contains(c)) {
                    children.add(c);
                }
            }
        } catch (SQLException e) {
            log.debug("getExportedKeys skipped for {} (dialect={}): {}", table, dialect.dialectId(), e.getMessage());
        }
        return children;
    }
}
