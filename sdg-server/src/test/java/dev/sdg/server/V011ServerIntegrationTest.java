package dev.sdg.server;

import dev.sdg.core.config.LinkedColumnsConfig;
import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.TableConfig;
import dev.sdg.core.dialect.DatabaseDialect;
import dev.sdg.core.dialect.DialectCapabilities;
import dev.sdg.core.dialect.DialectId;
import dev.sdg.core.dialect.DialectRegistry;
import dev.sdg.core.plugin.PluginRegistry;
import dev.sdg.core.profiler.StatisticalProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasItems;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * End-to-end MockMvc integration tests for SDG Studio v0.11.0 server capabilities:
 * Tier-A &amp; plugin dialects, dbt/Flyway/Liquibase schema parsers + path traversal defense,
 * cloud warehouse DDL endpoint, join-sketch profile import, and SW2 multivariate fidelity serialization.
 */
@SpringBootTest
@AutoConfigureMockMvc
class V011ServerIntegrationTest {

    @TempDir
    static Path tempRoot;

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) {
        registry.add("sdg.workspaces-dir", () -> tempRoot.resolve("workspaces").toString());
        registry.add("sdg.output-dir", () -> tempRoot.resolve("output").toString());
        registry.add("sdg.runs-dir", () -> tempRoot.resolve("runs").toString());
        registry.add("sdg.examples-dir", () -> Path.of("../examples").toAbsolutePath().normalize().toString());
    }

    @Autowired
    MockMvc mvc;

    @Autowired
    WorkspaceService workspaceService;

    private final JsonMapper mapper = JsonMapper.builder().build();

    @Test
    void metadataAndDriversExposeTierADialectsPluginDialectsAndSchemaFormats() throws Exception {
        DatabaseDialect customDialect = new DatabaseDialect() {
            private final DialectCapabilities caps = DialectCapabilities.builder()
                    .displayName("Test Custom Warehouse")
                    .jdbcUrlPrefixes(List.of("jdbc:testwh:"))
                    .build();

            @Override public DialectId dialectId() { return DialectId.of("TEST_WH_PLUGIN"); }
            @Override public DialectCapabilities capabilities() { return caps; }
            @Override public String defaultSchema() { return "wh_public"; }
        };
        PluginRegistry.registerDialect(customDialect);

        mvc.perform(get("/api/metadata"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.dialects", hasItems(
                        "POSTGRESQL", "MARIADB", "COCKROACHDB", "DUCKDB", "CLICKHOUSE", "TEST_WH_PLUGIN")))
                .andExpect(jsonPath("$.supportedSchemaImportFormats", hasItems(
                        "SQL_DDL", "DBT_MANIFEST", "FLYWAY_SQL", "LIQUIBASE_CHANGELOG")))
                .andExpect(jsonPath("$.exportFormats", hasItems(
                        "DELTA", "CDC_DEBEZIUM", "DOCUMENT_NDJSON", "ELASTICSEARCH_BULK")))
                .andExpect(jsonPath("$.warehouseTargets", hasItems(
                        "SNOWFLAKE", "BIGQUERY", "DATABRICKS", "REDSHIFT")));

        mvc.perform(get("/api/drivers"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.dialects[?(@.dialect=='DUCKDB')].displayName").value("DuckDB"))
                .andExpect(jsonPath("$.dialects[?(@.dialect=='CLICKHOUSE')].bulkLoaderCapability").isNotEmpty())
                .andExpect(jsonPath("$.dialects[?(@.dialect=='TEST_WH_PLUGIN')].displayName")
                        .value("Test Custom Warehouse"));

        for (String dialectId : List.of("MARIADB", "COCKROACHDB", "DUCKDB", "CLICKHOUSE", "TEST_WH_PLUGIN")) {
            String wsName = "ws-" + dialectId.toLowerCase().replace('_', '-');
            mvc.perform(post("/api/v1/projects")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"name\":\"" + wsName + "\",\"dialect\":\"" + dialectId + "\",\"seed\":42,\"defaultRows\":5}"))
                    .andExpect(status().isCreated())
                    .andExpect(jsonPath("$.dialect").value(dialectId));

            mvc.perform(get("/api/v1/projects/" + wsName))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.dialect").value(dialectId));
        }
    }

    @Test
    void schemaImportSupportsDbtFlywayAndLiquibaseRelativeIncludesWhileBlockingTraversal() throws Exception {
        // 1. dbt manifest.json
        mvc.perform(post("/api/v1/projects")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"dbt-ws\",\"dialect\":\"DUCKDB\",\"seed\":1,\"defaultRows\":5}"))
                .andExpect(status().isCreated());
        String dbtManifest = """
                {
                  "metadata": {"dbt_schema_version": "https://schemas.getdbt.com/dbt/manifest/v11.json"},
                  "nodes": {
                    "model.shop.orders": {
                      "resource_type": "model",
                      "schema": "analytics",
                      "name": "orders",
                      "columns": {
                        "order_id": {"name": "order_id", "data_type": "BIGINT"},
                        "tags": {"name": "tags", "data_type": "VARCHAR[]"},
                        "payload": {"name": "payload", "data_type": "JSON"}
                      }
                    }
                  }
                }
                """;
        mvc.perform(post("/api/v1/projects/dbt-ws/ddls/text?filename=manifest.json")
                        .contentType(MediaType.TEXT_PLAIN)
                        .content(dbtManifest))
                .andExpect(status().isOk());

        mvc.perform(get("/api/v1/projects/dbt-ws/schema"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.dialect").value("DUCKDB"))
                .andExpect(jsonPath("$.tables[0].id.name").value("orders"))
                .andExpect(jsonPath("$.tables[0].columns[?(@.name=='tags')].typeSpec.kind").value("ARRAY"))
                .andExpect(jsonPath("$.tables[0].columns[?(@.name=='payload')].logicalType").value("JSON"));

        // 2. Flyway ordered migrations
        mvc.perform(post("/api/v1/projects")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"flyway-ws\",\"dialect\":\"POSTGRESQL\",\"seed\":1,\"defaultRows\":5}"))
                .andExpect(status().isCreated());
        mvc.perform(post("/api/v1/projects/flyway-ws/ddls/text?filename=V1__base.sql")
                        .contentType(MediaType.TEXT_PLAIN)
                        .content("CREATE TABLE app_users (id BIGINT PRIMARY KEY, email VARCHAR(120) NOT NULL);"))
                .andExpect(status().isOk());
        mvc.perform(post("/api/v1/projects/flyway-ws/ddls/text?filename=V2__orders.sql")
                        .contentType(MediaType.TEXT_PLAIN)
                        .content("""
                                CREATE TABLE app_orders (
                                    id BIGINT PRIMARY KEY,
                                    user_id BIGINT NOT NULL REFERENCES app_users(id),
                                    total NUMERIC(12,2) NOT NULL
                                );
                                """))
                .andExpect(status().isOk());

        mvc.perform(get("/api/v1/projects/flyway-ws/schema"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.tables.length()").value(2))
                .andExpect(jsonPath("$.tables[?(@.id.name=='app_orders')].foreignKeys[0].targetTable.name")
                        .value("app_users"));

        // 3. Liquibase changelog with nested relative includes + path-traversal blocking
        mvc.perform(post("/api/v1/projects")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"lb-ws\",\"dialect\":\"MARIADB\",\"seed\":1,\"defaultRows\":5}"))
                .andExpect(status().isCreated());
        String lbRoot = """
                <?xml version="1.0" encoding="UTF-8"?>
                <databaseChangeLog xmlns="http://www.liquibase.org/xml/ns/dbchangelog">
                    <include file="sub/01-customers.xml" relativeToChangelogFile="true"/>
                    <include file="sub/nested/02-invoices.xml" relativeToChangelogFile="true"/>
                </databaseChangeLog>
                """;
        String lbSub1 = """
                <?xml version="1.0" encoding="UTF-8"?>
                <databaseChangeLog xmlns="http://www.liquibase.org/xml/ns/dbchangelog">
                    <changeSet id="1" author="qa">
                        <createTable tableName="lb_customers">
                            <column name="id" type="BIGINT"><constraints primaryKey="true" nullable="false"/></column>
                            <column name="email" type="VARCHAR(120)"/>
                        </createTable>
                    </changeSet>
                </databaseChangeLog>
                """;
        String lbSub2 = """
                <?xml version="1.0" encoding="UTF-8"?>
                <databaseChangeLog xmlns="http://www.liquibase.org/xml/ns/dbchangelog">
                    <changeSet id="2" author="qa">
                        <createTable tableName="lb_invoices">
                            <column name="id" type="BIGINT"><constraints primaryKey="true" nullable="false"/></column>
                            <column name="customer_id" type="BIGINT"/>
                        </createTable>
                        <addForeignKeyConstraint baseTableName="lb_invoices" baseColumnNames="customer_id"
                            constraintName="fk_inv_cust" referencedTableName="lb_customers" referencedColumnNames="id"/>
                    </changeSet>
                </databaseChangeLog>
                """;
        mvc.perform(post("/api/v1/projects/lb-ws/ddls/text?filename=db/changelog-master.xml")
                        .contentType(MediaType.TEXT_PLAIN)
                        .content(lbRoot))
                .andExpect(status().isOk());
        mvc.perform(post("/api/v1/projects/lb-ws/ddls/text?filename=db/sub/01-customers.xml")
                        .contentType(MediaType.TEXT_PLAIN)
                        .content(lbSub1))
                .andExpect(status().isOk());
        mvc.perform(post("/api/v1/projects/lb-ws/ddls/text?filename=db/sub/nested/02-invoices.xml")
                        .contentType(MediaType.TEXT_PLAIN)
                        .content(lbSub2))
                .andExpect(status().isOk());

        Path lbNested = tempRoot.resolve("workspaces/lb-ws/ddls/db/sub/nested/02-invoices.xml");
        assertThat(Files.exists(lbNested)).isTrue();

        mvc.perform(get("/api/v1/projects/lb-ws/schema"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.tables.length()").value(2))
                .andExpect(jsonPath("$.tables[?(@.id.name=='lb_invoices')].foreignKeys[0].targetTable.name")
                        .value("lb_customers"));

        for (String badPath : List.of("../escape.xml", "db/../../escape.xml", "/etc/passwd", "sub\\evil.xml")) {
            assertThatThrownBy(() -> workspaceService.uploadDdl("lb-ws", badPath, "<empty/>", null))
                    .isInstanceOf(SecurityException.class);
        }

        // Verify nested relative GET /ddls/{*filename} works cleanly & symlink ancestor escape is blocked pre-mkdir
        mvc.perform(get("/api/v1/projects/lb-ws/ddls/db/sub/01-customers.xml"))
                .andExpect(status().isOk())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.content()
                        .string(containsString("lb_customers")));
        mvc.perform(get("/api/v1/projects/dbt-ws/ddls/manifest.json"))
                .andExpect(status().isOk())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.content()
                        .string(containsString("model.shop.orders")));

        Path outsideDir = Files.createDirectories(tempRoot.resolve("outside-escape"));
        Path symlinkDir = tempRoot.resolve("workspaces/lb-ws/ddls/sym_escape");
        Files.createSymbolicLink(symlinkDir, outsideDir);
        assertThatThrownBy(() -> workspaceService.uploadDdl(
                "lb-ws", "sym_escape/nested/pwn.sql", "CREATE TABLE x (id INT);", null))
                .isInstanceOf(SecurityException.class);
        assertThat(Files.exists(outsideDir.resolve("nested"))).isFalse();
    }

    @Test
    void warehouseDdlEndpointGeneratesScriptsForAllFourCloudTargets() throws Exception {
        mvc.perform(post("/api/v1/projects")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"wh-ws\",\"dialect\":\"POSTGRESQL\",\"seed\":7,\"defaultRows\":5}"))
                .andExpect(status().isCreated());
        mvc.perform(post("/api/v1/projects/wh-ws/ddls/text?filename=schema.sql")
                        .contentType(MediaType.TEXT_PLAIN)
                        .content("CREATE TABLE sales.fact_orders (id BIGINT PRIMARY KEY, total NUMERIC(12,2) NOT NULL);"))
                .andExpect(status().isOk());

        for (String target : List.of("SNOWFLAKE", "BIGQUERY", "DATABRICKS", "REDSHIFT")) {
            mvc.perform(post("/api/v1/projects/wh-ws/warehouse-ddl")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"target\":\"" + target
                                    + "\",\"stage\":\"@my_stage\",\"uriPrefix\":\"s3://lake/run\",\"iamRole\":\"arn:aws:iam::123:role/sdg\"}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.target").value(target))
                    .andExpect(jsonPath("$.tableCount").value(1))
                    .andExpect(jsonPath("$.fileName").isNotEmpty())
                    .andExpect(jsonPath("$.sqlScript", containsString("fact_orders")));
        }

        mvc.perform(post("/api/v1/projects/wh-ws/warehouse-ddl")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"target\":\"NOT_A_WAREHOUSE\"}"))
                .andExpect(status().isBadRequest());

        mvc.perform(post("/api/v1/projects/wh-ws/warehouse-ddl")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().is(422));

        // Multi-table + subsetTables + dataSourceId + copyIntoForDatabricks branches
        mvc.perform(post("/api/v1/projects/wh-ws/ddls/text?filename=extra.sql")
                        .contentType(MediaType.TEXT_PLAIN)
                        .content("CREATE TABLE sales.dim_region (id INT PRIMARY KEY, code VARCHAR(16));"))
                .andExpect(status().isOk());
        mvc.perform(post("/api/v1/projects/wh-ws/warehouse-ddl")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"target\":\"DATABRICKS\",\"catalog\":\"prod_cat\",\"schema\":\"sales\","
                                + "\"stage\":\"@ext\",\"uriPrefix\":\"s3://lake/v2\",\"dataSourceId\":\"primary\","
                                + "\"subsetTables\":[\"sales.fact_orders\"],\"includeChildTables\":false,"
                                + "\"copyIntoForDatabricks\":true}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.tableCount").value(1));

        mvc.perform(post("/api/v1/projects")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"wh-empty-ws\",\"dialect\":\"POSTGRESQL\",\"seed\":1,\"defaultRows\":5}"))
                .andExpect(status().isCreated());
        mvc.perform(post("/api/v1/projects/wh-empty-ws/warehouse-ddl")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"target\":\"SNOWFLAKE\"}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void joinSketchProfileImportAndMultivariateSw2FidelityRoundTripViaApi() throws Exception {
        mvc.perform(post("/api/v1/projects")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"stats-v11-ws\",\"dialect\":\"POSTGRESQL\",\"seed\":101,\"defaultRows\":120}"))
                .andExpect(status().isCreated());
        mvc.perform(post("/api/v1/projects/stats-v11-ws/ddls/text?filename=schema.sql")
                        .contentType(MediaType.TEXT_PLAIN)
                        .content("""
                                CREATE TABLE metrics (
                                    id BIGINT PRIMARY KEY,
                                    x DOUBLE PRECISION NOT NULL,
                                    y DOUBLE PRECISION NOT NULL
                                );
                                """))
                .andExpect(status().isOk());

        // 1. JoinSketchEstimate round-trip via profile/import -> GET profile
        StatisticalProfile.JoinSketchEstimate sketch = new StatisticalProfile.JoinSketchEstimate(
                "public.parents", List.of("parent_id"), 45L, 50L, 2L, 0.96, 2.0, 4.0, 7.0);
        StatisticalProfile.TableStatProfile tableProfile = new StatisticalProfile.TableStatProfile(
                "public.metrics", 120L, 120L,
                List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), List.of(sketch));
        StatisticalProfile profile = new StatisticalProfile(
                1, "2026-12-27T00:00:00Z", "stats-v11-ws", "POSTGRESQL",
                StatisticalProfile.PrivacySettings.defaults(), List.of(tableProfile), List.of(), List.of());
        ObjectNode importReq = mapper.createObjectNode();
        importReq.set("profile", mapper.readTree(mapper.writeValueAsString(profile)));

        mvc.perform(post("/api/v1/projects/stats-v11-ws/profile/import")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(importReq)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.profile.tables[0].joinSketches[0].parentTable").value("public.parents"))
                .andExpect(jsonPath("$.profile.tables[0].joinSketches[0].matchedChildRowRatio").value(0.96));

        // 2. Correlated LinkedColumns + AssertionConfig.maxSlicedWasserstein -> QualityReport.statisticalFidelity.multivariateFidelity
        ProjectConfig cfg = workspaceService.getConfig("stats-v11-ws");
        TableConfig tc = new TableConfig();
        tc.setRows(150);
        LinkedColumnsConfig lc = new LinkedColumnsConfig();
        lc.setName("xy_corr");
        lc.setColumns(List.of("x", "y"));
        lc.setCorrelations(List.of(new LinkedColumnsConfig.CorrelationPair("x", "y", 0.7)));
        tc.setLinkedColumns(List.of(lc));
        cfg.getTables().put("public.metrics", tc);
        ProjectConfig.AssertionConfig sw2Assertion = new ProjectConfig.AssertionConfig();
        sw2Assertion.setName("sw2_gate");
        sw2Assertion.setTable("public.metrics");
        sw2Assertion.setMaxSlicedWasserstein(0.95);
        cfg.setAssertions(List.of(sw2Assertion));
        cfg.setDefaultRows(150);

        mvc.perform(put("/api/v1/projects/stats-v11-ws/config")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(cfg)))
                .andExpect(status().isOk());

        String startBody = mvc.perform(post("/api/v1/projects/stats-v11-ws/runs")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"formats\":[\"CSV\"]}"))
                .andExpect(status().isAccepted())
                .andReturn().getResponse().getContentAsString();
        String runId = mapper.readTree(startBody).get("runId").asText();

        JsonNode runNode = null;
        for (int i = 0; i < 40; i++) {
            String poll = mvc.perform(get("/api/v1/runs/" + runId))
                    .andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString();
            runNode = mapper.readTree(poll);
            if ("COMPLETED".equals(runNode.get("status").asText())
                    || "FAILED".equals(runNode.get("status").asText())) {
                break;
            }
            Thread.sleep(50);
        }
        assertThat(runNode).isNotNull();
        assertThat(runNode.get("status").asText()).isEqualTo("COMPLETED");
        JsonNode mv = runNode.path("qualityReport").path("statisticalFidelity").path("multivariateFidelity");
        assertThat(mv.isArray()).isTrue();
        assertThat(mv).isNotEmpty();
        assertThat(mv.get(0).get("status").asText()).isEqualTo("PASS");
        assertThat(mv.get(0).get("sw2Distance").asDouble()).isGreaterThanOrEqualTo(0.0);
    }
}
