package dev.sdg.core.generator;

import dev.sdg.core.benchmark.EnterpriseChaosSpec;
import dev.sdg.core.benchmark.EnterpriseChaosWorkloadBuilder;
import dev.sdg.core.config.BusinessInvariantConfig;
import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.TableConfig;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.parser.DdlSchemaParser;
import dev.sdg.core.planner.DependencyPlanner;
import dev.sdg.core.planner.GenerationPlan;
import dev.sdg.core.schema.*;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;

class MulticoreAndStreamingScaleTest {

    @Test
    void virtualSequencePoolRepresentsMillionRowsInConstantMemoryAndSpillsCleanlyOnMismatch() {
        ColumnDef idCol = ColumnDef.builder("id", LogicalType.BIGINT).identity(true).nullable(false).build();
        TableDef table = new TableDef(TableId.of("app", "big_parents"), List.of(idCol), List.of("id"), List.of(), List.of(), List.of());
        assertThat(VirtualSequencePool.isEligible(table, List.of("id"), false)).isTrue();
        assertThat(VirtualSequencePool.isEligible(table, List.of("id"), true)).isFalse();

        VirtualSequencePool pool = new VirtualSequencePool(table, idCol);
        TableColumnLayout layout = TableColumnLayout.forTable(table);
        int[] indices = pool.mapLayoutIndices(layout);
        IndexedRow row = new IndexedRow(layout);

        for (int i = 0; i < 100_000; i++) {
            row.putByIndex(0, 1000L + i * 2L);
            pool.addProjected(row, indices);
        }
        assertThat(pool.isVirtual()).isTrue();
        assertThat(pool.size()).isEqualTo(100_000);
        assertThat(pool.columnIndex("ID")).isEqualTo(0);
        assertThat(pool.getValue(0, 0)).isEqualTo(1000L);
        assertThat(pool.getValue(99_999, 0)).isEqualTo(1000L + 99_999L * 2L);
        assertThat(CaseInsensitiveRowView.getCI(pool.get(42), "ID")).isEqualTo(1084L);

        // Non-monotonic value triggers seamless spill to ColumnarRowPool
        row.putByIndex(0, 999_999_999L);
        pool.addProjected(row, indices);
        assertThat(pool.isVirtual()).isFalse();
        assertThat(pool.size()).isEqualTo(100_001);
        assertThat(pool.getValue(0, 0)).isEqualTo(1000L);
        assertThat(pool.getValue(42, 0)).isEqualTo(1084L);
        assertThat(pool.getValue(100_000, 0)).isEqualTo(999_999_999L);
    }

    @Test
    void multicoreComponentExecutionMatchesSingleThreadBitForBit() throws Exception {
        EnterpriseChaosSpec.Options opts = new EnterpriseChaosSpec.Options(
                60, 4, 12_000L, DialectType.POSTGRESQL, 20260401L, true);
        EnterpriseChaosSpec.Workload w1 = EnterpriseChaosWorkloadBuilder.build(opts);
        w1.config().setWorkers(1);
        EnterpriseChaosSpec.Workload w4 = EnterpriseChaosWorkloadBuilder.build(opts);
        w4.config().setWorkers(4);

        DigestSink sink1 = new DigestSink();
        DigestSink sink4 = new DigestSink();

        SyntheticDataGenerator gen = new SyntheticDataGenerator();
        QualityReport qr1 = gen.generate(w1.schema(), w1.config(), sink1);
        QualityReport qr4 = gen.generate(w4.schema(), w4.config(), sink4);

        assertThat(qr4.totalRowsGenerated()).isEqualTo(qr1.totalRowsGenerated());
        assertThat(qr4.allAssertionsPassed()).isTrue();
        assertThat(qr4.assertions()).isEqualTo(qr1.assertions());
        assertThat(qr4.tables()).isEqualTo(qr1.tables());
        assertThat(qr4.statisticalFidelity()).isEqualTo(qr1.statisticalFidelity());

        assertThat(sink4.tableDigests.keySet()).containsExactlyInAnyOrderElementsOf(sink1.tableDigests.keySet());
        for (Map.Entry<TableId, String> e : sink1.tableDigests.entrySet()) {
            assertThat(sink4.tableDigests.get(e.getKey()))
                    .as("SHA-256 digest for table %s (1-thread vs 4-thread)", e.getKey())
                    .isEqualTo(e.getValue());
        }
    }

