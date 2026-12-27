package dev.sdg.core.parser;

import dev.sdg.core.api.PublicApi;
import dev.sdg.core.dialect.DatabaseDialect;
import dev.sdg.core.dialect.DialectId;
import dev.sdg.core.dialect.DialectRegistry;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.schema.*;
import net.sf.jsqlparser.JSQLParserException;
import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.schema.Table;
import net.sf.jsqlparser.statement.Statement;
import net.sf.jsqlparser.statement.Statements;
import net.sf.jsqlparser.statement.alter.Alter;
import net.sf.jsqlparser.statement.alter.AlterExpression;
import net.sf.jsqlparser.statement.create.index.CreateIndex;
import net.sf.jsqlparser.statement.create.table.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Multi-dialect DDL parser supporting DB2 z/OS, DB2 LUW, SQL Server, PostgreSQL, MySQL, and Oracle.
 * Combines pre-scan extraction of dialect-specific column flags (IDENTITY, PERSISTED/GENERATED,
 * DB2 SYSTEM_TIME temporal columns, CHECK expressions) with JSqlParser AST parsing.
 */
@PublicApi
public final class DdlSchemaParser {

    private static final Logger log = LoggerFactory.getLogger(DdlSchemaParser.class);

    private static final Pattern LINE_COMMENT = Pattern.compile("--[^\\r\\n]*");
    private static final Pattern BLOCK_COMMENT = Pattern.compile("/\\*.*?\\*/", Pattern.DOTALL);
    private static final Pattern CREATE_TABLE_HEADER = Pattern.compile(
            "(?i)CREATE\\s+TABLE\\s+(?:IF\\s+NOT\\s+EXISTS\\s+)?(?<tbl>(?:[\\[\\]\"`\\w]+\\.)?[\\[\\]\"`\\w]+)\\s*\\(");
    private static final Pattern IDENTITY_HINT = Pattern.compile(
            "(?i)\\b(IDENTITY\\s*\\(|GENERATED\\s+(ALWAYS|BY\\s+DEFAULT(?:\\s+ON\\s+NULL)?)\\s+AS\\s+IDENTITY|AUTO_INCREMENT|BIGSERIAL|SERIAL)\\b");
    private static final Pattern TEMPORAL_HINT = Pattern.compile(
            "(?i)\\bGENERATED\\s+(ALWAYS|BY\\s+DEFAULT)\\s+AS\\s+(ROW\\s+BEGIN|ROW\\s+END|TRANSACTION\\s+START\\s+ID)\\b");
    private static final Pattern COMPUTED_HINT = Pattern.compile(
            "(?i)(\\bAS\\s*\\([^)]+\\)\\s*(PERSISTED|STORED|VIRTUAL)?\\b|\\bGENERATED\\s+ALWAYS\\s+AS\\s*\\([^)]+\\))");
    private static final Pattern TABLE_CHECK_CONSTRAINT = Pattern.compile(
            "(?i)(?:CONSTRAINT\\s+(?<cname>[\\[\\]\"`\\w]+)\\s+)?CHECK\\s*\\((?<expr>[^;]+)\\)");
    private static final Pattern INLINE_REFERENCES = Pattern.compile(
            "(?i)\\bREFERENCES\\s+(?<tbl>(?:[\\[\\]\"`\\w]+\\s*\\.\\s*)?[\\[\\]\"`\\w]+)(?:\\s*\\(\\s*(?<col>[\\[\\]\"`\\w]+)\\s*\\))?");
    private static final Pattern TYPE_ARGS_PATTERN = Pattern.compile("\\(\\s*(\\d+)(?:\\s*,\\s*(\\d+))?\\s*\\)");

    public SchemaModel parseFiles(List<Path> ddlFiles, DialectType dialectType) throws IOException {
        return parseFiles(ddlFiles, DialectId.from(dialectType));
    }

    public SchemaModel parseFiles(List<Path> ddlFiles, DialectId dialectId) throws IOException {
        StringBuilder combined = new StringBuilder();
        for (Path path : ddlFiles) {
            combined.append(Files.readString(path)).append("\n;\n");
        }
        return parse(combined.toString(), dialectId);
    }

