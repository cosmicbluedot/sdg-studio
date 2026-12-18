package dev.sdg.exporters;

import dev.sdg.core.config.FpeColumnConfig;
import dev.sdg.core.config.MaskingConfig;
import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.SubsetConfig;
import dev.sdg.core.dialect.DialectRegistry;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.generator.DataMasker;
import dev.sdg.core.generator.DataMasker.MaskStrategy;
import dev.sdg.core.generator.GeneratedRow;
import dev.sdg.core.generator.RegulatoryIdGenerator;
import dev.sdg.core.generator.RowSink;
import dev.sdg.core.parser.DdlSchemaParser;
import dev.sdg.core.planner.DependencyPlanner;
import dev.sdg.core.planner.GenerationPlan;
import dev.sdg.core.schema.SchemaModel;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;

class Phase3SubsettingAndFpeTest {

    private static String freshH2Url(String prefix) {
        return "jdbc:h2:mem:" + prefix + "_" + UUID.randomUUID().toString().replace("-", "") + ";DB_CLOSE_DELAY=-1";
    }

    @Test
    void twoPhaseSubsetAvoidsTableExplosionAndLoadsIntoFkEnforcedTarget() throws Exception {
        String ddl = """
                CREATE TABLE COUNTRIES (CODE VARCHAR(2) PRIMARY KEY, NAME VARCHAR(40) NOT NULL);
                CREATE TABLE CURRENCIES (CODE VARCHAR(3) PRIMARY KEY);
                CREATE TABLE PRODUCTS (ID INT PRIMARY KEY, SKU VARCHAR(20) NOT NULL);
                CREATE TABLE CUSTOMERS (
                    ID INT PRIMARY KEY,
                    COUNTRY_CODE VARCHAR(2) NOT NULL REFERENCES COUNTRIES(CODE),
                    NAME VARCHAR(40) NOT NULL
                );
                CREATE TABLE ORDERS (
                    ID INT PRIMARY KEY,
                    CUSTOMER_ID INT NOT NULL REFERENCES CUSTOMERS(ID),
                    ORDER_YEAR INT NOT NULL
                );
                CREATE TABLE ORDER_ITEMS (
                    ID INT PRIMARY KEY,
                    ORDER_ID INT NOT NULL REFERENCES ORDERS(ID),
                    PRODUCT_ID INT NOT NULL REFERENCES PRODUCTS(ID)
                );
                CREATE TABLE AUDIT_LOGS (
                    ID INT PRIMARY KEY,
                    ORDER_ID INT NOT NULL REFERENCES ORDERS(ID)
                );
                """;
        SchemaModel schema = new DdlSchemaParser().parse(ddl, DialectType.GENERIC);
        ProjectConfig cfg = new ProjectConfig();
        GenerationPlan plan = new DependencyPlanner().plan(schema, cfg);

        try (Connection src = DriverManager.getConnection(freshH2Url("sub_src"), "sa", "");
             Connection tgt = DriverManager.getConnection(freshH2Url("sub_tgt"), "sa", "")) {
            try (Statement st = src.createStatement(); Statement tst = tgt.createStatement()) {
                st.execute(ddl);
                tst.execute(ddl);
                for (String c : List.of("US", "GB", "DE", "FR", "JP", "AU")) {
                    st.execute("INSERT INTO COUNTRIES VALUES ('" + c + "', 'Country " + c + "')");
                }
                for (String cur : List.of("USD", "GBP", "EUR", "JPY")) {
                    st.execute("INSERT INTO CURRENCIES VALUES ('" + cur + "')");
                }
                for (int p = 1; p <= 5; p++) {
                    st.execute("INSERT INTO PRODUCTS VALUES (" + p + ", 'SKU-" + p + "')");
                }
                // Customers 1..3 in US/GB/DE (2026 orders); 4..6 in FR/JP/AU (2024 orders only)
                String[] cCodes = {"US", "GB", "DE", "FR", "JP", "AU"};
                for (int c = 1; c <= 6; c++) {
                    st.execute("INSERT INTO CUSTOMERS VALUES (" + c + ", '" + cCodes[c - 1] + "', 'Cust " + c + "')");
                }
                // Orders 1..3 (2026, customers 1..3) -> product 1
                // Orders 4..6 (2024, customers 4..6) -> ALSO product 1 (must NOT be pulled back down!)
                for (int o = 1; o <= 3; o++) {
                    st.execute("INSERT INTO ORDERS VALUES (" + o + ", " + o + ", 2026)");
                    st.execute("INSERT INTO ORDER_ITEMS VALUES (" + o + ", " + o + ", 1)");
                    st.execute("INSERT INTO AUDIT_LOGS VALUES (" + o + ", " + o + ")");
                }
                for (int o = 4; o <= 6; o++) {
                    st.execute("INSERT INTO ORDERS VALUES (" + o + ", " + o + ", 2024)");
                    st.execute("INSERT INTO ORDER_ITEMS VALUES (" + o + ", " + o + ", 1)");
                    st.execute("INSERT INTO ORDER_ITEMS VALUES (" + (o + 10) + ", " + o + ", 5)");
                }
            }

            SubsetConfig subset = new SubsetConfig();
            subset.setEnabled(true);
            subset.setAnchorTable("ORDERS");
            subset.setMode(SubsetConfig.SampleMode.WHERE_ONLY);
            subset.setWhereClause("ORDER_YEAR = 2026");
            subset.setFullCopyTables(List.of("CURRENCIES"));
            subset.setExcludedTables(List.of("AUDIT_LOGS"));

            RelationalSubsetResolver.ResolvedSubset resolved = new RelationalSubsetResolver()
                    .resolve(src, DialectType.GENERIC, schema, cfg, subset, null, 42L);
            assertThat(resolved.zeroOrphanGuaranteed()).isTrue();
            assertThat(resolved.selectedRowCounts())
                    .containsEntry("ORDERS", 3L)
                    .containsEntry("ORDER_ITEMS", 3L)
                    .containsEntry("CUSTOMERS", 3L)
                    .containsEntry("COUNTRIES", 3L)
                    .containsEntry("PRODUCTS", 1L)
                    .containsEntry("CURRENCIES", 4L)
                    .doesNotContainKey("AUDIT_LOGS");

            JdbcCopyAndMaskRunner.CopyMaskOptions opts = new JdbcCopyAndMaskRunner.CopyMaskOptions(
                    null, MaskingConfig.FkHandlingMode.FK_COHERENT, false, 100, 1,
                    List.of(), Map.of(), Map.of(), subset, Map.of()
            );
            DataMasker masker = new DataMasker(42L, Locale.US, "s");
            try (JdbcBatchExporter exporter = new JdbcBatchExporter(
                    tgt, "jdbc:h2:mem:sub_tgt", cfg, DialectType.GENERIC, plan,
                    JdbcBatchExporter.LoadMode.APPEND, true, null, null, true, List.of())) {
                JdbcCopyAndMaskRunner.CopyMaskSummary sum = new JdbcCopyAndMaskRunner()
                        .execute(src, DialectType.GENERIC, plan, opts, Map.of(), masker, exporter, null);
                assertThat(sum.rowsByTable())
                        .containsEntry("ORDERS", 3L)
                        .containsEntry("ORDER_ITEMS", 3L)
                        .containsEntry("PRODUCTS", 1L)
                        .containsEntry("CURRENCIES", 4L)
                        .doesNotContainKey("AUDIT_LOGS");
            }
            assertThat(count(tgt, "ORDERS")).isEqualTo(3);
            assertThat(count(tgt, "ORDER_ITEMS")).isEqualTo(3);
            assertThat(count(tgt, "PRODUCTS")).isEqualTo(1);
            assertThat(count(tgt, "CUSTOMERS")).isEqualTo(3);
            assertThat(count(tgt, "COUNTRIES")).isEqualTo(3);
            assertThat(count(tgt, "CURRENCIES")).isEqualTo(4);
            assertThat(count(tgt, "AUDIT_LOGS")).isEqualTo(0);
        }
    }

