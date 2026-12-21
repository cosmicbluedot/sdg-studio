package dev.sdg.it;

import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.ProjectConfigLoader;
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
import dev.sdg.core.schema.ForeignKeyDef;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.schema.TableDef;
import dev.sdg.exporters.BulkLoadOptions;
import dev.sdg.exporters.BulkLoadReport;
import dev.sdg.exporters.JdbcBatchExporter;
import dev.sdg.exporters.PostgresCopyBulkWriter;
import dev.sdg.exporters.SqlScriptExporter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLWarning;
import java.sql.Statement;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Real PostgreSQL 17 integration tests verifying:
 * <ol>
 *   <li>Bundled example schemas ({@code ecommerce-postgres} &amp; {@code enterprise-invariants}) SQL round-trip with zero transaction warnings</li>
 *   <li>Byte-exact hostile value round-trip across SQL scripts, JDBC batch, and native PostgreSQL {@code COPY FROM STDIN}</li>
 *   <li>Live {@link JdbcSchemaIntrospector} parity against {@link DdlSchemaParser}</li>
 * </ol>
 */
@Testcontainers
class PostgresRealDbIT {

    @Container
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:17-alpine");

    private record HostilePayloadRow(
            int id,
            String label,
            String note,
            BigDecimal amount,
            LocalDate createdOn,
            LocalDateTime createdAt,
            boolean active
    ) {}