    public SchemaModel parse(String rawDdl, DialectType dialectType) {
        return parse(rawDdl, DialectId.from(dialectType));
    }

    public SchemaModel parse(String rawDdl, DialectId dialectId) {
        DialectId resolvedId = dialectId == null ? DialectId.GENERIC : dialectId;
        DatabaseDialect dialect = DialectRegistry.get(resolvedId);
        String strippedComments = stripComments(rawDdl == null ? "" : rawDdl);

        // 1. Pre-scan raw DDL for column flags, complex types, and EXCLUDE USING gist constraints before preprocessing
        Map<String, ColumnFlags> columnFlagsByTableCol = scanRawColumnFlags(strippedComments, dialect);
        DdlComplexTypeScanner.ScanResult complexScan =
                DdlComplexTypeScanner.scanAndNormalize(strippedComments, dialect);
        ExclusionConstraintExtractor.ExtractionResult exclRes =
                ExclusionConstraintExtractor.extractAndStrip(complexScan.normalizedDdl(), dialect);

        // 2. Preprocess dialect syntax & parse with JSqlParser
        String preprocessed = dialect.preprocessDdl(exclRes.cleanedSql());
        Map<TableId, MutableTable> tables = new LinkedHashMap<>();

        List<String> rawStatements = splitStatements(preprocessed);
        for (String stmtSql : rawStatements) {
            String trimmed = stmtSql.trim();
            if (trimmed.isEmpty()) continue;
            if (isIgnoredStatement(trimmed)) continue;

            try {
                Statements parsed = CCJSqlParserUtil.parseStatements(trimmed);
                for (Statement stmt : parsed) {
                    if (stmt instanceof CreateTable createTable) {
                        handleCreateTable(createTable, dialect, columnFlagsByTableCol, complexScan.complexTypes(), tables);
                    } else if (stmt instanceof Alter alter) {
                        handleAlterTable(alter, dialect, tables);
                    } else if (stmt instanceof CreateIndex createIndex) {
                        handleCreateIndex(createIndex, dialect, tables);
                    }
                }
            } catch (JSQLParserException e) {
                log.warn("JSqlParser skipped statement (dialect={}): {} -> {}",
                        resolvedId, abbreviate(trimmed), e.getMessage());
            }
        }

        for (Map.Entry<TableId, List<ExclusionConstraintDef>> e : exclRes.constraintsByTable().entrySet()) {
            MutableTable mt = tables.get(e.getKey());
            if (mt != null) {
                mt.exclusionConstraints.addAll(e.getValue());
            }
        }

        List<TableDef> finalized = tables.values().stream()
                .map(MutableTable::toTableDef)
                .toList();
        return new SchemaModel(resolvedId, finalized);
    }