    @Test
    void compositeKeysAndMaxChildrenPerParentAndDeterministicPercent() throws Exception {
        String ddl = """
                CREATE TABLE MEMBER (
                    TENANT_ID VARCHAR(4) NOT NULL,
                    MEMBER_ID INT NOT NULL,
                    PRIMARY KEY (TENANT_ID, MEMBER_ID)
                );
                CREATE TABLE ACCOUNT (
                    ACCT_ID INT PRIMARY KEY,
                    TENANT_ID VARCHAR(4) NOT NULL,
                    MEMBER_ID INT NOT NULL,
                    FOREIGN KEY (TENANT_ID, MEMBER_ID) REFERENCES MEMBER (TENANT_ID, MEMBER_ID)
                );
                """;
        SchemaModel schema = new DdlSchemaParser().parse(ddl, DialectType.GENERIC);
        ProjectConfig cfg = new ProjectConfig();
        try (Connection src = DriverManager.getConnection(freshH2Url("comp_src"), "sa", "")) {
            try (Statement st = src.createStatement()) {
                st.execute(ddl);
                int aid = 1;
                for (int m = 1; m <= 10; m++) {
                    st.execute("INSERT INTO MEMBER VALUES ('T1', " + m + ")");
                    for (int k = 0; k < 5; k++) {
                        st.execute("INSERT INTO ACCOUNT VALUES (" + (aid++) + ", 'T1', " + m + ")");
                    }
                }
            }
            SubsetConfig subset = new SubsetConfig();
            subset.setEnabled(true);
            subset.setAnchorTable("MEMBER");
            subset.setMode(SubsetConfig.SampleMode.PERCENT);
            subset.setPercent(30.0); // 3 of 10
            subset.setMaxChildrenPerParent(2);

            RelationalSubsetResolver resolver = new RelationalSubsetResolver();
            var r1 = resolver.resolve(src, DialectType.GENERIC, schema, cfg, subset, null, 77L);
            var r2 = resolver.resolve(src, DialectType.GENERIC, schema, cfg, subset, null, 77L);
            assertThat(r1.selectedRowCounts()).containsEntry("MEMBER", 3L).containsEntry("ACCOUNT", 6L);
            assertThat(r1.selectedKeys().get(schema.findTable("MEMBER").orElseThrow().id()))
                    .containsExactlyElementsOf(r2.selectedKeys().get(schema.findTable("MEMBER").orElseThrow().id()));
        }
    }

