package dev.sdg.exporters;

import dev.sdg.core.dialect.DatabaseDialect;
import dev.sdg.core.dialect.DialectId;
import dev.sdg.core.dialect.DialectRegistry;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.TableDef;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Package-private JDBC metadata inspection, URL token extraction, and dialect error helpers
 * supporting {@link TargetSchemaProvisioner}.
 */
final class TargetSchemaProvisionSupport {

    static final String DEFAULT_TARGET_TOKEN = "TARGET";

    private static final Pattern ORACLE_CROSS_SCHEMA_FK = Pattern.compile(
            "^ALTER\\s+TABLE\\s+\"([^\"]+)\"\\.\"[^\"]+\"\\s+.*?\\s+REFERENCES\\s+(\"(?<tgtSchema>[^\"]+)\"\\.\"[^\"]+\")\\s*\\(",
            Pattern.CASE_INSENSITIVE
    );

    private TargetSchemaProvisionSupport() {}

    /**
     * Oracle requires the child table's owner schema to hold explicit {@code REFERENCES} privilege
     * on the parent table before adding a cross-schema foreign key. Best-effort executes the grant
     * (and ignores insufficient-privilege errors when the caller is non-DBA and grants already exist).
     */
    static Optional<String> buildOracleCrossSchemaGrant(String fkSql) {
        if (fkSql == null) {
            return Optional.empty();
        }
        Matcher m = ORACLE_CROSS_SCHEMA_FK.matcher(fkSql.trim());
        if (!m.find()) {
            return Optional.empty();
        }
        String srcSchema = m.group(1);
        String tgtQualified = m.group(2);
        String tgtSchema = m.group("tgtSchema");
        if (srcSchema.equalsIgnoreCase(tgtSchema)) {
            return Optional.empty();
        }
        return Optional.of("GRANT REFERENCES ON " + tgtQualified + " TO \"" + srcSchema.replace("\"", "\"\"") + "\"");
    }

    static void applyOracleCrossSchemaGrantIfNeeded(Statement st, DialectType dialect, String fkSql) {
        applyOracleCrossSchemaGrantIfNeeded(st, DialectId.from(dialect), fkSql);
    }

    static void applyOracleCrossSchemaGrantIfNeeded(Statement st, DialectId dialect, String fkSql) {
        if (!DialectId.ORACLE.equals(dialect)) {
            return;
        }
        buildOracleCrossSchemaGrant(fkSql).ifPresent(grantSql -> {
            try {
                st.execute(grantSql);
            } catch (SQLException ignored) {
                // Non-DBA callers may already have pre-granted REFERENCES; let the subsequent ALTER TABLE decide.
            }
        });
    }

    static Set<String> loadExistingSchemasUpper(
            Connection targetConn, DialectType dialectType
    ) throws SQLException {
        return loadExistingSchemasUpper(targetConn, DialectId.from(dialectType));
    }

    static Set<String> loadExistingSchemasUpper(
            Connection targetConn, DialectId dialectId
    ) throws SQLException {
        DatabaseMetaData md = targetConn.getMetaData();
        Set<String> schemas = new HashSet<>();
        try (ResultSet rs = md.getSchemas()) {
            while (rs.next()) {
                String name = rs.getString("TABLE_SCHEM");
                if (name != null && !name.isBlank()) {
                    schemas.add(name.toUpperCase(Locale.ROOT));
                }
            }
        }
        if (DialectRegistry.get(dialectId).capabilities().catalogIsSchema()) {
            try (ResultSet rs = md.getCatalogs()) {
                while (rs.next()) {
                    String name = rs.getString("TABLE_CAT");
                    if (name != null && !name.isBlank()) {
                        schemas.add(name.toUpperCase(Locale.ROOT));
                    }
                }
            }
        }
        return schemas;
    }

