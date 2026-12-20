package dev.sdg.exporters;

import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.TableConfig;
import dev.sdg.core.config.TableMode;
import dev.sdg.core.dialect.DialectRegistry;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.generator.ExistingKeyProvider;
import dev.sdg.core.generator.GeneratedRow;
import dev.sdg.core.generator.SyntheticDataGenerator;
import dev.sdg.core.parser.DdlSchemaParser;
import dev.sdg.core.planner.DependencyPlanner;
import dev.sdg.core.planner.GenerationPlan;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.ForeignKeyDef;
import dev.sdg.core.schema.LogicalType;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.schema.TableId;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStreamWriter;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.GZIPOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MultiDataSourceAndFkManagerTest {

    private final DdlSchemaParser parser = new DdlSchemaParser();

    private static String uniqueH2Url(String prefix) {
        return "jdbc:h2:mem:" + prefix + "_" + UUID.randomUUID().toString().replace("-", "") + ";DB_CLOSE_DELAY=-1";
    }

    @Test
    void multiDataSourceJdbcExporterRoutesRowsDeferredUpdatesManifestsAndReportsAcrossTwoH2Databases(
            @TempDir Path tempDir
    ) throws Exception {
        String urlA = uniqueH2Url("mds_a");
        String urlB = uniqueH2Url("mds_b");

        String ddlA = """
                CREATE TABLE CORE.DEPT (
                    DEPT_ID INT PRIMARY KEY,
                    NAME VARCHAR(40) NOT NULL,
                    LEAD_EMP_ID INT NULL
                );
                CREATE TABLE CORE.EMP (
                    EMP_ID INT PRIMARY KEY,
                    DEPT_ID INT NOT NULL REFERENCES CORE.DEPT (DEPT_ID),
                    FULL_NAME VARCHAR(60) NOT NULL
                );
                ALTER TABLE CORE.DEPT ADD CONSTRAINT FK_DEPT_LEAD FOREIGN KEY (LEAD_EMP_ID) REFERENCES CORE.EMP (EMP_ID);
                """;
        String ddlB = """
                CREATE TABLE CLAIMS.CLAIM (
                    CLAIM_ID INT PRIMARY KEY,
                    EMP_ID INT NOT NULL,
                    AMOUNT DECIMAL(10, 2) NOT NULL
                );
                """;

        try (Connection connA = DriverManager.getConnection(urlA, "sa", "");
             Connection connB = DriverManager.getConnection(urlB, "sa", "");
             Statement stA = connA.createStatement();
             Statement stB = connB.createStatement()) {

            stA.execute("CREATE SCHEMA CORE");
            stA.execute("""
                    CREATE TABLE CORE.DEPT (
                        DEPT_ID INT PRIMARY KEY,
                        NAME VARCHAR(40) NOT NULL,
                        LEAD_EMP_ID INT NULL
                    )
                    """);
            stA.execute("""
                    CREATE TABLE CORE.EMP (
                        EMP_ID INT PRIMARY KEY,
                        DEPT_ID INT NOT NULL REFERENCES CORE.DEPT (DEPT_ID),
                        FULL_NAME VARCHAR(60) NOT NULL
                    )
                    """);
            stA.execute("ALTER TABLE CORE.DEPT ADD CONSTRAINT FK_DEPT_LEAD FOREIGN KEY (LEAD_EMP_ID) REFERENCES CORE.EMP (EMP_ID)");

            stB.execute("CREATE SCHEMA CLAIMS");
            stB.execute("""
                    CREATE TABLE CLAIMS.CLAIM (
                        CLAIM_ID INT PRIMARY KEY,
                        EMP_ID INT NOT NULL,
                        AMOUNT DECIMAL(10, 2) NOT NULL
                    )
                    """);

            SchemaModel schemaA = parser.parse(ddlA, DialectType.GENERIC);
            SchemaModel schemaB = parser.parse(ddlB, DialectType.GENERIC);
            SchemaModel merged = SchemaModel.merge(DialectType.GENERIC, Map.of("ds_a", schemaA, "ds_b", schemaB));

            ProjectConfig cfg = new ProjectConfig();
            cfg.setDialect(DialectType.GENERIC);
            cfg.setSeed(99L);
            cfg.setChunkCommitSize(10);

            ProjectConfig.LogicalForeignKeyConfig crossDbFk = new ProjectConfig.LogicalForeignKeyConfig();
            crossDbFk.setName("LFK_CLAIM_EMP");
            crossDbFk.setSourceTable("ds_b::CLAIMS.CLAIM");
            crossDbFk.setSourceColumns(List.of("EMP_ID"));
            crossDbFk.setTargetTable("ds_a::CORE.EMP");
            crossDbFk.setTargetColumns(List.of("EMP_ID"));
            cfg.setLogicalForeignKeys(List.of(crossDbFk));

            TableConfig deptCfg = new TableConfig();
            deptCfg.setRows(5);
            cfg.getTables().put("ds_a::CORE.DEPT", deptCfg);

            TableConfig empCfg = new TableConfig();
            empCfg.setRows(10);
            cfg.getTables().put("ds_a::CORE.EMP", empCfg);

            TableConfig claimCfg = new TableConfig();
            claimCfg.setRows(12);
            cfg.getTables().put("ds_b::CLAIMS.CLAIM", claimCfg);

            GenerationPlan plan = new DependencyPlanner().plan(merged, cfg);
            assertThat(plan.deferredCycleUpdates()).hasSize(1);

            Path manifestsDir = tempDir.resolve("manifests");
            JdbcBatchExporter expA = new JdbcBatchExporter(
                    connA, urlA, cfg, DialectType.GENERIC, plan, JdbcBatchExporter.LoadMode.APPEND, false, manifestsDir, "ds_a");
            JdbcBatchExporter expB = new JdbcBatchExporter(
                    connB, urlB, cfg, DialectType.GENERIC, plan, JdbcBatchExporter.LoadMode.APPEND, false, manifestsDir, "ds_b");

            Map<String, JdbcBatchExporter> byDs = new LinkedHashMap<>();
            byDs.put("ds_a", expA);
            byDs.put("ds_b", expB);

            Map<String, Path> manifests;
            BulkLoadReport combinedReport;
            try (MultiDataSourceJdbcExporter multi = new MultiDataSourceJdbcExporter(byDs)) {
                new SyntheticDataGenerator().generate(merged, cfg, multi, tempDir, ExistingKeyProvider.EMPTY);

                // Unmapped data source safely ignored without NPE
                TableDef unknownTable = new TableDef(
                        TableId.of("ds_unknown", "S", "T"),
                        List.of(ColumnDef.builder("ID", LogicalType.INTEGER).build()),
                        List.of("ID"), List.of(), List.of(), List.of());
                multi.onTableStart(unknownTable, TableMode.GENERATE);
                multi.onRow(new GeneratedRow(unknownTable.id(), 1L, Map.of("ID", 1), null));
                multi.onDeferredUpdate(unknownTable.id(), Map.of("ID", 1), Map.of("ID", 2));
                multi.onTableEnd(unknownTable, 0);

                manifests = multi.manifestsByDataSource();
                combinedReport = multi.combinedBulkLoadReport(BulkLoadMode.JDBC_BATCH);
            }

            assertThat(countRows(connA, "CORE.DEPT")).isEqualTo(5);
            assertThat(countRows(connA, "CORE.EMP")).isEqualTo(10);
            assertThat(countRows(connB, "CLAIMS.CLAIM")).isEqualTo(12);

            // Cross-DB referential integrity: every CLAIM.EMP_ID exists in ds_a CORE.EMP
            Set<Integer> empIds = queryIntColumn(connA, "SELECT EMP_ID FROM CORE.EMP");
            Set<Integer> claimEmpIds = queryIntColumn(connB, "SELECT EMP_ID FROM CLAIMS.CLAIM");
            assertThat(empIds).containsAll(claimEmpIds);

            // Deferred cyclic update populated CORE.DEPT.LEAD_EMP_ID on ds_a
            long assignedLeads = queryLong(connA, "SELECT COUNT(*) FROM CORE.DEPT WHERE LEAD_EMP_ID IS NOT NULL");
            assertThat(assignedLeads).isGreaterThan(0);

            assertThat(manifests).containsOnlyKeys("ds_a", "ds_b");
            assertThat(manifests.get("ds_a")).exists();
            assertThat(manifests.get("ds_b")).exists();
            assertThat(combinedReport.requestedMode()).isEqualTo(BulkLoadMode.JDBC_BATCH);
            assertThat(combinedReport.totalRows()).isEqualTo(27);
            assertThat(combinedReport.tables()).hasSize(3);
        }
    }

    @Test
    void multiDataSourceExporterSupportsSingleDelegateFallbackAndAggregatesCloseExceptions(@TempDir Path tempDir) throws Exception {
        String url = uniqueH2Url("mds_single");
        String ddl = "CREATE TABLE ITEMS (ID INT PRIMARY KEY, LABEL VARCHAR(20));";
        try (Connection conn = DriverManager.getConnection(url, "sa", "");
             Statement st = conn.createStatement()) {
            st.execute(ddl);
            SchemaModel schema = parser.parse(ddl, DialectType.GENERIC);
            ProjectConfig cfg = new ProjectConfig();
            GenerationPlan plan = new DependencyPlanner().plan(schema, cfg);

            JdbcBatchExporter single = new JdbcBatchExporter(
                    conn, url, cfg, DialectType.GENERIC, plan, JdbcBatchExporter.LoadMode.APPEND, false, tempDir, null);
            try (MultiDataSourceJdbcExporter multi = new MultiDataSourceJdbcExporter(Map.of("only_ds", single))) {
                TableDef tbl = schema.requireTable(TableId.of("ITEMS"));
                // TableId has dataSource == null -> falls back to the sole delegate
                multi.onTableStart(tbl, TableMode.GENERATE);
                multi.onRow(new GeneratedRow(tbl.id(), 1L, Map.of("ID", 1, "LABEL", "alpha"), null));
                multi.onRow(new GeneratedRow(tbl.id(), 2L, Map.of("ID", 2, "LABEL", "beta"), null));
                multi.onTableEnd(tbl, 2);
            }
            assertThat(countRows(conn, "ITEMS")).isEqualTo(2);
        }

        // Verify close() suppresses secondary exceptions when multiple delegates fail to close
        String u1 = uniqueH2Url("mds_err1");
        String u2 = uniqueH2Url("mds_err2");
        Connection c1 = DriverManager.getConnection(u1, "sa", "");
        Connection c2 = DriverManager.getConnection(u2, "sa", "");
        SchemaModel emptySchema = parser.parse(ddl, DialectType.GENERIC);
        ProjectConfig cfg = new ProjectConfig();
        GenerationPlan plan = new DependencyPlanner().plan(emptySchema, cfg);

        JdbcBatchExporter e1 = new JdbcBatchExporter(c1, u1, cfg, DialectType.GENERIC, plan, JdbcBatchExporter.LoadMode.APPEND, false, null, "d1");
        JdbcBatchExporter e2 = new JdbcBatchExporter(c2, u2, cfg, DialectType.GENERIC, plan, JdbcBatchExporter.LoadMode.APPEND, false, null, "d2");
        // Close underlying connections prematurely so exporter.close() -> setAutoCommit fails on both
        c1.close();
        c2.close();
        Map<String, JdbcBatchExporter> broken = new LinkedHashMap<>();
        broken.put("d1", e1);
        broken.put("d2", e2);
        MultiDataSourceJdbcExporter multiBroken = new MultiDataSourceJdbcExporter(broken);
        assertThat(multiBroken.manifestsByDataSource()).isEmpty();
        assertThatThrownBy(multiBroken::close)
                .isInstanceOf(SQLException.class)
                .satisfies(ex -> assertThat(ex.getSuppressed()).hasSize(1));
    }

    @Test
    void targetFkManagerGeneratesAccurateDdlAcrossAllDialectsAndExecutesLifecycleCleanly() throws Exception {
        TableDef parent = new TableDef(
                TableId.of("APP", "PARENT"),
                List.of(ColumnDef.builder("ID", LogicalType.INTEGER).nullable(false).build()),
                List.of("ID"), List.of(), List.of(), List.of()
        );
        ForeignKeyDef physFk = new ForeignKeyDef(
                "FK_CHILD_PARENT", TableId.of("APP", "CHILD"), List.of("PARENT_ID"),
                TableId.of("APP", "PARENT"), List.of("ID"), false);
        ForeignKeyDef logicalFk = new ForeignKeyDef(
                "LFK_IGNORED", TableId.of("APP", "CHILD"), List.of("PARENT_ID"),
                TableId.of("APP", "PARENT"), List.of("ID"), true);
        ForeignKeyDef unnamedFk = new ForeignKeyDef(
                "   ", TableId.of("APP", "CHILD"), List.of("PARENT_ID"),
                TableId.of("APP", "PARENT"), List.of("ID"), false);
        TableDef child = new TableDef(
                TableId.of("APP", "CHILD"),
                List.of(
                        ColumnDef.builder("ID", LogicalType.INTEGER).nullable(false).build(),
                        ColumnDef.builder("PARENT_ID", LogicalType.INTEGER).nullable(false).build()
                ),
                List.of("ID"), List.of(), List.of(physFk, logicalFk, unnamedFk), List.of()
        );
        List<TableDef> tables = List.of(parent, child);

        // 1. DDL generation across EVERY DialectType (with logical & blank-name FKs skipped, no-FK parent skipped)
        assertThat(TargetFkManager.buildDisableStatements(DialectType.POSTGRESQL, DialectRegistry.get(DialectType.POSTGRESQL), tables))
                .containsExactly("SET session_replication_role = 'replica'");
        assertThat(TargetFkManager.buildRestoreStatements(DialectType.POSTGRESQL, DialectRegistry.get(DialectType.POSTGRESQL), tables, false))
                .containsExactly("SET session_replication_role = 'origin'");

        assertThat(TargetFkManager.buildDisableStatements(DialectType.MYSQL, DialectRegistry.get(DialectType.MYSQL), tables))
                .containsExactly("SET FOREIGN_KEY_CHECKS = 0");
        assertThat(TargetFkManager.buildRestoreStatements(DialectType.MYSQL, DialectRegistry.get(DialectType.MYSQL), tables, true))
                .containsExactly("SET FOREIGN_KEY_CHECKS = 1");

        assertThat(TargetFkManager.buildDisableStatements(DialectType.SQL_SERVER, DialectRegistry.get(DialectType.SQL_SERVER), tables))
                .containsExactly("ALTER TABLE [APP].[CHILD] NOCHECK CONSTRAINT ALL");
        assertThat(TargetFkManager.buildRestoreStatements(DialectType.SQL_SERVER, DialectRegistry.get(DialectType.SQL_SERVER), tables, false))
                .containsExactly("ALTER TABLE [APP].[CHILD] WITH NOCHECK CHECK CONSTRAINT ALL");
        assertThat(TargetFkManager.buildRestoreStatements(DialectType.SQL_SERVER, DialectRegistry.get(DialectType.SQL_SERVER), tables, true))
                .containsExactly("ALTER TABLE [APP].[CHILD] WITH CHECK CHECK CONSTRAINT ALL");

        for (DialectType db2 : List.of(DialectType.DB2_LUW, DialectType.DB2_ZOS)) {
            assertThat(TargetFkManager.buildDisableStatements(db2, DialectRegistry.get(db2), tables))
                    .containsExactly(
                            "ALTER TABLE \"APP\".\"CHILD\" ALTER FOREIGN KEY \"FK_CHILD_PARENT\" NOT ENFORCED",
                            "ALTER TABLE \"APP\".\"CHILD\" ALTER FOREIGN KEY \"FK_CHILD_PARENT_ID\" NOT ENFORCED"
                    );
            assertThat(TargetFkManager.buildRestoreStatements(db2, DialectRegistry.get(db2), tables, false))
                    .isEmpty();
            assertThat(TargetFkManager.buildRestoreStatements(db2, DialectRegistry.get(db2), tables, true))
                    .containsExactly(
                            "ALTER TABLE \"APP\".\"CHILD\" ALTER FOREIGN KEY \"FK_CHILD_PARENT\" ENFORCED",
                            "ALTER TABLE \"APP\".\"CHILD\" ALTER FOREIGN KEY \"FK_CHILD_PARENT_ID\" ENFORCED"
                    );
        }

        assertThat(TargetFkManager.buildDisableStatements(DialectType.ORACLE, DialectRegistry.get(DialectType.ORACLE), tables))
                .containsExactly(
                        "ALTER TABLE \"APP\".\"CHILD\" DISABLE CONSTRAINT \"FK_CHILD_PARENT\"",
                        "ALTER TABLE \"APP\".\"CHILD\" DISABLE CONSTRAINT \"FK_CHILD_PARENT_ID\""
                );
        assertThat(TargetFkManager.buildRestoreStatements(DialectType.ORACLE, DialectRegistry.get(DialectType.ORACLE), tables, false))
                .containsExactly(
                        "ALTER TABLE \"APP\".\"CHILD\" ENABLE NOVALIDATE CONSTRAINT \"FK_CHILD_PARENT\"",
                        "ALTER TABLE \"APP\".\"CHILD\" ENABLE NOVALIDATE CONSTRAINT \"FK_CHILD_PARENT_ID\""
                );
        assertThat(TargetFkManager.buildRestoreStatements(DialectType.ORACLE, DialectRegistry.get(DialectType.ORACLE), tables, true))
                .containsExactly(
                        "ALTER TABLE \"APP\".\"CHILD\" ENABLE CONSTRAINT \"FK_CHILD_PARENT\"",
                        "ALTER TABLE \"APP\".\"CHILD\" ENABLE CONSTRAINT \"FK_CHILD_PARENT_ID\""
                );

        assertThat(TargetFkManager.buildDisableStatements(DialectType.GENERIC, DialectRegistry.get(DialectType.GENERIC), tables)).isEmpty();
        assertThat(TargetFkManager.buildRestoreStatements(DialectType.GENERIC, DialectRegistry.get(DialectType.GENERIC), tables, true)).isEmpty();

        // 2. Successful suspend + idempotent second suspend + close + commit using a recording JDBC proxy
        List<String> recordedSql = new ArrayList<>();
        AtomicBoolean committed = new AtomicBoolean(false);
        Connection recordingConn = recordingConnection(recordedSql, committed);
        try (TargetFkManager mgr = new TargetFkManager(recordingConn, DialectType.ORACLE, tables, true)) {
            mgr.suspendForeignKeys();
            mgr.suspendForeignKeys(); // idempotent no-op
            assertThat(mgr.executedStatements())
                    .containsExactly(
                            "ALTER TABLE \"APP\".\"CHILD\" DISABLE CONSTRAINT \"FK_CHILD_PARENT\"",
                            "ALTER TABLE \"APP\".\"CHILD\" DISABLE CONSTRAINT \"FK_CHILD_PARENT_ID\""
                    );
        }
        assertThat(recordedSql).containsExactly(
                "ALTER TABLE \"APP\".\"CHILD\" DISABLE CONSTRAINT \"FK_CHILD_PARENT\"",
                "ALTER TABLE \"APP\".\"CHILD\" DISABLE CONSTRAINT \"FK_CHILD_PARENT_ID\"",
                "ALTER TABLE \"APP\".\"CHILD\" ENABLE CONSTRAINT \"FK_CHILD_PARENT\"",
                "ALTER TABLE \"APP\".\"CHILD\" ENABLE CONSTRAINT \"FK_CHILD_PARENT_ID\""
        );
        assertThat(committed).isTrue();

        // 3. Live H2 execution: null connection, GENERIC, POSTGRESQL superuser error, ORACLE warn vs revalidate-throw, MYSQL
        try (TargetFkManager nullMgr = new TargetFkManager(null, null, null, false)) {
            nullMgr.suspendForeignKeys();
            assertThat(nullMgr.executedStatements()).isEmpty();
            assertThat(nullMgr.warnings()).isEmpty();
        }

        try (Connection h2 = DriverManager.getConnection(uniqueH2Url("fk_mgr"), "sa", "")) {
            // Close without suspend -> no-op
            try (TargetFkManager neverSuspended = new TargetFkManager(h2, DialectType.ORACLE, tables, true)) {
                assertThat(neverSuspended.executedStatements()).isEmpty();
            }

            // GENERIC on live H2 with autoCommit = false commits cleanly
            h2.setAutoCommit(false);
            try (TargetFkManager genMgr = new TargetFkManager(h2, DialectType.GENERIC, tables, false)) {
                genMgr.suspendForeignKeys();
                assertThat(genMgr.warnings()).isEmpty();
            }
            h2.setAutoCommit(true);

            // POSTGRESQL on H2 fails SET session_replication_role and wraps with actionable superuser message
            TargetFkManager pgMgr = new TargetFkManager(h2, DialectType.POSTGRESQL, tables, false);
            assertThatThrownBy(pgMgr::suspendForeignKeys)
                    .isInstanceOf(SQLException.class)
                    .hasMessageContaining("superuser/rds_superuser");

            // ORACLE on H2 with revalidate=false records warnings on suspend & restore without throwing
            TargetFkManager oraNoReval = new TargetFkManager(h2, DialectType.ORACLE, tables, false);
            oraNoReval.suspendForeignKeys();
            oraNoReval.close();
            assertThat(oraNoReval.warnings()).anyMatch(w -> w.contains("Skipped FK suspend"));
            assertThat(oraNoReval.warnings()).anyMatch(w -> w.contains("FK restore warning"));

            // ORACLE on H2 with revalidate=true rethrows SQLException on close()
            TargetFkManager oraReval = new TargetFkManager(h2, DialectType.ORACLE, tables, true);
            oraReval.suspendForeignKeys();
            assertThatThrownBy(oraReval::close).isInstanceOf(SQLException.class);

            // MYSQL on H2 with revalidate=false runs cleanly end-to-end
            try (TargetFkManager mysqlMgr = new TargetFkManager(h2, DialectType.MYSQL, tables, false)) {
                mysqlMgr.suspendForeignKeys();
            }
        }
    }

    @Test
    void jdbcRunRollbackHandlesSelfReferencingCompositeKeysUnlistedTablesMissingManifestAndSqlErrors(
            @TempDir Path tempDir
    ) throws Exception {
        String url = uniqueH2Url("rb_self");
        try (Connection conn = DriverManager.getConnection(url, "sa", "");
             Statement st = conn.createStatement()) {

            st.execute("CREATE SCHEMA ORG");
            st.execute("""
                    CREATE TABLE ORG.NODE (
                        TENANT_ID VARCHAR(4) NOT NULL,
                        NODE_ID INT NOT NULL,
                        MGR_TENANT_ID VARCHAR(4),
                        MGR_NODE_ID INT,
                        LABEL VARCHAR(30) NOT NULL,
                        PRIMARY KEY (TENANT_ID, NODE_ID),
                        CONSTRAINT FK_NODE_MGR FOREIGN KEY (MGR_TENANT_ID, MGR_NODE_ID)
                            REFERENCES ORG.NODE (TENANT_ID, NODE_ID)
                    )
                    """);
            st.execute("""
                    CREATE TABLE ORG.TASK (
                        TASK_ID INT PRIMARY KEY,
                        TENANT_ID VARCHAR(4) NOT NULL,
                        NODE_ID INT NOT NULL,
                        FOREIGN KEY (TENANT_ID, NODE_ID) REFERENCES ORG.NODE (TENANT_ID, NODE_ID)
                    )
                    """);
            st.execute("""
                    CREATE TABLE ORG.TAG (
                        TAG_ID INT PRIMARY KEY,
                        NAME VARCHAR(20) NOT NULL
                    )
                    """);

            // Pre-existing rows that MUST survive surgical rollback
            st.execute("INSERT INTO ORG.NODE VALUES ('T1', 1, NULL, NULL, 'Existing Root')");
            st.execute("INSERT INTO ORG.NODE VALUES ('T1', 2, 'T1', 1, 'Existing Child')");
            st.execute("INSERT INTO ORG.TASK VALUES (10, 'T1', 2)");
            st.execute("INSERT INTO ORG.TAG VALUES (1, 'KeepMe')");

            // Synthetic rows inserted in a run (including a 3-level self-ref chain + cyclic self-ref pair!)
            st.execute("INSERT INTO ORG.NODE VALUES ('T1', 100, NULL, NULL, 'Synth Root')");
            st.execute("INSERT INTO ORG.NODE VALUES ('T1', 101, 'T1', 100, 'Synth Mid')");
            st.execute("INSERT INTO ORG.NODE VALUES ('T1', 102, 'T1', 101, 'Synth Leaf')");
            st.execute("INSERT INTO ORG.NODE VALUES ('T1', 103, 'T1', 102, 'Synth Deep')");
            // Point Synth Root -> Synth Deep to form an in-table cycle that ONLY nullSelfReferences can safely break!
            st.execute("UPDATE ORG.NODE SET MGR_TENANT_ID = 'T1', MGR_NODE_ID = 103 WHERE TENANT_ID = 'T1' AND NODE_ID = 100");
            st.execute("INSERT INTO ORG.TASK VALUES (1000, 'T1', 101), (1001, 'T1', 102), (1002, 'T1', 103)");
            st.execute("INSERT INTO ORG.TAG VALUES (99, 'DropMe')");

            // Build RunManifest where ORG.TAG is NOT listed in deleteOrder (tests fallback inclusion)
            // and ORG.EMPTY_TBL IS in deleteOrder with 0 rows (tests empty-skip branch)
            Path manifest = tempDir.resolve("self-ref.manifest.jsonl.gz");
            try (RunManifest.Writer writer = RunManifest.createWriter(
                    manifest, "run-self-1", DialectType.GENERIC,
                    List.of(TableId.of("ORG", "EMPTY_TBL"), TableId.of("ORG", "TASK"), TableId.of("ORG", "NODE")))) {
                for (int id : List.of(100, 101, 102, 103)) {
                    Map<String, Object> pk = new LinkedHashMap<>();
                    pk.put("TENANT_ID", "T1");
                    pk.put("NODE_ID", id);
                    writer.recordInsertedPk(TableId.of("ORG", "NODE"), pk);
                }
                for (int tid : List.of(1000, 1001, 1002)) {
                    writer.recordInsertedPk(TableId.of("ORG", "TASK"), Map.of("TASK_ID", tid));
                }
                writer.recordInsertedPk(TableId.of("ORG", "TAG"), Map.of("TAG_ID", 99));
            }

            // chunkCommitSize = 2 exercises mid-loop batch flush in BOTH nullSelfReferences and DELETE
            JdbcRunRollback.RollbackResult result = new JdbcRunRollback().rollback(conn, manifest, 2);

            assertThat(result.runId()).isEqualTo("run-self-1");
            assertThat(result.totalDeleted()).isEqualTo(8);
            assertThat(result.deletedByTable())
                    .containsEntry("ORG.TASK", 3L)
                    .containsEntry("ORG.NODE", 4L)
                    .containsEntry("ORG.TAG", 1L);

            // All pre-existing rows survive untouched
            assertThat(countRows(conn, "ORG.NODE")).isEqualTo(2);
            assertThat(countRows(conn, "ORG.TASK")).isEqualTo(1);
            assertThat(countRows(conn, "ORG.TAG")).isEqualTo(1);
            assertThat(conn.getAutoCommit()).isTrue();

            // Missing manifest file -> IOException
            assertThatThrownBy(() -> new JdbcRunRollback().rollback(conn, tempDir.resolve("missing.manifest.jsonl.gz"), 10))
                    .isInstanceOf(IOException.class);

            // Corrupt manifest without HEADER -> IOException
            Path headerless = tempDir.resolve("bad.manifest.jsonl.gz");
            try (OutputStreamWriter osw = new OutputStreamWriter(
                    new GZIPOutputStream(Files.newOutputStream(headerless)), StandardCharsets.UTF_8)) {
                osw.write("{\"type\":\"ROW\",\"table\":\"ORG.TAG\",\"pk\":{\"TAG_ID\":1}}\n");
            }
            assertThatThrownBy(() -> new JdbcRunRollback().rollback(conn, headerless, 10))
                    .isInstanceOf(IOException.class)
                    .hasMessageContaining("missing HEADER");

            // Partial SQL error during rollback rolls back transaction & restores autoCommit
            Path brokenTableManifest = tempDir.resolve("broken-table.manifest.jsonl.gz");
            try (RunManifest.Writer writer = RunManifest.createWriter(
                    brokenTableManifest, "run-err", DialectType.GENERIC, List.of(TableId.of("ORG", "DOES_NOT_EXIST")))) {
                writer.recordInsertedPk(TableId.of("ORG", "DOES_NOT_EXIST"), Map.of("ID", 1));
            }
            assertThatThrownBy(() -> new JdbcRunRollback().rollback(conn, brokenTableManifest, 10))
                    .isInstanceOf(SQLException.class);
            assertThat(conn.getAutoCommit()).isTrue();
        }
    }

    private static Connection recordingConnection(List<String> executed, AtomicBoolean committed) {
        Statement stmtProxy = (Statement) Proxy.newProxyInstance(
                Statement.class.getClassLoader(),
                new Class<?>[]{Statement.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "execute" -> {
                        executed.add((String) args[0]);
                        yield false;
                    }
                    case "close" -> null;
                    default -> null;
                }
        );
        return (Connection) Proxy.newProxyInstance(
                Connection.class.getClassLoader(),
                new Class<?>[]{Connection.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "createStatement" -> stmtProxy;
                    case "getAutoCommit" -> false;
                    case "commit" -> {
                        committed.set(true);
                        yield null;
                    }
                    case "close" -> null;
                    default -> null;
                }
        );
    }

    private static long countRows(Connection conn, String table) throws SQLException {
        return queryLong(conn, "SELECT COUNT(*) FROM " + table);
    }

    private static long queryLong(Connection conn, String sql) throws SQLException {
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private static Set<Integer> queryIntColumn(Connection conn, String sql) throws SQLException {
        Set<Integer> out = new LinkedHashSet<>();
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            while (rs.next()) out.add(rs.getInt(1));
        }
        return out;
    }
}
