package dev.sdg.core.generator;

import dev.sdg.core.config.BusinessInvariantConfig;
import dev.sdg.core.config.ColumnRuleConfig;
import dev.sdg.core.config.GeneratorType;
import dev.sdg.core.config.LogicalUniqueKeyConfig;
import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.TableConfig;
import dev.sdg.core.config.TableMode;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.parser.DdlSchemaParser;
import dev.sdg.core.planner.DependencyPlanner;
import dev.sdg.core.planner.GenerationPlan;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.ForeignKeyDef;
import dev.sdg.core.schema.LogicalType;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.schema.TableId;
import dev.sdg.core.schema.UniqueConstraintDef;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Bounded-heap streaming scale and referential-integrity proof across a realistic 13-table,
 * 4-tier FK DAG (dimensions -> core entities -> transactions -> high-volume leaf facts).
 * <p>
 * Defaults to {@code -Dsdg.scale.rows=250000} (~2–5s in standard {@code mvn verify}), and supports
 * {@code MAVEN_OPTS="-Xmx512m" mvn -B -pl sdg-core test -Dtest=StreamingScaleAndMemoryTest -Dsdg.scale.rows=10000000}
 * for full 10M-row bounded-heap verification.
 */
class StreamingScaleAndMemoryTest {

    private static final Logger log = LoggerFactory.getLogger(StreamingScaleAndMemoryTest.class);
    private static final int DEFAULT_SCALE_ROWS = 250_000;

    private static final String SCALE_DAG_DDL = """
            CREATE TABLE scale.regions (
                region_id   INT PRIMARY KEY,
                region_code VARCHAR(8) NOT NULL
            );

            CREATE TABLE scale.currencies (
                currency_id INT PRIMARY KEY,
                iso_code    CHAR(3) NOT NULL
            );

            CREATE TABLE scale.warehouses (
                warehouse_id INT PRIMARY KEY,
                region_id    INT NOT NULL REFERENCES scale.regions (region_id),
                capacity     INT NOT NULL CHECK (capacity BETWEEN 100 AND 100000)
            );

            CREATE TABLE scale.categories (
                category_id INT PRIMARY KEY,
                tier        VARCHAR(12) NOT NULL
            );

            CREATE TABLE scale.customers (
                customer_id INT PRIMARY KEY,
                region_id   INT NOT NULL REFERENCES scale.regions (region_id),
                segment     VARCHAR(16) NOT NULL,
                credit_lim  INT NOT NULL CHECK (credit_lim BETWEEN 500 AND 250000)
            );

            CREATE TABLE scale.products (
                product_id  INT PRIMARY KEY,
                category_id INT NOT NULL REFERENCES scale.categories (category_id),
                currency_id INT NOT NULL REFERENCES scale.currencies (currency_id),
                unit_price  DECIMAL(10, 2) NOT NULL CHECK (unit_price BETWEEN 1.00 AND 5000.00)
            );

            CREATE TABLE scale.accounts (
                account_id  INT PRIMARY KEY,
                customer_id INT NOT NULL REFERENCES scale.customers (customer_id),
                currency_id INT NOT NULL REFERENCES scale.currencies (currency_id),
                status      VARCHAR(12) NOT NULL
            );

            CREATE TABLE scale.orders (
                order_id     INT PRIMARY KEY,
                customer_id  INT NOT NULL REFERENCES scale.customers (customer_id),
                warehouse_id INT NOT NULL REFERENCES scale.warehouses (warehouse_id),
                currency_id  INT NOT NULL REFERENCES scale.currencies (currency_id),
                status       VARCHAR(12) NOT NULL,
                total_amount DECIMAL(12, 2) NOT NULL CHECK (total_amount BETWEEN 1.00 AND 50000.00)
            );

            CREATE TABLE scale.shipments (
                shipment_id  INT PRIMARY KEY,
                order_id     INT NOT NULL REFERENCES scale.orders (order_id),
                warehouse_id INT NOT NULL REFERENCES scale.warehouses (warehouse_id),
                carrier      VARCHAR(16) NOT NULL
            );

            CREATE TABLE scale.order_items (
                item_id     BIGINT PRIMARY KEY,
                order_id    INT NOT NULL REFERENCES scale.orders (order_id),
                product_id  INT NOT NULL REFERENCES scale.products (product_id),
                qty         INT NOT NULL CHECK (qty BETWEEN 1 AND 25),
                unit_price  DECIMAL(10, 2) NOT NULL CHECK (unit_price BETWEEN 1.00 AND 5000.00)
            );

            CREATE TABLE scale.payments (
                payment_id  BIGINT PRIMARY KEY,
                order_id    INT NOT NULL REFERENCES scale.orders (order_id),
                account_id  INT NOT NULL REFERENCES scale.accounts (account_id),
                currency_id INT NOT NULL REFERENCES scale.currencies (currency_id),
                amount      DECIMAL(12, 2) NOT NULL CHECK (amount BETWEEN 1.00 AND 50000.00),
                method      VARCHAR(12) NOT NULL
            );

            CREATE TABLE scale.ledger_entries (
                entry_id    BIGINT PRIMARY KEY,
                account_id  INT NOT NULL REFERENCES scale.accounts (account_id),
                currency_id INT NOT NULL REFERENCES scale.currencies (currency_id),
                amount      DECIMAL(12, 2) NOT NULL CHECK (amount BETWEEN 1.00 AND 25000.00),
                direction   CHAR(1) NOT NULL
            );

            CREATE TABLE scale.shipment_events (
                event_id     BIGINT PRIMARY KEY,
                shipment_id  INT NOT NULL REFERENCES scale.shipments (shipment_id),
                warehouse_id INT NOT NULL REFERENCES scale.warehouses (warehouse_id),
                event_type   VARCHAR(16) NOT NULL
            );
            """;