    static Set<String> inspectLiveColumns(
            Connection targetConn, DialectType dialectType, TableDef table
    ) throws SQLException {
        return inspectLiveColumns(targetConn, DialectId.from(dialectType), table);
    }

    static Set<String> inspectLiveColumns(
            Connection targetConn, DialectId dialectId, TableDef table
    ) throws SQLException {
        DatabaseMetaData md = targetConn.getMetaData();
        String defaultCatalog = targetConn.getCatalog();
        String defaultSchema = safeGetSchema(targetConn);
        String schema = table.id().schema();
        String name = table.id().name();
        boolean isMySql = DialectRegistry.get(dialectId).capabilities().catalogIsSchema();
        Set<String> cols = new HashSet<>();

        if (isMySql && schema != null) {
            collectColumns(md, schema, null, name, schema, defaultSchema, name, true, cols);
        }
        if (cols.isEmpty()) {
            collectColumns(md, defaultCatalog, schema != null ? schema : defaultSchema, name,
                    schema, defaultSchema, name, isMySql, cols);
        }
        if (cols.isEmpty() && schema != null) {
            collectColumns(md, isMySql ? schema : null, schema.toUpperCase(Locale.ROOT), name.toUpperCase(Locale.ROOT),
                    schema, defaultSchema, name, isMySql, cols);
        }
        if (cols.isEmpty()) {
            String lowerSch = schema != null ? schema.toLowerCase(Locale.ROOT)
                    : (defaultSchema != null ? defaultSchema.toLowerCase(Locale.ROOT) : null);
            collectColumns(md, isMySql ? (schema != null ? schema : defaultCatalog) : null, lowerSch,
                    name.toLowerCase(Locale.ROOT), schema, defaultSchema, name, isMySql, cols);
        }
        if (cols.isEmpty() && schema == null) {
            collectColumns(md, defaultCatalog, defaultSchema, name.toUpperCase(Locale.ROOT),
                    null, defaultSchema, name, isMySql, cols);
        }
        return cols;
    }

    private static String safeGetSchema(Connection conn) {
        try {
            String s = conn.getSchema();
            return (s == null || s.isBlank()) ? null : s;
        } catch (SQLException | AbstractMethodError | RuntimeException e) {
            return null;
        }
    }

    private static void collectColumns(
            DatabaseMetaData md, String catalog, String schemaPattern, String tablePattern,
            String expectedSchema, String connDefaultSchema, String expectedTable, boolean isMySql, Set<String> out
    ) throws SQLException {
        try (ResultSet rs = md.getColumns(catalog, schemaPattern, tablePattern, "%")) {
            while (rs.next()) {
                String rowTable = rs.getString("TABLE_NAME");
                if (rowTable == null || !expectedTable.equalsIgnoreCase(rowTable)) {
                    continue;
                }
                if (expectedSchema != null) {
                    boolean matches = expectedSchema.equalsIgnoreCase(rs.getString("TABLE_SCHEM"))
                            || (isMySql && expectedSchema.equalsIgnoreCase(rs.getString("TABLE_CAT")));
                    if (!matches) {
                        continue;
                    }
                } else {
                    if (isMySql && catalog != null && !catalog.isBlank()) {
                        String rowCat = rs.getString("TABLE_CAT");
                        if (rowCat != null && !rowCat.isBlank() && !catalog.equalsIgnoreCase(rowCat)) {
                            continue;
                        }
                    }
                    if (connDefaultSchema != null) {
                        String rowSchem = rs.getString("TABLE_SCHEM");
                        if (rowSchem != null && !rowSchem.isBlank() && !connDefaultSchema.equalsIgnoreCase(rowSchem)) {
                            continue;
                        }
                    }
                }
                String colName = rs.getString("COLUMN_NAME");
                if (colName != null && !colName.isBlank()) {
                    out.add(colName.toUpperCase(Locale.ROOT));
                }
            }
        }
    }

