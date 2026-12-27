package dev.sdg.core.parser;

import dev.sdg.core.dialect.ClickHouseDialect;
import dev.sdg.core.dialect.DatabaseDialect;
import dev.sdg.core.schema.ColumnTypeSpec;
import dev.sdg.core.schema.LogicalType;
import dev.sdg.core.schema.TableId;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pre-scans raw {@code CREATE TABLE} column definitions for complex types ({@code ARRAY},
 * {@code STRUCT}/{@code ROW}/{@code Tuple}, {@code JSONB}, {@code VECTOR}) and normalizes
 * dialect-specific type syntax into JSqlParser-compatible placeholders.
 */
final class DdlComplexTypeScanner {

    private static final Pattern CREATE_TABLE_HEADER = Pattern.compile(
            "(?i)CREATE\\s+TABLE\\s+(?:IF\\s+NOT\\s+EXISTS\\s+)?(?<tbl>(?:[\\[\\]\"`\\w]+\\.)?[\\[\\]\"`\\w]+)\\s*\\(");
    private static final Pattern VECTOR_DIM = Pattern.compile(
            "(?i)^(?:VECTOR|HALFVEC|SPARSEVEC)\\s*\\(\\s*(\\d+)\\s*\\)$");
    private static final Pattern BRACKET_VECTOR = Pattern.compile(
            "(?i)^(FLOAT|DOUBLE|REAL|FLOAT32|FLOAT64)\\s*\\[\\s*(\\d+)\\s*]$");
    private static final Pattern TRAILING_CONSTRAINT = Pattern.compile(
            "(?i)\\s+(?:NOT\\s+NULL|NULL|DEFAULT\\b|PRIMARY\\s+KEY\\b|UNIQUE\\b|CHECK\\s*\\(|REFERENCES\\b|GENERATED\\b|CONSTRAINT\\b|AUTO_INCREMENT\\b|IDENTITY\\b|COMMENT\\b|COLLATE\\b)");

    record ScannedColumnType(String rawSqlType, LogicalType logicalType, ColumnTypeSpec typeSpec) {}

    record ScanResult(String normalizedDdl, Map<String, ScannedColumnType> complexTypes) {}

    private DdlComplexTypeScanner() {}

    static ScanResult scanAndNormalize(String ddl, DatabaseDialect dialect) {
        if (ddl == null || ddl.isBlank()) {
            return new ScanResult("", Map.of());
        }
        Map<String, ScannedColumnType> scanned = new HashMap<>();
        StringBuilder out = new StringBuilder(ddl.length());
        Matcher header = CREATE_TABLE_HEADER.matcher(ddl);
        int cursor = 0;

        while (header.find()) {
            TableId tableId = TableId.parse(header.group("tbl"), dialect.defaultSchema());
            int bodyStart = header.end();
            int bodyEnd = findMatchingParen(ddl, bodyStart - 1);
            if (bodyEnd <= bodyStart) {
                continue;
            }
            out.append(ddl, cursor, bodyStart);
            String body = ddl.substring(bodyStart, bodyEnd);
            List<String> items = splitTopLevelComma(body);
            for (int i = 0; i < items.size(); i++) {
                if (i > 0) out.append(',');
                String item = items.get(i);
                String rewritten = inspectAndNormalizeItem(item, tableId, dialect, scanned);
                out.append(rewritten);
            }
            cursor = bodyEnd;
        }
        out.append(ddl, cursor, ddl.length());
        return new ScanResult(out.toString(), scanned);
    }

    private static String inspectAndNormalizeItem(
            String item,
            TableId tableId,
            DatabaseDialect dialect,
            Map<String, ScannedColumnType> scanned
    ) {
        String trimmed = item.trim();
        if (trimmed.isEmpty()) return item;
        String upper = trimmed.toUpperCase(Locale.ROOT);
        if (upper.startsWith("CONSTRAINT ") || upper.startsWith("PRIMARY KEY")
                || upper.startsWith("FOREIGN KEY") || upper.startsWith("UNIQUE")
                || upper.startsWith("CHECK") || upper.startsWith("PERIOD ")
                || upper.startsWith("INDEX ") || upper.startsWith("KEY ")
                || upper.startsWith("FAMILY ") || upper.startsWith("EXCLUDE ")) {
            return item;
        }
        int ws = findFirstWhitespaceOutsideQuotes(trimmed);
        if (ws <= 0) return item;

        String rawColToken = trimmed.substring(0, ws);
        String colName = DdlSchemaParser.cleanIdentifier(rawColToken);
        String rest = trimmed.substring(ws).trim();
        if (rest.isEmpty()) return item;

        String typePart = extractTypeExpression(rest);
        if (typePart.isEmpty()) return item;

        ScannedColumnType detected = parseComplexType(typePart, dialect);
        if (detected == null) {
            return item;
        }
        scanned.put(tableColKey(tableId, colName), detected);
        if (detected.typeSpec().kind() == ColumnTypeSpec.Kind.JSONB) {
            return item;
        }

        String trailing = rest.substring(typePart.length());
        int leadingSpaces = item.indexOf(trimmed);
        String prefix = leadingSpaces > 0 ? item.substring(0, leadingSpaces) : "";
        return prefix + rawColToken + " TEXT" + trailing;
    }

