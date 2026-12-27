package dev.sdg.core.parser;

import dev.sdg.core.api.PublicApi;
import dev.sdg.core.dialect.DatabaseDialect;
import dev.sdg.core.dialect.DialectId;
import dev.sdg.core.dialect.DialectRegistry;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.schema.*;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Parses dbt Core {@code manifest.json} artifacts ({@code model.*}, {@code seed.*}, {@code sources.*},
 * and schema tests {@code not_null}, {@code unique}, {@code accepted_values}, {@code relationships})
 * into a {@link SchemaModel} using Jackson 3.
 */
@PublicApi
public final class DbtManifestSchemaParser {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Pattern TYPE_LEN_PATTERN = Pattern.compile("\\(\\s*(\\d+)(?:\\s*,\\s*(\\d+))?\\s*\\)");
    private static final Pattern REF_PATTERN = Pattern.compile("(?i)ref\\s*\\(\\s*['\"]([^'\"]+)['\"]\\s*\\)");
    private static final Pattern SOURCE_PATTERN = Pattern.compile(
            "(?i)source\\s*\\(\\s*['\"]([^'\"]+)['\"]\\s*,\\s*['\"]([^'\"]+)['\"]\\s*\\)");

    public SchemaModel parse(Path manifestPath, DialectType dialectType) throws IOException {
        return parse(manifestPath, DialectId.from(dialectType));
    }

    public SchemaModel parse(Path manifestPath, DialectId dialectId) throws IOException {
        Objects.requireNonNull(manifestPath, "manifestPath must not be null");
        return parseJson(Files.readString(manifestPath), dialectId);
    }

    public SchemaModel parseJson(String manifestJson, DialectType dialectType) {
        return parseJson(manifestJson, DialectId.from(dialectType));
    }

    public SchemaModel parseJson(String manifestJson, DialectId dialectId) {
        DialectId resolvedId = dialectId == null ? DialectId.GENERIC : dialectId;
        DatabaseDialect dialect = DialectRegistry.get(resolvedId);
        JsonNode root = JSON.readTree(manifestJson == null ? "{}" : manifestJson);

        Map<String, MutableTable> byNodeId = new LinkedHashMap<>();
        Map<String, MutableTable> byTableNameLower = new LinkedHashMap<>();

        collectRelationNodes(root.path("nodes"), Set.of("model", "seed"), dialect, byNodeId, byTableNameLower);
        collectRelationNodes(root.path("sources"), Set.of("source"), dialect, byNodeId, byTableNameLower);
        applyTests(root.path("nodes"), byNodeId, byTableNameLower);

        List<TableDef> tables = new ArrayList<>(byNodeId.size());
        for (MutableTable mt : byNodeId.values()) {
            tables.add(mt.toTableDef());
        }
        return new SchemaModel(resolvedId, tables);
    }

    private static void collectRelationNodes(
            JsonNode container,
            Set<String> allowedTypes,
            DatabaseDialect dialect,
            Map<String, MutableTable> byNodeId,
            Map<String, MutableTable> byTableNameLower
    ) {
        if (!container.isObject()) return;
        for (Map.Entry<String, JsonNode> entry : container.properties()) {
            String nodeId = entry.getKey();
            JsonNode node = entry.getValue();
            String resourceType = node.path("resource_type").asString("");
            if (!allowedTypes.contains(resourceType)
                    && !nodeId.startsWith("model.") && !nodeId.startsWith("seed.") && !nodeId.startsWith("source.")) {
                continue;
            }
            String schema = node.path("schema").asString("");
            if (schema.isBlank()) schema = dialect.defaultSchema();
            String alias = node.path("alias").asString("");
            String tableName = !alias.isBlank() ? alias : node.path("name").asString("");
            if (tableName.isBlank()) continue;

            TableId tableId = TableId.of(schema, tableName);
            MutableTable mt = new MutableTable(tableId);
            parseColumns(node.path("columns"), dialect, mt);
            applyContractConstraints(node.path("constraints"), mt, byTableNameLower);

            byNodeId.put(nodeId, mt);
            byTableNameLower.putIfAbsent(tableName.toLowerCase(Locale.ROOT), mt);
            byTableNameLower.putIfAbsent(tableId.sqlName().toLowerCase(Locale.ROOT), mt);
        }
    }