    @Test
    void examplesSqlScriptRoundTripProducesZeroTransactionWarningsAndHoldsAllConstraints(@TempDir Path tempDir) throws Exception {
        DdlSchemaParser ddlParser = new DdlSchemaParser();
        ProjectConfigLoader configLoader = new ProjectConfigLoader();
        SyntheticDataGenerator generator = new SyntheticDataGenerator();

        // 1. examples/ecommerce-postgres (4 tables in schema shop)
        Path ecomDir = resolveRepoPath("examples/ecommerce-postgres");
        Path ecomSchemaPath = ecomDir.resolve("schema.sql");
        SchemaModel ecomSchema = ddlParser.parseFiles(List.of(ecomSchemaPath), DialectType.POSTGRESQL);
        ProjectConfig ecomConfig = configLoader.load(ecomDir.resolve("sdg-project.yaml"));
        ecomConfig.setSeed(2026L);

        Path ecomOut = tempDir.resolve("ecom-sql");
        QualityReport ecomReport;
        try (SqlScriptExporter exporter = new SqlScriptExporter(ecomOut, DialectType.POSTGRESQL, true, 100)) {
            ecomReport = generator.generate(ecomSchema, ecomConfig, exporter, ecomDir, ExistingKeyProvider.EMPTY);
        }
        assertThat(ecomReport.allForeignKeysVerified()).isTrue();
        Map<String, Long> ecomExpected = expectedRowsByTable(ecomReport);

        String ecomDdl = Files.readString(ecomSchemaPath, StandardCharsets.UTF_8);
        String ecomSeedSql = Files.readString(ecomOut.resolve("seed.sql"), StandardCharsets.UTF_8);

        try (Connection conn = openConnection()) {
            executeSql(conn, "DROP SCHEMA IF EXISTS shop CASCADE", false);
            for (String ddlStmt : splitStandardSql(ecomDdl)) {
                executeSql(conn, ddlStmt, false);
            }
            for (String stmtSql : splitStandardSql(ecomSeedSql)) {
                executeSql(conn, stmtSql, true);
            }

            assertThat(queryLong(conn, "SELECT COUNT(*) FROM shop.categories"))
                    .isEqualTo(5L)
                    .isEqualTo(ecomExpected.get("shop.categories"));
            assertThat(queryLong(conn, "SELECT COUNT(*) FROM shop.customers"))
                    .isEqualTo(200L)
                    .isEqualTo(ecomExpected.get("shop.customers"));
            assertThat(queryLong(conn, "SELECT COUNT(*) FROM shop.orders"))
                    .isGreaterThan(0L)
                    .isEqualTo(ecomExpected.get("shop.orders"));
            assertThat(queryLong(conn, "SELECT COUNT(*) FROM shop.activity_notes"))
                    .isEqualTo(150L)
                    .isEqualTo(ecomExpected.get("shop.activity_notes"));

            // Verify filtered FK (orders only reference ACTIVE customers), computed totals, and polymorphic FKs
            assertThat(queryLong(conn, """
                    SELECT COUNT(*) FROM shop.orders o
                    JOIN shop.customers c ON c.customer_id = o.customer_id
                    WHERE c.status <> 'ACTIVE'
                    """)).isZero();
            assertThat(queryLong(conn, """
                    SELECT COUNT(*) FROM shop.orders
                    WHERE total_amount <> ROUND(quantity * unit_price, 2)
                    """)).isZero();
            assertThat(queryLong(conn, """
                    SELECT COUNT(*) FROM shop.activity_notes n
                    WHERE (n.entity_type = 'CUSTOMER' AND NOT EXISTS (SELECT 1 FROM shop.customers c WHERE c.customer_id = n.entity_id))
                       OR (n.entity_type = 'ORDER' AND NOT EXISTS (SELECT 1 FROM shop.orders o WHERE o.order_id = n.entity_id))
                    """)).isZero();
        }

        // 2. examples/enterprise-invariants (9 tables in schema public, incl. self-ref org hierarchy & rollup UPDATEs)
        Path invDir = resolveRepoPath("examples/enterprise-invariants");
        Path invSchemaPath = invDir.resolve("schema.sql");
        SchemaModel invSchema = ddlParser.parseFiles(List.of(invSchemaPath), DialectType.POSTGRESQL);
        ProjectConfig invConfig = configLoader.load(invDir.resolve("sdg-project.yaml"));
        invConfig.setSeed(2026L);

        Path invOut = tempDir.resolve("inv-sql");
        QualityReport invReport;
        try (SqlScriptExporter exporter = new SqlScriptExporter(invOut, DialectType.POSTGRESQL, true, 100)) {
            invReport = generator.generate(invSchema, invConfig, exporter, invDir, ExistingKeyProvider.EMPTY);
        }
        assertThat(invReport.allForeignKeysVerified()).isTrue();
        assertThat(invReport.allAssertionsPassed()).isTrue();
        Map<String, Long> invExpected = expectedRowsByTable(invReport);

        String invDdl = Files.readString(invSchemaPath, StandardCharsets.UTF_8);
        String invSeedSql = Files.readString(invOut.resolve("seed.sql"), StandardCharsets.UTF_8);

        List<String> invTables = List.of(
                "public.service_plans",
                "public.organizations",
                "public.workspace_seats",
                "public.subscription_events",
                "public.cost_allocations",
                "public.entitlements",
                "public.bank_accounts",
                "public.payment_cards",
                "public.settlements"
        );

        try (Connection conn = openConnection()) {
            executeSql(conn, "DROP SCHEMA IF EXISTS public CASCADE", false);
            executeSql(conn, "CREATE SCHEMA public", false);
            for (String ddlStmt : splitStandardSql(invDdl)) {
                executeSql(conn, ddlStmt, false);
            }
            for (String stmtSql : splitStandardSql(invSeedSql)) {
                executeSql(conn, stmtSql, true);
            }

            for (String table : invTables) {
                long actual = queryLong(conn, "SELECT COUNT(*) FROM " + table);
                assertThat(actual)
                        .as("Row count for %s", table)
                        .isGreaterThan(0L)
                        .isEqualTo(invExpected.get(table));
            }
        }
    }

