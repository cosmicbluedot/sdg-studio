package dev.sdg.core.generator;

import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.parser.DdlSchemaParser;
import dev.sdg.core.planner.DependencyPlanner;
import dev.sdg.core.planner.GenerationPlan;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.schema.TableDef;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class ColumnarRowPoolTest {

    @Test
    void storesTypedPrimitivesAcrossMultipleChunksHandlesNullsAndPromotesSafely() {
        String ddl = """
                CREATE TABLE events (
                    id INT PRIMARY KEY,
                    seq BIGINT,
                    score DOUBLE PRECISION,
                    active BOOLEAN,
                    label VARCHAR(32)
                );
                """;
        SchemaModel schema = new DdlSchemaParser().parse(ddl, DialectType.POSTGRESQL);
        TableDef table = schema.allTables().getFirst();

        ColumnarRowPool pool = new ColumnarRowPool(table, List.of("id", "seq", "score", "active", "label"));
        int total = ColumnarRowPool.CHUNK_SIZE * 2 + 137;
        for (int i = 0; i < total; i++) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("ID", i); // mixed case verifies case-insensitive projection
            row.put("seq", i % 7 == 0 ? null : 1_000_000_000L + i);
            row.put("score", i % 5 == 0 ? null : i * 0.25);
            row.put("active", i % 3 == 0 ? null : (i % 2 == 0));
            row.put("label", i % 11 == 0 ? null : "row-" + i);
            pool.addProjected(row);
        }

        assertThat(pool).hasSize(total);
        assertThat(pool.columnKind("id")).isEqualTo(ColumnarRowPool.Kind.INT);
        assertThat(pool.columnKind("seq")).isEqualTo(ColumnarRowPool.Kind.LONG);
        assertThat(pool.columnKind("score")).isEqualTo(ColumnarRowPool.Kind.DOUBLE);
        assertThat(pool.columnKind("active")).isEqualTo(ColumnarRowPool.Kind.BOOLEAN);
        assertThat(pool.columnKind("label")).isEqualTo(ColumnarRowPool.Kind.OBJECT);

        Map<String, Object> sample = pool.get(ColumnarRowPool.CHUNK_SIZE + 14);
        assertThat(sample.get("id")).isEqualTo(ColumnarRowPool.CHUNK_SIZE + 14);
        assertThat(sample.get("seq")).isEqualTo((ColumnarRowPool.CHUNK_SIZE + 14) % 7 == 0 ? null : 1_000_000_000L + ColumnarRowPool.CHUNK_SIZE + 14);
        assertThat(sample.containsKey("active")).isTrue();
        assertThat(sample).hasSize(5);

        // Automatic promotion to OBJECT when an unexpected BigDecimal arrives in a DOUBLE column
        pool.addProjected(Map.of("id", total, "seq", 99L, "score", new BigDecimal("12.345"), "active", true, "label", "last"));
        assertThat(pool.columnKind("score")).isEqualTo(ColumnarRowPool.Kind.OBJECT);
        assertThat(pool.get(0).get("score")).isNull();
        assertThat(pool.get(1).get("score")).isEqualTo(0.25);
        assertThat(pool.get(total).get("score")).isEqualTo(new BigDecimal("12.345"));
    }

    @Test
    void partitionsIndependentTablesIntoWavesAndPreservesBitExactDeterminism() throws Exception {
        String ddl = """
                CREATE TABLE regions (id INT PRIMARY KEY, code VARCHAR(8));
                CREATE TABLE plans (id INT PRIMARY KEY, tier VARCHAR(16));
                CREATE TABLE customers (id INT PRIMARY KEY, region_id INT REFERENCES regions(id), plan_id INT REFERENCES plans(id));
                """;
        SchemaModel schema = new DdlSchemaParser().parse(ddl, DialectType.POSTGRESQL);
        ProjectConfig cfg = new ProjectConfig();
        cfg.setName("wave-det");
        cfg.setDialect(DialectType.POSTGRESQL);
        cfg.setSeed(2026L);
        cfg.setDefaultRows(15);

        GenerationPlan plan = new DependencyPlanner().plan(schema, cfg);
        List<DagWavePlanner.Wave> waves = DagWavePlanner.partition(plan.insertOrder(), cfg);
        assertThat(waves).hasSize(2);
        assertThat(waves.get(0).tables()).hasSize(2);
        assertThat(waves.get(1).tables()).hasSize(1);

        RowSink.InMemory run1 = new RowSink.InMemory();
        RowSink.InMemory run2 = new RowSink.InMemory();
        SyntheticDataGenerator gen = new SyntheticDataGenerator();
        gen.generate(schema, cfg, run1);
        gen.generate(schema, cfg, run2);

        for (TableDef t : schema.allTables()) {
            assertThat(run1.rowsFor(t.id())).isEqualTo(run2.rowsFor(t.id()));
        }
    }
}
