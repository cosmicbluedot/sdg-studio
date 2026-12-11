package dev.sdg.core.parser;

import dev.sdg.core.dialect.DatabaseDialect;
import dev.sdg.core.dialect.DialectRegistry;
import dev.sdg.core.schema.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.*;

/**
 * Privacy-safe database profiler that executes ONLY aggregate SQL queries (COUNT, MIN, MAX,
 * COUNT DISTINCT, and low-cardinality GROUP BY percentages). Zero individual PII rows ever leave
 * the database.
 */
public final class DatabaseProfiler {

    private static final Logger log = LoggerFactory.getLogger(DatabaseProfiler.class);
    private static final int DEFAULT_MAX_ENUM_CARDINALITY = 25;

    public record ColumnProfile(
            String columnName,
            long totalRows,
            long nonNullRows,
            double nullRate,
            long distinctCount,
            String minValue,
            String maxValue,
            Map<String, Integer> weightedValues
    ) {}

    public record TableProfile(
            TableId tableId,
            long rowCount,
            Map<String, ColumnProfile> columns
    ) {}

    public Map<TableId, TableProfile> profileSchema(Connection connection, SchemaModel schema) throws SQLException {
        return profileSchema(connection, schema, DEFAULT_MAX_ENUM_CARDINALITY);
    }

    public Map<TableId, TableProfile> profileSchema(
            Connection connection,
            SchemaModel schema,
            int maxEnumCardinality
    ) throws SQLException {
        DatabaseDialect dialect = DialectRegistry.get(schema.dialect());
        Map<TableId, TableProfile> profiles = new LinkedHashMap<>();

        for (TableDef table : schema.allTables()) {
            String fqTable = dialect.formatTableName(table.id());
            long totalRows = queryLong(connection, "SELECT COUNT(*) FROM " + fqTable);
            Map<String, ColumnProfile> colProfiles = new LinkedHashMap<>();

            for (ColumnDef col : table.generatableColumns()) {
                if (col.logicalType() == LogicalType.BINARY || col.logicalType() == LogicalType.CLOB) {
                    continue;
                }
                String fqCol = dialect.quoteIdentifier(col.name());
                try {
                    ColumnProfile cp = profileColumn(connection, fqTable, fqCol, col, totalRows, maxEnumCardinality);
                    colProfiles.put(col.name(), cp);
                } catch (SQLException e) {
                    log.debug("Skipping profile for {}.{}: {}", table.id(), col.name(), e.getMessage());
                }
            }
            profiles.put(table.id(), new TableProfile(table.id(), totalRows, colProfiles));
        }
        return profiles;
    }

    private ColumnProfile profileColumn(
            Connection connection,
            String fqTable,
            String fqCol,
            ColumnDef col,
            long totalRows,
            int maxEnumCardinality
    ) throws SQLException {
        if (totalRows == 0) {
            return new ColumnProfile(col.name(), 0, 0, 0.0, 0, null, null, Map.of());
        }

        // SQL Server (BIT, UNIQUEIDENTIFIER) and DB2 (BOOLEAN) do not support MIN/MAX aggregates on those types
        boolean supportsMinMax = col.logicalType() != LogicalType.BOOLEAN && col.logicalType() != LogicalType.UUID;
        String statsSql = supportsMinMax
                ? "SELECT COUNT(" + fqCol + "), COUNT(DISTINCT " + fqCol + "), MIN(" + fqCol + "), MAX(" + fqCol + ") FROM " + fqTable
                : "SELECT COUNT(" + fqCol + "), COUNT(DISTINCT " + fqCol + ") FROM " + fqTable;
        long nonNull = 0;
        long distinct = 0;
        String minVal = null;
        String maxVal = null;

        try (Statement st = connection.createStatement(); ResultSet rs = st.executeQuery(statsSql)) {
            if (rs.next()) {
                nonNull = rs.getLong(1);
                distinct = rs.getLong(2);
                if (supportsMinMax) {
                    Object minObj = rs.getObject(3);
                    Object maxObj = rs.getObject(4);
                    minVal = minObj != null ? minObj.toString().trim() : null;
                    maxVal = maxObj != null ? maxObj.toString().trim() : null;
                }
            }
        }

        double nullRate = totalRows > 0 ? Math.max(0.0, (double) (totalRows - nonNull) / totalRows) : 0.0;
        Map<String, Integer> weights = new LinkedHashMap<>();

        if (nonNull > 0 && distinct > 0 && distinct <= maxEnumCardinality
                && (col.logicalType() == LogicalType.STRING || col.logicalType() == LogicalType.CHAR)) {
            String groupSql = "SELECT " + fqCol + ", COUNT(*) AS cnt FROM " + fqTable
                    + " WHERE " + fqCol + " IS NOT NULL GROUP BY " + fqCol + " ORDER BY cnt DESC";
            try (Statement st = connection.createStatement(); ResultSet rs = st.executeQuery(groupSql)) {
                while (rs.next()) {
                    String raw = rs.getString(1);
                    if (raw == null) continue;
                    String val = col.logicalType() == LogicalType.CHAR ? raw.trim() : raw;
                    long cnt = rs.getLong(2);
                    int weight = Math.max(1, (int) Math.round((cnt * 100.0) / nonNull));
                    weights.put(val, weight);
                }
            }
        }

        return new ColumnProfile(col.name(), totalRows, nonNull, nullRate, distinct, minVal, maxVal, weights);
    }

    private long queryLong(Connection connection, String sql) throws SQLException {
        try (Statement st = connection.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            return rs.next() ? rs.getLong(1) : 0L;
        }
    }
}