    @Test
    void byteExactHostileRoundTripAcrossSqlScriptJdbcBatchAndPostgresCopy(@TempDir Path tempDir) throws Exception {
        String ddl = """
                CREATE SCHEMA IF NOT EXISTS hostile_rt;
                CREATE TABLE hostile_rt.payloads (
                    id         INTEGER PRIMARY KEY,
                    label      VARCHAR(200) NOT NULL,
                    note       TEXT NULL,
                    amount     DECIMAL(14, 4) NOT NULL,
                    created_on DATE NOT NULL,
                    created_at TIMESTAMP NOT NULL,
                    active     BOOLEAN NOT NULL
                );
                """;

        List<HostilePayloadRow> expectedRows = List.of(
                new HostilePayloadRow(1, "O'Brien's \"quoted\" label", "single ' and double '' quotes",
                        new BigDecimal("12345.6789"), LocalDate.of(2026, 1, 15), LocalDateTime.of(2026, 1, 15, 8, 5, 9), true),
                new HostilePayloadRow(2, "C:\\Users\\admin\\path\\", "backslashes \\\\ and 'quote'",
                        new BigDecimal("0.0001"), LocalDate.of(2026, 2, 28), LocalDateTime.of(2026, 2, 28, 23, 59, 59), false),
                new HostilePayloadRow(3, "double ''single'' quotes", "'''triple'''",
                        new BigDecimal("-1234.5600"), LocalDate.of(2025, 12, 31), LocalDateTime.of(2025, 12, 31, 0, 0, 0), true),
                new HostilePayloadRow(4, "emoji 🚀🎉 launch", "🚀🎉🔥💯",
                        new BigDecimal("9999999999.9999"), LocalDate.of(2026, 6, 15), LocalDateTime.of(2026, 6, 15, 12, 34, 56), true),
                new HostilePayloadRow(5, "日本語 テスト 東京", "漢字・ひらがな・カタカナ 🚀",
                        new BigDecimal("42.0000"), LocalDate.of(2026, 7, 4), LocalDateTime.of(2026, 7, 4, 9, 10, 11), false),
                new HostilePayloadRow(6, "  padded  ", "   leading and trailing   ",
                        new BigDecimal("100.2500"), LocalDate.of(2026, 8, 20), LocalDateTime.of(2026, 8, 20, 16, 45, 30), true),
                new HostilePayloadRow(7, "null-note-extreme", null,
                        new BigDecimal("9999999999.9999"), LocalDate.of(2026, 12, 21), LocalDateTime.of(2026, 12, 21, 14, 30, 45), false)
        );

        Path seedCsv = tempDir.resolve("hostile_payloads.csv");
        Files.writeString(seedCsv, buildRfc4180Csv(expectedRows), StandardCharsets.UTF_8);

        SchemaModel schema = new DdlSchemaParser().parse(ddl, DialectType.POSTGRESQL);
        ProjectConfig config = new ProjectConfig();
        config.setName("pg-hostile-rt");
        config.setDialect(DialectType.POSTGRESQL);
        config.setSeed(2026L);
        TableConfig tc = new TableConfig();
        tc.setMode(TableMode.SEED_FILE);
        tc.setSeedFile("hostile_payloads.csv");
        config.getTables().put("hostile_rt.payloads", tc);

        SyntheticDataGenerator generator = new SyntheticDataGenerator();
        GenerationPlan plan = new DependencyPlanner().plan(schema, config);

        try (Connection conn = openConnection()) {
            executeSql(conn, "DROP SCHEMA IF EXISTS hostile_rt CASCADE", false);
            for (String ddlStmt : splitStandardSql(ddl)) {
                executeSql(conn, ddlStmt, false);
            }

            // (a) Generated SQL Script via SqlScriptExporter
            Path sqlDir = tempDir.resolve("hostile-sql");
            try (SqlScriptExporter sqlExporter = new SqlScriptExporter(sqlDir, DialectType.POSTGRESQL, true, 3)) {
                generator.generate(schema, config, sqlExporter, tempDir, ExistingKeyProvider.EMPTY);
            }
            String generatedSql = Files.readString(sqlDir.resolve("seed.sql"), StandardCharsets.UTF_8);
            for (String stmtSql : splitStandardSql(generatedSql)) {
                executeSql(conn, stmtSql, true);
            }
            assertThat(readHostileRows(conn)).containsExactlyElementsOf(expectedRows);

            // (b) Direct JDBC Batch via JdbcBatchExporter
            try (JdbcBatchExporter batchExporter = new JdbcBatchExporter(
                    conn, postgres.getJdbcUrl(), config, DialectType.POSTGRESQL, plan,
                    JdbcBatchExporter.LoadMode.CLEAN_AND_LOAD, false, tempDir.resolve("manifests-batch"), null)) {
                batchExporter.setBulkLoadOptions(BulkLoadOptions.jdbcBatch());
                generator.generate(schema, config, batchExporter, tempDir, ExistingKeyProvider.EMPTY);
            }
            assertThat(readHostileRows(conn)).containsExactlyElementsOf(expectedRows);

            // (c) Native PostgreSQL COPY FROM STDIN via PostgresCopyBulkWriter
            executeSql(conn, "TRUNCATE TABLE hostile_rt.payloads", false);
            PostgresCopyBulkWriter copyWriter = PostgresCopyBulkWriter.tryCreate(conn, 500, null);
            assertThat(copyWriter)
                    .as("PostgresCopyBulkWriter must unwrap PGConnection on real pgjdbc connection")
                    .isNotNull();
            assertThat(copyWriter.loaderName()).isEqualTo(BulkLoadReport.LOADER_PG_COPY);
            try (PostgresCopyBulkWriter writer = copyWriter) {
                generator.generate(schema, config, writer, tempDir, ExistingKeyProvider.EMPTY);
            }
            assertThat(readHostileRows(conn)).containsExactlyElementsOf(expectedRows);
        }
    }

