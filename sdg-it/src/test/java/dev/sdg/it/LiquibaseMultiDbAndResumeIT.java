package dev.sdg.it;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.ProjectConfigLoader;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.generator.ExistingKeyProvider;
import dev.sdg.core.generator.QualityReport;
import dev.sdg.core.generator.SyntheticDataGenerator;
import dev.sdg.core.parser.DdlSchemaParser;
import dev.sdg.core.planner.DependencyPlanner;
import dev.sdg.core.planner.GenerationPlan;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.exporters.BulkLoadOptions;
import dev.sdg.exporters.JdbcBatchExporter;
import dev.sdg.exporters.JdbcRunRollback;
import dev.sdg.server.storage.MetaSchemaDdlExporter;
import liquibase.Contexts;
import liquibase.LabelExpression;
import liquibase.Liquibase;
import liquibase.database.Database;
import liquibase.database.DatabaseFactory;
import liquibase.database.jvm.JdbcConnection;
import liquibase.resource.ClassLoaderResourceAccessor;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mssqlserver.MSSQLServerContainer;
import org.testcontainers.mysql.MySQLContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Real-database Liquibase migration &amp; JDBC rollback/idempotency integration tests:
 * <ul>
 *   <li>PostgreSQL 17 (PR): full {@code db.changelog-master.yaml} migration from empty DB to HEAD,
 *       idempotent re-run, plus {@code ecommerce-postgres} {@link JdbcBatchExporter} manifest load,
 *       surgical {@link JdbcRunRollback} to 0 rows, and clean idempotent reload.</li>
 *   <li>MySQL 8.4 (PR): full {@code db.changelog-master.yaml} migration from empty DB to HEAD
 *       and idempotent re-run.</li>
 *   <li>SQL Server 2022 ({@code @Tag("enterprise-db")}, nightly matrix): full
 *       {@code db.changelog-master.yaml} migration from empty DB to HEAD and idempotent re-run.</li>
 * </ul>
 */
class LiquibaseMultiDbAndResumeIT {

    @Nested
    @Testcontainers
    class PostgresLiquibaseAndRollbackTests {

        @Container
        private final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:17-alpine");

