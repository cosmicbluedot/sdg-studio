package dev.sdg.core.parser;

import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.dialect.DialectId;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.generator.QualityReport;
import dev.sdg.core.generator.RowSink;
import dev.sdg.core.generator.SyntheticDataGenerator;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.ColumnTypeSpec;
import dev.sdg.core.schema.LogicalType;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.schema.TableId;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ComplexTypesAndSchemaParsersTest {

    @Test
    void parsesComplexTypesAcrossDialectsAndGeneratesTypedRows() throws Exception {
        DdlSchemaParser parser = new DdlSchemaParser();

        SchemaModel pgSchema = parser.parse("""
                CREATE TABLE public.docs (
                    id BIGINT PRIMARY KEY,
                    tags TEXT[] NOT NULL,
                    attrs JSONB,
                    embedding VECTOR(16)
                );
                """, DialectId.POSTGRESQL);
        TableDef pgDocs = pgSchema.requireTable(TableId.of("public", "docs"));
        assertThat(pgDocs.findColumn("tags").orElseThrow().logicalType()).isEqualTo(LogicalType.ARRAY);
        assertThat(pgDocs.findColumn("tags").orElseThrow().effectiveTypeSpec().elementType().scalarType())
                .isEqualTo(LogicalType.STRING);
        assertThat(pgDocs.findColumn("attrs").orElseThrow().effectiveTypeSpec().kind())
                .isEqualTo(ColumnTypeSpec.Kind.JSONB);
        assertThat(pgDocs.findColumn("embedding").orElseThrow().effectiveTypeSpec().vectorDimensions()).isEqualTo(16);

        SchemaModel duckSchema = parser.parse("""
                CREATE TABLE main.events (
                    id INTEGER PRIMARY KEY,
                    geo STRUCT(city VARCHAR, zip INTEGER),
                    nums LIST<INTEGER>,
                    vec FLOAT[8],
                    nested STRUCT<k: VARCHAR, v: DECIMAL>
                );
                """, DialectId.DUCKDB);
        TableDef duckEvents = duckSchema.requireTable(TableId.of("main", "events"));
        assertThat(duckEvents.findColumn("geo").orElseThrow().effectiveTypeSpec().fields()).hasSize(2);
        assertThat(duckEvents.findColumn("nums").orElseThrow().logicalType()).isEqualTo(LogicalType.ARRAY);
        assertThat(duckEvents.findColumn("vec").orElseThrow().effectiveTypeSpec().vectorDimensions()).isEqualTo(8);
        assertThat(duckEvents.findColumn("nested").orElseThrow().logicalType()).isEqualTo(LogicalType.STRUCT);

        SchemaModel chSchema = parser.parse("""
                CREATE TABLE default.metrics (
                    id Int64,
                    labels Array(String),
                    meta Tuple(host String, code Int32),
                    emb Nullable(Array(Float32)),
                    emb2 Array(Float64),
                    raw_arr ARRAY,
                    raw_vec VECTOR,
                    row_col ROW(x INT, y VARCHAR)
                ) ENGINE = MergeTree() ORDER BY id;
                """, DialectId.CLICKHOUSE);
        TableDef chMetrics = chSchema.requireTable(TableId.of("default", "metrics"));
        assertThat(chMetrics.findColumn("labels").orElseThrow().logicalType()).isEqualTo(LogicalType.ARRAY);
        assertThat(chMetrics.findColumn("meta").orElseThrow().logicalType()).isEqualTo(LogicalType.STRUCT);
        assertThat(chMetrics.findColumn("emb").orElseThrow().logicalType()).isEqualTo(LogicalType.VECTOR);
        assertThat(chMetrics.findColumn("emb2").orElseThrow().logicalType()).isEqualTo(LogicalType.VECTOR);
        assertThat(chMetrics.findColumn("raw_arr").orElseThrow().logicalType()).isEqualTo(LogicalType.ARRAY);
        assertThat(chMetrics.findColumn("raw_vec").orElseThrow().effectiveTypeSpec().vectorDimensions()).isEqualTo(128);
        assertThat(chMetrics.findColumn("row_col").orElseThrow().logicalType()).isEqualTo(LogicalType.STRUCT);

        // Stateless generation + stateful generation (via nullable FK / unique) cover both AutoValueGenerator & CompiledColumnPlan
        ProjectConfig cfg = new ProjectConfig();
        cfg.setDialectId(DialectId.DUCKDB);
        cfg.setDefaultRows(4);
        List<Map<String, Object>> rows = new ArrayList<>();
        QualityReport report = new SyntheticDataGenerator().generate(
                duckSchema, cfg, (RowSink) row -> rows.add(row.values())
        );
        assertThat(report.tables()).hasSize(1);
        assertThat(rows).hasSize(4);
        assertThat(rows.getFirst().get("geo")).isInstanceOf(Map.class);
        assertThat(rows.getFirst().get("nums")).isInstanceOf(List.class);
        assertThat((List<?>) rows.getFirst().get("vec")).hasSize(8);

        // Also cover ColumnValueGenerator -> AutoValueGenerator directly for ARRAY / STRUCT / VECTOR / JSONB
        dev.sdg.core.generator.ColumnValueGenerator cvg = new dev.sdg.core.generator.ColumnValueGenerator();
        dev.sdg.core.generator.CounterRng rng = new dev.sdg.core.generator.CounterRng(123L);
        for (ColumnDef c : duckEvents.columns()) {
            Object val = cvg.generate(duckEvents, c, null, 0L, rng, null, Map.of(), 0.0).value();
            assertThat(val).isNotNull();
        }
        ColumnDef jsonbCol = pgDocs.findColumn("attrs").orElseThrow();
        assertThat(cvg.generate(pgDocs, jsonbCol, null, 0L, rng, null, Map.of(), 0.0).value()).isNotNull();
        ColumnDef emptyStructCol = ColumnDef.builder("empty_s", LogicalType.STRUCT).build();
        assertThat(cvg.generate(duckEvents, emptyStructCol, null, 0L, rng, null, Map.of(), 0.0).value())
                .isInstanceOf(Map.class);
        ColumnDef nestedArrCol = ColumnDef.builder("nested_arr", LogicalType.ARRAY)
                .typeSpec(ColumnTypeSpec.array(ColumnTypeSpec.array(ColumnTypeSpec.scalar(LogicalType.INTEGER)))).build();
        assertThat(cvg.generate(duckEvents, nestedArrCol, null, 0L, rng, null, Map.of(), 0.0).value())
                .isInstanceOf(List.class);
    }

    @Test
    void parsesDbtManifestContractsTestsAndSources(@TempDir Path tempDir) throws Exception {
        String manifest = """
                {
                  "metadata": { "dbt_schema_version": "https://schemas.getdbt.com/dbt/manifest/v11.json" },
                  "nodes": {
                    "model.shop.customers": {
                      "resource_type": "model",
                      "schema": "mart",
                      "name": "customers",
                      "columns": {
                        "id": { "name": "id", "data_type": "BIGINT", "constraints": [{"type": "primary_key"}] },
                        "email": { "name": "email", "data_type": "VARCHAR(120)", "constraints": [{"type": "not_null"}, {"type": "unique"}] },
                        "score": { "name": "score", "data_type": "DECIMAL(10, 2)", "constraints": [{"type": "check", "expression": "score >= 0"}] },
                        "status": { "name": "status", "data_type": "VARCHAR(16)" }
                      },
                      "constraints": [
                        { "type": "unique", "name": "uq_cust_email_status", "columns": ["email", "status"] }
                      ]
                    },
                    "model.shop.orders": {
                      "resource_type": "model",
                      "schema": "mart",
                      "alias": "orders_tbl",
                      "name": "orders",
                      "columns": {
                        "order_id": { "name": "order_id", "data_type": "BIGINT" },
                        "customer_id": { "name": "customer_id", "data_type": "BIGINT" },
                        "source_id": { "name": "source_id", "data_type": "UUID" },
                        "tags": { "name": "tags", "data_type": "TEXT[]" }
                      },
                      "constraints": [
                        { "type": "primary_key", "columns": ["order_id"] },
                        { "type": "check", "expression": "order_id > 0" },
                        { "type": "foreign_key", "columns": ["customer_id"], "to": "customers", "to_columns": ["id"] }
                      ]
                    },
                    "seed.shop.currencies": {
                      "resource_type": "seed",
                      "schema": "ref",
                      "name": "currencies",
                      "columns": { "code": { "name": "code", "data_type": "CHAR(3)" } }
                    },
                    "test.shop.not_null_orders_order_id": {
                      "resource_type": "test",
                      "depends_on": { "nodes": ["model.shop.orders"] },
                      "test_metadata": { "name": "not_null", "kwargs": { "column_name": "customer_id" } }
                    },
                    "test.shop.unique_orders_order_id": {
                      "resource_type": "test",
                      "attached_node": "model.shop.orders",
                      "column_name": "order_id",
                      "test_metadata": { "name": "unique", "kwargs": { "column_name": "order_id" } }
                    },
                    "test.shop.accepted_values_cust_status": {
                      "resource_type": "test",
                      "attached_node": "model.shop.customers",
                      "column_name": "status",
                      "test_metadata": { "name": "accepted_values", "kwargs": { "values": ["ACTIVE", "CLOSED"] } }
                    },
                    "test.shop.rel_orders_source": {
                      "resource_type": "test",
                      "attached_node": "model.shop.orders",
                      "column_name": "source_id",
                      "test_metadata": {
                        "name": "relationships",
                        "kwargs": { "to": "source('raw', 'raw_events')", "field": "id", "column_name": "source_id" }
                      }
                    }
                  },
                  "sources": {
                    "source.shop.raw_events": {
                      "resource_type": "source",
                      "schema": "raw",
                      "name": "raw_events",
                      "columns": { "id": { "name": "id", "data_type": "UUID" } }
                    }
                  }
                }
                """;
        Path manifestFile = tempDir.resolve("manifest.json");
        Files.writeString(manifestFile, manifest);

        assertThat(SchemaInputDetector.detect(manifestFile)).isEqualTo(SchemaInputDetector.InputFormat.DBT_MANIFEST);
        assertThat(SchemaInputDetector.detect(tempDir)).isEqualTo(SchemaInputDetector.InputFormat.DBT_MANIFEST);
        SchemaModel schema = SchemaInputDetector.parse(manifestFile, DialectType.POSTGRESQL);

        TableDef customers = schema.requireTable(TableId.of("mart", "customers"));
        assertThat(customers.primaryKeyColumns()).containsExactly("id");
        assertThat(customers.findColumn("score").orElseThrow().precision()).isEqualTo(10);
        assertThat(customers.findColumn("score").orElseThrow().scale()).isEqualTo(2);
        assertThat(customers.checkConstraints()).hasSize(2);
        assertThat(customers.uniqueConstraints()).hasSizeGreaterThanOrEqualTo(2);

        TableDef orders = schema.requireTable(TableId.of("mart", "orders_tbl"));
        assertThat(orders.findColumn("customer_id").orElseThrow().nullable()).isFalse();
        assertThat(orders.findColumn("tags").orElseThrow().logicalType()).isEqualTo(LogicalType.ARRAY);
        assertThat(orders.foreignKeys()).hasSize(2);
        assertThat(schema.findTable("ref.currencies")).isPresent();
        assertThat(schema.findTable("raw.raw_events")).isPresent();
    }

    @Test
    void parsesFlywayMigrationsWithAlterAddDropAndDropTable(@TempDir Path tempDir) throws Exception {
        Path v1 = tempDir.resolve("V1__init.sql");
        Path v2 = tempDir.resolve("V2__add_cols.sql");
        Path v10 = tempDir.resolve("V10__drop_cols_and_tbl.sql");
        Files.writeString(v1, """
                CREATE TABLE users (id BIGINT PRIMARY KEY, email VARCHAR(120) NOT NULL, legacy_col INT);
                CREATE TABLE temp_staging (id INT PRIMARY KEY);
                """);
        Files.writeString(v2, "ALTER TABLE users ADD COLUMN status VARCHAR(16) NOT NULL;");
        Files.writeString(v10, """
                ALTER TABLE users DROP COLUMN legacy_col;
                DROP TABLE temp_staging;
                """);

        assertThat(SchemaInputDetector.detect(tempDir)).isEqualTo(SchemaInputDetector.InputFormat.FLYWAY_SQL);
        assertThat(SchemaInputDetector.detect(List.of(v1, v2))).isEqualTo(SchemaInputDetector.InputFormat.FLYWAY_SQL);
        SchemaModel schema = SchemaInputDetector.parse(List.of(v10, v1, v2), DialectType.POSTGRESQL);
        TableDef users = schema.requireTable(TableId.of("public", "users"));
        assertThat(users.findColumn("status")).isPresent();
        assertThat(users.findColumn("status").orElseThrow().nullable()).isFalse();
        assertThat(users.findColumn("legacy_col")).isEmpty();
        assertThat(schema.findTable("temp_staging")).isEmpty();

        assertThatThrownBy(() -> new FlywayMigrationSchemaParser().parseDirectory(v1, DialectId.GENERIC))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void parsesLiquibaseXmlYamlIncludeAllAndSecurityGuards(@TempDir Path tempDir) throws Exception {
        Path subDir = tempDir.resolve("changes");
        Path allDir = tempDir.resolve("extra");
        Files.createDirectories(subDir);
        Files.createDirectories(allDir);

        Files.writeString(allDir.resolve("01-extra.sql"), "CREATE TABLE audit_log (id BIGINT PRIMARY KEY);");
        Files.writeString(subDir.resolve("v2.yaml"), """
                databaseChangeLog:
                  - includeAll:
                      path: ../extra
                      relativeToChangelogFile: true
                  - changeSet:
                      id: 2
                      author: dev
                      changes:
                        - createTable:
                            tableName: orders
                            columns:
                              - column: { name: id, type: BIGINT }
                              - column: { name: cust_id, type: BIGINT, constraints: { nullable: false } }
                              - column: { name: ref_code, type: VARCHAR(20), constraints: { unique: true } }
                              - column: { name: old_col, type: INT }
                        - addPrimaryKey:
                            tableName: orders
                            columnNames: id
                        - addColumn:
                            tableName: orders
                            columns:
                              - column: { name: amount, type: "DECIMAL(12,2)" }
                        - dropColumn:
                            tableName: orders
                            columnName: old_col
                        - addUniqueConstraint:
                            tableName: orders
                            columnNames: ref_code
                            constraintName: uq_orders_ref
                        - createIndex:
                            tableName: orders
                            indexName: idx_orders_cust
                            unique: true
                            columns:
                              - column: { name: cust_id }
                        - addForeignKeyConstraint:
                            baseTableName: orders
                            baseColumnNames: cust_id
                            referencedTableName: customers
                            referencedColumnNames: id
                            constraintName: fk_orders_cust
                        - sql:
                            sql: "CREATE TABLE yaml_sql_tbl (id INT PRIMARY KEY);"
                        - dropTable:
                            tableName: yaml_sql_tbl
                """);
        Path rootXml = tempDir.resolve("db.changelog-master.xml");
        Files.writeString(rootXml, """
                <databaseChangeLog xmlns="http://www.liquibase.org/xml/ns/dbchangelog">
                  <changeSet id="1" author="dev">
                    <createTable tableName="customers">
                      <column name="id" type="BIGINT"><constraints primaryKey="true" nullable="false"/></column>
                      <column name="code" type="VARCHAR(20)"><constraints unique="true"/></column>
                      <column name="tmp_col" type="INT"/>
                    </createTable>
                    <addColumn tableName="customers">
                      <column name="tier" type="CHAR(2)"/>
                    </addColumn>
                    <dropColumn tableName="customers" columnName="tmp_col"/>
                    <addPrimaryKey tableName="customers" columnNames="id"/>
                    <addUniqueConstraint tableName="customers" columnNames="code" constraintName="uq_cust_code"/>
                    <createIndex tableName="customers" indexName="idx_cust_tier" unique="true">
                      <column name="tier"/>
                    </createIndex>
                    <sql>CREATE TABLE xml_drop_tbl (id INT PRIMARY KEY);</sql>
                    <dropTable tableName="xml_drop_tbl"/>
                  </changeSet>
                  <include file="changes/v2.yaml" relativeToChangelogFile="true"/>
                  <includeAll path="extra" relativeToChangelogFile="false"/>
                  <include file="changes/v2.yaml" relativeToChangelogFile="false"/>
                </databaseChangeLog>
                """);

        assertThat(SchemaInputDetector.detect(rootXml))
                .isEqualTo(SchemaInputDetector.InputFormat.LIQUIBASE_CHANGELOG);
        assertThat(SchemaInputDetector.detect(tempDir))
                .isEqualTo(SchemaInputDetector.InputFormat.LIQUIBASE_CHANGELOG);
        assertThat(SchemaInputDetector.detect(List.of(rootXml, subDir.resolve("v2.yaml"))))
                .isEqualTo(SchemaInputDetector.InputFormat.LIQUIBASE_CHANGELOG);
        assertThat(SchemaInputDetector.detect(subDir.resolve("v2.yaml")))
                .isEqualTo(SchemaInputDetector.InputFormat.LIQUIBASE_CHANGELOG);
        SchemaModel schema = SchemaInputDetector.parse(List.of(rootXml), DialectType.POSTGRESQL);

        TableDef cust = schema.requireTable(TableId.of("public", "customers"));
        assertThat(cust.findColumn("tmp_col")).isEmpty();
        assertThat(cust.findColumn("tier")).isPresent();
        TableDef orders = schema.requireTable(TableId.of("public", "orders"));
        assertThat(orders.findColumn("amount").orElseThrow().precision()).isEqualTo(12);
        assertThat(orders.findColumn("old_col")).isEmpty();
        assertThat(orders.foreignKeys()).hasSize(1);
        assertThat(schema.findTable("audit_log")).isPresent();
        assertThat(schema.findTable("xml_drop_tbl")).isEmpty();
        assertThat(schema.findTable("yaml_sql_tbl")).isEmpty();

        // Depth > 16 guard
        LiquibaseChangelogSchemaParser lbParser = new LiquibaseChangelogSchemaParser();
        Path depthDir = tempDir.resolve("depth");
        Files.createDirectories(depthDir);
        for (int d = 0; d <= 17; d++) {
            String content = (d < 17)
                    ? "<databaseChangeLog><include file=\"d" + (d + 1) + ".xml\"/></databaseChangeLog>"
                    : "<databaseChangeLog/>";
            Files.writeString(depthDir.resolve("d" + d + ".xml"), content);
        }
        assertThatThrownBy(() -> lbParser.parse(depthDir.resolve("d0.xml"), DialectId.GENERIC))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("depth");

        // XXE attempt fails
        Path xxeXml = tempDir.resolve("xxe.xml");
        Files.writeString(xxeXml, """
                <?xml version="1.0"?>
                <!DOCTYPE foo [ <!ENTITY xxe SYSTEM "file:///etc/passwd"> ]>
                <databaseChangeLog><changeSet id="1" author="a"><sql>&xxe;</sql></changeSet></databaseChangeLog>
                """);
        assertThatThrownBy(() -> lbParser.parse(xxeXml, DialectId.GENERIC))
                .isInstanceOf(IllegalArgumentException.class);

        // Path traversal escape fails
        Path outside = tempDir.getParent().resolve("outside-" + UUID.randomUUID() + ".xml");
        Files.writeString(outside, "<databaseChangeLog/>");
        try {
            Path escapeXml = subDir.resolve("escape.xml");
            Files.writeString(escapeXml,
                    "<databaseChangeLog><include file=\"../../" + outside.getFileName() + "\"/></databaseChangeLog>");
            assertThatThrownBy(() -> lbParser.parse(escapeXml, DialectId.GENERIC))
                    .isInstanceOf(SecurityException.class);
        } finally {
            Files.deleteIfExists(outside);
        }

        // Circular include fails
        Path cycA = tempDir.resolve("cyc-a.xml");
        Path cycB = tempDir.resolve("cyc-b.xml");
        Files.writeString(cycA, "<databaseChangeLog><include file=\"cyc-b.xml\"/></databaseChangeLog>");
        Files.writeString(cycB, "<databaseChangeLog><include file=\"cyc-a.xml\"/></databaseChangeLog>");
        assertThatThrownBy(() -> lbParser.parse(cycA, DialectId.GENERIC))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void schemaInputDetectorAndJdbcIntrospectorCoverSqlDirAndDialects(@TempDir Path tempDir) throws Exception {
        Path sqlDir = tempDir.resolve("sql");
        Files.createDirectories(sqlDir);
        Path ddlFile = sqlDir.resolve("schema.sql");
        Files.writeString(ddlFile, "CREATE TABLE items (id BIGINT PRIMARY KEY, name VARCHAR(50));");

        assertThat(SchemaInputDetector.detect(sqlDir)).isEqualTo(SchemaInputDetector.InputFormat.SQL_DDL);
        assertThat(SchemaInputDetector.detect(List.of())).isEqualTo(SchemaInputDetector.InputFormat.SQL_DDL);
        assertThat(SchemaInputDetector.detectContent("x.xml", "<databaseChangeLog/>"))
                .isEqualTo(SchemaInputDetector.InputFormat.LIQUIBASE_CHANGELOG);
        assertThat(SchemaInputDetector.detectContent("x.yml", "databaseChangeLog:\n"))
                .isEqualTo(SchemaInputDetector.InputFormat.LIQUIBASE_CHANGELOG);
        assertThat(SchemaInputDetector.detectContent("m.json", "{\"nodes\":{},\"resource_type\":\"model\"}"))
                .isEqualTo(SchemaInputDetector.InputFormat.DBT_MANIFEST);
        assertThat(SchemaInputDetector.detectContent("V1__init.sql", "CREATE TABLE a(id INT);"))
                .isEqualTo(SchemaInputDetector.InputFormat.FLYWAY_SQL);
        assertThat(SchemaInputDetector.parse(sqlDir, DialectType.GENERIC).tableCount()).isEqualTo(1);
        assertThat(SchemaInputDetector.parse(List.of(), DialectId.GENERIC).tableCount()).isZero();
        assertThat(SchemaInputDetector.parse(List.of(ddlFile, ddlFile), DialectId.GENERIC).tableCount()).isEqualTo(1);
        assertThat(new DbtManifestSchemaParser().parseJson((String) null, DialectId.GENERIC).tableCount()).isZero();

        String url = "jdbc:h2:mem:intro_v11_" + UUID.randomUUID().toString().replace("-", "")
                + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1";
        try (Connection conn = DriverManager.getConnection(url, "sa", "");
             Statement st = conn.createStatement()) {
            st.execute("CREATE SCHEMA IF NOT EXISTS app");
            st.execute("CREATE TABLE app.parents (id BIGINT PRIMARY KEY, code VARCHAR(16) UNIQUE NOT NULL)");
            st.execute("CREATE TABLE app.children (id BIGINT PRIMARY KEY, parent_id BIGINT REFERENCES app.parents(id))");

            JdbcSchemaIntrospector introspector = new JdbcSchemaIntrospector();
            assertThat(introspector.discoverSchemas(conn, DialectId.POSTGRESQL)).contains("app");
            assertThat(introspector.discoverTables(conn, DialectId.POSTGRESQL, List.of("app")))
                    .contains("app.parents", "app.children");

            JdbcSchemaIntrospector.DependencyResolution res = introspector.resolveTableDependencies(
                    conn, DialectId.POSTGRESQL, List.of("app"), List.of("app.children"), true, true, 1);
            assertThat(res.addedParents()).contains("app.parents");
            assertThat(introspector.resolveTableDependencies(
                    conn, DialectId.POSTGRESQL, List.of("app"), List.of(), true, true, 1).allTables()).isEmpty();

            SchemaModel schema = introspector.introspect(conn, DialectId.POSTGRESQL, List.of("app"));
            assertThat(schema.dialectId()).isEqualTo(DialectId.POSTGRESQL);
            assertThat(schema.requireTable(TableId.of("app", "children")).foreignKeys()).hasSize(1);

            // Exercise uppercaseCatalog capability retry (Oracle) & catalogIsSchema capability (MariaDB)
            assertThat(introspector.discoverTables(conn, DialectId.ORACLE, List.of("app"))).isNotNull();
            assertThat(introspector.discoverSchemas(conn, DialectId.MARIADB)).isNotNull();
            assertThat(introspector.introspect(conn, DialectId.ORACLE, List.of("app"), List.of("parents")).tableCount())
                    .isEqualTo(1);
        }
    }
}