    static List<String> findMissingColumns(TableDef table, Set<String> liveCols) {
        List<String> warnings = new ArrayList<>();
        for (ColumnDef col : table.generatableColumns()) {
            if (!liveCols.contains(col.name().toUpperCase(Locale.ROOT))) {
                warnings.add("Table '" + table.id().sqlName()
                        + "' already exists but is missing expected column '" + col.name()
                        + "' (left untouched in CREATE_MISSING mode).");
            }
        }
        return warnings;
    }

    static List<String> filterExistingSchemas(
            DialectType type, DatabaseDialect dialect, List<TableDef> tables,
            List<String> schemaStatements, Set<String> existingSchemasUpper
    ) {
        return filterExistingSchemas(DialectId.from(type), dialect, tables, schemaStatements, existingSchemasUpper);
    }

    static List<String> filterExistingSchemas(
            DialectId dialectId, DatabaseDialect dialect, List<TableDef> tables,
            List<String> schemaStatements, Set<String> existingSchemasUpper
    ) {
        if (schemaStatements.isEmpty()) {
            return List.of();
        }
        Map<String, String> distinct = new LinkedHashMap<>();
        for (TableDef table : tables) {
            String schema = table.id().schema();
            if (schema != null && !isDefaultSchema(dialectId, dialect, schema)) {
                distinct.putIfAbsent(schema.toUpperCase(Locale.ROOT), schema);
            }
        }
        List<String> keys = new ArrayList<>(distinct.keySet());
        if (keys.size() != schemaStatements.size()) {
            return schemaStatements;
        }
        List<String> filtered = new ArrayList<>(schemaStatements.size());
        for (int i = 0; i < schemaStatements.size(); i++) {
            if (!existingSchemasUpper.contains(keys.get(i))) {
                filtered.add(schemaStatements.get(i));
            }
        }
        return filtered;
    }

    private static boolean isDefaultSchema(DialectId dialectId, DatabaseDialect dialect, String schema) {
        String defaultSchema = dialect.defaultSchema();
        return (defaultSchema != null && defaultSchema.equalsIgnoreCase(schema))
                || ((DialectId.DB2_LUW.equals(dialectId) || DialectId.DB2_ZOS.equals(dialectId))
                && "SYSIBM".equalsIgnoreCase(schema));
    }

    static void appendTableFkStatements(
            DatabaseDialect dialect, TableDef table, List<String> allFkStmts, List<String> target
    ) {
        String prefix = "ALTER TABLE " + dialect.formatTableName(table.id()) + " ";
        for (String fkSql : allFkStmts) {
            if (fkSql.startsWith(prefix)) {
                target.add(fkSql);
            }
        }
    }

    static String findMatchingProtectedPattern(String jdbcUrl, List<String> patterns) {
        for (String rawPattern : patterns) {
            if (Pattern.compile(rawPattern).matcher(jdbcUrl).find()) {
                return rawPattern;
            }
        }
        return null;
    }

    static boolean isIgnorableDropError(DialectType dialect, SQLException e) {
        return isIgnorableDropError(DialectId.from(dialect), e);
    }

    static boolean isIgnorableDropError(DialectId dialect, SQLException e) {
        if (!DialectId.DB2_LUW.equals(dialect) && !DialectId.DB2_ZOS.equals(dialect)
                && !DialectId.ORACLE.equals(dialect)) {
            return false;
        }
        String sqlState = e.getSQLState();
        int code = e.getErrorCode();
        if ("42704".equals(sqlState) || "42S02".equals(sqlState) || code == -204 || code == 942) {
            return true;
        }
        String lower = e.getMessage() == null ? "" : e.getMessage().toLowerCase(Locale.ROOT);
        return lower.contains("does not exist") || lower.contains("not found") || lower.contains("undefined name");
    }

