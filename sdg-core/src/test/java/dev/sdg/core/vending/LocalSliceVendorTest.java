package dev.sdg.core.vending;

import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.TableMode;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.generator.GeneratedRow;
import dev.sdg.core.generator.RowSink;
import dev.sdg.core.parser.DdlSchemaParser;
import dev.sdg.core.planner.DependencyPlanner;
import dev.sdg.core.planner.GenerationPlan;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.schema.TableDef;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LocalSliceVendorTest {

    private static final String DDL = """
            CREATE TABLE customers (
                id BIGINT PRIMARY KEY,
                email VARCHAR(120) NOT NULL,
                tier VARCHAR(20) NOT NULL
            );
            CREATE TABLE orders (
                id BIGINT PRIMARY KEY,
                customer_id BIGINT NOT NULL REFERENCES customers(id),
                order_date DATE NOT NULL,
                amount DECIMAL(10, 2) NOT NULL
            );
            """;

    private static final String YAML = """
            name: vend-test
            dialect: POSTGRESQL
            seed: 42
            defaultRows: 5
            ddlFiles:
              - schema.sql
            """;

    @Test
    void warmSnapshotCacheAndSub50MsExecutionAndDeterministicReplay(@TempDir Path tempDir) throws Exception {
        Files.writeString(tempDir.resolve("schema.sql"), DDL, StandardCharsets.UTF_8);
        Files.writeString(tempDir.resolve("sdg-project.yaml"), YAML, StandardCharsets.UTF_8);

        LocalSliceVendor vendor = new LocalSliceVendor();

        // Cold call builds & caches snapshot
        LocalSliceVendor.ProjectSnapshot firstSnap = vendor.resolveSnapshot(tempDir);
        LocalSliceVendor.ProjectSnapshot secondSnap = vendor.resolveSnapshot(tempDir);
        assertThat(secondSnap).isSameAs(firstSnap);

        // Warm vend runs well under 50 ms after JIT warmup (measure median of 5 warm runs after 5 warmup calls)
        for (int i = 0; i < 5; i++) {
            vendor.vend(tempDir, new LocalSliceVendor.VendSliceRequest(3, 100L, List.of(), true));
        }
        long[] durationsMs = new long[5];
        LocalSliceVendor.VendSliceResult warm = null;
        for (int i = 0; i < durationsMs.length; i++) {
            long startNs = System.nanoTime();
            warm = vendor.vend(
                    tempDir, new LocalSliceVendor.VendSliceRequest(5, 100L, List.of(), true));
            durationsMs[i] = (System.nanoTime() - startNs) / 1_000_000L;
        }
        java.util.Arrays.sort(durationsMs);
        long medianWarmMs = durationsMs[durationsMs.length / 2];

        assertThat(medianWarmMs).isLessThan(50L);
        assertThat(warm.qualityPassed()).isTrue();
        assertThat(warm.truncated()).isFalse();
        assertThat(warm.rowCounts()).containsEntry("public.customers", 5).containsEntry("public.orders", 5);

        // Deterministic replay with identical seed
        LocalSliceVendor.VendSliceResult replay = vendor.vend(
                tempDir, new LocalSliceVendor.VendSliceRequest(5, 100L, List.of(), true));
        assertThat(replay.tables()).isEqualTo(warm.tables());

        // Modifying DDL or YAML invalidates snapshot key automatically
        Files.writeString(tempDir.resolve("sdg-project.yaml"), YAML.replace("seed: 42", "seed: 99"), StandardCharsets.UTF_8);
        LocalSliceVendor.ProjectSnapshot updatedSnap = vendor.resolveSnapshot(tempDir);
        assertThat(updatedSnap).isNotSameAs(firstSnap);
        assertThat(updatedSnap.defaultSeed()).isEqualTo(99L);

        vendor.evictSnapshot(tempDir);
        LocalSliceVendor.ProjectSnapshot postEvict = vendor.resolveSnapshot(tempDir);
        assertThat(postEvict).isNotSameAs(updatedSnap);
    }

    @Test
    void enforcesMaxRowsPerTableMaxTotalPayloadRowsAndReplayWithTypeCoercion(@TempDir Path tempDir) throws Exception {
        SchemaModel schema = new DdlSchemaParser().parse(DDL, DialectType.POSTGRESQL);
        ProjectConfig baseCfg = new ProjectConfig();
        baseCfg.setName("in-mem-vend");
        baseCfg.setDialect(DialectType.POSTGRESQL);

        LocalSliceVendor vendor = new LocalSliceVendor();
        LocalSliceVendor.ProjectSnapshot snap = vendor.resolveSnapshot(schema, baseCfg);
        ProjectConfig clamped = vendor.prepareVendingConfig(
                snap, 7L, 5_000, List.of("orders"), true);
        assertThat(clamped.getDefaultRows()).isEqualTo(LocalSliceVendor.MAX_ROWS_PER_TABLE);

        // Generate 100 rows per table across 2 tables -> replay into capturing sink with coerceTypes=true
        ProjectConfig cfg10 = vendor.prepareVendingConfig(baseCfg, schema, 7L, 10, List.of(), true);
        LocalSliceVendor.VendSliceResult result = vendor.generatePayload(schema, cfg10, null, 7L);
        GenerationPlan plan = new DependencyPlanner().plan(schema, cfg10);

        List<GeneratedRow> replayed = new ArrayList<>();
        long count = LocalSliceVendor.replayIntoSink(plan, result, schema, new RowSink() {
            @Override public void onTableStart(TableDef table, TableMode mode) {}
            @Override public void onRow(GeneratedRow row) { replayed.add(row); }
        }, true);

        assertThat(count).isEqualTo(20L);
        assertThat(replayed).hasSize(20);

        // Verify truncation cap when total generated rows > MAX_TOTAL_PAYLOAD_ROWS (10_000)
        StringBuilder manyTablesDdl = new StringBuilder();
        for (int i = 0; i < 12; i++) {
            manyTablesDdl.append("CREATE TABLE t").append(i).append(" (id INT PRIMARY KEY, v INT NOT NULL);\n");
        }
        SchemaModel manySchema = new DdlSchemaParser().parse(manyTablesDdl.toString(), DialectType.POSTGRESQL);
        ProjectConfig bigCfg = vendor.prepareVendingConfig(baseCfg, manySchema, 1L, 1_000, List.of(), true);
        LocalSliceVendor.VendSliceResult truncatedRes = vendor.generatePayload(manySchema, bigCfg, null, 1L);
        assertThat(truncatedRes.truncated()).isTrue();
        int sumRows = truncatedRes.rowCounts().values().stream().mapToInt(Integer::intValue).sum();
        assertThat(sumRows).isEqualTo(LocalSliceVendor.MAX_TOTAL_PAYLOAD_ROWS);

        assertThatThrownBy(() -> vendor.resolveSnapshot(Path.of("/nonexistent-sdg-workspace-path")))
                .isInstanceOf(IllegalArgumentException.class);

        // Test VendSliceResult with empty subset fallback, empty includeTables guard, and replay type coercion paths
        LocalSliceVendor.VendSliceResult subsetFallback = vendor.vend(
                tempDirForInMem(tempDir, "sub-a", manyTablesDdl.toString()),
                new LocalSliceVendor.VendSliceRequest(2, 42L, List.of("t0"), false));
        assertThat(subsetFallback.rowCounts()).containsOnlyKeys("public.t0");

        assertThatThrownBy(() -> vendor.vend(
                tempDirForInMem(tempDir, "sub-b", manyTablesDdl.toString()),
                new LocalSliceVendor.VendSliceRequest(2, 42L, List.of("nonexistent_table"), false)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Subset table not found");

        // Direct replay with mixed coerced types (DATE, TIME, TIMESTAMP, DECIMAL, BINARY, catch, null, unknown col)
        SchemaModel coerceSchema = new DdlSchemaParser().parse("""
                CREATE TABLE items (
                    id BIGINT PRIMARY KEY,
                    qty INT,
                    price DECIMAL(10,2),
                    active BOOLEAN,
                    created_at DATE,
                    at_time TIME,
                    ts TIMESTAMP,
                    blob_data BLOB,
                    code VARCHAR(16)
                );
                """, DialectType.POSTGRESQL);
        Map<String, Object> rowWithNull = new java.util.LinkedHashMap<>();
        rowWithNull.put("id", 2L);
        rowWithNull.put("qty", "bad-int");
        rowWithNull.put("price", "1.50");
        rowWithNull.put("active", false);
        rowWithNull.put("created_at", "not-a-date");
        rowWithNull.put("at_time", null);
        rowWithNull.put("ts", "2026-01-03 10:15:30");
        rowWithNull.put("blob_data", java.util.Base64.getEncoder().encodeToString("hi".getBytes(StandardCharsets.UTF_8)));
        rowWithNull.put("code", "OK");
        rowWithNull.put("extra_col", "ignored-col");

        LocalSliceVendor.VendSliceResult customRes = new LocalSliceVendor.VendSliceResult(
                12L, 1L, true,
                Map.of("public.items", List.of("id", "qty", "price", "active", "created_at", "at_time", "ts", "blob_data", "code")),
                Map.of("public.items", List.of(
                        Map.<String, Object>of(
                                "id", 1L, "qty", "42", "price", "19.95", "active", "true",
                                "created_at", "2026-01-02T00:00:00Z", "at_time", "12:34:56",
                                "ts", "2026-01-02 01:02:03", "blob_data", "AQID", "code", 99),
                        rowWithNull
                )),
                Map.of("public.items", 2),
                false
        );
        ProjectConfig cCfg = vendor.prepareVendingConfig(baseCfg, coerceSchema, 12L, 2, List.of(), true);
        GenerationPlan cPlan = new DependencyPlanner().plan(coerceSchema, cCfg);
        List<GeneratedRow> coerced = new ArrayList<>();
        LocalSliceVendor.replayIntoSink(cPlan, customRes, null, new RowSink() {
            @Override public void onTableStart(TableDef table, TableMode mode) {}
            @Override public void onRow(GeneratedRow row) { coerced.add(row); }
        }, true);
        assertThat(coerced).hasSize(2);

        List<GeneratedRow> rawReplay = new ArrayList<>();
        LocalSliceVendor.replayIntoSink(cPlan, customRes, coerceSchema, new RowSink() {
            @Override public void onTableStart(TableDef table, TableMode mode) {}
            @Override public void onRow(GeneratedRow row) { rawReplay.add(row); }
        }, false);
        assertThat(rawReplay).hasSize(2);

        // Resolving via sdg-project.yaml file path + VendSliceRequest.defaults() + missing DDL check
        Path yamlDir = tempDirForInMem(tempDir, "sub-yaml", DDL);
        assertThat(vendor.resolveSnapshot(yamlDir.resolve("sdg-project.yaml"))).isNotNull();
        LocalSliceVendor.VendSliceResult defRes = vendor.vend(yamlDir, LocalSliceVendor.VendSliceRequest.defaults());
        assertThat(defRes.rowCounts()).containsEntry("public.customers", 1).containsEntry("public.orders", 1);

        Path badDdlDir = Files.createDirectories(tempDir.resolve("missing-ddl"));
        Files.writeString(badDdlDir.resolve("sdg-project.yaml"), """
                name: bad
                dialect: POSTGRESQL
                ddlFiles:
                  - nope.sql
                """, StandardCharsets.UTF_8);
        assertThatThrownBy(() -> vendor.resolveSnapshot(badDdlDir))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("DDL file not found");

        // Mutual FK cycle triggers RowSink.onDeferredUpdate inside LocalSliceVendor
        SchemaModel cycleSchema = new DdlSchemaParser().parse("""
                CREATE TABLE cyc_a (
                    id BIGINT PRIMARY KEY,
                    b_id BIGINT
                );
                CREATE TABLE cyc_b (
                    id BIGINT PRIMARY KEY,
                    a_id BIGINT REFERENCES cyc_a(id)
                );
                ALTER TABLE cyc_a ADD FOREIGN KEY (b_id) REFERENCES cyc_b(id);
                """, DialectType.POSTGRESQL);
        ProjectConfig cycleCfg = vendor.prepareVendingConfig(baseCfg, cycleSchema, 19L, 6, List.of(), true);
        LocalSliceVendor.VendSliceResult cycleRes = vendor.generatePayload(cycleSchema, cycleCfg, null, 19L);
        assertThat(cycleRes.rowCounts()).containsEntry("public.cyc_a", 6).containsEntry("public.cyc_b", 6);

        // SKIP mode and missing table rows during replayIntoSink
        ProjectConfig skipCfg = vendor.prepareVendingConfig(baseCfg, coerceSchema, 12L, 2, List.of(), true);
        skipCfg.getTables().computeIfAbsent("public.items", _ -> new dev.sdg.core.config.TableConfig()).setMode(TableMode.SKIP);
        GenerationPlan skipPlan = new DependencyPlanner().plan(coerceSchema, skipCfg);
        assertThat(LocalSliceVendor.replayIntoSink(skipPlan, customRes, coerceSchema, new RowSink() {
            @Override public void onTableStart(TableDef table, TableMode mode) {}
            @Override public void onRow(GeneratedRow row) {}
        }, true)).isZero();

        LocalSliceVendor.VendSliceResult emptyPayload = new LocalSliceVendor.VendSliceResult(
                1L, 0L, true, Map.of(), Map.of(), Map.of(), false);
        assertThat(LocalSliceVendor.replayIntoSink(cPlan, emptyPayload, coerceSchema, new RowSink() {
            @Override public void onTableStart(TableDef table, TableMode mode) {}
            @Override public void onRow(GeneratedRow row) {}
        }, false)).isZero();
    }

    private Path tempDirForInMem(Path parent, String name, String ddl) throws Exception {
        Path p = Files.createDirectories(parent.resolve(name));
        Files.writeString(p.resolve("schema.sql"), ddl, StandardCharsets.UTF_8);
        Files.writeString(p.resolve("sdg-project.yaml"), """
                name: sub
                dialect: POSTGRESQL
                seed: 1
                defaultRows: 2
                ddlFiles:
                  - schema.sql
                """, StandardCharsets.UTF_8);
        return p;
    }
}