    private void handleCreateTable(
            CreateTable ct,
            DatabaseDialect dialect,
            Map<String, ColumnFlags> flagsMap,
            Map<String, DdlComplexTypeScanner.ScannedColumnType> complexTypes,
            Map<TableId, MutableTable> tables
    ) {
        TableId tableId = toTableId(ct.getTable(), dialect);
        MutableTable mt = tables.computeIfAbsent(tableId, MutableTable::new);

        if (ct.getColumnDefinitions() != null) {
            for (ColumnDefinition colDef : ct.getColumnDefinitions()) {
                String colName = cleanIdentifier(colDef.getColumnName());
                ColDataType dataType = colDef.getColDataType();
                String rawType = dataType != null ? dataType.getDataType() : "VARCHAR";
                int openParen = rawType.indexOf('(');
                String baseTypeName = openParen > 0 ? rawType.substring(0, openParen).trim() : rawType;
                LogicalType logicalType = dialect.mapSqlType(baseTypeName);

                Integer length = null;
                Integer precision = null;
                Integer scale = null;
                List<String> args = dataType != null ? dataType.getArgumentsStringList() : null;
                if (args != null && !args.isEmpty()) {
                    if (logicalType == LogicalType.DECIMAL) {
                        precision = tryParseInt(args.get(0));
                        if (args.size() > 1) scale = tryParseInt(args.get(1));
                    } else {
                        length = tryParseInt(args.get(0));
                    }
                }
                if (length == null && precision == null && dataType != null) {
                    Matcher m = TYPE_ARGS_PATTERN.matcher(dataType.toString());
                    if (m.find()) {
                        if (logicalType == LogicalType.DECIMAL) {
                            precision = tryParseInt(m.group(1));
                            if (m.group(2) != null) scale = tryParseInt(m.group(2));
                        } else {
                            length = tryParseInt(m.group(1));
                        }
                    }
                }

                List<String> specs = colDef.getColumnSpecs() != null ? colDef.getColumnSpecs() : List.of();
                String specsJoined = String.join(" ", specs);
                String specsUpper = specsJoined.toUpperCase(Locale.ROOT);

                boolean notNull = specsUpper.contains("NOT NULL") || specsUpper.contains("PRIMARY KEY");
                boolean inlinePk = specsUpper.contains("PRIMARY KEY");
                boolean inlineUnique = specsUpper.contains("UNIQUE");
                String defaultExpr = extractDefault(specs);

                ColumnFlags flags = flagsMap.getOrDefault(
                        tableColKey(tableId, colName),
                        new ColumnFlags(false, false, false)
                );
                boolean identity = flags.identity() || IDENTITY_HINT.matcher(rawType + " " + specsJoined).find();
                boolean computed = flags.computed() && !identity && !flags.temporal();
                boolean temporal = flags.temporal();

                DdlComplexTypeScanner.ScannedColumnType complex = complexTypes.get(tableColKey(tableId, colName));
                String effectiveRawType = complex != null ? complex.rawSqlType() : rawType;
                LogicalType effectiveLogical = complex != null ? complex.logicalType() : logicalType;
                ColumnTypeSpec effectiveSpec = complex != null ? complex.typeSpec() : null;

                mt.columns.add(new ColumnDef(
                        colName, effectiveRawType, effectiveLogical, length, precision, scale,
                        !notNull, defaultExpr, identity, computed, temporal, effectiveSpec
                ));

                if (inlinePk) {
                    mt.primaryKeyColumns.add(colName);
                }
                if (inlineUnique && !inlinePk) {
                    mt.uniqueConstraints.add(new UniqueConstraintDef("UQ_" + tableId.name() + "_" + colName, List.of(colName), false));
                }

                // Inline REFERENCES parent_table (parent_col)
                extractInlineForeignKey(tableId, colName, colDef.toString(), dialect).ifPresent(mt.foreignKeys::add);

                // Inline CHECK (...)
                extractInlineCheck(tableId.name() + "_" + colName, specsJoined).ifPresent(mt.checkConstraints::add);
            }
        }

        if (ct.getIndexes() != null) {
            for (Index idx : ct.getIndexes()) {
                if (idx instanceof ForeignKeyIndex fkIdx) {
                    TableId targetId = toTableId(fkIdx.getTable(), dialect);
                    List<String> srcCols = fkIdx.getColumnsNames().stream().map(DdlSchemaParser::cleanIdentifier).toList();
                    List<String> tgtCols = fkIdx.getReferencedColumnNames().stream().map(DdlSchemaParser::cleanIdentifier).toList();
                    mt.foreignKeys.add(new ForeignKeyDef(cleanIdentifier(fkIdx.getName()), tableId, srcCols, targetId, tgtCols, false));
                } else if (idx instanceof CheckConstraint ck) {
                    if (ck.getExpression() != null) {
                        mt.checkConstraints.add(CheckConstraintParser.parse(cleanIdentifier(ck.getName()), ck.getExpression().toString()));
                    }
                } else if (idx.getType() != null) {
                    String typeUpper = idx.getType().toUpperCase(Locale.ROOT);
                    List<String> cols = idx.getColumnsNames() == null ? List.of()
                            : idx.getColumnsNames().stream().map(DdlSchemaParser::cleanIdentifier).toList();
                    if (typeUpper.contains("PRIMARY KEY") && !cols.isEmpty()) {
                        mt.primaryKeyColumns.clear();
                        mt.primaryKeyColumns.addAll(cols);
                        mt.markColumnsNotNull(cols);
                    } else if (typeUpper.contains("UNIQUE") && !cols.isEmpty()) {
                        mt.uniqueConstraints.add(new UniqueConstraintDef(cleanIdentifier(idx.getName()), cols, false));
                    } else if (typeUpper.contains("CHECK")) {
                        Matcher m = TABLE_CHECK_CONSTRAINT.matcher(idx.toString());
                        if (m.find()) {
                            mt.checkConstraints.add(CheckConstraintParser.parse(cleanIdentifier(m.group("cname")), m.group("expr")));
                        }
                    }
                }
            }
        }

        if (!mt.primaryKeyColumns.isEmpty()) {
            mt.markColumnsNotNull(mt.primaryKeyColumns);
        }
    }

