package dev.sdg.exporters;

import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.TableMode;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.generator.GeneratedRow;
import dev.sdg.core.planner.GenerationPlan;
import dev.sdg.core.planner.TablePlan;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.LogicalType;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.schema.TableId;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Verifies {@link DeferredUpdateBatcher} batching, SQL-shape switching, lifecycle flushes
 * ({@code onTableStart}, {@code flush()}, {@code close()}), and clean mid-batch rollback
 * without poisoning {@code close()}.
 */
class DeferredUpdateBatcherTest {

    @Test
    void batchesUpdatesSwitchesSqlShapesAndFlushesOnLifecycleBoundaries() throws Exception {
        String url = "jdbc:h2:mem:deferred_batch_" + System.nanoTime() + ";DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1";
        try (Connection conn = DriverManager.getConnection(url, "sa", "")) {
            try (Statement st = conn.createStatement()) {
                st.execute("""
                        CREATE TABLE accounts (
                            id BIGINT PRIMARY KEY,
                            total_amt DECIMAL(12, 2),
                            note VARCHAR(40)
                        )
                        """);
                st.execute("CREATE TABLE audit_log (id BIGINT PRIMARY KEY, msg VARCHAR(40))");
            }

            TableId acctId = TableId.of("accounts");
            TableDef acct = new TableDef(acctId, List.of(
                    ColumnDef.builder("id", LogicalType.BIGINT).nullable(false).build(),
                    ColumnDef.builder("total_amt", LogicalType.DECIMAL).precision(12).scale(2).nullable(true).build(),
                    ColumnDef.builder("note", LogicalType.STRING).length(40).nullable(true).build()
            ), List.of("id"), List.of(), List.of(), List.of());

            TableId auditId = TableId.of("audit_log");
            TableDef audit = new TableDef(auditId, List.of(
                    ColumnDef.builder("id", LogicalType.BIGINT).nullable(false).build(),
                    ColumnDef.builder("msg", LogicalType.STRING).length(40).nullable(true).build()
            ), List.of("id"), List.of(), List.of(), List.of());

            ProjectConfig cfg = new ProjectConfig();
            cfg.setDialect(DialectType.GENERIC);
            cfg.setChunkCommitSize(3);

            GenerationPlan plan = new GenerationPlan(
                    List.of(
                            new TablePlan(acct, TableMode.GENERATE, 4, List.of(), List.of(), List.of()),
                            new TablePlan(audit, TableMode.GENERATE, 1, List.of(), List.of(), List.of())
                    ),
                    List.of(auditId, acctId),
                    List.of()
            );

            try (JdbcBatchExporter exporter = new JdbcBatchExporter(
                    conn, url, cfg, plan, JdbcBatchExporter.LoadMode.APPEND, true, null)) {
                exporter.onTableStart(acct, TableMode.GENERATE);
                for (long i = 1; i <= 4; i++) {
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("id", i);
                    row.put("total_amt", BigDecimal.ZERO);
                    row.put("note", "init");
                    exporter.onRow(new GeneratedRow(acctId, i - 1, row, null));
                }
                exporter.onTableEnd(acct, 4);

                // 1. Batch of 3 hits chunkCommitSize=3 and auto-flushes
                exporter.onDeferredUpdate(acctId, Map.of("id", 1L), Map.of("total_amt", new BigDecimal("10.50")));
                exporter.onDeferredUpdate(acctId, Map.of("id", 2L), Map.of("total_amt", new BigDecimal("20.25")));
                exporter.onDeferredUpdate(acctId, Map.of("id", 3L), Map.of("total_amt", new BigDecimal("30.00")));

                // 2. Different SQL shape (2 SET columns) triggers shape-switch flush; then onTableStart flushes it
                Map<String, Object> twoCols = new LinkedHashMap<>();
                twoCols.put("note", "rolled-up");
                twoCols.put("total_amt", new BigDecimal("40.75"));
                exporter.onDeferredUpdate(acctId, Map.of("id", 4L), twoCols);

                exporter.onTableStart(audit, TableMode.GENERATE);
                exporter.onRow(new GeneratedRow(auditId, 0, Map.of("id", 1L, "msg", "done"), null));
                exporter.onTableEnd(audit, 1);

                // 3. Final deferred update flushed explicitly by flush() / close()
                exporter.onDeferredUpdate(acctId, Map.of("id", 1L), Map.of("note", "final-note"));
                exporter.flush();
            }

            assertThat(conn.getAutoCommit()).isTrue();
            try (Statement st = conn.createStatement();
                 ResultSet rs = st.executeQuery("SELECT id, total_amt, note FROM accounts ORDER BY id")) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getBigDecimal("total_amt")).isEqualByComparingTo("10.50");
                assertThat(rs.getString("note")).isEqualTo("final-note");

                assertThat(rs.next()).isTrue();
                assertThat(rs.getBigDecimal("total_amt")).isEqualByComparingTo("20.25");

                assertThat(rs.next()).isTrue();
                assertThat(rs.getBigDecimal("total_amt")).isEqualByComparingTo("30.00");

                assertThat(rs.next()).isTrue();
                assertThat(rs.getBigDecimal("total_amt")).isEqualByComparingTo("40.75");
                assertThat(rs.getString("note")).isEqualTo("rolled-up");
            }
        }
    }

    @Test
    void midBatchErrorRollsBackCleanlyWithoutPoisoningClose() throws Exception {
        String url = "jdbc:h2:mem:deferred_err_" + System.nanoTime() + ";DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1";
        try (Connection conn = DriverManager.getConnection(url, "sa", "")) {
            try (Statement st = conn.createStatement()) {
                st.execute("CREATE TABLE items (id BIGINT PRIMARY KEY, code VARCHAR(4) NOT NULL)");
            }

            TableId itemsId = TableId.of("items");
            TableDef items = new TableDef(itemsId, List.of(
                    ColumnDef.builder("id", LogicalType.BIGINT).nullable(false).build(),
                    ColumnDef.builder("code", LogicalType.STRING).length(4).nullable(false).build()
            ), List.of("id"), List.of(), List.of(), List.of());

            ProjectConfig cfg = new ProjectConfig();
            cfg.setDialect(DialectType.GENERIC);
            cfg.setChunkCommitSize(4);

            GenerationPlan plan = new GenerationPlan(
                    List.of(new TablePlan(items, TableMode.GENERATE, 2, List.of(), List.of(), List.of())),
                    List.of(itemsId),
                    List.of()
            );

            JdbcBatchExporter exporter = new JdbcBatchExporter(
                    conn, url, cfg, plan, JdbcBatchExporter.LoadMode.APPEND, true, null);
            try {
                exporter.onTableStart(items, TableMode.GENERATE);
                exporter.onRow(new GeneratedRow(itemsId, 0, Map.of("id", 1L, "code", "OK1"), null));
                exporter.onRow(new GeneratedRow(itemsId, 1, Map.of("id", 2L, "code", "OK2"), null));
                exporter.onTableEnd(items, 2);

                // First update valid, second violates VARCHAR(4) length constraint on batch flush
                exporter.onDeferredUpdate(itemsId, Map.of("id", 1L), Map.of("code", "NEW1"));
                exporter.onDeferredUpdate(itemsId, Map.of("id", 2L), Map.of("code", "TOO_LONG_VALUE"));

                assertThatThrownBy(exporter::flush)
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessageContaining("Failed deferred FK update");
            } finally {
                // close() must NOT throw a secondary exception or re-execute the failed batch
                exporter.close();
            }

            assertThat(conn.getAutoCommit()).isTrue();
            try (Statement st = conn.createStatement();
                 ResultSet rs = st.executeQuery("SELECT code FROM items WHERE id = 1")) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getString(1)).isEqualTo("OK1"); // rolled back!
            }
        }
    }
}
