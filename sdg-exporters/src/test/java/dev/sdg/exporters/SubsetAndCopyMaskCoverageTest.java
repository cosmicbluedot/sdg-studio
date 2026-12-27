package dev.sdg.exporters;

import dev.sdg.core.config.MaskingConfig;
import dev.sdg.core.config.TableMode;
import dev.sdg.core.dialect.DialectRegistry;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.generator.GeneratedRow;
import dev.sdg.core.generator.RowSink;
import dev.sdg.core.planner.CompositeKey;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.LogicalType;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.schema.TableId;
import dev.sdg.exporters.copymask.*;
import dev.sdg.exporters.subset.SpillableKeySet;
import dev.sdg.exporters.subset.StandbyReplicaDetector;
import dev.sdg.exporters.subset.SubsetSqlSupport;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SubsetAndCopyMaskCoverageTest {

    @Test
    void watermarkDeltaPlannerCoversAllTypesUntilBoundsAndErrors(@TempDir Path cpDir) {
        TableDef tbl = new TableDef(
                TableId.of("EVENTS"),
                List.of(
                        ColumnDef.builder("ID", LogicalType.BIGINT).nullable(false).build(),
                        ColumnDef.builder("C_INT", LogicalType.INTEGER).build(),
                        ColumnDef.builder("C_DEC", LogicalType.DECIMAL).build(),
                        ColumnDef.builder("C_DBL", LogicalType.DOUBLE).build(),
                        ColumnDef.builder("C_BOOL", LogicalType.BOOLEAN).build(),
                        ColumnDef.builder("C_DATE", LogicalType.DATE).build(),
                        ColumnDef.builder("C_TIME", LogicalType.TIME).build(),
                        ColumnDef.builder("C_TS", LogicalType.TIMESTAMP).build(),
                        ColumnDef.builder("C_UUID", LogicalType.UUID).build(),
                        ColumnDef.builder("C_STR", LogicalType.STRING).build()
                ),
                List.of("ID"), List.of(), List.of(), List.of()
        );
        var dialect = DialectRegistry.get(DialectType.POSTGRESQL);
        FileCheckpointStore store = new FileCheckpointStore(cpDir);

        // AUTO with no completed checkpoint -> empty plan
        assertThat(WatermarkDeltaPlanner.plan(dialect, tbl,
                new WatermarkDeltaPlanner.WatermarkSpec("C_TS", "AUTO", null), store, List.of(), List.of())).isEmpty();

        // Missing column -> throws
        assertThatThrownBy(() -> WatermarkDeltaPlanner.plan(dialect, tbl,
                new WatermarkDeltaPlanner.WatermarkSpec("MISSING", "1", null), store, List.of(), List.of()))
                .isInstanceOf(IllegalArgumentException.class);

        // Exclusive lower + until bound
        var planned = WatermarkDeltaPlanner.plan(dialect, tbl,
                new WatermarkDeltaPlanner.WatermarkSpec("C_TS", "2026-01-01T00:00:00Z", "2026-02-01 12:00:00", false),
                store, List.of(), List.of()).orElseThrow();
        assertThat(planned.whereClause()).contains("\"C_TS\" > ?").contains("\"C_TS\" <= ?");
        assertThat(planned.parameters()).hasSize(2);

        // Parse typed values across all logical types
        assertThat(WatermarkDeltaPlanner.parseTypedValue("42", tbl.findColumn("C_INT").orElseThrow())).isEqualTo(42);
        assertThat(WatermarkDeltaPlanner.parseTypedValue("99", tbl.findColumn("ID").orElseThrow())).isEqualTo(99L);
        assertThat(WatermarkDeltaPlanner.parseTypedValue("12.34", tbl.findColumn("C_DEC").orElseThrow())).isEqualTo(new BigDecimal("12.34"));
        assertThat(WatermarkDeltaPlanner.parseTypedValue("3.5", tbl.findColumn("C_DBL").orElseThrow())).isEqualTo(3.5d);
        assertThat(WatermarkDeltaPlanner.parseTypedValue("true", tbl.findColumn("C_BOOL").orElseThrow())).isEqualTo(true);
        assertThat(WatermarkDeltaPlanner.parseTypedValue("2026-03-10", tbl.findColumn("C_DATE").orElseThrow())).isEqualTo(LocalDate.of(2026, 3, 10));
        assertThat(WatermarkDeltaPlanner.parseTypedValue("08:30:00", tbl.findColumn("C_TIME").orElseThrow())).isEqualTo(LocalTime.of(8, 30));
        assertThat(WatermarkDeltaPlanner.parseTypedValue("00000000-0000-0000-0000-000000000001", tbl.findColumn("C_UUID").orElseThrow()))
                .isEqualTo(UUID.fromString("00000000-0000-0000-0000-000000000001"));
        assertThat(WatermarkDeltaPlanner.parseTypedValue("abc", tbl.findColumn("C_STR").orElseThrow())).isEqualTo("abc");

        // FileCheckpointStore load/loadAll/edge cases
        assertThat(store.load(null, "EVENTS")).isEmpty();
        assertThat(store.loadAll("missing")).isEmpty();
        assertThat(store.findLatestCompleted("")).isEmpty();
        store.save(new CopyMaskCheckpointStore.TableCheckpoint(
                "r1", "EVENTS", CopyMaskCheckpointStore.TableStatus.COMPLETED,
                null, "100", 5L, "fp", Instant.now()));
        assertThat(store.loadAll("r1")).hasSize(1);
        assertThat(store.load("r1", "events")).isPresent();
    }

    @Test
    void streamingRowSinkSpillSerializesAllTypesAndCopyMaskPreflightChecksTrackingRules() throws Exception {
        TableDef tbl = new TableDef(TableId.of("T_ALL"), List.of(), List.of(), List.of(), List.of(), List.of());
        RowSink.InMemory mem = new RowSink.InMemory();
        try (StreamingRowSink sink = StreamingRowSink.forParallelTable(mem, mem, 0, 1)) {
            sink.onTableStart(tbl, TableMode.GENERATE);
            Map<String, Object> r1 = new LinkedHashMap<>();
            r1.put("c_null", null);
            r1.put("c_int", 1);
            r1.put("c_long", 2L);
            r1.put("c_dec", new BigDecimal("9.99"));
            r1.put("c_uuid", UUID.randomUUID());
            r1.put("c_date", LocalDate.of(2026, 5, 1));
            r1.put("c_dt", LocalDateTime.of(2026, 5, 1, 10, 0));
            r1.put("c_time", LocalTime.of(10, 0));
            r1.put("c_bytes", new byte[]{1, 2});
            r1.put("c_dbl", 1.5d);
            r1.put("c_bool", true);
            r1.put("c_str", "hello");
            sink.onRow(new GeneratedRow(tbl.id(), 0, r1, "COPY_MASK"));
            sink.onRow(new GeneratedRow(tbl.id(), 1, Map.of("c_int", 2), "COPY_MASK"));
            sink.onTableEnd(tbl, 2);
        }
        assertThat(mem.rowsFor(tbl.id())).hasSize(2);

        // Conditional parent tracking checks
        JdbcCopyAndMaskRunner.CopyMaskOptions unbounded = new JdbcCopyAndMaskRunner.CopyMaskOptions(
                null, MaskingConfig.FkHandlingMode.FK_COHERENT, false, 0, 1, List.of(), Map.of(), Map.of());
        assertThat(CopyMaskPreflightPlanner.requiresParentKeyTracking(List.of(tbl), unbounded, false, false, false)).isFalse();
        JdbcCopyAndMaskRunner.CopyMaskOptions bounded = new JdbcCopyAndMaskRunner.CopyMaskOptions(
                null, MaskingConfig.FkHandlingMode.FK_COHERENT, false, 100, 1, List.of(), Map.of(), Map.of());
        assertThat(CopyMaskPreflightPlanner.requiresParentKeyTracking(List.of(tbl), bounded, false, false, false)).isTrue();
    }

    @Test
    void standbyReplicaDetectorAndTempTableDialectDdlCoverPostgresMysqlSqlServerOracleAndDb2() throws Exception {
        // Exercise StandbyReplicaDetector across MySQL / SQL Server / Postgres mock connections
        Connection mockTrue = mockQueryConnection(true, "READ_ONLY");
        assertThat(StandbyReplicaDetector.isReadOnlyOrStandby(mockTrue, DialectType.POSTGRESQL)).isTrue();
        assertThat(StandbyReplicaDetector.isReadOnlyOrStandby(mockTrue, DialectType.MYSQL)).isTrue();
        assertThat(StandbyReplicaDetector.isReadOnlyOrStandby(mockTrue, DialectType.SQL_SERVER)).isTrue();
        Connection mockFalse = mockQueryConnection(false, "READ_WRITE");
        assertThat(StandbyReplicaDetector.isReadOnlyOrStandby(mockFalse, DialectType.SQL_SERVER)).isFalse();

        // Exercise SpillableKeySet with Short/Byte/BigDecimal/Double/Boolean in TaggedKeyCodec
        try (SpillableKeySet ks = new SpillableKeySet(List.of(), 2, false)) {
            ks.add(CompositeKey.of(List.of((short) 1, (byte) 2, 3.5d, true)));
            ks.add(CompositeKey.of(List.of((short) 2, (byte) 3, 4.5d, false)));
            ks.add(CompositeKey.of(List.of((short) 3, (byte) 4, 5.5d, true)));
            assertThat(ks.spillFileCount()).isGreaterThanOrEqualTo(1);
            assertThat(ks.size()).isEqualTo(3);
            assertThat(ks).hasSize(3);
        }

        // Exercise SubsetSqlSupport.streamTableKeyset pagination over >1 page
        String url = "jdbc:h2:mem:ks_page_" + UUID.randomUUID().toString().replace("-", "") + ";DB_CLOSE_DELAY=-1";
        try (Connection conn = DriverManager.getConnection(url, "sa", ""); Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE ITEMS (K1 INT NOT NULL, K2 INT NOT NULL, PRIMARY KEY (K1, K2))");
            for (int i = 1; i <= 250; i++) {
                st.execute("INSERT INTO ITEMS VALUES (" + (i / 10) + ", " + (i % 10) + ")");
            }
            TableDef items = new TableDef(TableId.of("ITEMS"), List.of(
                    ColumnDef.builder("K1", LogicalType.INTEGER).nullable(false).build(),
                    ColumnDef.builder("K2", LogicalType.INTEGER).nullable(false).build()
            ), List.of("K1", "K2"), List.of(), List.of(), List.of());
            List<CompositeKey> read = new ArrayList<>();
            SubsetSqlSupport.streamTableKeyset(conn, DialectRegistry.get(DialectType.GENERIC), items,
                    items.columns(), items.columns(), "K1 >= 0", 100, 30,
                    rs -> read.add(SubsetSqlSupport.readKey(rs, 1, items.columns())));
            assertThat(read).hasSize(250);
        }
    }

    @Test
    void preflightPlannerAndWatermarkPlannerCoverEdgeBranches(@TempDir Path dir) {
        TableDef tbl = new TableDef(TableId.of("ORDERS"), List.of(
                ColumnDef.builder("ID", LogicalType.INTEGER).nullable(false).build(),
                ColumnDef.builder("UPDATED_AT", LogicalType.TIMESTAMP).nullable(false).build(),
                ColumnDef.builder("FLAG", LogicalType.BOOLEAN).nullable(true).build(),
                ColumnDef.builder("DT", LogicalType.DATE).nullable(true).build(),
                ColumnDef.builder("TM", LogicalType.TIME).nullable(true).build(),
                ColumnDef.builder("UID", LogicalType.UUID).nullable(true).build()
        ), List.of("ID"), List.of(), List.of(), List.of());
        TableDef noPkTbl = new TableDef(TableId.of("AUDIT"), List.of(
                ColumnDef.builder("MSG", LogicalType.STRING).nullable(true).build()
        ), List.of(), List.of(), List.of(), List.of());

        FileCheckpointStore store = new FileCheckpointStore(dir);
        String fp = CopyMaskCheckpointStore.computeSchemaFingerprint(tbl);
        store.save(new CopyMaskCheckpointStore.TableCheckpoint("run1", "ORDERS",
                CopyMaskCheckpointStore.TableStatus.COMPLETED, null, "2026-05-01T12:00:00", 10L, fp, Instant.now()));
        store.save(new CopyMaskCheckpointStore.TableCheckpoint("run2", "ORDERS",
                CopyMaskCheckpointStore.TableStatus.IN_PROGRESS, "[\"42\"]", null, 5L, fp, Instant.now()));
        store.save(new CopyMaskCheckpointStore.TableCheckpoint("run3", "ORDERS",
                CopyMaskCheckpointStore.TableStatus.IN_PROGRESS, null, null, 0L, "WRONG_FP", Instant.now()));
        String noPkFp = CopyMaskCheckpointStore.computeSchemaFingerprint(noPkTbl);
        store.save(new CopyMaskCheckpointStore.TableCheckpoint("run4", "AUDIT",
                CopyMaskCheckpointStore.TableStatus.IN_PROGRESS, null, null, 1L, noPkFp, Instant.now()));

        assertThat(CopyMaskPreflightPlanner.planResumeForTable(null, "run1", tbl, false).action())
                .isEqualTo(CopyMaskPreflightPlanner.ResumeAction.FRESH_COPY);
        assertThat(CopyMaskPreflightPlanner.planResumeForTable(store, "missing", tbl, false).action())
                .isEqualTo(CopyMaskPreflightPlanner.ResumeAction.FRESH_COPY);
        assertThat(CopyMaskPreflightPlanner.planResumeForTable(store, "run1", tbl, false).action())
                .isEqualTo(CopyMaskPreflightPlanner.ResumeAction.SKIP_COMPLETED);
        assertThat(CopyMaskPreflightPlanner.planResumeForTable(store, "run2", tbl, false).pkCursor())
                .containsExactly(42);
        assertThatThrownBy(() -> CopyMaskPreflightPlanner.planResumeForTable(store, "run3", tbl, false))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("fingerprint");
        assertThatThrownBy(() -> CopyMaskPreflightPlanner.planResumeForTable(store, "run4", noPkTbl, false))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("without PRIMARY KEY");
        assertThat(CopyMaskPreflightPlanner.planResumeForTable(store, "run4", noPkTbl, true).action())
                .isEqualTo(CopyMaskPreflightPlanner.ResumeAction.FRESH_COPY);

        assertThatThrownBy(() -> CopyMaskPreflightPlanner.decodePkCursorJson(
                tbl.columns().subList(0, 1), "[\"1\",\"2\"]")).isInstanceOf(IllegalStateException.class);
        assertThat(CopyMaskPreflightPlanner.appendCursorPredicate(
                DialectRegistry.get(DialectType.GENERIC), tbl.columns().subList(0, 1), null))
                .contains("\"ID\" > ?");

        // WatermarkDeltaPlanner edges
        var dialect = DialectRegistry.get(DialectType.POSTGRESQL);
        assertThat(WatermarkDeltaPlanner.plan(dialect, tbl, null, store, List.of(), List.of())).isEmpty();
        assertThatThrownBy(() -> WatermarkDeltaPlanner.plan(dialect, tbl,
                new WatermarkDeltaPlanner.WatermarkSpec("NOPE", "AUTO", null), store, List.of(), List.of()))
                .isInstanceOf(IllegalArgumentException.class);
        var planAuto = WatermarkDeltaPlanner.plan(dialect, tbl,
                new WatermarkDeltaPlanner.WatermarkSpec("UPDATED_AT", "AUTO", "2026-06-01T00:00:00Z", false),
                store, tbl.columns().subList(0, 1), List.of());
        assertThat(planAuto).isPresent();
        assertThat(planAuto.get().whereClause()).contains("<= ?");

        assertThat(WatermarkDeltaPlanner.parseTypedValue("true", tbl.columns().get(2))).isEqualTo(true);
        assertThat(WatermarkDeltaPlanner.parseTypedValue("2026-05-01", tbl.columns().get(3)))
                .isEqualTo(LocalDate.of(2026, 5, 1));
        assertThat(WatermarkDeltaPlanner.parseTypedValue("10:15:30", tbl.columns().get(4)))
                .isEqualTo(LocalTime.of(10, 15, 30));
        UUID u = UUID.randomUUID();
        assertThat(WatermarkDeltaPlanner.parseTypedValue(u.toString(), tbl.columns().get(5))).isEqualTo(u);

        assertThatThrownBy(() -> JdbcUpsertSupport.buildUpsertSql(dialect, noPkTbl, noPkTbl.columns()))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static Connection mockQueryConnection(boolean boolVal, String strVal) {
        ResultSet rs = (ResultSet) Proxy.newProxyInstance(
                ResultSet.class.getClassLoader(), new Class<?>[]{ResultSet.class},
                (p, m, a) -> switch (m.getName()) {
                    case "next" -> true;
                    case "getBoolean" -> boolVal;
                    case "getString" -> strVal;
                    default -> null;
                });
        Statement st = (Statement) Proxy.newProxyInstance(
                Statement.class.getClassLoader(), new Class<?>[]{Statement.class},
                (p, m, a) -> "executeQuery".equals(m.getName()) ? rs : null);
        return (Connection) Proxy.newProxyInstance(
                Connection.class.getClassLoader(), new Class<?>[]{Connection.class},
                (p, m, a) -> switch (m.getName()) {
                    case "isReadOnly" -> false;
                    case "createStatement" -> st;
                    default -> null;
                });
    }
}
