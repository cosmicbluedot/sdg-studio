package dev.sdg.core.parser;

import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.LogicalType;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.schema.TableId;
import dev.sdg.core.schema.UniqueConstraintDef;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class JdbcSchemaIntrospectorExpandedTest {

    private final JdbcSchemaIntrospector introspector = new JdbcSchemaIntrospector();

    private static String uniqueH2Url(String prefix) {
        return "jdbc:h2:mem:" + prefix + "_" + UUID.randomUUID().toString().replace("-", "") + ";DB_CLOSE_DELAY=-1";
    }

    @Test
    void introspectsMultiSchemaRichTypesConstraintsIdentityComputedAndFilters() throws Exception {
        try (Connection conn = DriverManager.getConnection(uniqueH2Url("intro_full"), "sa", "");
             Statement st = conn.createStatement()) {

            st.execute("CREATE SCHEMA CORE");
            st.execute("CREATE SCHEMA BILLING");
            st.execute("CREATE SCHEMA ANALYTICS");

            st.execute("""
                    CREATE TABLE CORE.TYPE_CATALOG (
                        ID BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                        INT_COL INT NOT NULL,
                        SMALL_COL SMALLINT DEFAULT 7,
                        AMOUNT DECIMAL(12, 2) NOT NULL,
                        RATIO DOUBLE PRECISION,
                        NAME VARCHAR(120) NOT NULL,
                        CODE CHAR(3) NOT NULL UNIQUE,
                        ACTIVE BOOLEAN NOT NULL DEFAULT TRUE,
                        BIRTH_DATE DATE,
                        START_TIME TIME,
                        CREATED_AT TIMESTAMP NOT NULL,
                        EXT_UUID UUID,
                        BIN_KEY BINARY(16),
                        NOTES CLOB,
                        PAYLOAD BLOB,
                        DOUBLED_AMOUNT DECIMAL(12, 2) GENERATED ALWAYS AS (AMOUNT * 2)
                    )
                    """);
            st.execute("CREATE UNIQUE INDEX UQ_TYPE_NAME_DATE ON CORE.TYPE_CATALOG (NAME, BIRTH_DATE)");
            st.execute("CREATE INDEX IDX_TYPE_CREATED ON CORE.TYPE_CATALOG (CREATED_AT)");

            st.execute("""
                    CREATE TABLE CORE.TENANT_USER (
                        TENANT_ID VARCHAR(4) NOT NULL,
                        USER_ID INT NOT NULL,
                        MGR_TENANT_ID VARCHAR(4),
                        MGR_USER_ID INT,
                        EMAIL VARCHAR(100) NOT NULL UNIQUE,
                        PRIMARY KEY (TENANT_ID, USER_ID),
                        CONSTRAINT FK_USER_MGR FOREIGN KEY (MGR_TENANT_ID, MGR_USER_ID)
                            REFERENCES CORE.TENANT_USER (TENANT_ID, USER_ID)
                    )
                    """);

            st.execute("""
                    CREATE TABLE BILLING.PAYMENT_METHOD (
                        METHOD_CODE VARCHAR(12) PRIMARY KEY,
                        LABEL VARCHAR(40) NOT NULL
                    )
                    """);

            st.execute("""
                    CREATE TABLE BILLING.INVOICE (
                        INV_ID BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                        TENANT_ID VARCHAR(4) NOT NULL,
                        USER_ID INT NOT NULL,
                        STATUS VARCHAR(12) NOT NULL CHECK (STATUS IN ('DRAFT', 'OPEN', 'PAID')),
                        TOTAL DECIMAL(10, 2) NOT NULL CHECK (TOTAL BETWEEN 0 AND 100000),
                        CONSTRAINT FK_INV_USER FOREIGN KEY (TENANT_ID, USER_ID)
                            REFERENCES CORE.TENANT_USER (TENANT_ID, USER_ID)
                    )
                    """);

            st.execute("""
                    CREATE TABLE BILLING.INVOICE_LINE (
                        INV_ID BIGINT NOT NULL REFERENCES BILLING.INVOICE (INV_ID),
                        LINE_NO INT NOT NULL,
                        SKU VARCHAR(30) NOT NULL,
                        PRIMARY KEY (INV_ID, LINE_NO)
                    )
                    """);

            st.execute("""
                    CREATE TABLE BILLING.PAYMENT (
                        PAYMENT_ID BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                        INV_ID BIGINT NOT NULL REFERENCES BILLING.INVOICE (INV_ID),
                        METHOD_CODE VARCHAR(12) NOT NULL REFERENCES BILLING.PAYMENT_METHOD (METHOD_CODE)
                    )
                    """);

            st.execute("""
                    CREATE TABLE ANALYTICS.EVENT_LOG (
                        EVENT_NAME VARCHAR(40) NOT NULL,
                        CREATED_AT TIMESTAMP
                    )
                    """);

            // 1. discoverSchemas (standard + MySQL catalog path)
            List<String> schemas = introspector.discoverSchemas(conn, DialectType.GENERIC);
            assertThat(schemas).contains("CORE", "BILLING", "ANALYTICS")
                    .doesNotContain("INFORMATION_SCHEMA");
            List<String> mysqlCatalogs = introspector.discoverSchemas(conn, DialectType.MYSQL);
            assertThat(mysqlCatalogs).isNotEmpty();

            // 2. discoverTables with schema filters, null/empty filter, and uppercase retry (DB2_LUW)
            List<String> coreAndBilling = introspector.discoverTables(conn, DialectType.GENERIC, List.of("CORE", "BILLING"));
            assertThat(coreAndBilling).contains(
                    "CORE.TYPE_CATALOG", "CORE.TENANT_USER",
                    "BILLING.INVOICE", "BILLING.INVOICE_LINE", "BILLING.PAYMENT", "BILLING.PAYMENT_METHOD"
            ).doesNotContain("ANALYTICS.EVENT_LOG");

            List<String> allTables = introspector.discoverTables(conn, DialectType.GENERIC, null);
            assertThat(allTables).contains("CORE.TYPE_CATALOG", "BILLING.INVOICE", "ANALYTICS.EVENT_LOG");

            List<String> upperRetryTables = introspector.discoverTables(conn, DialectType.DB2_LUW, List.of("core"));
            assertThat(upperRetryTables).containsExactlyInAnyOrder("CORE.TENANT_USER", "CORE.TYPE_CATALOG");

            // 3. Full multi-schema introspection with POSTGRESQL dialect so INFORMATION_SCHEMA CHECK constraints load
            SchemaModel full = introspector.introspect(conn, DialectType.POSTGRESQL, List.of("CORE", "BILLING", "ANALYTICS"));
            assertThat(full.tableCount()).isEqualTo(7);

            TableDef catalog = full.requireTable(TableId.of("CORE", "TYPE_CATALOG"));
            assertThat(catalog.primaryKeyColumns()).containsExactly("ID");
            assertColumn(catalog, "ID", LogicalType.BIGINT, false, true, false);
            assertColumn(catalog, "INT_COL", LogicalType.INTEGER, false, false, false);
            assertColumn(catalog, "SMALL_COL", LogicalType.INTEGER, true, false, false);
            assertThat(catalog.findColumn("SMALL_COL").orElseThrow().defaultExpression()).isNotBlank();
            assertColumn(catalog, "AMOUNT", LogicalType.DECIMAL, false, false, false);
            assertThat(catalog.findColumn("AMOUNT").orElseThrow().precision()).isEqualTo(12);
            assertThat(catalog.findColumn("AMOUNT").orElseThrow().scale()).isEqualTo(2);
            assertColumn(catalog, "RATIO", LogicalType.DOUBLE, true, false, false);
            assertColumn(catalog, "NAME", LogicalType.STRING, false, false, false);
            assertThat(catalog.findColumn("NAME").orElseThrow().length()).isEqualTo(120);
            assertColumn(catalog, "CODE", LogicalType.CHAR, false, false, false);
            assertThat(catalog.findColumn("CODE").orElseThrow().length()).isEqualTo(3);
            assertColumn(catalog, "ACTIVE", LogicalType.BOOLEAN, false, false, false);
            assertColumn(catalog, "BIRTH_DATE", LogicalType.DATE, true, false, false);
            assertColumn(catalog, "START_TIME", LogicalType.TIME, true, false, false);
            assertColumn(catalog, "CREATED_AT", LogicalType.TIMESTAMP, false, false, false);
            assertColumn(catalog, "EXT_UUID", LogicalType.UUID, true, false, false);
            assertColumn(catalog, "BIN_KEY", LogicalType.BINARY, true, false, false);
            assertThat(catalog.findColumn("NOTES")).isPresent();
            assertThat(catalog.findColumn("PAYLOAD")).isPresent();
            assertColumn(catalog, "DOUBLED_AMOUNT", LogicalType.DECIMAL, true, false, true);

            // Unique constraints include PK + CODE unique + multi-column UQ_TYPE_NAME_DATE (not non-unique IDX_TYPE_CREATED)
            assertThat(catalog.uniqueConstraints()).anySatisfy(uq -> {
                assertThat(uq.primaryKey()).isTrue();
                assertThat(uq.columns()).containsExactly("ID");
            });
            assertThat(catalog.uniqueConstraints()).anySatisfy(uq -> {
                assertThat(uq.primaryKey()).isFalse();
                assertThat(uq.columns()).containsExactly("CODE");
            });
            assertThat(catalog.uniqueConstraints()).anySatisfy(uq -> {
                assertThat(uq.primaryKey()).isFalse();
                assertThat(uq.columns()).containsExactly("NAME", "BIRTH_DATE");
            });
            assertThat(catalog.uniqueConstraints())
                    .extracting(UniqueConstraintDef::name)
                    .doesNotContain("IDX_TYPE_CREATED");

            // Composite PK + self-referencing composite FK on CORE.TENANT_USER
            TableDef user = full.requireTable(TableId.of("CORE", "TENANT_USER"));
            assertThat(user.primaryKeyColumns()).containsExactly("TENANT_ID", "USER_ID");
            assertThat(user.foreignKeys()).singleElement().satisfies(fk -> {
                assertThat(fk.isSelfReference()).isTrue();
                assertThat(fk.isComposite()).isTrue();
                assertThat(fk.sourceColumns()).containsExactly("MGR_TENANT_ID", "MGR_USER_ID");
                assertThat(fk.targetColumns()).containsExactly("TENANT_ID", "USER_ID");
            });

            // Cross-schema composite FK + CHECK constraints on BILLING.INVOICE
            TableDef invoice = full.requireTable(TableId.of("BILLING", "INVOICE"));
            assertThat(invoice.foreignKeys()).singleElement().satisfies(fk -> {
                assertThat(fk.targetTable()).isEqualTo(TableId.of("CORE", "TENANT_USER"));
                assertThat(fk.sourceColumns()).containsExactly("TENANT_ID", "USER_ID");
                assertThat(fk.targetColumns()).containsExactly("TENANT_ID", "USER_ID");
            });
            assertThat(invoice.checkConstraintsForColumn("STATUS")).anySatisfy(ck ->
                    assertThat(ck.allowedValues()).containsExactlyInAnyOrder("DRAFT", "OPEN", "PAID"));
            assertThat(invoice.checkConstraintsForColumn("TOTAL")).anySatisfy(ck -> {
                assertThat(ck.minValue()).isEqualByComparingTo(BigDecimal.ZERO);
                assertThat(ck.maxValue()).isEqualByComparingTo(new BigDecimal("100000"));
            });

            // Table without PK
            TableDef eventLog = full.requireTable(TableId.of("ANALYTICS", "EVENT_LOG"));
            assertThat(eventLog.primaryKeyColumns()).isEmpty();
            assertThat(eventLog.uniqueConstraints()).isEmpty();

            // 4. Table include filter (bare name + schema.table + blank ignored)
            SchemaModel filtered = introspector.introspect(
                    conn, DialectType.GENERIC, List.of("CORE", "BILLING"),
                    List.of("TYPE_CATALOG", "billing.invoice", "   ")
            );
            assertThat(filtered.allTables()).extracting(TableDef::id)
                    .containsExactlyInAnyOrder(
                            TableId.of("CORE", "TYPE_CATALOG"),
                            TableId.of("BILLING", "INVOICE")
                    );

            // 5. Uppercase catalog retry in introspect (ORACLE dialect with lowercase schema name)
            SchemaModel oracleRetry = introspector.introspect(conn, DialectType.ORACLE, List.of("core"));
            assertThat(oracleRetry.allTables()).extracting(TableDef::id)
                    .containsExactlyInAnyOrder(
                            TableId.of("CORE", "TYPE_CATALOG"),
                            TableId.of("CORE", "TENANT_USER")
                    );
        }
    }

    @Test
    void resolvesLiveTableDependenciesUpwardDownwardAndCombinedAcrossSchemas() throws Exception {
        try (Connection conn = DriverManager.getConnection(uniqueH2Url("intro_deps"), "sa", "");
             Statement st = conn.createStatement()) {

            st.execute("CREATE SCHEMA CORE");
            st.execute("CREATE SCHEMA BILLING");

            st.execute("""
                    CREATE TABLE CORE.ORG (
                        ORG_ID INT PRIMARY KEY
                    )
                    """);
            st.execute("""
                    CREATE TABLE CORE.MEMBER (
                        MEMBER_ID INT PRIMARY KEY,
                        ORG_ID INT NOT NULL REFERENCES CORE.ORG (ORG_ID),
                        PARENT_MEMBER_ID INT NULL REFERENCES CORE.MEMBER (MEMBER_ID)
                    )
                    """);
            st.execute("""
                    CREATE TABLE BILLING.RATE_PLAN (
                        PLAN_ID INT PRIMARY KEY
                    )
                    """);
            st.execute("""
                    CREATE TABLE BILLING.INVOICE (
                        INV_ID INT PRIMARY KEY,
                        MEMBER_ID INT NOT NULL REFERENCES CORE.MEMBER (MEMBER_ID)
                    )
                    """);
            st.execute("""
                    CREATE TABLE BILLING.LINE_ITEM (
                        LINE_ID INT PRIMARY KEY,
                        INV_ID INT NOT NULL REFERENCES BILLING.INVOICE (INV_ID),
                        PLAN_ID INT NOT NULL REFERENCES BILLING.RATE_PLAN (PLAN_ID)
                    )
                    """);

            // Empty / null seed tables -> empty resolution
            var emptyRes = introspector.resolveTableDependencies(
                    conn, DialectType.GENERIC, List.of("CORE"), List.of(), true, true, 2);
            assertThat(emptyRes.allTables()).isEmpty();
            assertThat(emptyRes.selectedTables()).isEmpty();

            // Upward only from BILLING.LINE_ITEM -> pulls INVOICE, RATE_PLAN, CORE.MEMBER, CORE.ORG
            var upward = introspector.resolveTableDependencies(
                    conn, DialectType.GENERIC, List.of("BILLING"),
                    List.of("BILLING.LINE_ITEM", " "), true, false, 0);
            assertThat(upward.selectedTables()).containsExactly("BILLING.LINE_ITEM");
            assertThat(upward.addedChildren()).isEmpty();
            assertThat(upward.addedParents()).containsExactlyInAnyOrder(
                    "BILLING.INVOICE", "BILLING.RATE_PLAN", "CORE.MEMBER", "CORE.ORG"
            );
            assertThat(upward.reasons()).containsKey("CORE.ORG");
            assertThat(upward.allTables()).hasSize(5);

            // Downward only from CORE.MEMBER with depth 1 -> only BILLING.INVOICE (not LINE_ITEM, not self)
            var down1 = introspector.resolveTableDependencies(
                    conn, DialectType.GENERIC, List.of("CORE"),
                    List.of("MEMBER"), false, true, 1);
            assertThat(down1.selectedTables()).containsExactly("CORE.MEMBER");
            assertThat(down1.addedChildren()).containsExactly("BILLING.INVOICE");
            assertThat(down1.addedParents()).isEmpty();

            // Downward depth 2 + upward parent closure from CORE.MEMBER -> finds INVOICE + LINE_ITEM AND LINE_ITEM's parent RATE_PLAN + MEMBER's parent ORG!
            var combined = introspector.resolveTableDependencies(
                    conn, DialectType.DB2_LUW, List.of("CORE"),
                    List.of("\"core\".\"member\""), true, true, 2);
            assertThat(combined.selectedTables()).containsExactly("CORE.MEMBER");
            assertThat(combined.addedChildren()).containsExactlyInAnyOrder("BILLING.INVOICE", "BILLING.LINE_ITEM");
            assertThat(combined.addedParents()).containsExactlyInAnyOrder("CORE.ORG", "BILLING.RATE_PLAN");
            assertThat(combined.allTables()).containsExactlyInAnyOrder(
                    "CORE.MEMBER", "CORE.ORG", "BILLING.INVOICE", "BILLING.LINE_ITEM", "BILLING.RATE_PLAN"
            );
        }
    }

    @Test
    void loadsDialectCatalogChecksSystemTemporalColumnsAndFiltersHistoryTables() throws Exception {
        // DB2_LUW queries SYSCAT.TABLES, SYSCAT.CHECKS, SYSCAT.COLUMNS — SYSCAT is recognized as a system schema
        // so creating these catalog views/tables in an isolated H2 DB exercises all catalog-enrichment paths cleanly.
        try (Connection conn = DriverManager.getConnection(uniqueH2Url("intro_db2cat"), "sa", "");
             Statement st = conn.createStatement()) {

            st.execute("CREATE SCHEMA APP");
            st.execute("""
                    CREATE TABLE APP.POLICY (
                        POLICY_ID INT PRIMARY KEY,
                        TIER VARCHAR(10) NOT NULL,
                        SYS_START TIMESTAMP NOT NULL,
                        SYS_END TIMESTAMP NOT NULL
                    )
                    """);
            st.execute("""
                    CREATE TABLE APP.POLICY_HIST (
                        POLICY_ID INT NOT NULL,
                        TIER VARCHAR(10) NOT NULL,
                        SYS_START TIMESTAMP NOT NULL,
                        SYS_END TIMESTAMP NOT NULL
                    )
                    """);

            st.execute("CREATE SCHEMA SYSCAT");
            st.execute("""
                    CREATE TABLE SYSCAT.TABLES (
                        TABSCHEMA VARCHAR(30),
                        TABNAME VARCHAR(30),
                        TEMPORALTYPE VARCHAR(4)
                    )
                    """);
            st.execute("INSERT INTO SYSCAT.TABLES VALUES ('APP', 'POLICY_HIST', 'H'), ('APP', 'POLICY', 'S')");

            st.execute("""
                    CREATE TABLE SYSCAT.CHECKS (
                        TABSCHEMA VARCHAR(30),
                        TABNAME VARCHAR(30),
                        CONSTNAME VARCHAR(40),
                        TYPE VARCHAR(4),
                        TEXT VARCHAR(200)
                    )
                    """);
            st.execute("""
                    INSERT INTO SYSCAT.CHECKS VALUES
                        ('APP', 'POLICY', 'CK_TIER', 'C', 'TIER IN (''GOLD'', ''SILVER'')'),
                        ('APP', 'POLICY', 'CK_NN', 'C', 'TIER IS NOT NULL')
                    """);

            st.execute("""
                    CREATE TABLE SYSCAT.COLUMNS (
                        TABSCHEMA VARCHAR(30),
                        TABNAME VARCHAR(30),
                        COLNAME VARCHAR(30),
                        GENERATED VARCHAR(4),
                        ROWBEGIN VARCHAR(4),
                        ROWEND VARCHAR(4),
                        TRANSACTIONSTARTID VARCHAR(4),
                        HIDDEN VARCHAR(4)
                    )
                    """);
            st.execute("""
                    INSERT INTO SYSCAT.COLUMNS VALUES
                        ('APP', 'POLICY', 'SYS_START', 'A', 'Y', 'N', 'N', 'N'),
                        ('APP', 'POLICY', 'SYS_END', 'A', 'N', 'Y', 'N', 'N')
                    """);

            // SYSCAT must be hidden as a system schema, and APP.POLICY_HIST must be filtered out as a history table
            assertThat(introspector.discoverSchemas(conn, DialectType.DB2_LUW))
                    .contains("APP")
                    .doesNotContain("SYSCAT");
            assertThat(introspector.discoverTables(conn, DialectType.DB2_LUW, List.of("APP")))
                    .containsExactly("APP.POLICY");

            SchemaModel schema = introspector.introspect(conn, DialectType.DB2_LUW, List.of("APP"));
            assertThat(schema.allTables()).extracting(TableDef::id)
                    .containsExactly(TableId.of("APP", "POLICY"));

            TableDef policy = schema.requireTable(TableId.of("APP", "POLICY"));
            // Catalog CHECK constraint parsed (and IS NOT NULL check filtered out)
            assertThat(policy.checkConstraints()).singleElement().satisfies(ck -> {
                assertThat(ck.name()).isEqualTo("CK_TIER");
                assertThat(ck.allowedValues()).containsExactly("GOLD", "SILVER");
            });
            // Catalog system-maintained temporal columns marked temporal = true
            assertThat(policy.findColumn("SYS_START").orElseThrow().temporal()).isTrue();
            assertThat(policy.findColumn("SYS_END").orElseThrow().temporal()).isTrue();
            assertThat(policy.findColumn("TIER").orElseThrow().temporal()).isFalse();
        }
    }

    private static void assertColumn(
            TableDef table,
            String name,
            LogicalType expectedType,
            boolean expectedNullable,
            boolean expectedIdentity,
            boolean expectedComputed
    ) {
        ColumnDef col = table.findColumn(name).orElseThrow(() -> new AssertionError("Missing column: " + name));
        assertThat(col.logicalType()).as("logicalType for %s", name).isEqualTo(expectedType);
        assertThat(col.nullable()).as("nullable for %s", name).isEqualTo(expectedNullable);
        assertThat(col.identity()).as("identity for %s", name).isEqualTo(expectedIdentity);
        assertThat(col.computed()).as("computed for %s", name).isEqualTo(expectedComputed);
    }
}
