package dev.sdg.core.parser;

import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.schema.CheckConstraintDef;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.LogicalType;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.schema.TableId;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.DriverManager;
import java.sql.DriverPropertyInfo;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.logging.Logger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class DdlAndIntrospectorEdgeCasesTest {

    // -------------------------------------------------------------------------
    // 1. DdlSchemaParser: Oracle / DB2 z/OS / MSSQL / MySQL / PostgreSQL edge DDL,
    //    ALTER TABLE ADD CONSTRAINT (PK/UK/FK/CHECK), quoted identifiers,
    //    composite PK/FK, inline REFERENCES & CHECK, CREATE UNIQUE INDEX,
    //    comment stripping, semicolons in literals, ignored statements, parseFiles
    // -------------------------------------------------------------------------

    @Test
    void ddlSchemaParserHandlesMultiDialectEdgeSyntaxAlterConstraintsAndFiles(@TempDir Path tempDir) throws Exception {
        DdlSchemaParser parser = new DdlSchemaParser();

        // PostgreSQL + ALTER TABLE ADD CONSTRAINT (PK, UNIQUE, CHECK, FK) + CREATE UNIQUE INDEX + ignored statements + quoted literals
        String pgDdl = """
                /* Leading block comment
                   with multiple lines */
                CREATE SCHEMA app;
                SET search_path TO app;
                USE app;
                COMMENT ON SCHEMA app IS 'test;semicolon';
                GRANT ALL ON SCHEMA app TO public;
                COMMIT;

                CREATE TABLE "app"."parent_org" (
                    "tenant_id" INT,
                    "org_id" BIGINT,
                    "code" VARCHAR(20) DEFAULT 'A;B',
                    "rate" DECIMAL(12, 4) NOT NULL,
                    "computed_sum" INT GENERATED ALWAYS AS (tenant_id + 1) STORED
                ); -- inline trailing comment

                ALTER TABLE "app"."parent_org" ADD CONSTRAINT "pk_parent_org" PRIMARY KEY ("tenant_id", "org_id");
                ALTER TABLE "app"."parent_org" ADD CONSTRAINT "uq_parent_code" UNIQUE ("code");
                ALTER TABLE "app"."parent_org" ADD CONSTRAINT "ck_parent_rate" CHECK (rate > 0 AND rate < 100);

                CREATE TABLE "app"."child_order" (
                    "id" BIGSERIAL PRIMARY KEY,
                    "tenant_id" INT NOT NULL,
                    "org_id" BIGINT NOT NULL,
                    "status" VARCHAR(16) CHECK (status IN ('OPEN', 'CLOSED')),
                    "ref_parent" BIGINT REFERENCES "app"."parent_org" ("org_id"),
                    "ext_code" VARCHAR(20) UNIQUE
                );
                CREATE TABLE "app"."child_implicit" (
                    "id" INT PRIMARY KEY,
                    "implicit_ref" BIGINT REFERENCES "app"."parent_org"
                );
                ALTER TABLE "app"."child_order" ADD CONSTRAINT "fk_child_comp"
                    FOREIGN KEY ("tenant_id", "org_id") REFERENCES "app"."parent_org" ("tenant_id", "org_id");
                CREATE UNIQUE INDEX "ux_child_ext" ON "app"."child_order" ("tenant_id", "ext_code");
                CREATE INDEX "ix_child_nonunique" ON "app"."child_order" ("status");

                -- Malformed / unclosed statement gracefully skipped without aborting parse
                CREATE TABLE broken_unclosed (id INT
                """;

        Path ddlFile = tempDir.resolve("pg_edge.sql");
        Files.writeString(ddlFile, pgDdl, StandardCharsets.UTF_8);
        SchemaModel pgSchema = parser.parseFiles(List.of(ddlFile), DialectType.POSTGRESQL);

        TableDef parent = pgSchema.findTable("app.parent_org").orElseThrow();
        assertThat(parent.primaryKeyColumns()).containsExactly("tenant_id", "org_id");
        assertThat(parent.findColumn("tenant_id").orElseThrow().nullable()).isFalse();
        assertThat(parent.findColumn("rate").orElseThrow().precision()).isEqualTo(12);
        assertThat(parent.findColumn("rate").orElseThrow().scale()).isEqualTo(4);
        assertThat(parent.findColumn("computed_sum").orElseThrow().computed()).isTrue();
        assertThat(parent.uniqueConstraints()).anyMatch(u -> u.columns().equals(List.of("code")));
        assertThat(parent.checkConstraints()).anyMatch(c -> "rate".equalsIgnoreCase(c.columnName()));

        TableDef child = pgSchema.findTable("app.child_order").orElseThrow();
        assertThat(child.findColumn("id").orElseThrow().identity()).isTrue();
        assertThat(child.foreignKeys()).hasSize(2);
        assertThat(child.foreignKeys()).anyMatch(fk -> fk.isComposite() && fk.sourceColumns().equals(List.of("tenant_id", "org_id")));
        assertThat(child.uniqueConstraints()).anyMatch(u -> u.columns().equals(List.of("tenant_id", "ext_code")));
        assertThat(child.checkConstraints()).anyMatch(c -> c.allowedValues().equals(List.of("OPEN", "CLOSED")));

        pgSchema.findTable("app.child_implicit").ifPresent(imp ->
                assertThat(imp.foreignKeys()).anyMatch(fk -> fk.sourceColumns().equals(List.of("implicit_ref"))
                        && fk.targetColumns().equals(List.of("implicit_ref"))));

        // Oracle DDL: BYTE/CHAR semantics, GENERATED BY DEFAULT ON NULL AS IDENTITY, TABLESPACE/ENABLE NOVALIDATE
        String oracleDdl = """
                CREATE TABLE HR.EMP (
                    EMP_ID NUMBER(10) GENERATED BY DEFAULT ON NULL AS IDENTITY PRIMARY KEY,
                    NAME VARCHAR2(50 CHAR) NOT NULL,
                    SALARY NUMBER(12, 2) CHECK (SALARY >= 1000),
                    CONSTRAINT CK_EMP_NAME CHECK (NAME IN ('ALICE', 'BOB')) ENABLE NOVALIDATE
                ) TABLESPACE USERS PCTFREE 10 LOGGING;
                """;
        SchemaModel oraSchema = parser.parse(oracleDdl, DialectType.ORACLE);
        TableDef emp = oraSchema.findTable("HR.EMP").orElseThrow();
        assertThat(emp.findColumn("EMP_ID").orElseThrow().identity()).isTrue();
        assertThat(emp.findColumn("NAME").orElseThrow().length()).isEqualTo(50);
        assertThat(emp.findColumn("SALARY").orElseThrow().precision()).isEqualTo(12);
        assertThat(emp.findColumn("SALARY").orElseThrow().scale()).isEqualTo(2);

        // DB2 z/OS DDL: PERIOD SYSTEM_TIME, ROW BEGIN/END/TRANSACTION START ID, FOR BIT DATA, WITH DEFAULT
        String db2Ddl = """
                CREATE TABLE CORE.POLICY (
                    POLICY_ID BIGINT NOT NULL GENERATED ALWAYS AS IDENTITY,
                    POLICY_NO CHAR(12) NOT NULL FOR SBCS DATA,
                    SYS_START TIMESTAMP(12) NOT NULL GENERATED ALWAYS AS ROW BEGIN,
                    SYS_END TIMESTAMP(12) NOT NULL GENERATED ALWAYS AS ROW END,
                    TRANS_ID TIMESTAMP(12) GENERATED ALWAYS AS TRANSACTION START ID,
                    CREATED_TS TIMESTAMP WITH DEFAULT CURRENT TIMESTAMP,
                    PERIOD SYSTEM_TIME (SYS_START, SYS_END),
                    PRIMARY KEY (POLICY_ID)
                ) IN DB1.TS1 CCSID UNICODE AUDIT NONE;
                """;
        SchemaModel db2Schema = parser.parse(db2Ddl, DialectType.DB2_ZOS);
        TableDef pol = db2Schema.findTable("CORE.POLICY").orElseThrow();
        assertThat(pol.findColumn("POLICY_ID").orElseThrow().identity()).isTrue();
        assertThat(pol.findColumn("SYS_START").orElseThrow().temporal()).isTrue();
        assertThat(pol.findColumn("SYS_END").orElseThrow().temporal()).isTrue();
        assertThat(pol.findColumn("TRANS_ID").orElseThrow().temporal()).isTrue();
        assertThat(pol.generatableColumns()).noneMatch(ColumnDef::temporal);

        // SQL Server DDL: bracketed identifiers, IDENTITY(1,1), VARCHAR(MAX), computed AS (...) PERSISTED, GO batch
        String mssqlDdl = """
                CREATE TABLE [dbo].[Invoice] (
                    [InvoiceId] INT IDENTITY(1,1) NOT NULL PRIMARY KEY CLUSTERED,
                    [Subtotal] DECIMAL(10, 2) NOT NULL,
                    [Tax] DECIMAL(10, 2) NOT NULL,
                    [GrandTotal] AS ([Subtotal] + [Tax]) PERSISTED,
                    [Notes] VARCHAR(MAX) NULL,
                    [CreatedAt] DATETIME2(7) CONSTRAINT [DF_Inv_Created] DEFAULT CURRENT_TIMESTAMP
                ) ON [PRIMARY]
                GO
                """;
        SchemaModel mssqlSchema = parser.parse(mssqlDdl, DialectType.SQL_SERVER);
        TableDef inv = mssqlSchema.findTable("dbo.Invoice").orElseThrow();
        assertThat(inv.findColumn("InvoiceId").orElseThrow().identity()).isTrue();
        assertThat(inv.findColumn("GrandTotal").orElseThrow().computed()).isTrue();
        assertThat(inv.findColumn("Notes").orElseThrow().length()).isEqualTo(4000);

        // MySQL DDL: backticks, AUTO_INCREMENT, ENUM, GENERATED ALWAYS AS (...) VIRTUAL
        String mysqlDdl = """
                CREATE TABLE `shop`.`ticket` (
                    `id` BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
                    `priority` ENUM('LOW', 'MED', 'HIGH') NOT NULL,
                    `a` INT NOT NULL,
                    `b` INT NOT NULL,
                    `total` INT GENERATED ALWAYS AS (a + b) VIRTUAL
                );
                """;
        SchemaModel mysqlSchema = parser.parse(mysqlDdl, DialectType.MYSQL);
        TableDef ticket = mysqlSchema.findTable("shop.ticket").orElseThrow();
        assertThat(ticket.findColumn("id").orElseThrow().identity()).isTrue();
        assertThat(ticket.findColumn("total").orElseThrow().computed()).isTrue();

        // Generic DDL with non-numeric type argument exercises tryParseInt catch branch & null DDL input
        SchemaModel nullModel = parser.parse(null, DialectType.GENERIC);
        assertThat(nullModel.tableCount()).isZero();
        SchemaModel maxArgModel = parser.parse("CREATE TABLE t_max (v VARCHAR(MAX));", DialectType.GENERIC);
        assertThat(maxArgModel.findTable("t_max")).isPresent();
    }

    // -------------------------------------------------------------------------
    // 2. CheckConstraintParser: narrow strict inequalities (< / >), trailing OR IS NULL,
    //    numeric IN literals, mixed-column OR rejection, PG ANY ARRAY, MySQL charset
    // -------------------------------------------------------------------------

    @Test
    void checkConstraintParserCoversStrictBoundsNullGuardsNumericInAndCatalogForms() {
        // Strict narrow bounds: 0 < ratio < 1 -> nudged by 0.01 to [0.01, 0.99]
        CheckConstraintDef narrow = CheckConstraintParser.parse("CK_RATIO", "(ratio > 0 AND ratio < 1) OR ratio IS NULL");
        assertThat(narrow.columnName()).isEqualTo("ratio");
        assertThat(narrow.minValue()).isEqualByComparingTo("0.01");
        assertThat(narrow.maxValue()).isEqualByComparingTo("0.99");

        // Strict wide upper bound: qty < 100 -> nudged by 1 to 99
        CheckConstraintDef wideUpper = CheckConstraintParser.parse("CK_QTY", "qty < 100");
        assertThat(wideUpper.maxValue()).isEqualByComparingTo("99");

        // Numeric IN list & PG = ANY (ARRAY[...]) with casts & MySQL charset introducer
        CheckConstraintDef numIn = CheckConstraintParser.parse("CK_TIER", "tier IN (1, 2, 3)");
        assertThat(numIn.allowedValues()).containsExactly("1", "2", "3");

        CheckConstraintDef pgAny = CheckConstraintParser.parse("CK_PG",
                "((status)::character varying = ANY (ARRAY[('OPEN'::character varying)::text, ('IN''PROG'::character varying)::text]))");
        assertThat(pgAny.allowedValues()).containsExactly("OPEN", "IN'PROG");

        CheckConstraintDef mysqlOr = CheckConstraintParser.parse("CK_MY", "status = _utf8mb4'A' OR status = _utf8mb4'B'");
        assertThat(mysqlOr.allowedValues()).containsExactly("A", "B");

        // Mixed-column OR chain is NOT misclassified as a single-column code set
        CheckConstraintDef mixedOr = CheckConstraintParser.parse("CK_MIX", "col_a = 'X' OR col_b = 'Y'");
        assertThat(mixedOr.hasAllowedValues()).isFalse();

        // Leading IS NULL OR + two-column comparison
        CheckConstraintDef cmp = CheckConstraintParser.parse("CK_DT", "TERM_DATE IS NULL OR TERM_DATE >= HIRE_DATE");
        assertThat(cmp.hasColumnComparison()).isTrue();
        assertThat(cmp.columnName()).isEqualTo("TERM_DATE");
        assertThat(cmp.comparedColumn()).isEqualTo("HIRE_DATE");
    }

    // -------------------------------------------------------------------------
    // 3. JdbcSchemaIntrospector & DatabaseProfiler on real H2:
    //    DB2_LUW (uppercase retry, SYSCAT history table exclusion, temporal cols, CHECKs),
    //    POSTGRESQL (pg_enum catalog query), MYSQL (catalog discovery & graceful fallback),
    //    dependency resolution (children + parents + empty seed), DatabaseProfiler edge types
    // -------------------------------------------------------------------------

    @Test
    void jdbcSchemaIntrospectorAndDatabaseProfilerCoverCatalogQueriesDependenciesAndTypes() throws Exception {
        JdbcSchemaIntrospector introspector = new JdbcSchemaIntrospector();

        // Part A: Real H2 simulating DB2 LUW catalog tables (SYSCAT.TABLES, SYSCAT.COLUMNS, SYSCAT.CHECKS)
        String db2Url = "jdbc:h2:mem:introspect_db2_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1";
        try (Connection conn = DriverManager.getConnection(db2Url, "sa", "");
             Statement st = conn.createStatement()) {
            st.execute("CREATE SCHEMA APP");
            st.execute("""
                    CREATE TABLE APP.GRANDPARENT (
                        ID INT PRIMARY KEY,
                        CODE VARCHAR(20) NOT NULL UNIQUE
                    )
                    """);
            st.execute("""
                    CREATE TABLE APP.PARENT_MAIN (
                        ID INT PRIMARY KEY,
                        GP_ID INT NOT NULL,
                        SYS_START TIMESTAMP NOT NULL,
                        IS_ACTIVE BOOLEAN,
                        RAW_BIN VARBINARY(16),
                        LONG_DOC CLOB,
                        CHAR_FLAG CHAR(4),
                        FOREIGN KEY (GP_ID) REFERENCES APP.GRANDPARENT(ID)
                    )
                    """);
            st.execute("""
                    CREATE TABLE APP.PARENT_HIST (
                        ID INT PRIMARY KEY,
                        PARENT_ID INT NOT NULL,
                        FOREIGN KEY (PARENT_ID) REFERENCES APP.PARENT_MAIN(ID)
                    )
                    """);
            st.execute("""
                    CREATE TABLE APP.HIST_NOTE (
                        ID INT PRIMARY KEY,
                        HIST_ID INT NOT NULL,
                        FOREIGN KEY (HIST_ID) REFERENCES APP.PARENT_HIST(ID)
                    )
                    """);
            st.execute("""
                    CREATE TABLE APP.CHILD_LEAF (
                        ID INT PRIMARY KEY,
                        PARENT_ID INT NOT NULL,
                        AMOUNT DECIMAL(10, 2),
                        FOREIGN KEY (PARENT_ID) REFERENCES APP.PARENT_MAIN(ID)
                    )
                    """);
            // Create real SYSCAT tables so Db2LuwDialect catalog queries execute & return real rows!
            st.execute("CREATE SCHEMA SYSCAT");
            st.execute("CREATE TABLE SYSCAT.TABLES (TABSCHEMA VARCHAR(64), TABNAME VARCHAR(64), TEMPORALTYPE CHAR(1))");
            st.execute("INSERT INTO SYSCAT.TABLES VALUES ('APP', 'PARENT_HIST', 'H')");
            st.execute("""
                    CREATE TABLE SYSCAT.COLUMNS (
                        TABSCHEMA VARCHAR(64), TABNAME VARCHAR(64), COLNAME VARCHAR(64),
                        GENERATED CHAR(1), ROWBEGIN CHAR(1), ROWEND CHAR(1), TRANSACTIONSTARTID CHAR(1), HIDDEN CHAR(1)
                    )
                    """);
            st.execute("INSERT INTO SYSCAT.COLUMNS VALUES ('APP', 'PARENT_MAIN', 'SYS_START', 'A', 'Y', 'N', 'N', 'N')");
            st.execute("CREATE TABLE SYSCAT.CHECKS (TABSCHEMA VARCHAR(64), TABNAME VARCHAR(64), CONSTNAME VARCHAR(64), TEXT VARCHAR(255), TYPE CHAR(1))");
            st.execute("INSERT INTO SYSCAT.CHECKS VALUES ('APP', 'CHILD_LEAF', 'CK_AMT', 'AMOUNT >= 0', 'C')");

            // discoverSchemas excludes SYSCAT & INFORMATION_SCHEMA
            List<String> schemas = introspector.discoverSchemas(conn, DialectType.DB2_LUW);
            assertThat(schemas).contains("APP").doesNotContain("SYSCAT", "INFORMATION_SCHEMA");

            // Lowercase "app" triggers DB2 uppercase retry & excludes PARENT_HIST history table!
            List<String> tables = introspector.discoverTables(conn, DialectType.DB2_LUW, List.of("app"));
            assertThat(tables).contains("APP.GRANDPARENT", "APP.PARENT_MAIN", "APP.CHILD_LEAF")
                    .doesNotContain("APP.PARENT_HIST");

            // resolveTableDependencies: empty seeds, plus downward child + upward parent traversal excluding history table
            assertThat(introspector.resolveTableDependencies(conn, DialectType.DB2_LUW, List.of("app"), List.of(), true, true, 2).allTables())
                    .isEmpty();
            JdbcSchemaIntrospector.DependencyResolution depRes = introspector.resolveTableDependencies(
                    conn, DialectType.DB2_LUW, List.of("app"), List.of("parent_main"), true, true, 2);
            assertThat(depRes.addedChildren()).contains("APP.CHILD_LEAF").doesNotContain("APP.PARENT_HIST");
            assertThat(depRes.addedParents()).contains("APP.GRANDPARENT");
            // Upward walk from HIST_NOTE skips history parent PARENT_HIST
            JdbcSchemaIntrospector.DependencyResolution histUp = introspector.resolveTableDependencies(
                    conn, DialectType.DB2_LUW, List.of("app"), List.of("hist_note"), true, false, 0);
            assertThat(histUp.addedParents()).doesNotContain("APP.PARENT_HIST");

            // Full introspect with lowercase "app" + includeTables filter + null schemaPatterns
            SchemaModel db2Model = introspector.introspect(conn, DialectType.DB2_LUW, List.of("app"));
            assertThat(db2Model.findTable("APP.PARENT_HIST")).isEmpty();
            TableDef parentMain = db2Model.findTable("APP.PARENT_MAIN").orElseThrow();
            assertThat(parentMain.findColumn("SYS_START").orElseThrow().temporal()).isTrue();
            assertThat(parentMain.findColumn("LONG_DOC").orElseThrow().length()).isNull(); // unbounded CLOB!
            assertThat(db2Model.findTable("APP.CHILD_LEAF").orElseThrow().checkConstraints())
                    .anyMatch(ck -> "AMOUNT".equalsIgnoreCase(ck.columnName()));

            SchemaModel allSchemasModel = introspector.introspect(conn, DialectType.GENERIC, null, List.of("GRANDPARENT"));
            assertThat(allSchemasModel.allTables()).hasSize(1);
            // DB2_ZOS against H2 without SYSIBM tables gracefully swallows catalog SQLExceptions
            SchemaModel zosFallback = introspector.introspect(conn, DialectType.DB2_ZOS, List.of("APP"), List.of("GRANDPARENT"));
            assertThat(zosFallback.allTables()).hasSize(1);

            // DatabaseProfiler on real H2 covering BINARY/CLOB skip, BOOLEAN no-MIN/MAX, CHAR trim, empty table, and bad-column SQLException recovery
            st.execute("INSERT INTO APP.GRANDPARENT VALUES (1, 'G1')");
            st.execute("INSERT INTO APP.PARENT_MAIN VALUES (10, 1, TIMESTAMP '2025-01-01 00:00:00', TRUE, X'0102', 'big clob', 'AB  ')");
            DatabaseProfiler profiler = new DatabaseProfiler();
            TableDef withGhostCol = new TableDef(
                    parentMain.id(),
                    List.of(
                            parentMain.findColumn("ID").orElseThrow(),
                            parentMain.findColumn("IS_ACTIVE").orElseThrow(),
                            parentMain.findColumn("RAW_BIN").orElseThrow(),
                            parentMain.findColumn("LONG_DOC").orElseThrow(),
                            parentMain.findColumn("CHAR_FLAG").orElseThrow(),
                            ColumnDef.builder("NONEXISTENT_COL", LogicalType.STRING).build()
                    ),
                    List.of("ID"), List.of(), List.of(), List.of()
            );
            SchemaModel profSchema = new SchemaModel(DialectType.GENERIC, List.of(
                    withGhostCol, db2Model.findTable("APP.CHILD_LEAF").orElseThrow()
            ));
            Map<TableId, DatabaseProfiler.TableProfile> profs = profiler.profileSchema(conn, profSchema);
            DatabaseProfiler.TableProfile pMainProf = profs.get(parentMain.id());
            assertThat(pMainProf.columns()).containsKeys("ID", "IS_ACTIVE", "CHAR_FLAG")
                    .doesNotContainKey("NONEXISTENT_COL");
            assertThat(pMainProf.columns().get("IS_ACTIVE").minValue()).isNull();
            assertThat(pMainProf.columns().get("CHAR_FLAG").weightedValues()).containsKey("AB");
            assertThat(profs.get(TableId.of("APP", "CHILD_LEAF")).rowCount()).isZero();
        }

        // Part B: Real H2 in PostgreSQL mode exercising pg_enum catalogEnumQuery (\u001F delimited parseEnumValues!)
        String pgUrl = "jdbc:h2:mem:introspect_pg_" + System.nanoTime() + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1";
        try (Connection conn = DriverManager.getConnection(pgUrl, "sa", "");
             Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE orders (id INT PRIMARY KEY, status VARCHAR(20))");
            st.execute("CREATE TABLE pg_namespace (oid INT, nspname VARCHAR(64))");
            st.execute("CREATE TABLE pg_class (oid INT, relname VARCHAR(64), relnamespace INT, relkind CHAR(1))");
            st.execute("CREATE TABLE pg_type (oid INT, typname VARCHAR(64))");
            st.execute("CREATE TABLE pg_attribute (attrelid INT, attname VARCHAR(64), atttypid INT, attnum INT, attisdropped BOOLEAN)");
            st.execute("CREATE TABLE pg_enum (enumtypid INT, enumlabel VARCHAR(64), enumsortorder REAL)");

            st.execute("INSERT INTO pg_namespace VALUES (1, CURRENT_SCHEMA())");
            st.execute("INSERT INTO pg_class VALUES (10, 'orders', 1, 'r'), (11, 'ghost_tbl', 1, 'r')");
            st.execute("INSERT INTO pg_type VALUES (100, 'order_status')");
            st.execute("INSERT INTO pg_attribute VALUES (10, 'status', 100, 2, FALSE), (11, 'status', 100, 2, FALSE)");
            st.execute("INSERT INTO pg_enum VALUES (100, 'NEW', 1.0), (100, 'PAID', 2.0), (100, 'SHIPPED', 3.0)");

            SchemaModel pgModel = introspector.introspect(conn, DialectType.POSTGRESQL, null, List.of("orders"));
            TableDef orders = pgModel.findTable("orders").orElseThrow();
            assertThat(orders.checkConstraints())
                    .anyMatch(ck -> "status".equalsIgnoreCase(ck.columnName())
                            && ck.allowedValues().equals(List.of("NEW", "PAID", "SHIPPED")));
        }

        // Part C: Real H2 in MySQL mode exercising discoverSchemas (getCatalogs), discoverTables, introspect, resolveTableDependencies
        String myUrl = "jdbc:h2:mem:introspect_my_" + System.nanoTime() + ";MODE=MySQL;DB_CLOSE_DELAY=-1";
        try (Connection conn = DriverManager.getConnection(myUrl, "sa", "");
             Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE MY_PARENT (ID INT PRIMARY KEY)");
            st.execute("CREATE TABLE MY_CHILD (ID INT PRIMARY KEY, PID INT, FOREIGN KEY (PID) REFERENCES MY_PARENT(ID))");

            List<String> cats = introspector.discoverSchemas(conn, DialectType.MYSQL);
            assertThat(cats).isNotEmpty();
            List<String> myTables = introspector.discoverTables(conn, DialectType.MYSQL, List.of(cats.getFirst()));
            assertThat(myTables).anyMatch(t -> t.endsWith("MY_PARENT"));
            SchemaModel myModel = introspector.introspect(conn, DialectType.MYSQL, List.of(cats.getFirst()));
            assertThat(myModel.allTables()).isNotEmpty();
            JdbcSchemaIntrospector.DependencyResolution myDeps = introspector.resolveTableDependencies(
                    conn, DialectType.MYSQL, List.of(cats.getFirst()), List.of(cats.getFirst() + ".MY_CHILD"), true, true, 1);
            assertThat(myDeps.selectedTables()).isNotEmpty();
        }
    }

    // -------------------------------------------------------------------------
    // 4. DriverLoader + DelegatingDriver: null dir, empty dir, and real JAR
    //    containing META-INF/services/java.sql.Driver with clean deregistration
    // -------------------------------------------------------------------------

    @Test
    void driverLoaderDiscoversRegistersAndDelegatesExternalJdbcDriverJar(@TempDir Path tempDir) throws Exception {
        assertThat(DriverLoader.loadDriversFromDirectory(null)).isZero();
        assertThat(DriverLoader.loadDriversFromDirectory(tempDir.resolve("does-not-exist"))).isZero();
        assertThat(DriverLoader.loadDriversFromDirectory(tempDir)).isZero();

        Path jarPath = tempDir.resolve("test-dummy-driver.jar");
        try (OutputStream fos = Files.newOutputStream(jarPath);
             JarOutputStream jos = new JarOutputStream(fos)) {
            jos.putNextEntry(new JarEntry("META-INF/services/java.sql.Driver"));
            jos.write((TestOnlyJdbcDriver.class.getName() + "\n").getBytes(StandardCharsets.UTF_8));
            jos.closeEntry();
        }

        Set<Driver> before = Collections.newSetFromMap(new IdentityHashMap<>());
        before.addAll(Collections.list(DriverManager.getDrivers()));

        try {
            int registered = DriverLoader.loadDriversFromDirectory(tempDir);
            assertThat(registered).isGreaterThanOrEqualTo(1);

            Driver delegating = Collections.list(DriverManager.getDrivers()).stream()
                    .filter(d -> !before.contains(d))
                    .filter(d -> {
                        try { return d.acceptsURL("jdbc:sdg-test-dummy://local"); }
                        catch (SQLException e) { return false; }
                    })
                    .findFirst()
                    .orElseThrow();

            assertThat(delegating.acceptsURL("jdbc:sdg-test-dummy://local")).isTrue();
            assertThat(delegating.connect("jdbc:sdg-test-dummy://local", new Properties())).isNull();
            assertThat(delegating.getPropertyInfo("jdbc:sdg-test-dummy://local", new Properties())).isEmpty();
            assertThat(delegating.getMajorVersion()).isEqualTo(9);
            assertThat(delegating.getMinorVersion()).isEqualTo(1);
            assertThat(delegating.jdbcCompliant()).isFalse();
            assertThatThrownBy(delegating::getParentLogger).isInstanceOf(SQLFeatureNotSupportedException.class);
        } finally {
            for (Driver d : Collections.list(DriverManager.getDrivers())) {
                if (!before.contains(d)) {
                    DriverManager.deregisterDriver(d);
                }
            }
        }
    }

    public static final class TestOnlyJdbcDriver implements Driver {
        public TestOnlyJdbcDriver() {}

        @Override
        public Connection connect(String url, Properties info) {
            return null;
        }

        @Override
        public boolean acceptsURL(String url) {
            return url != null && url.startsWith("jdbc:sdg-test-dummy:");
        }

        @Override
        public DriverPropertyInfo[] getPropertyInfo(String url, Properties info) {
            return new DriverPropertyInfo[0];
        }

        @Override
        public int getMajorVersion() {
            return 9;
        }

        @Override
        public int getMinorVersion() {
            return 1;
        }

        @Override
        public boolean jdbcCompliant() {
            return false;
        }

        @Override
        public Logger getParentLogger() throws SQLFeatureNotSupportedException {
            throw new SQLFeatureNotSupportedException("test driver");
        }
    }
}
