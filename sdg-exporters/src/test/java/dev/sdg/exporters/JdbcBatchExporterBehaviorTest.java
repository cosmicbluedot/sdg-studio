package dev.sdg.exporters;

import dev.sdg.core.config.FpeColumnConfig;
import dev.sdg.core.config.MaskingConfig;
import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.SubsetConfig;
import dev.sdg.core.config.TableConfig;
import dev.sdg.core.config.TableMode;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.generator.DataMasker;
import dev.sdg.core.generator.GeneratedRow;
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
import java.io.InputStream;
import java.io.Reader;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Time;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JdbcBatchExporterBehaviorTest {

    private static String freshH2Url(String prefix) {
        return "jdbc:h2:mem:" + prefix + "_" + UUID.randomUUID().toString().replace("-", "") + ";DB_CLOSE_DELAY=-1";
    }

    private static int queryCount(Connection conn, String sql) throws Exception {
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            rs.next();
            return rs.getInt(1);
        }
    }

    @Test
    void cleanAndLoadClearsSelfRefTablePreservesSkipAndExistingAndRollsBackManifest(@TempDir Path tempDir) throws Exception {
        String url = freshH2Url("jdbc_clean");
        TableId gridId = TableId.of("GRID");
        TableDef gridTable = new TableDef(
                gridId,
                List.of(
                        ColumnDef.builder("A", LogicalType.INTEGER).nullable(false).build(),
                        ColumnDef.builder("B", LogicalType.INTEGER).nullable(false).build(),
                        ColumnDef.builder("P_A", LogicalType.INTEGER).nullable(true).build(),
                        ColumnDef.builder("P_B", LogicalType.INTEGER).nullable(true).build(),
                        ColumnDef.builder("NOTE", LogicalType.STRING).nullable(true).build()
                ),
                List.of("A", "B"),
                List.of(),
                List.of(new ForeignKeyDef("FK_GRID_SELF", gridId, List.of("P_A", "P_B"), gridId, List.of("A", "B"), false)),
                List.of()
        );
        TableDef skippedTable = new TableDef(TableId.of("SKIPPED_T"),
                List.of(ColumnDef.builder("ID", LogicalType.INTEGER).nullable(false).build(),
                        ColumnDef.builder("VAL", LogicalType.STRING).nullable(true).build()),
                List.of("ID"), List.of(), List.of(), List.of());
        TableDef existingTable = new TableDef(TableId.of("EXISTING_T"),
                List.of(ColumnDef.builder("ID", LogicalType.INTEGER).nullable(false).build(),
                        ColumnDef.builder("VAL", LogicalType.STRING).nullable(true).build()),
                List.of("ID"), List.of(), List.of(), List.of());

        SchemaModel schema = new SchemaModel(DialectType.GENERIC, List.of(gridTable, skippedTable, existingTable));
        ProjectConfig cfg = new ProjectConfig();
        cfg.setDialect(DialectType.GENERIC);
        cfg.setChunkCommitSize(2);
        TableConfig skipCfg = new TableConfig();
        skipCfg.setMode(TableMode.SKIP);
        TableConfig existCfg = new TableConfig();
        existCfg.setMode(TableMode.EXISTING_DB);
        cfg.getTables().put("SKIPPED_T", skipCfg);
        cfg.getTables().put("EXISTING_T", existCfg);
        GenerationPlan plan = new DependencyPlanner().plan(schema, cfg);

        try (Connection conn = DriverManager.getConnection(url, "sa", "")) {
            try (Statement st = conn.createStatement()) {
                st.execute("""
                        CREATE TABLE GRID (
                            A INT NOT NULL,
                            B INT NOT NULL,
                            P_A INT,
                            P_B INT,
                            NOTE VARCHAR(40),
                            PRIMARY KEY (A, B),
                            FOREIGN KEY (P_A, P_B) REFERENCES GRID (A, B)
                        );
                        CREATE TABLE SKIPPED_T (ID INT PRIMARY KEY, VAL VARCHAR(20));
                        CREATE TABLE EXISTING_T (ID INT PRIMARY KEY, VAL VARCHAR(20));
                        """);
                st.execute("INSERT INTO GRID VALUES (1, 1, NULL, NULL, 'old-root')");
                st.execute("INSERT INTO GRID VALUES (1, 2, 1, 1, 'old-child')");
                st.execute("INSERT INTO SKIPPED_T VALUES (99, 'keep-skip')");
                st.execute("INSERT INTO EXISTING_T VALUES (88, 'keep-existing')");
            }

            Path manifestPath;
            try (JdbcBatchExporter exporter = new JdbcBatchExporter(
                    conn, url, cfg, DialectType.GENERIC, plan,
                    JdbcBatchExporter.LoadMode.CLEAN_AND_LOAD, false, tempDir, null, false,
                    List.of(gridId, skippedTable.id(), existingTable.id())
            )) {
                assertThat(exporter.runId()).startsWith("run-");
                manifestPath = exporter.manifestPath();
                assertThat(manifestPath).isNotNull();

                assertThat(queryCount(conn, "SELECT COUNT(*) FROM GRID")).isZero();
                assertThat(queryCount(conn, "SELECT COUNT(*) FROM SKIPPED_T")).isEqualTo(1);
                assertThat(queryCount(conn, "SELECT COUNT(*) FROM EXISTING_T")).isEqualTo(1);

                exporter.setBulkLoadOptions(null);

                exporter.onTableStart(skippedTable, TableMode.SKIP);
                exporter.onRow(new GeneratedRow(skippedTable.id(), 0, Map.of("ID", 1, "VAL", "x"), null));
                exporter.onTableEnd(skippedTable, 0);

                exporter.onTableStart(existingTable, TableMode.EXISTING_DB);
                exporter.onRow(new GeneratedRow(existingTable.id(), 0, Map.of("ID", 1, "VAL", "x"), null));
                exporter.onTableEnd(existingTable, 0);

                exporter.onTableStart(gridTable, TableMode.GENERATE);
                exporter.onRow(new GeneratedRow(gridId, 0, gridRow(10, 20, null, null, "root"), null));
                exporter.onRow(new GeneratedRow(gridId, 1, gridRow(10, 21, null, null, "child"), null));
                exporter.onRow(new GeneratedRow(gridId, 2, gridRow(10, 22, 10, 21, "grandchild"), null));
                exporter.onTableEnd(gridTable, 3);

                exporter.onDeferredUpdate(TableId.of("UNKNOWN"), Map.of("ID", 1), Map.of("X", 2));
                exporter.onDeferredUpdate(gridId, Map.of(), Map.of("P_A", 10));
                exporter.onDeferredUpdate(gridId, Map.of("A", 10), Map.of());

                Map<String, Object> pkMap = new LinkedHashMap<>();
                pkMap.put("A", 10);
                pkMap.put("B", 21);
                Map<String, Object> fkMap = new LinkedHashMap<>();
                fkMap.put("P_A", 10);
                fkMap.put("P_B", 20);
                exporter.onDeferredUpdate(gridId, pkMap, fkMap);

                assertThat(exporter.bulkLoadReport().totalRows()).isEqualTo(3L);
            }

            assertThat(queryCount(conn, "SELECT COUNT(*) FROM GRID WHERE P_A = 10 AND P_B = 20")).isEqualTo(1);

            JdbcRunRollback.RollbackResult rb = new JdbcRunRollback().rollback(conn, manifestPath, 2);
            assertThat(rb.totalDeleted()).isEqualTo(3L);
            assertThat(queryCount(conn, "SELECT COUNT(*) FROM GRID")).isZero();
        }
    }

    @Test
    void loadsAllLogicalSqlTypesAndNullsAcrossChunksAndRollsBackCompositeKeys(@TempDir Path tempDir) throws Exception {
        String url = freshH2Url("jdbc_types");
        TableId allTypesId = TableId.of("ALL_TYPES");
        List<ColumnDef> allTypeCols = List.of(
                ColumnDef.builder("PK_A", LogicalType.INTEGER).nullable(false).build(),
                ColumnDef.builder("PK_B", LogicalType.INTEGER).nullable(false).build(),
                ColumnDef.builder("C_INT", LogicalType.INTEGER).nullable(true).build(),
                ColumnDef.builder("C_BIGINT", LogicalType.BIGINT).nullable(true).build(),
                ColumnDef.builder("C_DEC", LogicalType.DECIMAL).precision(12).scale(2).nullable(true).build(),
                ColumnDef.builder("C_DBL", LogicalType.DOUBLE).nullable(true).build(),
                ColumnDef.builder("C_BOOL", LogicalType.BOOLEAN).nullable(true).build(),
                ColumnDef.builder("C_CHAR", LogicalType.CHAR).length(4).nullable(true).build(),
                ColumnDef.builder("C_STR", LogicalType.STRING).nullable(true).build(),
                ColumnDef.builder("C_UUID", LogicalType.UUID).nullable(true).build(),
                ColumnDef.builder("C_JSON", LogicalType.JSON).nullable(true).build(),
                ColumnDef.builder("C_XML", LogicalType.XML).nullable(true).build(),
                ColumnDef.builder("C_CLOB", LogicalType.CLOB).nullable(true).build(),
                ColumnDef.builder("C_BIN", LogicalType.BINARY).nullable(true).build(),
                ColumnDef.builder("C_DATE", LogicalType.DATE).nullable(true).build(),
                ColumnDef.builder("C_TIME", LogicalType.TIME).nullable(true).build(),
                ColumnDef.builder("C_TS", LogicalType.TIMESTAMP).nullable(true).build()
        );
        TableDef allTypesTable = new TableDef(allTypesId, allTypeCols, List.of("PK_A", "PK_B"), List.of(), List.of(), List.of());

        ProjectConfig cfg = new ProjectConfig();
        cfg.setDialect(DialectType.GENERIC);
        cfg.setChunkCommitSize(2);
        GenerationPlan plan = new DependencyPlanner().plan(new SchemaModel(DialectType.GENERIC, List.of(allTypesTable)), cfg);

        try (Connection conn = DriverManager.getConnection(url, "sa", "")) {
            try (Statement st = conn.createStatement()) {
                st.execute("""
                        CREATE TABLE ALL_TYPES (
                            PK_A INT NOT NULL,
                            PK_B INT NOT NULL,
                            C_INT INT,
                            C_BIGINT BIGINT,
                            C_DEC DECIMAL(12, 2),
                            C_DBL DOUBLE PRECISION,
                            C_BOOL BOOLEAN,
                            C_CHAR CHAR(4),
                            C_STR VARCHAR(60),
                            C_UUID VARCHAR(40),
                            C_JSON VARCHAR(100),
                            C_XML VARCHAR(100),
                            C_CLOB CLOB,
                            C_BIN VARBINARY(64),
                            C_DATE DATE,
                            C_TIME TIME,
                            C_TS TIMESTAMP,
                            PRIMARY KEY (PK_A, PK_B)
                        )
                        """);
            }

            Path manifestPath;
            try (JdbcBatchExporter exporter = new JdbcBatchExporter(
                    conn, url, cfg, DialectType.GENERIC, plan,
                    JdbcBatchExporter.LoadMode.CLEAN_AND_LOAD, false, tempDir, null, false, List.of(allTypesId)
            )) {
                manifestPath = exporter.manifestPath();
                exporter.onTableStart(allTypesTable, TableMode.GENERATE);
                for (int r = 1; r <= 2; r++) {
                    Map<String, Object> vals = new LinkedHashMap<>();
                    vals.put("PK_A", r);
                    vals.put("PK_B", r * 10);
                    vals.put("C_INT", 100 + r);
                    vals.put("C_BIGINT", 10_000_000_000L + r);
                    vals.put("C_DEC", new BigDecimal("123.45"));
                    vals.put("C_DBL", 9.81d);
                    vals.put("C_BOOL", r == 1);
                    vals.put("C_CHAR", "ABCD");
                    vals.put("C_STR", "hello-" + r);
                    vals.put("C_UUID", UUID.randomUUID().toString());
                    vals.put("C_JSON", "{\"r\":" + r + "}");
                    vals.put("C_XML", "<r>" + r + "</r>");
                    vals.put("C_CLOB", "clob-text-" + r);
                    vals.put("C_BIN", new byte[]{1, 2, 3, (byte) r});
                    vals.put("C_DATE", LocalDate.of(2026, 5, r));
                    vals.put("C_TIME", LocalTime.of(10, 20, r));
                    vals.put("C_TS", LocalDateTime.of(2026, 5, r, 10, 20, 30));
                    exporter.onRow(new GeneratedRow(allTypesId, r - 1, vals, null));
                }
                Map<String, Object> nullVals = new LinkedHashMap<>();
                nullVals.put("PK_A", 3);
                nullVals.put("PK_B", 30);
                for (ColumnDef c : allTypeCols) {
                    if (!c.name().startsWith("PK_")) nullVals.put(c.name(), null);
                }
                exporter.onRow(new GeneratedRow(allTypesId, 2, nullVals, null));
                exporter.onTableEnd(allTypesTable, 3);
                assertThat(exporter.bulkLoadReport().totalRows()).isEqualTo(3L);
            }

            assertThat(queryCount(conn, "SELECT COUNT(*) FROM ALL_TYPES")).isEqualTo(3);

            JdbcRunRollback.RollbackResult rb = new JdbcRunRollback().rollback(conn, manifestPath, 2);
            assertThat(rb.totalDeleted()).isEqualTo(3L);
            assertThat(queryCount(conn, "SELECT COUNT(*) FROM ALL_TYPES")).isZero();
        }
    }

    @Test
    void remapsIdentityKeysForIntDecimalPolymorphicAndDeferredSelfRefUpdates() throws Exception {
        String url = freshH2Url("jdbc_remap");
        try (Connection conn = DriverManager.getConnection(url, "sa", "")) {
            try (Statement st = conn.createStatement()) {
                st.execute("CREATE TABLE PARENTS_INT (ID INT GENERATED BY DEFAULT AS IDENTITY (START WITH 100) PRIMARY KEY, NAME VARCHAR(40))");
                st.execute("CREATE TABLE PARENTS_DEC (ID BIGINT GENERATED BY DEFAULT AS IDENTITY (START WITH 200) PRIMARY KEY, NAME VARCHAR(40))");
                st.execute("CREATE TABLE POLY_NOTES (ID INT PRIMARY KEY, OWNER_TYPE VARCHAR(20), OWNER_ID INT)");
                st.execute("CREATE TABLE CYCLE_NODE (ID INT GENERATED BY DEFAULT AS IDENTITY (START WITH 300) PRIMARY KEY, NEXT_ID INT REFERENCES CYCLE_NODE(ID))");
            }

            TableId pIntId = TableId.of("PARENTS_INT");
            TableDef pInt = new TableDef(pIntId,
                    List.of(ColumnDef.builder("ID", LogicalType.INTEGER).identity(true).nullable(false).build(),
                            ColumnDef.builder("NAME", LogicalType.STRING).nullable(true).build()),
                    List.of("ID"), List.of(), List.of(), List.of());

            TableId pDecId = TableId.of("PARENTS_DEC");
            TableDef pDec = new TableDef(pDecId,
                    List.of(ColumnDef.builder("ID", LogicalType.DECIMAL).identity(true).nullable(false).build(),
                            ColumnDef.builder("NAME", LogicalType.STRING).nullable(true).build()),
                    List.of("ID"), List.of(), List.of(), List.of());

            TableId polyId = TableId.of("POLY_NOTES");
            TableDef poly = new TableDef(polyId,
                    List.of(ColumnDef.builder("ID", LogicalType.INTEGER).nullable(false).build(),
                            ColumnDef.builder("OWNER_TYPE", LogicalType.STRING).nullable(true).build(),
                            ColumnDef.builder("OWNER_ID", LogicalType.INTEGER).nullable(true).build()),
                    List.of("ID"), List.of(), List.of(), List.of());

            TableId cycId = TableId.of("CYCLE_NODE");
            TableDef cyc = cycleNodeTable(cycId);

            ProjectConfig cfg = new ProjectConfig();
            cfg.setChunkCommitSize(1);
            TableConfig polyCfg = new TableConfig();
            TableConfig.PolymorphicForeignKeyConfig pfk = new TableConfig.PolymorphicForeignKeyConfig();
            pfk.setDiscriminatorColumn("OWNER_TYPE");
            pfk.setTargetColumn("OWNER_ID");
            pfk.getTargets().put("PARENT_INT", new TableConfig.PolymorphicTarget("PARENTS_INT", "ID"));
            polyCfg.getPolymorphicForeignKeys().add(pfk);
            cfg.getTables().put("POLY_NOTES", polyCfg);

            GenerationPlan plan = new DependencyPlanner().plan(
                    new SchemaModel(DialectType.GENERIC, List.of(pInt, pDec, poly, cyc)), cfg);

            try (JdbcBatchExporter exporter = new JdbcBatchExporter(
                    conn, url, cfg, DialectType.GENERIC, plan,
                    JdbcBatchExporter.LoadMode.APPEND, false, null, null
            )) {
                assertThat(exporter.manifestPath()).isNull();

                exporter.onTableStart(pInt, TableMode.GENERATE);
                exporter.onRow(new GeneratedRow(pIntId, 0, Map.of("ID", 1, "NAME", "Alice"), null));
                exporter.onTableEnd(pInt, 1);

                exporter.onTableStart(pDec, TableMode.GENERATE);
                exporter.onRow(new GeneratedRow(pDecId, 0, Map.of("ID", new BigDecimal("1"), "NAME", "Bob"), null));
                exporter.onTableEnd(pDec, 1);

                exporter.onTableStart(poly, TableMode.GENERATE);
                exporter.onRow(new GeneratedRow(polyId, 0, Map.of("ID", 10, "OWNER_TYPE", "PARENT_INT", "OWNER_ID", 1), null));
                Map<String, Object> nullDisc = new LinkedHashMap<>();
                nullDisc.put("ID", 11);
                nullDisc.put("OWNER_TYPE", null);
                nullDisc.put("OWNER_ID", 99);
                exporter.onRow(new GeneratedRow(polyId, 1, nullDisc, null));
                exporter.onRow(new GeneratedRow(polyId, 2, Map.of("ID", 12, "OWNER_TYPE", "UNKNOWN_TYPE", "OWNER_ID", 99), null));
                exporter.onTableEnd(poly, 3);

                exporter.onTableStart(cyc, TableMode.GENERATE);
                Map<String, Object> c1 = new LinkedHashMap<>();
                c1.put("ID", 1);
                c1.put("NEXT_ID", null);
                Map<String, Object> c2 = new LinkedHashMap<>();
                c2.put("ID", 2);
                c2.put("NEXT_ID", null);
                exporter.onRow(new GeneratedRow(cycId, 0, c1, null));
                exporter.onRow(new GeneratedRow(cycId, 1, c2, null));
                exporter.onTableEnd(cyc, 2);

                exporter.onDeferredUpdate(cycId, Map.of("ID", 1), Map.of("NEXT_ID", 2));
                Map<String, Object> nullFk = new LinkedHashMap<>();
                nullFk.put("NEXT_ID", null);
                exporter.onDeferredUpdate(cycId, Map.of("ID", 2), nullFk);

                // Trigger hasActiveParentRemap=true with BulkLoadMode.AUTO on child table
                exporter.setBulkLoadOptions(BulkLoadOptions.defaults());
                exporter.onTableStart(cyc, TableMode.GENERATE);
                exporter.onTableEnd(cyc, 0);
            }

            assertThat(queryCount(conn, "SELECT COUNT(*) FROM POLY_NOTES WHERE ID = 10 AND OWNER_ID = 100")).isEqualTo(1);
            assertThat(queryCount(conn, "SELECT COUNT(*) FROM CYCLE_NODE WHERE ID = 300 AND NEXT_ID = 301")).isEqualTo(1);
        }
    }

    @Test
    void throwsIllegalStateOnDeferredUpdateFailureFkViolationMissingTableAndNativeOnly() throws Exception {
        String url = freshH2Url("jdbc_errors");
        try (Connection conn = DriverManager.getConnection(url, "sa", "")) {
            try (Statement st = conn.createStatement()) {
                st.execute("CREATE TABLE POLY_NOTES (ID INT PRIMARY KEY, OWNER_TYPE VARCHAR(20), OWNER_ID INT)");
                st.execute("CREATE TABLE CYCLE_NODE (ID INT GENERATED BY DEFAULT AS IDENTITY (START WITH 300) PRIMARY KEY, NEXT_ID INT REFERENCES CYCLE_NODE(ID))");
            }

            TableId polyId = TableId.of("POLY_NOTES");
            TableDef poly = new TableDef(polyId,
                    List.of(ColumnDef.builder("ID", LogicalType.INTEGER).nullable(false).build(),
                            ColumnDef.builder("OWNER_TYPE", LogicalType.STRING).nullable(true).build(),
                            ColumnDef.builder("OWNER_ID", LogicalType.INTEGER).nullable(true).build()),
                    List.of("ID"), List.of(), List.of(), List.of());
            TableId cycId = TableId.of("CYCLE_NODE");
            TableDef cyc = cycleNodeTable(cycId);

            ProjectConfig cfg = new ProjectConfig();
            cfg.setChunkCommitSize(1);
            GenerationPlan plan = new DependencyPlanner().plan(new SchemaModel(DialectType.GENERIC, List.of(poly, cyc)), cfg);

            try (JdbcBatchExporter exporter = new JdbcBatchExporter(
                    conn, url, cfg, DialectType.GENERIC, plan,
                    JdbcBatchExporter.LoadMode.APPEND, false, null, null
            )) {
                // Register CYCLE_NODE in tableLookup so onDeferredUpdate executes SQL
                exporter.onTableStart(cyc, TableMode.GENERATE);
                exporter.onTableEnd(cyc, 0);

                assertThatThrownBy(() -> exporter.onDeferredUpdate(cycId, Map.of("NO_SUCH_COL", 1), Map.of("NEXT_ID", 2)))
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessageContaining("Failed deferred FK update");

                exporter.setBulkLoadOptions(BulkLoadOptions.jdbcBatch());
                exporter.onTableStart(cyc, TableMode.GENERATE);
                assertThatThrownBy(() -> exporter.onRow(
                        new GeneratedRow(cycId, 99, Map.of("ID", 99, "NEXT_ID", 999_999), null)))
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessageContaining("Failed inserting row");
                exporter.onTableEnd(cyc, 0);

                TableDef missing = new TableDef(TableId.of("DOES_NOT_EXIST"),
                        List.of(ColumnDef.builder("ID", LogicalType.INTEGER).nullable(false).build()),
                        List.of("ID"), List.of(), List.of(), List.of());
                assertThatThrownBy(() -> exporter.onTableStart(missing, TableMode.GENERATE))
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessageContaining("Failed preparing INSERT");

                exporter.setBulkLoadOptions(BulkLoadOptions.of(BulkLoadMode.NATIVE_ONLY, 500, false, false));
                assertThatThrownBy(() -> exporter.onTableStart(poly, TableMode.GENERATE))
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessageContaining("NATIVE_ONLY");
            }
        }
    }

    @Test
    void bindsPostgresTypesOtherWithTunedUrlAndPreservesDb2IdentityValues(@TempDir Path tempDir) throws Exception {
        String url = freshH2Url("jdbc_dialects");
        ProjectConfig cfg = new ProjectConfig();
        cfg.setChunkCommitSize(1);

        try (Connection conn = DriverManager.getConnection(url, "sa", "")) {
            try (Statement st = conn.createStatement()) {
                st.execute("CREATE TABLE PG_ENUM_T (ID INT PRIMARY KEY, U_COL VARCHAR(64), J_COL VARCHAR(64), E_COL VARCHAR(64), V_COL VARCHAR(40), T_COL VARCHAR(40))");
                st.execute("CREATE TABLE DB2_ID_T (ID INT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY, LABEL VARCHAR(40))");
            }

            TableId pgId = TableId.of("PG_ENUM_T");
            TableDef pgTable = new TableDef(pgId,
                    List.of(
                            ColumnDef.builder("ID", LogicalType.INTEGER).nullable(false).build(),
                            ColumnDef.builder("U_COL", LogicalType.UUID).rawSqlType("uuid").nullable(true).build(),
                            ColumnDef.builder("J_COL", LogicalType.JSON).rawSqlType("jsonb").nullable(true).build(),
                            ColumnDef.builder("E_COL", LogicalType.STRING).rawSqlType("order_status_enum").nullable(true).build(),
                            ColumnDef.builder("V_COL", LogicalType.STRING).rawSqlType("VARCHAR").nullable(true).build(),
                            ColumnDef.builder("T_COL", LogicalType.STRING).rawSqlType("TEXT").nullable(true).build()
                    ),
                    List.of("ID"), List.of(), List.of(), List.of());
            GenerationPlan pgPlan = new DependencyPlanner().plan(new SchemaModel(DialectType.POSTGRESQL, List.of(pgTable)), cfg);
            try (JdbcBatchExporter pgExp = new JdbcBatchExporter(
                    conn, "jdbc:postgresql://localhost:5432/test?reWriteBatchedInserts=true", cfg,
                    DialectType.POSTGRESQL, pgPlan, JdbcBatchExporter.LoadMode.APPEND, false, null, null
            )) {
                pgExp.onTableStart(pgTable, TableMode.GENERATE);
                pgExp.onRow(new GeneratedRow(pgId, 0, Map.of(
                        "ID", 1,
                        "U_COL", UUID.randomUUID().toString(),
                        "J_COL", "{\"ok\":true}",
                        "E_COL", "SHIPPED",
                        "V_COL", "regular",
                        "T_COL", "textval"
                ), null));
                pgExp.onTableEnd(pgTable, 1);
                assertThat(pgExp.bulkLoadReport().tables().getFirst().loader())
                        .isEqualTo(BulkLoadReport.LOADER_JDBC_TUNED);
            }
            assertThat(queryCount(conn, "SELECT COUNT(*) FROM PG_ENUM_T")).isEqualTo(1);

            TableId db2Id = TableId.of("DB2_ID_T");
            TableDef db2Table = new TableDef(db2Id,
                    List.of(ColumnDef.builder("ID", LogicalType.INTEGER).identity(true).nullable(false).build(),
                            ColumnDef.builder("LABEL", LogicalType.STRING).nullable(true).build()),
                    List.of("ID"), List.of(), List.of(), List.of());
            GenerationPlan db2Plan = new DependencyPlanner().plan(new SchemaModel(DialectType.DB2_LUW, List.of(db2Table)), cfg);
            try (JdbcBatchExporter db2Exp = new JdbcBatchExporter(
                    conn, url, cfg, DialectType.DB2_LUW, db2Plan,
                    JdbcBatchExporter.LoadMode.APPEND, false, tempDir, null, true, null
            )) {
                db2Exp.onTableStart(db2Table, TableMode.GENERATE);
                db2Exp.onRow(new GeneratedRow(db2Id, 0, Map.of("ID", 555, "LABEL", "preserved"), null));
                db2Exp.onTableEnd(db2Table, 1);
            }
            assertThat(queryCount(conn, "SELECT COUNT(*) FROM DB2_ID_T WHERE ID = 555")).isEqualTo(1);
        }
    }

    @Test
    void optimizesBulkLoadUrlsMergesReportsAndEvaluatesDialectFallbackStrategies() throws Exception {
        BulkLoadOptions nullModeOpt = new BulkLoadOptions(null, 0, false, false, false);
        assertThat(nullModeOpt.mode()).isEqualTo(BulkLoadMode.AUTO);
        assertThat(nullModeOpt.batchSize()).isEqualTo(2_000);
        assertThat(BulkLoadOptions.optimizeJdbcUrl(null, DialectType.POSTGRESQL, null)).isNull();
        assertThat(BulkLoadOptions.optimizeJdbcUrl("  ", DialectType.POSTGRESQL, null)).isEqualTo("  ");
        assertThat(BulkLoadOptions.optimizeJdbcUrl("jdbc:oracle:thin:@h:1521/orcl", null, null))
                .isEqualTo("jdbc:oracle:thin:@h:1521/orcl");
        assertThat(BulkLoadOptions.optimizeJdbcUrl("jdbc:oracle:thin:@h:1521/orcl", DialectType.ORACLE, null))
                .isEqualTo("jdbc:oracle:thin:@h:1521/orcl");
        assertThat(BulkLoadOptions.optimizeJdbcUrl("jdbc:sqlserver://h:1433;databaseName=db;", DialectType.SQL_SERVER, null))
                .endsWith(";useBulkCopyForBatchInsert=true");
        assertThat(BulkLoadOptions.optimizeJdbcUrl("jdbc:sqlserver://h:1433;useBulkCopyForBatchInsert=false", DialectType.SQL_SERVER, null))
                .doesNotContain("useBulkCopyForBatchInsert=true");
        assertThat(BulkLoadOptions.isTunedJdbcUrl(null, DialectType.POSTGRESQL)).isFalse();
        assertThat(BulkLoadOptions.isTunedJdbcUrl("jdbc:mysql://h/d?rewriteBatchedStatements=true", DialectType.MYSQL)).isTrue();
        assertThat(BulkLoadOptions.isTunedJdbcUrl("jdbc:sqlserver://h;useBulkCopyForBatchInsert=true", DialectType.SQL_SERVER)).isTrue();
        assertThat(BulkLoadOptions.isTunedJdbcUrl("jdbc:oracle:thin:@h:1521/db", DialectType.ORACLE)).isFalse();

        BulkLoadReport emptyReport = BulkLoadReport.fromEntries(null, List.of(), -5L);
        assertThat(emptyReport.requestedMode()).isEqualTo(BulkLoadMode.AUTO);
        assertThat(emptyReport.totalRows()).isZero();
        BulkLoadReport merged = BulkLoadReport.merge(BulkLoadMode.AUTO, Arrays.asList(
                null,
                BulkLoadReport.fromEntries(BulkLoadMode.AUTO, List.of(
                        BulkLoadReport.TableLoadStats.of("t1", BulkLoadReport.LOADER_JDBC_BATCH, 10, 0, "  "),
                        BulkLoadReport.TableLoadStats.of("t2", BulkLoadReport.LOADER_JDBC_BATCH, 20, 100, "fallback")
                ), 0L)
        ));
        assertThat(merged.totalRows()).isEqualTo(30L);
        assertThat(merged.notes()).containsExactly("t2: fallback");
        assertThat(BulkLoadReport.capabilityLabel(null)).isEqualTo("JDBC Batch");
        for (DialectType dt : DialectType.values()) {
            assertThat(BulkLoadReport.capabilityLabel(dt)).isNotBlank();
        }

        TableDef plainTbl = sampleBulkTable();
        TableDef xmlTbl = new TableDef(TableId.of("dbo", "xml_t"),
                List.of(ColumnDef.builder("id", LogicalType.INTEGER).nullable(false).build(),
                        ColumnDef.builder("payload", LogicalType.XML).nullable(true).build()),
                List.of("id"), List.of(), List.of(), List.of());

        try (Connection h2 = DriverManager.getConnection(freshH2Url("bulk_strat"), "sa", "")) {
            assertThat(BulkLoadStrategy.trySelectNative(h2, DialectType.POSTGRESQL, plainTbl, BulkLoadOptions.jdbcBatch(), null, false, false).isNative())
                    .isFalse();
            assertThat(BulkLoadStrategy.trySelectNative(null, DialectType.POSTGRESQL, plainTbl, null, null, false, false).fallbackReason())
                    .contains("Missing");
            assertThat(BulkLoadStrategy.trySelectNative(h2, DialectType.POSTGRESQL, plainTbl, BulkLoadOptions.defaults(), null, false, true).fallbackReason())
                    .contains("Parent IDENTITY");
            assertThat(BulkLoadStrategy.trySelectNative(h2, DialectType.POSTGRESQL, plainTbl, BulkLoadOptions.defaults(), null, false, false).fallbackReason())
                    .contains("PGConnection");
            assertThat(BulkLoadStrategy.trySelectNative(h2, DialectType.MYSQL, plainTbl,
                    BulkLoadOptions.of(BulkLoadMode.AUTO, 500, false, true), null, false, false).fallbackReason())
                    .isNotBlank();
            assertThat(BulkLoadStrategy.trySelectNative(h2, DialectType.SQL_SERVER, plainTbl, BulkLoadOptions.defaults(), null, false, false).fallbackReason())
                    .contains("mssql-jdbc");
            assertThat(BulkLoadStrategy.trySelectNative(h2, DialectType.SQL_SERVER, xmlTbl, BulkLoadOptions.defaults(), null, false, false).fallbackReason())
                    .contains("XML");
            assertThat(BulkLoadStrategy.trySelectNative(h2, DialectType.ORACLE, plainTbl, BulkLoadOptions.defaults(), null, false, false).fallbackReason())
                    .contains("Oracle");
            assertThat(BulkLoadStrategy.trySelectNative(h2, DialectType.DB2_LUW, plainTbl, BulkLoadOptions.defaults(), null, false, false).fallbackReason())
                    .contains("DB2");
            assertThat(BulkLoadStrategy.trySelectNative(h2, DialectType.GENERIC, plainTbl, BulkLoadOptions.defaults(), null, false, false).fallbackReason())
                    .contains("Generic");
        }
    }

    @Test
    void exercisesPostgresAndMySqlNativeBulkWritersConvertersAndFlushErrors() throws Exception {
        TableDef plainTbl = sampleBulkTable();
        try (Connection h2 = DriverManager.getConnection(freshH2Url("pg_my_bulk"), "sa", "")) {
            assertThat(PostgresCopyBulkWriter.tryCreate(h2, 500, null)).isNull();
            assertThat(PostgresCopyBulkWriter.optimizeTargetJdbcUrl(null, DialectType.MYSQL)).isNull();
            assertThat(PostgresCopyBulkWriter.optimizeTargetJdbcUrl("jdbc:mysql://h/d?rewriteBatchedStatements=true", DialectType.MYSQL))
                    .isEqualTo("jdbc:mysql://h/d?rewriteBatchedStatements=true");
            StringBuilder pgSb = new StringBuilder();
            PostgresCopyBulkWriter.appendCsvValue(pgSb, "line\rbreak");
            assertThat(pgSb.toString()).isEqualTo("\"line\rbreak\"");

            StringBuilder mySb = new StringBuilder();
            MySqlLoadDataBulkWriter.appendEscapedValue(mySb, Boolean.FALSE);
            mySb.append('|');
            MySqlLoadDataBulkWriter.appendEscapedValue(mySb, "a\rb\0c");
            assertThat(mySb.toString()).isEqualTo("0|\"a\\rb\\0c\"");

            PostgresCopyBulkWriter pgWriter = PostgresCopyBulkWriter.createForTest(
                    h2, new ThrowingCopyMgr(), ThrowingCopyMgr.class.getMethod("copyIn", String.class, Reader.class),
                    500, null, true);
            pgWriter.onTableStart(plainTbl, TableMode.SKIP);
            pgWriter.onRow(new GeneratedRow(plainTbl.id(), 0, Map.of("id", 1), null));
            pgWriter.onTableEnd(plainTbl, 0);
            pgWriter.onTableStart(plainTbl, TableMode.GENERATE);
            pgWriter.onRow(new GeneratedRow(plainTbl.id(), 0, Map.of("id", 1), null));
            assertThatThrownBy(() -> pgWriter.onTableEnd(plainTbl, 1))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("simulated-copy-io");
            pgWriter.releaseResources();
            pgWriter.close();

            Connection failingMySqlConn = (Connection) Proxy.newProxyInstance(
                    Connection.class.getClassLoader(),
                    new Class<?>[]{Connection.class},
                    (p, m, a) -> switch (m.getName()) {
                        case "createStatement" -> throw new SQLException("boom-mysql");
                        case "getAutoCommit" -> true;
                        default -> null;
                    });
            MySqlLoadDataBulkWriter myWriter = MySqlLoadDataBulkWriter.createForTest(
                    failingMySqlConn, TestMySqlStmt.class,
                    TestMySqlStmt.class.getMethod("setLocalInfileInputStream", InputStream.class),
                    500, null, true);
            assertThat(myWriter.loaderName()).isEqualTo(BulkLoadReport.LOADER_MYSQL_LOAD_DATA);
            myWriter.onTableStart(plainTbl, TableMode.SKIP);
            myWriter.onRow(new GeneratedRow(plainTbl.id(), 0, Map.of("id", 1), null));
            myWriter.onTableEnd(plainTbl, 0);
            myWriter.onTableStart(plainTbl, TableMode.GENERATE);
            myWriter.onRow(new GeneratedRow(plainTbl.id(), 0, Map.of("id", 1), null));
            assertThatThrownBy(() -> myWriter.onTableEnd(plainTbl, 1))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("boom-mysql");
            myWriter.close();
        }
    }

    @Test
    void exercisesSqlServerBulkCopyConvertersAndProxyInspection() throws Exception {
        assertThat(SqlServerBulkCopyWriter.convertForBulkCopy(LocalTime.of(7, 8, 9)))
                .isEqualTo(Time.valueOf(LocalTime.of(7, 8, 9)));
        for (LogicalType lt : LogicalType.values()) {
            ColumnDef withMeta = ColumnDef.builder("c", lt).precision(10).scale(2).length(50).build();
            ColumnDef noMeta = ColumnDef.builder("c2", lt).build();
            assertThat(SqlServerBulkCopyWriter.jdbcType(withMeta)).isNotZero();
            assertThat(SqlServerBulkCopyWriter.columnPrecision(withMeta)).isGreaterThanOrEqualTo(0);
            assertThat(SqlServerBulkCopyWriter.columnPrecision(noMeta)).isGreaterThanOrEqualTo(0);
        }

        TableDef plainTbl = sampleBulkTable();
        try (Connection h2 = DriverManager.getConnection(freshH2Url("mssql_bulk"), "sa", "")) {
            SqlServerBulkCopyWriter msWriter = SqlServerBulkCopyWriter.createForTest(
                    h2,
                    InspectingBulkCopy.class.getConstructor(Connection.class),
                    InspectingBulkData.class,
                    InspectingBulkOptions.class,
                    BulkLoadOptions.of(BulkLoadMode.AUTO, 500, true, false),
                    null);
            msWriter.onTableStart(plainTbl, TableMode.SKIP);
            msWriter.onRow(new GeneratedRow(plainTbl.id(), 0, Map.of("id", 1), null));
            msWriter.onTableEnd(plainTbl, 0);
            msWriter.onTableStart(plainTbl, TableMode.GENERATE);
            msWriter.onRow(new GeneratedRow(plainTbl.id(), 0, Map.of("id", 1), null));
            msWriter.onTableEnd(plainTbl, 1);
            msWriter.close();
            assertThat(InspectingBulkCopy.lastToString).contains("1 rows");
            assertThat(InspectingBulkCopy.lastColNames).contains("id", "dt");
        }
    }

    @Test
    void evaluatesCopyMaskSqlSupportLimitsFpeLookupsPiiLeaksAndParentChecks() {
        TableDef itemsTable = itemsTableDef();
        TableId itemsId = itemsTable.id();

        assertThat(CopyMaskSqlSupport.findTableLimit(null, itemsTable, 10)).isEqualTo(10);
        Map<String, Integer> limits = new LinkedHashMap<>();
        limits.put("OTHER", 5);
        limits.put("ITEMS", 25);
        assertThat(CopyMaskSqlSupport.findTableLimit(limits, itemsTable, 10)).isEqualTo(25);
        Map<String, Integer> nullLimit = new LinkedHashMap<>();
        nullLimit.put("ITEMS", null);
        assertThat(CopyMaskSqlSupport.findTableLimit(nullLimit, itemsTable, 10)).isEqualTo(10);
        assertThat(CopyMaskSqlSupport.findTableLimit(Map.of("NOPE", 3), itemsTable, 10)).isEqualTo(10);

        FpeColumnConfig fpeCfg = FpeColumnConfig.of("card-tweak", 4, 4);
        Map<String, Map<String, FpeColumnConfig>> fpeMap = Map.of("ITEMS", Map.of("CARD", fpeCfg));
        assertThat(CopyMaskSqlSupport.findTableFpeOptions(fpeMap, itemsTable)).containsKey("CARD");
        assertThat(CopyMaskSqlSupport.findTableFpeOptions(Map.of("OTHER", Map.of()), itemsTable)).isEmpty();
        assertThat(CopyMaskSqlSupport.findColFpe(Map.of("CARD", fpeCfg), "card")).isSameAs(fpeCfg);
        assertThat(CopyMaskSqlSupport.findColFpe(Map.of("CARD", fpeCfg), "nope")).isNull();

        assertThat(CopyMaskSqlSupport.isPiiLeak(null, "abc", DataMasker.MaskStrategy.EMAIL)).isFalse();
        assertThat(CopyMaskSqlSupport.isPiiLeak("abc", "abc", DataMasker.MaskStrategy.NULLIFY)).isFalse();
        assertThat(CopyMaskSqlSupport.isPiiLeak("ab", "ab", DataMasker.MaskStrategy.CONSTANT)).isFalse();
        assertThat(CopyMaskSqlSupport.isPiiLeak("REDACTED", "REDACTED", DataMasker.MaskStrategy.CONSTANT)).isTrue();

        ForeignKeyDef fk = new ForeignKeyDef("FK_TEST", itemsId, List.of("ID"), itemsId, List.of("ID"), false);
        assertThat(CopyMaskSqlSupport.satisfiesCopiedParents(
                Map.of("id", 1), List.of(fk), Map.of(itemsId, Map.of("ID", Set.of(1L))))).isTrue();
        assertThat(CopyMaskSqlSupport.satisfiesCopiedParents(
                Map.of("other", 1), List.of(fk), Map.of(itemsId, Map.of("ID", Set.of(1L))))).isTrue();
    }

    @Test
    void inspectsCopyMaskPreflightTargetDriftAndPiiLeaks() throws Exception {
        String srcUrl = freshH2Url("cm_preflight_src");
        String tgtUrl = freshH2Url("cm_preflight_tgt");

        try (Connection src = DriverManager.getConnection(srcUrl, "sa", "");
             Connection tgt = DriverManager.getConnection(tgtUrl, "sa", "")) {
            seedCopyMaskSource(src);
            try (Statement tst = tgt.createStatement()) {
                tst.execute("""
                        CREATE TABLE ITEMS (
                            ID INT PRIMARY KEY,
                            SECRET VARCHAR(60),
                            CARD VARCHAR(30),
                            D_COL DATE,
                            T_COL TIME,
                            TS_COL TIMESTAMP,
                            B_COL BOOLEAN,
                            CL_COL CLOB,
                            BIN_COL VARBINARY(16)
                        )
                        """);
            }

            TableDef itemsTable = itemsTableDef();
            TableDef missingTargetTable = new TableDef(TableId.of("MISSING_ON_TARGET"),
                    List.of(ColumnDef.builder("ID", LogicalType.INTEGER).nullable(false).build(),
                            ColumnDef.builder("VAL", LogicalType.STRING).nullable(true).build()),
                    List.of("ID"), List.of(), List.of(), List.of());

            SchemaModel schema = new SchemaModel(DialectType.GENERIC, List.of(itemsTable, missingTargetTable));
            SubsetConfig subsetCfg = new SubsetConfig();
            subsetCfg.setEnabled(true);
            subsetCfg.setAnchorTable("ITEMS");
            subsetCfg.setMode(SubsetConfig.SampleMode.ROW_COUNT);
            subsetCfg.setRowCount(1);
            RelationalSubsetResolver.ResolvedSubset resolved = new RelationalSubsetResolver()
                    .resolve(src, DialectType.GENERIC, schema, new ProjectConfig(), subsetCfg, null, 42L);

            FpeColumnConfig fpeCfg = FpeColumnConfig.of("card-tweak", 4, 4);
            Map<String, Map<String, FpeColumnConfig>> fpeMap = Map.of("ITEMS", Map.of("CARD", fpeCfg));
            JdbcCopyAndMaskRunner.CopyMaskOptions opts = new JdbcCopyAndMaskRunner.CopyMaskOptions(
                    null, MaskingConfig.FkHandlingMode.DISABLE_TARGET_FKS, false, 10, 1,
                    List.of(), Map.of(), Map.of(), subsetCfg, fpeMap
            );
            Map<String, Map<String, DataMasker.MaskStrategy>> masks = Map.of(
                    "ITEMS", Map.of(
                            "SECRET", DataMasker.MaskStrategy.CONSTANT,
                            "CARD", DataMasker.MaskStrategy.FPE_FORMAT
                    )
            );

            JdbcCopyAndMaskRunner.DryRunPreview preview = CopyMaskPreflightInspector.inspect(
                    src, DialectType.GENERIC, tgt, DialectType.GENERIC,
                    List.of(itemsTable, missingTargetTable), opts, masks,
                    new DataMasker(42L, Locale.US, "secret"), 5, resolved
            );
            assertThat(preview.targetChecked()).isTrue();
            assertThat(preview.zeroPiiLeakVerified()).isFalse();
            assertThat(preview.tables()).hasSize(2);
            assertThat(preview.tables().get(0).targetTableExists()).isTrue();
            assertThat(preview.tables().get(0).targetWarnings()).anyMatch(w -> w.contains("EXTRA_COL"));
            assertThat(preview.tables().get(1).targetTableExists()).isFalse();
            assertThat(preview.tables().get(1).targetWarnings()).anyMatch(w -> w.contains("MISSING_ON_TARGET"));
        }
    }

    @Test
    void loadsExistingKeysWithDefaultExplicitEmptyPkAndMissingTableError() throws Exception {
        String srcUrl = freshH2Url("cm_keys_src");
        try (Connection src = DriverManager.getConnection(srcUrl, "sa", "")) {
            seedCopyMaskSource(src);
            TableDef itemsTable = itemsTableDef();

            JdbcExistingKeyProvider keyProvider = new JdbcExistingKeyProvider(src, DialectType.GENERIC);
            assertThat(keyProvider.loadExistingKeys(itemsTable, null)).hasSize(1);
            assertThat(keyProvider.loadExistingKeys(itemsTable, Set.of("ID", "SECRET"))).hasSize(1);

            TableDef noPkTable = new TableDef(TableId.of("ITEMS"), itemsTable.columns(), List.of(), List.of(), List.of(), List.of());
            assertThat(keyProvider.loadExistingKeys(noPkTable, null)).isEmpty();

            TableDef badTable = new TableDef(TableId.of("NO_SUCH_TBL"),
                    List.of(ColumnDef.builder("ID", LogicalType.INTEGER).nullable(false).build()),
                    List.of("ID"), List.of(), List.of(), List.of());
            assertThatThrownBy(() -> keyProvider.loadExistingKeys(badTable, null))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("Failed loading EXISTING_DB keys");
        }
    }

    private static Map<String, Object> gridRow(int a, int b, Integer pA, Integer pB, String note) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("A", a);
        row.put("B", b);
        row.put("P_A", pA);
        row.put("P_B", pB);
        row.put("NOTE", note);
        return row;
    }

    private static TableDef cycleNodeTable(TableId cycId) {
        return new TableDef(cycId,
                List.of(ColumnDef.builder("ID", LogicalType.INTEGER).identity(true).nullable(false).build(),
                        ColumnDef.builder("NEXT_ID", LogicalType.INTEGER).nullable(true).build()),
                List.of("ID"), List.of(),
                List.of(new ForeignKeyDef("FK_CYC_SELF", cycId, List.of("NEXT_ID"), cycId, List.of("ID"), false)),
                List.of());
    }

    private static TableDef sampleBulkTable() {
        return new TableDef(TableId.of("app", "t"),
                List.of(ColumnDef.builder("id", LogicalType.INTEGER).nullable(false).build(),
                        ColumnDef.builder("dt", LogicalType.DATE).nullable(true).build(),
                        ColumnDef.builder("ts", LogicalType.TIMESTAMP).nullable(true).build(),
                        ColumnDef.builder("clob_c", LogicalType.CLOB).nullable(true).build()),
                List.of("id"), List.of(), List.of(), List.of());
    }

    private static TableDef itemsTableDef() {
        return new TableDef(TableId.of("ITEMS"),
                List.of(
                        ColumnDef.builder("ID", LogicalType.INTEGER).nullable(false).build(),
                        ColumnDef.builder("SECRET", LogicalType.STRING).nullable(true).build(),
                        ColumnDef.builder("CARD", LogicalType.STRING).nullable(true).build(),
                        ColumnDef.builder("EXTRA_COL", LogicalType.STRING).nullable(true).build(),
                        ColumnDef.builder("D_COL", LogicalType.DATE).nullable(true).build(),
                        ColumnDef.builder("T_COL", LogicalType.TIME).nullable(true).build(),
                        ColumnDef.builder("TS_COL", LogicalType.TIMESTAMP).nullable(true).build(),
                        ColumnDef.builder("B_COL", LogicalType.BOOLEAN).nullable(true).build(),
                        ColumnDef.builder("CL_COL", LogicalType.CLOB).nullable(true).build(),
                        ColumnDef.builder("BIN_COL", LogicalType.BINARY).nullable(true).build()
                ),
                List.of("ID"), List.of(), List.of(), List.of());
    }

    private static void seedCopyMaskSource(Connection src) throws SQLException {
        try (Statement st = src.createStatement()) {
            st.execute("""
                    CREATE TABLE ITEMS (
                        ID INT PRIMARY KEY,
                        SECRET VARCHAR(60),
                        CARD VARCHAR(30),
                        EXTRA_COL VARCHAR(20),
                        D_COL DATE,
                        T_COL TIME,
                        TS_COL TIMESTAMP,
                        B_COL BOOLEAN,
                        CL_COL CLOB,
                        BIN_COL VARBINARY(16)
                    );
                    CREATE TABLE MISSING_ON_TARGET (ID INT PRIMARY KEY, VAL VARCHAR(20));
                    """);
            st.execute("""
                    INSERT INTO ITEMS VALUES (
                        1, 'REDACTED', '4111-2222-3333-4444', 'x',
                        DATE '2026-02-03', TIME '11:22:33', TIMESTAMP '2026-02-03 11:22:33',
                        TRUE, 'clob-body', X'AABBCC'
                    );
                    INSERT INTO MISSING_ON_TARGET VALUES (10, 'hello');
                    """);
        }
    }

    public static final class ThrowingCopyMgr {
        public long copyIn(String sql, Reader r) throws IOException {
            throw new IOException("simulated-copy-io");
        }
    }

    public interface TestMySqlStmt extends Statement {
        void setLocalInfileInputStream(InputStream in);
    }

    public interface InspectingBulkData {
        Set<Integer> getColumnOrdinals();
        String getColumnName(int column);
        int getColumnType(int column);
        int getPrecision(int column);
        int getScale(int column);
        Object[] getRowData();
        boolean next();
        void unsupportedOp();
    }

    public static final class InspectingBulkOptions {
        public void setBatchSize(int v) {}
        public void setKeepIdentity(boolean v) {}
        public void setKeepNulls(boolean v) {}
        public void setTableLock(boolean v) {}
        public void setCheckConstraints(boolean v) {}
    }

    public static final class InspectingBulkCopy {
        static String lastToString;
        static final List<String> lastColNames = new ArrayList<>();

        public InspectingBulkCopy(Connection ignored) {
            lastColNames.clear();
        }

        public void setDestinationTableName(String name) {}
        public void setBulkCopyOptions(InspectingBulkOptions opts) {}
        public void addColumnMapping(int ord, String name) {}
        public void writeToServer(InspectingBulkData data) {
            lastToString = data.toString();
            for (int ord : data.getColumnOrdinals()) {
                lastColNames.add(data.getColumnName(ord));
                data.getColumnType(ord);
                data.getPrecision(ord);
                data.getScale(ord);
            }
            while (data.next()) {
                data.getRowData();
            }
            try {
                data.unsupportedOp();
            } catch (UnsupportedOperationException expected) {
                // verified default branch
            }
        }
        public void close() {}
    }

    @Test
    void oracleDialectRequestsExplicitIdentityColumnNameInsteadOfRowId(@TempDir Path tempDir) throws Exception {
        String url = freshH2Url("ora_genkeys");
        try (Connection raw = DriverManager.getConnection(url, "sa", "")) {
            try (Statement st = raw.createStatement()) {
                st.execute("CREATE TABLE ORA_TENANTS (TENANT_ID BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY, CODE VARCHAR(32))");
            }
            List<String[]> capturedColumnArrays = new ArrayList<>();
            Connection proxy = (Connection) java.lang.reflect.Proxy.newProxyInstance(
                    Connection.class.getClassLoader(),
                    new Class<?>[]{Connection.class},
                    (p, method, args) -> {
                        if ("prepareStatement".equals(method.getName()) && args != null && args.length == 2
                                && args[1] instanceof String[] cols) {
                            capturedColumnArrays.add(cols);
                            String[] unquoted = Arrays.stream(cols)
                                    .map(c -> c.startsWith("\"") && c.endsWith("\"") ? c.substring(1, c.length() - 1) : c)
                                    .toArray(String[]::new);
                            args = new Object[]{args[0], unquoted};
                        }
                        try {
                            return method.invoke(raw, args);
                        } catch (java.lang.reflect.InvocationTargetException ite) {
                            throw ite.getCause();
                        }
                    });

            TableId tid = TableId.of("ORA_TENANTS");
            TableDef table = new TableDef(tid,
                    List.of(ColumnDef.builder("TENANT_ID", LogicalType.BIGINT).identity(true).nullable(false).build(),
                            ColumnDef.builder("CODE", LogicalType.STRING).nullable(false).build()),
                    List.of("TENANT_ID"), List.of(), List.of(), List.of());
            ProjectConfig cfg = new ProjectConfig();
            cfg.setDialect(DialectType.ORACLE);
            GenerationPlan plan = new DependencyPlanner().plan(
                    new SchemaModel(DialectType.ORACLE, List.of(table)), cfg);

            try (JdbcBatchExporter exporter = new JdbcBatchExporter(
                    proxy, url, cfg, DialectType.ORACLE, plan,
                    JdbcBatchExporter.LoadMode.APPEND, false, tempDir, null, false, List.of(tid))) {
                exporter.onTableStart(table, TableMode.GENERATE);
                exporter.onRow(new GeneratedRow(tid, 0, Map.of("TENANT_ID", 99L, "CODE", "ACME"), null));
                exporter.onTableEnd(table, 1);
            }
            assertThat(capturedColumnArrays).hasSize(1);
            assertThat(capturedColumnArrays.getFirst()).containsExactly("\"TENANT_ID\"");
        }
    }
}