    private static void parseColumns(JsonNode columnsNode, DatabaseDialect dialect, MutableTable mt) {
        if (!columnsNode.isObject()) return;
        for (Map.Entry<String, JsonNode> colEntry : columnsNode.properties()) {
            JsonNode colNode = colEntry.getValue();
            String colName = colNode.path("name").asString(colEntry.getKey());
            String rawType = colNode.path("data_type").asString("VARCHAR(255)");
            if (rawType.isBlank()) rawType = "VARCHAR(255)";

            DdlComplexTypeScanner.ScannedColumnType complex =
                    DdlComplexTypeScanner.parseComplexType(rawType, dialect);
            LogicalType lt;
            ColumnTypeSpec spec = null;
            if (complex != null) {
                lt = complex.logicalType();
                spec = complex.typeSpec();
            } else {
                int paren = rawType.indexOf('(');
                String base = paren > 0 ? rawType.substring(0, paren).trim() : rawType;
                lt = dialect.mapSqlType(base);
            }
            Integer length = null;
            Integer precision = null;
            Integer scale = null;
            Matcher m = TYPE_LEN_PATTERN.matcher(rawType);
            if (m.find()) {
                if (lt == LogicalType.DECIMAL) {
                    precision = Integer.parseInt(m.group(1));
                    if (m.group(2) != null) scale = Integer.parseInt(m.group(2));
                } else if (lt == LogicalType.STRING || lt == LogicalType.CHAR || lt == LogicalType.BINARY) {
                    length = Integer.parseInt(m.group(1));
                }
            }

            boolean nullable = true;
            for (JsonNode c : colNode.path("constraints")) {
                String cType = c.path("type").asString("").toLowerCase(Locale.ROOT);
                switch (cType) {
                    case "not_null" -> nullable = false;
                    case "primary_key" -> {
                        nullable = false;
                        if (!mt.primaryKeyColumns.contains(colName)) mt.primaryKeyColumns.add(colName);
                    }
                    case "unique" -> mt.uniqueConstraints.add(new UniqueConstraintDef(
                            c.path("name").asString("UQ_" + mt.id.name() + "_" + colName),
                            List.of(colName), false));
                    case "check" -> {
                        String expr = c.path("expression").asString("");
                        if (!expr.isBlank()) {
                            mt.checkConstraints.add(CheckConstraintParser.parse(
                                    c.path("name").asString("CK_" + mt.id.name() + "_" + colName), expr));
                        }
                    }
                    default -> { }
                }
            }

            mt.columns.add(new ColumnDef(
                    colName, rawType, lt, length, precision, scale,
                    nullable, null, false, false, false, spec
            ));
        }
    }

    private static void applyContractConstraints(
            JsonNode constraints, MutableTable mt, Map<String, MutableTable> byTableNameLower
    ) {
        if (!constraints.isArray()) return;
        for (JsonNode c : constraints) {
            String type = c.path("type").asString("").toLowerCase(Locale.ROOT);
            List<String> cols = readStringArray(c.path("columns"));
            if ("primary_key".equals(type) && !cols.isEmpty()) {
                mt.primaryKeyColumns.clear();
                mt.primaryKeyColumns.addAll(cols);
                mt.markNotNull(cols);
            } else if ("unique".equals(type) && !cols.isEmpty()) {
                mt.uniqueConstraints.add(new UniqueConstraintDef(
                        c.path("name").asString("UQ_" + mt.id.name()), cols, false));
            } else if ("check".equals(type)) {
                String expr = c.path("expression").asString("");
                if (!expr.isBlank()) {
                    mt.checkConstraints.add(CheckConstraintParser.parse(c.path("name").asString("CK_DBT"), expr));
                }
            } else if ("foreign_key".equals(type) && !cols.isEmpty()) {
                String toRef = c.path("to").asString("");
                List<String> toCols = readStringArray(c.path("to_columns"));
                TableId target = resolveTargetTable(toRef, mt.id.schema(), byTableNameLower);
                if (target != null) {
                    mt.foreignKeys.add(new ForeignKeyDef(
                            c.path("name").asString(null), mt.id, cols,
                            target, toCols.isEmpty() ? cols : toCols, false));
                }
            }
        }
    }

