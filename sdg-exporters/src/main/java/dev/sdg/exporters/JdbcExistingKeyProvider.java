package dev.sdg.exporters;

import dev.sdg.core.dialect.DatabaseDialect;
import dev.sdg.core.dialect.DialectRegistry;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.generator.ExistingKeyProvider;
import dev.sdg.core.schema.TableDef;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.*;

/**
 * Queries pre-existing rows/keys from a live database for tables configured as
 * {@code TableMode.EXISTING_DB} (such as shared reference/lookup tables).
 */
public final class JdbcExistingKeyProvider implements ExistingKeyProvider {

    private final Connection connection;
    private final DatabaseDialect dialect;

    public JdbcExistingKeyProvider(Connection connection, DialectType dialectType) {
        this.connection = connection;
        this.dialect = DialectRegistry.get(dialectType);
    }

    @Override
    public List<Map<String, Object>> loadExistingKeys(TableDef table, Set<String> requiredColumns) {
        List<String> cols = requiredColumns == null || requiredColumns.isEmpty()
                ? table.primaryKeyColumns()
                : new ArrayList<>(requiredColumns);
        if (cols.isEmpty()) return List.of();

        StringBuilder sql = new StringBuilder("SELECT ");
        for (int i = 0; i < cols.size(); i++) {
            if (i > 0) sql.append(", ");
            sql.append(dialect.quoteIdentifier(cols.get(i)));
        }
        sql.append(" FROM ").append(dialect.formatTableName(table.id()));

        // Deterministic ORDER BY guarantees identical parent-key ordering across distributed shard pods
        List<String> orderCols = !table.primaryKeyColumns().isEmpty()
                ? table.primaryKeyColumns()
                : cols.stream().sorted(String.CASE_INSENSITIVE_ORDER).toList();
        sql.append(" ORDER BY ");
        for (int i = 0; i < orderCols.size(); i++) {
            if (i > 0) sql.append(", ");
            sql.append(dialect.quoteIdentifier(orderCols.get(i)));
        }

        List<Map<String, Object>> rows = new ArrayList<>();
        try (Statement st = connection.createStatement(); ResultSet rs = st.executeQuery(sql.toString())) {
            while (rs.next()) {
                Map<String, Object> row = new LinkedHashMap<>();
                for (int i = 0; i < cols.size(); i++) {
                    row.put(cols.get(i), rs.getObject(i + 1));
                }
                rows.add(row);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed loading EXISTING_DB keys from " + table.id() + ": " + e.getMessage(), e);
        }
        return rows;
    }
}
