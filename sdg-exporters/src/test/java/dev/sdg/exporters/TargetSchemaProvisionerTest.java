package dev.sdg.exporters;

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
import dev.sdg.exporters.TargetSchemaProvisioner.ProvisionMode;
import dev.sdg.exporters.TargetSchemaProvisioner.ProvisionOptions;
import dev.sdg.exporters.TargetSchemaProvisioner.ProvisionPlan;
import dev.sdg.exporters.TargetSchemaProvisioner.ProvisionResult;
import dev.sdg.exporters.TargetSchemaProvisioner.TableProvisionPlan;
import dev.sdg.exporters.TargetSchemaProvisioner.TableProvisionStatus;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TargetSchemaProvisionerTest {

    private static final String PG_DEV_URL = "jdbc:postgresql://localhost:5432/sdg_demo";
    private static final String MYSQL_DEV_URL = "jdbc:mysql://localhost:3306/sdg_analytics";
    private static final String DB2_DEV_URL = "jdbc:db2://localhost:50000/SDGDEMO";

    private static String freshH2PgUrl(String prefix) {
        return "jdbc:h2:mem:" + prefix + "_" + UUID.randomUUID().toString().replace("-", "")
                + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1";
    }

    private static String freshH2MysqlUrl(String prefix) {
        return "jdbc:h2:mem:" + prefix + "_" + UUID.randomUUID().toString().replace("-", "")
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;CASE_INSENSITIVE_IDENTIFIERS=TRUE;DB_CLOSE_DELAY=-1";
    }

    private static String freshH2UpperUrl(String prefix) {
        return "jdbc:h2:mem:" + prefix + "_" + UUID.randomUUID().toString().replace("-", "")
                + ";DB_CLOSE_DELAY=-1";
    }

    private static List<TableDef> billingTables(String schema) {
        TableId custId = TableId.of(schema, "customers");
        TableId ordId = TableId.of(schema, "orders");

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
                List.of(new CheckConstraintDef("ck_cust_tier", "tier IN ('STANDARD', 'GOLD', 'VIP')",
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
                List.of(new ForeignKeyDef("fk_orders_customer", ordId, List.of("customer_id"),
                        custId, List.of("id"), false)),
                List.of(new CheckConstraintDef("ck_orders_amount", "amount >= 0", "amount", List.of(), null, null))
        );

        return List.of(customers, orders);
    }

    private static long queryCount(Connection conn, String sql) throws SQLException {
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            assertThat(rs.next()).isTrue();
            return rs.getLong(1);
        }
    }

    @Test
    void extractsTargetDatabaseTokenAcrossAllDialectsAndFallbacks() {
        assertThat(TargetSchemaProvisioner.extractTargetDatabaseToken(
                "jdbc:postgresql://host:5432/sdg_demo")).isEqualTo("sdg_demo");
        assertThat(TargetSchemaProvisioner.extractTargetDatabaseToken(
                "jdbc:postgresql://host:5432/sdg_demo?sslmode=disable")).isEqualTo("sdg_demo");
        assertThat(TargetSchemaProvisioner.extractTargetDatabaseToken(
                "jdbc:postgresql://host:5432/nested/sdg_sub/")).isEqualTo("sdg_sub");
        assertThat(TargetSchemaProvisioner.extractTargetDatabaseToken(
                "jdbc:mysql://127.0.0.1:3306/sdg_analytics?useSSL=false")).isEqualTo("sdg_analytics");
        assertThat(TargetSchemaProvisioner.extractTargetDatabaseToken(
                "jdbc:sqlserver://localhost:1433;databaseName=sdg_billing;encrypt=true")).isEqualTo("sdg_billing");
        assertThat(TargetSchemaProvisioner.extractTargetDatabaseToken(
                "jdbc:sqlserver://localhost:1433;database=SalesDb")).isEqualTo("SalesDb");
        assertThat(TargetSchemaProvisioner.extractTargetDatabaseToken(
                "jdbc:sqlserver://localhost:1433;encrypt=true")).isEqualTo("TARGET");
        assertThat(TargetSchemaProvisioner.extractTargetDatabaseToken(
                "jdbc:oracle:thin:@host:1521/ORCL")).isEqualTo("ORCL");
        assertThat(TargetSchemaProvisioner.extractTargetDatabaseToken(
                "jdbc:oracle:thin:@//host:1521/FREEPDB1?foo=bar")).isEqualTo("FREEPDB1");
        assertThat(TargetSchemaProvisioner.extractTargetDatabaseToken(
                "jdbc:oracle:thin:scott/tiger@host:1521:XE")).isEqualTo("XE");
        assertThat(TargetSchemaProvisioner.extractTargetDatabaseToken(
                "jdbc:oracle:thin:@[::1]:1521:ORCL6")).isEqualTo("ORCL6");
        assertThat(TargetSchemaProvisioner.extractTargetDatabaseToken(
                "jdbc:oracle:thin:@(DESCRIPTION=(ADDRESS=(HOST=db)(PORT=1521))(CONNECT_DATA=(SERVICE_NAME=ORCLPDB)))"))
                .isEqualTo("ORCLPDB");
        assertThat(TargetSchemaProvisioner.extractTargetDatabaseToken(
                "jdbc:oracle:thin:@(DESCRIPTION=(ADDRESS=(HOST=db)(PORT=1521))(CONNECT_DATA=(SID=ORCL1)))"))
                .isEqualTo("ORCL1");
        assertThat(TargetSchemaProvisioner.extractTargetDatabaseToken(
                "jdbc:oracle:thin:no-at-sign")).isEqualTo("TARGET");
        assertThat(TargetSchemaProvisioner.extractTargetDatabaseToken(
                "jdbc:oracle:thin:@host:1521")).isEqualTo("TARGET");
        assertThat(TargetSchemaProvisioner.extractTargetDatabaseToken(
                "jdbc:oracle:thin:@hostonly")).isEqualTo("TARGET");
        assertThat(TargetSchemaProvisioner.extractTargetDatabaseToken(
                "jdbc:oracle:thin:@(CONNECT_DATA=(SERVICE_NAME=unclosed")).isEqualTo("TARGET");
        assertThat(TargetSchemaProvisioner.extractTargetDatabaseToken(
                "jdbc:postgresql://host:5432")).isEqualTo("TARGET");
        assertThat(TargetSchemaProvisioner.extractTargetDatabaseToken(
                "jdbc:db2://localhost:50000/SDGDEMO:currentSchema=APP;")).isEqualTo("SDGDEMO");
        assertThat(TargetSchemaProvisioner.extractTargetDatabaseToken(
                "jdbc:db2://localhost:50000/SAMPLE")).isEqualTo("SAMPLE");
        assertThat(TargetSchemaProvisioner.extractTargetDatabaseToken(
                "jdbc:h2:mem:unit_db;MODE=PostgreSQL")).isEqualTo("unit_db");
        assertThat(TargetSchemaProvisioner.extractTargetDatabaseToken(
                "jdbc:h2:file:/tmp/demo_h2;DB_CLOSE_DELAY=-1")).isEqualTo("demo_h2");
        assertThat(TargetSchemaProvisioner.extractTargetDatabaseToken(
                "jdbc:h2:tcp:mydb?x=1")).isEqualTo("mydb");
        assertThat(TargetSchemaProvisioner.extractTargetDatabaseToken(
                "jdbc:h2:simpledb")).isEqualTo("simpledb");
        assertThat(TargetSchemaProvisioner.extractTargetDatabaseToken(
                "jdbc:h2:mem:")).isEqualTo("TARGET");
        assertThat(TargetSchemaProvisioner.extractTargetDatabaseToken(null)).isEqualTo("TARGET");
        assertThat(TargetSchemaProvisioner.extractTargetDatabaseToken("   ")).isEqualTo("TARGET");
        assertThat(TargetSchemaProvisioner.extractTargetDatabaseToken("jdbc:postgresql://localhost:5432/"))
                .isEqualTo("TARGET");
        assertThat(TargetSchemaProvisioner.extractTargetDatabaseToken("not-a-jdbc-url")).isEqualTo("TARGET");
    }

    @Test
    void enforcesSafetyGatesAcrossSsrfProtectedHostsAndDestructiveConfirmations() {
        // SSRF & disallowed scheme checks
        assertThatThrownBy(() -> TargetSchemaProvisioner.validateSafetyGates(
                "jdbc:h2:mem:evil", ProvisionOptions.safeAdditive(true), true))
                .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> TargetSchemaProvisioner.validateSafetyGates(
                "jdbc:postgresql://169.254.169.254:5432/meta", ProvisionOptions.safeAdditive(true), true))
                .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> TargetSchemaProvisioner.validateSafetyGates(
                PG_DEV_URL, ProvisionOptions.safeAdditive(true), false))
                .isInstanceOf(SecurityException.class);

        // Protected prod host rejected for CREATE_MISSING (password redacted)
        String prodUrl = "jdbc:postgresql://admin:s3cr3t@prod-db.example.com:5432/orders_db";
        assertThatThrownBy(() -> TargetSchemaProvisioner.validateSafetyGates(
                prodUrl, ProvisionOptions.safeAdditive(true), true))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("Refusing schema DDL provisioning against protected host pattern")
                .hasMessageNotContaining("s3cr3t");

        // Protected prd host rejected for CLEAN_RECREATE even when token matches
        String prdUrl = "jdbc:postgresql://prd-db.example.com:5432/orders_db";
        ProvisionOptions recreatePrdNoOverride = ProvisionOptions.cleanRecreate(true, "orders_db", false);
        assertThatThrownBy(() -> TargetSchemaProvisioner.validateSafetyGates(prdUrl, recreatePrdNoOverride, true))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("Refusing destructive CLEAN_RECREATE against protected host pattern");

        // CLEAN_RECREATE rejected without confirmDestructiveRecreate=true
        ProvisionOptions unconfirmed = new ProvisionOptions(
                ProvisionMode.CLEAN_RECREATE, true, true, false, false, "sdg_demo", null);
        assertThatThrownBy(() -> TargetSchemaProvisioner.validateSafetyGates(PG_DEV_URL, unconfirmed, true))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("confirmDestructiveRecreate=true");

        // CLEAN_RECREATE rejected with blank or wrong confirmTargetToken
        ProvisionOptions blankToken = new ProvisionOptions(
                ProvisionMode.CLEAN_RECREATE, true, true, false, true, "  ", List.of("(?i).*prod.*"));
        assertThatThrownBy(() -> TargetSchemaProvisioner.validateSafetyGates(PG_DEV_URL, blankToken, true))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("sdg_demo");

        ProvisionOptions wrongToken = ProvisionOptions.cleanRecreate(true, "wrong_db", false);
        assertThatThrownBy(() -> TargetSchemaProvisioner.validateSafetyGates(PG_DEV_URL, wrongToken, true))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("sdg_demo");

        // Success cases: case-insensitive token, explicit protected override, and null options default
        assertThatCode(() -> TargetSchemaProvisioner.validateSafetyGates(PG_DEV_URL, null, true))
                .doesNotThrowAnyException();
        assertThatCode(() -> TargetSchemaProvisioner.validateSafetyGates(
                PG_DEV_URL, ProvisionOptions.cleanRecreate(true, "SDG_DEMO", false), true))
                .doesNotThrowAnyException();
        assertThatCode(() -> TargetSchemaProvisioner.validateSafetyGates(
                prodUrl, ProvisionOptions.cleanRecreate(false, "orders_db", true), true))
                .doesNotThrowAnyException();
        assertThatCode(() -> TargetSchemaProvisioner.validateSafetyGates(
                PG_DEV_URL,
                new ProvisionOptions(null, true, true, false, false, null, Arrays.asList("", null, "(?i).*prod.*")),
                true))
                .doesNotThrowAnyException();
    }

    @Test
    void createMissingOnEmptyH2PgIsEndToEndAndIdempotentOnReplan() throws Exception {
        List<TableDef> tables = billingTables("sdg_prov");
        ProvisionOptions opts = ProvisionOptions.safeAdditive(false);

        try (Connection conn = DriverManager.getConnection(freshH2PgUrl("pg_add"), "sa", "")) {
            ProvisionPlan plan = TargetSchemaProvisioner.plan(
                    conn, DialectType.POSTGRESQL, tables, opts, PG_DEV_URL);

            assertThat(plan.dialect()).isEqualTo(DialectType.POSTGRESQL);
            assertThat(plan.mode()).isEqualTo(ProvisionMode.CREATE_MISSING);
            assertThat(plan.destructive()).isFalse();
            assertThat(plan.targetDatabaseToken()).isEqualTo("sdg_demo");
            assertThat(plan.hasPendingChanges()).isTrue();
            assertThat(plan.dropStatements()).isEmpty();
            assertThat(plan.schemaStatements()).containsExactly("CREATE SCHEMA IF NOT EXISTS \"sdg_prov\"");
            assertThat(plan.createTableStatements()).hasSize(2);
            assertThat(plan.foreignKeyStatements()).hasSize(1);
            assertThat(plan.toSqlScript()).contains("CREATE SCHEMA IF NOT EXISTS \"sdg_prov\";\n");
            assertThat(plan.tables()).extracting(TableProvisionPlan::status)
                    .containsExactly(TableProvisionStatus.MISSING, TableProvisionStatus.MISSING);
            assertThat(plan.tables().get(1).ddlStatements()).hasSize(2);

            ProvisionResult applied = TargetSchemaProvisioner.apply(
                    conn, plan, opts, PG_DEV_URL, true, true);
            assertThat(applied.schemasCreated()).isEqualTo(1);
            assertThat(applied.tablesDropped()).isZero();
            assertThat(applied.tablesCreated()).isEqualTo(2);
            assertThat(applied.foreignKeysAdded()).isEqualTo(1);
            assertThat(applied.tablesSkippedExisting()).isZero();
            assertThat(applied.executedStatements()).hasSize(4);

            // Re-plan must be 100% idempotent with zero pending changes
            ProvisionPlan replan = TargetSchemaProvisioner.plan(
                    conn, DialectType.POSTGRESQL, tables, opts, PG_DEV_URL);
            assertThat(replan.hasPendingChanges()).isFalse();
            assertThat(replan.toSqlScript()).isEmpty();
            assertThat(replan.schemaStatements()).isEmpty();
            assertThat(replan.createTableStatements()).isEmpty();
            assertThat(replan.foreignKeyStatements()).isEmpty();
            assertThat(replan.tables()).extracting(TableProvisionPlan::status)
                    .containsExactly(TableProvisionStatus.EXISTS_COMPATIBLE, TableProvisionStatus.EXISTS_COMPATIBLE);

            ProvisionResult noop = TargetSchemaProvisioner.apply(conn, replan, opts, PG_DEV_URL, true, true);
            assertThat(noop.tablesCreated()).isZero();
            assertThat(noop.tablesSkippedExisting()).isEqualTo(2);
            assertThat(noop.executedStatements()).isEmpty();
        }
    }

    @Test
    void partialDbWithColumnDriftFlagsDriftWithoutAlteringAndCreatesMissingChild() throws Exception {
        List<TableDef> tables = billingTables("sdg_drift");
        ProvisionOptions opts = ProvisionOptions.safeAdditive(false);

        try (Connection conn = DriverManager.getConnection(freshH2PgUrl("pg_drift"), "sa", "")) {
            try (Statement st = conn.createStatement()) {
                st.execute("CREATE SCHEMA \"sdg_drift\"");
                // Missing column 'tier' intentionally to simulate target drift
                st.execute("CREATE TABLE \"sdg_drift\".\"customers\" (\"id\" BIGINT PRIMARY KEY, \"email\" VARCHAR(160) NOT NULL)");
                st.execute("INSERT INTO \"sdg_drift\".\"customers\" (\"id\", \"email\") VALUES (1, 'keep@example.com')");
            }

            ProvisionPlan plan = TargetSchemaProvisioner.plan(
                    conn, DialectType.POSTGRESQL, tables, opts, PG_DEV_URL);
            assertThat(plan.hasPendingChanges()).isTrue();
            assertThat(plan.schemaStatements()).isEmpty(); // schema already exists
            assertThat(plan.dropStatements()).isEmpty();
            assertThat(plan.createTableStatements()).hasSize(1);
            assertThat(plan.createTableStatements().getFirst()).contains("\"orders\"");
            assertThat(plan.foreignKeyStatements()).hasSize(1);

            TableProvisionPlan custPlan = plan.tables().get(0);
            TableProvisionPlan ordPlan = plan.tables().get(1);
            assertThat(custPlan.status()).isEqualTo(TableProvisionStatus.EXISTS_WITH_DRIFT);
            assertThat(custPlan.ddlStatements()).isEmpty();
            assertThat(custPlan.warnings()).anyMatch(w -> w.contains("tier"));
            assertThat(ordPlan.status()).isEqualTo(TableProvisionStatus.MISSING);
            assertThat(ordPlan.ddlStatements()).hasSize(2);

            ProvisionResult res = TargetSchemaProvisioner.apply(conn, plan, opts, PG_DEV_URL, true, true);
            assertThat(res.tablesCreated()).isEqualTo(1);
            assertThat(res.foreignKeysAdded()).isEqualTo(1);
            assertThat(res.tablesSkippedExisting()).isEqualTo(1);
            assertThat(res.warnings()).anyMatch(w -> w.contains("tier"));

            // Existing drifted table data must remain completely untouched
            assertThat(queryCount(conn, "SELECT COUNT(*) FROM \"sdg_drift\".\"customers\"")).isEqualTo(1L);
            assertThat(queryCount(conn, "SELECT COUNT(*) FROM \"sdg_drift\".\"orders\"")).isZero();
        }
    }

    @Test
    void deferredForeignKeyWorkflowWithJdbcBatchExporterEnforcesFkAfterLoad(@TempDir Path tempDir) throws Exception {
        List<TableDef> tables = billingTables("sdg_defer");
        ProvisionOptions opts = ProvisionOptions.safeAdditive(true);

        try (Connection conn = DriverManager.getConnection(freshH2PgUrl("pg_defer"), "sa", "")) {
            ProvisionPlan plan = TargetSchemaProvisioner.plan(
                    conn, DialectType.POSTGRESQL, tables, opts, PG_DEV_URL);
            assertThat(plan.foreignKeyStatements()).hasSize(1);

            // 1. Apply schema & tables WITHOUT FKs
            ProvisionResult pre = TargetSchemaProvisioner.apply(conn, plan, opts, PG_DEV_URL, true, false);
            assertThat(pre.tablesCreated()).isEqualTo(2);
            assertThat(pre.foreignKeysAdded()).isZero();

            // 2. Load synthetic rows via JdbcBatchExporter
            SchemaModel schema = new SchemaModel(DialectType.POSTGRESQL, tables);
            ProjectConfig cfg = new ProjectConfig();
            cfg.setDialect(DialectType.POSTGRESQL);
            cfg.setSeed(2026L);
            TableConfig custCfg = new TableConfig();
            custCfg.setRows(5);
            TableConfig ordCfg = new TableConfig();
            ordCfg.setRows(12);
            cfg.getTables().put("sdg_defer.customers", custCfg);
            cfg.getTables().put("sdg_defer.orders", ordCfg);
            GenerationPlan genPlan = new DependencyPlanner().plan(schema, cfg);

            try (JdbcBatchExporter exporter = new JdbcBatchExporter(
                    conn, PG_DEV_URL, cfg, DialectType.POSTGRESQL, genPlan,
                    JdbcBatchExporter.LoadMode.APPEND, false, tempDir.resolve("manifests"), null)) {
                new SyntheticDataGenerator().generate(schema, cfg, exporter, tempDir, ExistingKeyProvider.EMPTY);
            }
            assertThat(queryCount(conn, "SELECT COUNT(*) FROM \"sdg_defer\".\"customers\"")).isEqualTo(5L);
            assertThat(queryCount(conn, "SELECT COUNT(*) FROM \"sdg_defer\".\"orders\"")).isEqualTo(12L);

            // 3. Apply deferred foreign keys on a non-autocommit connection
            conn.setAutoCommit(false);
            ProvisionResult fkRes = TargetSchemaProvisioner.applyDeferredForeignKeys(conn, plan);
            assertThat(fkRes.foreignKeysAdded()).isEqualTo(1);
            assertThat(fkRes.executedStatements()).hasSize(1);
            conn.setAutoCommit(true);

            // 4. Verify FK constraint is actively enforced
            try (Statement st = conn.createStatement()) {
                assertThatThrownBy(() -> st.execute(
                        "INSERT INTO \"sdg_defer\".\"orders\" (\"id\", \"customer_id\", \"status\", \"amount\") "
                                + "VALUES (999999, 888888, 'PAID', 50.00)"))
                        .isInstanceOf(SQLException.class);
            }

            // 5. Empty deferred FK plan is a clean no-op
            ProvisionPlan emptyPlan = new ProvisionPlan(
                    null, null, false, true, null, null, null, null, null, null, null);
            assertThat(emptyPlan.dialect()).isEqualTo(DialectType.GENERIC);
            assertThat(emptyPlan.targetDatabaseToken()).isEqualTo("TARGET");
            ProvisionResult emptyFkRes = TargetSchemaProvisioner.applyDeferredForeignKeys(conn, emptyPlan);
            assertThat(emptyFkRes.foreignKeysAdded()).isZero();
        }
    }

    @Test
    void cleanRecreateDropsPopulatedTablesInReverseOrderAndRebuildsEmptySchemaInMysqlMode() throws Exception {
        List<TableDef> tables = billingTables("shop");
        ProvisionOptions addOpts = ProvisionOptions.safeAdditive(false);

        try (Connection conn = DriverManager.getConnection(freshH2MysqlUrl("my_recreate"), "sa", "")) {
            ProvisionPlan initPlan = TargetSchemaProvisioner.plan(
                    conn, DialectType.MYSQL, tables, addOpts, MYSQL_DEV_URL);
            ProvisionResult initRes = TargetSchemaProvisioner.apply(
                    conn, initPlan, addOpts, MYSQL_DEV_URL, true, true);
            assertThat(initRes.schemasCreated()).isEqualTo(1);
            assertThat(initRes.tablesCreated()).isEqualTo(2);
            assertThat(initRes.foreignKeysAdded()).isEqualTo(1);

            try (Statement st = conn.createStatement()) {
                st.execute("INSERT INTO `shop`.`customers` (`id`, `email`, `tier`) VALUES (1, 'a@b.com', 'VIP')");
                st.execute("INSERT INTO `shop`.`orders` (`id`, `customer_id`, `status`, `amount`) VALUES (10, 1, 'PAID', 100.00)");
            }
            assertThat(queryCount(conn, "SELECT COUNT(*) FROM `shop`.`orders`")).isEqualTo(1L);

            // Idempotent MySQL re-plan detects existing tables via schema metadata
            ProvisionPlan replan = TargetSchemaProvisioner.plan(
                    conn, DialectType.MYSQL, tables, addOpts, MYSQL_DEV_URL);
            assertThat(replan.hasPendingChanges()).isFalse();

            // CLEAN_RECREATE plan
            ProvisionOptions recreateOpts = ProvisionOptions.cleanRecreate(false, "sdg_analytics", false);
            ProvisionPlan recreatePlan = TargetSchemaProvisioner.plan(
                    conn, DialectType.MYSQL, tables, recreateOpts, MYSQL_DEV_URL);
            assertThat(recreatePlan.destructive()).isTrue();
            assertThat(recreatePlan.schemaStatements()).isEmpty(); // schema already exists
            assertThat(recreatePlan.dropStatements()).hasSize(2);
            assertThat(recreatePlan.dropStatements().get(0)).contains("`orders`");
            assertThat(recreatePlan.dropStatements().get(1)).contains("`customers`");
            assertThat(recreatePlan.tables()).extracting(TableProvisionPlan::status)
                    .containsExactly(TableProvisionStatus.WILL_RECREATE, TableProvisionStatus.WILL_RECREATE);

            // Mode mismatch between plan and options must be rejected
            assertThatThrownBy(() -> TargetSchemaProvisioner.apply(
                    conn, recreatePlan, addOpts, MYSQL_DEV_URL, true, true))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("must match");
            assertThatThrownBy(() -> TargetSchemaProvisioner.apply(
                    conn, initPlan, recreateOpts, MYSQL_DEV_URL, true, true))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("must match");

            // Execute CLEAN_RECREATE on transactional connection
            conn.setAutoCommit(false);
            ProvisionResult recreated = TargetSchemaProvisioner.apply(
                    conn, recreatePlan, recreateOpts, MYSQL_DEV_URL, true, true);
            assertThat(recreated.tablesDropped()).isEqualTo(2);
            assertThat(recreated.tablesCreated()).isEqualTo(2);
            assertThat(recreated.foreignKeysAdded()).isEqualTo(1);
            assertThat(queryCount(conn, "SELECT COUNT(*) FROM `shop`.`customers`")).isZero();
            assertThat(queryCount(conn, "SELECT COUNT(*) FROM `shop`.`orders`")).isZero();
        }
    }

    @Test
    void handlesDb2MissingDropWarningsUnqualifiedUppercaseTablesAndDisabledChecks() throws Exception {
        // 1. DB2_LUW CLEAN_RECREATE on an empty H2 DB ignores missing-table DROP error as warning
        TableDef db2Table = new TableDef(
                TableId.of("SYSIBM", "accounts"),
                List.of(ColumnDef.builder("id", LogicalType.INTEGER).nullable(false).build()),
                List.of("id"), List.of(), List.of(), List.of()
        );
        try (Connection conn = DriverManager.getConnection(freshH2UpperUrl("db2_drop"), "sa", "")) {
            try (Statement st = conn.createStatement()) {
                st.execute("CREATE SCHEMA \"SYSIBM\"");
            }
            ProvisionOptions opts = ProvisionOptions.cleanRecreate(false, "SDGDEMO", false);
            ProvisionPlan plan = TargetSchemaProvisioner.plan(
                    conn, DialectType.DB2_LUW, List.of(db2Table), opts, DB2_DEV_URL);
            assertThat(plan.schemaStatements()).isEmpty(); // SYSIBM is a default DB2 schema

            ProvisionResult res = TargetSchemaProvisioner.apply(conn, plan, opts, DB2_DEV_URL, true, true);
            assertThat(res.tablesDropped()).isZero();
            assertThat(res.tablesCreated()).isEqualTo(1);
            assertThat(res.warnings()).anyMatch(w -> w.contains("Ignored DROP TABLE"));

            // Non-ignorable drop error on PostgreSQL dialect must propagate
            ProvisionPlan badDropPlan = new ProvisionPlan(
                    DialectType.POSTGRESQL, ProvisionMode.CLEAN_RECREATE, true, false, "sdg_demo",
                    List.of(), List.of("DROP TABLE \"nonexistent_strict_table\""),
                    List.of(), List.of(), List.of(), List.of());
            assertThatThrownBy(() -> TargetSchemaProvisioner.apply(
                    conn, badDropPlan, ProvisionOptions.cleanRecreate(false, "sdg_demo", false),
                    PG_DEV_URL, true, false))
                    .isInstanceOf(SQLException.class);
        }

        // 2. Unqualified uppercase H2 table lookup + includeCheckConstraints=false + null normalization
        TableDef unqualified = new TableDef(
                TableId.of("items"),
                List.of(
                        ColumnDef.builder("id", LogicalType.INTEGER).nullable(false).build(),
                        ColumnDef.builder("qty", LogicalType.INTEGER).nullable(false).build()
                ),
                List.of("id"), List.of(), List.of(),
                List.of(new CheckConstraintDef("ck_qty", "qty > 0", "qty", List.of(), null, null))
        );
        try (Connection conn = DriverManager.getConnection(freshH2UpperUrl("upper_unqual"), "sa", "")) {
            ProvisionOptions noChecks = new ProvisionOptions(
                    ProvisionMode.CREATE_MISSING, false, false, false, false, null, null);
            ProvisionPlan plan = TargetSchemaProvisioner.plan(
                    conn, null, List.of(unqualified), noChecks, PG_DEV_URL);
            assertThat(plan.createTableStatements().getFirst()).doesNotContain("CHECK");

            TargetSchemaProvisioner.apply(conn, plan, noChecks, PG_DEV_URL, true, true);

            // Re-plan finds existing table via uppercase/unqualified fallback
            ProvisionPlan replan = TargetSchemaProvisioner.plan(
                    conn, DialectType.GENERIC, List.of(unqualified), null, PG_DEV_URL);
            assertThat(replan.hasPendingChanges()).isFalse();
            assertThat(replan.tables().getFirst().status()).isEqualTo(TableProvisionStatus.EXISTS_COMPATIBLE);

            // Empty table list & Oracle dialect produce empty plans cleanly
            ProvisionPlan emptyPlan = TargetSchemaProvisioner.plan(
                    conn, DialectType.ORACLE, null, null, null);
            assertThat(emptyPlan.hasPendingChanges()).isFalse();
            assertThat(emptyPlan.targetDatabaseToken()).isEqualTo("TARGET");

            // Record normalization & helper edge-case branches
            ProvisionResult normRes = new ProvisionResult(null, null, 0, 0, 0, 0, 0, null, null, 0L);
            assertThat(normRes.dialect()).isEqualTo(DialectType.GENERIC);
            assertThat(normRes.mode()).isEqualTo(ProvisionMode.CREATE_MISSING);
            assertThat(normRes.executedStatements()).isEmpty();
            assertThat(normRes.warnings()).isEmpty();

            TableProvisionPlan normTablePlan = new TableProvisionPlan("t", TableProvisionStatus.MISSING, null, null);
            assertThat(normTablePlan.warnings()).isEmpty();
            assertThat(normTablePlan.ddlStatements()).isEmpty();

            assertThat(TargetSchemaProvisionSupport.isIgnorableDropError(
                    DialectType.DB2_ZOS, new SQLException("x", "42704", 0))).isTrue();
            assertThat(TargetSchemaProvisionSupport.isIgnorableDropError(
                    DialectType.DB2_LUW, new SQLException("x", "99999", -204))).isTrue();
            assertThat(TargetSchemaProvisionSupport.isIgnorableDropError(
                    DialectType.ORACLE, new SQLException("x", "99999", 942))).isTrue();
            assertThat(TargetSchemaProvisionSupport.isIgnorableDropError(
                    DialectType.ORACLE, new SQLException("table does not exist", "99999", 1))).isTrue();
            assertThat(TargetSchemaProvisionSupport.isIgnorableDropError(
                    DialectType.ORACLE, new SQLException("object not found", "99999", 1))).isTrue();
            assertThat(TargetSchemaProvisionSupport.isIgnorableDropError(
                    DialectType.DB2_LUW, new SQLException("undefined name", "99999", 1))).isTrue();
            assertThat(TargetSchemaProvisionSupport.isIgnorableDropError(
                    DialectType.ORACLE, new SQLException("permission denied", "42501", 1031))).isFalse();
            assertThat(TargetSchemaProvisionSupport.isIgnorableDropError(
                    DialectType.ORACLE, new SQLException((String) null, "99999", 1))).isFalse();
            assertThat(TargetSchemaProvisionSupport.isIgnorableDropError(
                    DialectType.MYSQL, new SQLException("not found", "42S02", 0))).isFalse();

            // Mixed default-schema (public) + custom schema + unqualified table filtering
            TableDef pubTbl = new TableDef(TableId.of("public", "pub_t"),
                    List.of(ColumnDef.builder("id", LogicalType.INTEGER).nullable(false).build()),
                    List.of("id"), List.of(), List.of(), List.of());
            TableDef custTbl = new TableDef(TableId.of("custom_s", "cust_t"),
                    List.of(ColumnDef.builder("id", LogicalType.INTEGER).nullable(false).build()),
                    List.of("id"), List.of(), List.of(), List.of());
            ProvisionPlan mixedPlan = TargetSchemaProvisioner.plan(
                    conn, DialectType.POSTGRESQL, List.of(pubTbl, unqualified, custTbl),
                    ProvisionOptions.safeAdditive(false), PG_DEV_URL);
            assertThat(mixedPlan.schemaStatements()).containsExactly("CREATE SCHEMA IF NOT EXISTS \"custom_s\"");

            TableDef db2Custom = new TableDef(TableId.of("APP_S", "t1"),
                    List.of(ColumnDef.builder("id", LogicalType.INTEGER).nullable(false).build()),
                    List.of("id"), List.of(), List.of(), List.of());
            TableDef db2Sys = new TableDef(TableId.of("SYSIBM", "t2"),
                    List.of(ColumnDef.builder("id", LogicalType.INTEGER).nullable(false).build()),
                    List.of("id"), List.of(), List.of(), List.of());
            ProvisionPlan db2Mixed = TargetSchemaProvisioner.plan(
                    conn, DialectType.DB2_ZOS, List.of(db2Sys, db2Custom),
                    ProvisionOptions.safeAdditive(false), DB2_DEV_URL);
            assertThat(db2Mixed.schemaStatements()).containsExactly("CREATE SCHEMA \"APP_S\"");
        }
    }

    @Test
    void provisionsSchemaAndSynthesizesLiveSqlViewQueryInH2PgMode(@TempDir Path tempDir) throws Exception {
        List<TableDef> tables = billingTables("sdg_prov");
        SchemaModel schema = new SchemaModel(DialectType.POSTGRESQL, tables);
        String viewSql = """
                CREATE VIEW sdg_prov.v_vip_orders AS
                SELECT c.id, c.email, o.id AS order_id, o.amount
                FROM sdg_prov.customers c
                JOIN sdg_prov.orders o ON o.customer_id = c.id
                WHERE c.tier = 'VIP'
                  AND o.status = 'PAID'
                  AND o.amount >= 500
                """;

        try (Connection conn = DriverManager.getConnection(freshH2PgUrl("pg_view"), "sa", "")) {
            ProvisionOptions opts = ProvisionOptions.safeAdditive(false);
            ProvisionPlan plan = TargetSchemaProvisioner.plan(
                    conn, DialectType.POSTGRESQL, tables, opts, PG_DEV_URL);
            TargetSchemaProvisioner.apply(conn, plan, opts, PG_DEV_URL, true, true);

            try (Statement st = conn.createStatement()) {
                st.execute(viewSql);
            }

            ProjectConfig baseCfg = new ProjectConfig();
            baseCfg.setDialect(DialectType.POSTGRESQL);
            baseCfg.setSeed(2026L);
            TableConfig custCfg = new TableConfig();
            custCfg.setRows(10);
            TableConfig ordCfg = new TableConfig();
            ordCfg.setRows(25);
            baseCfg.getTables().put("sdg_prov.customers", custCfg);
            baseCfg.getTables().put("sdg_prov.orders", ordCfg);

            ViewSynthesisPlan viewPlan = new ViewConstraintCompiler().compile(
                    viewSql, schema, baseCfg, ViewSynthesisOptions.defaults());
            assertThat(viewPlan.validationIssues()).isEmpty();
            assertThat(viewPlan.matchedRows()).isGreaterThan(0);

            ProjectConfig compiled = viewPlan.compiledConfig();
            compiled.setDialect(DialectType.POSTGRESQL);
            GenerationPlan genPlan = new DependencyPlanner().plan(schema, compiled);
            try (JdbcBatchExporter exporter = new JdbcBatchExporter(
                    conn, PG_DEV_URL, compiled, DialectType.POSTGRESQL, genPlan,
                    JdbcBatchExporter.LoadMode.CLEAN_AND_LOAD, false, tempDir.resolve("manifests"), null)) {
                new SyntheticDataGenerator().generate(schema, compiled, exporter, tempDir, ExistingKeyProvider.EMPTY);
            }

            try (Statement st = conn.createStatement();
                 ResultSet rs = st.executeQuery("SELECT COUNT(*), MIN(amount) FROM sdg_prov.v_vip_orders")) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getLong(1)).isGreaterThan(0L);
                assertThat(rs.getBigDecimal(2)).isNotNull().isGreaterThanOrEqualTo(new BigDecimal("500"));
            }
        }
    }

    @Test
    void mysqlUnqualifiedTableInspectionIgnoresOtherCatalogsOnSameServer() throws Exception {
        TableDef unqualified = new TableDef(
                dev.sdg.core.schema.TableId.of(null, "merchants"),
                List.of(dev.sdg.core.schema.ColumnDef.builder("merchant_id", dev.sdg.core.schema.LogicalType.BIGINT)
                        .nullable(false).build()),
                List.of("merchant_id"), List.of(), List.of(), List.of());

        try (Connection conn = DriverManager.getConnection(freshH2MysqlUrl("my_staging_empty"), "sa", "")) {
            try (Statement st = conn.createStatement()) {
                st.execute("CREATE SCHEMA other_source_db");
                st.execute("CREATE TABLE other_source_db.merchants (merchant_id BIGINT PRIMARY KEY)");
            }
            ProvisionPlan plan = TargetSchemaProvisioner.plan(
                    conn, DialectType.MYSQL, List.of(unqualified), ProvisionOptions.safeAdditive(false), MYSQL_DEV_URL);
            assertThat(plan.tables()).hasSize(1);
            assertThat(plan.tables().getFirst().status()).isEqualTo(TableProvisionStatus.MISSING);
            assertThat(plan.createTableStatements()).hasSize(1);
        }
    }

    @Test
    void buildsOracleCrossSchemaReferencesGrantOnlyForDifferentSchemas() {
        String crossSchemaFk = "ALTER TABLE \"ERP_BILLING\".\"CUSTOMERS\" "
                + "ADD CONSTRAINT \"FK_CUST_TENANT\" FOREIGN KEY (\"TENANT_ID\") "
                + "REFERENCES \"ERP_CORE\".\"TENANTS\" (\"TENANT_ID\")";
        assertThat(TargetSchemaProvisionSupport.buildOracleCrossSchemaGrant(crossSchemaFk))
                .contains("GRANT REFERENCES ON \"ERP_CORE\".\"TENANTS\" TO \"ERP_BILLING\"");

        String sameSchemaFk = "ALTER TABLE \"ERP_CORE\".\"DEPARTMENTS\" "
                + "ADD CONSTRAINT \"FK_DEPT_TENANT\" FOREIGN KEY (\"TENANT_ID\") "
                + "REFERENCES \"ERP_CORE\".\"TENANTS\" (\"TENANT_ID\")";
        assertThat(TargetSchemaProvisionSupport.buildOracleCrossSchemaGrant(sameSchemaFk)).isEmpty();
        assertThat(TargetSchemaProvisionSupport.buildOracleCrossSchemaGrant(null)).isEmpty();
    }
}
