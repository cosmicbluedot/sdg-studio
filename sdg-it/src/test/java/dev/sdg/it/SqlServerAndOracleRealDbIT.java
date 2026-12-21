package dev.sdg.it;

import dev.sdg.core.config.ColumnRuleConfig;
import dev.sdg.core.config.GeneratorType;
import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.TableConfig;
import dev.sdg.core.config.TableMode;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.generator.ExistingKeyProvider;
import dev.sdg.core.generator.QualityReport;
import dev.sdg.core.generator.SyntheticDataGenerator;
import dev.sdg.core.parser.DdlSchemaParser;
import dev.sdg.core.parser.JdbcSchemaIntrospector;
import dev.sdg.core.planner.DependencyPlanner;
import dev.sdg.core.planner.GenerationPlan;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.schema.TableDef;
import dev.sdg.exporters.BulkLoadOptions;
import dev.sdg.exporters.JdbcBatchExporter;
import dev.sdg.exporters.SqlScriptExporter;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mssqlserver.MSSQLServerContainer;
import org.testcontainers.oracle.OracleContainer;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Enterprise database integration tests (SQL Server 2022 + Oracle Free 23ai), tagged {@code enterprise-db}
 * so PR builds run fast PG + MySQL + MultiReplica + Keycloak while nightly runs exercise the full matrix.
 */
@Tag("enterprise-db")
class SqlServerAndOracleRealDbIT {

    @Nested
    @Tag("enterprise-db")
    @Testcontainers
    class SqlServerRealDbTests {

        @Container
        private final MSSQLServerContainer mssql = new MSSQLServerContainer("mcr.microsoft.com/mssql/server:2022-latest")
                .acceptLicense();

