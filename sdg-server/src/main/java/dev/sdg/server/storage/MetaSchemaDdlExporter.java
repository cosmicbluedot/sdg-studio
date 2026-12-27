package dev.sdg.server.storage;

import liquibase.Contexts;
import liquibase.LabelExpression;
import liquibase.Liquibase;
import liquibase.database.Database;
import liquibase.database.DatabaseFactory;
import liquibase.database.OfflineConnection;
import liquibase.resource.ClassLoaderResourceAccessor;

import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Generates clean, DBA-reviewable, dialect-specific SQL DDL scripts directly from SDG Studio's
 * Liquibase changelogs using Liquibase's built-in offline engine — <b>zero database connection required</b>.
 *
 * <p>Supports DBA-governed organizations where runtime app DB accounts only have DML privileges
 * ({@code SDG_META_DB_MIGRATION_MODE=validate}).
 */
public final class MetaSchemaDdlExporter {

    public static final String MASTER_CHANGELOG = "db/changelog/db.changelog-master.yaml";

    public static final List<String> REQUIRED_TABLES = List.of(
            "sdg_projects",
            "sdg_project_files",
            "sdg_project_revisions",
            "sdg_runs",
            "sdg_audit_log",
            "sdg_users",
            "sdg_project_memberships",
            "sdg_api_tokens",
            "sdg_teams",
            "sdg_team_members",
            "sdg_vend_scenarios",
            "sdg_vend_leases",
            "sdg_idempotency_keys",
            "sdg_dist_locks",
            "sdg_webhooks",
            "sdg_webhook_deliveries",
            "sdg_crypto_keys",
            "sdg_copy_checkpoints"
    );

    private static final Map<String, String> DIALECT_SHORT_NAMES = Map.ofEntries(
            Map.entry("postgresql", "postgresql"),
            Map.entry("postgres", "postgresql"),
            Map.entry("pg", "postgresql"),
            Map.entry("mssql", "mssql"),
            Map.entry("sqlserver", "mssql"),
            Map.entry("sql_server", "mssql"),
            Map.entry("db2", "db2"),
            Map.entry("db2_luw", "db2"),
            Map.entry("db2_zos", "db2z"),
            Map.entry("db2z", "db2z"),
            Map.entry("oracle", "oracle"),
            Map.entry("mysql", "mysql"),
            Map.entry("mariadb", "mariadb"),
            Map.entry("h2", "h2")
    );

    private MetaSchemaDdlExporter() {}

    public static String exportSql(String dialect, String schemaOrNull) throws Exception {
        String key = dialect == null ? "postgresql" : dialect.trim().toLowerCase(Locale.ROOT);
        String shortName = DIALECT_SHORT_NAMES.get(key);
        if (shortName == null) {
            throw new IllegalArgumentException(
                    "Unsupported dialect '" + dialect + "'. Supported: postgresql, mssql, db2, db2_zos, oracle, mysql, mariadb, h2");
        }

        ClassLoaderResourceAccessor accessor = new ClassLoaderResourceAccessor(
                MetaSchemaDdlExporter.class.getClassLoader()
        );
        // Use a unique non-existent temp changeLogFile per invocation so Liquibase offline mode
        // always renders full fresh DDL and never leaves or reuses a stale databasechangelog.csv in CWD.
        Path tmpCsv = Files.createTempFile("sdg-lb-offline-", ".csv");
        Files.deleteIfExists(tmpCsv);
        try {
            String offlineUrl = "offline:" + shortName
                    + "?outputLiquibaseSql=false&changeLogFile=" + tmpCsv.toAbsolutePath();
            OfflineConnection conn = new OfflineConnection(offlineUrl, accessor);
            Database database = DatabaseFactory.getInstance().findCorrectDatabaseImplementation(conn);
            if (schemaOrNull != null && !schemaOrNull.isBlank()) {
                database.setDefaultSchemaName(schemaOrNull.trim());
            }

            StringWriter out = new StringWriter();
            out.append("-- ============================================================================\n");
            out.append("-- SDG Studio Enterprise Metadata Schema DDL (DBA Change-Ticket Export)\n");
            out.append("-- Dialect : ").append(shortName.toUpperCase(Locale.ROOT)).append('\n');
            if (schemaOrNull != null && !schemaOrNull.isBlank()) {
                out.append("-- Schema  : ").append(schemaOrNull.trim()).append('\n');
            }
            out.append("-- Runtime : Start sdg-server with SDG_META_DB_MIGRATION_MODE=validate (DML-only)\n");
            out.append("-- ============================================================================\n\n");

            try (Liquibase liquibase = new Liquibase(MASTER_CHANGELOG, accessor, database)) {
                liquibase.update(new Contexts(), new LabelExpression(), out);
            }
            return out.toString();
        } finally {
            Files.deleteIfExists(tmpCsv);
        }
    }
}