    static String extractDatabaseToken(String jdbcUrl) {
        if (jdbcUrl == null || jdbcUrl.isBlank()) {
            return DEFAULT_TARGET_TOKEN;
        }
        String url = jdbcUrl.trim();
        String lower = url.toLowerCase(Locale.ROOT);
        String candidate;
        if (lower.startsWith("jdbc:sqlserver:")) {
            candidate = extractPropertyValue(url, "databasename", "database");
        } else if (lower.startsWith("jdbc:h2:")) {
            candidate = extractH2Token(url.substring("jdbc:h2:".length()));
        } else if (lower.startsWith("jdbc:oracle:")) {
            candidate = extractOracleToken(url);
        } else {
            candidate = extractSlashDatabaseToken(url, lower.startsWith("jdbc:db2:"));
        }
        return (candidate == null || candidate.isBlank()) ? DEFAULT_TARGET_TOKEN : candidate.trim();
    }

    private static String extractPropertyValue(String url, String... keys) {
        for (String part : url.split(";")) {
            int eq = part.indexOf('=');
            if (eq <= 0) {
                continue;
            }
            String key = part.substring(0, eq).trim().toLowerCase(Locale.ROOT);
            for (String candidate : keys) {
                if (candidate.equals(key)) {
                    return part.substring(eq + 1).trim();
                }
            }
        }
        return null;
    }

    private static String extractH2Token(String rest) {
        String cut = cutAt(rest, ';', '?');
        if (cut.toLowerCase(Locale.ROOT).startsWith("mem:")) {
            return cut.substring(4);
        }
        int slash = cut.lastIndexOf('/');
        if (slash >= 0) {
            return cut.substring(slash + 1);
        }
        int colon = cut.lastIndexOf(':');
        return colon >= 0 ? cut.substring(colon + 1) : cut;
    }

    private static String extractOracleToken(String url) {
        if (url.indexOf('(') >= 0) {
            String svc = extractParenthesizedValue(url, "service_name");
            return svc != null ? svc : extractParenthesizedValue(url, "sid");
        }
        int at = url.lastIndexOf('@');
        if (at < 0) {
            return null;
        }
        String afterAt = cutAt(url.substring(at + 1), '?', ';');
        if (afterAt.startsWith("//")) {
            afterAt = afterAt.substring(2);
        }
        int slash = afterAt.indexOf('/');
        if (slash >= 0) {
            return afterAt.substring(slash + 1);
        }
        int hostEnd = afterAt.startsWith("[") ? afterAt.indexOf(']') + 1 : 0;
        int firstColon = afterAt.indexOf(':', hostEnd);
        int lastColon = afterAt.lastIndexOf(':');
        return (firstColon >= 0 && lastColon > firstColon) ? afterAt.substring(lastColon + 1) : null;
    }

    private static String extractParenthesizedValue(String url, String key) {
        int idx = url.toLowerCase(Locale.ROOT).indexOf(key + "=");
        if (idx < 0) {
            return null;
        }
        int start = idx + key.length() + 1;
        int end = url.indexOf(')', start);
        return end > start ? url.substring(start, end).trim() : null;
    }

    private static String extractSlashDatabaseToken(String url, boolean stopAtColon) {
        int ss = url.indexOf("//");
        if (ss < 0) {
            return null;
        }
        int slash = url.indexOf('/', ss + 2);
        if (slash < 0 || slash == url.length() - 1) {
            return null;
        }
        String tail = stopAtColon
                ? cutAt(url.substring(slash + 1), '?', ';', ':')
                : cutAt(url.substring(slash + 1), '?', ';');
        while (tail.endsWith("/")) {
            tail = tail.substring(0, tail.length() - 1);
        }
        int lastSlash = tail.lastIndexOf('/');
        return lastSlash >= 0 ? tail.substring(lastSlash + 1) : tail;
    }

    private static String cutAt(String s, char... delimiters) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            for (char d : delimiters) {
                if (c == d) {
                    return s.substring(0, i);
                }
            }
        }
        return s;
    }
}