    static ScannedColumnType parseComplexType(String rawType, DatabaseDialect dialect) {
        if (rawType == null || rawType.isBlank()) return null;
        String unwrapped = ClickHouseDialect.unwrapClickHouseModifiers(rawType.trim());
        String upper = unwrapped.toUpperCase(Locale.ROOT);

        if (upper.equals("JSONB")) {
            return new ScannedColumnType(unwrapped, LogicalType.JSON, ColumnTypeSpec.jsonb());
        }
        Matcher vecDim = VECTOR_DIM.matcher(unwrapped);
        if (vecDim.matches() || upper.equals("VECTOR")) {
            int dims = vecDim.matches() ? Integer.parseInt(vecDim.group(1)) : 128;
            return new ScannedColumnType(unwrapped, LogicalType.VECTOR, ColumnTypeSpec.vector(dims, "FLOAT"));
        }
        Matcher bracketVec = BRACKET_VECTOR.matcher(unwrapped);
        if (bracketVec.matches()) {
            int dims = Integer.parseInt(bracketVec.group(2));
            return new ScannedColumnType(unwrapped, LogicalType.VECTOR,
                    ColumnTypeSpec.vector(dims, bracketVec.group(1).toUpperCase(Locale.ROOT)));
        }
        if (upper.startsWith("ARRAY(") && (upper.contains("FLOAT32") || upper.contains("FLOAT64"))) {
            String elem = upper.contains("FLOAT64") ? "FLOAT64" : "FLOAT32";
            return new ScannedColumnType(unwrapped, LogicalType.VECTOR, ColumnTypeSpec.vector(128, elem));
        }
        if (upper.endsWith("[]") || upper.startsWith("ARRAY<") || upper.startsWith("ARRAY(")
                || upper.equals("ARRAY") || upper.startsWith("LIST<") || upper.equals("LIST")) {
            ColumnTypeSpec elemSpec = parseArrayElement(unwrapped, dialect);
            return new ScannedColumnType(unwrapped, LogicalType.ARRAY, ColumnTypeSpec.array(elemSpec));
        }
        if (upper.startsWith("STRUCT<") || upper.startsWith("STRUCT(") || upper.equals("STRUCT")
                || upper.startsWith("ROW(") || upper.startsWith("TUPLE(")) {
            List<ColumnTypeSpec.StructField> fields = parseStructFields(unwrapped, dialect);
            return new ScannedColumnType(unwrapped, LogicalType.STRUCT, ColumnTypeSpec.struct(fields));
        }
        return null;
    }

    static ColumnTypeSpec parseTypeSpec(String rawType, DatabaseDialect dialect) {
        ScannedColumnType complex = parseComplexType(rawType, dialect);
        if (complex != null) {
            return complex.typeSpec();
        }
        LogicalType lt = dialect.mapSqlType(rawType);
        return ColumnTypeSpec.deriveFrom(lt, rawType);
    }

    private static ColumnTypeSpec parseArrayElement(String rawType, DatabaseDialect dialect) {
        String trimmed = rawType.trim();
        if (trimmed.endsWith("[]")) {
            String inner = trimmed.substring(0, trimmed.length() - 2).trim();
            return parseTypeSpec(inner, dialect);
        }
        int openAngle = trimmed.indexOf('<');
        int openParen = trimmed.indexOf('(');
        if (openAngle > 0 && trimmed.endsWith(">")) {
            return parseTypeSpec(trimmed.substring(openAngle + 1, trimmed.length() - 1).trim(), dialect);
        }
        if (openParen > 0 && trimmed.endsWith(")")) {
            return parseTypeSpec(trimmed.substring(openParen + 1, trimmed.length() - 1).trim(), dialect);
        }
        return ColumnTypeSpec.scalar(LogicalType.STRING);
    }

