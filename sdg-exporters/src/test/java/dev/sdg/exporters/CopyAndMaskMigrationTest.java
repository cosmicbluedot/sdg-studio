package dev.sdg.exporters;

import dev.sdg.core.config.MaskingConfig;
import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.dialect.DialectRegistry;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.generator.DataMasker;
import dev.sdg.core.generator.GeneratedRow;
import dev.sdg.core.generator.RowSink;
import dev.sdg.core.parser.DdlSchemaParser;
import dev.sdg.core.planner.DependencyPlanner;
import dev.sdg.core.planner.GenerationPlan;
import dev.sdg.core.schema.SchemaModel;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;

class CopyAndMaskMigrationTest {

    private static final String DDL = """
            CREATE TABLE CUSTOMERS (
                ID INT PRIMARY KEY,
                FULL_NAME VARCHAR(80) NOT NULL,
                EMAIL VARCHAR(100) NOT NULL
            );
            CREATE TABLE ORDERS (
                ORDER_ID INT PRIMARY KEY,
                CUSTOMER_ID INT NOT NULL,
                AMOUNT DECIMAL(10, 2) NOT NULL,
                CONSTRAINT FK_ORDERS_CUST FOREIGN KEY (CUSTOMER_ID) REFERENCES CUSTOMERS (ID)
            );
            """;

    @Test
    void fkCoherentModeFiltersChildRowsToCopiedParentsWhileIgnoreFksCopiesSelectedOnly() throws Exception {
        SchemaModel schema = new DdlSchemaParser().parse(DDL, DialectType.GENERIC);
        ProjectConfig cfg = new ProjectConfig();
        GenerationPlan plan = new DependencyPlanner().plan(schema, cfg);
        DataMasker masker = new DataMasker(42L, Locale.US, "unit-test-secret");

        Map<String, Map<String, DataMasker.MaskStrategy>> masks = Map.of(
                "CUSTOMERS", Map.of(
                        "FULL_NAME", DataMasker.MaskStrategy.FULL_NAME,
                        "EMAIL", DataMasker.MaskStrategy.EMAIL
                )
        );

        String url = "jdbc:h2:mem:copymask_" + UUID.randomUUID().toString().replace("-", "") + ";DB_CLOSE_DELAY=-1";
        try (Connection conn = DriverManager.getConnection(url, "sa", "")) {
            try (Statement st = conn.createStatement()) {
                st.execute(DDL);
                st.execute("INSERT INTO CUSTOMERS VALUES (1, 'Alice Real', 'alice@real.com')");
                st.execute("INSERT INTO CUSTOMERS VALUES (2, 'Bob Real', 'bob@real.com')");
                st.execute("INSERT INTO CUSTOMERS VALUES (3, 'Carol Real', 'carol@real.com')");
                st.execute("INSERT INTO ORDERS VALUES (101, 1, 50.00)");
                st.execute("INSERT INTO ORDERS VALUES (102, 2, 75.00)");
                st.execute("INSERT INTO ORDERS VALUES (103, 3, 99.00)");
            }

            // 1. FK_COHERENT with WHERE ID <= 2 on CUSTOMERS -> ORDERS must ONLY include customer 1 & 2 (no orphan 3!)
            List<GeneratedRow> coherentRows = new ArrayList<>();
            JdbcCopyAndMaskRunner runner = new JdbcCopyAndMaskRunner();
            JdbcCopyAndMaskRunner.CopyMaskOptions coherentOpts = new JdbcCopyAndMaskRunner.CopyMaskOptions(
                    null,
                    MaskingConfig.FkHandlingMode.FK_COHERENT,
                    false,
                    100,
                    List.of("ORDERS"), // automatically pulls in CUSTOMERS as required parent!
                    Map.of("CUSTOMERS", "ID <= 2"),
                    Map.of()
            );
            JdbcCopyAndMaskRunner.CopyMaskSummary sum = runner.execute(
                    conn, DialectType.GENERIC, plan, coherentOpts, masks, masker,
                    new RowSink() {
                        @Override
                        public void onRow(GeneratedRow row) {
                            coherentRows.add(row);
                        }
                    }, null
            );

            assertThat(sum.rowsByTable()).containsEntry("CUSTOMERS", 2L).containsEntry("ORDERS", 2L);
            assertThat(sum.piiLeakChecksFailed()).isZero();
            assertThat(coherentRows).hasSize(4);
            List<GeneratedRow> copiedOrders = coherentRows.stream()
                    .filter(r -> r.tableId().name().equalsIgnoreCase("ORDERS")).toList();
            assertThat(copiedOrders).allSatisfy(r ->
                    assertThat(((Number) r.get("CUSTOMER_ID")).intValue()).isIn(1, 2));
            List<GeneratedRow> copiedCustomers = coherentRows.stream()
                    .filter(r -> r.tableId().name().equalsIgnoreCase("CUSTOMERS")).toList();
            assertThat(copiedCustomers).allSatisfy(r -> {
                assertThat(String.valueOf(r.get("EMAIL"))).endsWith("@example.test").doesNotContain("real.com");
                assertThat(String.valueOf(r.get("FULL_NAME"))).doesNotContain("Real");
            });

            // 2. IGNORE_FKS selecting ONLY ORDERS -> must NOT pull in CUSTOMERS and copies all 3 orders!
            List<GeneratedRow> ignoredFkRows = new ArrayList<>();
            JdbcCopyAndMaskRunner.CopyMaskOptions ignoreOpts = new JdbcCopyAndMaskRunner.CopyMaskOptions(
                    null,
                    MaskingConfig.FkHandlingMode.IGNORE_FKS,
                    false,
                    100,
                    List.of("ORDERS"),
                    Map.of(),
                    Map.of()
            );
            JdbcCopyAndMaskRunner.CopyMaskSummary sumIgnore = runner.execute(
                    conn, DialectType.GENERIC, plan, ignoreOpts, masks, masker,
                    new RowSink() {
                        @Override
                        public void onRow(GeneratedRow row) {
                            ignoredFkRows.add(row);
                        }
                    }, null
            );
            assertThat(sumIgnore.rowsByTable()).containsOnlyKeys("ORDERS");
            assertThat(sumIgnore.rowsByTable().get("ORDERS")).isEqualTo(3L);

            // 3. Dry-Run Preview & Target Pre-Flight
            JdbcCopyAndMaskRunner.DryRunPreview preview = runner.previewAndPreflight(
                    conn, DialectType.GENERIC, conn, DialectType.GENERIC, plan, coherentOpts, masks, masker, 5);
            assertThat(preview.zeroPiiLeakVerified()).isTrue();
            assertThat(preview.targetChecked()).isTrue();
            assertThat(preview.tables()).allSatisfy(t -> assertThat(t.targetTableExists()).isTrue());
        }
    }

