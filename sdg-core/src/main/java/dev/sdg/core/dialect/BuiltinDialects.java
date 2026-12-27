package dev.sdg.core.dialect;

import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.LogicalType;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Built-in relational {@link DatabaseDialect} implementations for the seven core enterprise dialects.
 */
final class BuiltinDialects {

    private BuiltinDialects() {}

    private static abstract class AbstractDb2Dialect implements DatabaseDialect {
        private static final Pattern WITH_DEFAULT = Pattern.compile("(?i)\\bWITH\\s+DEFAULT\\s+CURRENT\\s+TIMESTAMP\\b");
        private static final Pattern WITH_DEFAULT_VAL = Pattern.compile("(?i)\\bWITH\\s+DEFAULT\\b");
        private static final Pattern FOR_BIT_DATA = Pattern.compile("(?i)\\bFOR\\s+(BIT|SBCS|MIXED)\\s+DATA\\b");
        private static final Pattern GENERATED_IDENTITY = Pattern.compile(
                "(?i)\\bGENERATED\\s+(ALWAYS|BY\\s+DEFAULT)\\s+AS\\s+IDENTITY\\s*(\\([^)]*\\))?");
        private static final Pattern GENERATED_TEMPORAL = Pattern.compile(
                "(?i)\\bGENERATED\\s+(ALWAYS|BY\\s+DEFAULT)\\s+AS\\s+(ROW\\s+BEGIN|ROW\\s+END|TRANSACTION\\s+START\\s+ID)\\b");
        private static final Pattern PERIOD_CLAUSE = Pattern.compile(
                "(?i),\\s*PERIOD\\s+SYSTEM_TIME\\s*\\([^)]*\\)");
        private static final Pattern TIMESTAMP_PRECISION = Pattern.compile("(?i)\\bTIMESTAMP\\s*\\(\\s*\\d+\\s*\\)");
        private static final String DB2_TABLE_OPTION =
                "(?:IN\\s++[\\w.\"]++|CCSID\\s++\\w++|AUDIT\\s++\\w++|DATA\\s++CAPTURE\\s++\\w++"
                        + "|COMPRESS\\s++\\w++|APPEND\\s++\\w++|NOT\\s++VOLATILE|VOLATILE"
                        + "|ORGANIZE\\s++BY\\s++\\w++|DISTRIBUTE\\s++BY\\s*+\\([^)]*+\\)"
                        + "|EDITPROC\\s++\\w++|VALIDPROC\\s++\\w++|OBID\\s++\\d++)";
        private static final Pattern TABLE_TRAILING_OPTIONS = Pattern.compile(
                "(?is)\\)\\s*+" + DB2_TABLE_OPTION + "(?:\\s++" + DB2_TABLE_OPTION + ")*+\\s*+(?=;)");

        @Override
        public String preprocessDdl(String rawDdl) {
            if (rawDdl == null) return "";
            String sql = rawDdl;
            sql = PERIOD_CLAUSE.matcher(sql).replaceAll("");
            sql = GENERATED_TEMPORAL.matcher(sql).replaceAll("");
            sql = GENERATED_IDENTITY.matcher(sql).replaceAll("");
            sql = FOR_BIT_DATA.matcher(sql).replaceAll("");
            sql = WITH_DEFAULT.matcher(sql).replaceAll("DEFAULT CURRENT_TIMESTAMP");
            sql = WITH_DEFAULT_VAL.matcher(sql).replaceAll("DEFAULT");
            sql = TIMESTAMP_PRECISION.matcher(sql).replaceAll("TIMESTAMP");
            sql = TABLE_TRAILING_OPTIONS.matcher(sql).replaceAll(")");
            return sql;
        }

        @Override
        public String formatBooleanLiteral(boolean value) {
            return value ? "1" : "0";
        }
    }

    static final class Db2ZosDialect extends AbstractDb2Dialect {
        private static final DialectCapabilities CAPS = DialectCapabilities.builder()
                .uppercaseCatalog(true)
                .jdbcUrlPrefixes(List.of("jdbc:db2:"))
                .displayName("IBM DB2 z/OS")
                .build();

