package dev.sdg.exporters;

import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.TableMode;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.generator.GeneratedRow;
import dev.sdg.core.parser.DdlSchemaParser;
import dev.sdg.core.planner.DependencyPlanner;
import dev.sdg.core.planner.GenerationPlan;
import dev.sdg.core.schema.ColumnDef;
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
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Date;
import java.sql.DriverManager;
import java.sql.Statement;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class Phase4BulkLoadersTest {

    public static final class StubCopyManager {
        final List<String> sqls = new ArrayList<>();
        final List<String> payloads = new ArrayList<>();

        public long copyIn(String sql, Reader reader) throws IOException {
            sqls.add(sql);
            StringBuilder sb = new StringBuilder();
            char[] buf = new char[256];
            int n;
            while ((n = reader.read(buf)) >= 0) sb.append(buf, 0, n);
            payloads.add(sb.toString());
            return sb.toString().lines().count();
        }
    }

    public interface FakeMySqlStmt extends Statement {
        void setLocalInfileInputStream(InputStream in);
    }

    public interface FakeBulkData {
        Set<Integer> getColumnOrdinals();
        String getColumnName(int column);
        int getColumnType(int column);
        int getPrecision(int column);
        int getScale(int column);
        Object[] getRowData();
        boolean next();
    }

    public static final class FakeBulkOptions {
        int batchSize;
        boolean keepIdentity;
        boolean keepNulls;
        boolean tableLock;
        boolean checkConstraints;

        public void setBatchSize(int v) { this.batchSize = v; }
        public void setKeepIdentity(boolean v) { this.keepIdentity = v; }
        public void setKeepNulls(boolean v) { this.keepNulls = v; }
        public void setTableLock(boolean v) { this.tableLock = v; }
        public void setCheckConstraints(boolean v) { this.checkConstraints = v; }
    }

    public static final class FakeBulkCopy {
        static String lastDest;
        static FakeBulkOptions lastOpts;
        static final Map<Integer, String> lastMappings = new LinkedHashMap<>();
        static final List<Object[]> lastRows = new ArrayList<>();
        static final List<Integer> lastTypes = new ArrayList<>();
        static boolean closed;

        public FakeBulkCopy(Connection ignored) {
            lastMappings.clear();
            lastRows.clear();
            lastTypes.clear();
            closed = false;
        }

        public void setDestinationTableName(String name) { lastDest = name; }
        public void setBulkCopyOptions(FakeBulkOptions opts) { lastOpts = opts; }
        public void addColumnMapping(int ord, String name) { lastMappings.put(ord, name); }
        public void writeToServer(FakeBulkData data) {
            for (int ord : data.getColumnOrdinals()) lastTypes.add(data.getColumnType(ord));
            while (data.next()) lastRows.add(data.getRowData());
        }
        public void close() { closed = true; }
    }

    @Test
    void optimizesJdbcUrlsPerDialectWithoutOverridingOrEnablingInfileByDefault() {
        BulkLoadOptions def = BulkLoadOptions.defaults();
        assertThat(BulkLoadOptions.optimizeJdbcUrl("jdbc:postgresql://h:5432/db", DialectType.POSTGRESQL, def))
                .isEqualTo("jdbc:postgresql://h:5432/db?reWriteBatchedInserts=true");
        assertThat(BulkLoadOptions.optimizeJdbcUrl("jdbc:postgresql://h:5432/db?reWriteBatchedInserts=false", DialectType.POSTGRESQL, def))
                .isEqualTo("jdbc:postgresql://h:5432/db?reWriteBatchedInserts=false");

        String mysqlDefault = BulkLoadOptions.optimizeJdbcUrl("jdbc:mysql://h:3306/db", DialectType.MYSQL, def);
        assertThat(mysqlDefault).contains("rewriteBatchedStatements=true").doesNotContain("allowLoadLocalInfile");

        BulkLoadOptions optIn = new BulkLoadOptions(BulkLoadMode.AUTO, 2000, true, true, false);
        assertThat(BulkLoadOptions.optimizeJdbcUrl("jdbc:mysql://h:3306/db?useSSL=false", DialectType.MYSQL, optIn))
                .contains("rewriteBatchedStatements=true")
                .contains("allowLoadLocalInfile=true");

        BulkLoadOptions batchOnly = new BulkLoadOptions(BulkLoadMode.JDBC_BATCH, 2000, true, true, false);
        assertThat(BulkLoadOptions.optimizeJdbcUrl("jdbc:mysql://h:3306/db", DialectType.MYSQL, batchOnly))
                .doesNotContain("allowLoadLocalInfile");

        assertThat(BulkLoadOptions.optimizeJdbcUrl("jdbc:sqlserver://h:1433;databaseName=db", DialectType.SQL_SERVER, def))
                .isEqualTo("jdbc:sqlserver://h:1433;databaseName=db;useBulkCopyForBatchInsert=true");
        assertThat(BulkLoadOptions.optimizeJdbcUrl("jdbc:h2:mem:test", DialectType.POSTGRESQL, def))
                .isEqualTo("jdbc:h2:mem:test");
        assertThat(BulkLoadOptions.isTunedJdbcUrl("jdbc:postgresql://h:5432/db?reWriteBatchedInserts=true", DialectType.POSTGRESQL))
                .isTrue();
    }

    @Test
    void postgresCopyFormatsByteaHexNullsAndSpecialCharsAndWritesManifest(@TempDir Path tempDir) throws Exception {
        StubCopyManager mgr = new StubCopyManager();
        Connection conn = autoCommitFalseConnection();
        TableDef table = sampleTable("public", "items");
        Path manifestPath = tempDir.resolve("pg.manifest.jsonl.gz");

        try (RunManifest.Writer mw = RunManifest.createWriter(manifestPath, "r1", DialectType.POSTGRESQL, List.of(table.id()))) {
            PostgresCopyBulkWriter writer = PostgresCopyBulkWriter.createForTest(
                    conn, mgr, StubCopyManager.class.getMethod("copyIn", String.class, Reader.class), 500, mw, true);
            writer.onTableStart(table, TableMode.GENERATE);
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", 7);
            row.put("note", "hi, \"world\"\nnext");
            row.put("lit_null", "\\N");
            row.put("empty_col", null);
            row.put("raw_bytes", new byte[]{(byte) 0xde, (byte) 0xad, (byte) 0xbe, (byte) 0xef});
            writer.onRow(new GeneratedRow(table.id(), 0, row, null));
            writer.onTableEnd(table, 1);
            assertThat(writer.loaderName()).isEqualTo(BulkLoadReport.LOADER_PG_COPY);
        }

        assertThat(mgr.sqls).hasSize(1);
        assertThat(mgr.sqls.getFirst()).contains("COPY").contains("FROM STDIN WITH (FORMAT csv, NULL '\\N')");
        assertThat(mgr.payloads.getFirst())
                .contains("7,\"hi, \"\"world\"\"\nnext\",\"\\N\",\\N,\\xdeadbeef\n");
        assertThat(RunManifest.read(manifestPath).pksByTable().get(table.id())).hasSize(1);
    }

    @Test
    void mysqlLoadDataRequiresOptInAndStreamsEscapedInMemoryCsv(@TempDir Path tempDir) throws Exception {
        String[] reason = new String[1];
        assertThat(MySqlLoadDataBulkWriter.tryCreate(autoCommitFalseConnection(), BulkLoadOptions.defaults(), null, false, reason))
                .isNull();
        assertThat(reason[0]).contains("allowLocalInfile=true");

        List<String> capturedStreams = new ArrayList<>();
        List<String> executedSql = new ArrayList<>();
        boolean[] cleared = {false};
        InputStream[] active = {null};

        FakeMySqlStmt fakeStmt = (FakeMySqlStmt) Proxy.newProxyInstance(
                FakeMySqlStmt.class.getClassLoader(),
                new Class<?>[]{FakeMySqlStmt.class},
                (_, method, args) -> switch (method.getName()) {
                    case "unwrap" -> null; // handled below
                    case "setLocalInfileInputStream" -> {
                        active[0] = (InputStream) args[0];
                        if (args[0] == null) cleared[0] = true;
                        yield null;
                    }
                    case "execute" -> {
                        executedSql.add((String) args[0]);
                        capturedStreams.add(new String(active[0].readAllBytes(), StandardCharsets.UTF_8));
                        yield true;
                    }
                    case "close" -> null;
                    default -> null;
                });
        Statement wrapperStmt = (Statement) Proxy.newProxyInstance(
                Statement.class.getClassLoader(),
                new Class<?>[]{Statement.class},
                (_, method, args) -> switch (method.getName()) {
                    case "unwrap" -> fakeStmt;
                    case "execute" -> fakeStmt.execute((String) args[0]);
                    case "close" -> null;
                    default -> null;
                });
        Connection conn = (Connection) Proxy.newProxyInstance(
                Connection.class.getClassLoader(),
                new Class<?>[]{Connection.class},
                (_, method, _) -> switch (method.getName()) {
                    case "createStatement" -> wrapperStmt;
                    case "getAutoCommit" -> false;
                    case "commit" -> null;
                    default -> null;
                });

        TableDef table = new TableDef(
                new TableId(null, "shop", "events"),
                List.of(
                        ColumnDef.builder("id", LogicalType.INTEGER).nullable(false).build(),
                        ColumnDef.builder("active", LogicalType.BOOLEAN).build(),
                        ColumnDef.builder("ts", LogicalType.TIMESTAMP).build(),
                        ColumnDef.builder("msg", LogicalType.STRING).build(),
                        ColumnDef.builder("opt", LogicalType.STRING).build()
                ),
                List.of("id"), List.of(), List.of(), List.of()
        );
        Path manifestPath = tempDir.resolve("mysql.manifest.jsonl.gz");
        try (RunManifest.Writer mw = RunManifest.createWriter(manifestPath, "r2", DialectType.MYSQL, List.of(table.id()))) {
            MySqlLoadDataBulkWriter w = MySqlLoadDataBulkWriter.createForTest(
                    conn, FakeMySqlStmt.class, FakeMySqlStmt.class.getMethod("setLocalInfileInputStream", InputStream.class),
                    500, mw, true);
            w.onTableStart(table, TableMode.GENERATE);
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("id", 1);
            r.put("active", true);
            r.put("ts", LocalDateTime.of(2026, 5, 1, 10, 30, 0));
            r.put("msg", "a\\b\"c\nd");
            r.put("opt", null);
            w.onRow(new GeneratedRow(table.id(), 0, r, null));
            w.onTableEnd(table, 1);
        }

        assertThat(cleared[0]).isTrue();
        assertThat(executedSql.getFirst()).contains("LOAD DATA LOCAL INFILE 'sdg_stream.csv'");
        assertThat(capturedStreams.getFirst()).isEqualTo("\"1\",1,\"2026-05-01 10:30\",\"a\\\\b\\\"c\\nd\",\\N\n");
        assertThat(RunManifest.read(manifestPath).pksByTable().get(table.id())).hasSize(1);
    }

    @Test
    void sqlServerBulkCopyStreamsViaProxyAndConvertsTemporalValues(@TempDir Path tempDir) throws Exception {
        TableDef table = new TableDef(
                new TableId(null, "dbo", "orders"),
                List.of(
                        ColumnDef.builder("id", LogicalType.BIGINT).identity(true).nullable(false).build(),
                        ColumnDef.builder("ordered_on", LogicalType.DATE).build(),
                        ColumnDef.builder("created_at", LogicalType.TIMESTAMP).build()
                ),
                List.of("id"), List.of(), List.of(), List.of()
        );
        BulkLoadOptions opts = new BulkLoadOptions(BulkLoadMode.AUTO, 1000, true, false, true);
        Path manifestPath = tempDir.resolve("mssql.manifest.jsonl.gz");
        try (RunManifest.Writer mw = RunManifest.createWriter(manifestPath, "r3", DialectType.SQL_SERVER, List.of(table.id()))) {
            SqlServerBulkCopyWriter w = SqlServerBulkCopyWriter.createForTest(
                    autoCommitFalseConnection(),
                    FakeBulkCopy.class.getConstructor(Connection.class),
                    FakeBulkData.class,
                    FakeBulkOptions.class,
                    opts,
                    mw
            );
            w.onTableStart(table, TableMode.GENERATE);
            w.onRow(new GeneratedRow(table.id(), 0, Map.of(
                    "id", 99L,
                    "ordered_on", LocalDate.of(2026, 6, 15),
                    "created_at", LocalDateTime.of(2026, 6, 15, 8, 0, 0)
            ), null));
            w.onTableEnd(table, 1);
            assertThat(w.loaderName()).isEqualTo(BulkLoadReport.LOADER_MSSQL_BULK_COPY);
        }

        assertThat(FakeBulkCopy.closed).isTrue();
        assertThat(FakeBulkCopy.lastDest).contains("orders");
        assertThat(FakeBulkCopy.lastOpts.keepIdentity).isTrue();
        assertThat(FakeBulkCopy.lastOpts.tableLock).isTrue();
        assertThat(FakeBulkCopy.lastOpts.batchSize).isEqualTo(1000);
        assertThat(FakeBulkCopy.lastMappings).containsExactly(
                Map.entry(1, "id"), Map.entry(2, "ordered_on"), Map.entry(3, "created_at"));
        assertThat(FakeBulkCopy.lastTypes).containsExactly(Types.BIGINT, Types.DATE, Types.TIMESTAMP);
        assertThat(FakeBulkCopy.lastRows.getFirst()[0]).isEqualTo(99L);
        assertThat(FakeBulkCopy.lastRows.getFirst()[1]).isInstanceOf(Date.class);
        assertThat(FakeBulkCopy.lastRows.getFirst()[2]).isInstanceOf(Timestamp.class);
    }

    @Test
    void strategyChecksEligibilityAndJdbcExporterReportsFallbackAndFailFast(@TempDir Path tempDir) throws Exception {
        TableDef idTable = new TableDef(
                new TableId(null, null, "acct"),
                List.of(ColumnDef.builder("id", LogicalType.INTEGER).identity(true).nullable(false).build()),
                List.of("id"), List.of(), List.of(), List.of());
        BulkLoadStrategy.Selection idSel = BulkLoadStrategy.trySelectNative(
                autoCommitFalseConnection(), DialectType.POSTGRESQL, idTable, BulkLoadOptions.defaults(), null, false, false);
        assertThat(idSel.isNative()).isFalse();
        assertThat(idSel.fallbackReason()).contains("IDENTITY");

        TableDef mysqlBin = new TableDef(
                new TableId(null, null, "blobs"),
                List.of(ColumnDef.builder("data", LogicalType.BINARY).build()),
                List.of(), List.of(), List.of(), List.of());
        BulkLoadStrategy.Selection binSel = BulkLoadStrategy.trySelectNative(
                autoCommitFalseConnection(), DialectType.MYSQL, mysqlBin, BulkLoadOptions.defaults(), null, false, false);
        assertThat(binSel.fallbackReason()).contains("BINARY");

        TableDef mssqlXml = new TableDef(
                new TableId(null, null, "docs"),
                List.of(ColumnDef.builder("doc", LogicalType.XML).build()),
                List.of(), List.of(), List.of(), List.of());
        assertThat(BulkLoadStrategy.trySelectNative(
                autoCommitFalseConnection(), DialectType.SQL_SERVER, mssqlXml, BulkLoadOptions.defaults(), null, false, false)
                .fallbackReason()).contains("XML");

        String url = "jdbc:h2:mem:p4_bulk_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
        String ddl = "CREATE TABLE T_ITEMS (ID INT PRIMARY KEY, NAME VARCHAR(40));";
        SchemaModel schema = new DdlSchemaParser().parse(ddl, DialectType.ORACLE);
        ProjectConfig cfg = new ProjectConfig();
        cfg.setDialect(DialectType.ORACLE);
        GenerationPlan plan = new DependencyPlanner().plan(schema, cfg);
        TableDef tbl = plan.insertOrder().getFirst().table();

        try (Connection conn = DriverManager.getConnection(url, "sa", "");
             Statement st = conn.createStatement()) {
            st.execute(ddl);
            try (JdbcBatchExporter exp = new JdbcBatchExporter(
                    conn, url, cfg, DialectType.ORACLE, plan, JdbcBatchExporter.LoadMode.APPEND, false, tempDir, null)) {
                exp.setBulkLoadOptions(BulkLoadOptions.of(BulkLoadMode.AUTO, 500, true, false));
                exp.onTableStart(tbl, TableMode.GENERATE);
                exp.onRow(new GeneratedRow(tbl.id(), 0, Map.of("ID", 1, "NAME", "alpha"), null));
                exp.onTableEnd(tbl, 1);

                BulkLoadReport report = exp.bulkLoadReport();
                assertThat(report.totalRows()).isEqualTo(1);
                assertThat(report.tables()).hasSize(1);
                assertThat(report.tables().getFirst().loader()).isEqualTo(BulkLoadReport.LOADER_JDBC_BATCH);
                assertThat(report.tables().getFirst().fallbackReason()).contains("sqlldr");
            }

            try (JdbcBatchExporter strict = new JdbcBatchExporter(
                    conn, url, cfg, DialectType.ORACLE, plan, JdbcBatchExporter.LoadMode.APPEND, false, null, null)) {
                strict.setBulkLoadOptions(BulkLoadOptions.of(BulkLoadMode.NATIVE_ONLY, 500, true, false));
                assertThatThrownBy(() -> strict.onTableStart(tbl, TableMode.GENERATE))
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessageContaining("NATIVE_ONLY");
            }
        }
    }

    @Test
    void generatesOfflineBulkLoaderScriptsForAllDialects(@TempDir Path tempDir) throws Exception {
        String ddl = """
                CREATE TABLE customers (id INT PRIMARY KEY, created_on DATE);
                CREATE TABLE orders (id INT PRIMARY KEY, customer_id INT REFERENCES customers(id));
                """;
        for (DialectType dt : List.of(DialectType.POSTGRESQL, DialectType.MYSQL, DialectType.SQL_SERVER, DialectType.ORACLE, DialectType.DB2_LUW)) {
            SchemaModel schema = new DdlSchemaParser().parse(ddl, dt);
            ProjectConfig cfg = new ProjectConfig();
            cfg.setDialect(dt);
            GenerationPlan plan = new DependencyPlanner().plan(schema, cfg);
            Path runDir = tempDir.resolve(dt.name());
            Path csvDir = runDir.resolve("csv");
            Path bulkDir = runDir.resolve("bulk-loaders");
            Files.createDirectories(csvDir);

            List<Path> written = BulkLoadScriptGenerator.writeScripts(bulkDir, csvDir, plan, dt, Map.of(), null);
            assertThat(written).isNotEmpty();
            String combined = written.stream().map(p -> {
                try { return Files.readString(p, StandardCharsets.UTF_8); } catch (IOException e) { throw new RuntimeException(e); }
            }).reduce("", (a, b) -> a + "\n" + b);

            switch (dt) {
                case POSTGRESQL -> {
                    assertThat(combined).contains("\\copy").contains("../csv/");
                    assertThat(combined.indexOf("customers")).isLessThan(combined.indexOf("orders"));
                }
                case MYSQL -> assertThat(combined).contains("LOAD DATA LOCAL INFILE").contains("IGNORE 1 LINES");
                case SQL_SERVER -> assertThat(combined).contains("bcp ").contains("-F 2");
                case ORACLE -> assertThat(combined).contains("DIRECT=TRUE").contains("sqlldr ");
                case DB2_LUW -> assertThat(combined).contains("LOAD CLIENT FROM").contains("OF DEL");
                default -> {}
            }
        }
    }

    private static TableDef sampleTable(String schema, String name) {
        return new TableDef(
                new TableId(null, schema, name),
                List.of(
                        ColumnDef.builder("id", LogicalType.INTEGER).nullable(false).build(),
                        ColumnDef.builder("note", LogicalType.STRING).build(),
                        ColumnDef.builder("lit_null", LogicalType.STRING).build(),
                        ColumnDef.builder("empty_col", LogicalType.STRING).build(),
                        ColumnDef.builder("raw_bytes", LogicalType.BINARY).build()
                ),
                List.of("id"), List.of(), List.of(), List.of()
        );
    }

    private static Connection autoCommitFalseConnection() {
        return (Connection) Proxy.newProxyInstance(
                Connection.class.getClassLoader(),
                new Class<?>[]{Connection.class},
                (_, method, _) -> switch (method.getName()) {
                    case "getAutoCommit" -> false;
                    case "isWrapperFor" -> false;
                    case "commit", "rollback", "close" -> null;
                    default -> null;
                });
    }
}
