package dev.sdg.exporters.subset;

import dev.sdg.core.dialect.DialectType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Locale;

/**
 * Detects read-only connections, standby replicas, and missing temporary-table DDL privileges
 * so {@code AUTO} subsetting automatically falls back to {@code OUT_OF_CORE} execution.
 */
public final class StandbyReplicaDetector {

    private static final Logger log = LoggerFactory.getLogger(StandbyReplicaDetector.class);

    private StandbyReplicaDetector() {}

    /**
     * Returns {@code true} if the JDBC connection is read-only or connected to a standby replica.
     */
    public static boolean isReadOnlyOrStandby(Connection conn, DialectType dialect) {
        if (conn == null) {
            return false;
        }
        try {
            if (conn.isReadOnly()) {
                return true;
            }
        } catch (SQLException e) {
            log.debug("Connection.isReadOnly() check failed: {}", e.getMessage());
        }

        if (dialect == null) {
            return false;
        }
        return switch (dialect) {
            case POSTGRESQL -> queryBoolean(conn, "SELECT pg_is_in_recovery()");
            case MYSQL -> queryBoolean(conn, "SELECT (@@read_only = 1 OR @@super_read_only = 1)");
            case SQL_SERVER -> isSqlServerReadOnly(conn);
            default -> false;
        };
    }

    /**
     * Returns {@code true} when an exception indicates read-only standby restrictions, missing
     * temporary-table privileges/tablespaces (e.g. DB2 SQLCODE -286, Oracle ORA-01031), or
     * unsupported session temp DDL.
     */
    public static boolean isTempTablePermissionOrStandbyError(SQLException e) {
        for (SQLException cur = e; cur != null; cur = cur.getNextException()) {
            String state = cur.getSQLState() != null ? cur.getSQLState().toUpperCase(Locale.ROOT) : "";
            int code = cur.getErrorCode();
            String msg = cur.getMessage() != null ? cur.getMessage().toLowerCase(Locale.ROOT) : "";

            // SQLSTATE: 25006 = read_only_sql_transaction, 42501 = insufficient_privilege
            if ("25006".equals(state) || "42501".equals(state)) {
                return true;
            }
            // DB2 SQLCODE -286 (no USER TEMPORARY tablespace), -551/-552 (insufficient privilege)
            if (code == -286 || code == -551 || code == -552) {
                return true;
            }
            // Oracle ORA-01031 (insufficient privileges), ORA-16000 (read-only DB), ORA-00900 (old Oracle PTT)
            if (code == 1031 || code == 16000 || code == 900) {
                return true;
            }
            // MySQL ER_CANT_REOPEN_TABLE (1137), ER_OPTION_PREVENTS_STATEMENT (1290 read-only)
            if (code == 1137 || code == 1290 || code == 1044 || code == 1142) {
                return true;
            }
            if (msg.contains("read-only") || msg.contains("read only")
                    || msg.contains("recovery") || msg.contains("permission denied")
                    || msg.contains("insufficient privilege") || msg.contains("user temporary")
                    || msg.contains("ora-01031") || msg.contains("ora-16000")
                    || msg.contains("sqlcode=-286") || msg.contains("sqlcode: -286")
                    || msg.contains("can't reopen table")) {
                return true;
            }
        }
        return false;
    }

    private static boolean queryBoolean(Connection conn, String sql) {
        try (Statement st = conn.createStatement()) {
            st.setQueryTimeout(5);
            try (ResultSet rs = st.executeQuery(sql)) {
                return rs.next() && rs.getBoolean(1);
            }
        } catch (SQLException e) {
            log.debug("Replica detection probe '{}' skipped: {}", sql, e.getMessage());
            return false;
        }
    }

    private static boolean isSqlServerReadOnly(Connection conn) {
        try (Statement st = conn.createStatement()) {
            st.setQueryTimeout(5);
            try (ResultSet rs = st.executeQuery("SELECT DATABASEPROPERTYEX(DB_NAME(), 'Updateability')")) {
                if (rs.next()) {
                    String val = rs.getString(1);
                    return val != null && "READ_ONLY".equalsIgnoreCase(val.trim());
                }
            }
        } catch (SQLException e) {
            log.debug("SQL Server read-only probe skipped: {}", e.getMessage());
        }
        return false;
    }
}
