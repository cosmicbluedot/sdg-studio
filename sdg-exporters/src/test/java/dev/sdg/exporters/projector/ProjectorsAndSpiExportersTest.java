package dev.sdg.exporters.projector;

import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.TableMode;
import dev.sdg.core.config.TargetProjectionConfig;
import dev.sdg.core.config.TargetProjectionConfig.ProjectionType;
import dev.sdg.core.dialect.DialectId;
import dev.sdg.core.dialect.DialectRegistry;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.generator.GeneratedRow;
import dev.sdg.core.generator.RowSink;
import dev.sdg.core.planner.DependencyPlanner;
import dev.sdg.core.planner.GenerationPlan;
import dev.sdg.core.plugin.BulkWriterProvider;
import dev.sdg.core.plugin.PluginRegistry;
import dev.sdg.core.plugin.PluginWriterContext;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.ColumnTypeSpec;
import dev.sdg.core.schema.ForeignKeyDef;
import dev.sdg.core.schema.LogicalType;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.schema.TableId;
import dev.sdg.exporters.BulkLoadMode;
import dev.sdg.exporters.BulkLoadOptions;
import dev.sdg.exporters.BulkLoadReport;
import dev.sdg.exporters.BulkLoadScriptGenerator;
import dev.sdg.exporters.BulkTableWriter;
import dev.sdg.exporters.JdbcBatchExporter;
import dev.sdg.exporters.JdbcRunRollback;
import dev.sdg.exporters.JsonExporter;
import dev.sdg.exporters.RunManifest;
import dev.sdg.exporters.SqlScriptExporter;
import dev.sdg.exporters.copymask.StreamingRowSink;
import dev.sdg.exporters.subset.SubsetSqlSupport;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ProjectorsAndSpiExportersTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    @Test
    void debeziumCdcSinkEmitsCreateUpdateAndDeterministicDeleteTombstones(@TempDir Path tempDir) throws Exception {
        TableId tid = TableId.of("public", "events");
        TableDef table = new TableDef(
                tid,
                List.of(
                        ColumnDef.builder("id", LogicalType.BIGINT).nullable(false).build(),
                        ColumnDef.builder("tags", LogicalType.ARRAY).typeSpec(ColumnTypeSpec.array(ColumnTypeSpec.scalar(LogicalType.STRING))).build(),
                        ColumnDef.builder("vec", LogicalType.VECTOR).typeSpec(ColumnTypeSpec.vector(3, "FLOAT")).build(),
                        ColumnDef.builder("raw", LogicalType.BINARY).build()
                ),
                List.of("id"), List.of(), List.of(), List.of()
        );

        TargetProjectionConfig cfg = new TargetProjectionConfig();
        cfg.setType(ProjectionType.CDC_DEBEZIUM);
        cfg.setTopicPrefix("cdc");
        cfg.setEmitDeleteEvents(true);
        cfg.setDeleteEventRate(0.5);
        cfg.setEmitSchemaEnvelope(true);

        Path dirA = tempDir.resolve("runA");
        Path dirB = tempDir.resolve("runB");
        for (Path dir : List.of(dirA, dirB)) {
            try (DebeziumCdcRowSink sink = new DebeziumCdcRowSink(dir, cfg, 2026L)) {
                assertThat(sink.supportsParallelComponents()).isTrue();
                RowSink forked = sink.forkForComponent(0);
                forked.onTableStart(table, TableMode.GENERATE);
                for (long i = 1; i <= 6; i++) {
                    Map<String, Object> vals = new LinkedHashMap<>();
                    vals.put("id", i);
                    vals.put("tags", List.of("a", "b"));
                    vals.put("vec", new float[]{0.1f, 0.2f, 0.3f});
                    vals.put("raw", new byte[]{1, 2});
                    forked.onRow(new GeneratedRow(tid, i - 1, vals, null));
                }
                forked.onDeferredUpdate(tid, Map.of("id", 1L), Map.of("tags", List.of("updated")));
                forked.onTableEnd(table, 6);
                if (forked instanceof AutoCloseable ac) ac.close();
            }
        }

        List<String> linesA = Files.readAllLines(dirA.resolve("debezium-cdc/cdc.public.events.ndjson"), StandardCharsets.UTF_8);
        List<String> linesB = Files.readAllLines(dirB.resolve("debezium-cdc/cdc.public.events.ndjson"), StandardCharsets.UTF_8);
        assertThat(linesA).isEqualTo(linesB);

        List<String> ops = new ArrayList<>();
        for (String line : linesA) {
            JsonNode n = JSON.readTree(line);
            assertThat(n.has("schema")).isTrue();
            ops.add(n.get("payload").get("op").asString());
        }
        assertThat(ops).contains("c", "u", "d");
        assertThat(linesA.getFirst()).doesNotContain("[F@").doesNotContain("[B@");
    }

    @Test
    void documentProjectorSpillsParentDocsCapsEmbeddedChildrenAndWritesEsBulkMapping(@TempDir Path tempDir) throws Exception {
        TableId custId = TableId.of("customers");
        TableId ordId = TableId.of("orders");
        TableDef customers = new TableDef(
                custId,
                List.of(
                        ColumnDef.builder("id", LogicalType.BIGINT).nullable(false).build(),
                        ColumnDef.builder("profile", LogicalType.STRUCT).typeSpec(ColumnTypeSpec.struct(List.of(
                                new ColumnTypeSpec.StructField("tier", ColumnTypeSpec.scalar(LogicalType.STRING), false)
                        ))).build(),
                        ColumnDef.builder("embedding", LogicalType.VECTOR).typeSpec(ColumnTypeSpec.vector(4, "FLOAT")).build()
                ),
                List.of("id"), List.of(), List.of(), List.of()
        );
        TableDef orders = new TableDef(
                ordId,
                List.of(
                        ColumnDef.builder("order_id", LogicalType.BIGINT).nullable(false).build(),
                        ColumnDef.builder("customer_id", LogicalType.BIGINT).nullable(false).build(),
                        ColumnDef.builder("amount", LogicalType.DOUBLE).nullable(false).build()
                ),
                List.of("order_id"), List.of(),
                List.of(new ForeignKeyDef("fk_cust", ordId, List.of("customer_id"), custId, List.of("id"), false)),
                List.of()
        );

        TargetProjectionConfig docCfg = new TargetProjectionConfig();
        docCfg.setType(ProjectionType.DOCUMENT_NDJSON);
        docCfg.setRootTable("customers");
        docCfg.setEmbedChildren(List.of("orders"));
        docCfg.setMaxEmbeddedChildren(2);

        Path docOut = tempDir.resolve("doc-out");
        try (RelationalToDocumentProjector proj = new RelationalToDocumentProjector(
                docOut, ProjectionType.DOCUMENT_NDJSON, docCfg, 3, 2)) {
            assertThat(proj.supportsParallelComponents()).isFalse();
            proj.onTableStart(customers, TableMode.GENERATE);
            for (long c = 1; c <= 10; c++) {
                proj.onRow(new GeneratedRow(custId, c - 1, Map.of(
                        "id", c,
                        "profile", Map.of("tier", "GOLD"),
                        "embedding", new float[]{1.0f, 2.0f, 3.0f, 4.0f}
                ), null));
            }
            proj.onDeferredUpdate(custId, Map.of("id", 1L), Map.of("profile", Map.of("tier", "VIP")));
            proj.onTableEnd(customers, 10);

            proj.onTableStart(orders, TableMode.GENERATE);
            long oid = 1;
            for (long c = 1; c <= 10; c++) {
                for (int j = 0; j < 4; j++) {
                    proj.onRow(new GeneratedRow(ordId, oid - 1, Map.of(
                            "order_id", oid++, "customer_id", c, "amount", 10.5 + j), null));
                }
            }
            proj.onTableEnd(orders, 40);
        }

        List<String> docLines = Files.readAllLines(docOut.resolve("documents/customers.ndjson"), StandardCharsets.UTF_8);
        assertThat(docLines).hasSize(10);
        JsonNode firstDoc = JSON.readTree(docLines.getFirst());
        assertThat(firstDoc.get("orders")).hasSize(2);
        assertThat(firstDoc.get("_overflowChildCount").asLong()).isEqualTo(2L);
        assertThat(firstDoc.get("profile").get("tier").asString()).isEqualTo("VIP");
        JsonNode lastDoc = JSON.readTree(docLines.getLast());
        assertThat(lastDoc.get("orders")).hasSize(2);
        assertThat(lastDoc.get("_overflowChildCount").asLong()).isEqualTo(2L);

        TargetProjectionConfig esCfg = new TargetProjectionConfig();
        esCfg.setType(ProjectionType.ELASTICSEARCH_BULK);
        esCfg.setRootTable("customers");
        esCfg.setIndexPrefix("app");
        Path esOut = tempDir.resolve("es-out");
        try (RelationalToDocumentProjector esProj = new RelationalToDocumentProjector(esOut, esCfg)) {
            esProj.onTableStart(customers, TableMode.GENERATE);
            esProj.onRow(new GeneratedRow(custId, 0, Map.of(
                    "id", 1L, "profile", Map.of("tier", "PRO"), "embedding", new float[]{0.1f, 0.2f, 0.3f, 0.4f}), null));
            esProj.onTableEnd(customers, 1);
            esProj.onTableStart(orders, TableMode.GENERATE);
            esProj.onRow(new GeneratedRow(ordId, 0, Map.of("order_id", 100L, "customer_id", 1L, "amount", 42.0), null));
            esProj.onTableEnd(orders, 1);
        }
        List<String> bulkLines = Files.readAllLines(esOut.resolve("elasticsearch/app_customers.bulk.ndjson"));
        assertThat(bulkLines).hasSize(2);
        assertThat(bulkLines.get(0)).contains("\"_index\":\"app_customers\"").contains("\"_id\":\"1\"");
        JsonNode mapping = JSON.readTree(Files.readString(esOut.resolve("elasticsearch/app_customers.mapping.json")));
        assertThat(mapping.path("mappings").path("properties").path("embedding").path("type").asString())
                .isEqualTo("dense_vector");
        assertThat(mapping.path("mappings").path("properties").path("embedding").path("dims").asInt()).isEqualTo(4);
        assertThat(mapping.path("mappings").path("properties").path("profile").path("type").asString())
                .isEqualTo("nested");
        assertThat(mapping.path("mappings").path("properties").path("orders").path("type").asString())
                .isEqualTo("nested");
    }

    @Test
    void jsonExporterSerializesComplexTypesWithoutToStringLeaks(@TempDir Path tempDir) throws Exception {
        TableId tid = TableId.of("docs");
        TableDef table = new TableDef(
                tid,
                List.of(
                        ColumnDef.builder("id", LogicalType.INTEGER).build(),
                        ColumnDef.builder("arr", LogicalType.ARRAY).build(),
                        ColumnDef.builder("obj", LogicalType.STRUCT).build(),
                        ColumnDef.builder("vec_f", LogicalType.VECTOR).build(),
                        ColumnDef.builder("vec_d", LogicalType.VECTOR).build(),
                        ColumnDef.builder("bin", LogicalType.BINARY).build()
                ),
                List.of("id"), List.of(), List.of(), List.of()
        );
        try (JsonExporter exp = new JsonExporter(tempDir, true)) {
            Map<String, Object> vals = new LinkedHashMap<>();
            vals.put("id", 7);
            vals.put("arr", List.of("x", 2));
            vals.put("obj", Map.of("k", "v", "nums", new int[]{1, 2}));
            vals.put("vec_f", new float[]{0.5f, 1.5f});
            vals.put("vec_d", new double[]{2.5, 3.5});
            vals.put("bin", new byte[]{10, 20});
            exp.onTableStart(table, TableMode.GENERATE);
            exp.onRow(new GeneratedRow(tid, 0, vals, null));
            exp.onTableEnd(table, 1);
        }
        String line = Files.readString(tempDir.resolve("docs.ndjson"), StandardCharsets.UTF_8).trim();
        assertThat(line).doesNotContain("[F@").doesNotContain("[D@").doesNotContain("[B@").doesNotContain("[I@");
        JsonNode node = JSON.readTree(line);
        assertThat(node.get("arr")).hasSize(2);
        assertThat(node.get("obj").get("k").asString()).isEqualTo("v");
        assertThat(node.get("vec_f").get(1).asDouble()).isEqualTo(1.5);
        assertThat(node.get("vec_d").get(0).asDouble()).isEqualTo(2.5);
    }

    @Test
    void jdbcBatchExporterResolvesPluginBulkWriterBeforeBuiltinsAndSupportsTierADialects(@TempDir Path tempDir) throws Exception {
        AtomicInteger writtenRows = new AtomicInteger();
        java.util.concurrent.atomic.AtomicBoolean providerEnabled = new java.util.concurrent.atomic.AtomicBoolean(true);
        PluginRegistry.registerBulkWriterProvider(new BulkWriterProvider() {
            @Override public DialectId dialectId() { return DialectId.DUCKDB; }
            @Override public boolean supports(DialectId id, Map<String, String> options) { return providerEnabled.get(); }
            @Override public AutoCloseable createWriter(PluginWriterContext ctx) {
                class CloseableRowSink implements RowSink, AutoCloseable {
                    @Override public void onRow(GeneratedRow row) { writtenRows.incrementAndGet(); }
                    @Override public void close() {}
                }
                return new CloseableRowSink();
            }
        });

        try {
            TableDef tbl = new TableDef(
                    TableId.of("main", "items"),
                    List.of(ColumnDef.builder("id", LogicalType.INTEGER).nullable(false).build()),
                    List.of("id"), List.of(), List.of(), List.of()
            );
            ProjectConfig cfg = new ProjectConfig();
            cfg.setDialectId(DialectId.DUCKDB);
            GenerationPlan plan = new DependencyPlanner().plan(new SchemaModel(DialectId.DUCKDB, List.of(tbl)), cfg);

            String h2Url = "jdbc:h2:mem:plugin_bulk_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1";
            try (Connection conn = DriverManager.getConnection(h2Url, "sa", "");
                 Statement st = conn.createStatement()) {
                st.execute("CREATE SCHEMA main");
                st.execute("CREATE TABLE main.items (id INT PRIMARY KEY)");
                try (JdbcBatchExporter exp = new JdbcBatchExporter(
                        conn, h2Url, cfg, DialectId.DUCKDB, plan,
                        JdbcBatchExporter.LoadMode.APPEND, true, tempDir.resolve("manifests"), null, false, null)) {
                    exp.setBulkLoadOptions(BulkLoadOptions.defaults());
                    exp.onTableStart(tbl, TableMode.GENERATE);
                    exp.onRow(new GeneratedRow(tbl.id(), 0, Map.of("id", 10), null));
                    exp.onRow(new GeneratedRow(tbl.id(), 1, Map.of("id", 11), null));
                    exp.onTableEnd(tbl, 2);
                    assertThat(exp.bulkLoadReport().tables().getFirst().loader()).isEqualTo("PLUGIN_DUCKDB");
                    assertThat(writtenRows.get()).isEqualTo(2);
                }
            }

            // Verify Tier-A DialectId migrations on BulkLoadReport, BulkLoadOptions, BulkLoadScriptGenerator, SubsetSqlSupport, SqlScriptExporter, RunManifest, JdbcRunRollback
            assertThat(BulkLoadReport.capabilityLabelForDialect(DialectId.MARIADB)).contains("LOAD DATA");
            assertThat(BulkLoadReport.capabilityLabelForDialect(DialectId.COCKROACHDB)).contains("COPY");
            assertThat(BulkLoadReport.capabilityLabelForDialect(DialectId.DUCKDB)).contains("PARQUET");
            assertThat(BulkLoadOptions.optimizeJdbcUrlForDialect("jdbc:mariadb://h:3306/db", DialectId.MARIADB, BulkLoadOptions.defaults()))
                    .contains("rewriteBatchedStatements=true");
            assertThat(BulkLoadOptions.isTunedJdbcUrlForDialect("jdbc:cockroachdb://h:26257/db?reWriteBatchedInserts=true", DialectId.COCKROACHDB))
                    .isTrue();
            assertThat(SubsetSqlSupport.limitClause(DialectRegistry.get(DialectId.CLICKHOUSE), 25)).isEqualTo("LIMIT 25");

            Path bulkDir = tempDir.resolve("bulk");
            Path csvDir = tempDir.resolve("csv");
            List<Path> scripts = BulkLoadScriptGenerator.writeScriptsWithIds(
                    bulkDir, csvDir, plan, DialectId.DUCKDB, Map.of(), List.of(tbl));
            assertThat(scripts).hasSize(1);
            assertThat(Files.readString(scripts.getFirst())).contains("COPY \"main\".\"items\"");

            try (SqlScriptExporter sqlExp = new SqlScriptExporter(tempDir.resolve("sql"), DialectId.COCKROACHDB, true, 10)) {
                sqlExp.onTableStart(tbl, TableMode.GENERATE);
                sqlExp.onRow(new GeneratedRow(tbl.id(), 0, Map.of("id", 1), null));
                sqlExp.onTableEnd(tbl, 1);
            }
            assertThat(Files.readString(tempDir.resolve("sql/seed.sql"))).contains("BEGIN;").contains("COMMIT;");

            Path manifest = tempDir.resolve("m.jsonl.gz");
            try (RunManifest.Writer w = RunManifest.createWriter(manifest, "r1", DialectId.MARIADB, List.of(tbl.id()))) {
                w.recordInsertedPk(tbl.id(), Map.of("id", 1));
            }
            RunManifest.LoadedManifest loaded = RunManifest.read(manifest);
            assertThat(loaded.header().dialectId()).isEqualTo(DialectId.MARIADB);
            assertThat(loaded.header().dialect()).isEqualTo(DialectType.GENERIC);

            String rbUrl = "jdbc:h2:mem:rb_tier_a_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1";
            try (Connection conn = DriverManager.getConnection(rbUrl, "sa", "");
                 Statement st = conn.createStatement()) {
                st.execute("CREATE SCHEMA main");
                st.execute("CREATE TABLE main.items (id INT PRIMARY KEY)");
                st.execute("INSERT INTO main.items VALUES (1)");
                JdbcRunRollback.RollbackResult rr = new JdbcRunRollback().rollback(conn, manifest, 10);
                assertThat(rr.totalDeleted()).isEqualTo(1L);
            }
        } finally {
            providerEnabled.set(false);
            PluginRegistry.closeAll();
        }
    }

    @Test
    void coversComplexValueSpillingZeroConfigDocumentsAndPluginBulkWriterBranches(@TempDir Path tempDir) throws Exception {
        // 1. StreamingRowSink spill with float[], double[], List, Map, Float
        RowSink.InMemory memSink = new RowSink.InMemory();
        TableId complexTid = TableId.of("ds1", "public", "complex");
        TableDef complexTbl = new TableDef(
                complexTid,
                List.of(
                        ColumnDef.builder("id", LogicalType.INTEGER).build(),
                        ColumnDef.builder("flt", LogicalType.DOUBLE).build(),
                        ColumnDef.builder("fa", LogicalType.VECTOR).build(),
                        ColumnDef.builder("da", LogicalType.VECTOR).build(),
                        ColumnDef.builder("lst", LogicalType.ARRAY).build(),
                        ColumnDef.builder("mp", LogicalType.STRUCT).build()
                ),
                List.of("id"), List.of(), List.of(), List.of()
        );
        try (StreamingRowSink stream = StreamingRowSink.forParallelTable(memSink, new Object(), 0, 1)) {
            stream.onTableStart(complexTbl, TableMode.GENERATE);
            for (int i = 0; i < 4; i++) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", i);
                m.put("flt", 1.5f);
                m.put("fa", new float[]{1.0f, 2.0f});
                m.put("da", new double[]{3.0, 4.0});
                m.put("lst", List.of("a", i));
                m.put("mp", Map.of("k", "v"));
                stream.onRow(new GeneratedRow(complexTid, i, m, null));
            }
            stream.onTableEnd(complexTbl, 4);
        }
        assertThat(memSink.rowsFor(complexTid)).hasSize(4);

        // 2. JsonExporter with Short, Byte, BigInteger, Float, long[]
        Path jsonOut = tempDir.resolve("json-types");
        TableDef numTbl = new TableDef(
                TableId.of("nums"),
                List.of(
                        ColumnDef.builder("s", LogicalType.INTEGER).build(),
                        ColumnDef.builder("b", LogicalType.INTEGER).build(),
                        ColumnDef.builder("bi", LogicalType.BIGINT).build(),
                        ColumnDef.builder("f", LogicalType.DOUBLE).build(),
                        ColumnDef.builder("la", LogicalType.ARRAY).build(),
                        ColumnDef.builder("d", LogicalType.DATE).build()
                ),
                List.of(), List.of(), List.of(), List.of()
        );
        try (JsonExporter je = new JsonExporter(jsonOut, true)) {
            je.onTableStart(numTbl, TableMode.GENERATE);
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("s", (short) 3);
            row.put("b", (byte) 2);
            row.put("bi", BigInteger.valueOf(99));
            row.put("f", 2.5f);
            row.put("la", new long[]{7L, 8L});
            row.put("d", LocalDate.of(2026, 1, 2));
            je.onRow(new GeneratedRow(numTbl.id(), 0, row, null));
            je.onTableEnd(numTbl, 1);
        }
        assertThat(Files.readString(jsonOut.resolve("nums.ndjson"))).contains("[7,8]").contains("99");

        // 3. DebeziumCdcRowSink default constructor, SKIP mode, no deletes, flush
        try (DebeziumCdcRowSink cdc = new DebeziumCdcRowSink(tempDir.resolve("cdc-default"))) {
            cdc.onRow(new GeneratedRow(complexTid, 0, Map.of(), null)); // ignored before start
            cdc.onTableStart(complexTbl, TableMode.SKIP);
            cdc.onTableStart(complexTbl, TableMode.GENERATE);
            cdc.onRow(new GeneratedRow(complexTid, 0, Map.of(
                    "id", 1, "flt", 1.2f, "fa", new float[]{1.0f}, "da", new double[]{2.0},
                    "lst", new int[]{3, 4}, "mp", Map.of("d", BigDecimal.TEN)), null));
            cdc.onDeferredUpdate(complexTid, Map.of(), Map.of("flt", 2.0)); // ignored
            cdc.flush();
            cdc.onTableEnd(complexTbl, 1);
        }
        assertThat(Files.exists(tempDir.resolve("cdc-default/debezium-cdc/sdg.ds1.public.complex.ndjson"))).isTrue();

        // 4. RelationalToDocumentProjector zero-config composite PK, SKIP, idempotent flush, CDC rejection
        assertThatThrownBy(() -> new RelationalToDocumentProjector(tempDir, ProjectionType.CDC_DEBEZIUM))
                .isInstanceOf(IllegalArgumentException.class);
        TableId parentId = TableId.of("tenants");
        TableId childId = TableId.of("users");
        TableDef parents = new TableDef(
                parentId,
                List.of(
                        ColumnDef.builder("org_id", LogicalType.INTEGER).nullable(false).build(),
                        ColumnDef.builder("tenant_id", LogicalType.INTEGER).nullable(false).build(),
                        ColumnDef.builder("created", LogicalType.DATE).build(),
                        ColumnDef.builder("notes", LogicalType.CLOB).build(),
                        ColumnDef.builder("flags", LogicalType.BOOLEAN).build(),
                        ColumnDef.builder("meta", LogicalType.JSON).typeSpec(ColumnTypeSpec.jsonb()).build()
                ),
                List.of("org_id", "tenant_id"), List.of(), List.of(), List.of()
        );
        TableDef children = new TableDef(
                childId,
                List.of(
                        ColumnDef.builder("id", LogicalType.INTEGER).nullable(false).build(),
                        ColumnDef.builder("org_id", LogicalType.INTEGER).nullable(false).build(),
                        ColumnDef.builder("tenant_id", LogicalType.INTEGER).nullable(false).build()
                ),
                List.of("id"), List.of(),
                List.of(new ForeignKeyDef("fk_t", childId, List.of("org_id", "tenant_id"),
                        parentId, List.of("org_id", "tenant_id"), false)),
                List.of()
        );
        Path zeroCfgOut = tempDir.resolve("doc-zero");
        try (RelationalToDocumentProjector p = new RelationalToDocumentProjector(zeroCfgOut, ProjectionType.DOCUMENT_NDJSON)) {
            p.onTableStart(parents, TableMode.SKIP);
            p.onTableStart(parents, TableMode.GENERATE);
            p.onRow(new GeneratedRow(parentId, 0, Map.of(
                    "org_id", 1, "tenant_id", 10, "created", LocalDate.of(2026, 2, 1),
                    "notes", "hi", "flags", true, "meta", "{}"), null));
            p.onDeferredUpdate(parentId, Map.of("org_id", 1, "tenant_id", 10), Map.of("notes", "updated"));
            p.onTableEnd(parents, 1);

            p.onTableStart(children, TableMode.GENERATE);
            p.onRow(new GeneratedRow(childId, 0, Map.of("id", 5, "org_id", 1, "tenant_id", 10), null));
            p.onTableEnd(children, 1);
            p.flush();
            p.flush();
        }
        assertThat(Files.readString(zeroCfgOut.resolve("documents/tenants.ndjson"))).contains("updated");

        // 5. Direct BulkTableWriter plugin & non-RowSink AutoCloseable fallback
        java.util.concurrent.atomic.AtomicBoolean customBulkActive = new java.util.concurrent.atomic.AtomicBoolean(true);
        java.util.concurrent.atomic.AtomicBoolean customBulkClosed = new java.util.concurrent.atomic.AtomicBoolean(false);
        PluginRegistry.registerBulkWriterProvider(new BulkWriterProvider() {
            @Override public DialectId dialectId() { return DialectId.CLICKHOUSE; }
            @Override public boolean supports(DialectId id, Map<String, String> options) { return customBulkActive.get(); }
            @Override public AutoCloseable createWriter(PluginWriterContext ctx) {
                return new BulkTableWriter() {
                    @Override public String loaderName() { return "CH_NATIVE"; }
                    @Override public void onRow(GeneratedRow row) {}
                    @Override public void releaseResources() { customBulkClosed.set(true); }
                    @Override public void close() {}
                };
            }
        });
        try {
            ProjectConfig cfg = new ProjectConfig();
            cfg.setDialectId(DialectId.CLICKHOUSE);
            GenerationPlan plan = new DependencyPlanner().plan(new SchemaModel(DialectId.CLICKHOUSE, List.of(numTbl)), cfg);
            String h2Url = "jdbc:h2:mem:ch_bulk_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1";
            try (Connection conn = DriverManager.getConnection(h2Url, "sa", "");
                 Statement st = conn.createStatement()) {
                st.execute("CREATE TABLE nums (s INT, b INT, bi BIGINT, f DOUBLE, la VARCHAR(50), d DATE)");
                try (JdbcBatchExporter exp = new JdbcBatchExporter(
                        conn, h2Url, cfg, DialectId.CLICKHOUSE, plan,
                        JdbcBatchExporter.LoadMode.APPEND, true, null, null, false, null)) {
                    exp.setBulkLoadOptions(BulkLoadOptions.defaults());
                    exp.onTableStart(numTbl, TableMode.GENERATE);
                    exp.onRow(new GeneratedRow(numTbl.id(), 0, Map.of("s", 1), null));
                    exp.onTableEnd(numTbl, 1);
                    assertThat(exp.bulkLoadReport().tables().getFirst().loader()).isEqualTo("CH_NATIVE");
                    assertThat(customBulkClosed.get()).isTrue();
                }
            }
        } finally {
            customBulkActive.set(false);
            PluginRegistry.closeAll();
        }
    }
}