    private void handleAlterTable(Alter alter, DatabaseDialect dialect, Map<TableId, MutableTable> tables) {
        TableId tableId = toTableId(alter.getTable(), dialect);
        MutableTable mt = tables.get(tableId);
        if (mt == null || alter.getAlterExpressions() == null) return;

        for (AlterExpression expr : alter.getAlterExpressions()) {
            Index idx = expr.getIndex();
            if (idx instanceof ForeignKeyIndex fkIdx) {
                TableId targetId = toTableId(fkIdx.getTable(), dialect);
                List<String> srcCols = fkIdx.getColumnsNames().stream().map(DdlSchemaParser::cleanIdentifier).toList();
                List<String> tgtCols = fkIdx.getReferencedColumnNames().stream().map(DdlSchemaParser::cleanIdentifier).toList();
                mt.foreignKeys.add(new ForeignKeyDef(cleanIdentifier(fkIdx.getName()), tableId, srcCols, targetId, tgtCols, false));
            } else if (idx instanceof CheckConstraint ck && ck.getExpression() != null) {
                mt.checkConstraints.add(CheckConstraintParser.parse(cleanIdentifier(ck.getName()), ck.getExpression().toString()));
            } else if (idx != null && idx.getType() != null) {
                String typeUpper = idx.getType().toUpperCase(Locale.ROOT);
                List<String> cols = idx.getColumnsNames() == null ? List.of()
                        : idx.getColumnsNames().stream().map(DdlSchemaParser::cleanIdentifier).toList();
                if (typeUpper.contains("PRIMARY KEY") && !cols.isEmpty()) {
                    mt.primaryKeyColumns.clear();
                    mt.primaryKeyColumns.addAll(cols);
                    mt.markColumnsNotNull(cols);
                } else if (typeUpper.contains("UNIQUE") && !cols.isEmpty()) {
                    mt.uniqueConstraints.add(new UniqueConstraintDef(cleanIdentifier(idx.getName()), cols, false));
                }
            } else if (expr.getFkColumns() != null && !expr.getFkColumns().isEmpty() && expr.getFkSourceTable() != null) {
                TableId targetId = TableId.parse(expr.getFkSourceTable(), dialect.defaultSchema());
                List<String> srcCols = expr.getFkColumns().stream().map(DdlSchemaParser::cleanIdentifier).toList();
                List<String> tgtCols = expr.getFkSourceColumns().stream().map(DdlSchemaParser::cleanIdentifier).toList();
                mt.foreignKeys.add(new ForeignKeyDef(cleanIdentifier(expr.getConstraintName()), tableId, srcCols, targetId, tgtCols, false));
            }
        }
    }

    private void handleCreateIndex(CreateIndex ci, DatabaseDialect dialect, Map<TableId, MutableTable> tables) {
        if (ci.getIndex() == null || ci.getIndex().getType() == null) return;
        if (!ci.getIndex().getType().toUpperCase(Locale.ROOT).contains("UNIQUE")) return;
        TableId tableId = toTableId(ci.getTable(), dialect);
        MutableTable mt = tables.get(tableId);
        if (mt == null || ci.getIndex().getColumnsNames() == null) return;
        List<String> cols = ci.getIndex().getColumnsNames().stream().map(DdlSchemaParser::cleanIdentifier).toList();
        if (!cols.isEmpty()) {
            mt.uniqueConstraints.add(new UniqueConstraintDef(cleanIdentifier(ci.getIndex().getName()), cols, false));
        }
    }