    @Test
    void completeConnectivityGraphMergesRollupsAndCrossTableInvariants() {
        SchemaModel schema = new DdlSchemaParser().parse("""
                CREATE TABLE app.a (id INT PRIMARY KEY, total INT);
                CREATE TABLE app.b (id INT PRIMARY KEY, a_id INT, amt INT);
                CREATE TABLE app.c (id INT PRIMARY KEY);
                """, DialectType.POSTGRESQL);

        ProjectConfig cfg = new ProjectConfig();
        TableConfig tcA = new TableConfig();
        TableConfig.RollupRuleConfig rollup = new TableConfig.RollupRuleConfig("total", "app.b", "amt", "SUM");
        tcA.setRollups(List.of(rollup));
        cfg.getTables().put("app.a", tcA);

        BusinessInvariantConfig inv = new BusinessInvariantConfig();
        inv.setName("a_to_c");
        inv.setType(BusinessInvariantConfig.InvariantType.PARENT_CHILD_CARDINALITY);
        inv.setTable("app.a");
        inv.setChildTable("app.c");
        cfg.setInvariants(List.of(inv));

        GenerationPlan plan = new DependencyPlanner().plan(schema, cfg);
        assertThat(plan.components()).hasSize(1);
        assertThat(plan.components().getFirst()).hasSize(3);
    }

    @Test
    void streamingParentCardinalityGeneratesExactDeterministicChildRows() throws Exception {
        SchemaModel schema = new DdlSchemaParser().parse("""
                CREATE TABLE shop.customers (
                    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                    tier VARCHAR(16) NOT NULL
                );
                CREATE TABLE shop.orders (
                    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                    customer_id BIGINT NOT NULL REFERENCES shop.customers(id),
                    amount DECIMAL(10, 2) NOT NULL
                );
                """, DialectType.POSTGRESQL);

        ProjectConfig cfg = new ProjectConfig();
        cfg.setSeed(99L);
        TableConfig tcCust = new TableConfig();
        tcCust.setRows(200);
        TableConfig tcOrd = new TableConfig();
        tcOrd.setMinPerParent(2);
        tcOrd.setMaxPerParent(5);
        cfg.getTables().put("shop.customers", tcCust);
        cfg.getTables().put("shop.orders", tcOrd);

        RowSink.InMemory sinkA = new RowSink.InMemory();
        RowSink.InMemory sinkB = new RowSink.InMemory();
        new SyntheticDataGenerator().generate(schema, cfg, sinkA);
        new SyntheticDataGenerator().generate(schema, cfg, sinkB);

        List<GeneratedRow> ordersA = sinkA.rowsFor(TableId.of("shop", "orders"));
        List<GeneratedRow> ordersB = sinkB.rowsFor(TableId.of("shop", "orders"));
        assertThat(ordersA).hasSizeBetween(400, 1000);
        assertThat(ordersA).isEqualTo(ordersB);
    }

    private static final class DigestSink implements RowSink {
        final Map<TableId, String> tableDigests = new ConcurrentHashMap<>();
        private TableId activeTable;
        private MessageDigest activeDigest;

        @Override
        public boolean supportsParallelComponents() {
            return true;
        }

        @Override
        public RowSink forkForComponent(int componentIndex) {
            return new ForkedDigestSink(tableDigests);
        }

        @Override
        public void onTableStart(TableDef table, dev.sdg.core.config.TableMode mode) {
            activeTable = table.id();
            activeDigest = newSha256();
        }

        @Override
        public void onRow(GeneratedRow row) {
            updateDigest(activeDigest, row);
        }

        @Override
        public void onTableEnd(TableDef table, long rowsEmitted) {
            if (activeTable != null && activeDigest != null) {
                tableDigests.put(activeTable, HexFormat.of().formatHex(activeDigest.digest()));
            }
        }

        private static MessageDigest newSha256() {
            try {
                return MessageDigest.getInstance("SHA-256");
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }

        private static void updateDigest(MessageDigest md, GeneratedRow row) {
            for (Map.Entry<String, Object> e : row.values().entrySet()) {
                md.update(e.getKey().getBytes(StandardCharsets.UTF_8));
                md.update((byte) '=');
                md.update(String.valueOf(e.getValue()).getBytes(StandardCharsets.UTF_8));
                md.update((byte) ';');
            }
            md.update((byte) '\n');
        }

        private static final class ForkedDigestSink implements RowSink {
            private final Map<TableId, String> shared;
            private TableId activeTable;
            private MessageDigest activeDigest;

            ForkedDigestSink(Map<TableId, String> shared) {
                this.shared = shared;
            }

            @Override
            public void onTableStart(TableDef table, dev.sdg.core.config.TableMode mode) {
                activeTable = table.id();
                activeDigest = newSha256();
            }

            @Override
            public void onRow(GeneratedRow row) {
                updateDigest(activeDigest, row);
            }

            @Override
            public void onTableEnd(TableDef table, long rowsEmitted) {
                if (activeTable != null && activeDigest != null) {
                    shared.put(activeTable, HexFormat.of().formatHex(activeDigest.digest()));
                }
            }
        }
    }
}