    @Test
    void streamsMultiTableDagWithExactRowCountsFullFkIntegrityAndBoundedHeap() throws Exception {
        int totalTargetRows = Integer.getInteger("sdg.scale.rows", DEFAULT_SCALE_ROWS);
        assertThat(totalTargetRows).isGreaterThanOrEqualTo(10_000);

        SchemaModel schema = new DdlSchemaParser().parse(SCALE_DAG_DDL, DialectType.POSTGRESQL);
        Map<String, Integer> expectedRowsByTable = allocateRowCounts(totalTargetRows);
        ProjectConfig config = buildConfig(expectedRowsByTable);

        // Verify ParentProjectionAnalyzer schedules parent-pool eviction before the final table finishes
        GenerationPlan plan = new DependencyPlanner().plan(schema, config);
        ParentProjectionAnalyzer.ProjectionPlan projection = ParentProjectionAnalyzer.analyze(plan, config);
        int lastStep = plan.insertOrder().size() - 1;
        long earlyEvictedParents = projection.lastConsumerIndexByParent().values().stream()
                .filter(idx -> idx < lastStep)
                .count();
        assertThat(earlyEvictedParents)
                .as("Parent pools must be evicted ahead of leaf tables to keep heap bounded")
                .isGreaterThanOrEqualTo(5L);

        // Verify leaf tables retain zero columns in parentPools
        for (String leaf : List.of("scale.order_items", "scale.payments", "scale.ledger_entries", "scale.shipment_events")) {
            assertThat(projection.retainedColumns(TableId.parse(leaf, null, null))).isEmpty();
        }

        CountingAndFkValidatingSink sink = new CountingAndFkValidatingSink(schema, totalTargetRows);
        long startNanos = System.nanoTime();
        QualityReport report = new SyntheticDataGenerator().generate(schema, config, sink);
        long elapsedMs = Math.max(1L, (System.nanoTime() - startNanos) / 1_000_000L);

        assertThat(report.totalRowsGenerated()).isEqualTo(totalTargetRows);
        assertThat(report.allForeignKeysVerified()).isTrue();
        assertThat(report.allAssertionsPassed()).isTrue();
        assertThat(report.assertions()).hasSize(2).allSatisfy(a -> assertThat(a.passed()).isTrue());

        // Exact row count verification across all 13 tables
        assertThat(sink.totalRowsSeen).isEqualTo(totalTargetRows);
        for (Map.Entry<String, Integer> e : expectedRowsByTable.entrySet()) {
            TableId id = TableId.parse(e.getKey(), null, null);
            assertThat(sink.rowsPerTable.getOrDefault(id, 0L))
                    .as("Row count for %s", e.getKey())
                    .isEqualTo(e.getValue().longValue());
        }

        // 100% exhaustive FK integrity across every single child row
        assertThat(sink.fkChecksPerformed).isGreaterThan(totalTargetRows);
        assertThat(sink.fkViolations).isZero();

        // Bounded-heap verification: settled post-GC heap must stay well below max heap and not scale linearly with rows
        long maxHeapBytes = Runtime.getRuntime().maxMemory();
        long peakSettledBytes = sink.peakSettledHeapBytes;
        long finalSettledBytes = measureSettledHeapBytes();
        long maxAllowedBytes = Math.min((long) (maxHeapBytes * 0.85), 384L * 1024L * 1024L);

        log.info(String.format(Locale.ROOT,
                "Scale test complete: %,d rows across 13 tables in %,d ms (%,.0f rows/s), "
                        + "FK checks=%,d (0 violations), peakSettledHeap=%.1f MiB, finalSettledHeap=%.1f MiB, maxHeap=%.1f MiB",
                totalTargetRows, elapsedMs, (totalTargetRows * 1000.0) / elapsedMs,
                sink.fkChecksPerformed,
                peakSettledBytes / (1024.0 * 1024.0),
                finalSettledBytes / (1024.0 * 1024.0),
                maxHeapBytes / (1024.0 * 1024.0)));

        assertThat(peakSettledBytes)
                .as("Peak settled heap (%.1f MiB) must stay bounded under ceiling (%.1f MiB)",
                        peakSettledBytes / (1024.0 * 1024.0), maxAllowedBytes / (1024.0 * 1024.0))
                .isLessThanOrEqualTo(maxAllowedBytes);
        assertThat(finalSettledBytes)
                .as("Final settled heap after parent-pool eviction must stay compact")
                .isLessThanOrEqualTo(maxAllowedBytes);

        // Verify heap did not grow linearly between first leaf checkpoint and last leaf checkpoint
        if (sink.leafCheckpointsBytes.size() >= 2) {
            long firstLeaf = sink.leafCheckpointsBytes.getFirst();
            long lastLeaf = sink.leafCheckpointsBytes.getLast();
            assertThat(lastLeaf - firstLeaf)
                    .as("Settled heap growth across streaming leaf tables must remain bounded (not O(N))")
                    .isLessThan(128L * 1024L * 1024L);
        }
    }