    private Optional<ForeignKeyDef> extractInlineForeignKey(
            TableId sourceTable,
            String sourceCol,
            String columnDefSql,
            DatabaseDialect dialect
    ) {
        Matcher m = INLINE_REFERENCES.matcher(columnDefSql);
        if (m.find()) {
            String targetTableRaw = m.group("tbl").replaceAll("\\s*\\.\\s*", ".");
            String targetColRaw = m.group("col");
            TableId targetTable = TableId.parse(targetTableRaw, dialect.defaultSchema());
            String targetCol = (targetColRaw == null || targetColRaw.isBlank()) ? sourceCol : cleanIdentifier(targetColRaw);
            return Optional.of(new ForeignKeyDef(null, sourceTable, List.of(sourceCol), targetTable, List.of(targetCol), false));
        }
        return Optional.empty();
    }

    private Optional<CheckConstraintDef> extractInlineCheck(String fallbackName, String specsJoined) {
        int idx = specsJoined.toUpperCase(Locale.ROOT).indexOf("CHECK");
        if (idx < 0) return Optional.empty();
        int open = specsJoined.indexOf('(', idx);
        if (open < 0) return Optional.empty();
        int close = findMatchingParen(specsJoined, open);
        if (close <= open) return Optional.empty();
        String expr = specsJoined.substring(open + 1, close);
        return Optional.of(CheckConstraintParser.parse("CK_" + fallbackName, expr));
    }

    private Map<String, ColumnFlags> scanRawColumnFlags(String ddl, DatabaseDialect dialect) {
        Map<String, ColumnFlags> result = new HashMap<>();
        Matcher header = CREATE_TABLE_HEADER.matcher(ddl);
        while (header.find()) {
            TableId tableId = TableId.parse(header.group("tbl"), dialect.defaultSchema());
            int bodyStart = header.end();
            int bodyEnd = findMatchingParen(ddl, bodyStart - 1);
            if (bodyEnd <= bodyStart) continue;
            String body = ddl.substring(bodyStart, bodyEnd);
            for (String item : splitTopLevelComma(body)) {
                String line = item.trim();
                if (line.isEmpty()) continue;
                String upper = line.toUpperCase(Locale.ROOT);
                if (upper.startsWith("CONSTRAINT ") || upper.startsWith("PRIMARY KEY")
                        || upper.startsWith("FOREIGN KEY") || upper.startsWith("UNIQUE")
                        || upper.startsWith("CHECK") || upper.startsWith("PERIOD ")) {
                    continue;
                }
                String[] tokens = line.split("\\s+", 2);
                if (tokens.length < 2) continue;
                String colName = cleanIdentifier(tokens[0]);
                boolean temporal = TEMPORAL_HINT.matcher(line).find();
                boolean identity = !temporal && IDENTITY_HINT.matcher(line).find();
                boolean computed = !temporal && !identity && COMPUTED_HINT.matcher(line).find();
                if (identity || computed || temporal) {
                    result.put(tableColKey(tableId, colName), new ColumnFlags(identity, computed, temporal));
                }
            }
        }
        return result;
    }

    private static String extractDefault(List<String> specs) {
        for (int i = 0; i < specs.size(); i++) {
            if ("DEFAULT".equalsIgnoreCase(specs.get(i)) && i + 1 < specs.size()) {
                return specs.get(i + 1);
            }
        }
        return null;
    }

    private static boolean isIgnoredStatement(String sql) {
        String upper = sql.trim().toUpperCase(Locale.ROOT);
        return upper.startsWith("CREATE SCHEMA")
                || upper.startsWith("SET ")
                || upper.startsWith("USE ")
                || upper.startsWith("COMMENT ")
                || upper.startsWith("GRANT ")
                || upper.startsWith("COMMIT");
    }