    @Test
    void selfReferencingHierarchyOrdersRootFirstAndCycleFixpointConverges() throws Exception {
        String ddl = """
                CREATE TABLE EMP (
                    ID INT PRIMARY KEY,
                    MANAGER_ID INT REFERENCES EMP(ID)
                );
                CREATE TABLE DEPT (
                    ID INT PRIMARY KEY,
                    LEAD_ID INT REFERENCES EMP(ID)
                );
                ALTER TABLE EMP ADD COLUMN DEPT_ID INT;
                ALTER TABLE EMP ADD FOREIGN KEY (DEPT_ID) REFERENCES DEPT(ID);
                """;
        SchemaModel schema = new DdlSchemaParser().parse("""
                CREATE TABLE DEPT (ID INT PRIMARY KEY, LEAD_ID INT);
                CREATE TABLE EMP (
                    ID INT PRIMARY KEY,
                    MANAGER_ID INT REFERENCES EMP(ID),
                    DEPT_ID INT REFERENCES DEPT(ID)
                );
                ALTER TABLE DEPT ADD CONSTRAINT FK_DEPT_LEAD FOREIGN KEY (LEAD_ID) REFERENCES EMP(ID);
                """, DialectType.GENERIC);
        ProjectConfig cfg = new ProjectConfig();
        GenerationPlan plan = new DependencyPlanner().plan(schema, cfg);

        try (Connection src = DriverManager.getConnection(freshH2Url("hier_src"), "sa", "");
             Connection tgt = DriverManager.getConnection(freshH2Url("hier_tgt"), "sa", "")) {
            try (Statement st = src.createStatement(); Statement tst = tgt.createStatement()) {
                st.execute(ddl);
                tst.execute("CREATE TABLE EMP (ID INT PRIMARY KEY, MANAGER_ID INT REFERENCES EMP(ID), DEPT_ID INT);");
                st.execute("INSERT INTO DEPT VALUES (1, NULL)");
                st.execute("INSERT INTO DEPT VALUES (2, NULL)");
                // Chain 4 -> 3 -> 2 -> 1 (all dept 1); unrelated 11 -> 10 (dept 2)
                st.execute("INSERT INTO EMP VALUES (1, NULL, 1)");
                st.execute("INSERT INTO EMP VALUES (2, 1, 1)");
                st.execute("INSERT INTO EMP VALUES (3, 2, 1)");
                st.execute("INSERT INTO EMP VALUES (4, 3, 1)");
                st.execute("INSERT INTO EMP VALUES (10, NULL, 2)");
                st.execute("INSERT INTO EMP VALUES (11, 10, 2)");
                st.execute("UPDATE DEPT SET LEAD_ID = 1 WHERE ID = 1");
                st.execute("UPDATE DEPT SET LEAD_ID = 10 WHERE ID = 2");
            }

            SubsetConfig subset = new SubsetConfig();
            subset.setEnabled(true);
            subset.setAnchorTable("EMP");
            subset.setMode(SubsetConfig.SampleMode.WHERE_ONLY);
            subset.setWhereClause("ID = 4");
            subset.setIncludeDownward(false);
            subset.setIncludeUpward(true);
            subset.setIncludeSelfRefAncestors(true);

            var resolved = new RelationalSubsetResolver()
                    .resolve(src, DialectType.GENERIC, schema, cfg, subset, null, 42L);
            assertThat(resolved.selectedRowCounts()).containsEntry("EMP", 4L).containsEntry("DEPT", 1L);

            List<Integer> emittedEmpIds = new ArrayList<>();
            JdbcCopyAndMaskRunner.CopyMaskOptions opts = new JdbcCopyAndMaskRunner.CopyMaskOptions(
                    null, MaskingConfig.FkHandlingMode.FK_COHERENT, false, 100, 1,
                    List.of(), Map.of(), Map.of(), subset, Map.of()
            );
            new JdbcCopyAndMaskRunner().execute(src, DialectType.GENERIC, plan, opts, Map.of(),
                    new DataMasker(42L, Locale.US, "s"), new RowSink() {
                        @Override
                        public void onRow(GeneratedRow row) {
                            if (row.tableId().name().equalsIgnoreCase("EMP")) {
                                emittedEmpIds.add(((Number) row.get("ID")).intValue());
                            }
                        }
                    }, null);
            // Strictly root-first: 1 -> 2 -> 3 -> 4
            assertThat(emittedEmpIds).containsExactly(1, 2, 3, 4);
        }
    }

