package dev.sdg.core.parser;

import dev.sdg.core.dialect.DatabaseDialect;
import dev.sdg.core.schema.ExclusionConstraintDef;
import dev.sdg.core.schema.TableId;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Balanced-parenthesis pre-scanner extracting and stripping PostgreSQL {@code EXCLUDE USING gist}
 * temporal exclusion clauses from {@code CREATE TABLE} and {@code ALTER TABLE} statements before
 * JSqlParser AST parsing.
 */
final class ExclusionConstraintExtractor {

    private static final Pattern CREATE_TABLE_HDR = Pattern.compile(
            "(?i)\\bCREATE\\s+TABLE\\s+(?:IF\\s+NOT\\s+EXISTS\\s+)?(?<tbl>(?:[\\[\\]\"`\\w]+\\s*\\.\\s*)?[\\[\\]\"`\\w]+)\\s*\\(");
    private static final Pattern ALTER_TABLE_HDR = Pattern.compile(
            "(?i)\\bALTER\\s+TABLE\\s+(?:IF\\s+EXISTS\\s+)?(?:ONLY\\s+)?(?<tbl>(?:[\\[\\]\"`\\w]+\\s*\\.\\s*)?[\\[\\]\"`\\w]+)\\b");
    private static final Pattern EXCLUDE_CLAUSE_START = Pattern.compile(
            "(?i)(?:CONSTRAINT\\s+(?<cname>[\\[\\]\"`\\w]+)\\s+)?EXCLUDE\\s+(?:USING\\s+\\w+\\s*)?\\(");
    private static final Pattern ALTER_ADD_EXCLUDE = Pattern.compile(
            "(?i)\\bADD\\s+(?:CONSTRAINT\\s+(?<cname>[\\[\\]\"`\\w]+)\\s+)?EXCLUDE\\s+(?:USING\\s+\\w+\\s*)?\\(");
    private static final Pattern RANGE_CALL = Pattern.compile(
            "(?i)\\b(?:daterange|tsrange|tstzrange)\\s*\\(\\s*([^,()]+)\\s*,\\s*([^,()]+)(?:\\s*,\\s*[^()]+)?\\)");
    private static final Pattern PARTITION_ITEM = Pattern.compile(
            "(?i)^(?<col>[\\[\\]\"`\\w]+)\\s+WITH\\s+=$");

    record ExtractionResult(String cleanedSql, Map<TableId, List<ExclusionConstraintDef>> constraintsByTable) {}

    private ExclusionConstraintExtractor() {}

    static ExtractionResult extractAndStrip(String sql, DatabaseDialect dialect) {
        if (sql == null || sql.isBlank() || !sql.toUpperCase(Locale.ROOT).contains("EXCLUDE")) {
            return new ExtractionResult(sql, Map.of());
        }
        Map<TableId, List<ExclusionConstraintDef>> byTable = new LinkedHashMap<>();
        String afterCreate = processCreateTables(sql, dialect, byTable);
        String afterAlter = processAlterTables(afterCreate, dialect, byTable);
        return new ExtractionResult(afterAlter, byTable);
    }

    private static String processCreateTables(
            String sql, DatabaseDialect dialect, Map<TableId, List<ExclusionConstraintDef>> byTable
    ) {
        StringBuilder out = new StringBuilder(sql.length());
        int cursor = 0;
        Matcher hm = CREATE_TABLE_HDR.matcher(sql);
        while (hm.find()) {
            int openParen = hm.end() - 1;
            int closeParen = DdlSchemaParser.findMatchingParen(sql, openParen);
            if (closeParen <= openParen) continue;

            out.append(sql, cursor, openParen + 1);
            String tblRaw = hm.group("tbl").replaceAll("\\s*\\.\\s*", ".");
            TableId tableId = TableId.parse(tblRaw, dialect.defaultSchema());
            String body = sql.substring(openParen + 1, closeParen);
            String cleanedBody = stripCreateTableExcludes(body, tableId, byTable);
            out.append(cleanedBody).append(')');
            cursor = closeParen + 1;
        }
        out.append(sql, cursor, sql.length());
        return out.toString();
    }

