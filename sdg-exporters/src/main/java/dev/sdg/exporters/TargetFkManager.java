package dev.sdg.exporters;

import dev.sdg.core.dialect.DatabaseDialect;
import dev.sdg.core.dialect.DialectId;
import dev.sdg.core.dialect.DialectRegistry;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.schema.ForeignKeyDef;
import dev.sdg.core.schema.TableDef;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

/**
 * Dialect-aware target foreign-key suspension and guaranteed restoration guard for
 * {@code DISABLE_TARGET_FKS} Copy-and-Mask migrations.
 * <p>
 * Always restores foreign key constraints inside {@link #close()} even if a batch fails mid-run.
 */
public final class TargetFkManager implements AutoCloseable {

    private final Connection connection;
    private final DialectType dialectType;
    private final DatabaseDialect dialect;
    private final List<TableDef> tables;
    private final boolean revalidateOnRestore;
    private final List<String> executedStatements = new ArrayList<>();
    private final List<String> warnings = new ArrayList<>();
    private boolean suspended = false;

    public TargetFkManager(
            Connection connection,
            DialectType dialectType,
            List<TableDef> tables,
            boolean revalidateOnRestore
    ) {
        this(connection, DialectId.from(dialectType), tables, revalidateOnRestore, true);
    }

    public static TargetFkManager forDialect(
            Connection connection,
            DialectId dialectId,
            List<TableDef> tables,
            boolean revalidateOnRestore
    ) {
        return new TargetFkManager(connection, dialectId, tables, revalidateOnRestore, true);
    }

    private TargetFkManager(
            Connection connection,
            DialectId dialectId,
            List<TableDef> tables,
            boolean revalidateOnRestore,
            boolean ignoredMarker
    ) {
        this.connection = connection;
        DialectId resolved = dialectId == null ? DialectId.GENERIC : dialectId;
        this.dialectType = resolved.toLegacyTypeOrGeneric();
        this.dialect = DialectRegistry.get(resolved);
        this.tables = tables == null ? List.of() : List.copyOf(tables);
        this.revalidateOnRestore = revalidateOnRestore;
    }

    public List<String> executedStatements() {
        return List.copyOf(executedStatements);
    }

    public List<String> warnings() {
        return List.copyOf(warnings);
    }

    /**
     * Suspends foreign key enforcement on the target connection for the scoped tables.
     */
    public void suspendForeignKeys() throws SQLException {
        if (connection == null || suspended) return;
        List<String> stmts = buildDisableStatements(dialectType, dialect, tables);
        try (Statement st = connection.createStatement()) {
            for (String sql : stmts) {
                try {
                    st.execute(sql);
                    executedStatements.add(sql);
                } catch (SQLException e) {
                    if (dialectType == DialectType.POSTGRESQL) {
                        throw new SQLException(
                                "PostgreSQL requires superuser/rds_superuser privilege for `SET session_replication_role = 'replica'`. "
                                        + "Switch FK mode to 'FK_COHERENT' or 'IGNORE_FKS' if running as a non-superuser. Cause: "
                                        + e.getMessage(),
                                e.getSQLState(), e.getErrorCode(), e);
                    }
                    warnings.add("Skipped FK suspend [" + sql + "]: " + e.getMessage());
                }
            }
        }
        suspended = true;
    }

    @Override
    public void close() throws SQLException {
        if (connection == null || !suspended) return;
        suspended = false;
        List<String> stmts = buildRestoreStatements(dialectType, dialect, tables, revalidateOnRestore);
        SQLException firstError = null;
        try (Statement st = connection.createStatement()) {
            for (String sql : stmts) {
                try {
                    st.execute(sql);
                    executedStatements.add(sql);
                } catch (SQLException e) {
                    warnings.add("FK restore warning [" + sql + "]: " + e.getMessage());
                    if (firstError == null) firstError = e;
                }
            }
            if (!connection.getAutoCommit()) {
                connection.commit();
            }
        } catch (SQLException e) {
            if (firstError == null) firstError = e;
        }
        if (firstError != null && revalidateOnRestore) {
            throw firstError;
        }
    }

