package dev.sdg.it;

import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.TableConfig;
import dev.sdg.core.config.TableMode;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.generator.ExistingKeyProvider;
import dev.sdg.core.generator.GeneratedRow;
import dev.sdg.core.generator.SyntheticDataGenerator;
import dev.sdg.core.parser.DdlSchemaParser;
import dev.sdg.core.parser.JdbcSchemaIntrospector;
import dev.sdg.core.planner.DependencyPlanner;
import dev.sdg.core.planner.GenerationPlan;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.schema.TableDef;
import dev.sdg.exporters.BulkLoadMode;
import dev.sdg.exporters.BulkLoadOptions;
import dev.sdg.exporters.BulkLoadReport;
import dev.sdg.exporters.JdbcBatchExporter;
import dev.sdg.exporters.MySqlLoadDataBulkWriter;
import dev.sdg.exporters.SqlScriptExporter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Real MySQL 8.4 integration tests verifying:
 * <ol>
 *   <li>SQL-injection immunity against backslash+quote payloads on {@code allowMultiQueries=true} and byte-exact UTF-8 emoji/CJK round-trip</li>
 *   <li>{@link JdbcBatchExporter}, in-memory {@link MySqlLoadDataBulkWriter} ({@code LOAD DATA LOCAL INFILE}), and live {@link JdbcSchemaIntrospector}</li>
 * </ol>
 */
@Testcontainers
class MySqlRealDbIT {

    @Container
    static final MySQLContainer mysql = new MySQLContainer("mysql:8.4")
            .withCommand("--local-infile=1");

    private record NoteRow(int id, String body, String opt) {}

    @Test
    void sqlInjectionImmunityAndUtf8EmojiByteExactRoundTrip(@TempDir Path tempDir) throws Exception {
        String notesDdl = """
                CREATE TABLE notes (
                    id   INT PRIMARY KEY,
                    body VARCHAR(255) NOT NULL,
                    opt  VARCHAR(100) NULL
                ) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
                """;

        SchemaModel schema = new DdlSchemaParser().parse(notesDdl, DialectType.MYSQL);
        TableDef notesTable = schema.findTable("notes").orElseThrow();

        List<NoteRow> expected = List.of(
                new NoteRow(1, "x\\'); DROP TABLE notes; -- ", "injection-guard"),
                new NoteRow(2, "trailing backslash \\", "\\"),
                new NoteRow(3, "double \\\\ and 'quote'", "'quoted'"),
                new NoteRow(4, "emoji 🚀🎉 日本語", "日本語 🚀🎉"),
                new NoteRow(5, "  leading and trailing  ", "  spaced  "),
                new NoteRow(6, "line1\nline2", null)
        );

        Path sqlOutDir = tempDir.resolve("mysql-sql");
        try (SqlScriptExporter exporter = new SqlScriptExporter(sqlOutDir, DialectType.MYSQL, true, 3)) {
            exporter.onTableStart(notesTable, TableMode.SEED_FILE);
            for (int i = 0; i < expected.size(); i++) {
                NoteRow r = expected.get(i);
                Map<String, Object> values = new LinkedHashMap<>();
                values.put("id", r.id());
                values.put("body", r.body());
                values.put("opt", r.opt());
                exporter.onRow(new GeneratedRow(notesTable.id(), i, values, null));
            }
            exporter.onTableEnd(notesTable, expected.size());
        }

        String generatedSql = Files.readString(sqlOutDir.resolve("seed.sql"), StandardCharsets.UTF_8);
        assertThat(generatedSql)
                .contains("SET NAMES utf8mb4;")
                .contains("START TRANSACTION;")
                .contains("COMMIT;");

        // Execute the ENTIRE generated script using ?allowMultiQueries=true ONLY in this test runner
        // so that an unescaped backslash-quote injection WOULD actually execute DROP TABLE notes if escaping regressed.
        String multiQueryUrl = appendJdbcParam(mysql.getJdbcUrl(), "allowMultiQueries", "true");
        try (Connection conn = DriverManager.getConnection(multiQueryUrl, mysql.getUsername(), mysql.getPassword());
             Statement stmt = conn.createStatement()) {
            stmt.execute("DROP TABLE IF EXISTS notes");
            stmt.execute(notesDdl);

            boolean hasResult = stmt.execute(generatedSql);
            while (hasResult || stmt.getUpdateCount() != -1) {
                hasResult = stmt.getMoreResults();
            }

            List<NoteRow> actual = readNoteRows(conn);
            assertThat(actual).containsExactlyElementsOf(expected);
            // Verify raw UTF-8 bytes match for emoji + CJK row
            assertThat(actual.get(3).body().getBytes(StandardCharsets.UTF_8))
                    .isEqualTo("emoji 🚀🎉 日本語".getBytes(StandardCharsets.UTF_8));
        }
    }