        @Test
        void generatesAndLoadsOrdersSqlServerWithIdentityUnicodeAndLiveIntrospection(@TempDir Path tempDir) throws Exception {
            Path schemaPath = resolveRepoPath("examples/orders-sqlserver/schema.sql");
            String rawDdl = Files.readString(schemaPath, StandardCharsets.UTF_8);
            SchemaModel schema = new DdlSchemaParser().parse(rawDdl, DialectType.SQL_SERVER);

            // Seed currencies (including CJK & emoji Unicode labels) via CSV
            Path currenciesCsv = tempDir.resolve("currencies.csv");
            Files.writeString(currenciesCsv, """
                    CurrencyCode,CurrencyName
                    USD,"US Dollar 💵"
                    EUR,"Euro €"
                    JPY,"Japanese Yen 日本語 🚀"
                    GBP,"British Pound £"
                    """, StandardCharsets.UTF_8);

            // Configure Customer with explicit Unicode emoji/CJK full names and valid CHECK statuses
            ProjectConfig config = new ProjectConfig();
            config.setName("orders-sqlserver-it");
            config.setDialect(DialectType.SQL_SERVER);
            config.setSeed(2026L);

            TableConfig currencyCfg = new TableConfig();
            currencyCfg.setMode(TableMode.SEED_FILE);
            currencyCfg.setSeedFile("currencies.csv");
            config.getTables().put("ref.Currency", currencyCfg);

            TableConfig customerCfg = new TableConfig();
            customerCfg.setMode(TableMode.GENERATE);
            customerCfg.setRows(12);
            ColumnRuleConfig codeRule = new ColumnRuleConfig();
            codeRule.setType(GeneratorType.SEQUENCE);
            codeRule.setStart(100001L);
            codeRule.setFormat("C%08d");
            customerCfg.getColumns().put("CustomerCode", codeRule);

            ColumnRuleConfig nameRule = new ColumnRuleConfig();
            nameRule.setType(GeneratorType.CODE_SET);
            nameRule.setValues(List.of(
                    new ColumnRuleConfig.WeightedValue("田中 太郎 🚀🎉", 50),
                    new ColumnRuleConfig.WeightedValue("Müller & O'Brien 日本語", 50)
            ));
            customerCfg.getColumns().put("FullName", nameRule);

            // Guarantee both Unicode emoji/CJK customer names deterministically appear in dbo.Customer
            TableConfig.ScenarioConfig cjkScenario = new TableConfig.ScenarioConfig();
            cjkScenario.setName("unicode-cjk-emoji");
            cjkScenario.setCount(2);
            ColumnRuleConfig cjkConst = new ColumnRuleConfig();
            cjkConst.setType(GeneratorType.CONSTANT);
            cjkConst.setConstantValue("田中 太郎 🚀🎉");
            cjkScenario.getColumnOverrides().put("FullName", cjkConst);

            TableConfig.ScenarioConfig diacriticScenario = new TableConfig.ScenarioConfig();
            diacriticScenario.setName("unicode-diacritic-quote");
            diacriticScenario.setCount(2);
            ColumnRuleConfig diacriticConst = new ColumnRuleConfig();
            diacriticConst.setType(GeneratorType.CONSTANT);
            diacriticConst.setConstantValue("Müller & O'Brien 日本語");
            diacriticScenario.getColumnOverrides().put("FullName", diacriticConst);
            customerCfg.setScenarios(List.of(cjkScenario, diacriticScenario));

            ColumnRuleConfig statusRule = new ColumnRuleConfig();
            statusRule.setType(GeneratorType.CODE_SET);
            statusRule.setValues(List.of(
                    new ColumnRuleConfig.WeightedValue("ACTIVE", 70),
                    new ColumnRuleConfig.WeightedValue("INACTIVE", 20),
                    new ColumnRuleConfig.WeightedValue("SUSPENDED", 10)
            ));
            customerCfg.getColumns().put("Status", statusRule);

            ColumnRuleConfig createdAtRule = new ColumnRuleConfig();
            createdAtRule.setType(GeneratorType.RANGE);
            createdAtRule.setStartDate("2025-01-01");
            createdAtRule.setEndDate("2026-10-01");
            customerCfg.getColumns().put("CreatedAt", createdAtRule);
            config.getTables().put("dbo.Customer", customerCfg);

            TableConfig orderCfg = new TableConfig();
            orderCfg.setMode(TableMode.GENERATE);
            orderCfg.setRows(24);
            ColumnRuleConfig qtyRule = new ColumnRuleConfig();
            qtyRule.setType(GeneratorType.RANGE);
            qtyRule.setMin(new BigDecimal("1"));
            qtyRule.setMax(new BigDecimal("20"));
            orderCfg.getColumns().put("Quantity", qtyRule);

            ColumnRuleConfig priceRule = new ColumnRuleConfig();
            priceRule.setType(GeneratorType.RANGE);
            priceRule.setMin(new BigDecimal("10.00"));
            priceRule.setMax(new BigDecimal("500.00"));
            priceRule.setScale(2);
            orderCfg.getColumns().put("UnitPrice", priceRule);
            config.getTables().put("dbo.SalesOrder", orderCfg);

            Path sqlDir = tempDir.resolve("mssql-sql");
            QualityReport report;
            try (SqlScriptExporter exporter = new SqlScriptExporter(sqlDir, DialectType.SQL_SERVER, true, 10)) {
                report = new SyntheticDataGenerator().generate(
                        schema, config, exporter, tempDir, ExistingKeyProvider.EMPTY);
            }
            assertThat(report.allForeignKeysVerified()).isTrue();

            String generatedSql = Files.readString(sqlDir.resolve("seed.sql"), StandardCharsets.UTF_8);
            assertThat(generatedSql)
                    .contains("SET IDENTITY_INSERT [dbo].[Customer] ON;")
                    .contains("SET IDENTITY_INSERT [dbo].[Customer] OFF;")
                    .contains("SET IDENTITY_INSERT [dbo].[SalesOrder] ON;")
                    .contains("SET IDENTITY_INSERT [dbo].[SalesOrder] OFF;")
                    .contains("[dbo].[Customer]")
                    .contains("[ref].[Currency]")
                    .contains("N'田中 太郎 🚀🎉'")
                    .contains("N'Japanese Yen 日本語 🚀'");

            // Create isolated test database so dbo introspection contains only our schema tables
            try (Connection masterConn = DriverManager.getConnection(
                    mssql.getJdbcUrl(), mssql.getUsername(), mssql.getPassword());
                 Statement st = masterConn.createStatement()) {
                st.execute("IF DB_ID(N'sdg_it') IS NULL CREATE DATABASE [sdg_it]");
            }

            String dbJdbcUrl = withSqlServerDatabase(mssql.getJdbcUrl(), "sdg_it");
            try (Connection conn = DriverManager.getConnection(dbJdbcUrl, mssql.getUsername(), mssql.getPassword())) {
                try (Statement st = conn.createStatement()) {
                    st.execute("IF NOT EXISTS (SELECT 1 FROM sys.schemas WHERE name = N'ref') EXEC(N'CREATE SCHEMA [ref]')");
                    for (String batch : rawDdl.split("(?im)^\\s*GO\\s*$")) {
                        String trimmed = batch.trim();
                        if (!trimmed.isEmpty()) {
                            st.execute(trimmed);
                        }
                    }
                    for (String stmtSql : splitStandardSql(generatedSql)) {
                        st.execute(stmtSql);
                    }
                }

                // Verify exact row counts
                assertThat(queryLong(conn, "SELECT COUNT(*) FROM [ref].[Currency]")).isEqualTo(4L);
                assertThat(queryLong(conn, "SELECT COUNT(*) FROM [dbo].[Customer]")).isEqualTo(12L);
                assertThat(queryLong(conn, "SELECT COUNT(*) FROM [dbo].[SalesOrder]")).isEqualTo(24L);

                // Verify PERSISTED computed column [LineTotal] = Quantity * UnitPrice
                assertThat(queryLong(conn, """
                        SELECT COUNT(*) FROM [dbo].[SalesOrder]
                        WHERE [LineTotal] <> [Quantity] * [UnitPrice]
                        """)).isZero();

                // Verify lossless Unicode emoji & CJK round-trip (no '?' replacement corruption)
                List<String> currencyNames = queryStrings(conn, "SELECT [CurrencyName] FROM [ref].[Currency]");
                assertThat(currencyNames).contains("Japanese Yen 日本語 🚀", "US Dollar 💵", "Euro €");

                List<String> customerNames = queryStrings(conn, "SELECT DISTINCT [FullName] FROM [dbo].[Customer]");
                assertThat(customerNames)
                        .containsExactlyInAnyOrder("田中 太郎 🚀🎉", "Müller & O'Brien 日本語");

                // Verify live JdbcSchemaIntrospector on SQL Server 2022
                SchemaModel live = new JdbcSchemaIntrospector()
                        .introspect(conn, DialectType.SQL_SERVER, List.of("dbo", "ref"));
                Set<String> liveTableNames = live.allTables().stream()
                        .map(t -> t.id().sqlName().toLowerCase(Locale.ROOT))
                        .collect(Collectors.toSet());
                assertThat(liveTableNames).containsExactlyInAnyOrder("ref.currency", "dbo.customer", "dbo.salesorder");

                TableDef liveCustomer = live.findTable("dbo.Customer").orElseThrow();
                assertThat(liveCustomer.primaryKeyColumns()).containsExactly("CustomerId");
                assertThat(liveCustomer.findColumn("CustomerId").map(ColumnDef::identity)).contains(true);

                TableDef liveOrder = live.findTable("dbo.SalesOrder").orElseThrow();
                assertThat(liveOrder.primaryKeyColumns()).containsExactly("OrderId");
                assertThat(liveOrder.findColumn("OrderId").map(ColumnDef::identity)).contains(true);
                assertThat(liveOrder.findColumn("LineTotal").map(ColumnDef::computed)).contains(true);
                assertThat(liveOrder.foreignKeys()).hasSize(2);
            }
        }
    }