        @Override public DialectType type() { return DialectType.DB2_ZOS; }
        @Override public DialectCapabilities capabilities() { return CAPS; }

        @Override
        public Optional<String> catalogCheckConstraintQuery() {
            return Optional.of("""
                    SELECT TBOWNER AS TABLE_SCHEMA, TBNAME AS TABLE_NAME,
                           CHECKNAME AS CONSTRAINT_NAME, CHECKCONDITION AS CHECK_CLAUSE
                    FROM SYSIBM.SYSCHECKS
                    """);
        }

        @Override
        public Optional<String> catalogSystemMaintainedColumnsQuery() {
            return Optional.of("""
                    SELECT TBCREATOR AS TABLE_SCHEMA, TBNAME AS TABLE_NAME, NAME AS COLUMN_NAME
                    FROM SYSIBM.SYSCOLUMNS
                    WHERE DEFAULT IN ('E', 'G', 'H', 'I', 'J', 'K', 'Q', 'R', 'S', 'T', 'U', 'V', 'W', 'X')
                       OR HIDDEN = 'I'
                    """);
        }

        @Override
        public Optional<String> catalogRowEstimateQuery() {
            return Optional.of("""
                    SELECT CARDF FROM SYSIBM.SYSTABLES
                    WHERE CREATOR = UPPER(?) AND NAME = UPPER(?)
                    """);
        }
    }

    static final class Db2LuwDialect extends AbstractDb2Dialect {
        private static final DialectCapabilities CAPS = DialectCapabilities.builder()
                .uppercaseCatalog(true)
                .jdbcUrlPrefixes(List.of("jdbc:db2:"))
                .displayName("IBM DB2 LUW")
                .build();

        @Override public DialectType type() { return DialectType.DB2_LUW; }
        @Override public DialectCapabilities capabilities() { return CAPS; }
        @Override public String formatBooleanLiteral(boolean value) { return value ? "TRUE" : "FALSE"; }

        @Override
        public Optional<String> catalogCheckConstraintQuery() {
            return Optional.of("""
                    SELECT TABSCHEMA AS TABLE_SCHEMA, TABNAME AS TABLE_NAME,
                           CONSTNAME AS CONSTRAINT_NAME, TEXT AS CHECK_CLAUSE
                    FROM SYSCAT.CHECKS
                    WHERE TYPE = 'C'
                    """);
        }

        @Override
        public Optional<String> catalogSystemMaintainedColumnsQuery() {
            return Optional.of("""
                    SELECT TABSCHEMA AS TABLE_SCHEMA, TABNAME AS TABLE_NAME, COLNAME AS COLUMN_NAME
                    FROM SYSCAT.COLUMNS
                    WHERE GENERATED = 'A'
                      AND (ROWBEGIN = 'Y' OR ROWEND = 'Y' OR TRANSACTIONSTARTID = 'Y' OR HIDDEN = 'I')
                    """);
        }

        @Override
        public Optional<String> catalogHistoryTablesQuery() {
            return Optional.of("""
                    SELECT TABSCHEMA AS TABLE_SCHEMA, TABNAME AS TABLE_NAME
                    FROM SYSCAT.TABLES
                    WHERE TEMPORALTYPE = 'H'
                    """);
        }

        @Override
        public Optional<String> catalogRowEstimateQuery() {
            return Optional.of("""
                    SELECT CARD FROM SYSCAT.TABLES
                    WHERE TABSCHEMA = UPPER(?) AND TABNAME = UPPER(?)
                    """);
        }
    }

    static final class SqlServerDialect implements DatabaseDialect {
        private static final DialectCapabilities CAPS = DialectCapabilities.builder()
                .identifierQuotes("[", "]")
                .jdbcUrlPrefixes(List.of("jdbc:sqlserver:"))
                .displayName("SQL Server")
                .build();