    @Test
    void liveIntrospectionParityMatchesDdlSchemaParser() throws Exception {
        Path ecomSchemaPath = resolveRepoPath("examples/ecommerce-postgres/schema.sql");
        SchemaModel ddlSchema = new DdlSchemaParser().parseFiles(List.of(ecomSchemaPath), DialectType.POSTGRESQL);
        String ecomDdl = Files.readString(ecomSchemaPath, StandardCharsets.UTF_8);

        try (Connection conn = openConnection()) {
            executeSql(conn, "DROP SCHEMA IF EXISTS shop CASCADE", false);
            for (String ddlStmt : splitStandardSql(ecomDdl)) {
                executeSql(conn, ddlStmt, false);
            }

            SchemaModel liveSchema = new JdbcSchemaIntrospector()
                    .introspect(conn, DialectType.POSTGRESQL, List.of("shop"));

            Set<String> ddlTableNames = ddlSchema.allTables().stream()
                    .map(t -> t.id().sqlName().toLowerCase(Locale.ROOT))
                    .collect(Collectors.toSet());
            Set<String> liveTableNames = liveSchema.allTables().stream()
                    .map(t -> t.id().sqlName().toLowerCase(Locale.ROOT))
                    .collect(Collectors.toSet());
            assertThat(liveTableNames).isEqualTo(ddlTableNames);

            for (TableDef ddlTable : ddlSchema.allTables()) {
                TableDef liveTable = liveSchema.findTable(ddlTable.id())
                        .orElseThrow(() -> new AssertionError("Missing live table: " + ddlTable.id()));

                List<String> ddlCols = ddlTable.columns().stream()
                        .map(c -> c.name().toLowerCase(Locale.ROOT)).toList();
                List<String> liveCols = liveTable.columns().stream()
                        .map(c -> c.name().toLowerCase(Locale.ROOT)).toList();
                assertThat(liveCols).as("Columns for %s", ddlTable.id()).isEqualTo(ddlCols);

                List<String> ddlPk = ddlTable.primaryKeyColumns().stream()
                        .map(c -> c.toLowerCase(Locale.ROOT)).toList();
                List<String> livePk = liveTable.primaryKeyColumns().stream()
                        .map(c -> c.toLowerCase(Locale.ROOT)).toList();
                assertThat(livePk).as("Primary key for %s", ddlTable.id()).isEqualTo(ddlPk);

                Set<String> ddlFks = canonicalFkSignatures(ddlTable.foreignKeys());
                Set<String> liveFks = canonicalFkSignatures(liveTable.foreignKeys());
                assertThat(liveFks).as("Foreign keys for %s", ddlTable.id()).isEqualTo(ddlFks);
            }
        }
    }