    @Test
    void fpeMasksPkFkColumnsConsistentlyAcrossTablesWithZeroCollisions() throws Exception {
        String ddl = """
                CREATE TABLE CUST (
                    ID INT PRIMARY KEY,
                    ACCT_CODE VARCHAR(16) NOT NULL UNIQUE,
                    CARD_NUM VARCHAR(24) NOT NULL
                );
                CREATE TABLE ORD (
                    OID INT PRIMARY KEY,
                    CUST_ID INT NOT NULL REFERENCES CUST(ID)
                );
                """;
        SchemaModel schema = new DdlSchemaParser().parse(ddl, DialectType.GENERIC);
        ProjectConfig cfg = new ProjectConfig();
        GenerationPlan plan = new DependencyPlanner().plan(schema, cfg);

        String srcUrl = freshH2Url("fpe_src");
        String tgtUrl = freshH2Url("fpe_tgt");
        try (Connection src = DriverManager.getConnection(srcUrl, "sa", "");
             Connection tgt = DriverManager.getConnection(tgtUrl, "sa", "")) {
            try (Statement st = src.createStatement(); Statement tst = tgt.createStatement()) {
                st.execute(ddl);
                tst.execute(ddl);
                String[] cards = {"4111-1111-1111-1111", "4242-4242-4242-4242", "5555-5555-5555-4444"};
                for (int i = 0; i < 3; i++) {
                    int id = 1001 + i;
                    st.execute("INSERT INTO CUST VALUES (" + id + ", 'CUST-000" + i + "', '" + cards[i] + "')");
                    st.execute("INSERT INTO ORD VALUES (" + (500 + i) + ", " + id + ")");
                }
            }

            Map<String, Map<String, MaskStrategy>> masks = Map.of(
                    "CUST", Map.of(
                            "ID", MaskStrategy.FPE_INTEGER,
                            "ACCT_CODE", MaskStrategy.FPE_FORMAT,
                            "CARD_NUM", MaskStrategy.FPE_CREDIT_CARD
                    ),
                    "ORD", Map.of(
                            "CUST_ID", MaskStrategy.FPE_INTEGER
                    )
            );
            FpeColumnConfig sharedIdFpe = FpeColumnConfig.of("shared_cust_id", null, null);
            FpeColumnConfig acctFpe = FpeColumnConfig.of("acct", 4, 0);
            FpeColumnConfig cardFpe = FpeColumnConfig.of("pan", 6, 0);
            Map<String, Map<String, FpeColumnConfig>> fpeOpts = Map.of(
                    "CUST", Map.of("ID", sharedIdFpe, "ACCT_CODE", acctFpe, "CARD_NUM", cardFpe),
                    "ORD", Map.of("CUST_ID", sharedIdFpe)
            );

            DataMasker masker = new DataMasker(42L, Locale.US, "master-key");
            JdbcCopyAndMaskRunner.CopyMaskOptions opts = new JdbcCopyAndMaskRunner.CopyMaskOptions(
                    null, MaskingConfig.FkHandlingMode.FK_COHERENT, false, 100, 1,
                    List.of(), Map.of(), Map.of(), null, fpeOpts
            );
            try (JdbcBatchExporter exporter = new JdbcBatchExporter(
                    tgt, tgtUrl, cfg, DialectType.GENERIC, plan,
                    JdbcBatchExporter.LoadMode.APPEND, true, null, null, true, List.of())) {
                JdbcCopyAndMaskRunner.CopyMaskSummary sum = new JdbcCopyAndMaskRunner()
                        .execute(src, DialectType.GENERIC, plan, opts, masks, masker, exporter, null);
                assertThat(sum.piiLeakChecksFailed()).isZero();
                assertThat(sum.totalRowsCopied()).isEqualTo(6L);
            }

            assertThat(count(tgt, "CUST")).isEqualTo(3);
            assertThat(count(tgt, "ORD")).isEqualTo(3);
            try (Statement st = tgt.createStatement();
                 ResultSet rs = st.executeQuery("SELECT ID, ACCT_CODE, CARD_NUM FROM CUST")) {
                Set<Integer> decryptedIds = new HashSet<>();
                while (rs.next()) {
                    int mId = rs.getInt(1);
                    String mCode = rs.getString(2);
                    String mCard = rs.getString(3);
                    assertThat(mCode).startsWith("CUST-");
                    assertThat(RegulatoryIdGenerator.isValidLuhn(mCard.replaceAll("[^0-9]", ""))).isTrue();
                    decryptedIds.add((Integer) masker.unmaskValue(mId, MaskStrategy.FPE_INTEGER, sharedIdFpe));
                }
                assertThat(decryptedIds).containsExactlyInAnyOrder(1001, 1002, 1003);
            }
        }
    }

    private static int count(Connection conn, String table) throws Exception {
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + table)) {
            return rs.next() ? rs.getInt(1) : 0;
        }
    }
}