        private static final Pattern GO_BATCH = Pattern.compile("(?im)^\\s*GO\\s*$");
        private static final Pattern BRACKET_IDENT = Pattern.compile("\\[([^\\]]+)]");
        private static final Pattern IDENTITY_CLAUSE = Pattern.compile("(?i)\\bIDENTITY\\s*\\(\\s*\\d+\\s*,\\s*\\d+\\s*\\)");
        private static final Pattern CLUSTERED_KEYWORD = Pattern.compile("(?i)\\b(NONCLUSTERED|CLUSTERED)\\b");
        private static final Pattern NAMED_DEFAULT = Pattern.compile("(?i)\\bCONSTRAINT\\s+(?:\\[[^\\]]+]|\"[^\"]+\"|\\w+)\\s+DEFAULT\\b");
        private static final Pattern COMPUTED_COL = Pattern.compile(
                "(?i)(?<col>\\[[^\\]]+]|\"[^\"]+\"|\\w+)\\s+AS\\s+\\([^)]+\\)(?:\\s+PERSISTED)?(?:\\s+NOT\\s+NULL|\\s+NULL)?");
        private static final Pattern ON_FILEGROUP = Pattern.compile("(?i)\\)\\s*ON\\s+(?:\\[[^\\]]+]|\"[^\"]+\"|\\w+)(?:\\s+TEXTIMAGE_ON\\s+(?:\\[[^\\]]+]|\"[^\"]+\"|\\w+))?");
        private static final Pattern DATETIME2_PREC = Pattern.compile("(?i)\\bDATETIME2\\s*\\(\\s*\\d+\\s*\\)");
        private static final Pattern MAX_LEN = Pattern.compile("(?i)\\(\\s*MAX\\s*\\)");

        @Override public DialectType type() { return DialectType.SQL_SERVER; }
        @Override public DialectCapabilities capabilities() { return CAPS; }
        @Override public String defaultSchema() { return "dbo"; }
        @Override public String quoteIdentifier(String identifier) { return "[" + identifier.replace("]", "]]") + "]"; }
        @Override public String formatBooleanLiteral(boolean value) { return value ? "1" : "0"; }

        @Override
        public String formatSqlLiteral(Object value, ColumnDef column) {
            if (value == null || value instanceof Boolean || value instanceof Number
                    || value instanceof LocalDate || value instanceof LocalTime || value instanceof LocalDateTime) {
                return DatabaseDialect.super.formatSqlLiteral(value, column);
            }
            String sanitized = value.toString().replace("\u0000", "").replace("'", "''");
            boolean needsUnicodePrefix = isNationalCharColumn(column) || containsNonAscii(sanitized);
            return needsUnicodePrefix ? "N'" + sanitized + "'" : "'" + sanitized + "'";
        }

        private static boolean isNationalCharColumn(ColumnDef column) {
            if (column == null) return false;
            String upper = column.rawSqlType().toUpperCase(Locale.ROOT);
            return upper.startsWith("NVARCHAR") || upper.startsWith("NCHAR") || upper.startsWith("NTEXT");
        }

        private static boolean containsNonAscii(String s) {
            for (int i = 0; i < s.length(); i++) {
                if (s.charAt(i) > 127) return true;
            }
            return false;
        }

        @Override
        public String preprocessDdl(String rawDdl) {
            if (rawDdl == null) return "";
            String sql = GO_BATCH.matcher(rawDdl).replaceAll(";");
            sql = COMPUTED_COL.matcher(sql).replaceAll("${col} VARCHAR(255) NULL");
            sql = IDENTITY_CLAUSE.matcher(sql).replaceAll("");
            sql = CLUSTERED_KEYWORD.matcher(sql).replaceAll("");
            sql = NAMED_DEFAULT.matcher(sql).replaceAll("DEFAULT");
            sql = DATETIME2_PREC.matcher(sql).replaceAll("TIMESTAMP");
            sql = MAX_LEN.matcher(sql).replaceAll("(4000)");
            sql = ON_FILEGROUP.matcher(sql).replaceAll(")");
            sql = BRACKET_IDENT.matcher(sql).replaceAll("\"$1\"");
            return sql;
        }

