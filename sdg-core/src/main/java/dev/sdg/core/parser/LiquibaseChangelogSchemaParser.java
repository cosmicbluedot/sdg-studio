package dev.sdg.core.parser;

import dev.sdg.core.api.PublicApi;
import dev.sdg.core.dialect.DatabaseDialect;
import dev.sdg.core.dialect.DialectId;
import dev.sdg.core.dialect.DialectRegistry;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.schema.*;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import tools.jackson.databind.JsonNode;
import tools.jackson.dataformat.yaml.YAMLMapper;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Parses Liquibase XML and YAML changelogs into {@link SchemaModel} with XXE-hardened XML parsing
 * and path-jailed {@code toRealPath()} {@code include} traversal (max depth 16, cycle-guarded).
 */
@PublicApi
public final class LiquibaseChangelogSchemaParser {

    public static final int MAX_INCLUDE_DEPTH = 16;

    private static final YAMLMapper YAML = YAMLMapper.builder().build();
    private static final Pattern TYPE_LEN_PATTERN = Pattern.compile("\\(\\s*(\\d+)(?:\\s*,\\s*(\\d+))?\\s*\\)");

    public SchemaModel parse(Path changelogPath, DialectType dialectType) throws IOException {
        return parse(changelogPath, DialectId.from(dialectType));
    }

    public SchemaModel parse(Path changelogPath, DialectId dialectId) throws IOException {
        Objects.requireNonNull(changelogPath, "changelogPath must not be null");
        Path rootFile = changelogPath.toRealPath();
        Path rootDir = rootFile.getParent();
        DialectId resolvedId = dialectId == null ? DialectId.GENERIC : dialectId;
        DatabaseDialect dialect = DialectRegistry.get(resolvedId);
        SchemaMutationState state = new SchemaMutationState(resolvedId, dialect);

        Set<Path> activeStack = new HashSet<>();
        Set<Path> visited = new HashSet<>();
        parseFileRecursive(rootFile, rootDir, 0, activeStack, visited, dialect, state);
        return state.toSchemaModel();
    }

    private void parseFileRecursive(
            Path file,
            Path rootDir,
            int depth,
            Set<Path> activeStack,
            Set<Path> visited,
            DatabaseDialect dialect,
            SchemaMutationState state
    ) throws IOException {
        if (depth > MAX_INCLUDE_DEPTH) {
            throw new IllegalArgumentException("Liquibase include depth exceeded maximum (" + MAX_INCLUDE_DEPTH + ")");
        }
        Path realFile = file.toRealPath();
        if (rootDir != null && !realFile.startsWith(rootDir)) {
            throw new SecurityException("Liquibase include escapes root directory: " + file);
        }
        if (!activeStack.add(realFile)) {
            throw new IllegalArgumentException("Circular Liquibase include detected: " + realFile);
        }
        try {
            if (!visited.add(realFile)) {
                return;
            }
            Path fn = realFile.getFileName();
            String nameLower = fn == null ? "" : fn.toString().toLowerCase(Locale.ROOT);
            if (nameLower.endsWith(".xml")) {
                parseXmlChangelog(realFile, rootDir, depth, activeStack, visited, dialect, state);
            } else if (nameLower.endsWith(".yml") || nameLower.endsWith(".yaml")) {
                parseYamlChangelog(realFile, rootDir, depth, activeStack, visited, dialect, state);
            } else if (nameLower.endsWith(".sql")) {
                state.applySql(Files.readString(realFile));
            }
        } finally {
            activeStack.remove(realFile);
        }
    }

