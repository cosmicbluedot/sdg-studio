package dev.sdg.server.api;

import dev.sdg.core.dialect.DialectId;
import dev.sdg.core.dialect.DialectRegistry;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Locale;
import java.util.Set;

/**
 * Package-private SQL view metadata query and schema filtering helper for {@link StudioFeaturesService}.
 */
final class StudioViewHelper {

    private static final int METADATA_QUERY_TIMEOUT_SECONDS = 10;

    private static final String SQL_VIEW_DEF_WITH_SCHEMA =
            "SELECT VIEW_DEFINITION FROM INFORMATION_SCHEMA.VIEWS "
                    + "WHERE LOWER(TABLE_SCHEMA) = ? AND LOWER(TABLE_NAME) = ?";
    private static final String SQL_VIEW_DEF_BY_NAME =
            "SELECT VIEW_DEFINITION FROM INFORMATION_SCHEMA.VIEWS WHERE LOWER(TABLE_NAME) = ?";
    private static final String SQL_VIEW_DEF_ORACLE_SCHEMA =
            "SELECT TEXT FROM ALL_VIEWS WHERE UPPER(OWNER) = UPPER(?) AND UPPER(VIEW_NAME) = UPPER(?)";
    private static final String SQL_VIEW_DEF_ORACLE_USER =
            "SELECT TEXT FROM USER_VIEWS WHERE UPPER(VIEW_NAME) = UPPER(?)";
    private static final String SQL_VIEW_DEF_DB2_LUW_SCHEMA =
            "SELECT TEXT FROM SYSCAT.VIEWS WHERE UPPER(RTRIM(VIEWSCHEMA)) = UPPER(?) AND UPPER(VIEWNAME) = UPPER(?)";
    private static final String SQL_VIEW_DEF_DB2_LUW_NAME =
            "SELECT TEXT FROM SYSCAT.VIEWS WHERE UPPER(VIEWNAME) = UPPER(?)";
    private static final String SQL_VIEW_DEF_DB2_ZOS_SCHEMA =
            "SELECT TEXT FROM SYSIBM.SYSVIEWS WHERE UPPER(RTRIM(CREATOR)) = UPPER(?) AND UPPER(NAME) = UPPER(?)";
    private static final String SQL_VIEW_DEF_DB2_ZOS_NAME =
            "SELECT TEXT FROM SYSIBM.SYSVIEWS WHERE UPPER(NAME) = UPPER(?)";
    private static final String SQL_VIEW_DEF_MSSQL_SCHEMA =
            "SELECT m.definition FROM sys.sql_modules m JOIN sys.views v ON m.object_id = v.object_id "
                    + "JOIN sys.schemas s ON v.schema_id = s.schema_id WHERE LOWER(s.name) = ? AND LOWER(v.name) = ?";
    private static final String SQL_VIEW_DEF_MSSQL_NAME =
            "SELECT m.definition FROM sys.sql_modules m JOIN sys.views v ON m.object_id = v.object_id "
                    + "WHERE LOWER(v.name) = ?";

    private static final Set<String> SYSTEM_SCHEMAS_UPPER = Set.of(
            "INFORMATION_SCHEMA", "PG_CATALOG", "PG_TOAST", "SYS", "SYSTEM", "MYSQL",
            "PERFORMANCE_SCHEMA", "SYSCAT", "SYSIBM", "SYSIBMADM", "SYSSTAT", "SYSTOOLS", "SQLJ", "NULLID",
            "XDB", "CTXSYS", "MDSYS", "ORDDATA", "ORDSYS", "OUTLN", "DBSNMP", "DVSYS", "LBACSYS",
            "WMSYS", "OJVMSYS", "GSMADMIN_INTERNAL", "AUDSYS", "ANONYMOUS", "APPQOSSYS", "GGSYS"
    );

    private StudioViewHelper() {}

    static String extractViewSchema(ResultSet rs, boolean catalogIsSchema) throws SQLException {
        String schem = rs.getString("TABLE_SCHEM");
        if (schem != null && !schem.isBlank()) return schem;
        if (catalogIsSchema) {
            String cat = rs.getString("TABLE_CAT");
            if (cat != null && !cat.isBlank()) return cat;
        }
        return null;
    }

    static boolean matchesSchemaFilter(String viewSchema, String filter) {
        if (filter != null) return viewSchema != null && filter.equalsIgnoreCase(viewSchema);
        return viewSchema == null || !SYSTEM_SCHEMAS_UPPER.contains(viewSchema.toUpperCase(Locale.ROOT));
    }

    static String resolveViewDefinitionQuery(DialectId dialect, boolean hasSchema) {
        String id = dialect == null ? DialectId.GENERIC.id() : dialect.id();
        return switch (id) {
            case "ORACLE" -> hasSchema ? SQL_VIEW_DEF_ORACLE_SCHEMA : SQL_VIEW_DEF_ORACLE_USER;
            case "DB2_LUW" -> hasSchema ? SQL_VIEW_DEF_DB2_LUW_SCHEMA : SQL_VIEW_DEF_DB2_LUW_NAME;
            case "DB2_ZOS" -> hasSchema ? SQL_VIEW_DEF_DB2_ZOS_SCHEMA : SQL_VIEW_DEF_DB2_ZOS_NAME;
            case "SQL_SERVER" -> hasSchema ? SQL_VIEW_DEF_MSSQL_SCHEMA : SQL_VIEW_DEF_MSSQL_NAME;
            default -> hasSchema ? SQL_VIEW_DEF_WITH_SCHEMA : SQL_VIEW_DEF_BY_NAME;
        };
    }

    static String lookupViewDefinition(
            Connection conn, DialectId dialect, String viewSchema, String viewName
    ) throws SQLException {
        boolean hasSchema = viewSchema != null && !viewSchema.isBlank();
        String sql = resolveViewDefinitionQuery(dialect, hasSchema);
        String fallbackSql = hasSchema ? SQL_VIEW_DEF_WITH_SCHEMA : SQL_VIEW_DEF_BY_NAME;
        try {
            return querySingleViewDefinition(conn, sql, hasSchema, viewSchema, viewName);
        } catch (SQLException ex) {
            if (!sql.equals(fallbackSql)) {
                return querySingleViewDefinition(conn, fallbackSql, hasSchema, viewSchema, viewName);
            }
            throw ex;
        }
    }

    static DialectId parseOptionalDialect(String raw) {
        if (raw == null || raw.isBlank()) return null;
        try {
            DialectId id = DialectId.of(raw);
            if (!DialectRegistry.registeredIds().contains(id.id())) {
                throw new IllegalArgumentException("Unsupported SQL dialect value.");
            }
            return id;
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("Unsupported SQL dialect value.");
        }
    }

    static boolean catalogIsSchema(DialectId dialect) {
        return DialectRegistry.get(dialect).capabilities().catalogIsSchema();
    }

    private static String querySingleViewDefinition(
            Connection conn, String sql, boolean hasSchema, String viewSchema, String viewName
    ) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setQueryTimeout(METADATA_QUERY_TIMEOUT_SECONDS);
            if (hasSchema) {
                ps.setString(1, viewSchema.toLowerCase(Locale.ROOT));
                ps.setString(2, viewName.toLowerCase(Locale.ROOT));
            } else {
                ps.setString(1, viewName.toLowerCase(Locale.ROOT));
            }
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    String def = rs.getString(1);
                    return (def == null || def.isBlank()) ? null : def.trim();
                }
            }
        }
        return null;
    }
}