        @Override
        public Optional<String> catalogCheckConstraintQuery() {
            return Optional.of("""
                    SELECT s.name AS TABLE_SCHEMA, t.name AS TABLE_NAME,
                           cc.name AS CONSTRAINT_NAME, cc.definition AS CHECK_CLAUSE
                    FROM sys.check_constraints cc
                    JOIN sys.tables t ON cc.parent_object_id = t.object_id
                    JOIN sys.schemas s ON t.schema_id = s.schema_id
                    """);
        }

        @Override
        public Optional<String> catalogSystemMaintainedColumnsQuery() {
            return Optional.of("""
                    SELECT s.name AS TABLE_SCHEMA, t.name AS TABLE_NAME, c.name AS COLUMN_NAME
                    FROM sys.columns c
                    JOIN sys.tables t ON c.object_id = t.object_id
                    JOIN sys.schemas s ON t.schema_id = s.schema_id
                    WHERE c.generated_always_type > 0
                    """);
        }

        @Override
        public Optional<String> catalogHistoryTablesQuery() {
            return Optional.of("""
                    SELECT s.name AS TABLE_SCHEMA, t.name AS TABLE_NAME
                    FROM sys.tables t
                    JOIN sys.schemas s ON t.schema_id = s.schema_id
                    WHERE t.temporal_type = 1
                    """);
        }

        @Override
        public Optional<String> catalogRowEstimateQuery() {
            return Optional.of("""
                    SELECT SUM(p.rows) FROM sys.partitions p
                    JOIN sys.tables t ON p.object_id = t.object_id
                    JOIN sys.schemas s ON t.schema_id = s.schema_id
                    WHERE s.name = ? AND t.name = ? AND p.index_id IN (0, 1)
                    """);
        }
    }

    static final class PostgresDialect implements DatabaseDialect {
        private static final DialectCapabilities CAPS = DialectCapabilities.builder()
                .supportsNativeArrays(true)
                .supportsJsonb(true)
                .supportsVector(true)
                .jdbcUrlPrefixes(List.of("jdbc:postgresql:"))
                .displayName("PostgreSQL")
                .build();

        private static final Pattern GENERATED_IDENTITY = Pattern.compile(
                "(?i)\\bGENERATED\\s+(ALWAYS|BY\\s+DEFAULT)\\s+AS\\s+IDENTITY\\b");
        private static final Pattern GENERATED_STORED = Pattern.compile(
                "(?i)\\bGENERATED\\s+ALWAYS\\s+AS\\s*\\([^)]*\\)\\s*STORED\\b");

        @Override public DialectType type() { return DialectType.POSTGRESQL; }
        @Override public DialectCapabilities capabilities() { return CAPS; }
        @Override public String defaultSchema() { return "public"; }

        @Override
        public String formatSqlLiteral(Object value, ColumnDef column) {
            if (value instanceof Collection<?> col && column != null && column.logicalType() == LogicalType.ARRAY) {
                StringBuilder sb = new StringBuilder("ARRAY[");
                int idx = 0;
                for (Object item : col) {
                    if (idx++ > 0) sb.append(", ");
                    sb.append(DatabaseDialect.super.formatSqlLiteral(item, null));
                }
                return sb.append(']').toString();
            }
            return DatabaseDialect.super.formatSqlLiteral(value, column);
        }

        @Override
        public String preprocessDdl(String rawDdl) {
            if (rawDdl == null) return "";
            String sql = GENERATED_STORED.matcher(rawDdl).replaceAll("");
            sql = GENERATED_IDENTITY.matcher(sql).replaceAll("");
            return sql;
        }

        @Override
        public Optional<String> catalogCheckConstraintQuery() {
            return Optional.of("""
                    SELECT tc.table_schema AS TABLE_SCHEMA, tc.table_name AS TABLE_NAME,
                           cc.constraint_name AS CONSTRAINT_NAME, cc.check_clause AS CHECK_CLAUSE
                    FROM information_schema.check_constraints cc
                    JOIN information_schema.table_constraints tc
                      ON cc.constraint_name = tc.constraint_name AND cc.constraint_schema = tc.constraint_schema
                    WHERE tc.table_schema NOT IN ('pg_catalog', 'information_schema')
                      AND cc.check_clause NOT LIKE '% IS NOT NULL'
                    """);
        }

