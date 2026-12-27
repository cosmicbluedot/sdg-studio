package dev.sdg.exporters;

import dev.sdg.core.config.MaskingConfig;
import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.TableMode;
import dev.sdg.core.dialect.DialectRegistry;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.generator.DataMasker;
import dev.sdg.core.generator.GeneratedRow;
import dev.sdg.core.generator.RowSink;
import dev.sdg.core.parser.DdlSchemaParser;
import dev.sdg.core.planner.DependencyPlanner;
import dev.sdg.core.planner.GenerationPlan;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.LogicalType;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.schema.TableId;
import dev.sdg.exporters.copymask.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ResumableAndIncrementalCopyMaskTest {

    private static String freshH2Url(String prefix) {
        return "jdbc:h2:mem:" + prefix + "_" + UUID.randomUUID().toString().replace("-", "") + ";DB_CLOSE_DELAY=-1";
    }

    @Test
    void chunkedTargetCleanerSupportsAllSixDialectsAndDeletesInBoundedChunks(@TempDir Path tempDir) throws Exception {
        for (DialectType dt : DialectType.values()) {
            String sql = ChunkedTargetCleaner.buildChunkDeleteSql(DialectRegistry.get(dt), TableId.of("EVENTS"));
            assertThat(sql).isNotBlank().contains("?");
        }
        assertThat(ChunkedTargetCleaner.buildChunkDeleteSql(DialectRegistry.get(DialectType.POSTGRESQL), TableId.of("EVENTS")))
                .contains("ctid");
        assertThat(ChunkedTargetCleaner.buildChunkDeleteSql(DialectRegistry.get(DialectType.SQL_SERVER), TableId.of("EVENTS")))
                .contains("TOP (?)");
        assertThat(ChunkedTargetCleaner.buildChunkDeleteSql(DialectRegistry.get(DialectType.ORACLE), TableId.of("EVENTS")))
                .contains("ROWNUM <= ?");
        assertThat(ChunkedTargetCleaner.buildChunkDeleteSql(DialectRegistry.get(DialectType.DB2_LUW), TableId.of("EVENTS")))
                .contains("FETCH FIRST ? ROWS ONLY");

        String url = freshH2Url("chunk_del");
        try (Connection conn = DriverManager.getConnection(url, "sa", "")) {
            conn.setAutoCommit(false);
            try (Statement st = conn.createStatement()) {
                st.execute("CREATE TABLE NODES (ID INT PRIMARY KEY, PARENT_ID INT REFERENCES NODES(ID))");
                st.execute("INSERT INTO NODES VALUES (1, NULL)");
                for (int i = 2; i <= 25; i++) {
                    st.execute("INSERT INTO NODES VALUES (" + i + ", " + (i - 1) + ")");
                }
                conn.commit();
            }
            TableDef nodes = new DdlSchemaParser()
                    .parse("CREATE TABLE NODES (ID INT PRIMARY KEY, PARENT_ID INT REFERENCES NODES(ID));", DialectType.GENERIC)
                    .findTable("NODES").orElseThrow();
            long deleted = ChunkedTargetCleaner.cleanTargetTables(
                    conn, DialectRegistry.get(DialectType.GENERIC), List.of(nodes.id()),
                    Map.of(nodes.id(), nodes), Map.of(nodes.id(), TableMode.GENERATE), 7);
            assertThat(deleted).isEqualTo(25L);
            try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM NODES")) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isZero();
            }
        }
    }

    @Test
    void jdbcUpsertSupportGeneratesValidSqlForRegularAndAllPkJunctionTablesAcrossDialects() {
        TableDef regular = new DdlSchemaParser()
                .parse("CREATE TABLE USERS (ID INT PRIMARY KEY, EMAIL VARCHAR(80));", DialectType.GENERIC)
                .findTable("USERS").orElseThrow();
        TableDef junction = new DdlSchemaParser()
                .parse("CREATE TABLE USER_ROLES (USER_ID INT NOT NULL, ROLE_ID INT NOT NULL, PRIMARY KEY (USER_ID, ROLE_ID));",
                        DialectType.GENERIC)
                .findTable("USER_ROLES").orElseThrow();

        for (DialectType dt : DialectType.values()) {
            var dialect = DialectRegistry.get(dt);
            String regSql = JdbcUpsertSupport.buildUpsertSql(dialect, regular, regular.columns());
            String juncSql = JdbcUpsertSupport.buildUpsertSql(dialect, junction, junction.columns());
            assertThat(regSql).isNotBlank();
            assertThat(juncSql).isNotBlank().doesNotContain("UPDATE SET  ");
        }
        assertThat(JdbcUpsertSupport.buildUpsertSql(DialectRegistry.get(DialectType.POSTGRESQL), junction, junction.columns()))
                .contains("DO NOTHING");
        assertThat(JdbcUpsertSupport.buildUpsertSql(DialectRegistry.get(DialectType.MYSQL), junction, junction.columns()))
                .startsWith("INSERT IGNORE");
    }

    @Test
    void fileCheckpointStoreAndResumePlannerValidateFingerprintsCursorsAndNoPkTables(@TempDir Path cpDir) {
        FileCheckpointStore store = new FileCheckpointStore(cpDir);
        TableDef compTable = new DdlSchemaParser()
                .parse("CREATE TABLE LEDGER (TENANT_ID INT NOT NULL, SEQ_ID BIGINT NOT NULL, AMT DECIMAL(10,2), PRIMARY KEY (TENANT_ID, SEQ_ID));",
                        DialectType.GENERIC)
                .findTable("LEDGER").orElseThrow();
        TableDef noPkTable = new DdlSchemaParser()
                .parse("CREATE TABLE LOG_EVENTS (MSG VARCHAR(80));", DialectType.GENERIC)
                .findTable("LOG_EVENTS").orElseThrow();

        String fp = CopyMaskCheckpointStore.computeSchemaFingerprint(compTable);
        store.save(new CopyMaskCheckpointStore.TableCheckpoint(
                "run-1", "LEDGER", CopyMaskCheckpointStore.TableStatus.IN_PROGRESS,
                "[\"2\",\"500\"]", "2026-01-01T10:00:00", 50L, fp, Instant.parse("2026-01-01T10:00:00Z")));

        var plan = CopyMaskPreflightPlanner.planResumeForTable(store, "run-1", compTable, false);
        assertThat(plan.action()).isEqualTo(CopyMaskPreflightPlanner.ResumeAction.RESUME_CURSOR);
        assertThat(plan.pkCursor()).containsExactly(2, 500L);
        assertThat(plan.priorRowsCopied()).isEqualTo(50L);

        // Lexicographical composite cursor predicate (never tuple comparison!)
        String where = CopyMaskPreflightPlanner.appendCursorPredicate(
                DialectRegistry.get(DialectType.SQL_SERVER), compTable.columns().subList(0, 2), null);
        assertThat(where).isEqualTo("([TENANT_ID] > ?) OR ([TENANT_ID] = ? AND [SEQ_ID] > ?)");

        // Schema drift fails fast
        TableDef drifted = new TableDef(compTable.id(),
                List.of(ColumnDef.builder("TENANT_ID", LogicalType.INTEGER).nullable(false).build(),
                        ColumnDef.builder("SEQ_ID", LogicalType.STRING).nullable(false).build()),
                List.of("TENANT_ID", "SEQ_ID"), List.of(), List.of(), List.of());
        assertThatThrownBy(() -> CopyMaskPreflightPlanner.planResumeForTable(store, "run-1", drifted, false))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Schema fingerprint mismatch");

        // noPkTable IN_PROGRESS fails fast unless recreateNoPk=true
        store.save(new CopyMaskCheckpointStore.TableCheckpoint(
                "run-1", "LOG_EVENTS", CopyMaskCheckpointStore.TableStatus.IN_PROGRESS,
                null, null, 10L, CopyMaskCheckpointStore.computeSchemaFingerprint(noPkTable), Instant.now()));
        assertThatThrownBy(() -> CopyMaskPreflightPlanner.planResumeForTable(store, "run-1", noPkTable, false))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("without PRIMARY KEY");
        assertThat(CopyMaskPreflightPlanner.planResumeForTable(store, "run-1", noPkTable, true).action())
                .isEqualTo(CopyMaskPreflightPlanner.ResumeAction.FRESH_COPY);

        // Watermark AUTO strictly ignores IN_PROGRESS and resolves only COMPLETED
        store.save(new CopyMaskCheckpointStore.TableCheckpoint(
                "run-2", "LEDGER", CopyMaskCheckpointStore.TableStatus.COMPLETED,
                null, "2026-01-01T08:00:00", 10L, fp, Instant.parse("2026-01-01T08:00:00Z")));
        assertThat(WatermarkDeltaPlanner.resolveEffectiveSince(
                compTable, new WatermarkDeltaPlanner.WatermarkSpec("SEQ_ID", "AUTO", null), store))
                .contains("2026-01-01T08:00:00");
    }

    @Test
    void endToEndResumeAndIncrementalAutoDeltaPreserveCompositeKeysAndIdempotentUpserts(@TempDir Path tempDir) throws Exception {
        String ddl = """
                CREATE TABLE TENANT_ITEMS (
                    TENANT_ID INT NOT NULL,
                    ITEM_ID INT NOT NULL,
                    UPDATED_AT TIMESTAMP NOT NULL,
                    EMAIL VARCHAR(80) NOT NULL,
                    PRIMARY KEY (TENANT_ID, ITEM_ID)
                );
                CREATE TABLE ITEM_TAGS (
                    TENANT_ID INT NOT NULL,
                    ITEM_ID INT NOT NULL,
                    TAG VARCHAR(30) NOT NULL,
                    PRIMARY KEY (TENANT_ID, ITEM_ID, TAG)
                );
                """;
        SchemaModel schema = new DdlSchemaParser().parse(ddl, DialectType.GENERIC);
        ProjectConfig cfg = new ProjectConfig();
        cfg.setChunkCommitSize(2);
        GenerationPlan plan = new DependencyPlanner().plan(schema, cfg);

        String srcUrl = freshH2Url("cm_res_src");
        String tgtUrl = freshH2Url("cm_res_tgt");
        FileCheckpointStore cpStore = new FileCheckpointStore(tempDir.resolve("cp"));

        try (Connection src = DriverManager.getConnection(srcUrl, "sa", "");
             Connection tgt = DriverManager.getConnection(tgtUrl, "sa", "")) {
            try (Statement sst = src.createStatement(); Statement tst = tgt.createStatement()) {
                sst.execute(ddl);
                tst.execute(ddl);
                sst.execute("INSERT INTO TENANT_ITEMS VALUES (1, 1, TIMESTAMP '2026-01-01 10:00:00', 'a1@corp.com')");
                sst.execute("INSERT INTO TENANT_ITEMS VALUES (1, 2, TIMESTAMP '2026-01-01 10:00:00', 'a2@corp.com')");
                sst.execute("INSERT INTO TENANT_ITEMS VALUES (2, 1, TIMESTAMP '2026-01-02 10:00:00', 'b1@corp.com')");
                sst.execute("INSERT INTO TENANT_ITEMS VALUES (2, 2, TIMESTAMP '2026-01-03 10:00:00', 'b2@corp.com')");
                sst.execute("INSERT INTO ITEM_TAGS VALUES (1, 1, 'vip'), (2, 2, 'new')");
                // Pre-populate first row on target as if interrupted before checkpoint (1, 1)
                tst.execute("INSERT INTO TENANT_ITEMS VALUES (1, 1, TIMESTAMP '2026-01-01 10:00:00', 'old-masked@example.test')");
            }

            TableDef itemsDef = schema.findTable("TENANT_ITEMS").orElseThrow();
            cpStore.save(new CopyMaskCheckpointStore.TableCheckpoint(
                    "run-res", "TENANT_ITEMS", CopyMaskCheckpointStore.TableStatus.IN_PROGRESS,
                    "[\"1\",\"1\"]", "2026-01-01T10:00:00", 1L,
                    CopyMaskCheckpointStore.computeSchemaFingerprint(itemsDef), Instant.now()));

            DataMasker masker = new DataMasker(42L, Locale.US, "s");
            Map<String, Map<String, DataMasker.MaskStrategy>> masks = Map.of(
                    "TENANT_ITEMS", Map.of("EMAIL", DataMasker.MaskStrategy.EMAIL));

            JdbcCopyAndMaskRunner.CopyMaskOptions resumeOpts = new JdbcCopyAndMaskRunner.CopyMaskOptions(
                    null, MaskingConfig.FkHandlingMode.IGNORE_FKS, false, 0, 1,
                    List.of(), Map.of(), Map.of(), null, Map.of()
            ).withResumeAndDelta(cpStore, "run-res", "run-res", false, null, null, null, Map.of(), 2, 0);

            try (JdbcBatchExporter exporter = new JdbcBatchExporter(
                    tgt, tgtUrl, cfg, DialectType.GENERIC, plan, JdbcBatchExporter.LoadMode.APPEND, true, null, null, true, List.of())) {
                var sum = new JdbcCopyAndMaskRunner().execute(src, DialectType.GENERIC, plan, resumeOpts, masks, masker, exporter, null);
                assertThat(sum.rowsByTable().get("TENANT_ITEMS")).isEqualTo(4L);
                assertThat(sum.rowsByTable().get("ITEM_TAGS")).isEqualTo(2L);
            }

            // Now insert an incremental row at same timestamp 2026-01-03 10:00:00 and run incremental since=AUTO (with all-PK ITEM_TAGS upsert!)
            try (Statement sst = src.createStatement()) {
                sst.execute("INSERT INTO TENANT_ITEMS VALUES (2, 3, TIMESTAMP '2026-01-03 10:00:00', 'b3@corp.com')");
            }
            JdbcCopyAndMaskRunner.CopyMaskOptions deltaOpts = new JdbcCopyAndMaskRunner.CopyMaskOptions(
                    null, MaskingConfig.FkHandlingMode.IGNORE_FKS, false, 0, 1,
                    List.of("TENANT_ITEMS"), Map.of(), Map.of(), null, Map.of()
            ).withResumeAndDelta(cpStore, "run-delta", null, false, "UPDATED_AT", "AUTO", null, Map.of(), 50_000, 0);

            try (JdbcBatchExporter exporter = new JdbcBatchExporter(
                    tgt, tgtUrl, cfg, DialectType.GENERIC, plan, JdbcBatchExporter.LoadMode.APPEND, true, null, null, true, List.of())) {
                new JdbcCopyAndMaskRunner().execute(src, DialectType.GENERIC, plan, deltaOpts, masks, masker, exporter, null);
            }

            try (Statement tst = tgt.createStatement(); ResultSet rs = tst.executeQuery("SELECT COUNT(*) FROM TENANT_ITEMS")) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isEqualTo(5);
            }
        }
    }

    @Test
    void parallelStreamingRowSinkIsolatesForkableCsvAndSpillsNonForkableSinksWithoutInterleaving(@TempDir Path tempDir) throws Exception {
        String ddl = """
                CREATE TABLE T1 (ID INT PRIMARY KEY, VAL VARCHAR(40));
                CREATE TABLE T2 (ID INT PRIMARY KEY, VAL VARCHAR(40));
                """;
        SchemaModel schema = new DdlSchemaParser().parse(ddl, DialectType.GENERIC);
        ProjectConfig cfg = new ProjectConfig();
        GenerationPlan plan = new DependencyPlanner().plan(schema, cfg);
        String url = freshH2Url("par_sink");
        try (Connection conn = DriverManager.getConnection(url, "sa", ""); Statement st = conn.createStatement()) {
            st.execute(ddl);
            for (int i = 1; i <= 25; i++) {
                st.execute("INSERT INTO T1 VALUES (" + i + ", 't1-" + i + "')");
                st.execute("INSERT INTO T2 VALUES (" + i + ", 't2-" + i + "')");
            }
        }
        JdbcCopyAndMaskRunner.CopyMaskOptions opts = new JdbcCopyAndMaskRunner.CopyMaskOptions(
                null, MaskingConfig.FkHandlingMode.IGNORE_FKS, false, 0, 2, List.of(), Map.of(), Map.of());

        Path csvDir = tempDir.resolve("csv");
        try (CsvExporter csv = new CsvExporter(csvDir)) {
            var sum = new JdbcCopyAndMaskRunner().executeParallel(
                    () -> DriverManager.getConnection(url, "sa", ""), DialectType.GENERIC, plan, opts,
                    Map.of(), new DataMasker(1L, Locale.US, "s"), null, csv, null);
            assertThat(sum.totalRowsCopied()).isEqualTo(50L);
        }
        assertThat(Files.readAllLines(csvDir.resolve("T1.csv"))).hasSize(26);
        assertThat(Files.readAllLines(csvDir.resolve("T2.csv"))).hasSize(26);

        // Non-forkable sink with small spill threshold (5 rows) exercises disk spill + serialized replay
        RowSink.InMemory memSink = new RowSink.InMemory();
        try (StreamingRowSink s1 = StreamingRowSink.forParallelTable(memSink, memSink, 0, 5)) {
            TableDef t1 = schema.findTable("T1").orElseThrow();
            s1.onTableStart(t1, TableMode.GENERATE);
            for (int i = 0; i < 12; i++) {
                s1.onRow(new GeneratedRow(t1.id(), i, Map.of("ID", i, "VAL", "v-" + i), "COPY_MASK"));
            }
            s1.onTableEnd(t1, 12);
        }
        assertThat(memSink.rowsFor(TableId.of("T1"))).hasSize(12);
    }

    @Test
    void incrementalResumeWithOutOfOrderWatermarksDoesNotRecopyAlreadyCheckpointedPk(@TempDir Path tempDir) throws Exception {
        String ddl = "CREATE TABLE EVENTS (ID INT PRIMARY KEY, UPDATED_AT TIMESTAMP NOT NULL, NOTE VARCHAR(40));";
        SchemaModel schema = new DdlSchemaParser().parse(ddl, DialectType.GENERIC);
        ProjectConfig cfg = new ProjectConfig();
        GenerationPlan plan = new DependencyPlanner().plan(schema, cfg);
        TableDef events = schema.findTable("EVENTS").orElseThrow();
        String fp = CopyMaskCheckpointStore.computeSchemaFingerprint(events);

        String srcUrl = freshH2Url("ooo_src");
        try (Connection src = DriverManager.getConnection(srcUrl, "sa", ""); Statement st = src.createStatement()) {
            st.execute(ddl);
            st.execute("INSERT INTO EVENTS VALUES (1, TIMESTAMP '2026-01-01 10:00:00', 'already-copied')");
            st.execute("INSERT INTO EVENTS VALUES (2, TIMESTAMP '2026-01-01 10:00:00', 'same-ts-later-pk')");
            st.execute("INSERT INTO EVENTS VALUES (3, TIMESTAMP '2026-01-01 09:00:00', 'out-of-order-earlier-ts')");
            st.execute("INSERT INTO EVENTS VALUES (4, TIMESTAMP '2026-01-01 11:00:00', 'later-ts')");
        }

        FileCheckpointStore cpStore = new FileCheckpointStore(tempDir.resolve("cp"));
        // Prior COMPLETED baseline at 09:00
        cpStore.save(new CopyMaskCheckpointStore.TableCheckpoint(
                "run-prev", "EVENTS", CopyMaskCheckpointStore.TableStatus.COMPLETED,
                null, "2026-01-01T09:00", 0L, fp, Instant.parse("2026-01-01T09:00:00Z")));
        // Interrupted current run IN_PROGRESS at PK [1]
        cpStore.save(new CopyMaskCheckpointStore.TableCheckpoint(
                "run-resume", "EVENTS", CopyMaskCheckpointStore.TableStatus.IN_PROGRESS,
                "[\"1\"]", "2026-01-01T10:00", 1L, fp, Instant.parse("2026-01-01T10:05:00Z")));

        JdbcCopyAndMaskRunner.CopyMaskOptions opts = new JdbcCopyAndMaskRunner.CopyMaskOptions(
                null, MaskingConfig.FkHandlingMode.IGNORE_FKS, false, 0, 1, List.of(), Map.of(), Map.of())
                .withResumeAndDelta(cpStore, "run-resume", "run-resume", false,
                        "UPDATED_AT", "AUTO", null, Map.of(), 50, 0);

        RowSink.InMemory sink = new RowSink.InMemory();
        try (Connection src = DriverManager.getConnection(srcUrl, "sa", "")) {
            new JdbcCopyAndMaskRunner().execute(
                    src, DialectType.GENERIC, plan, opts, Map.of(), new DataMasker(1L, Locale.US, "k"), sink, null);
        }
        List<Object> copiedIds = sink.rowsFor(TableId.of("EVENTS")).stream()
                .map(r -> r.values().get("ID"))
                .toList();
        assertThat(copiedIds).containsExactly(2, 3, 4);
    }
}