    @Nested
    @Tag("enterprise-db")
    @Testcontainers
    class OracleRealDbTests {

        @Container
        private final OracleContainer oracle = new OracleContainer("gvenzl/oracle-free:23-slim-faststart");

        private record OracleEmployeeRow(
                BigDecimal empId,
                BigDecimal deptId,
                String fullName,
                BigDecimal salary,
                LocalDate hiredOn
        ) {}

        @Test
        void generatesAndLoadsParentChildSchemaViaSqlScriptAndJdbcBatchWithIntrospection(@TempDir Path tempDir) throws Exception {
            String oracleDdl = """
                    CREATE TABLE DEPARTMENTS (
                        DEPT_ID   NUMBER(10) PRIMARY KEY,
                        DEPT_CODE VARCHAR2(16) NOT NULL UNIQUE,
                        DEPT_NAME VARCHAR2(80) NOT NULL,
                        STATUS    VARCHAR2(12) NOT NULL CHECK (STATUS IN ('ACTIVE', 'INACTIVE'))
                    );
                    CREATE TABLE EMPLOYEES (
                        EMP_ID    NUMBER(10) PRIMARY KEY,
                        DEPT_ID   NUMBER(10) NOT NULL,
                        FULL_NAME VARCHAR2(100) NOT NULL,
                        SALARY    NUMBER(10, 2) NOT NULL CHECK (SALARY BETWEEN 30000.00 AND 500000.00),
                        HIRED_ON  DATE NOT NULL,
                        CONSTRAINT FK_EMP_DEPT FOREIGN KEY (DEPT_ID) REFERENCES DEPARTMENTS (DEPT_ID)
                    );
                    """;

            SchemaModel schema = new DdlSchemaParser().parse(oracleDdl, DialectType.ORACLE);

            // Deterministic seed data so we can assert exact readback parity across both SQL script and JDBC Batch
            Path deptsCsv = tempDir.resolve("departments.csv");
            Files.writeString(deptsCsv, """
                    DEPT_ID,DEPT_CODE,DEPT_NAME,STATUS
                    10,ENG,"Engineering & R&D",ACTIVE
                    20,FIN,"Finance 'Global'",ACTIVE
                    30,OPS,"Operations 日本語",INACTIVE
                    """, StandardCharsets.UTF_8);

            Path empsCsv = tempDir.resolve("employees.csv");
            Files.writeString(empsCsv, """
                    EMP_ID,DEPT_ID,FULL_NAME,SALARY,HIRED_ON
                    1001,10,"Alice O'Connor",145250.50,2024-03-15
                    1002,10,"Kenji Sato 日本語",182000.00,2025-07-01
                    1003,20,"Maria Silva",98500.75,2023-11-20
                    1004,30,"Jordan Lee",64000.00,2026-01-10
                    """, StandardCharsets.UTF_8);

            List<OracleEmployeeRow> expectedEmps = List.of(
                    new OracleEmployeeRow(new BigDecimal("1001"), new BigDecimal("10"), "Alice O'Connor",
                            new BigDecimal("145250.50"), LocalDate.of(2024, 3, 15)),
                    new OracleEmployeeRow(new BigDecimal("1002"), new BigDecimal("10"), "Kenji Sato 日本語",
                            new BigDecimal("182000.00"), LocalDate.of(2025, 7, 1)),
                    new OracleEmployeeRow(new BigDecimal("1003"), new BigDecimal("20"), "Maria Silva",
                            new BigDecimal("98500.75"), LocalDate.of(2023, 11, 20)),
                    new OracleEmployeeRow(new BigDecimal("1004"), new BigDecimal("30"), "Jordan Lee",
                            new BigDecimal("64000.00"), LocalDate.of(2026, 1, 10))
            );

            ProjectConfig config = new ProjectConfig();
            config.setName("oracle-it");
            config.setDialect(DialectType.ORACLE);
            config.setSeed(2026L);

            TableConfig deptCfg = new TableConfig();
            deptCfg.setMode(TableMode.SEED_FILE);
            deptCfg.setSeedFile("departments.csv");
            config.getTables().put("DEPARTMENTS", deptCfg);

            TableConfig empCfg = new TableConfig();
            empCfg.setMode(TableMode.SEED_FILE);
            empCfg.setSeedFile("employees.csv");
            config.getTables().put("EMPLOYEES", empCfg);

            SyntheticDataGenerator generator = new SyntheticDataGenerator();
            GenerationPlan plan = new DependencyPlanner().plan(schema, config);

            // Generate SQL script
            Path sqlDir = tempDir.resolve("oracle-sql");
            try (SqlScriptExporter sqlExporter = new SqlScriptExporter(sqlDir, DialectType.ORACLE, true, 2)) {
                generator.generate(schema, config, sqlExporter, tempDir, ExistingKeyProvider.EMPTY);
            }
            String generatedSql = Files.readString(sqlDir.resolve("seed.sql"), StandardCharsets.UTF_8);
            assertThat(generatedSql)
                    .contains("INSERT INTO \"DEPARTMENTS\"")
                    .contains("INSERT INTO \"EMPLOYEES\"")
                    .contains("COMMIT;");

            try (Connection conn = DriverManager.getConnection(
                    oracle.getJdbcUrl(), oracle.getUsername(), oracle.getPassword())) {
                // Create tables on live Oracle 23ai
                try (Statement st = conn.createStatement()) {
                    for (String ddlStmt : splitStandardSql(oracleDdl)) {
                        st.execute(ddlStmt);
                    }
                }

                // 1. Load via generated SQL script (using manual commit mode matching SQL*Plus / SQLcl)
                conn.setAutoCommit(false);
                try (Statement st = conn.createStatement()) {
                    for (String stmtSql : splitStandardSql(generatedSql)) {
                        st.execute(stmtSql);
                    }
                }
                conn.commit();
                conn.setAutoCommit(true);

                assertThat(queryLong(conn, "SELECT COUNT(*) FROM DEPARTMENTS")).isEqualTo(3L);
                assertOracleEmployeesEqual(readOracleEmployees(conn), expectedEmps);

                // 2. Load via JdbcBatchExporter (CLEAN_AND_LOAD) and verify exact readback
                try (JdbcBatchExporter batchExporter = new JdbcBatchExporter(
                        conn, oracle.getJdbcUrl(), config, DialectType.ORACLE, plan,
                        JdbcBatchExporter.LoadMode.CLEAN_AND_LOAD, false, tempDir.resolve("manifests-oracle"), null)) {
                    batchExporter.setBulkLoadOptions(BulkLoadOptions.jdbcBatch());
                    generator.generate(schema, config, batchExporter, tempDir, ExistingKeyProvider.EMPTY);
                }

                assertThat(queryLong(conn, "SELECT COUNT(*) FROM DEPARTMENTS")).isEqualTo(3L);
                assertOracleEmployeesEqual(readOracleEmployees(conn), expectedEmps);

                // 3. Verify live JdbcSchemaIntrospector against Oracle Free 23ai
                String ownerSchema = oracle.getUsername().toUpperCase(Locale.ROOT);
                SchemaModel live = new JdbcSchemaIntrospector()
                        .introspect(conn, DialectType.ORACLE, List.of(ownerSchema));

                TableDef liveDept = live.findTable("DEPARTMENTS").orElseThrow();
                TableDef liveEmp = live.findTable("EMPLOYEES").orElseThrow();

                assertThat(liveDept.primaryKeyColumns()).containsExactly("DEPT_ID");
                assertThat(liveDept.columns())
                        .extracting(ColumnDef::name)
                        .containsExactly("DEPT_ID", "DEPT_CODE", "DEPT_NAME", "STATUS");

                assertThat(liveEmp.primaryKeyColumns()).containsExactly("EMP_ID");
                assertThat(liveEmp.columns())
                        .extracting(ColumnDef::name)
                        .containsExactly("EMP_ID", "DEPT_ID", "FULL_NAME", "SALARY", "HIRED_ON");
                assertThat(liveEmp.foreignKeys()).hasSize(1);
                assertThat(liveEmp.foreignKeys().getFirst().sourceColumns()).containsExactly("DEPT_ID");
                assertThat(liveEmp.foreignKeys().getFirst().targetTable().name()).isEqualToIgnoringCase("DEPARTMENTS");
            }
        }