        @Override
        public Optional<String> catalogEnumQuery() {
            return Optional.of("""
                    SELECT n.nspname AS TABLE_SCHEMA, c.relname AS TABLE_NAME, a.attname AS COLUMN_NAME,
                           string_agg(e.enumlabel, chr(31) ORDER BY e.enumsortorder) AS ENUM_VALUES
                    FROM pg_attribute a
                    JOIN pg_class c ON a.attrelid = c.oid AND c.relkind IN ('r', 'p')
                    JOIN pg_namespace n ON c.relnamespace = n.oid
                    JOIN pg_type t ON a.atttypid = t.oid
                    JOIN pg_enum e ON t.oid = e.enumtypid
                    WHERE a.attnum > 0 AND NOT a.attisdropped
                      AND n.nspname NOT IN ('pg_catalog', 'information_schema')
                    GROUP BY n.nspname, c.relname, a.attname
                    """);
        }

        @Override
        public Optional<String> catalogRowEstimateQuery() {
            return Optional.of("""
                    SELECT c.reltuples::bigint FROM pg_class c
                    JOIN pg_namespace n ON n.oid = c.relnamespace
                    WHERE n.nspname = ? AND c.relname = ?
                    """);
        }
    }

    static final class MySqlDialect implements DatabaseDialect {
        private static final DialectCapabilities CAPS = DialectCapabilities.builder()
                .catalogIsSchema(true)
                .identifierQuotes("`", "`")
                .jdbcUrlPrefixes(List.of("jdbc:mysql:"))
                .displayName("MySQL")
                .build();

        private static final Pattern GENERATED_COL = Pattern.compile(
                "(?i)\\bGENERATED\\s+ALWAYS\\s+AS\\s*\\([^)]*\\)\\s*(STORED|VIRTUAL)?\\b");

        @Override public DialectType type() { return DialectType.MYSQL; }
        @Override public DialectCapabilities capabilities() { return CAPS; }
        @Override public String quoteIdentifier(String identifier) { return "`" + identifier.replace("`", "``") + "`"; }

        @Override
        public String formatSqlLiteral(Object value, ColumnDef column) {
            if (value == null || value instanceof Boolean || value instanceof Number
                    || value instanceof LocalDate || value instanceof LocalTime || value instanceof LocalDateTime) {
                return DatabaseDialect.super.formatSqlLiteral(value, column);
            }
            return "'" + escapeMySqlString(value.toString()) + "'";
        }

        private static String escapeMySqlString(String raw) {
            StringBuilder sb = new StringBuilder(raw.length() + 8);
            for (int i = 0; i < raw.length(); i++) {
                char c = raw.charAt(i);
                switch (c) {
                    case '\\' -> sb.append("\\\\");
                    case '\'' -> sb.append("''");
                    case '\u0000' -> sb.append("\\0");
                    case '\n' -> sb.append("\\n");
                    case '\r' -> sb.append("\\r");
                    case '\u001a' -> sb.append("\\Z");
                    default -> sb.append(c);
                }
            }
            return sb.toString();
        }

        @Override
        public String preprocessDdl(String rawDdl) {
            if (rawDdl == null) return "";
            return GENERATED_COL.matcher(rawDdl).replaceAll("");
        }

        @Override
        public Optional<String> catalogCheckConstraintQuery() {
            return Optional.of("""
                    SELECT tc.table_schema AS TABLE_SCHEMA, tc.table_name AS TABLE_NAME,
                           cc.constraint_name AS CONSTRAINT_NAME, cc.check_clause AS CHECK_CLAUSE
                    FROM information_schema.check_constraints cc
                    JOIN information_schema.table_constraints tc
                      ON cc.constraint_name = tc.constraint_name AND cc.constraint_schema = tc.constraint_schema
                    WHERE tc.table_schema NOT IN ('mysql', 'information_schema', 'performance_schema', 'sys')
                    """);
        }

