package dev.sdg.core.dialect;

import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.ColumnTypeSpec;
import dev.sdg.core.schema.ForeignKeyDef;
import dev.sdg.core.schema.LogicalType;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.schema.TableId;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TierADialectsAndDialectIdTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    @Test
    void dialectIdNormalizesValidatesAndRoundTripsWithJackson3() throws Exception {
        assertThat(DialectId.of(" duckdb ")).isEqualTo(DialectId.DUCKDB);
        assertThat(DialectId.of("custom_warehouse_v2").id()).isEqualTo("CUSTOM_WAREHOUSE_V2");
        assertThat(DialectId.POSTGRESQL.asLegacyType()).contains(DialectType.POSTGRESQL);
        assertThat(DialectId.DUCKDB.asLegacyType()).isEmpty();
        assertThat(DialectId.DUCKDB.toLegacyTypeOrGeneric()).isEqualTo(DialectType.GENERIC);
        assertThat(DialectId.MYSQL.matches(DialectType.MYSQL)).isTrue();
        assertThat(DialectId.MARIADB.matches(DialectType.MYSQL)).isFalse();
        assertThat(DialectId.from(null)).isEqualTo(DialectId.GENERIC);
        assertThat(DialectType.POSTGRESQL.toDialectId()).isEqualTo(DialectId.POSTGRESQL);
        assertThat(DialectId.CLICKHOUSE.compareTo(DialectId.DUCKDB)).isLessThan(0);

        assertThatThrownBy(() -> DialectId.of(null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> DialectId.of("   ")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> DialectId.of("bad-id!")).isInstanceOf(IllegalArgumentException.class);

        String serialized = JSON.writeValueAsString(DialectId.COCKROACHDB);
        assertThat(serialized).isEqualTo("\"COCKROACHDB\"");
        assertThat(JSON.readValue(serialized, DialectId.class)).isEqualTo(DialectId.COCKROACHDB);
    }

    @Test
    void dialectRegistryDetectsTierADialectsWhilePreservingLegacyMariaDbMapping() {
        assertThat(DialectRegistry.registeredIds()).contains(
                "MARIADB", "COCKROACHDB", "DUCKDB", "CLICKHOUSE",
                "POSTGRESQL", "MYSQL", "SQL_SERVER", "ORACLE", "DB2_LUW", "DB2_ZOS", "GENERIC");
        assertThat(DialectRegistry.allDialects()).hasSizeGreaterThanOrEqualTo(11);

        assertThat(DialectRegistry.detectDialectIdFromJdbcUrl("jdbc:mariadb://localhost:3306/app"))
                .isEqualTo(DialectId.MARIADB);
        assertThat(DialectRegistry.detectFromJdbcUrl("jdbc:mariadb://localhost:3306/app"))
                .isEqualTo(DialectType.MYSQL);

        assertThat(DialectRegistry.detectDialectIdFromJdbcUrl("jdbc:cockroachdb://localhost:26257/app"))
                .isEqualTo(DialectId.COCKROACHDB);
        assertThat(DialectRegistry.detectDialectIdFromJdbcUrl("jdbc:duckdb::memory:"))
                .isEqualTo(DialectId.DUCKDB);
        assertThat(DialectRegistry.detectDialectIdFromJdbcUrl("jdbc:clickhouse://localhost:8123/default"))
                .isEqualTo(DialectId.CLICKHOUSE);
        assertThat(DialectRegistry.detectDialectIdFromJdbcUrl("jdbc:ch://localhost:8123/default"))
                .isEqualTo(DialectId.CLICKHOUSE);
        assertThat(DialectRegistry.detectDialectIdFromJdbcUrl(null)).isEqualTo(DialectId.GENERIC);
        assertThat(DialectRegistry.get("  cockroachdb ")).isInstanceOf(CockroachDbDialect.class);
        assertThat(DialectRegistry.get("   ").dialectId()).isEqualTo(DialectId.GENERIC);
        assertThat(DialectRegistry.get("UNKNOWN_DIALECT").dialectId()).isEqualTo(DialectId.GENERIC);
        assertThat(DialectRegistry.detectDialectIdFromJdbcUrl("jdbc:sqlite:/tmp/x.db")).isEqualTo(DialectId.GENERIC);
    }

    @Test
    void mariaDbCockroachDuckDbAndClickHouseDialectsImplementCapabilitiesMappingAndPreprocessing() {
        DatabaseDialect maria = DialectRegistry.get(DialectId.MARIADB);
        assertThat(maria.capabilities().catalogIsSchema()).isTrue();
        assertThat(maria.quoteIdentifier("bad`col")).isEqualTo("`bad``col`");
        assertThat(maria.formatSqlLiteral("x\\'\u0000\n\r\u001a", null))
                .isEqualTo("'x\\\\''\\0\\n\\r\\Z'");
        assertThat(maria.formatSqlLiteral(null, null)).isEqualTo("NULL");
        assertThat(maria.formatSqlLiteral(true, null)).isEqualTo("TRUE");
        assertThat(maria.formatSqlLiteral(42, null)).isEqualTo("42");
        assertThat(maria.formatSqlLiteral(java.time.LocalDate.of(2026, 1, 2), null)).isEqualTo("'2026-01-02'");
        assertThat(maria.formatSqlLiteral(java.time.LocalTime.of(1, 2, 3), null)).isEqualTo("'01:02:03'");
        assertThat(maria.formatSqlLiteral(java.time.LocalDateTime.of(2026, 1, 2, 3, 4, 5), null))
                .isEqualTo("'2026-01-02 03:04:05'");
        assertThat(maria.formatSqlLiteral(List.of("a", "b"), null)).isEqualTo("'[\"a\",\"b\"]'");
        assertThat(maria.formatSqlLiteral(Map.of("k", "v"), null)).isEqualTo("'{\"k\":\"v\"}'");
        assertThat(maria.formatSqlLiteral(new float[]{1.0f}, null)).isEqualTo("'[1.0]'");
        assertThat(maria.preprocessDdl(null)).isEmpty();
        String mariaClean = maria.preprocessDdl(
                "CREATE SEQUENCE seq1;\nCREATE TABLE t (id INT, c INT GENERATED ALWAYS AS (id+1) STORED) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;");
        assertThat(mariaClean).doesNotContain("CREATE SEQUENCE").doesNotContain("GENERATED ALWAYS AS").doesNotContain("ENGINE=InnoDB");
        assertThat(maria.catalogCheckConstraintQuery()).isPresent();
        assertThat(maria.catalogEnumQuery()).isPresent();
        assertThat(maria.catalogRowEstimateQuery()).isPresent();

        DatabaseDialect crdb = DialectRegistry.get(DialectId.COCKROACHDB);
        assertThat(crdb.defaultSchema()).isEqualTo("public");
        assertThat(crdb.capabilities().supportsJsonb()).isTrue();
        assertThat(crdb.mapSqlType(null)).isEqualTo(LogicalType.STRING);
        assertThat(crdb.mapSqlType("INT8")).isEqualTo(LogicalType.BIGINT);
        assertThat(crdb.mapSqlType("INT64")).isEqualTo(LogicalType.BIGINT);
        assertThat(crdb.mapSqlType("SERIAL8")).isEqualTo(LogicalType.BIGINT);
        assertThat(crdb.mapSqlType("INT4")).isEqualTo(LogicalType.INTEGER);
        assertThat(crdb.mapSqlType("INT2")).isEqualTo(LogicalType.INTEGER);
        assertThat(crdb.mapSqlType("SERIAL4")).isEqualTo(LogicalType.INTEGER);
        assertThat(crdb.mapSqlType("STRING")).isEqualTo(LogicalType.STRING);
        assertThat(crdb.mapSqlType("BYTES")).isEqualTo(LogicalType.BINARY);
        assertThat(crdb.mapSqlType("JSONB")).isEqualTo(LogicalType.JSON);
        assertThat(crdb.mapSqlType("FLOAT8[]")).isEqualTo(LogicalType.ARRAY);
        ColumnDef arrCol = ColumnDef.builder("tags", LogicalType.ARRAY).build();
        assertThat(crdb.formatSqlLiteral(List.of("a", "b"), arrCol)).isEqualTo("ARRAY['a', 'b']");
        assertThat(crdb.formatSqlLiteral("plain", null)).isEqualTo("'plain'");
        assertThat(crdb.preprocessDdl(null)).isEmpty();
        String crdbClean = crdb.preprocessDdl(
                "CREATE TABLE t (id INT8 PRIMARY KEY, v STRING, INDEX idx_v (v) STORING (id), FAMILY f1 (id, v)) INTERLEAVE IN PARENT p (id);");
        assertThat(crdbClean).doesNotContain("FAMILY").doesNotContain("STORING").doesNotContain("INTERLEAVE");
        assertThat(crdb.catalogCheckConstraintQuery()).isPresent();
        assertThat(crdb.catalogEnumQuery()).isPresent();
        assertThat(crdb.catalogRowEstimateQuery()).isPresent();

        DuckDbDialect duck = (DuckDbDialect) DialectRegistry.get(DialectId.DUCKDB);
        assertThat(duck.defaultSchema()).isEqualTo("main");
        assertThat(duck.mapSqlType(null)).isEqualTo(LogicalType.STRING);
        assertThat(duck.mapSqlType("HUGEINT")).isEqualTo(LogicalType.BIGINT);
        assertThat(duck.mapSqlType("UBIGINT")).isEqualTo(LogicalType.BIGINT);
        assertThat(duck.mapSqlType("INT8")).isEqualTo(LogicalType.BIGINT);
        assertThat(duck.mapSqlType("UINTEGER")).isEqualTo(LogicalType.INTEGER);
        assertThat(duck.mapSqlType("UTINYINT")).isEqualTo(LogicalType.INTEGER);
        assertThat(duck.mapSqlType("USMALLINT")).isEqualTo(LogicalType.INTEGER);
        assertThat(duck.mapSqlType("INT1")).isEqualTo(LogicalType.INTEGER);
        assertThat(duck.mapSqlType("FLOAT4")).isEqualTo(LogicalType.DOUBLE);
        assertThat(duck.mapSqlType("FLOAT8")).isEqualTo(LogicalType.DOUBLE);
        assertThat(duck.mapSqlType("FLOAT[384]")).isEqualTo(LogicalType.VECTOR);
        assertThat(duck.mapSqlType("DOUBLE[16]")).isEqualTo(LogicalType.VECTOR);
        assertThat(duck.mapSqlType("LIST")).isEqualTo(LogicalType.ARRAY);
        assertThat(duck.mapSqlType("LIST<INT>")).isEqualTo(LogicalType.ARRAY);
        assertThat(duck.mapSqlType("VARCHAR[]")).isEqualTo(LogicalType.ARRAY);
        assertThat(duck.mapSqlType("STRUCT")).isEqualTo(LogicalType.STRUCT);
        assertThat(duck.mapSqlType("STRUCT(a INT, b VARCHAR)")).isEqualTo(LogicalType.STRUCT);
        assertThat(duck.formatSqlLiteral(List.of(1, 2), arrCol)).isEqualTo("[1, 2]");
        assertThat(duck.formatSqlLiteral(List.of(0.1f, 0.2f), ColumnDef.builder("emb", LogicalType.VECTOR).build()))
                .isEqualTo("[0.1, 0.2]");
        assertThat(duck.formatSqlLiteral("hello", null)).isEqualTo("'hello'");
        assertThat(duck.copyFromParquetSql(TableId.of("main", "events"), "data/events'1.parquet"))
                .isEqualTo("COPY \"main\".\"events\" FROM 'data/events''1.parquet' (FORMAT PARQUET)");
        assertThat(duck.preprocessDdl(null)).isEmpty();
        assertThat(duck.preprocessDdl("CREATE SEQUENCE s1; CREATE TABLE t (id INT DEFAULT nextval('s1'));"))
                .doesNotContain("CREATE SEQUENCE").doesNotContain("nextval");

        DatabaseDialect ch = DialectRegistry.get(DialectId.CLICKHOUSE);
        assertThat(ch.defaultSchema()).isEqualTo("default");
        assertThat(ch.capabilities().supportsForeignKeys()).isFalse();
        assertThat(ch.mapSqlType(null)).isEqualTo(LogicalType.STRING);
        assertThat(ch.mapSqlType("Nullable(Int32)")).isEqualTo(LogicalType.INTEGER);
        assertThat(ch.mapSqlType("LowCardinality(String)")).isEqualTo(LogicalType.STRING);
        assertThat(ch.mapSqlType("Int8")).isEqualTo(LogicalType.INTEGER);
        assertThat(ch.mapSqlType("Int16")).isEqualTo(LogicalType.INTEGER);
        assertThat(ch.mapSqlType("UInt8")).isEqualTo(LogicalType.INTEGER);
        assertThat(ch.mapSqlType("UInt16")).isEqualTo(LogicalType.INTEGER);
        assertThat(ch.mapSqlType("UInt32")).isEqualTo(LogicalType.INTEGER);
        assertThat(ch.mapSqlType("Int64")).isEqualTo(LogicalType.BIGINT);
        assertThat(ch.mapSqlType("Int128")).isEqualTo(LogicalType.BIGINT);
        assertThat(ch.mapSqlType("Int256")).isEqualTo(LogicalType.BIGINT);
        assertThat(ch.mapSqlType("UInt64")).isEqualTo(LogicalType.BIGINT);
        assertThat(ch.mapSqlType("UInt128")).isEqualTo(LogicalType.BIGINT);
        assertThat(ch.mapSqlType("UInt256")).isEqualTo(LogicalType.BIGINT);
        assertThat(ch.mapSqlType("Float32")).isEqualTo(LogicalType.DOUBLE);
        assertThat(ch.mapSqlType("Float64")).isEqualTo(LogicalType.DOUBLE);
        assertThat(ch.mapSqlType("Decimal(10, 2)")).isEqualTo(LogicalType.DECIMAL);
        assertThat(ch.mapSqlType("Date32")).isEqualTo(LogicalType.DATE);
        assertThat(ch.mapSqlType("DateTime")).isEqualTo(LogicalType.TIMESTAMP);
        assertThat(ch.mapSqlType("DateTime64(3)")).isEqualTo(LogicalType.TIMESTAMP);
        assertThat(ch.mapSqlType("FixedString(4)")).isEqualTo(LogicalType.CHAR);
        assertThat(ch.mapSqlType("Array(Float32)")).isEqualTo(LogicalType.VECTOR);
        assertThat(ch.mapSqlType("Array(Float64)")).isEqualTo(LogicalType.VECTOR);
        assertThat(ch.mapSqlType("Array(String)")).isEqualTo(LogicalType.ARRAY);
        assertThat(ch.mapSqlType("ARRAY")).isEqualTo(LogicalType.ARRAY);
        assertThat(ch.mapSqlType("Tuple(a Int32, b String)")).isEqualTo(LogicalType.STRUCT);
        assertThat(ch.mapSqlType("TUPLE")).isEqualTo(LogicalType.STRUCT);
        assertThat(ch.formatSqlLiteral(List.of("a", "b"), arrCol)).isEqualTo("['a', 'b']");
        assertThat(ch.formatSqlLiteral(null, arrCol)).isEqualTo("NULL");
        assertThat(ch.preprocessDdl(null)).isEmpty();
        assertThat(ch.preprocessDdl("CREATE TABLE t (id Int32, note Nullable(String)) ENGINE = MergeTree() ORDER BY id;"))
                .doesNotContain("ENGINE = MergeTree").contains("note String");
    }

    @Test
    void ddlGeneratorAndBaseDialectHandleTierADialectsAndComplexTypes() {
        TableId tblId = TableId.of("analytics", "embeddings");
        TableId parentId = TableId.of("analytics", "tenants");
        TableDef table = new TableDef(
                tblId,
                List.of(
                        ColumnDef.builder("id", LogicalType.BIGINT).nullable(false).identity(true).build(),
                        ColumnDef.builder("tenant_id", LogicalType.INTEGER).nullable(false).build(),
                        ColumnDef.builder("tags", LogicalType.ARRAY)
                                .typeSpec(ColumnTypeSpec.array(ColumnTypeSpec.scalar(LogicalType.STRING))).build(),
                        ColumnDef.builder("meta", LogicalType.STRUCT)
                                .typeSpec(ColumnTypeSpec.struct(List.of(
                                        new ColumnTypeSpec.StructField("city", ColumnTypeSpec.scalar(LogicalType.STRING), true),
                                        new ColumnTypeSpec.StructField("score", ColumnTypeSpec.scalar(LogicalType.INTEGER), false)
                                ))).build(),
                        ColumnDef.builder("props", LogicalType.JSON).rawSqlType("JSONB").typeSpec(ColumnTypeSpec.jsonb()).build(),
                        ColumnDef.builder("vec", LogicalType.VECTOR).typeSpec(ColumnTypeSpec.vector(64, "FLOAT")).build()
                ),
                List.of("id"),
                List.of(),
                List.of(new ForeignKeyDef("fk_emb_tenant", tblId, List.of("tenant_id"), parentId, List.of("id"), false)),
                List.of()
        );

        DialectDdlGenerator.GeneratedDdlBundle pg = DialectDdlGenerator.generate(
                DialectId.POSTGRESQL, List.of(table), DialectDdlGenerator.DdlOptions.cleanRecreate(true));
        assertThat(pg.dialectId()).isEqualTo(DialectId.POSTGRESQL);
        assertThat(pg.createTableStatements().getFirst())
                .contains("\"tags\" VARCHAR(255)[]")
                .contains("\"meta\" JSONB")
                .contains("\"props\" JSONB")
                .contains("\"vec\" VECTOR(64)");

        DialectDdlGenerator.GeneratedDdlBundle duck = DialectDdlGenerator.generate(
                DialectId.DUCKDB, List.of(table), DialectDdlGenerator.DdlOptions.cleanRecreate(true));
        assertThat(duck.createTableStatements().getFirst())
                .contains("\"meta\" STRUCT(city VARCHAR(255), score INTEGER)")
                .contains("\"vec\" FLOAT[64]");

        DialectDdlGenerator.GeneratedDdlBundle ch = DialectDdlGenerator.generate(
                DialectId.CLICKHOUSE, List.of(table), DialectDdlGenerator.DdlOptions.cleanRecreate(true));
        assertThat(ch.schemaStatements().getFirst()).contains("CREATE DATABASE IF NOT EXISTS \"analytics\"");
        assertThat(ch.createTableStatements().getFirst())
                .contains("ENGINE = MergeTree() ORDER BY (\"id\")")
                .contains("\"vec\" Nullable(Array(Float32))")
                .contains("\"meta\" Nullable(Tuple(city String, score Int32))");
        assertThat(ch.foreignKeyStatements()).isEmpty();

        DialectDdlGenerator.GeneratedDdlBundle maria = DialectDdlGenerator.generate(
                DialectId.MARIADB, List.of(table), DialectDdlGenerator.DdlOptions.cleanRecreate(true));
        assertThat(maria.createTableStatements().getFirst())
                .contains("`id` BIGINT NOT NULL AUTO_INCREMENT")
                .contains("`vec` VECTOR(64)")
                .endsWith("ENGINE=InnoDB DEFAULT CHARSET=utf8mb4");

        for (DialectId dId : List.of(
                DialectId.COCKROACHDB, DialectId.SQL_SERVER, DialectId.ORACLE,
                DialectId.DB2_LUW, DialectId.DB2_ZOS, DialectId.GENERIC)) {
            DialectDdlGenerator.GeneratedDdlBundle b = DialectDdlGenerator.generate(
                    dId, List.of(table), DialectDdlGenerator.DdlOptions.cleanRecreate(true));
            assertThat(b.createTableStatements()).hasSize(1);
        }

        // Scalar element types inside ARRAY across PostgreSQL & ClickHouse
        List<ColumnDef> arrayCols = List.of(
                ColumnDef.builder("a_int", LogicalType.ARRAY).typeSpec(ColumnTypeSpec.array(ColumnTypeSpec.scalar(LogicalType.INTEGER))).build(),
                ColumnDef.builder("a_big", LogicalType.ARRAY).typeSpec(ColumnTypeSpec.array(ColumnTypeSpec.scalar(LogicalType.BIGINT))).build(),
                ColumnDef.builder("a_dbl", LogicalType.ARRAY).typeSpec(ColumnTypeSpec.array(ColumnTypeSpec.scalar(LogicalType.DOUBLE))).build(),
                ColumnDef.builder("a_dec", LogicalType.ARRAY).typeSpec(ColumnTypeSpec.array(ColumnTypeSpec.scalar(LogicalType.DECIMAL))).build(),
                ColumnDef.builder("a_bool", LogicalType.ARRAY).typeSpec(ColumnTypeSpec.array(ColumnTypeSpec.scalar(LogicalType.BOOLEAN))).build(),
                ColumnDef.builder("a_date", LogicalType.ARRAY).typeSpec(ColumnTypeSpec.array(ColumnTypeSpec.scalar(LogicalType.DATE))).build(),
                ColumnDef.builder("a_ts", LogicalType.ARRAY).typeSpec(ColumnTypeSpec.array(ColumnTypeSpec.scalar(LogicalType.TIMESTAMP))).build(),
                ColumnDef.builder("a_uuid", LogicalType.ARRAY).typeSpec(ColumnTypeSpec.array(ColumnTypeSpec.scalar(LogicalType.UUID))).build()
        );
        TableDef arrTable = new TableDef(TableId.of("arr_tbl"), arrayCols, List.of(), List.of(), List.of(), List.of());
        assertThat(DialectDdlGenerator.generate(DialectId.POSTGRESQL, List.of(arrTable), DialectDdlGenerator.DdlOptions.safeAdditive(true))
                .createTableStatements().getFirst()).contains("INTEGER[]", "BIGINT[]", "UUID[]");
        assertThat(DialectDdlGenerator.generate(DialectId.CLICKHOUSE, List.of(arrTable), DialectDdlGenerator.DdlOptions.safeAdditive(true))
                .createTableStatements().getFirst()).contains("Array(Int32)", "Array(Int64)", "Array(UUID)");

        // All-scalar types on ClickHouse + MariaDB + empty STRUCT fallback
        TableDef allScalars = new TableDef(
                TableId.of("analytics", "ch_all"),
                List.of(
                        ColumnDef.builder("c_char", LogicalType.CHAR).length(8).build(),
                        ColumnDef.builder("c_str", LogicalType.STRING).length(50).build(),
                        ColumnDef.builder("c_clob", LogicalType.CLOB).build(),
                        ColumnDef.builder("c_int", LogicalType.INTEGER).build(),
                        ColumnDef.builder("c_big", LogicalType.BIGINT).build(),
                        ColumnDef.builder("c_dec", LogicalType.DECIMAL).precision(10).scale(2).build(),
                        ColumnDef.builder("c_dbl", LogicalType.DOUBLE).build(),
                        ColumnDef.builder("c_bool", LogicalType.BOOLEAN).build(),
                        ColumnDef.builder("c_date", LogicalType.DATE).build(),
                        ColumnDef.builder("c_time", LogicalType.TIME).build(),
                        ColumnDef.builder("c_ts", LogicalType.TIMESTAMP).build(),
                        ColumnDef.builder("c_uuid", LogicalType.UUID).build(),
                        ColumnDef.builder("c_xml", LogicalType.XML).build(),
                        ColumnDef.builder("c_bin", LogicalType.BINARY).length(32).build(),
                        ColumnDef.builder("c_struct_empty", LogicalType.STRUCT).build()
                ),
                List.of(), List.of(), List.of(), List.of()
        );
        String chAll = DialectDdlGenerator.generate(
                DialectId.CLICKHOUSE, List.of(allScalars), DialectDdlGenerator.DdlOptions.safeAdditive(true))
                .createTableStatements().getFirst();
        assertThat(chAll).contains("FixedString(8)", "Decimal(10, 2)", "DateTime64(3)", "Bool", "ORDER BY tuple()");
        String duckEmptyStruct = DialectDdlGenerator.generate(
                DialectId.DUCKDB, List.of(allScalars), DialectDdlGenerator.DdlOptions.safeAdditive(true))
                .createTableStatements().getFirst();
        assertThat(duckEmptyStruct).contains("JSON");

        DatabaseDialect generic = DialectRegistry.get(DialectId.GENERIC);
        assertThat(generic.formatSqlLiteral(new float[]{0.5f, -0.25f}, null)).isEqualTo("'[0.5,-0.25]'");
        assertThat(generic.formatSqlLiteral(new double[]{1.25, 2.5}, null)).isEqualTo("'[1.25,2.5]'");
        Map<String, Object> nested = new LinkedHashMap<>();
        nested.put("k", "v\"1");
        nested.put("arr", List.of(1, true));
        assertThat(generic.formatSqlLiteral(nested, null)).isEqualTo("'{\"k\":\"v\\\"1\",\"arr\":[1,true]}'");
    }
}