    private static List<String> splitStatements(String sql) {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean inSingleQuote = false;
        for (int i = 0; i < sql.length(); i++) {
            char c = sql.charAt(i);
            if (c == '\'') {
                inSingleQuote = !inSingleQuote;
                cur.append(c);
            } else if (c == ';' && !inSingleQuote) {
                out.add(cur.toString());
                cur.setLength(0);
            } else {
                cur.append(c);
            }
        }
        if (!cur.isEmpty()) out.add(cur.toString());
        return out;
    }

    static List<String> splitTopLevelComma(String body) {
        return DdlComplexTypeScanner.splitTopLevelComma(body);
    }

    static int findMatchingParen(String text, int openIndex) {
        return DdlComplexTypeScanner.findMatchingParen(text, openIndex);
    }

    private static String stripComments(String sql) {
        String noBlock = BLOCK_COMMENT.matcher(sql).replaceAll(" ");
        return LINE_COMMENT.matcher(noBlock).replaceAll("");
    }

    private static TableId toTableId(Table table, DatabaseDialect dialect) {
        String schema = table.getSchemaName();
        if (schema == null || schema.isBlank()) {
            schema = dialect.defaultSchema();
        }
        return TableId.of(schema, cleanIdentifier(table.getName()));
    }

    static String cleanIdentifier(String raw) {
        if (raw == null) return null;
        String s = raw.trim();
        if (s.length() >= 2) {
            char f = s.charAt(0), l = s.charAt(s.length() - 1);
            if ((f == '"' && l == '"') || (f == '`' && l == '`') || (f == '[' && l == ']')) {
                return s.substring(1, s.length() - 1).trim();
            }
        }
        return s;
    }

    private static Integer tryParseInt(String s) {
        if (s == null) return null;
        try {
            return Integer.parseInt(s.trim());
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static String tableColKey(TableId tableId, String colName) {
        return tableId.canonicalKey() + "::" + colName.toUpperCase(Locale.ROOT);
    }

    private static String abbreviate(String s) {
        String singleLine = s.replaceAll("\\s+", " ");
        return singleLine.length() <= 120 ? singleLine : singleLine.substring(0, 120) + "...";
    }

    private record ColumnFlags(boolean identity, boolean computed, boolean temporal) {}

    private static final class MutableTable {
        final TableId id;
        final List<ColumnDef> columns = new ArrayList<>();
        final List<String> primaryKeyColumns = new ArrayList<>();
        final List<UniqueConstraintDef> uniqueConstraints = new ArrayList<>();
        final List<ForeignKeyDef> foreignKeys = new ArrayList<>();
        final List<CheckConstraintDef> checkConstraints = new ArrayList<>();
        final List<ExclusionConstraintDef> exclusionConstraints = new ArrayList<>();

        MutableTable(TableId id) {
            this.id = id;
        }

        void markColumnsNotNull(List<String> colNames) {
            Set<String> targets = new HashSet<>();
            colNames.forEach(c -> targets.add(c.toUpperCase(Locale.ROOT)));
            for (int i = 0; i < columns.size(); i++) {
                ColumnDef c = columns.get(i);
                if (targets.contains(c.name().toUpperCase(Locale.ROOT)) && c.nullable()) {
                    columns.set(i, new ColumnDef(
                            c.name(), c.rawSqlType(), c.logicalType(), c.length(), c.precision(), c.scale(),
                            false, c.defaultExpression(), c.identity(), c.computed(), c.temporal(), c.typeSpec()
                    ));
                }
            }
        }

        TableDef toTableDef() {
            List<UniqueConstraintDef> allUnique = new ArrayList<>(uniqueConstraints);
            if (!primaryKeyColumns.isEmpty()) {
                allUnique.addFirst(new UniqueConstraintDef("PK_" + id.name(), primaryKeyColumns, true));
            }
            return new TableDef(id, columns, primaryKeyColumns, allUnique, foreignKeys, checkConstraints, exclusionConstraints);
        }
    }
}