    private static void applyTests(
            JsonNode nodes, Map<String, MutableTable> byNodeId, Map<String, MutableTable> byTableNameLower
    ) {
        if (!nodes.isObject()) return;
        for (Map.Entry<String, JsonNode> entry : nodes.properties()) {
            JsonNode node = entry.getValue();
            if (!"test".equals(node.path("resource_type").asString("")) && !entry.getKey().startsWith("test.")) {
                continue;
            }
            JsonNode meta = node.path("test_metadata");
            String testName = meta.path("name").asString("").toLowerCase(Locale.ROOT);
            JsonNode kwargs = meta.path("kwargs");
            String attachedId = node.path("attached_node").asString("");
            MutableTable child = byNodeId.get(attachedId);
            if (child == null) {
                child = findFirstNonTestDependsOn(node.path("depends_on").path("nodes"), byNodeId);
            }
            if (child == null) continue;

            String colName = node.path("column_name").asString(kwargs.path("column_name").asString(""));
            if ("not_null".equals(testName) && !colName.isBlank()) {
                child.markNotNull(List.of(colName));
            } else if ("unique".equals(testName) && !colName.isBlank()) {
                child.uniqueConstraints.add(new UniqueConstraintDef(
                        "UQ_DBT_" + child.id.name() + "_" + colName, List.of(colName), false));
            } else if ("accepted_values".equals(testName) && !colName.isBlank()) {
                List<String> allowed = readStringArray(kwargs.path("values"));
                if (!allowed.isEmpty()) {
                    String expr = colName + " IN (" + String.join(", ", allowed.stream()
                            .map(v -> "'" + v.replace("'", "''") + "'").toList()) + ")";
                    child.checkConstraints.add(new CheckConstraintDef(
                            "CK_DBT_" + child.id.name() + "_" + colName, expr, colName, allowed, null, null));
                }
            } else if ("relationships".equals(testName) && !colName.isBlank()) {
                String field = kwargs.path("field").asString("id");
                String toRaw = kwargs.path("to").asString("");
                TableId target = resolveTargetTable(toRaw, child.id.schema(), byTableNameLower);
                if (target == null) {
                    for (JsonNode dep : node.path("depends_on").path("nodes")) {
                        String depId = dep.asString("");
                        if (!depId.equals(attachedId) && byNodeId.containsKey(depId)) {
                            target = byNodeId.get(depId).id;
                            break;
                        }
                    }
                }
                if (target != null) {
                    child.foreignKeys.add(new ForeignKeyDef(
                            "FK_DBT_" + child.id.name() + "_" + colName,
                            child.id, List.of(colName), target, List.of(field), false));
                }
            }
        }
    }

    private static MutableTable findFirstNonTestDependsOn(JsonNode deps, Map<String, MutableTable> byNodeId) {
        for (JsonNode d : deps) {
            MutableTable mt = byNodeId.get(d.asString(""));
            if (mt != null) return mt;
        }
        return null;
    }

    private static TableId resolveTargetTable(String raw, String fallbackSchema, Map<String, MutableTable> byName) {
        if (raw == null || raw.isBlank()) return null;
        Matcher src = SOURCE_PATTERN.matcher(raw);
        if (src.find()) {
            MutableTable mt = byName.get(src.group(2).toLowerCase(Locale.ROOT));
            return mt != null ? mt.id : TableId.of(src.group(1), src.group(2));
        }
        Matcher ref = REF_PATTERN.matcher(raw);
        String targetName = ref.find() ? ref.group(1) : raw.trim();
        MutableTable mt = byName.get(targetName.toLowerCase(Locale.ROOT));
        return mt != null ? mt.id : TableId.parse(targetName, fallbackSchema);
    }

    private static List<String> readStringArray(JsonNode arr) {
        if (!arr.isArray()) return List.of();
        List<String> out = new ArrayList<>(arr.size());
        for (JsonNode n : arr) {
            if (!n.isNull()) out.add(n.asString());
        }
        return out;
    }

    private static final class MutableTable {
        final TableId id;
        final List<ColumnDef> columns = new ArrayList<>();
        final List<String> primaryKeyColumns = new ArrayList<>();
        final List<UniqueConstraintDef> uniqueConstraints = new ArrayList<>();
        final List<ForeignKeyDef> foreignKeys = new ArrayList<>();
        final List<CheckConstraintDef> checkConstraints = new ArrayList<>();

        MutableTable(TableId id) { this.id = id; }

        void markNotNull(List<String> names) {
            Set<String> set = new HashSet<>();
            names.forEach(n -> set.add(n.toUpperCase(Locale.ROOT)));
            for (int i = 0; i < columns.size(); i++) {
                ColumnDef c = columns.get(i);
                if (set.contains(c.name().toUpperCase(Locale.ROOT)) && c.nullable()) {
                    columns.set(i, new ColumnDef(
                            c.name(), c.rawSqlType(), c.logicalType(), c.length(), c.precision(), c.scale(),
                            false, c.defaultExpression(), c.identity(), c.computed(), c.temporal(), c.typeSpec()));
                }
            }
        }

        TableDef toTableDef() {
            List<UniqueConstraintDef> allUnique = new ArrayList<>(uniqueConstraints);
            if (!primaryKeyColumns.isEmpty()) {
                allUnique.addFirst(new UniqueConstraintDef("PK_" + id.name(), primaryKeyColumns, true));
            }
            return new TableDef(id, columns, primaryKeyColumns, allUnique, foreignKeys, checkConstraints);
        }
    }
}
