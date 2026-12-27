package dev.sdg.exporters;

import dev.sdg.core.dialect.DatabaseDialect;
import dev.sdg.core.dialect.DialectDdlGenerator;
import dev.sdg.core.dialect.DialectDdlGenerator.DdlOptions;
import dev.sdg.core.dialect.DialectDdlGenerator.GeneratedDdlBundle;
import dev.sdg.core.dialect.DialectId;
import dev.sdg.core.dialect.DialectRegistry;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.schema.TableId;
import dev.sdg.core.security.JdbcSecurityValidator;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Guarded, multi-dialect Target Database DDL Provisioner that plans (read-only) and applies
 * schema, table, and optional deferred foreign-key DDL via {@link DialectDdlGenerator}.
 * <p>
 * Supports safe additive provisioning ({@link ProvisionMode#CREATE_MISSING}, never drops or alters
 * existing tables) and explicitly confirmed destructive rebuild ({@link ProvisionMode#CLEAN_RECREATE})
 * protected by {@link JdbcSecurityValidator}, protected-host regex gates, and target DB token confirmation.
 */
public final class TargetSchemaProvisioner {

    private static final int DDL_QUERY_TIMEOUT_SECONDS = 60;
    private static final List<String> DEFAULT_PROTECTED_HOST_PATTERNS = List.of("(?i).*prod.*", "(?i).*prd.*");

    private TargetSchemaProvisioner() {}

    /** Provisioning strategy for target tables. */
    public enum ProvisionMode {
        /** Additive only: creates missing schemas/tables and leaves existing tables untouched. */
        CREATE_MISSING,
        /** Destructive: drops scoped tables in reverse dependency order and recreates them fresh. */
        CLEAN_RECREATE
    }

    /** Inspection status of a single target table during planning. */
    public enum TableProvisionStatus {
        MISSING,
        EXISTS_COMPATIBLE,
        EXISTS_WITH_DRIFT,
        WILL_RECREATE
    }

    /** Options and safety gates controlling target schema provisioning. */
    public record ProvisionOptions(
            ProvisionMode mode,
            boolean deferForeignKeys,
            boolean includeCheckConstraints,
            boolean allowProtectedHost,
            boolean confirmDestructiveRecreate,
            String confirmTargetToken,
            List<String> protectedHostPatterns
    ) {
        public ProvisionOptions {
            mode = mode == null ? ProvisionMode.CREATE_MISSING : mode;
            confirmTargetToken = (confirmTargetToken == null || confirmTargetToken.isBlank())
                    ? null : confirmTargetToken.trim();
            protectedHostPatterns = protectedHostPatterns == null
                    ? DEFAULT_PROTECTED_HOST_PATTERNS
                    : protectedHostPatterns.stream().filter(p -> p != null && !p.isBlank()).toList();
        }

        public static ProvisionOptions safeAdditive(boolean deferForeignKeys) {
            return new ProvisionOptions(
                    ProvisionMode.CREATE_MISSING, deferForeignKeys, true, false, false, null,
                    DEFAULT_PROTECTED_HOST_PATTERNS);
        }

        public static ProvisionOptions cleanRecreate(
                boolean deferForeignKeys, String confirmTargetToken, boolean allowProtectedHost
        ) {
            return new ProvisionOptions(
                    ProvisionMode.CLEAN_RECREATE, deferForeignKeys, true, allowProtectedHost, true,
                    confirmTargetToken, DEFAULT_PROTECTED_HOST_PATTERNS);
        }
    }

    /** Per-table inspection outcome and generated DDL statements. */
    public record TableProvisionPlan(
            String table,
            TableProvisionStatus status,
            List<String> warnings,
            List<String> ddlStatements
    ) {
        public TableProvisionPlan {
            table = Objects.requireNonNull(table, "table must not be null");
            status = Objects.requireNonNull(status, "status must not be null");
            warnings = warnings == null ? List.of() : List.copyOf(warnings);
            ddlStatements = ddlStatements == null ? List.of() : List.copyOf(ddlStatements);
        }
    }

    /** Read-only execution plan produced by {@link #plan}. */
    public record ProvisionPlan(
            DialectType dialect,
            DialectId dialectId,
            ProvisionMode mode,
            boolean destructive,
            boolean deferForeignKeys,
            String targetDatabaseToken,
            List<TableProvisionPlan> tables,
            List<String> dropStatements,
            List<String> schemaStatements,
            List<String> createTableStatements,
            List<String> foreignKeyStatements,
            List<String> warnings
    ) {
        public ProvisionPlan(
                DialectType dialect, ProvisionMode mode, boolean destructive, boolean deferForeignKeys,
                String targetDatabaseToken, List<TableProvisionPlan> tables, List<String> dropStatements,
                List<String> schemaStatements, List<String> createTableStatements,
                List<String> foreignKeyStatements, List<String> warnings
        ) {
            this(dialect, DialectId.from(dialect), mode, destructive, deferForeignKeys, targetDatabaseToken,
                    tables, dropStatements, schemaStatements, createTableStatements, foreignKeyStatements, warnings);
        }

        public static ProvisionPlan of(
                DialectId dialectId, ProvisionMode mode, boolean destructive, boolean deferForeignKeys,
                String targetDatabaseToken, List<TableProvisionPlan> tables, List<String> dropStatements,
                List<String> schemaStatements, List<String> createTableStatements,
                List<String> foreignKeyStatements, List<String> warnings
        ) {
            return new ProvisionPlan(
                    (dialectId == null ? DialectId.GENERIC : dialectId).toLegacyTypeOrGeneric(),
                    dialectId == null ? DialectId.GENERIC : dialectId, mode, destructive, deferForeignKeys,
                    targetDatabaseToken, tables, dropStatements, schemaStatements, createTableStatements,
                    foreignKeyStatements, warnings);
        }

        public ProvisionPlan {
            dialectId = dialectId == null ? DialectId.from(dialect) : dialectId;
            dialect = dialect == null ? dialectId.toLegacyTypeOrGeneric() : dialect;
            mode = mode == null ? ProvisionMode.CREATE_MISSING : mode;
            targetDatabaseToken = (targetDatabaseToken == null || targetDatabaseToken.isBlank())
                    ? TargetSchemaProvisionSupport.DEFAULT_TARGET_TOKEN : targetDatabaseToken.trim();
            tables = tables == null ? List.of() : List.copyOf(tables);
            dropStatements = dropStatements == null ? List.of() : List.copyOf(dropStatements);
            schemaStatements = schemaStatements == null ? List.of() : List.copyOf(schemaStatements);
            createTableStatements = createTableStatements == null ? List.of() : List.copyOf(createTableStatements);
            foreignKeyStatements = foreignKeyStatements == null ? List.of() : List.copyOf(foreignKeyStatements);
            warnings = warnings == null ? List.of() : List.copyOf(warnings);
        }

        public List<String> preLoadStatements() {
            List<String> pre = new ArrayList<>(
                    schemaStatements.size() + dropStatements.size() + createTableStatements.size());
            pre.addAll(schemaStatements);
            pre.addAll(dropStatements);
            pre.addAll(createTableStatements);
            return List.copyOf(pre);
        }

        public List<String> allStatementsInOrder() {
            List<String> pre = preLoadStatements();
            List<String> all = new ArrayList<>(pre.size() + foreignKeyStatements.size());
            all.addAll(pre);
            all.addAll(foreignKeyStatements);
            return List.copyOf(all);
        }

        public String toSqlScript() {
            List<String> all = allStatementsInOrder();
            if (all.isEmpty()) {
                return "";
            }
            StringBuilder sb = new StringBuilder();
            for (String stmt : all) {
                sb.append(stmt).append(";\n");
            }
            return sb.toString();
        }

        public boolean hasPendingChanges() {
            return !allStatementsInOrder().isEmpty();
        }
    }

    /** Execution summary returned by {@link #apply} and {@link #applyDeferredForeignKeys}. */
    public record ProvisionResult(
            DialectType dialect,
            DialectId dialectId,
            ProvisionMode mode,
            int schemasCreated,
            int tablesDropped,
            int tablesCreated,
            int foreignKeysAdded,
            int tablesSkippedExisting,
            List<String> executedStatements,
            List<String> warnings,
            long durationMs
    ) {
        public ProvisionResult(
                DialectType dialect, ProvisionMode mode, int schemasCreated, int tablesDropped,
                int tablesCreated, int foreignKeysAdded, int tablesSkippedExisting,
                List<String> executedStatements, List<String> warnings, long durationMs
        ) {
            this(dialect, DialectId.from(dialect), mode, schemasCreated, tablesDropped, tablesCreated,
                    foreignKeysAdded, tablesSkippedExisting, executedStatements, warnings, durationMs);
        }

        public static ProvisionResult of(
                DialectId dialectId, ProvisionMode mode, int schemasCreated, int tablesDropped,
                int tablesCreated, int foreignKeysAdded, int tablesSkippedExisting,
                List<String> executedStatements, List<String> warnings, long durationMs
        ) {
            return new ProvisionResult(
                    (dialectId == null ? DialectId.GENERIC : dialectId).toLegacyTypeOrGeneric(),
                    dialectId == null ? DialectId.GENERIC : dialectId, mode, schemasCreated, tablesDropped,
                    tablesCreated, foreignKeysAdded, tablesSkippedExisting, executedStatements, warnings, durationMs);
        }

        public ProvisionResult {
            dialectId = dialectId == null ? DialectId.from(dialect) : dialectId;
            dialect = dialect == null ? dialectId.toLegacyTypeOrGeneric() : dialect;
            mode = mode == null ? ProvisionMode.CREATE_MISSING : mode;
            executedStatements = executedStatements == null ? List.of() : List.copyOf(executedStatements);
            warnings = warnings == null ? List.of() : List.copyOf(warnings);
        }
    }

    /** Extracts a human confirmation token (DB / service name / SID) from a JDBC URL, or {@code "TARGET"}. */
    public static String extractTargetDatabaseToken(String jdbcUrl) {
        return TargetSchemaProvisionSupport.extractDatabaseToken(jdbcUrl);
    }

    /** Enforces SSRF, protected-host, and destructive confirmation gates prior to any DDL execution. */
    public static void validateSafetyGates(
            String jdbcUrl, ProvisionOptions options, boolean allowPrivateHosts
    ) {
        ProvisionOptions opts = options == null ? ProvisionOptions.safeAdditive(true) : options;
        JdbcSecurityValidator.validateJdbcUrl(jdbcUrl, allowPrivateHosts);

        String matchedPattern = TargetSchemaProvisionSupport.findMatchingProtectedPattern(
                jdbcUrl, opts.protectedHostPatterns());
        if (matchedPattern != null && !opts.allowProtectedHost()) {
            String action = opts.mode() == ProvisionMode.CLEAN_RECREATE
                    ? "destructive CLEAN_RECREATE" : "schema DDL provisioning";
            throw new SecurityException("Refusing " + action + " against protected host pattern '"
                    + matchedPattern + "' for target " + JdbcSecurityValidator.redactJdbcUrl(jdbcUrl)
                    + ". Set allowProtectedHost=true only if intentional.");
        }

        if (opts.mode() == ProvisionMode.CLEAN_RECREATE) {
            if (!opts.confirmDestructiveRecreate()) {
                throw new IllegalArgumentException(
                        "Destructive CLEAN_RECREATE requires explicit confirmation (confirmDestructiveRecreate=true).");
            }
            String expectedToken = extractTargetDatabaseToken(jdbcUrl);
            if (opts.confirmTargetToken() == null
                    || !expectedToken.equalsIgnoreCase(opts.confirmTargetToken())) {
                throw new IllegalArgumentException(
                        "Destructive CLEAN_RECREATE requires confirmTargetToken matching target database '"
                                + expectedToken + "'.");
            }
        }
    }

    /** Performs read-only metadata inspection of the target DB and returns a deterministic {@link ProvisionPlan}. */
    public static ProvisionPlan plan(
            Connection targetConn,
            DialectType dialectType,
            List<TableDef> tablesInTopologicalOrder,
            ProvisionOptions options,
            String jdbcUrlForToken
    ) throws SQLException {
        return planForDialect(targetConn, DialectId.from(dialectType), tablesInTopologicalOrder, options, jdbcUrlForToken);
    }

    public static ProvisionPlan planForDialect(
            Connection targetConn,
            DialectId dialectId,
            List<TableDef> tablesInTopologicalOrder,
            ProvisionOptions options,
            String jdbcUrlForToken
    ) throws SQLException {
        Objects.requireNonNull(targetConn, "targetConn must not be null");
        DialectId resolvedDialect = dialectId == null ? DialectId.GENERIC : dialectId;
        DatabaseDialect dialect = DialectRegistry.get(resolvedDialect);
        ProvisionOptions opts = options == null ? ProvisionOptions.safeAdditive(true) : options;
        List<TableDef> tables = tablesInTopologicalOrder == null ? List.of() : List.copyOf(tablesInTopologicalOrder);
        String dbToken = extractTargetDatabaseToken(jdbcUrlForToken);
        Set<String> existingSchemas = TargetSchemaProvisionSupport.loadExistingSchemasUpper(targetConn, resolvedDialect);

        if (opts.mode() == ProvisionMode.CLEAN_RECREATE) {
            return planCleanRecreate(resolvedDialect, dialect, tables, opts, dbToken, existingSchemas);
        }
        return planCreateMissing(targetConn, resolvedDialect, dialect, tables, opts, dbToken, existingSchemas);
    }

    private static ProvisionPlan planCleanRecreate(
            DialectId resolvedDialect, DatabaseDialect dialect, List<TableDef> tables,
            ProvisionOptions opts, String dbToken, Set<String> existingSchemas
    ) {
        DdlOptions ddlOpts = new DdlOptions(true, opts.includeCheckConstraints(), opts.deferForeignKeys(), true);
        GeneratedDdlBundle bundle = DialectDdlGenerator.generate(resolvedDialect, tables, ddlOpts);
        List<String> schemaStmts = TargetSchemaProvisionSupport.filterExistingSchemas(
                resolvedDialect, dialect, tables, bundle.schemaStatements(), existingSchemas);
        List<TableProvisionPlan> tablePlans = new ArrayList<>(tables.size());
        for (int i = 0; i < tables.size(); i++) {
            TableDef t = tables.get(i);
            List<String> ddl = new ArrayList<>();
            ddl.add(bundle.dropStatements().get(tables.size() - 1 - i));
            ddl.add(bundle.createTableStatements().get(i));
            TargetSchemaProvisionSupport.appendTableFkStatements(dialect, t, bundle.foreignKeyStatements(), ddl);
            tablePlans.add(new TableProvisionPlan(
                    t.id().qualifiedName(), TableProvisionStatus.WILL_RECREATE, List.of(), ddl));
        }
        return ProvisionPlan.of(resolvedDialect, ProvisionMode.CLEAN_RECREATE, true, opts.deferForeignKeys(),
                dbToken, tablePlans, bundle.dropStatements(), schemaStmts,
                bundle.createTableStatements(), bundle.foreignKeyStatements(), List.of());
    }

    private static ProvisionPlan planCreateMissing(
            Connection targetConn, DialectId resolvedDialect, DatabaseDialect dialect, List<TableDef> tables,
            ProvisionOptions opts, String dbToken, Set<String> existingSchemas
    ) throws SQLException {
        List<TableDef> missingTables = new ArrayList<>();
        Map<TableId, Integer> missingIndex = new HashMap<>();
        Map<TableId, TableProvisionStatus> statuses = new HashMap<>();
        Map<TableId, List<String>> tableWarnings = new HashMap<>();
        List<String> planWarnings = new ArrayList<>();

        for (TableDef table : tables) {
            Set<String> liveCols = TargetSchemaProvisionSupport.inspectLiveColumns(targetConn, resolvedDialect, table);
            if (liveCols.isEmpty()) {
                missingIndex.put(table.id(), missingTables.size());
                missingTables.add(table);
                statuses.put(table.id(), TableProvisionStatus.MISSING);
            } else {
                List<String> driftWarnings = TargetSchemaProvisionSupport.findMissingColumns(table, liveCols);
                statuses.put(table.id(), driftWarnings.isEmpty()
                        ? TableProvisionStatus.EXISTS_COMPATIBLE : TableProvisionStatus.EXISTS_WITH_DRIFT);
                if (!driftWarnings.isEmpty()) {
                    tableWarnings.put(table.id(), driftWarnings);
                    planWarnings.addAll(driftWarnings);
                }
            }
        }

        GeneratedDdlBundle bundle = missingTables.isEmpty()
                ? new GeneratedDdlBundle(resolvedDialect, List.of(), List.of(), List.of(), List.of())
                : DialectDdlGenerator.generate(resolvedDialect, missingTables,
                        new DdlOptions(true, opts.includeCheckConstraints(), opts.deferForeignKeys(), false));
        List<String> schemaStmts = TargetSchemaProvisionSupport.filterExistingSchemas(
                resolvedDialect, dialect, missingTables, bundle.schemaStatements(), existingSchemas);

        List<TableProvisionPlan> tablePlans = new ArrayList<>(tables.size());
        for (TableDef table : tables) {
            List<String> ddl = new ArrayList<>();
            Integer idx = missingIndex.get(table.id());
            if (idx != null) {
                ddl.add(bundle.createTableStatements().get(idx));
                TargetSchemaProvisionSupport.appendTableFkStatements(
                        dialect, table, bundle.foreignKeyStatements(), ddl);
            }
            tablePlans.add(new TableProvisionPlan(table.id().qualifiedName(), statuses.get(table.id()),
                    tableWarnings.getOrDefault(table.id(), List.of()), ddl));
        }

        return ProvisionPlan.of(resolvedDialect, ProvisionMode.CREATE_MISSING, false, opts.deferForeignKeys(),
                dbToken, tablePlans, List.of(), schemaStmts,
                bundle.createTableStatements(), bundle.foreignKeyStatements(), planWarnings);
    }

    /** Validates safety gates and executes planned DDL statements against {@code targetConn}. */
    public static ProvisionResult apply(
            Connection targetConn,
            ProvisionPlan plan,
            ProvisionOptions options,
            String jdbcUrl,
            boolean allowPrivateHosts,
            boolean applyForeignKeysNow
    ) throws SQLException {
        Objects.requireNonNull(targetConn, "targetConn must not be null");
        Objects.requireNonNull(plan, "plan must not be null");
        ProvisionOptions opts = options == null ? ProvisionOptions.safeAdditive(plan.deferForeignKeys()) : options;
        if ((plan.mode() == ProvisionMode.CLEAN_RECREATE || opts.mode() == ProvisionMode.CLEAN_RECREATE)
                && plan.mode() != opts.mode()) {
            throw new IllegalArgumentException("ProvisionPlan mode (" + plan.mode()
                    + ") must match ProvisionOptions mode (" + opts.mode() + ") for CLEAN_RECREATE.");
        }
        validateSafetyGates(jdbcUrl, opts, allowPrivateHosts);

        long startNanos = System.nanoTime();
        int skipped = (int) plan.tables().stream()
                .filter(t -> t.status() == TableProvisionStatus.EXISTS_COMPATIBLE
                        || t.status() == TableProvisionStatus.EXISTS_WITH_DRIFT)
                .count();
        int schemasCreated = 0;
        int tablesDropped = 0;
        int tablesCreated = 0;
        int foreignKeysAdded = 0;
        List<String> executed = new ArrayList<>();
        List<String> warnings = new ArrayList<>(plan.warnings());

        try (Statement st = targetConn.createStatement()) {
            st.setQueryTimeout(DDL_QUERY_TIMEOUT_SECONDS);
            for (String sql : plan.schemaStatements()) {
                st.execute(sql);
                executed.add(sql);
                schemasCreated++;
            }
            for (String sql : plan.dropStatements()) {
                try {
                    st.execute(sql);
                    executed.add(sql);
                    tablesDropped++;
                } catch (SQLException e) {
                    if (TargetSchemaProvisionSupport.isIgnorableDropError(plan.dialectId(), e)) {
                        warnings.add("Ignored DROP TABLE for non-existent object [" + sql + "]: " + e.getMessage());
                    } else {
                        throw e;
                    }
                }
            }
            for (String sql : plan.createTableStatements()) {
                st.execute(sql);
                executed.add(sql);
                tablesCreated++;
            }
            if (applyForeignKeysNow) {
                for (String sql : plan.foreignKeyStatements()) {
                    TargetSchemaProvisionSupport.applyOracleCrossSchemaGrantIfNeeded(st, plan.dialectId(), sql);
                    st.execute(sql);
                    executed.add(sql);
                    foreignKeysAdded++;
                }
            }
        }
        if (!targetConn.getAutoCommit()) {
            targetConn.commit();
        }
        return ProvisionResult.of(plan.dialectId(), plan.mode(), schemasCreated, tablesDropped,
                tablesCreated, foreignKeysAdded, skipped, executed, warnings,
                (System.nanoTime() - startNanos) / 1_000_000L);
    }

    /** Executes deferred {@code ALTER TABLE ... ADD CONSTRAINT FOREIGN KEY} statements after data load. */
    public static ProvisionResult applyDeferredForeignKeys(
            Connection targetConn, ProvisionPlan plan
    ) throws SQLException {
        Objects.requireNonNull(targetConn, "targetConn must not be null");
        Objects.requireNonNull(plan, "plan must not be null");
        long startNanos = System.nanoTime();
        List<String> executed = new ArrayList<>();
        int added = 0;
        if (!plan.foreignKeyStatements().isEmpty()) {
            try (Statement st = targetConn.createStatement()) {
                st.setQueryTimeout(DDL_QUERY_TIMEOUT_SECONDS);
                for (String sql : plan.foreignKeyStatements()) {
                    TargetSchemaProvisionSupport.applyOracleCrossSchemaGrantIfNeeded(st, plan.dialectId(), sql);
                    st.execute(sql);
                    executed.add(sql);
                    added++;
                }
            }
            if (!targetConn.getAutoCommit()) {
                targetConn.commit();
            }
        }
        return ProvisionResult.of(plan.dialectId(), plan.mode(), 0, 0, 0, added, 0, executed, List.of(),
                (System.nanoTime() - startNanos) / 1_000_000L);
    }
}