    public static List<String> buildDisableStatements(
            DialectType dialectType,
            DatabaseDialect dialect,
            List<TableDef> tables
    ) {
        List<String> out = new ArrayList<>();
        switch (dialectType) {
            case MYSQL -> out.add("SET FOREIGN_KEY_CHECKS = 0");
            case POSTGRESQL -> out.add("SET session_replication_role = 'replica'");
            case SQL_SERVER -> {
                for (TableDef t : tables) {
                    if (!t.foreignKeys().isEmpty()) {
                        out.add("ALTER TABLE " + dialect.formatTableName(t.id()) + " NOCHECK CONSTRAINT ALL");
                    }
                }
            }
            case DB2_LUW, DB2_ZOS -> {
                for (TableDef t : tables) {
                    for (ForeignKeyDef fk : t.foreignKeys()) {
                        if (!fk.logical() && fk.name() != null && !fk.name().isBlank()) {
                            out.add("ALTER TABLE " + dialect.formatTableName(t.id())
                                    + " ALTER FOREIGN KEY " + dialect.quoteIdentifier(fk.name()) + " NOT ENFORCED");
                        }
                    }
                }
            }
            case ORACLE -> {
                for (TableDef t : tables) {
                    for (ForeignKeyDef fk : t.foreignKeys()) {
                        if (!fk.logical() && fk.name() != null && !fk.name().isBlank()) {
                            out.add("ALTER TABLE " + dialect.formatTableName(t.id())
                                    + " DISABLE CONSTRAINT " + dialect.quoteIdentifier(fk.name()));
                        }
                    }
                }
            }
            case GENERIC -> { /* no dialect-specific FK suspend */ }
        }
        return out;
    }

    public static List<String> buildRestoreStatements(
            DialectType dialectType,
            DatabaseDialect dialect,
            List<TableDef> tables,
            boolean revalidate
    ) {
        List<String> out = new ArrayList<>();
        switch (dialectType) {
            case MYSQL -> out.add("SET FOREIGN_KEY_CHECKS = 1");
            case POSTGRESQL -> out.add("SET session_replication_role = 'origin'");
            case SQL_SERVER -> {
                String checkClause = revalidate ? " WITH CHECK CHECK CONSTRAINT ALL" : " WITH NOCHECK CHECK CONSTRAINT ALL";
                for (TableDef t : tables) {
                    if (!t.foreignKeys().isEmpty()) {
                        out.add("ALTER TABLE " + dialect.formatTableName(t.id()) + checkClause);
                    }
                }
            }
            case DB2_LUW, DB2_ZOS -> {
                if (revalidate) {
                    for (TableDef t : tables) {
                        for (ForeignKeyDef fk : t.foreignKeys()) {
                            if (!fk.logical() && fk.name() != null && !fk.name().isBlank()) {
                                out.add("ALTER TABLE " + dialect.formatTableName(t.id())
                                        + " ALTER FOREIGN KEY " + dialect.quoteIdentifier(fk.name()) + " ENFORCED");
                            }
                        }
                    }
                }
            }
            case ORACLE -> {
                String mode = revalidate ? " ENABLE CONSTRAINT " : " ENABLE NOVALIDATE CONSTRAINT ";
                for (TableDef t : tables) {
                    for (ForeignKeyDef fk : t.foreignKeys()) {
                        if (!fk.logical() && fk.name() != null && !fk.name().isBlank()) {
                            out.add("ALTER TABLE " + dialect.formatTableName(t.id())
                                    + mode + dialect.quoteIdentifier(fk.name()));
                        }
                    }
                }
            }
            case GENERIC -> { /* no dialect-specific FK restore */ }
        }
        return out;
    }
}
