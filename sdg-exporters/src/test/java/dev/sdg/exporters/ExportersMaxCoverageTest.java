package dev.sdg.exporters;

import dev.sdg.core.config.FpeColumnConfig;
import dev.sdg.core.config.MaskingConfig;
import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.SubsetConfig;
import dev.sdg.core.config.TableConfig;
import dev.sdg.core.config.TableMode;
import dev.sdg.core.dialect.DialectRegistry;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.generator.DataMasker;
import dev.sdg.core.generator.GeneratedRow;
import dev.sdg.core.generator.RowSink;
import dev.sdg.core.parser.DdlSchemaParser;
import dev.sdg.core.planner.CompositeKey;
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
import java.io.StringWriter;
import java.io.UncheckedIOException;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.sql.Time;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ExportersMaxCoverageTest {

    private static String freshH2Url(String prefix) {
        return "jdbc:h2:mem:" + prefix + "_" + UUID.randomUUID().toString().replace("-", "") + ";DB_CLOSE_DELAY=-1";
    }

    private static int queryCount(Connection conn, String sql) throws Exception {
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            rs.next();
            return rs.getInt(1);
        }
    }

    // -------------------------------------------------------------------------
    // 1. JdbcBatchExporter: CLEAN_AND_LOAD, self-refs, all types, nulls, chunks,
    //    composite PKs, deferred cyclic FKs, polymorphic FKs, identity remaps, errors
    // -------------------------------------------------------------------------

    @Test
    void jdbcBatchExporterCleanAndLoadSelfRefsAllSqlTypesNullsChunksDeferredAndManifest(@TempDir Path tempDir) throws Exception {
        String url = freshH2Url("jdbc_full");
        String ddl = """
                CREATE TABLE GRID (
                    A INT NOT NULL,
                    B INT NOT NULL,
                    P_A INT,
                    P_B INT,
                    NOTE VARCHAR(40),
                    PRIMARY KEY (A, B),
                    FOREIGN KEY (P_A, P_B) REFERENCES GRID (A, B)
                );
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
                );
                CREATE TABLE SKIPPED_T (ID INT PRIMARY KEY, VAL VARCHAR(20));
                CREATE TABLE EXISTING_T (ID INT PRIMARY KEY, VAL VARCHAR(20));
                """;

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
        TableDef skippedTable = new TableDef(TableId.of("SKIPPED_T"),
                List.of(ColumnDef.builder("ID", LogicalType.INTEGER).nullable(false).build(),
                        ColumnDef.builder("VAL", LogicalType.STRING).nullable(true).build()),
                List.of("ID"), List.of(), List.of(), List.of());
        TableDef existingTable = new TableDef(TableId.of("EXISTING_T"),
                List.of(ColumnDef.builder("ID", LogicalType.INTEGER).nullable(false).build(),
                        ColumnDef.builder("VAL", LogicalType.STRING).nullable(true).build()),
                List.of("ID"), List.of(), List.of(), List.of());

        SchemaModel schema = new SchemaModel(DialectType.GENERIC, List.of(gridTable, allTypesTable, skippedTable, existingTable));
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
                st.execute(ddl);
                // Pre-populate rows including self-referencing chain in GRID and rows in SKIP/EXISTING tables
                st.execute("INSERT INTO GRID VALUES (1, 1, NULL, NULL, 'old-root')");
                st.execute("INSERT INTO GRID VALUES (1, 2, 1, 1, 'old-child')");
                st.execute("INSERT INTO SKIPPED_T VALUES (99, 'keep-skip')");
                st.execute("INSERT INTO EXISTING_T VALUES (88, 'keep-existing')");
            }

            Path manifestPath;
            try (JdbcBatchExporter exporter = new JdbcBatchExporter(
                    conn, url, cfg, DialectType.GENERIC, plan,
                    JdbcBatchExporter.LoadMode.CLEAN_AND_LOAD, false, tempDir, null, false,
                    List.of(gridId, allTypesId, skippedTable.id(), existingTable.id())
            )) {
                assertThat(exporter.runId()).startsWith("run-");
                manifestPath = exporter.manifestPath();
                assertThat(manifestPath).isNotNull();

                // Verify CLEAN_AND_LOAD broke self-ref FK and cleaned GRID, but preserved SKIP & EXISTING_DB
                assertThat(queryCount(conn, "SELECT COUNT(*) FROM GRID")).isZero();
                assertThat(queryCount(conn, "SELECT COUNT(*) FROM SKIPPED_T")).isEqualTo(1);
                assertThat(queryCount(conn, "SELECT COUNT(*) FROM EXISTING_T")).isEqualTo(1);

                // setBulkLoadOptions(null) falls back safely
                exporter.setBulkLoadOptions(null);

                // SKIP & EXISTING_DB modes ignored safely
                exporter.onTableStart(skippedTable, TableMode.SKIP);
                exporter.onRow(new GeneratedRow(skippedTable.id(), 0, Map.of("ID", 1, "VAL", "x"), null));
                exporter.onTableEnd(skippedTable, 0);

                exporter.onTableStart(existingTable, TableMode.EXISTING_DB);
                exporter.onRow(new GeneratedRow(existingTable.id(), 0, Map.of("ID", 1, "VAL", "x"), null));
                exporter.onTableEnd(existingTable, 0);

                // Insert 3 rows into GRID (odd count with rollback chunk=2 hits remainder flush in JdbcRunRollback)
                exporter.onTableStart(gridTable, TableMode.GENERATE);
                Map<String, Object> g1 = new LinkedHashMap<>();
                g1.put("A", 10);
                g1.put("B", 20);
                g1.put("P_A", null);
                g1.put("P_B", null);
                g1.put("NOTE", "root");
                Map<String, Object> g2 = new LinkedHashMap<>();
                g2.put("A", 10);
                g2.put("B", 21);
                g2.put("P_A", null);
                g2.put("P_B", null);
                g2.put("NOTE", "child");
                Map<String, Object> g3 = new LinkedHashMap<>();
                g3.put("A", 10);
                g3.put("B", 22);
                g3.put("P_A", 10);
                g3.put("P_B", 21);
                g3.put("NOTE", "grandchild");
                exporter.onRow(new GeneratedRow(gridId, 0, g1, null));
                exporter.onRow(new GeneratedRow(gridId, 1, g2, null));
                exporter.onRow(new GeneratedRow(gridId, 2, g3, null));
                exporter.onTableEnd(gridTable, 3);

                // Deferred update guard branches
                exporter.onDeferredUpdate(TableId.of("UNKNOWN"), Map.of("ID", 1), Map.of("X", 2));
                exporter.onDeferredUpdate(gridId, Map.of(), Map.of("P_A", 10));
                exporter.onDeferredUpdate(gridId, Map.of("A", 10), Map.of());

                // Real multi-column SET + composite WHERE deferred update
                Map<String, Object> pkMap = new LinkedHashMap<>();
                pkMap.put("A", 10);
                pkMap.put("B", 21);
                Map<String, Object> fkMap = new LinkedHashMap<>();
                fkMap.put("P_A", 10);
                fkMap.put("P_B", 20);
                exporter.onDeferredUpdate(gridId, pkMap, fkMap);

                // Insert 3 rows into ALL_TYPES (chunkCommitSize=2 -> 1 mid-table flush + 1 onTableEnd flush)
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
                // Third row has NULLs for every LogicalType to exercise jdbcSqlType(ColumnDef) switch
                Map<String, Object> nullVals = new LinkedHashMap<>();
                nullVals.put("PK_A", 3);
                nullVals.put("PK_B", 30);
                for (ColumnDef c : allTypeCols) {
                    if (!c.name().startsWith("PK_")) nullVals.put(c.name(), null);
                }
                exporter.onRow(new GeneratedRow(allTypesId, 2, nullVals, null));
                exporter.onTableEnd(allTypesTable, 3);

                assertThat(exporter.bulkLoadReport().totalRows()).isEqualTo(6L);
            }

            assertThat(queryCount(conn, "SELECT COUNT(*) FROM GRID WHERE P_A = 10 AND P_B = 20")).isEqualTo(1);
            assertThat(queryCount(conn, "SELECT COUNT(*) FROM ALL_TYPES")).isEqualTo(3);

            // Rollback manifest surgically removes all 6 inserted rows (including composite PKs + self-ref GRID)
            JdbcRunRollback.RollbackResult rb = new JdbcRunRollback().rollback(conn, manifestPath, 2);
            assertThat(rb.totalDeleted()).isEqualTo(6L);
            assertThat(queryCount(conn, "SELECT COUNT(*) FROM GRID")).isZero();
            assertThat(queryCount(conn, "SELECT COUNT(*) FROM ALL_TYPES")).isZero();
        }
    }

    @Test
    void jdbcBatchExporterIdentityRemapPolymorphicFkPostgresTypesAndErrorPaths(@TempDir Path tempDir) throws Exception {
        String url = freshH2Url("jdbc_remap");
        try (Connection conn = DriverManager.getConnection(url, "sa", "")) {
            try (Statement st = conn.createStatement()) {
                st.execute("CREATE TABLE PARENTS_INT (ID INT GENERATED BY DEFAULT AS IDENTITY (START WITH 100) PRIMARY KEY, NAME VARCHAR(40))");
                st.execute("CREATE TABLE PARENTS_DEC (ID BIGINT GENERATED BY DEFAULT AS IDENTITY (START WITH 200) PRIMARY KEY, NAME VARCHAR(40))");
                st.execute("CREATE TABLE POLY_NOTES (ID INT PRIMARY KEY, OWNER_TYPE VARCHAR(20), OWNER_ID INT)");
                st.execute("CREATE TABLE CYCLE_NODE (ID INT GENERATED BY DEFAULT AS IDENTITY (START WITH 300) PRIMARY KEY, NEXT_ID INT REFERENCES CYCLE_NODE(ID))");
                st.execute("CREATE TABLE PG_ENUM_T (ID INT PRIMARY KEY, U_COL VARCHAR(64), J_COL VARCHAR(64), E_COL VARCHAR(64), V_COL VARCHAR(40), T_COL VARCHAR(40))");
                st.execute("CREATE TABLE DB2_ID_T (ID INT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY, LABEL VARCHAR(40))");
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
            TableDef cyc = new TableDef(cycId,
                    List.of(ColumnDef.builder("ID", LogicalType.INTEGER).identity(true).nullable(false).build(),
                            ColumnDef.builder("NEXT_ID", LogicalType.INTEGER).nullable(true).build()),
                    List.of("ID"), List.of(),
                    List.of(new ForeignKeyDef("FK_CYC_SELF", cycId, List.of("NEXT_ID"), cycId, List.of("ID"), false)),
                    List.of());

            ProjectConfig cfg = new ProjectConfig();
            cfg.setChunkCommitSize(1);
            TableConfig polyCfg = new TableConfig();
            TableConfig.PolymorphicForeignKeyConfig pfk = new TableConfig.PolymorphicForeignKeyConfig();
            pfk.setDiscriminatorColumn("OWNER_TYPE");
            pfk.setTargetColumn("OWNER_ID");
            pfk.getTargets().put("PARENT_INT", new TableConfig.PolymorphicTarget("PARENTS_INT", "ID"));
            polyCfg.getPolymorphicForeignKeys().add(pfk);
            cfg.getTables().put("POLY_NOTES", polyCfg);

            SchemaModel schema = new SchemaModel(DialectType.GENERIC, List.of(pInt, pDec, poly, cyc));
            GenerationPlan plan = new DependencyPlanner().plan(schema, cfg);

            // 1. Identity key capture (INT + DECIMAL), polymorphic FK remap, deferred FK remap, null manifestDir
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

                // Polymorphic FK remapping: synthetic OWNER_ID=1 remaps to DB-generated 100
                exporter.onTableStart(poly, TableMode.GENERATE);
                exporter.onRow(new GeneratedRow(polyId, 0, Map.of("ID", 10, "OWNER_TYPE", "PARENT_INT", "OWNER_ID", 1), null));
                Map<String, Object> nullDisc = new LinkedHashMap<>();
                nullDisc.put("ID", 11);
                nullDisc.put("OWNER_TYPE", null);
                nullDisc.put("OWNER_ID", 99);
                exporter.onRow(new GeneratedRow(polyId, 1, nullDisc, null));
                exporter.onRow(new GeneratedRow(polyId, 2, Map.of("ID", 12, "OWNER_TYPE", "UNKNOWN_TYPE", "OWNER_ID", 99), null));
                exporter.onTableEnd(poly, 3);

                // Cycle table with DB-assigned identity PKs -> deferred update remaps BOTH pk & fk values!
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

                // Deferred update uses synthetic IDs 1 & 2, which remap to DB-generated 300 & 301
                exporter.onDeferredUpdate(cycId, Map.of("ID", 1), Map.of("NEXT_ID", 2));
                // Deferred update with null value also handled
                Map<String, Object> nullFk = new LinkedHashMap<>();
                nullFk.put("NEXT_ID", null);
                exporter.onDeferredUpdate(cycId, Map.of("ID", 2), nullFk);

                // Trigger hasActiveParentRemap=true with BulkLoadMode.AUTO on child table
                exporter.setBulkLoadOptions(BulkLoadOptions.defaults());
                exporter.onTableStart(cyc, TableMode.GENERATE);
                exporter.onTableEnd(cyc, 0);

                // Error path: invalid deferred update SQL -> IllegalStateException + rollbackQuietly
                assertThatThrownBy(() -> exporter.onDeferredUpdate(cycId, Map.of("NO_SUCH_COL", 1), Map.of("NEXT_ID", 2)))
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessageContaining("Failed deferred FK update");

                // Error path: FK violation on identity-table insert -> IllegalStateException + rollbackQuietly
                exporter.setBulkLoadOptions(BulkLoadOptions.jdbcBatch());
                exporter.onTableStart(cyc, TableMode.GENERATE);
                assertThatThrownBy(() -> exporter.onRow(
                        new GeneratedRow(cycId, 99, Map.of("ID", 99, "NEXT_ID", 999_999), null)))
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessageContaining("Failed inserting row");
                exporter.onTableEnd(cyc, 0);

                // Error path: prepare INSERT on nonexistent table
                TableDef missing = new TableDef(TableId.of("DOES_NOT_EXIST"),
                        List.of(ColumnDef.builder("ID", LogicalType.INTEGER).nullable(false).build()),
                        List.of("ID"), List.of(), List.of(), List.of());
                assertThatThrownBy(() -> exporter.onTableStart(missing, TableMode.GENERATE))
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessageContaining("Failed preparing INSERT");

                // Error path: NATIVE_ONLY on GENERIC dialect
                exporter.setBulkLoadOptions(BulkLoadOptions.of(BulkLoadMode.NATIVE_ONLY, 500, false, false));
                assertThatThrownBy(() -> exporter.onTableStart(poly, TableMode.GENERATE))
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessageContaining("NATIVE_ONLY");
            }

            assertThat(queryCount(conn, "SELECT COUNT(*) FROM POLY_NOTES WHERE ID = 10 AND OWNER_ID = 100")).isEqualTo(1);
            assertThat(queryCount(conn, "SELECT COUNT(*) FROM CYCLE_NODE WHERE ID = 300 AND NEXT_ID = 301")).isEqualTo(1);

            // 2. PostgreSQL dialect Types.OTHER binding (UUID, JSON, custom ENUM) + tuned JDBC URL detection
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

            // 3. DB2_LUW with preserveSourceIds=true exercises ALTER COLUMN SET GENERATED BY DEFAULT (catches H2 SQLException)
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

    // -------------------------------------------------------------------------
    // 2. RelationalSubsetResolver: PERCENT, ROW_COUNT, WHERE_ONLY, empty anchor,
    //    caps/truncation, fullCopy->parent, composite/permuted/unique FKs,
    //    self-ref root ordering & cycle detection, no-PK tables, errors
    // -------------------------------------------------------------------------

    @Test
    void relationalSubsetResolverCoversAllModesCompositePermutedUniqueSelfRefCycleAndCaps() throws Exception {
        String url = freshH2Url("subset_max");
        String ddl = """
                CREATE TABLE REGIONS (
                    CODE VARCHAR(10) PRIMARY KEY,
                    NAME VARCHAR(40) NOT NULL
                );
                CREATE TABLE LOOKUP_SITES (
                    ID INT PRIMARY KEY,
                    REGION_CODE VARCHAR(10) NOT NULL REFERENCES REGIONS(CODE)
                );
                CREATE TABLE TENANT_ENTITIES (
                    TENANT_ID INT NOT NULL,
                    ENTITY_DATE DATE NOT NULL,
                    UPDATED_AT TIMESTAMP NOT NULL,
                    EXT_CODE VARCHAR(20) NOT NULL UNIQUE,
                    PRIMARY KEY (TENANT_ID, ENTITY_DATE),
                    UNIQUE (ENTITY_DATE, TENANT_ID)
                );
                CREATE TABLE PERMUTED_CHILDREN (
                    ID INT PRIMARY KEY,
                    E_DATE DATE NOT NULL,
                    T_ID INT NOT NULL,
                    FOREIGN KEY (E_DATE, T_ID) REFERENCES TENANT_ENTITIES(ENTITY_DATE, TENANT_ID)
                );
                CREATE TABLE UNIQUE_REF_CHILDREN (
                    ID INT PRIMARY KEY,
                    EXT_CODE VARCHAR(20) NOT NULL REFERENCES TENANT_ENTITIES(EXT_CODE)
                );
                CREATE TABLE GRAND_CHILDREN (
                    ID INT PRIMARY KEY,
                    CHILD_ID INT NOT NULL REFERENCES PERMUTED_CHILDREN(ID)
                );
                CREATE TABLE NO_PK_TAGS (
                    CHILD_ID INT NOT NULL REFERENCES PERMUTED_CHILDREN(ID),
                    TAG VARCHAR(20)
                );
                CREATE TABLE ORG_NODES (
                    ID INT PRIMARY KEY,
                    PARENT_ID INT REFERENCES ORG_NODES(ID),
                    LABEL VARCHAR(30)
                );
                CREATE TABLE NO_PK_STANDALONE (
                    X INT,
                    Y VARCHAR(20)
                );
                """;

        SchemaModel baseSchema = new DdlSchemaParser().parse(ddl, DialectType.GENERIC);
        ProjectConfig cfg = new ProjectConfig();

        try (Connection conn = DriverManager.getConnection(url, "sa", "")) {
            try (Statement st = conn.createStatement()) {
                st.execute(ddl);
                st.execute("INSERT INTO REGIONS VALUES ('NA', 'North America'), ('EU', 'Europe'), ('AP', 'Asia')");
                st.execute("INSERT INTO LOOKUP_SITES VALUES (1, 'NA'), (2, 'EU')");

                for (int i = 1; i <= 6; i++) {
                    st.execute("INSERT INTO TENANT_ENTITIES VALUES (" + i + ", DATE '2026-01-0" + i
                            + "', TIMESTAMP '2026-01-0" + i + " 12:00:00', 'EXT-" + i + "')");
                    st.execute("INSERT INTO PERMUTED_CHILDREN VALUES (" + (i * 10 + 1) + ", DATE '2026-01-0" + i + "', " + i + ")");
                    st.execute("INSERT INTO PERMUTED_CHILDREN VALUES (" + (i * 10 + 2) + ", DATE '2026-01-0" + i + "', " + i + ")");
                    st.execute("INSERT INTO UNIQUE_REF_CHILDREN VALUES (" + i + ", 'EXT-" + i + "')");
                    st.execute("INSERT INTO GRAND_CHILDREN VALUES (" + (i * 100 + 1) + ", " + (i * 10 + 1) + ")");
                    st.execute("INSERT INTO NO_PK_TAGS VALUES (" + (i * 10 + 1) + ", 'tag-" + i + "')");
                }

                // Self-referencing acyclic chain 1 -> 2 -> 3 and cycle 10 <-> 11
                st.execute("INSERT INTO ORG_NODES VALUES (1, NULL, 'ceo')");
                st.execute("INSERT INTO ORG_NODES VALUES (2, 1, 'vp')");
                st.execute("INSERT INTO ORG_NODES VALUES (3, 2, 'mgr')");
                st.execute("INSERT INTO ORG_NODES VALUES (10, NULL, 'cycA')");
                st.execute("INSERT INTO ORG_NODES VALUES (11, 10, 'cycB')");
                st.execute("UPDATE ORG_NODES SET PARENT_ID = 11 WHERE ID = 10");
            }

            RelationalSubsetResolver resolver = new RelationalSubsetResolver();

            // 1. PERCENT mode + maxAnchorRows cap + fullCopy referencing non-fullCopy parent +
            //    permuted composite FK + non-PK unique FK + maxChildrenPerParent + maxDownwardDepth + no-PK table + toEstimate()
            SubsetConfig s1 = new SubsetConfig();
            s1.setEnabled(true);
            s1.setAnchorTable("TENANT_ENTITIES");
            s1.setMode(SubsetConfig.SampleMode.PERCENT);
            s1.setPercent(100.0);
            s1.setMaxAnchorRows(3);
            s1.setMaxChildrenPerParent(1);
            s1.setMaxDownwardDepth(2);
            s1.setMaxRowsPerTable(50);
            s1.setFullCopyTables(List.of("LOOKUP_SITES"));
            s1.setExcludedTables(List.of("NO_PK_STANDALONE"));
            s1.setSeed(77L);

            RelationalSubsetResolver.ResolvedSubset res1 = resolver.resolve(
                    conn, DialectType.GENERIC, baseSchema, cfg, s1, null, 42L);
            assertThat(res1.selectedRowCounts().get("TENANT_ENTITIES")).isEqualTo(3L);
            assertThat(res1.truncatedTables()).contains("TENANT_ENTITIES");
            assertThat(res1.selectedRowCounts().get("PERMUTED_CHILDREN")).isEqualTo(3L); // capped at 1 per parent
            assertThat(res1.selectedRowCounts().get("UNIQUE_REF_CHILDREN")).isEqualTo(3L);
            assertThat(res1.selectedRowCounts().get("REGIONS")).isEqualTo(2L); // pulled upward from fullCopy LOOKUP_SITES
            assertThat(res1.noPkTables()).contains(TableId.of("NO_PK_TAGS"));
            assertThat(res1.selectedRowCounts().get("NO_PK_TAGS")).isEqualTo(-1L);

            RelationalSubsetResolver.SubsetEstimate est1 = res1.toEstimate();
            assertThat(est1.anchorTable()).isEqualTo("TENANT_ENTITIES");
            assertThat(est1.mode()).isEqualTo(SubsetConfig.SampleMode.PERCENT);
            assertThat(est1.truncatedTables()).contains("TENANT_ENTITIES");
            assertThat(est1.warnings()).anyMatch(w -> w.contains("maxRowsPerTable"));

            // 2. ROW_COUNT mode with tight maxRowsPerTable hitting both downward and upward parent truncation
            SubsetConfig s2 = new SubsetConfig();
            s2.setEnabled(true);
            s2.setAnchorTable("UNIQUE_REF_CHILDREN");
            s2.setMode(SubsetConfig.SampleMode.ROW_COUNT);
            s2.setRowCount(4);
            s2.setMaxRowsPerTable(2); // caps upward parent TENANT_ENTITIES at 2 -> zeroOrphan=false
            RelationalSubsetResolver.ResolvedSubset res2 = resolver.resolve(
                    conn, DialectType.GENERIC, baseSchema, cfg, s2, null, 42L);
            assertThat(res2.selectedRowCounts().get("UNIQUE_REF_CHILDREN")).isEqualTo(4L);
            assertThat(res2.selectedRowCounts().get("TENANT_ENTITIES")).isEqualTo(2L);
            assertThat(res2.zeroOrphanGuaranteed()).isFalse();
            assertThat(res2.truncatedTables()).contains("TENANT_ENTITIES");

            // 3. Downward truncation on PERMUTED_CHILDREN via maxRowsPerTable
            SubsetConfig s2b = new SubsetConfig();
            s2b.setEnabled(true);
            s2b.setAnchorTable("TENANT_ENTITIES");
            s2b.setMode(SubsetConfig.SampleMode.ROW_COUNT);
            s2b.setRowCount(5);
            s2b.setMaxRowsPerTable(2);
            RelationalSubsetResolver.ResolvedSubset res2b = resolver.resolve(
                    conn, DialectType.GENERIC, baseSchema, cfg, s2b, null, 42L);
            assertThat(res2b.truncatedTables()).contains("PERMUTED_CHILDREN");

            // 4. Empty anchor warning WITH whereClause + maxDownwardDepth=0 guard
            SubsetConfig s3 = new SubsetConfig();
            s3.setEnabled(true);
            s3.setAnchorTable("TENANT_ENTITIES");
            s3.setMode(SubsetConfig.SampleMode.WHERE_ONLY);
            s3.setWhereClause("TENANT_ID = 99999");
            RelationalSubsetResolver.ResolvedSubset res3 = resolver.resolve(
                    conn, DialectType.GENERIC, baseSchema, cfg, s3, null, 42L);
            assertThat(res3.warnings()).anyMatch(w -> w.contains("matched 0 rows") && w.contains("WHERE"));

            SubsetConfig sDepth0 = new SubsetConfig();
            sDepth0.setEnabled(true);
            sDepth0.setAnchorTable("TENANT_ENTITIES");
            sDepth0.setMode(SubsetConfig.SampleMode.ROW_COUNT);
            sDepth0.setRowCount(1);
            sDepth0.setMaxDownwardDepth(0);
            RelationalSubsetResolver.ResolvedSubset resDepth0 = resolver.resolve(
                    conn, DialectType.GENERIC, baseSchema, cfg, sDepth0, null, 42L);
            assertThat(resDepth0.selectedRowCounts().get("TENANT_ENTITIES")).isEqualTo(1L);

            // 5. Self-referencing upward ancestors + root-first ordering + data cycle warning
            SubsetConfig s4 = new SubsetConfig();
            s4.setEnabled(true);
            s4.setAnchorTable("ORG_NODES");
            s4.setMode(SubsetConfig.SampleMode.WHERE_ONLY);
            s4.setWhereClause("ID IN (3, 10)");
            s4.setIncludeSelfRefAncestors(true);
            RelationalSubsetResolver.ResolvedSubset res4 = resolver.resolve(
                    conn, DialectType.GENERIC, baseSchema, cfg, s4, null, 42L);
            List<Object> orderedIds = res4.selectedKeys().get(TableId.of("ORG_NODES")).stream()
                    .map(k -> k.rawValues().getFirst())
                    .toList();
            assertThat(orderedIds).containsExactlyInAnyOrder(1, 2, 3, 10, 11);
            assertThat(orderedIds.indexOf(1)).isLessThan(orderedIds.indexOf(2));
            assertThat(orderedIds.indexOf(2)).isLessThan(orderedIds.indexOf(3));
            assertThat(res4.warnings()).anyMatch(w -> w.contains("Self-referencing data cycle detected"));

            // 6. LocalDateTime key binding via forEachKeyBatch + null/empty early return + resolveColumnDefs error
            TableDef teTable = baseSchema.findTable("TENANT_ENTITIES").orElseThrow();
            List<ColumnDef> tsCol = RelationalSubsetResolver.resolveColumnDefs(teTable, List.of("UPDATED_AT"));
            List<Object> matched = new ArrayList<>();
            RelationalSubsetResolver.forEachKeyBatch(
                    conn, DialectRegistry.get(DialectType.GENERIC), teTable, tsCol,
                    List.of(CompositeKey.of(List.of(LocalDateTime.of(2026, 1, 1, 12, 0, 0)))),
                    "SELECT \"TENANT_ID\" FROM \"TENANT_ENTITIES\"", null,
                    rs -> matched.add(rs.getInt(1)));
            assertThat(matched).containsExactly(1);
            // Empty keys early return
            RelationalSubsetResolver.forEachKeyBatch(
                    conn, DialectRegistry.get(DialectType.GENERIC), teTable, tsCol,
                    List.of(), "SELECT \"TENANT_ID\" FROM \"TENANT_ENTITIES\"", null, rs -> {});
            assertThatThrownBy(() -> RelationalSubsetResolver.resolveColumnDefs(teTable, List.of("MISSING_COL")))
                    .isInstanceOf(IllegalArgumentException.class);

            // 7. DataSource filter excluding unrelated datasource + anchor without PK error
            SchemaModel multiDs = SchemaModel.merge(DialectType.GENERIC, Map.of(
                    "ds1", baseSchema,
                    "ds2", new SchemaModel(DialectType.GENERIC, List.of(
                            new TableDef(TableId.of("OTHER_TBL"),
                                    List.of(ColumnDef.builder("ID", LogicalType.INTEGER).nullable(false).build()),
                                    List.of("ID"), List.of(), List.of(), List.of())))
            ));
            SubsetConfig sDs = new SubsetConfig();
            sDs.setEnabled(true);
            sDs.setAnchorTable("ds1::REGIONS");
            sDs.setMode(SubsetConfig.SampleMode.ROW_COUNT);
            sDs.setRowCount(1);
            RelationalSubsetResolver.ResolvedSubset resDs = resolver.resolve(
                    conn, null, multiDs, cfg, sDs, "ds1", 42L);
            assertThat(resDs.selectedRowCounts()).containsKey("ds1::REGIONS");

            SubsetConfig noPkAnchor = new SubsetConfig();
            noPkAnchor.setEnabled(true);
            noPkAnchor.setAnchorTable("NO_PK_STANDALONE");
            assertThatThrownBy(() -> resolver.resolve(conn, DialectType.GENERIC, baseSchema, cfg, noPkAnchor, null, 42L))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("PRIMARY KEY");
        }
    }

    // -------------------------------------------------------------------------
    // 3. SqlScriptExporter: all 7 dialects, singleFile & per-table, identity clauses,
    //    deferred updates, literals, commit intervals, inMemory, SKIP/EXISTING_DB
    // -------------------------------------------------------------------------

    @Test
    void sqlScriptExporterCoversAllSevenDialectsPerTableDeferredUpdatesAndLiterals(@TempDir Path tempDir) throws Exception {
        List<ColumnDef> cols = List.of(
                ColumnDef.builder("id", LogicalType.BIGINT).identity(true).nullable(false).build(),
                ColumnDef.builder("name", LogicalType.STRING).nullable(true).build(),
                ColumnDef.builder("active", LogicalType.BOOLEAN).nullable(true).build(),
                ColumnDef.builder("amount", LogicalType.DECIMAL).nullable(true).build(),
                ColumnDef.builder("ratio", LogicalType.DOUBLE).nullable(true).build(),
                ColumnDef.builder("dt", LogicalType.DATE).nullable(true).build(),
                ColumnDef.builder("tm", LogicalType.TIME).nullable(true).build(),
                ColumnDef.builder("ts", LogicalType.TIMESTAMP).nullable(true).build(),
                ColumnDef.builder("parent_id", LogicalType.BIGINT).nullable(true).build(),
                ColumnDef.builder("alt_id", LogicalType.INTEGER).nullable(true).build()
        );

        Map<String, Object> row1 = new LinkedHashMap<>();
        row1.put("id", 1L);
        row1.put("name", "O'Reilly");
        row1.put("active", Boolean.TRUE);
        row1.put("amount", new BigDecimal("49.95"));
        row1.put("ratio", 0.75d);
        row1.put("dt", LocalDate.of(2026, 6, 15));
        row1.put("tm", LocalTime.of(8, 30, 0));
        row1.put("ts", LocalDateTime.of(2026, 6, 15, 8, 30, 0));
        row1.put("parent_id", null);
        row1.put("alt_id", 10);

        Map<String, Object> row2 = new LinkedHashMap<>();
        row2.put("id", 2L);
        row2.put("name", "Plain");
        row2.put("active", Boolean.FALSE);
        row2.put("amount", null);
        row2.put("ratio", 1.25d);
        row2.put("dt", null);
        row2.put("tm", null);
        row2.put("ts", null);
        row2.put("parent_id", 1L);
        row2.put("alt_id", 20);

        Map<String, Object> row3 = new LinkedHashMap<>();
        row3.put("id", 3L);
        row3.put("name", "Third");
        row3.put("active", Boolean.TRUE);
        row3.put("amount", new BigDecimal("10.00"));
        row3.put("ratio", 2.0d);
        row3.put("dt", LocalDate.of(2026, 6, 16));
        row3.put("tm", LocalTime.of(9, 0, 0));
        row3.put("ts", LocalDateTime.of(2026, 6, 16, 9, 0, 0));
        row3.put("parent_id", 2L);
        row3.put("alt_id", 30);

        // A. Single-file mode across ALL 7 dialects with commitInterval=2 (hits mid-table + end-of-table commits)
        for (DialectType dt : DialectType.values()) {
            Path dir = tempDir.resolve("single_" + dt.name().toLowerCase(Locale.ROOT));
            TableId tid = TableId.of("app", "orders");
            TableDef tbl = new TableDef(tid, cols, List.of("id", "alt_id"), List.of(), List.of(), List.of());

            try (SqlScriptExporter exp = new SqlScriptExporter(dir, dt, true, 2)) {
                // onRow & onTableEnd before onTableStart are safe no-ops
                exp.onRow(new GeneratedRow(tid, 0, row1, null));
                exp.onTableEnd(tbl, 0);

                // SKIP & EXISTING_DB modes are skipped cleanly
                exp.onTableStart(tbl, TableMode.SKIP);
                exp.onTableStart(tbl, TableMode.EXISTING_DB);

                exp.onTableStart(tbl, TableMode.GENERATE);
                exp.onRow(new GeneratedRow(tid, 0, row1, null));
                exp.onRow(new GeneratedRow(tid, 1, row2, null));
                exp.onRow(new GeneratedRow(tid, 2, row3, null));
                exp.onTableEnd(tbl, 3);

                // Deferred update guard paths + real multi-column SET & composite WHERE
                exp.onDeferredUpdate(TableId.of("missing"), Map.of("id", 1L), Map.of("parent_id", 2L));
                exp.onDeferredUpdate(tid, Map.of(), Map.of("parent_id", 2L));
                exp.onDeferredUpdate(tid, Map.of("id", 1L), Map.of());

                Map<String, Object> pk = new LinkedHashMap<>();
                pk.put("id", 1L);
                pk.put("alt_id", 10);
                Map<String, Object> fk = new LinkedHashMap<>();
                fk.put("parent_id", 3L);
                fk.put("name", "Updated'Name");
                exp.onDeferredUpdate(tid, pk, fk);
            }

            String sql = Files.readString(dir.resolve("seed.sql"), StandardCharsets.UTF_8);
            assertThat(sql).contains("'O''Reilly'").contains("NULL").contains("UPDATE ").contains(" AND ");
            if (dt == DialectType.POSTGRESQL) {
                assertThat(sql).contains("OVERRIDING SYSTEM VALUE");
            } else if (dt == DialectType.SQL_SERVER) {
                assertThat(sql).contains("SET IDENTITY_INSERT ").contains("BEGIN TRANSACTION;").contains("COMMIT TRANSACTION;");
            } else if (dt == DialectType.DB2_LUW || dt == DialectType.DB2_ZOS) {
                assertThat(sql).contains("SET GENERATED BY DEFAULT;").contains("RESTART WITH 4;");
            }
        }

        // B. Per-table mode (singleFile=false) with BOTH data-source-qualified and unqualified tables + deferred_updates.sql
        Path perTableDir = tempDir.resolve("per_table");
        TableId dsTid = TableId.of("billing-ds", "core", "invoices");
        TableId plainTid = TableId.of("core", "audit");
        TableDef dsTbl = new TableDef(dsTid, cols, List.of("id"), List.of(), List.of(), List.of());
        TableDef plainTbl = new TableDef(plainTid, cols, List.of("id"), List.of(), List.of(), List.of());

        try (SqlScriptExporter exp = new SqlScriptExporter(
                perTableDir, DialectType.GENERIC, Map.of("billing-ds", DialectType.MYSQL), false, 0)) {
            exp.onTableStart(dsTbl, TableMode.GENERATE);
            exp.onRow(new GeneratedRow(dsTid, 0, row1, null));
            exp.onTableEnd(dsTbl, 1);

            exp.onTableStart(plainTbl, TableMode.GENERATE);
            exp.onRow(new GeneratedRow(plainTid, 0, row2, null));
            // Leave plainTbl open to exercise close() -> closeNonPooledWriter()
            exp.onDeferredUpdate(dsTid, Map.of("id", 1L), Map.of("parent_id", 2L));
        }

        assertThat(perTableDir.resolve("billing-ds").resolve("core.invoices.sql")).exists();
        assertThat(perTableDir.resolve("core.audit.sql")).exists();
        assertThat(Files.readString(perTableDir.resolve("deferred_updates.sql"), StandardCharsets.UTF_8))
                .contains("UPDATE `core`.`invoices` SET `parent_id` = 2 WHERE `id` = 1;");

        // C. In-memory mode with null defaultDialect and null dataSourceDialects
        Map<String, StringWriter> mem = new LinkedHashMap<>();
        try (SqlScriptExporter exp = SqlScriptExporter.inMemory(null, null, 0, mem)) {
            exp.onTableStart(plainTbl, TableMode.GENERATE);
            exp.onRow(new GeneratedRow(plainTid, 0, row1, null));
            exp.onTableEnd(plainTbl, 1);
        }
        assertThat(mem).containsKey("seed.sql");
        assertThat(mem.get("seed.sql").toString()).contains("INSERT INTO");
    }

    // -------------------------------------------------------------------------
    // 4. CsvExporter, JsonExporter/NDJSON, CompositeRowSink, ExportFormat
    // -------------------------------------------------------------------------

    @Test
    void csvJsonNdjsonCompositeSinkAndExportFormatEdgePaths(@TempDir Path tempDir) throws Exception {
        // ExportFormat enum coverage
        assertThat(ExportFormat.values()).containsExactly(
                ExportFormat.JDBC, ExportFormat.SQL, ExportFormat.CSV,
                ExportFormat.JSON, ExportFormat.NDJSON, ExportFormat.PARQUET
        );
        assertThat(ExportFormat.valueOf("PARQUET")).isEqualTo(ExportFormat.PARQUET);

        TableId tid = TableId.of("sales", "metrics");
        TableDef table = new TableDef(tid,
                List.of(
                        ColumnDef.builder("id", LogicalType.INTEGER).nullable(false).build(),
                        ColumnDef.builder("big", LogicalType.BIGINT).nullable(true).build(),
                        ColumnDef.builder("dec", LogicalType.DECIMAL).nullable(true).build(),
                        ColumnDef.builder("dbl", LogicalType.DOUBLE).nullable(true).build(),
                        ColumnDef.builder("flag", LogicalType.BOOLEAN).nullable(true).build(),
                        ColumnDef.builder("note", LogicalType.STRING).nullable(true).build()
                ),
                List.of("id"), List.of(), List.of(), List.of());

        Map<String, Object> rowMap = new LinkedHashMap<>();
        rowMap.put("id", 1);
        rowMap.put("big", 9999999999L);
        rowMap.put("dec", new BigDecimal("12.34"));
        rowMap.put("dbl", 3.5d);
        rowMap.put("flag", Boolean.TRUE);
        rowMap.put("note", "quoted,\"val\"");

        Map<String, Object> nullMap = new LinkedHashMap<>();
        nullMap.put("id", 2);
        nullMap.put("big", null);
        nullMap.put("dec", null);
        nullMap.put("dbl", null);
        nullMap.put("flag", null);
        nullMap.put("note", null);

        // CsvExporter: headerless pipe-delimited + SKIP/EXISTING_DB + onRow before start + inMemory with dataSource
        Path csvDir = tempDir.resolve("csv");
        try (CsvExporter csv = new CsvExporter(csvDir, '|', false)) {
            csv.onRow(new GeneratedRow(tid, 0, rowMap, null));
            csv.onTableStart(table, TableMode.SKIP);
            csv.onTableStart(table, TableMode.EXISTING_DB);
            csv.onTableStart(table, TableMode.GENERATE);
            csv.onRow(new GeneratedRow(tid, 0, rowMap, null));
            csv.onRow(new GeneratedRow(tid, 1, nullMap, null));
            csv.onTableEnd(table, 2);
        }
        String csvOut = Files.readString(csvDir.resolve("sales.metrics.csv"), StandardCharsets.UTF_8);
        assertThat(csvOut).doesNotContain("id|big|dec").contains("1|9999999999|12.34|3.5|true|");

        Map<String, StringWriter> csvMem = new LinkedHashMap<>();
        TableDef dsCsvTable = new TableDef(TableId.of("dsA", "sales", "metrics"),
                table.columns(), table.primaryKeyColumns(), List.of(), List.of(), List.of());
        try (CsvExporter csv = CsvExporter.inMemory(csvMem)) {
            csv.onTableStart(dsCsvTable, TableMode.GENERATE);
            csv.onRow(new GeneratedRow(dsCsvTable.id(), 0, rowMap, null));
            csv.onTableEnd(dsCsvTable, 1);
        }
        assertThat(csvMem).containsKey("dsA/sales.metrics.csv");

        // CsvExporter & JsonExporter IO error when datasource dir path is a regular file
        Path blockedDir = tempDir.resolve("blocked");
        Files.createDirectories(blockedDir);
        Files.writeString(blockedDir.resolve("file_ds"), "not-a-dir");
        TableDef blockedTbl = new TableDef(TableId.of("file_ds", "s", "t"),
                table.columns(), List.of("id"), List.of(), List.of(), List.of());
        try (CsvExporter csv = new CsvExporter(blockedDir)) {
            assertThatThrownBy(() -> csv.onTableStart(blockedTbl, TableMode.GENERATE))
                    .isInstanceOf(UncheckedIOException.class);
        }
        try (JsonExporter json = new JsonExporter(blockedDir, false)) {
            assertThatThrownBy(() -> json.onTableStart(blockedTbl, TableMode.GENERATE))
                    .isInstanceOf(UncheckedIOException.class);
        }

        // JsonExporter (JSON array + NDJSON) with Double, Boolean, BigDecimal, Long, Integer, String, null, SKIP/EXISTING_DB
        Path jsonDir = tempDir.resolve("json");
        for (boolean ndjson : new boolean[]{false, true}) {
            try (JsonExporter je = new JsonExporter(jsonDir, ndjson)) {
                je.onRow(new GeneratedRow(tid, 0, rowMap, null));
                je.onTableStart(table, TableMode.SKIP);
                je.onTableStart(table, TableMode.EXISTING_DB);
                je.onTableStart(table, TableMode.GENERATE);
                je.onRow(new GeneratedRow(tid, 0, rowMap, null));
                je.onRow(new GeneratedRow(tid, 1, nullMap, null));
                je.onTableEnd(table, 2);
            }
        }
        assertThat(Files.readString(jsonDir.resolve("sales.metrics.json"), StandardCharsets.UTF_8))
                .contains("\"dbl\":3.5").contains("\"flag\":true").contains("\"note\":null");
        assertThat(Files.readString(jsonDir.resolve("sales.metrics.ndjson"), StandardCharsets.UTF_8).lines().count())
                .isEqualTo(2);

        // CompositeRowSink: onDeferredUpdate forwarding + suppressed exceptions on close()
        RowSink.InMemory memSink = new RowSink.InMemory();
        class FailingCloseSink implements RowSink, AutoCloseable {
            final String msg;
            FailingCloseSink(String msg) { this.msg = msg; }
            @Override public void onRow(GeneratedRow row) {}
            @Override public void close() throws Exception { throw new IOException(msg); }
        }
        CompositeRowSink composite = new CompositeRowSink(List.of(
                memSink, new FailingCloseSink("err-1"), new FailingCloseSink("err-2")
        ));
        composite.onTableStart(table, TableMode.GENERATE);
        composite.onRow(new GeneratedRow(tid, 0, rowMap, null));
        composite.onDeferredUpdate(tid, Map.of("id", 1), Map.of("note", "updated"));
        composite.onTableEnd(table, 1);
        assertThat(memSink.deferredUpdates()).hasSize(1);
        assertThatThrownBy(composite::close)
                .isInstanceOf(IOException.class)
                .hasMessage("err-1")
                .satisfies(ex -> assertThat(ex.getSuppressed()).hasSize(1));
    }

    // -------------------------------------------------------------------------
    // 5. BulkLoadOptions, BulkLoadReport, BulkLoadStrategy, BulkLoadScriptGenerator,
    //    and bulk writer formatting/edge coverage
    // -------------------------------------------------------------------------

    @Test
    void bulkLoadOptionsReportStrategyScriptsAndWriterEdgePaths(@TempDir Path tempDir) throws Exception {
        // BulkLoadOptions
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

        // BulkLoadReport
        BulkLoadReport emptyReport = BulkLoadReport.fromEntries(null, List.of(), -5L);
        assertThat(emptyReport.requestedMode()).isEqualTo(BulkLoadMode.AUTO);
        assertThat(emptyReport.totalRows()).isZero();
        BulkLoadReport merged = BulkLoadReport.merge(BulkLoadMode.AUTO, java.util.Arrays.asList(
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

        // BulkLoadStrategy across all dialects and guard branches
        TableDef plainTbl = new TableDef(TableId.of("app", "t"),
                List.of(ColumnDef.builder("id", LogicalType.INTEGER).nullable(false).build(),
                        ColumnDef.builder("dt", LogicalType.DATE).nullable(true).build(),
                        ColumnDef.builder("ts", LogicalType.TIMESTAMP).nullable(true).build(),
                        ColumnDef.builder("clob_c", LogicalType.CLOB).nullable(true).build()),
                List.of("id"), List.of(), List.of(), List.of());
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

            // BulkLoadScriptGenerator: explicitTablesOrNull, empty tables, GENERIC, ORACLE with DATE/TIMESTAMP/CLOB, multi-bucket
            Path bulkDir = tempDir.resolve("bulk");
            Path csvDir = tempDir.resolve("csv_in");
            Files.createDirectories(csvDir);
            SchemaModel emptySchema = new SchemaModel(DialectType.GENERIC, List.of());
            GenerationPlan emptyPlan = new DependencyPlanner().plan(emptySchema, new ProjectConfig());
            assertThat(BulkLoadScriptGenerator.writeScripts(bulkDir, csvDir, emptyPlan, DialectType.GENERIC, null, null))
                    .isEmpty();

            List<Path> genScripts = BulkLoadScriptGenerator.writeScripts(
                    bulkDir, csvDir, emptyPlan, DialectType.GENERIC, Map.of(), List.of(plainTbl));
            assertThat(genScripts).hasSize(1);
            assertThat(Files.readString(genScripts.getFirst(), StandardCharsets.UTF_8)).contains("app.t");

            TableDef dsOracle = new TableDef(TableId.of("ora-ds", "hr", "emp"),
                    plainTbl.columns(), List.of("id"), List.of(), List.of(), List.of());
            TableDef dsDb2 = new TableDef(TableId.of("db2-ds", "core", "acct"),
                    plainTbl.columns(), List.of("id"), List.of(), List.of(), List.of());
            List<Path> multiScripts = BulkLoadScriptGenerator.writeScripts(
                    tempDir.resolve("bulk_multi"), csvDir, emptyPlan, null,
                    Map.of("ora-ds", DialectType.ORACLE, "db2-ds", DialectType.DB2_ZOS),
                    List.of(dsOracle, dsDb2));
            assertThat(multiScripts).anyMatch(p -> p.getFileName().toString().endsWith(".ctl"));
            Path ctl = multiScripts.stream().filter(p -> p.getFileName().toString().endsWith(".ctl")).findFirst().orElseThrow();
            assertThat(Files.readString(ctl, StandardCharsets.UTF_8))
                    .contains("DATE \"YYYY-MM-DD\"")
                    .contains("TIMESTAMP")
                    .contains("CHAR(100000)");

            // PostgresCopyBulkWriter, MySqlLoadDataBulkWriter, SqlServerBulkCopyWriter edge helpers & SKIP/error paths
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

            // SqlServerBulkCopyWriter static converters for ALL LogicalTypes + LocalTime
            assertThat(SqlServerBulkCopyWriter.convertForBulkCopy(LocalTime.of(7, 8, 9))).isEqualTo(Time.valueOf(LocalTime.of(7, 8, 9)));
            for (LogicalType lt : LogicalType.values()) {
                ColumnDef withMeta = ColumnDef.builder("c", lt).precision(10).scale(2).length(50).build();
                ColumnDef noMeta = ColumnDef.builder("c2", lt).build();
                assertThat(SqlServerBulkCopyWriter.jdbcType(withMeta)).isNotZero();
                assertThat(SqlServerBulkCopyWriter.columnPrecision(withMeta)).isGreaterThanOrEqualTo(0);
                assertThat(SqlServerBulkCopyWriter.columnPrecision(noMeta)).isGreaterThanOrEqualTo(0);
            }

            // BulkTableWriter.releaseResources default method + SKIP/EXISTING_DB + error in flushBuffer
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

            // MySqlLoadDataBulkWriter: SKIP/EXISTING_DB + loaderName + failure in flushBuffer
            Connection failingMySqlConn = (Connection) Proxy.newProxyInstance(
                    Connection.class.getClassLoader(),
                    new Class<?>[]{Connection.class},
                    (p, m, a) -> switch (m.getName()) {
                        case "createStatement" -> throw new java.sql.SQLException("boom-mysql");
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

            // SqlServerBulkCopyWriter: SKIP + proxy getColumnName/getPrecision/getScale/toString/unsupported + error path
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

    // -------------------------------------------------------------------------
    // 6. CopyMaskSqlSupport, CopyMaskPreflightInspector, JdbcExistingKeyProvider
    // -------------------------------------------------------------------------

    @Test
    void copyMaskSqlSupportPreflightInspectorAndExistingKeyProviderEdgePaths() throws Exception {
        String srcUrl = freshH2Url("cm_src");
        String tgtUrl = freshH2Url("cm_tgt");

        try (Connection src = DriverManager.getConnection(srcUrl, "sa", "");
             Connection tgt = DriverManager.getConnection(tgtUrl, "sa", "")) {
            try (Statement st = src.createStatement(); Statement tst = tgt.createStatement()) {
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
                // Target DB has ITEMS missing EXTRA_COL, and does NOT have MISSING_ON_TARGET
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
                        );
                        """);
            }

            TableId itemsId = TableId.of("ITEMS");
            List<ColumnDef> itemCols = List.of(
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
            );
            TableDef itemsTable = new TableDef(itemsId, itemCols, List.of("ID"), List.of(), List.of(), List.of());
            TableDef missingTargetTable = new TableDef(TableId.of("MISSING_ON_TARGET"),
                    List.of(ColumnDef.builder("ID", LogicalType.INTEGER).nullable(false).build(),
                            ColumnDef.builder("VAL", LogicalType.STRING).nullable(true).build()),
                    List.of("ID"), List.of(), List.of(), List.of());

            // CopyMaskSqlSupport helpers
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

            // Case-insensitive row value lookup in satisfiesCopiedParents
            ForeignKeyDef fk = new ForeignKeyDef("FK_TEST", itemsId, List.of("ID"), itemsId, List.of("ID"), false);
            assertThat(CopyMaskSqlSupport.satisfiesCopiedParents(
                    Map.of("id", 1), List.of(fk), Map.of(itemsId, Map.of("ID", Set.of(1L))))).isTrue();
            assertThat(CopyMaskSqlSupport.satisfiesCopiedParents(
                    Map.of("other", 1), List.of(fk), Map.of(itemsId, Map.of("ID", Set.of(1L))))).isTrue();

            // CopyMaskPreflightInspector with subset, FPE, PII leak detection, DISABLE_TARGET_FKS, missing col & missing table
            SchemaModel schema = new SchemaModel(DialectType.GENERIC, List.of(itemsTable, missingTargetTable));
            SubsetConfig subsetCfg = new SubsetConfig();
            subsetCfg.setEnabled(true);
            subsetCfg.setAnchorTable("ITEMS");
            subsetCfg.setMode(SubsetConfig.SampleMode.ROW_COUNT);
            subsetCfg.setRowCount(1);
            RelationalSubsetResolver.ResolvedSubset resolved = new RelationalSubsetResolver()
                    .resolve(src, DialectType.GENERIC, schema, new ProjectConfig(), subsetCfg, null, 42L);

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
            // SECRET was literally 'REDACTED' and CONSTANT returns 'REDACTED' -> PII leak detected!
            assertThat(preview.zeroPiiLeakVerified()).isFalse();
            assertThat(preview.tables()).hasSize(2);
            assertThat(preview.tables().get(0).targetTableExists()).isTrue();
            assertThat(preview.tables().get(0).targetWarnings()).anyMatch(w -> w.contains("EXTRA_COL"));
            assertThat(preview.tables().get(1).targetTableExists()).isFalse();
            assertThat(preview.tables().get(1).targetWarnings()).anyMatch(w -> w.contains("MISSING_ON_TARGET"));

            // JdbcExistingKeyProvider: null requiredColumns (defaults to PK), multi-column, empty PK, and SQLException
            JdbcExistingKeyProvider keyProvider = new JdbcExistingKeyProvider(src, DialectType.GENERIC);
            assertThat(keyProvider.loadExistingKeys(itemsTable, null)).hasSize(1);
            assertThat(keyProvider.loadExistingKeys(itemsTable, Set.of("ID", "SECRET"))).hasSize(1);
            TableDef noPkTable = new TableDef(TableId.of("ITEMS"), itemCols, List.of(), List.of(), List.of(), List.of());
            assertThat(keyProvider.loadExistingKeys(noPkTable, null)).isEmpty();
            TableDef badTable = new TableDef(TableId.of("NO_SUCH_TBL"),
                    List.of(ColumnDef.builder("ID", LogicalType.INTEGER).nullable(false).build()),
                    List.of("ID"), List.of(), List.of(), List.of());
            assertThatThrownBy(() -> keyProvider.loadExistingKeys(badTable, null))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("Failed loading EXISTING_DB keys");
        }
    }
}