    @Test
    void uniqueConstraintGuardProgressionFastPathAndSpillMatchesExactSetSemantics() {
        TableDef tbl = new TableDef(
                TableId.of("scale", "uq_probe"),
                List.of(
                        ColumnDef.builder("id", LogicalType.INTEGER).nullable(false).build(),
                        ColumnDef.builder("big_id", LogicalType.BIGINT).nullable(false).build(),
                        ColumnDef.builder("code", LogicalType.STRING).nullable(true).build()
                ),
                List.of("id"),
                List.of(
                        new UniqueConstraintDef("pk_id", List.of("id"), true),
                        new UniqueConstraintDef("uq_big", List.of("big_id"), false),
                        new UniqueConstraintDef("uq_code", List.of("code"), false),
                        new UniqueConstraintDef("uq_comp", List.of("id", "code"), false)
                ),
                List.of(),
                List.of()
        );
        LogicalUniqueKeyConfig luk = new LogicalUniqueKeyConfig();
        luk.setColumns(List.of("big_id"));
        luk.setWhere("#row['big_id'] > 0");
        UniqueConstraintGuard guard = new UniqueConstraintGuard(tbl, List.of(luk));

        // Step-2 Integer progression and Step-5 Long progression
        for (int k = 0; k < 5; k++) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", 10 + k * 2);
            row.put("big_id", 100L + k * 5L);
            row.put("code", "C" + k);
            assertThat(guard.allSatisfied(row)).isTrue();
            guard.record(row);
        }

        // Duplicate inside progression (14 is in {10,12,14,16,18}) vs gap value (15 is not!)
        assertThat(guard.allSatisfied(Map.of("id", 14, "big_id", 200L, "code", "NEW1"))).isFalse();
        assertThat(guard.allSatisfied(Map.of("id", 15, "big_id", 200L, "code", "NEW1"))).isTrue();
        assertThat(guard.allSatisfied(Map.of("id", 5, "big_id", 200L, "code", "NEW1"))).isTrue();
        assertThat(guard.allSatisfied(Map.of("id", 100, "big_id", 110L, "code", "NEW2"))).isFalse();