    @Test
    void jdbcBatchMysqlLoadDataInMemoryStreamAndLiveIntrospection(@TempDir Path tempDir) throws Exception {
        String ddl = """
                CREATE TABLE departments (
                    dept_id   INT PRIMARY KEY,
                    dept_name VARCHAR(80) NOT NULL
                ) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;

                CREATE TABLE employees (
                    emp_id    INT PRIMARY KEY,
                    dept_id   INT NOT NULL,
                    full_name VARCHAR(120) NOT NULL,
                    salary    DECIMAL(10, 2) NOT NULL,
                    hired_on  DATE NOT NULL,
                    CONSTRAINT fk_emp_dept FOREIGN KEY (dept_id) REFERENCES departments (dept_id)
                ) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
                """;

        SchemaModel schema = new DdlSchemaParser().parse(ddl, DialectType.MYSQL);
        ProjectConfig config = new ProjectConfig();
        config.setName("mysql-it");
        config.setDialect(DialectType.MYSQL);
        config.setSeed(2026L);

        TableConfig deptCfg = new TableConfig();
        deptCfg.setRows(5);
        config.getTables().put("departments", deptCfg);

        TableConfig empCfg = new TableConfig();
        empCfg.setRows(25);
        config.getTables().put("employees", empCfg);

        GenerationPlan plan = new DependencyPlanner().plan(schema, config);
        SyntheticDataGenerator generator = new SyntheticDataGenerator();

        // 1. Setup tables and verify JdbcBatchExporter
        try (Connection conn = DriverManager.getConnection(mysql.getJdbcUrl(), mysql.getUsername(), mysql.getPassword());
             Statement stmt = conn.createStatement()) {
            stmt.execute("DROP TABLE IF EXISTS employees");
            stmt.execute("DROP TABLE IF EXISTS departments");
            stmt.execute("""
                    CREATE TABLE departments (
                        dept_id   INT PRIMARY KEY,
                        dept_name VARCHAR(80) NOT NULL
                    ) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci
                    """);
            stmt.execute("""
                    CREATE TABLE employees (
                        emp_id    INT PRIMARY KEY,
                        dept_id   INT NOT NULL,
                        full_name VARCHAR(120) NOT NULL,
                        salary    DECIMAL(10, 2) NOT NULL,
                        hired_on  DATE NOT NULL,
                        CONSTRAINT fk_emp_dept FOREIGN KEY (dept_id) REFERENCES departments (dept_id)
                    ) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci
                    """);

            try (JdbcBatchExporter batchExporter = new JdbcBatchExporter(
                    conn, mysql.getJdbcUrl(), config, DialectType.MYSQL, plan,
                    JdbcBatchExporter.LoadMode.CLEAN_AND_LOAD, false, tempDir.resolve("manifests-batch"), null)) {
                batchExporter.setBulkLoadOptions(BulkLoadOptions.jdbcBatch());
                generator.generate(schema, config, batchExporter, tempDir, ExistingKeyProvider.EMPTY);
            }

            assertThat(queryLong(conn, "SELECT COUNT(*) FROM departments")).isEqualTo(5L);
            assertThat(queryLong(conn, "SELECT COUNT(*) FROM employees")).isEqualTo(25L);
            assertThat(queryLong(conn, """
                    SELECT COUNT(*) FROM employees e
                    LEFT JOIN departments d ON d.dept_id = e.dept_id
                    WHERE d.dept_id IS NULL
                    """)).isZero();
        }

        // 2. Verify MySqlLoadDataBulkWriter (in-memory LOAD DATA LOCAL INFILE stream) via NATIVE_ONLY
        BulkLoadOptions nativeOpts = BulkLoadOptions.of(BulkLoadMode.NATIVE_ONLY, 1_000, true, true);
        String infileUrl = BulkLoadOptions.optimizeJdbcUrl(mysql.getJdbcUrl(), DialectType.MYSQL, nativeOpts);
        assertThat(infileUrl).contains("allowLoadLocalInfile=true");

        try (Connection conn = DriverManager.getConnection(infileUrl, mysql.getUsername(), mysql.getPassword())) {
            BulkLoadReport bulkReport;
            try (JdbcBatchExporter nativeExporter = new JdbcBatchExporter(
                    conn, infileUrl, config, DialectType.MYSQL, plan,
                    JdbcBatchExporter.LoadMode.CLEAN_AND_LOAD, false, tempDir.resolve("manifests-native"), null,
                    true, null)) {
                nativeExporter.setBulkLoadOptions(nativeOpts);
                generator.generate(schema, config, nativeExporter, tempDir, ExistingKeyProvider.EMPTY);
                bulkReport = nativeExporter.bulkLoadReport();
            }

            assertThat(bulkReport.tables()).hasSize(2);
            assertThat(bulkReport.tables())
                    .extracting(BulkLoadReport.TableLoadStats::loader)
                    .containsOnly(BulkLoadReport.LOADER_MYSQL_LOAD_DATA);
            assertThat(queryLong(conn, "SELECT COUNT(*) FROM departments")).isEqualTo(5L);
            assertThat(queryLong(conn, "SELECT COUNT(*) FROM employees")).isEqualTo(25L);

            // Also verify direct MySqlLoadDataBulkWriter round-trip with hostile escaping & NULLs
            try (Statement st = conn.createStatement()) {
                st.execute("DROP TABLE IF EXISTS load_notes");
                st.execute("""
                        CREATE TABLE load_notes (
                            id   INT PRIMARY KEY,
                            body VARCHAR(255) NOT NULL,
                            opt  VARCHAR(100) NULL
                        ) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci
                        """);
            }
            SchemaModel loadNotesSchema = new DdlSchemaParser().parse("""
                    CREATE TABLE load_notes (
                        id   INT PRIMARY KEY,
                        body VARCHAR(255) NOT NULL,
                        opt  VARCHAR(100) NULL
                    );
                    """, DialectType.MYSQL);
            TableDef loadNotesTable = loadNotesSchema.findTable("load_notes").orElseThrow();

            String[] reasonOut = new String[1];
            MySqlLoadDataBulkWriter directWriter = MySqlLoadDataBulkWriter.tryCreate(
                    conn, nativeOpts, null, false, reasonOut);
            assertThat(directWriter)
                    .as("MySqlLoadDataBulkWriter probe failed: %s", reasonOut[0])
                    .isNotNull();

            List<NoteRow> hostileLoadRows = List.of(
                    new NoteRow(1, "quoted \"text\" and \\backslash\\", "日本語 🚀🎉"),
                    new NoteRow(2, "multi\nline value", null)
            );
            try (MySqlLoadDataBulkWriter writer = directWriter) {
                writer.onTableStart(loadNotesTable, TableMode.SEED_FILE);
                for (int i = 0; i < hostileLoadRows.size(); i++) {
                    NoteRow r = hostileLoadRows.get(i);
                    Map<String, Object> vals = new LinkedHashMap<>();
                    vals.put("id", r.id());
                    vals.put("body", r.body());
                    vals.put("opt", r.opt());
                    writer.onRow(new GeneratedRow(loadNotesTable.id(), i, vals, null));
                }
                writer.onTableEnd(loadNotesTable, hostileLoadRows.size());
            }

            List<NoteRow> loaded = new ArrayList<>();
            try (Statement st = conn.createStatement();
                 ResultSet rs = st.executeQuery("SELECT id, body, opt FROM load_notes ORDER BY id")) {
                while (rs.next()) {
                    loaded.add(new NoteRow(rs.getInt("id"), rs.getString("body"), rs.getString("opt")));
                }
            }
            assertThat(loaded).containsExactlyElementsOf(hostileLoadRows);

            // 3. Live JdbcSchemaIntrospector verification on MySQL 8.4
            SchemaModel introspected = new JdbcSchemaIntrospector()
                    .introspect(conn, DialectType.MYSQL, List.of(mysql.getDatabaseName()));
            TableDef liveDepts = introspected.findTable("departments").orElseThrow();
            TableDef liveEmps = introspected.findTable("employees").orElseThrow();

            assertThat(liveDepts.primaryKeyColumns())
                    .map(s -> s.toLowerCase(Locale.ROOT))
                    .containsExactly("dept_id");
            assertThat(liveEmps.primaryKeyColumns())
                    .map(s -> s.toLowerCase(Locale.ROOT))
                    .containsExactly("emp_id");
            assertThat(liveEmps.columns())
                    .extracting(c -> c.name().toLowerCase(Locale.ROOT))
                    .containsExactly("emp_id", "dept_id", "full_name", "salary", "hired_on");
            assertThat(liveEmps.foreignKeys()).hasSize(1);
            assertThat(liveEmps.foreignKeys().getFirst().sourceColumns())
                    .map(s -> s.toLowerCase(Locale.ROOT))
                    .containsExactly("dept_id");
            assertThat(liveEmps.foreignKeys().getFirst().targetTable().name().toLowerCase(Locale.ROOT))
                    .isEqualTo("departments");
        }
    }

    private static List<NoteRow> readNoteRows(Connection conn) throws SQLException {
        List<NoteRow> rows = new ArrayList<>();
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT id, body, opt FROM notes ORDER BY id")) {
            while (rs.next()) {
                rows.add(new NoteRow(rs.getInt("id"), rs.getString("body"), rs.getString("opt")));
            }
        }
        return rows;
    }

    private static long queryLong(Connection conn, String sql) throws SQLException {
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            assertThat(rs.next()).isTrue();
            return rs.getLong(1);
        }
    }

    private static String appendJdbcParam(String jdbcUrl, String key, String value) {
        if (jdbcUrl.toLowerCase(Locale.ROOT).contains(key.toLowerCase(Locale.ROOT) + "=")) {
            return jdbcUrl;
        }
        return jdbcUrl + (jdbcUrl.contains("?") ? "&" : "?") + key + "=" + value;
    }
}