        @Override
        public Optional<String> catalogEnumQuery() {
            return Optional.of("""
                    SELECT TABLE_SCHEMA, TABLE_NAME, COLUMN_NAME, COLUMN_TYPE AS ENUM_VALUES
                    FROM information_schema.columns
                    WHERE DATA_TYPE = 'enum'
                      AND TABLE_SCHEMA NOT IN ('mysql', 'information_schema', 'performance_schema', 'sys')
                    """);
        }

        @Override
        public Optional<String> catalogRowEstimateQuery() {
            return Optional.of("""
                    SELECT TABLE_ROWS FROM information_schema.TABLES
                    WHERE TABLE_SCHEMA = ? AND TABLE_NAME = ?
                    """);
        }
    }

    static final class OracleDialect implements DatabaseDialect {
        private static final DialectCapabilities CAPS = DialectCapabilities.builder()
                .uppercaseCatalog(true)
                .jdbcUrlPrefixes(List.of("jdbc:oracle:"))
                .displayName("Oracle Database")
                .build();

        private static final Pattern GENERATED_IDENTITY = Pattern.compile(
                "(?i)\\bGENERATED\\s+(ALWAYS|BY\\s+DEFAULT(?:\\s+ON\\s+NULL)?)\\s+AS\\s+IDENTITY\\b");
        private static final Pattern ENABLE_NOVALIDATE = Pattern.compile("(?i)\\b(ENABLE|DISABLE)(\\s+(NO)?VALIDATE)?\\b");
        private static final String ORACLE_TABLE_OPTION =
                "(?:TABLESPACE\\s++\\w++|PCTFREE\\s++\\d++|LOGGING|NOLOGGING)";
        private static final Pattern TABLESPACE_OPT = Pattern.compile(
                "(?is)\\)\\s*+" + ORACLE_TABLE_OPTION + "(?:\\s++" + ORACLE_TABLE_OPTION + ")*+\\s*+(?=;)");
        private static final Pattern BYTE_CHAR_SEMANTICS = Pattern.compile("(?i)(\\(\\s*\\d+)\\s+(BYTE|CHAR)\\s*\\)");

        @Override public DialectType type() { return DialectType.ORACLE; }
        @Override public DialectCapabilities capabilities() { return CAPS; }
        @Override public String formatBooleanLiteral(boolean value) { return value ? "1" : "0"; }
        @Override public String formatDateLiteral(LocalDate date) {
            return "DATE '" + java.time.format.DateTimeFormatter.ISO_LOCAL_DATE.format(date) + "'";
        }
        @Override public String formatTimestampLiteral(LocalDateTime ts) {
            return "TIMESTAMP '" + java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").format(ts) + "'";
        }

        @Override
        public String preprocessDdl(String rawDdl) {
            if (rawDdl == null) return "";
            String sql = GENERATED_IDENTITY.matcher(rawDdl).replaceAll("");
            sql = BYTE_CHAR_SEMANTICS.matcher(sql).replaceAll("$1)");
            sql = ENABLE_NOVALIDATE.matcher(sql).replaceAll("");
            sql = TABLESPACE_OPT.matcher(sql).replaceAll(")");
            return sql;
        }

        @Override
        public Optional<String> catalogCheckConstraintQuery() {
            return Optional.of("""
                    SELECT OWNER AS TABLE_SCHEMA, TABLE_NAME, CONSTRAINT_NAME, SEARCH_CONDITION_VC AS CHECK_CLAUSE
                    FROM ALL_CONSTRAINTS
                    WHERE CONSTRAINT_TYPE = 'C'
                      AND SEARCH_CONDITION_VC IS NOT NULL
                      AND OWNER NOT IN ('SYS', 'SYSTEM', 'XDB', 'CTXSYS', 'MDSYS', 'ORDSYS', 'OUTLN', 'DBSNMP')
                    """);
        }

        @Override
        public Optional<String> catalogRowEstimateQuery() {
            return Optional.of("""
                    SELECT NUM_ROWS FROM ALL_TABLES
                    WHERE OWNER = UPPER(?) AND TABLE_NAME = UPPER(?)
                    """);
        }
    }

    static final class GenericDialect implements DatabaseDialect {
        @Override public DialectType type() { return DialectType.GENERIC; }
    }
}