        @Test
        void migratesFullChangelogIdempotentlyAndVerifiesJdbcRollbackAndReload(@TempDir Path tempDir) throws Exception {
            // 1. Run full Liquibase changelog from empty PostgreSQL 17 DB to HEAD and verify idempotent re-run
            try (HikariDataSource ds = createPool(
                    "pg-liquibase-it", postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())) {
                long firstChangeSetCount = runLiquibaseAndVerifyTables(ds);
                assertThat(firstChangeSetCount).isGreaterThanOrEqualTo(7L);

                // Re-running Liquibase update against an already-migrated DB must be a clean no-op
                long secondChangeSetCount = runLiquibaseAndVerifyTables(ds);
                assertThat(secondChangeSetCount).isEqualTo(firstChangeSetCount);
            }

            // 2. Load examples/ecommerce-postgres via JdbcBatchExporter with rollback manifest enabled,
            //    verify rows exist, surgically rollback via JdbcRunRollback to 0 rows, and reload cleanly.
            Path ecomDir = resolveRepoPath("examples/ecommerce-postgres");
            Path schemaPath = ecomDir.resolve("schema.sql");
            String ddl = Files.readString(schemaPath, StandardCharsets.UTF_8);

            SchemaModel schema = new DdlSchemaParser().parseFiles(List.of(schemaPath), DialectType.POSTGRESQL);
            ProjectConfig config = new ProjectConfigLoader().load(ecomDir.resolve("sdg-project.yaml"));
            config.setSeed(2026L);
            GenerationPlan plan = new DependencyPlanner().plan(schema, config);
            SyntheticDataGenerator generator = new SyntheticDataGenerator();

            try (Connection conn = DriverManager.getConnection(
                    postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())) {
                try (Statement st = conn.createStatement()) {
                    st.execute("DROP SCHEMA IF EXISTS shop CASCADE");
                    for (String stmtSql : splitStandardSql(ddl)) {
                        st.execute(stmtSql);
                    }
                }

                // Initial load with rollback manifest enabled
                Path manifestsDir1 = tempDir.resolve("manifests-run1");
                Path manifestPath;
                QualityReport report1;
                try (JdbcBatchExporter exporter = new JdbcBatchExporter(
                        conn, postgres.getJdbcUrl(), config, DialectType.POSTGRESQL, plan,
                        JdbcBatchExporter.LoadMode.APPEND, false, manifestsDir1, null)) {
                    exporter.setBulkLoadOptions(BulkLoadOptions.jdbcBatch());
                    report1 = generator.generate(schema, config, exporter, ecomDir, ExistingKeyProvider.EMPTY);
                    manifestPath = exporter.manifestPath();
                }

                assertThat(report1.allForeignKeysVerified()).isTrue();
                assertThat(manifestPath).isNotNull().exists();

                long categories1 = queryLong(conn, "SELECT COUNT(*) FROM shop.categories");
                long customers1 = queryLong(conn, "SELECT COUNT(*) FROM shop.customers");
                long orders1 = queryLong(conn, "SELECT COUNT(*) FROM shop.orders");
                long notes1 = queryLong(conn, "SELECT COUNT(*) FROM shop.activity_notes");
                long totalLoaded1 = categories1 + customers1 + orders1 + notes1;

                assertThat(categories1).isEqualTo(5L);
                assertThat(customers1).isEqualTo(200L);
                assertThat(orders1).isGreaterThan(0L);
                assertThat(notes1).isEqualTo(150L);

                // Surgical rollback using manifest deletes all inserted rows cleanly back to 0
                JdbcRunRollback.RollbackResult rb = new JdbcRunRollback().rollback(conn, manifestPath, 100);
                assertThat(rb.totalDeleted()).isEqualTo(totalLoaded1);

                assertThat(queryLong(conn, "SELECT COUNT(*) FROM shop.categories")).isZero();
                assertThat(queryLong(conn, "SELECT COUNT(*) FROM shop.customers")).isZero();
                assertThat(queryLong(conn, "SELECT COUNT(*) FROM shop.orders")).isZero();
                assertThat(queryLong(conn, "SELECT COUNT(*) FROM shop.activity_notes")).isZero();

                // Idempotent reload after rollback repopulates identical deterministic row counts cleanly
                Path manifestsDir2 = tempDir.resolve("manifests-run2");
                QualityReport report2;
                try (JdbcBatchExporter reloadExporter = new JdbcBatchExporter(
                        conn, postgres.getJdbcUrl(), config, DialectType.POSTGRESQL, plan,
                        JdbcBatchExporter.LoadMode.APPEND, false, manifestsDir2, null)) {
                    reloadExporter.setBulkLoadOptions(BulkLoadOptions.jdbcBatch());
                    report2 = generator.generate(schema, config, reloadExporter, ecomDir, ExistingKeyProvider.EMPTY);
                    assertThat(reloadExporter.manifestPath()).isNotNull().exists();
                }

                assertThat(report2.allForeignKeysVerified()).isTrue();
                assertThat(queryLong(conn, "SELECT COUNT(*) FROM shop.categories")).isEqualTo(categories1);
                assertThat(queryLong(conn, "SELECT COUNT(*) FROM shop.customers")).isEqualTo(customers1);
                assertThat(queryLong(conn, "SELECT COUNT(*) FROM shop.orders")).isEqualTo(orders1);
                assertThat(queryLong(conn, "SELECT COUNT(*) FROM shop.activity_notes")).isEqualTo(notes1);
            }
        }
    }

    @Nested
    @Testcontainers
    class MySqlLiquibaseTests {

        @Container
        private final MySQLContainer mysql = new MySQLContainer("mysql:8.4");

        @Test
        void migratesFullChangelogFromEmptyDatabaseToHeadIdempotently() throws Exception {
            try (HikariDataSource ds = createPool(
                    "mysql-liquibase-it", mysql.getJdbcUrl(), mysql.getUsername(), mysql.getPassword())) {
                long firstCount = runLiquibaseAndVerifyTables(ds);
                assertThat(firstCount).isGreaterThanOrEqualTo(7L);

                long secondCount = runLiquibaseAndVerifyTables(ds);
                assertThat(secondCount).isEqualTo(firstCount);
            }
        }
    }

    @Nested
    @Tag("enterprise-db")
    @Testcontainers
    class SqlServerLiquibaseTests {

        @Container
        private final MSSQLServerContainer mssql = new MSSQLServerContainer("mcr.microsoft.com/mssql/server:2022-latest")
                .acceptLicense();