        private List<OracleEmployeeRow> readOracleEmployees(Connection conn) throws SQLException {
            List<OracleEmployeeRow> rows = new ArrayList<>();
            try (Statement st = conn.createStatement();
                 ResultSet rs = st.executeQuery(
                         "SELECT EMP_ID, DEPT_ID, FULL_NAME, SALARY, HIRED_ON FROM EMPLOYEES ORDER BY EMP_ID")) {
                while (rs.next()) {
                    java.sql.Date hired = rs.getDate("HIRED_ON");
                    rows.add(new OracleEmployeeRow(
                            rs.getBigDecimal("EMP_ID"),
                            rs.getBigDecimal("DEPT_ID"),
                            rs.getString("FULL_NAME"),
                            rs.getBigDecimal("SALARY"),
                            hired != null ? hired.toLocalDate() : null
                    ));
                }
            }
            return rows;
        }

        private void assertOracleEmployeesEqual(List<OracleEmployeeRow> actual, List<OracleEmployeeRow> expected) {
            assertThat(actual).hasSameSizeAs(expected);
            for (int i = 0; i < expected.size(); i++) {
                OracleEmployeeRow a = actual.get(i);
                OracleEmployeeRow e = expected.get(i);
                assertThat(a.empId()).isEqualByComparingTo(e.empId());
                assertThat(a.deptId()).isEqualByComparingTo(e.deptId());
                assertThat(a.fullName()).isEqualTo(e.fullName());
                assertThat(a.salary()).isEqualByComparingTo(e.salary());
                assertThat(a.hiredOn()).isEqualTo(e.hiredOn());
            }
        }
    }

    private static long queryLong(Connection conn, String sql) throws SQLException {
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            assertThat(rs.next()).isTrue();
            return rs.getLong(1);
        }
    }

    private static List<String> queryStrings(Connection conn, String sql) throws SQLException {
        List<String> values = new ArrayList<>();
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            while (rs.next()) {
                values.add(rs.getString(1));
            }
        }
        return values;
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
                if (c == '\n') {
                    inLineComment = false;
                }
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
                if (!trimmed.isEmpty()) {
                    statements.add(trimmed);
                }
                cur.setLength(0);
                continue;
            }
            cur.append(c);
        }
        String tail = cur.toString().trim();
        if (!tail.isEmpty()) {
            statements.add(tail);
        }
        return statements;
    }

    private static Path resolveRepoPath(String relative) {
        Path direct = Path.of(relative).toAbsolutePath().normalize();
        if (Files.exists(direct)) {
            return direct;
        }
        Path parent = Path.of("..").resolve(relative).toAbsolutePath().normalize();
        if (Files.exists(parent)) {
            return parent;
        }
        throw new IllegalStateException("Could not locate repository path: " + relative);
    }
}