    private static List<ColumnTypeSpec.StructField> parseStructFields(String rawType, DatabaseDialect dialect) {
        String trimmed = rawType.trim();
        int openAngle = trimmed.indexOf('<');
        int openParen = trimmed.indexOf('(');
        String inner = "";
        if (openAngle > 0 && trimmed.endsWith(">")) {
            inner = trimmed.substring(openAngle + 1, trimmed.length() - 1).trim();
        } else if (openParen > 0 && trimmed.endsWith(")")) {
            inner = trimmed.substring(openParen + 1, trimmed.length() - 1).trim();
        }
        if (inner.isEmpty()) return List.of();

        List<ColumnTypeSpec.StructField> fields = new ArrayList<>();
        List<String> parts = splitTopLevelComma(inner);
        for (int i = 0; i < parts.size(); i++) {
            String part = parts.get(i).trim();
            if (part.isEmpty()) continue;
            int colon = part.indexOf(':');
            String fieldName;
            String fieldTypeRaw;
            if (colon > 0 && (part.indexOf(' ') < 0 || colon < part.indexOf(' '))) {
                fieldName = DdlSchemaParser.cleanIdentifier(part.substring(0, colon).trim());
                fieldTypeRaw = part.substring(colon + 1).trim();
            } else {
                int ws = findFirstWhitespaceOutsideQuotes(part);
                if (ws > 0) {
                    fieldName = DdlSchemaParser.cleanIdentifier(part.substring(0, ws).trim());
                    fieldTypeRaw = part.substring(ws).trim();
                } else {
                    fieldName = "f" + (i + 1);
                    fieldTypeRaw = part;
                }
            }
            fields.add(new ColumnTypeSpec.StructField(fieldName, parseTypeSpec(fieldTypeRaw, dialect), true));
        }
        return fields;
    }

    private static String extractTypeExpression(String rest) {
        int paren = 0;
        int angle = 0;
        int bracket = 0;
        boolean inQuote = false;
        int limit = rest.length();

        Matcher m = TRAILING_CONSTRAINT.matcher(rest);
        List<int[]> constraintMatches = new ArrayList<>();
        while (m.find()) {
            constraintMatches.add(new int[]{m.start(), m.end()});
        }

        for (int i = 0; i < rest.length(); i++) {
            char c = rest.charAt(i);
            if (c == '\'') {
                inQuote = !inQuote;
                continue;
            }
            if (inQuote) continue;
            if (c == '(') paren++;
            else if (c == ')' && paren > 0) paren--;
            else if (c == '<') angle++;
            else if (c == '>' && angle > 0) angle--;
            else if (c == '[') bracket++;
            else if (c == ']' && bracket > 0) bracket--;
            if (paren == 0 && angle == 0 && bracket == 0) {
                for (int[] cm : constraintMatches) {
                    if (i == cm[0]) {
                        limit = cm[0];
                        return rest.substring(0, limit).trim();
                    }
                }
            }
        }
        return rest.substring(0, limit).trim();
    }

    static List<String> splitTopLevelComma(String body) {
        List<String> items = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        int parenDepth = 0;
        int angleDepth = 0;
        int bracketDepth = 0;
        boolean inQuote = false;
        for (int i = 0; i < body.length(); i++) {
            char c = body.charAt(i);
            if (c == '\'') {
                inQuote = !inQuote;
            } else if (!inQuote) {
                if (c == '(') parenDepth++;
                else if (c == ')' && parenDepth > 0) parenDepth--;
                else if (c == '[') bracketDepth++;
                else if (c == ']' && bracketDepth > 0) bracketDepth--;
                else if (c == '<' && parenDepth == 0 && isGenericTypeOpener(cur)) angleDepth++;
                else if (c == '>' && angleDepth > 0) angleDepth--;
                else if (c == ',' && parenDepth == 0 && angleDepth == 0 && bracketDepth == 0) {
                    items.add(cur.toString());
                    cur.setLength(0);
                    continue;
                }
            }
            cur.append(c);
        }
        if (!cur.isEmpty()) items.add(cur.toString());
        return items;
    }

    private static boolean isGenericTypeOpener(StringBuilder cur) {
        String s = cur.toString().trim().toUpperCase(Locale.ROOT);
        return s.endsWith("ARRAY") || s.endsWith("STRUCT") || s.endsWith("LIST") || s.endsWith("MAP");
    }

    static int findMatchingParen(String text, int openIndex) {
        int depth = 0;
        boolean inQuote = false;
        for (int i = openIndex; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '\'') inQuote = !inQuote;
            else if (!inQuote) {
                if (c == '(') depth++;
                else if (c == ')') {
                    depth--;
                    if (depth == 0) return i;
                }
            }
        }
        return -1;
    }

    private static int findFirstWhitespaceOutsideQuotes(String s) {
        char quoteChar = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (quoteChar != 0) {
                if (c == quoteChar || (quoteChar == '[' && c == ']')) {
                    quoteChar = 0;
                }
            } else if (c == '"' || c == '`' || c == '[') {
                quoteChar = c;
            } else if (Character.isWhitespace(c)) {
                return i;
            }
        }
        return -1;
    }

    static String tableColKey(TableId tableId, String colName) {
        return tableId.canonicalKey() + "::" + colName.toUpperCase(Locale.ROOT);
    }
}