    private static String stripCreateTableExcludes(
            String body, TableId tableId, Map<TableId, List<ExclusionConstraintDef>> byTable
    ) {
        List<String> items = DdlSchemaParser.splitTopLevelComma(body);
        List<String> kept = new ArrayList<>(items.size());
        for (String item : items) {
            String trimmed = item.trim();
            Matcher em = EXCLUDE_CLAUSE_START.matcher(trimmed);
            if (em.find() && em.start() == 0) {
                int open = em.end() - 1;
                int close = DdlSchemaParser.findMatchingParen(trimmed, open);
                if (close > open) {
                    String constraintName = DdlSchemaParser.cleanIdentifier(em.group("cname"));
                    String inner = trimmed.substring(open + 1, close);
                    ExclusionConstraintDef def = parseInner(constraintName, inner);
                    if (def != null) {
                        byTable.computeIfAbsent(tableId, _ -> new ArrayList<>()).add(def);
                        continue;
                    }
                }
            }
            kept.add(item);
        }
        return String.join(",", kept);
    }

    private static String processAlterTables(
            String sql, DatabaseDialect dialect, Map<TableId, List<ExclusionConstraintDef>> byTable
    ) {
        List<String> statements = splitStatements(sql);
        List<String> keptStmts = new ArrayList<>(statements.size());
        for (String stmt : statements) {
            String trimmed = stmt.trim();
            if (trimmed.isEmpty()) continue;
            if (!trimmed.toUpperCase(Locale.ROOT).contains("EXCLUDE")) {
                keptStmts.add(stmt);
                continue;
            }
            Matcher ah = ALTER_TABLE_HDR.matcher(trimmed);
            if (!ah.find()) {
                keptStmts.add(stmt);
                continue;
            }
            String tblRaw = ah.group("tbl").replaceAll("\\s*\\.\\s*", ".");
            TableId tableId = TableId.parse(tblRaw, dialect.defaultSchema());
            String rest = trimmed.substring(ah.end());
            List<String> clauses = DdlSchemaParser.splitTopLevelComma(rest);
            List<String> keptClauses = new ArrayList<>(clauses.size());
            for (String clause : clauses) {
                String ct = clause.trim();
                Matcher am = ALTER_ADD_EXCLUDE.matcher(ct);
                if (am.find() && am.start() == 0) {
                    int open = am.end() - 1;
                    int close = DdlSchemaParser.findMatchingParen(ct, open);
                    if (close > open) {
                        String cname = DdlSchemaParser.cleanIdentifier(am.group("cname"));
                        ExclusionConstraintDef def = parseInner(cname, ct.substring(open + 1, close));
                        if (def != null) {
                            byTable.computeIfAbsent(tableId, _ -> new ArrayList<>()).add(def);
                            continue;
                        }
                    }
                }
                keptClauses.add(clause);
            }
            if (!keptClauses.isEmpty()) {
                keptStmts.add(trimmed.substring(0, ah.end()) + " " + String.join(",", keptClauses));
            }
        }
        return String.join(";\n", keptStmts);
    }

    private static ExclusionConstraintDef parseInner(String constraintName, String inner) {
        List<String> parts = DdlSchemaParser.splitTopLevelComma(inner);
        List<String> partitionCols = new ArrayList<>();
        String startCol = null;
        String endCol = null;
        String rangeExpr = null;

        for (String rawPart : parts) {
            String part = rawPart.trim();
            if (part.isEmpty()) continue;
            Matcher pm = PARTITION_ITEM.matcher(part);
            if (pm.matches()) {
                String col = DdlSchemaParser.cleanIdentifier(pm.group("col"));
                if (col != null && !col.isBlank()) {
                    partitionCols.add(col);
                }
                continue;
            }
            Matcher rm = RANGE_CALL.matcher(part);
            if (rm.find()) {
                startCol = DdlSchemaParser.cleanIdentifier(rm.group(1));
                endCol = DdlSchemaParser.cleanIdentifier(rm.group(2));
                rangeExpr = rm.group(0).trim();
            }
        }
        if (startCol == null || endCol == null) {
            return null;
        }
        String name = (constraintName != null && !constraintName.isBlank())
                ? constraintName
                : "EXCL_" + startCol + "_" + endCol;
        return new ExclusionConstraintDef(name, partitionCols, startCol, endCol, rangeExpr);
    }

    private static List<String> splitStatements(String sql) {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean inQuote = false;
        for (int i = 0; i < sql.length(); i++) {
            char c = sql.charAt(i);
            if (c == '\'') {
                inQuote = !inQuote;
                cur.append(c);
            } else if (c == ';' && !inQuote) {
                out.add(cur.toString());
                cur.setLength(0);
            } else {
                cur.append(c);
            }
        }
        if (!cur.isEmpty()) out.add(cur.toString());
        return out;
    }
}
