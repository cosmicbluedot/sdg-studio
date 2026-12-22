package dev.sdg.it;

import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.TableConfig;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.generator.ExistingKeyProvider;
import dev.sdg.core.generator.SyntheticDataGenerator;
import dev.sdg.core.planner.DependencyPlanner;
import dev.sdg.core.planner.GenerationPlan;
import dev.sdg.core.schema.CheckConstraintDef;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.ForeignKeyDef;
import dev.sdg.core.schema.LogicalType;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.schema.TableId;
import dev.sdg.core.view.ViewConstraintCompiler;
import dev.sdg.core.view.ViewSynthesisModels.ViewSynthesisOptions;
import dev.sdg.core.view.ViewSynthesisModels.ViewSynthesisPlan;
import dev.sdg.exporters.BulkLoadOptions;
import dev.sdg.exporters.JdbcBatchExporter;
import dev.sdg.exporters.TargetSchemaProvisioner;
import dev.sdg.exporters.TargetSchemaProvisioner.ProvisionMode;
import dev.sdg.exporters.TargetSchemaProvisioner.ProvisionOptions;
import dev.sdg.exporters.TargetSchemaProvisioner.ProvisionPlan;
import dev.sdg.exporters.TargetSchemaProvisioner.ProvisionResult;
import dev.sdg.exporters.TargetSchemaProvisioner.TableProvisionPlan;
import dev.sdg.exporters.TargetSchemaProvisioner.TableProvisionStatus;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Real-database Testcontainers integration tests verifying end-to-end
 * {@link TargetSchemaProvisioner} workflows ({@code CREATE_MISSING}, deferred FKs, idempotency,
 * guarded {@code CLEAN_RECREATE}) and live SQL {@code CREATE VIEW} synthesis via
 * {@link ViewConstraintCompiler} on both PostgreSQL 17 and MySQL 8.4.
 */
@Testcontainers
class TargetProvisionAndViewSynthesisIT {

    private static final String SCHEMA = "sdg_prov";
    private static final String VIP_ORDERS_VIEW_SQL = """
            CREATE VIEW sdg_prov.v_vip_orders AS
            SELECT c.id, c.email, o.id AS order_id, o.amount
            FROM sdg_prov.customers c
            JOIN sdg_prov.orders o ON o.customer_id = c.id
            WHERE c.tier = 'VIP'
              AND o.status = 'PAID'
              AND o.amount >= 500
            """;

    @Container
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:17-alpine");

    @Container
    static final MySQLContainer mysql = new MySQLContainer("mysql:8.4")
            .withUsername("root");

    @Test
    void postgres17TargetProvisioningDeferredFksCleanRecreateAndRealViewSynthesis(@TempDir Path tempDir) throws Exception {
        String jdbcUrl = postgres.getJdbcUrl();
        try (Connection conn = DriverManager.getConnection(jdbcUrl, postgres.getUsername(), postgres.getPassword())) {
            verifyProvisionAndViewSynthesis(
                    conn, jdbcUrl, postgres.getDatabaseName(), DialectType.POSTGRESQL, tempDir.resolve("pg"));
        }
    }

    @Test
    void mysql84TargetProvisioningDeferredFksCleanRecreateAndRealViewSynthesis(@TempDir Path tempDir) throws Exception {
        String jdbcUrl = mysql.getJdbcUrl();
        try (Connection conn = DriverManager.getConnection(jdbcUrl, mysql.getUsername(), mysql.getPassword())) {
            verifyProvisionAndViewSynthesis(
                    conn, jdbcUrl, mysql.getDatabaseName(), DialectType.MYSQL, tempDir.resolve("mysql"));
        }
    }