        // Out-of-order insertion triggers exact spill from progression to HashSet
        Map<String, Object> outOfOrder = new LinkedHashMap<>();
        outOfOrder.put("id", 15);
        outOfOrder.put("big_id", 101L);
        outOfOrder.put("code", null); // nullable single-column UNIQUE allows NULL
        assertThat(guard.allSatisfied(outOfOrder)).isTrue();
        guard.record(outOfOrder);

        // Previously recorded progression keys remain rejected after spill, and new null code stays allowed
        assertThat(guard.allSatisfied(Map.of("id", 12, "big_id", 999L, "code", "X"))).isFalse();
        assertThat(guard.allSatisfied(Map.of("id", 15, "big_id", 999L, "code", "X"))).isFalse();
        assertThat(guard.allSatisfied(Map.of("id", 999, "big_id", 105L, "code", "X"))).isFalse();
        Map<String, Object> secondNullCode = new LinkedHashMap<>();
        secondNullCode.put("id", 999);
        secondNullCode.put("big_id", 999L);
        secondNullCode.put("code", null);
        assertThat(guard.allSatisfied(secondNullCode)).isTrue();

        // Single-element duplicate & type mismatch spill check
        TableDef singlePkTbl = new TableDef(
                TableId.of("scale", "single_pk"),
                List.of(ColumnDef.builder("id", LogicalType.INTEGER).nullable(false).build()),
                List.of("id"),
                List.of(new UniqueConstraintDef("pk", List.of("id"), true)),
                List.of(),
                List.of()
        );
        UniqueConstraintGuard g2 = new UniqueConstraintGuard(singlePkTbl);
        assertThat(g2.allSatisfied(Map.of("id", 5))).isTrue();
        g2.record(Map.of("id", 5));
        assertThat(g2.allSatisfied(Map.of("id", 5))).isFalse();
        assertThat(g2.allSatisfied(Map.of("id", 6))).isTrue();
        assertThat(g2.allSatisfied(Map.of("id", "str"))).isTrue();
        g2.record(Map.of("id", 3)); // lower than 5 -> spills
        assertThat(g2.allSatisfied(Map.of("id", 5))).isFalse();
        assertThat(g2.allSatisfied(Map.of("id", 3))).isFalse();
        assertThat(g2.allSatisfied(Map.of("id", 4))).isTrue();
    }

    private static Map<String, Integer> allocateRowCounts(int totalTargetRows) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        int regions = 50;
        int currencies = 20;
        int warehouses = 200;
        int categories = 250;
        int customers = Math.clamp(totalTargetRows / 200, 500, 50_000);
        int products = Math.clamp(totalTargetRows / 500, 200, 20_000);
        int accounts = Math.clamp(totalTargetRows / 100, 1_000, 100_000);
        int orders = Math.clamp(totalTargetRows / 40, 2_000, 250_000);
        int shipments = Math.clamp(totalTargetRows / 50, 1_500, 200_000);

        int parentSum = regions + currencies + warehouses + categories + customers + products + accounts + orders + shipments;
        int leafBudget = Math.max(4_000, totalTargetRows - parentSum);
        int orderItems = (int) Math.round(leafBudget * 0.40);
        int payments = (int) Math.round(leafBudget * 0.25);
        int ledgerEntries = (int) Math.round(leafBudget * 0.25);
        int shipmentEvents = leafBudget - orderItems - payments - ledgerEntries;

        counts.put("scale.regions", regions);
        counts.put("scale.currencies", currencies);
        counts.put("scale.warehouses", warehouses);
        counts.put("scale.categories", categories);
        counts.put("scale.customers", customers);
        counts.put("scale.products", products);
        counts.put("scale.accounts", accounts);
        counts.put("scale.orders", orders);
        counts.put("scale.shipments", shipments);
        counts.put("scale.order_items", orderItems);
        counts.put("scale.payments", payments);
        counts.put("scale.ledger_entries", ledgerEntries);
        counts.put("scale.shipment_events", shipmentEvents);
        return counts;
    }

    private static ProjectConfig buildConfig(Map<String, Integer> rowsByTable) {
        ProjectConfig cfg = new ProjectConfig();
        cfg.setName("bounded-heap-scale-proof");
        cfg.setDialect(DialectType.POSTGRESQL);
        cfg.setSeed(20261221L);
        cfg.setReferenceDate("2026-06-15");
        cfg.setEdgeCaseRate(0.0);

        for (Map.Entry<String, Integer> entry : rowsByTable.entrySet()) {
            TableConfig tc = new TableConfig();
            tc.setRows(entry.getValue());
            cfg.getTables().put(entry.getKey(), tc);
        }

        // Sequential PKs across all 13 tables (realistic surrogate PKs exercising O(1) UniqueConstraintGuard)
        seqPk(cfg, "scale.regions", "region_id");
        seqPk(cfg, "scale.currencies", "currency_id");
        seqPk(cfg, "scale.warehouses", "warehouse_id");
        seqPk(cfg, "scale.categories", "category_id");
        seqPk(cfg, "scale.customers", "customer_id");
        seqPk(cfg, "scale.products", "product_id");
        seqPk(cfg, "scale.accounts", "account_id");
        seqPk(cfg, "scale.orders", "order_id");
        seqPk(cfg, "scale.shipments", "shipment_id");
        seqPk(cfg, "scale.order_items", "item_id");
        seqPk(cfg, "scale.payments", "payment_id");
        seqPk(cfg, "scale.ledger_entries", "entry_id");
        seqPk(cfg, "scale.shipment_events", "event_id");

        // Fast domain-realistic categorical rules
        codeSet(cfg, "scale.regions", "region_code", List.of("NA-EAST", "NA-WEST", "EU-CENT", "APAC-SG", "LATAM"));
        codeSet(cfg, "scale.currencies", "iso_code", List.of("USD", "EUR", "GBP", "JPY", "CAD", "AUD"));
        codeSet(cfg, "scale.categories", "tier", List.of("CORE", "PREMIUM", "LUXURY", "OUTLET"));
        codeSet(cfg, "scale.customers", "segment", List.of("RETAIL", "SMB", "ENTERPRISE", "VIP"));
        codeSet(cfg, "scale.accounts", "status", List.of("ACTIVE", "REVIEW", "SUSPENDED"));
        codeSet(cfg, "scale.orders", "status", List.of("NEW", "PAID", "SHIPPED", "DELIVERED"));
        codeSet(cfg, "scale.shipments", "carrier", List.of("UPS", "FEDEX", "DHL", "USPS"));
        codeSet(cfg, "scale.payments", "method", List.of("CARD", "ACH", "WIRE", "WALLET"));
        codeSet(cfg, "scale.ledger_entries", "direction", List.of("D", "C"));
        codeSet(cfg, "scale.shipment_events", "event_type", List.of("PICKED", "IN_TRANSIT", "OUT_FOR_DELIV", "DELIVERED"));

        // Numeric range on leaf prices/amounts to avoid unnecessary Faker lookups
        rangeRule(cfg, "scale.products", "unit_price", "1.00", "5000.00");
        rangeRule(cfg, "scale.orders", "total_amount", "1.00", "50000.00");
        rangeRule(cfg, "scale.order_items", "unit_price", "1.00", "5000.00");
        rangeRule(cfg, "scale.payments", "amount", "1.00", "50000.00");
        rangeRule(cfg, "scale.ledger_entries", "amount", "1.00", "25000.00");

        // Streaming O(1)-memory business invariants on parent/transactional tiers
        BusinessInvariantConfig custCreditInv = new BusinessInvariantConfig();
        custCreditInv.setName("Customer credit limit positive");
        custCreditInv.setType(BusinessInvariantConfig.InvariantType.ROW_PREDICATE);
        custCreditInv.setTable("scale.customers");
        custCreditInv.setExpression("#row['credit_lim'] >= 500 && #row['credit_lim'] <= 250000");

        BusinessInvariantConfig orderTotalInv = new BusinessInvariantConfig();
        orderTotalInv.setName("Order total positive");
        orderTotalInv.setType(BusinessInvariantConfig.InvariantType.ROW_PREDICATE);
        orderTotalInv.setTable("scale.orders");
        orderTotalInv.setExpression("#row['total_amount'] >= 1");

        cfg.setInvariants(List.of(custCreditInv, orderTotalInv));
        return cfg;
    }

    private static void seqPk(ProjectConfig cfg, String table, String pkCol) {
        ColumnRuleConfig r = new ColumnRuleConfig();
        r.setType(GeneratorType.SEQUENCE);
        r.setStart(1L);
        r.setStep(1L);
        cfg.getTables().get(table).getColumns().put(pkCol, r);
    }

    private static void codeSet(ProjectConfig cfg, String table, String col, List<String> vals) {
        ColumnRuleConfig r = new ColumnRuleConfig();
        r.setType(GeneratorType.CODE_SET);
        r.setValues(vals.stream().map(v -> new ColumnRuleConfig.WeightedValue(v, 1)).toList());
        cfg.getTables().get(table).getColumns().put(col, r);
    }

    private static void rangeRule(ProjectConfig cfg, String table, String col, String min, String max) {
        ColumnRuleConfig r = new ColumnRuleConfig();
        r.setType(GeneratorType.RANGE);
        r.setMin(new BigDecimal(min));
        r.setMax(new BigDecimal(max));
        cfg.getTables().get(table).getColumns().put(col, r);
    }

    private static long measureSettledHeapBytes() {
        System.gc();
        Runtime rt = Runtime.getRuntime();
        return rt.totalMemory() - rt.freeMemory();
    }

    /**
     * Streaming sink that counts rows, verifies 100% of FK references against compact BitSet parent
     * key sets (~31 KB per 250k parents), and measures settled JVM heap across checkpoints.
     */
    private static final class CountingAndFkValidatingSink implements RowSink {
        private final Map<TableId, List<ForeignKeyDef>> fksByTable = new HashMap<>();
        private final Map<TableId, String> trackedParentPkCol = new HashMap<>();
        private final Map<TableId, BitSet> emittedParentPks = new HashMap<>();
        private final Map<TableId, Long> rowsPerTable = new LinkedHashMap<>();
        private final List<Long> leafCheckpointsBytes = new ArrayList<>();
        private final long sampleInterval;

        private List<ForeignKeyDef> currentFks = List.of();
        private BitSet currentParentPkBits;
        private String currentParentPkCol;
        private long totalRowsSeen;
        private long fkChecksPerformed;
        private long fkViolations;
        private long peakSettledHeapBytes;

        CountingAndFkValidatingSink(SchemaModel schema, int totalTargetRows) {
            this.sampleInterval = Math.max(50_000L, totalTargetRows / 8L);
            for (TableDef t : schema.tables().values()) {
                fksByTable.put(t.id(), t.foreignKeys());
                for (ForeignKeyDef fk : t.foreignKeys()) {
                    trackedParentPkCol.put(fk.targetTable(), fk.targetColumns().getFirst());
                }
            }
        }

        @Override
        public void onTableStart(TableDef table, TableMode mode) {
            this.currentFks = fksByTable.getOrDefault(table.id(), List.of());
            this.currentParentPkCol = trackedParentPkCol.get(table.id());
            this.currentParentPkBits = currentParentPkCol != null
                    ? emittedParentPks.computeIfAbsent(table.id(), _ -> new BitSet())
                    : null;
        }

        @Override
        public void onRow(GeneratedRow row) {
            totalRowsSeen++;
            rowsPerTable.merge(row.tableId(), 1L, Long::sum);

            if (currentParentPkBits != null) {
                Object pkVal = row.get(currentParentPkCol);
                if (pkVal instanceof Number n) {
                    currentParentPkBits.set(n.intValue());
                }
            }
            for (int i = 0; i < currentFks.size(); i++) {
                ForeignKeyDef fk = currentFks.get(i);
                BitSet parentBits = emittedParentPks.get(fk.targetTable());
                Object fkVal = row.get(fk.sourceColumns().getFirst());
                fkChecksPerformed++;
                if (parentBits == null || !(fkVal instanceof Number n) || !parentBits.get(n.intValue())) {
                    fkViolations++;
                }
            }

            if (totalRowsSeen % sampleInterval == 0L) {
                long used = measureSettledHeapBytes();
                if (used > peakSettledHeapBytes) {
                    peakSettledHeapBytes = used;
                }
                if (currentParentPkBits == null) {
                    leafCheckpointsBytes.add(used);
                }
            }
        }

        @Override
        public void onTableEnd(TableDef table, long rowsEmitted) {
            if (currentParentPkBits == null && rowsEmitted > 0L) {
                long used = measureSettledHeapBytes();
                if (used > peakSettledHeapBytes) {
                    peakSettledHeapBytes = used;
                }
                leafCheckpointsBytes.add(used);
            }
        }
    }
}