        @Test
        void migratesFullChangelogFromEmptyDatabaseToHeadIdempotently() throws Exception {
            try (Connection masterConn = DriverManager.getConnection(
                    mssql.getJdbcUrl(), mssql.getUsername(), mssql.getPassword());
                 Statement st = masterConn.createStatement()) {
                st.execute("IF DB_ID(N'sdg_meta_it') IS NULL CREATE DATABASE [sdg_meta_it]");
            }

            String dbUrl = withSqlServerDatabase(mssql.getJdbcUrl(), "sdg_meta_it");
            try (HikariDataSource ds = createPool("mssql-liquibase-it", dbUrl, mssql.getUsername(), mssql.getPassword())) {
                long firstCount = runLiquibaseAndVerifyTables(ds);
                assertThat(firstCount).isGreaterThanOrEqualTo(7L);

                long secondCount = runLiquibaseAndVerifyTables(ds);
                assertThat(secondCount).isEqualTo(firstCount);
            }
        }
    }

    private static long runLiquibaseAndVerifyTables(HikariDataSource ds) throws Exception {
        String changeLogTable;
        try (Connection conn = ds.getConnection()) {
            Database database = DatabaseFactory.getInstance()
                    .findCorrectDatabaseImplementation(new JdbcConnection(conn));
            changeLogTable = database.getDatabaseChangeLogTableName();
            ClassLoaderResourceAccessor accessor = new ClassLoaderResourceAccessor(
                    LiquibaseMultiDbAndResumeIT.class.getClassLoader());
            try (Liquibase liquibase = new Liquibase(MetaSchemaDdlExporter.MASTER_CHANGELOG, accessor, database)) {
                liquibase.update(new Contexts(), new LabelExpression());
            }
        }

        try (Connection verifyConn = ds.getConnection()) {
            for (String table : MetaSchemaDdlExporter.REQUIRED_TABLES) {
                try (Statement st = verifyConn.createStatement()) {
                    st.execute("SELECT 1 FROM " + table + " WHERE 1 = 0");
                }
            }
            return queryLong(verifyConn, "SELECT COUNT(*) FROM " + changeLogTable);
        }
    }

    private static HikariDataSource createPool(String poolName, String url, String user, String pass) {
        HikariConfig hc = new HikariConfig();
        hc.setPoolName(poolName);
        hc.setJdbcUrl(url);
        hc.setUsername(user);
        hc.setPassword(pass);
        hc.setMaximumPoolSize(4);
        return new HikariDataSource(hc);
    }

    private static long queryLong(Connection conn, String sql) throws SQLException {
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            assertThat(rs.next()).isTrue();
            return rs.getLong(1);
        }
    }

    private static String withSqlServerDatabase(String jdbcUrl, String databaseName) {
        String base = jdbcUrl.replaceAll("(?i);?databaseName=[^;]*", "");
        String sep = base.endsWith(";") ? "" : ";";
        String out = base + sep + "databaseName=" + databaseName;
        if (!out.toLowerCase(Locale.ROOT).contains("trustservercertificate=")) {
            out += ";trustServerCertificate=true";
        }
        return out;
    }

    private static List<String> splitStandardSql(String sql) {
        List<String> statements = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean inSingleQuote = false;
        boolean inLineComment = false;
        for (int i = 0; i < sql.length(); i++) {
            char c = sql.charAt(i);
            char next = (i + 1 < sql.length()) ? sql.charAt(i + 1) : '\0';
            if (inLineComment) {
                if (c == '\n') inLineComment = false;
                continue;
            }
            if (!inSingleQuote && c == '-' && next == '-') {
                inLineComment = true;
                i++;
                continue;
            }
            if (c == '\'') {
                if (inSingleQuote && next == '\'') {
                    cur.append("''");
                    i++;
                    continue;
                }
                inSingleQuote = !inSingleQuote;
                cur.append(c);
                continue;
            }
            if (c == ';' && !inSingleQuote) {
                String trimmed = cur.toString().trim();
                if (!trimmed.isEmpty()) statements.add(trimmed);
                cur.setLength(0);
                continue;
            }
            cur.append(c);
        }
        String tail = cur.toString().trim();
        if (!tail.isEmpty()) statements.add(tail);
        return statements;
    }

    private static Path resolveRepoPath(String relative) {
        Path direct = Path.of(relative).toAbsolutePath().normalize();
        if (Files.exists(direct)) return direct;
        Path parent = Path.of("..").resolve(relative).toAbsolutePath().normalize();
        if (Files.exists(parent)) return parent;
        throw new IllegalStateException("Could not locate repository path: " + relative);
    }
}