    private static void verifyProvisionAndViewSynthesis(
            Connection conn,
            String jdbcUrl,
            String expectedDbToken,
            DialectType dialect,
            Path workDir
    ) throws Exception {
        List<TableDef> tables = buildTargetTables();
        SchemaModel schema = new SchemaModel(dialect, tables);
        SyntheticDataGenerator generator = new SyntheticDataGenerator();

        // 1. Plan additive CREATE_MISSING on brand-new empty schema sdg_prov (with deferred FKs)
        ProvisionOptions additiveOpts = ProvisionOptions.safeAdditive(true);
        ProvisionPlan initialPlan = TargetSchemaProvisioner.plan(conn, dialect, tables, additiveOpts, jdbcUrl);
        assertThat(initialPlan.mode()).isEqualTo(ProvisionMode.CREATE_MISSING);
        assertThat(initialPlan.destructive()).isFalse();
        assertThat(initialPlan.hasPendingChanges()).isTrue();
        assertThat(initialPlan.targetDatabaseToken()).isEqualToIgnoringCase(expectedDbToken);
        assertThat(initialPlan.schemaStatements()).hasSize(1);
        assertThat(initialPlan.dropStatements()).isEmpty();
        assertThat(initialPlan.createTableStatements()).hasSize(2);
        assertThat(initialPlan.foreignKeyStatements()).hasSize(1);
        assertThat(initialPlan.tables()).extracting(TableProvisionPlan::status)
                .containsExactly(TableProvisionStatus.MISSING, TableProvisionStatus.MISSING);

        // 2. Apply schema + tables WITHOUT foreign keys yet
        ProvisionResult preLoad = TargetSchemaProvisioner.apply(conn, initialPlan, additiveOpts, jdbcUrl, true, false);
        assertThat(preLoad.schemasCreated()).isEqualTo(1);
        assertThat(preLoad.tablesDropped()).isZero();
        assertThat(preLoad.tablesCreated()).isEqualTo(2);
        assertThat(preLoad.foreignKeysAdded()).isZero();

        // 3. Load synthetic data via JdbcBatchExporter while FKs are deferred
        ProjectConfig initialConfig = baseProjectConfig(dialect);
        GenerationPlan initialGenPlan = new DependencyPlanner().plan(schema, initialConfig);
        try (JdbcBatchExporter exporter = new JdbcBatchExporter(
                conn, jdbcUrl, initialConfig, dialect, initialGenPlan,
                JdbcBatchExporter.LoadMode.APPEND, false, workDir.resolve("manifests-initial"), null)) {
            exporter.setBulkLoadOptions(BulkLoadOptions.jdbcBatch());
            generator.generate(schema, initialConfig, exporter, workDir, ExistingKeyProvider.EMPTY);
        }
        assertThat(queryLong(conn, "SELECT COUNT(*) FROM sdg_prov.customers")).isEqualTo(10L);
        assertThat(queryLong(conn, "SELECT COUNT(*) FROM sdg_prov.orders")).isEqualTo(25L);

        // 4. Apply deferred foreign keys and verify real DB FK enforcement
        ProvisionResult deferredFkRes = TargetSchemaProvisioner.applyDeferredForeignKeys(conn, initialPlan);
        assertThat(deferredFkRes.foreignKeysAdded()).isEqualTo(1);
        try (Statement st = conn.createStatement()) {
            assertThatThrownBy(() -> st.execute(
                    "INSERT INTO sdg_prov.orders (id, customer_id, status, amount) "
                            + "VALUES (999999, 888888, 'PAID', 750.00)"))
                    .as("Target DB must enforce deferred foreign key after applyDeferredForeignKeys")
                    .isInstanceOf(SQLException.class);
        }

        // 5. Re-plan must be 100% idempotent with zero pending changes
        ProvisionPlan replan = TargetSchemaProvisioner.plan(conn, dialect, tables, additiveOpts, jdbcUrl);
        assertThat(replan.hasPendingChanges()).isFalse();
        assertThat(replan.toSqlScript()).isEmpty();
        assertThat(replan.tables()).extracting(TableProvisionPlan::status)
                .containsExactly(TableProvisionStatus.EXISTS_COMPATIBLE, TableProvisionStatus.EXISTS_COMPATIBLE);

        // 6. Verify guarded CLEAN_RECREATE refuses bad token and succeeds with matching token
        ProvisionOptions badTokenOpts = ProvisionOptions.cleanRecreate(true, "wrong_target_token", false);
        ProvisionPlan recreatePlan = TargetSchemaProvisioner.plan(
                conn, dialect, tables, ProvisionOptions.cleanRecreate(true, expectedDbToken, false), jdbcUrl);
        assertThat(recreatePlan.destructive()).isTrue();
        assertThat(recreatePlan.dropStatements()).hasSize(2);
        assertThat(recreatePlan.tables()).extracting(TableProvisionPlan::status)
                .containsExactly(TableProvisionStatus.WILL_RECREATE, TableProvisionStatus.WILL_RECREATE);

        assertThatThrownBy(() -> TargetSchemaProvisioner.apply(conn, recreatePlan, badTokenOpts, jdbcUrl, true, false))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(expectedDbToken);

        ProvisionOptions confirmedRecreate = ProvisionOptions.cleanRecreate(true, expectedDbToken, false);
        ProvisionResult recreateRes = TargetSchemaProvisioner.apply(
                conn, recreatePlan, confirmedRecreate, jdbcUrl, true, false);
        assertThat(recreateRes.tablesDropped()).isEqualTo(2);
        assertThat(recreateRes.tablesCreated()).isEqualTo(2);
        assertThat(recreateRes.foreignKeysAdded()).isZero();
        assertThat(TargetSchemaProvisioner.applyDeferredForeignKeys(conn, recreatePlan).foreignKeysAdded())
                .isEqualTo(1);

        assertThat(queryLong(conn, "SELECT COUNT(*) FROM sdg_prov.customers")).isZero();
        assertThat(queryLong(conn, "SELECT COUNT(*) FROM sdg_prov.orders")).isZero();

        // 7. Create real SQL VIEW on the provisioned target DB and synthesize view-satisfying rows
        try (Statement st = conn.createStatement()) {
            st.execute(VIP_ORDERS_VIEW_SQL);
        }

        ProjectConfig viewBaseConfig = baseProjectConfig(dialect);
        ViewSynthesisPlan viewPlan = new ViewConstraintCompiler().compile(
                VIP_ORDERS_VIEW_SQL, schema, viewBaseConfig, ViewSynthesisOptions.defaults());
        assertThat(viewPlan.validationIssues()).isEmpty();
        assertThat(viewPlan.baseTables()).contains("sdg_prov.customers", "sdg_prov.orders");
        assertThat(viewPlan.matchedRows()).isGreaterThan(0);

        ProjectConfig compiledConfig = viewPlan.compiledConfig();
        compiledConfig.setDialect(dialect);
        compiledConfig.setSeed(2026L);
        GenerationPlan viewGenPlan = new DependencyPlanner().plan(schema, compiledConfig);

        try (JdbcBatchExporter viewExporter = new JdbcBatchExporter(
                conn, jdbcUrl, compiledConfig, dialect, viewGenPlan,
                JdbcBatchExporter.LoadMode.CLEAN_AND_LOAD, false, workDir.resolve("manifests-view"), null)) {
            viewExporter.setBulkLoadOptions(BulkLoadOptions.jdbcBatch());
            generator.generate(schema, compiledConfig, viewExporter, workDir, ExistingKeyProvider.EMPTY);
        }

        // 8. Query real SQL VIEW directly on PostgreSQL 17 / MySQL 8.4 and verify constraints hold
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT COUNT(*), MIN(amount) FROM sdg_prov.v_vip_orders")) {
            assertThat(rs.next()).isTrue();
            long viewCount = rs.getLong(1);
            BigDecimal minAmount = rs.getBigDecimal(2);
            assertThat(viewCount).as("Real SQL view sdg_prov.v_vip_orders must return rows").isGreaterThan(0L);
            assertThat(minAmount)
                    .as("Every row returned by sdg_prov.v_vip_orders must satisfy amount >= 500")
                    .isNotNull()
                    .isGreaterThanOrEqualTo(new BigDecimal("500"));
        }
    }

    private static List<TableDef> buildTargetTables() {
        TableId custId = TableId.of(SCHEMA, "customers");
        TableId ordId = TableId.of(SCHEMA, "orders");

        TableDef customers = new TableDef(
                custId,
                List.of(
                        ColumnDef.builder("id", LogicalType.BIGINT).nullable(false).build(),
                        ColumnDef.builder("email", LogicalType.STRING).length(160).nullable(false).build(),
                        ColumnDef.builder("tier", LogicalType.STRING).length(16).nullable(false).build()
                ),
                List.of("id"),
                List.of(),
                List.of(),
                List.of(new CheckConstraintDef("ck_prov_cust_tier", "tier IN ('STANDARD', 'GOLD', 'VIP')",
                        "tier", List.of("STANDARD", "GOLD", "VIP"), null, null))
        );

        TableDef orders = new TableDef(
                ordId,
                List.of(
                        ColumnDef.builder("id", LogicalType.BIGINT).nullable(false).build(),
                        ColumnDef.builder("customer_id", LogicalType.BIGINT).nullable(false).build(),
                        ColumnDef.builder("status", LogicalType.STRING).length(16).nullable(false).build(),
                        ColumnDef.builder("amount", LogicalType.DECIMAL).precision(12).scale(2).nullable(false).build()
                ),
                List.of("id"),
                List.of(),
                List.of(new ForeignKeyDef("fk_prov_orders_customer", ordId, List.of("customer_id"),
                        custId, List.of("id"), false)),
                List.of(
                        new CheckConstraintDef("ck_prov_orders_status", "status IN ('DRAFT', 'PAID', 'CANCELLED')",
                                "status", List.of("DRAFT", "PAID", "CANCELLED"), null, null),
                        new CheckConstraintDef("ck_prov_orders_amount", "amount >= 0",
                                "amount", List.of(), null, null)
                )
        );
        return List.of(customers, orders);
    }

    private static ProjectConfig baseProjectConfig(DialectType dialect) {
        ProjectConfig cfg = new ProjectConfig();
        cfg.setName("target-prov-it");
        cfg.setDialect(dialect);
        cfg.setSeed(2026L);
        TableConfig custCfg = new TableConfig();
        custCfg.setRows(10);
        TableConfig ordCfg = new TableConfig();
        ordCfg.setRows(25);
        cfg.getTables().put("sdg_prov.customers", custCfg);
        cfg.getTables().put("sdg_prov.orders", ordCfg);
        return cfg;
    }

    private static long queryLong(Connection conn, String sql) throws SQLException {
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            assertThat(rs.next()).isTrue();
            return rs.getLong(1);
        }
    }
}