    private void parseXmlChangelog(
            Path file,
            Path rootDir,
            int depth,
            Set<Path> activeStack,
            Set<Path> visited,
            DatabaseDialect dialect,
            SchemaMutationState state
    ) throws IOException {
        Document doc;
        try (InputStream in = Files.newInputStream(file)) {
            DocumentBuilderFactory dbf = DocumentBuilderFactory.newInstance();
            dbf.setNamespaceAware(true);
            dbf.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            dbf.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            dbf.setFeature("http://xml.org/sax/features/external-general-entities", false);
            dbf.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            dbf.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
            dbf.setXIncludeAware(false);
            dbf.setExpandEntityReferences(false);
            dbf.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            dbf.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
            DocumentBuilder builder = dbf.newDocumentBuilder();
            doc = builder.parse(in);
        } catch (IOException ioe) {
            throw ioe;
        } catch (Exception ex) {
            throw new IllegalArgumentException("Failed to parse Liquibase XML changelog " + file + ": " + ex.getMessage(), ex);
        }

        Element root = doc.getDocumentElement();
        NodeList children = root.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            Node n = children.item(i);
            if (!(n instanceof Element el)) continue;
            String tag = localName(el);
            switch (tag) {
                case "include" -> {
                    String incFile = el.getAttribute("file");
                    boolean rel = !"false".equalsIgnoreCase(el.getAttribute("relativeToChangelogFile"));
                    if (!incFile.isBlank()) {
                        Path target = resolveIncludedPath(file, rootDir, incFile, rel);
                        parseFileRecursive(target, rootDir, depth + 1, activeStack, visited, dialect, state);
                    }
                }
                case "includeAll" -> {
                    String dirPath = el.getAttribute("path");
                    boolean rel = !"false".equalsIgnoreCase(el.getAttribute("relativeToChangelogFile"));
                    if (!dirPath.isBlank()) {
                        Path targetDir = resolveIncludedPath(file, rootDir, dirPath, rel);
                        includeAllFromDir(targetDir, rootDir, depth, activeStack, visited, dialect, state);
                    }
                }
                case "changeSet" -> applyXmlChangeSet(el, dialect, state);
                default -> { }
            }
        }
    }

    private void applyXmlChangeSet(Element changeSet, DatabaseDialect dialect, SchemaMutationState state) {
        NodeList ops = changeSet.getChildNodes();
        for (int i = 0; i < ops.getLength(); i++) {
            Node n = ops.item(i);
            if (!(n instanceof Element el)) continue;
            String tag = localName(el);
            switch (tag) {
                case "createTable" -> handleXmlCreateTable(el, dialect, state);
                case "addColumn" -> handleXmlAddColumn(el, dialect, state);
                case "dropColumn" -> {
                    TableId tid = tableIdFromAttrs(el.getAttribute("schemaName"), el.getAttribute("tableName"), dialect);
                    String col = el.getAttribute("columnName");
                    if (!col.isBlank()) state.dropColumn(tid, col);
                }
                case "dropTable" -> state.dropTable(
                        tableIdFromAttrs(el.getAttribute("schemaName"), el.getAttribute("tableName"), dialect));
                case "addPrimaryKey" -> {
                    TableId tid = tableIdFromAttrs(el.getAttribute("schemaName"), el.getAttribute("tableName"), dialect);
                    List<String> cols = splitCsv(el.getAttribute("columnNames"));
                    SchemaMutationState.MutableTable mt = state.findTable(tid);
                    if (mt != null && !cols.isEmpty()) {
                        mt.primaryKeyColumns.clear();
                        mt.primaryKeyColumns.addAll(cols);
                        mt.markNotNull(cols);
                    }
                }
                case "addForeignKeyConstraint" -> {
                    TableId baseTbl = tableIdFromAttrs(el.getAttribute("baseTableSchemaName"), el.getAttribute("baseTableName"), dialect);
                    TableId refTbl = tableIdFromAttrs(el.getAttribute("referencedTableSchemaName"), el.getAttribute("referencedTableName"), dialect);
                    List<String> baseCols = splitCsv(el.getAttribute("baseColumnNames"));
                    List<String> refCols = splitCsv(el.getAttribute("referencedColumnNames"));
                    String cname = blankToNull(el.getAttribute("constraintName"));
                    SchemaMutationState.MutableTable mt = state.findTable(baseTbl);
                    if (mt != null && !baseCols.isEmpty() && !refCols.isEmpty()) {
                        mt.foreignKeys.add(new ForeignKeyDef(cname, baseTbl, baseCols, refTbl, refCols, false));
                    }
                }
                case "addUniqueConstraint", "createIndex" -> {
                    String schema = el.getAttribute("schemaName");
                    String tbl = el.getAttribute("tableName");
                    boolean isUnique = tag.equals("addUniqueConstraint") || "true".equalsIgnoreCase(el.getAttribute("unique"));
                    if (isUnique) {
                        TableId tid = tableIdFromAttrs(schema, tbl, dialect);
                        SchemaMutationState.MutableTable mt = state.findTable(tid);
                        List<String> cols = tag.equals("createIndex")
                                ? extractXmlIndexColumns(el)
                                : splitCsv(el.getAttribute("columnNames"));
                        if (mt != null && !cols.isEmpty()) {
                            String name = blankToNull(tag.equals("createIndex")
                                    ? el.getAttribute("indexName")
                                    : el.getAttribute("constraintName"));
                            mt.uniqueConstraints.add(new UniqueConstraintDef(name, cols, false));
                        }
                    }
                }
                case "sql" -> state.applySql(el.getTextContent());
                default -> { }
            }
        }
    }

    private static void handleXmlCreateTable(Element el, DatabaseDialect dialect, SchemaMutationState state) {
        TableId tid = tableIdFromAttrs(el.getAttribute("schemaName"), el.getAttribute("tableName"), dialect);
        SchemaMutationState.MutableTable mt = state.getOrCreateTable(tid);
        NodeList children = el.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            if (!(children.item(i) instanceof Element colEl) || !"column".equals(localName(colEl))) continue;
            ParsedCol pc = parseXmlColumn(colEl, dialect, tid);
            mt.addOrReplaceColumn(pc.col());
            if (pc.primaryKey() && !mt.primaryKeyColumns.contains(pc.col().name())) {
                mt.primaryKeyColumns.add(pc.col().name());
            }
            if (pc.unique() && !pc.primaryKey()) {
                mt.uniqueConstraints.add(new UniqueConstraintDef("UQ_" + tid.name() + "_" + pc.col().name(),
                        List.of(pc.col().name()), false));
            }
        }
    }

    private static void handleXmlAddColumn(Element el, DatabaseDialect dialect, SchemaMutationState state) {
        TableId tid = tableIdFromAttrs(el.getAttribute("schemaName"), el.getAttribute("tableName"), dialect);
        SchemaMutationState.MutableTable mt = state.findTable(tid);
        if (mt == null) return;
        NodeList children = el.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            if (!(children.item(i) instanceof Element colEl) || !"column".equals(localName(colEl))) continue;
            mt.addOrReplaceColumn(parseXmlColumn(colEl, dialect, tid).col());
        }
    }

    private record ParsedCol(ColumnDef col, boolean primaryKey, boolean unique) {}

    private static ParsedCol parseXmlColumn(Element colEl, DatabaseDialect dialect, TableId tid) {
        String name = colEl.getAttribute("name");
        String type = colEl.getAttribute("type");
        boolean identity = "true".equalsIgnoreCase(colEl.getAttribute("autoIncrement"));
        boolean nullable = true;
        boolean pk = false;
        boolean unique = false;

        NodeList children = colEl.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            if (children.item(i) instanceof Element cEl && "constraints".equals(localName(cEl))) {
                if ("false".equalsIgnoreCase(cEl.getAttribute("nullable"))) nullable = false;
                if ("true".equalsIgnoreCase(cEl.getAttribute("primaryKey"))) {
                    pk = true;
                    nullable = false;
                }
                if ("true".equalsIgnoreCase(cEl.getAttribute("unique"))) unique = true;
            }
        }
        ColumnDef col = buildColumn(name, type, nullable, identity, blankToNull(colEl.getAttribute("defaultValue")), dialect);
        return new ParsedCol(col, pk, unique);
    }

    private void parseYamlChangelog(
            Path file,
            Path rootDir,
            int depth,
            Set<Path> activeStack,
            Set<Path> visited,
            DatabaseDialect dialect,
            SchemaMutationState state
    ) throws IOException {
        JsonNode root = YAML.readTree(Files.readString(file));
        JsonNode entries = root.path("databaseChangeLog");
        if (!entries.isArray()) return;

        for (JsonNode entry : entries) {
            if (entry.has("include")) {
                JsonNode inc = entry.get("include");
                String incFile = inc.path("file").asString("");
                boolean rel = inc.path("relativeToChangelogFile").asBoolean(true);
                if (!incFile.isBlank()) {
                    Path target = resolveIncludedPath(file, rootDir, incFile, rel);
                    parseFileRecursive(target, rootDir, depth + 1, activeStack, visited, dialect, state);
                }
            } else if (entry.has("includeAll")) {
                JsonNode inc = entry.get("includeAll");
                String dirPath = inc.path("path").asString("");
                boolean rel = inc.path("relativeToChangelogFile").asBoolean(true);
                if (!dirPath.isBlank()) {
                    Path targetDir = resolveIncludedPath(file, rootDir, dirPath, rel);
                    includeAllFromDir(targetDir, rootDir, depth, activeStack, visited, dialect, state);
                }
            } else if (entry.has("changeSet")) {
                applyYamlChangeSet(entry.get("changeSet"), dialect, state);
            }
        }
    }

    private static void applyYamlChangeSet(JsonNode cs, DatabaseDialect dialect, SchemaMutationState state) {
        for (JsonNode change : cs.path("changes")) {
            if (change.has("createTable")) {
                JsonNode ct = change.get("createTable");
                TableId tid = tableIdFromAttrs(ct.path("schemaName").asString(""), ct.path("tableName").asString(""), dialect);
                SchemaMutationState.MutableTable mt = state.getOrCreateTable(tid);
                for (JsonNode colWrapper : ct.path("columns")) {
                    JsonNode col = colWrapper.has("column") ? colWrapper.get("column") : colWrapper;
                    ParsedCol pc = parseYamlColumn(col, dialect);
                    mt.addOrReplaceColumn(pc.col());
                    if (pc.primaryKey() && !mt.primaryKeyColumns.contains(pc.col().name())) {
                        mt.primaryKeyColumns.add(pc.col().name());
                    }
                    if (pc.unique() && !pc.primaryKey()) {
                        mt.uniqueConstraints.add(new UniqueConstraintDef("UQ_" + tid.name() + "_" + pc.col().name(),
                                List.of(pc.col().name()), false));
                    }
                }
            } else if (change.has("addColumn")) {
                JsonNode ac = change.get("addColumn");
                TableId tid = tableIdFromAttrs(ac.path("schemaName").asString(""), ac.path("tableName").asString(""), dialect);
                SchemaMutationState.MutableTable mt = state.findTable(tid);
                if (mt != null) {
                    for (JsonNode colWrapper : ac.path("columns")) {
                        JsonNode col = colWrapper.has("column") ? colWrapper.get("column") : colWrapper;
                        mt.addOrReplaceColumn(parseYamlColumn(col, dialect).col());
                    }
                }
            } else if (change.has("dropColumn")) {
                JsonNode dc = change.get("dropColumn");
                state.dropColumn(tableIdFromAttrs(dc.path("schemaName").asString(""), dc.path("tableName").asString(""), dialect),
                        dc.path("columnName").asString(""));
            } else if (change.has("dropTable")) {
                JsonNode dt = change.get("dropTable");
                state.dropTable(tableIdFromAttrs(dt.path("schemaName").asString(""), dt.path("tableName").asString(""), dialect));
            } else if (change.has("addPrimaryKey")) {
                JsonNode pk = change.get("addPrimaryKey");
                SchemaMutationState.MutableTable mt = state.findTable(
                        tableIdFromAttrs(pk.path("schemaName").asString(""), pk.path("tableName").asString(""), dialect));
                List<String> cols = splitCsv(pk.path("columnNames").asString(""));
                if (mt != null && !cols.isEmpty()) {
                    mt.primaryKeyColumns.clear();
                    mt.primaryKeyColumns.addAll(cols);
                    mt.markNotNull(cols);
                }
            } else if (change.has("addForeignKeyConstraint")) {
                JsonNode fk = change.get("addForeignKeyConstraint");
                TableId base = tableIdFromAttrs(fk.path("baseTableSchemaName").asString(""), fk.path("baseTableName").asString(""), dialect);
                TableId ref = tableIdFromAttrs(fk.path("referencedTableSchemaName").asString(""), fk.path("referencedTableName").asString(""), dialect);
                List<String> baseCols = splitCsv(fk.path("baseColumnNames").asString(""));
                List<String> refCols = splitCsv(fk.path("referencedColumnNames").asString(""));
                SchemaMutationState.MutableTable mt = state.findTable(base);
                if (mt != null && !baseCols.isEmpty() && !refCols.isEmpty()) {
                    mt.foreignKeys.add(new ForeignKeyDef(
                            blankToNull(fk.path("constraintName").asString("")), base, baseCols, ref, refCols, false));
                }
            } else if (change.has("addUniqueConstraint")) {
                JsonNode uq = change.get("addUniqueConstraint");
                SchemaMutationState.MutableTable mt = state.findTable(
                        tableIdFromAttrs(uq.path("schemaName").asString(""), uq.path("tableName").asString(""), dialect));
                List<String> cols = splitCsv(uq.path("columnNames").asString(""));
                if (mt != null && !cols.isEmpty()) {
                    mt.uniqueConstraints.add(new UniqueConstraintDef(
                            blankToNull(uq.path("constraintName").asString("")), cols, false));
                }
            } else if (change.has("createIndex")) {
                JsonNode ci = change.get("createIndex");
                if (ci.path("unique").asBoolean(false)) {
                    SchemaMutationState.MutableTable mt = state.findTable(
                            tableIdFromAttrs(ci.path("schemaName").asString(""), ci.path("tableName").asString(""), dialect));
                    List<String> cols = new ArrayList<>();
                    for (JsonNode cw : ci.path("columns")) {
                        String n = cw.has("column") ? cw.get("column").path("name").asString("") : cw.path("name").asString("");
                        if (!n.isBlank()) cols.add(n);
                    }
                    if (mt != null && !cols.isEmpty()) {
                        mt.uniqueConstraints.add(new UniqueConstraintDef(
                                blankToNull(ci.path("indexName").asString("")), cols, false));
                    }
                }
            } else if (change.has("sql")) {
                state.applySql(change.get("sql").path("sql").asString(""));
            }
        }
    }

    private static ParsedCol parseYamlColumn(JsonNode col, DatabaseDialect dialect) {
        String name = col.path("name").asString("");
        String type = col.path("type").asString("VARCHAR(255)");
        boolean identity = col.path("autoIncrement").asBoolean(false);
        JsonNode c = col.path("constraints");
        boolean nullable = c.path("nullable").asBoolean(true);
        boolean pk = c.path("primaryKey").asBoolean(false);
        if (pk) nullable = false;
        boolean unique = c.path("unique").asBoolean(false);
        String def = blankToNull(col.path("defaultValue").asString(""));
        return new ParsedCol(buildColumn(name, type, nullable, identity, def, dialect), pk, unique);
    }

    private static ColumnDef buildColumn(
            String name, String rawType, boolean nullable, boolean identity, String defaultExpr, DatabaseDialect dialect
    ) {
        String safeType = (rawType == null || rawType.isBlank()) ? "VARCHAR(255)" : rawType.trim();
        DdlComplexTypeScanner.ScannedColumnType complex = DdlComplexTypeScanner.parseComplexType(safeType, dialect);
        LogicalType lt;
        ColumnTypeSpec spec = null;
        if (complex != null) {
            lt = complex.logicalType();
            spec = complex.typeSpec();
        } else {
            int paren = safeType.indexOf('(');
            String base = paren > 0 ? safeType.substring(0, paren).trim() : safeType;
            lt = dialect.mapSqlType(base);
        }
        Integer length = null;
        Integer precision = null;
        Integer scale = null;
        Matcher m = TYPE_LEN_PATTERN.matcher(safeType);
        if (m.find()) {
            if (lt == LogicalType.DECIMAL) {
                precision = Integer.parseInt(m.group(1));
                if (m.group(2) != null) scale = Integer.parseInt(m.group(2));
            } else if (lt == LogicalType.STRING || lt == LogicalType.CHAR || lt == LogicalType.BINARY) {
                length = Integer.parseInt(m.group(1));
            }
        }
        return new ColumnDef(name, safeType, lt, length, precision, scale, nullable, defaultExpr, identity, false, false, spec);
    }

    private void includeAllFromDir(
            Path dir, Path rootDir, int depth, Set<Path> activeStack, Set<Path> visited,
            DatabaseDialect dialect, SchemaMutationState state
    ) throws IOException {
        if (!Files.isDirectory(dir)) return;
        Path realDir = dir.toRealPath();
        if (rootDir != null && !realDir.startsWith(rootDir)) {
            throw new SecurityException("Liquibase includeAll escapes root directory: " + dir);
        }
        List<Path> children;
        try (Stream<Path> s = Files.list(realDir)) {
            children = s.filter(Files::isRegularFile).sorted().toList();
        }
        for (Path child : children) {
            parseFileRecursive(child, rootDir, depth + 1, activeStack, visited, dialect, state);
        }
    }

    private static Path resolveIncludedPath(Path currentFile, Path rootDir, String rawTarget, boolean relative) {
        if (rawTarget.contains("..") && Path.of(rawTarget).isAbsolute()) {
            throw new SecurityException("Unsafe Liquibase include path: " + rawTarget);
        }
        Path base = (relative && currentFile.getParent() != null) ? currentFile.getParent() : rootDir;
        Path candidate = (base != null ? base.resolve(rawTarget) : Path.of(rawTarget)).normalize();
        if (rootDir != null && !candidate.startsWith(rootDir)) {
            throw new SecurityException("Liquibase include escapes root directory: " + rawTarget);
        }
        return candidate;
    }

    private static List<String> extractXmlIndexColumns(Element indexEl) {
        List<String> cols = new ArrayList<>();
        NodeList children = indexEl.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            if (children.item(i) instanceof Element c && "column".equals(localName(c))) {
                String n = c.getAttribute("name");
                if (!n.isBlank()) cols.add(n);
            }
        }
        return cols;
    }

    private static TableId tableIdFromAttrs(String schema, String table, DatabaseDialect dialect) {
        String s = (schema == null || schema.isBlank()) ? dialect.defaultSchema() : schema.trim();
        return TableId.of(s, table.trim());
    }

    private static List<String> splitCsv(String raw) {
        if (raw == null || raw.isBlank()) return List.of();
        return Arrays.stream(raw.split(",")).map(String::trim).filter(s -> !s.isEmpty()).toList();
    }

    private static String localName(Element el) {
        return el.getLocalName() != null ? el.getLocalName() : el.getTagName();
    }

    private static String blankToNull(String s) {
        return (s == null || s.isBlank()) ? null : s.trim();
    }
}