    private Connection openConnection() throws SQLException {
        return DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
    }

    private static void executeSql(Connection conn, String sql, boolean assertZeroWarnings) throws SQLException {
        try (Statement stmt = conn.createStatement()) {
            stmt.clearWarnings();
            conn.clearWarnings();
            stmt.execute(sql);
            if (assertZeroWarnings) {
                SQLWarning stmtWarn = stmt.getWarnings();
                SQLWarning connWarn = conn.getWarnings();
                assertThat((Object) stmtWarn)
                        .as("Expected zero Statement SQLWarnings for: %s", sql)
                        .isNull();
                assertThat((Object) connWarn)
                        .as("Expected zero Connection SQLWarnings for: %s", sql)
                        .isNull();
            }
        }
    }

    private static long queryLong(Connection conn, String sql) throws SQLException {
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            assertThat(rs.next()).isTrue();
            return rs.getLong(1);
        }
    }

    private static List<HostilePayloadRow> readHostileRows(Connection conn) throws SQLException {
        List<HostilePayloadRow> rows = new ArrayList<>();
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(
                     "SELECT id, label, note, amount, created_on, created_at, active FROM hostile_rt.payloads ORDER BY id")) {
            while (rs.next()) {
                rows.add(new HostilePayloadRow(
                        rs.getInt("id"),
                        rs.getString("label"),
                        rs.getString("note"),
                        rs.getBigDecimal("amount"),
                        rs.getObject("created_on", LocalDate.class),
                        rs.getObject("created_at", LocalDateTime.class),
                        rs.getBoolean("active")
                ));
            }
        }
        return rows;
    }

    private static String buildRfc4180Csv(List<HostilePayloadRow> rows) {
        StringBuilder sb = new StringBuilder("id,label,note,amount,created_on,created_at,active\n");
        for (HostilePayloadRow r : rows) {
            sb.append(r.id()).append(',')
                    .append(quoteCsv(r.label())).append(',')
                    .append(r.note() == null ? "" : quoteCsv(r.note())).append(',')
                    .append(r.amount().toPlainString()).append(',')
                    .append(r.createdOn()).append(',')
                    .append(r.createdAt()).append(',')
                    .append(r.active()).append('\n');
        }
        return sb.toString();
    }

    private static String quoteCsv(String value) {
        return "\"" + value.replace("\"", "\"\"") + "\"";
    }

    private static Map<String, Long> expectedRowsByTable(QualityReport report) {
        Map<String, Long> map = new LinkedHashMap<>();
        for (QualityReport.TableQualityStats t : report.tables()) {
            map.put(t.table(), t.rowsGenerated());
        }
        return map;
    }

    private static Set<String> canonicalFkSignatures(List<ForeignKeyDef> fks) {
        return fks.stream()
                .map(fk -> String.join(",", fk.sourceColumns()).toLowerCase(Locale.ROOT)
                        + "->" + fk.targetTable().sqlName().toLowerCase(Locale.ROOT)
                        + "(" + String.join(",", fk.targetColumns()).toLowerCase(Locale.ROOT) + ")")
                .collect(Collectors.toSet());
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
