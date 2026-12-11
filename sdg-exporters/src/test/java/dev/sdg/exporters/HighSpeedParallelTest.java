package dev.sdg.exporters;

import dev.sdg.core.config.MaskingConfig;
import dev.sdg.core.config.ProjectConfig;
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
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class HighSpeedParallelTest {

    @Test
    void threadLocalHmacDataMaskerMasks50kValuesConcurrentlyAndFast() throws Exception {
        DataMasker masker = new DataMasker(42L, Locale.US, "bench-secret");
        ColumnDef emailCol = new ColumnDef("EMAIL", "VARCHAR(100)", LogicalType.STRING, 100, null, null, false, null, false, false, false);

        // Reference deterministic output for a known value
        Object expectedUser42 = masker.maskValue("user42@corp.com", emailCol, DataMasker.MaskStrategy.EMAIL);

        long start = System.nanoTime();
        int threads = 8;
        int perThread = 6_250; // 50,000 total masks
        try (ExecutorService exec = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<Object>> futures = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                final int tid = t;
                futures.add(exec.submit(() -> {
                    Object check42 = null;
                    for (int i = 0; i < perThread; i++) {
                        String input = "user" + ((tid * perThread + i) % 10_000) + "@corp.com";
                        Object masked = masker.maskValue(input, emailCol, DataMasker.MaskStrategy.EMAIL);
                        if (input.equals("user42@corp.com")) {
                            check42 = masked;
                        }
                    }
                    return check42;
                }));
            }
            for (Future<Object> f : futures) {
                Object res = f.get();
                if (res != null) {
                    assertThat(res).isEqualTo(expectedUser42);
                }
            }
        }
        long elapsedMs = (System.nanoTime() - start) / 1_000_000L;
        assertThat(elapsedMs).isLessThan(3_000L);
    }

    @Test
    void parallelWaveExecutionAndUnlimitedStreamingCopyAllRows() throws Exception {
        String ddl = """
                CREATE TABLE REGION (
                    ID INT PRIMARY KEY,
                    NAME VARCHAR(40) NOT NULL
                );
                CREATE TABLE CUSTOMER (
                    ID INT PRIMARY KEY,
                    REGION_ID INT NOT NULL,
                    EMAIL VARCHAR(80) NOT NULL,
                    CONSTRAINT FK_CUST_REG FOREIGN KEY (REGION_ID) REFERENCES REGION (ID)
                );
                CREATE TABLE PRODUCT (
                    ID INT PRIMARY KEY,
                    TITLE VARCHAR(60) NOT NULL
                );
                CREATE TABLE ORDERS (
                    ID INT PRIMARY KEY,
                    CUSTOMER_ID INT NOT NULL,
                    PRODUCT_ID INT NOT NULL,
                    CONSTRAINT FK_ORD_CUST FOREIGN KEY (CUSTOMER_ID) REFERENCES CUSTOMER (ID),
                    CONSTRAINT FK_ORD_PROD FOREIGN KEY (PRODUCT_ID) REFERENCES PRODUCT (ID)
                );
                """;
        SchemaModel schema = new DdlSchemaParser().parse(ddl, DialectType.GENERIC);
        GenerationPlan plan = new DependencyPlanner().plan(schema, new ProjectConfig());

        // Wave 0 should contain BOTH independent root tables (REGION and PRODUCT)
        var waves = plan.executionWaves();
        assertThat(waves).hasSize(3);
        assertThat(waves.get(0).stream().map(tp -> tp.table().id().name()).toList())
                .containsExactlyInAnyOrder("REGION", "PRODUCT");

        // In DISABLE_TARGET_FKS mode, all 4 tables collapse into 1 single parallel wave
        var flatWaves = JdbcCopyAndMaskRunner.computeParallelWaves(
                plan.insertOrder().stream().map(tp -> tp.table()).toList(),
                MaskingConfig.FkHandlingMode.DISABLE_TARGET_FKS
        );
        assertThat(flatWaves).hasSize(1);
        assertThat(flatWaves.get(0)).hasSize(4);

        String url = "jdbc:h2:mem:parallel_" + UUID.randomUUID().toString().replace("-", "") + ";DB_CLOSE_DELAY=-1";
        try (Connection setup = DriverManager.getConnection(url, "sa", "");
             Statement st = setup.createStatement()) {
            st.execute(ddl);
            for (int i = 1; i <= 10; i++) {
                st.execute("INSERT INTO REGION VALUES (" + i + ", 'Region-" + i + "')");
                st.execute("INSERT INTO PRODUCT VALUES (" + i + ", 'Prod-" + i + "')");
            }
            for (int i = 1; i <= 50; i++) {
                st.execute("INSERT INTO CUSTOMER VALUES (" + i + ", " + ((i % 10) + 1) + ", 'cust" + i + "@real.com')");
            }
            for (int i = 1; i <= 120; i++) {
                st.execute("INSERT INTO ORDERS VALUES (" + i + ", " + ((i % 50) + 1) + ", " + ((i % 10) + 1) + ")");
            }

            DataMasker masker = new DataMasker(99L, Locale.US, "par-secret");
            Map<String, Map<String, DataMasker.MaskStrategy>> masks = Map.of(
                    "CUSTOMER", Map.of("EMAIL", DataMasker.MaskStrategy.EMAIL)
            );
            JdbcCopyAndMaskRunner.CopyMaskOptions opts = new JdbcCopyAndMaskRunner.CopyMaskOptions(
                    null, MaskingConfig.FkHandlingMode.FK_COHERENT, false,
                    0, // Unlimited (all rows)!
                    4, // 4 parallel workers!
                    List.of(), Map.of(), Map.of()
            );

            AtomicInteger sinkCount = new AtomicInteger();
            JdbcCopyAndMaskRunner.CopyMaskSummary summary = new JdbcCopyAndMaskRunner().executeParallel(
                    () -> DriverManager.getConnection(url, "sa", ""),
                    DialectType.GENERIC,
                    plan,
                    opts,
                    masks,
                    masker,
                    table -> new RowSink() {
                        @Override
                        public void onRow(GeneratedRow row) {
                            sinkCount.incrementAndGet();
                        }
                    },
                    null,
                    null
            );

            assertThat(summary.totalRowsCopied()).isEqualTo(190L); // 10 + 10 + 50 + 120
            assertThat(sinkCount.get()).isEqualTo(190);
            assertThat(summary.totalValuesMasked()).isEqualTo(50L);
            assertThat(summary.piiLeakChecksFailed()).isZero();
            assertThat(summary.parallelismUsed()).isEqualTo(4);
        }

        // MySQL batch optimization helper check
        assertThat(PostgresCopyBulkWriter.optimizeTargetJdbcUrl("jdbc:mysql://h:3306/db?useSSL=false", DialectType.MYSQL))
                .endsWith("&rewriteBatchedStatements=true");
        assertThat(PostgresCopyBulkWriter.optimizeTargetJdbcUrl("jdbc:postgresql://h:5432/db", DialectType.POSTGRESQL))
                .isEqualTo("jdbc:postgresql://h:5432/db");
    }
}