    @Test
    void targetFkManagerGeneratesDialectAccurateSuspendAndRestoreStatements() {
        SchemaModel schema = new DdlSchemaParser().parse(DDL, DialectType.SQL_SERVER);
        var tables = schema.allTables();

        assertThat(TargetFkManager.buildDisableStatements(DialectType.MYSQL, DialectRegistry.get(DialectType.MYSQL), tables))
                .containsExactly("SET FOREIGN_KEY_CHECKS = 0");
        assertThat(TargetFkManager.buildRestoreStatements(DialectType.MYSQL, DialectRegistry.get(DialectType.MYSQL), tables, false))
                .containsExactly("SET FOREIGN_KEY_CHECKS = 1");

        assertThat(TargetFkManager.buildDisableStatements(DialectType.SQL_SERVER, DialectRegistry.get(DialectType.SQL_SERVER), tables))
                .anyMatch(s -> s.contains("NOCHECK CONSTRAINT ALL"));
        assertThat(TargetFkManager.buildRestoreStatements(DialectType.SQL_SERVER, DialectRegistry.get(DialectType.SQL_SERVER), tables, false))
                .anyMatch(s -> s.contains("WITH NOCHECK CHECK CONSTRAINT ALL"));
        assertThat(TargetFkManager.buildRestoreStatements(DialectType.SQL_SERVER, DialectRegistry.get(DialectType.SQL_SERVER), tables, true))
                .anyMatch(s -> s.contains("WITH CHECK CHECK CONSTRAINT ALL"));

        assertThat(TargetFkManager.buildDisableStatements(DialectType.DB2_LUW, DialectRegistry.get(DialectType.DB2_LUW), tables))
                .anyMatch(s -> s.contains("NOT ENFORCED"));
        assertThat(TargetFkManager.buildDisableStatements(DialectType.POSTGRESQL, DialectRegistry.get(DialectType.POSTGRESQL), tables))
                .containsExactly("SET session_replication_role = 'replica'");
        assertThat(TargetFkManager.buildDisableStatements(DialectType.ORACLE, DialectRegistry.get(DialectType.ORACLE), tables))
                .anyMatch(s -> s.contains("DISABLE CONSTRAINT"));
    }
}
