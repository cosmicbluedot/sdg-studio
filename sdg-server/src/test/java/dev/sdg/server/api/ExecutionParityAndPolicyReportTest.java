package dev.sdg.server.api;

import dev.sdg.server.security.DevPersonaFilter;
import dev.sdg.server.security.ProjectRole;
import dev.sdg.server.security.SecurityRepository;
import org.apache.parquet.ParquetReadOptions;
import org.apache.parquet.conf.PlainParquetConfiguration;
import org.apache.parquet.hadoop.ParquetFileReader;
import org.apache.parquet.hadoop.metadata.CompressionCodecName;
import org.apache.parquet.hadoop.metadata.ParquetMetadata;
import org.apache.parquet.io.LocalInputFile;
import org.apache.parquet.schema.LogicalTypeAnnotation;
import org.apache.parquet.schema.MessageType;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.DriverManager;
import java.sql.DriverPropertyInfo;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;
import java.util.Properties;
import java.util.UUID;
import java.util.logging.Logger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasItem;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Integration tests covering OpenAPI v1 execution parity options
 * ({@code workers}, {@code parquetCompression}, {@code parquetLogicalTypes}, {@code noManifest})
 * and {@code POST /api/v1/projects/{project}/copy-mask/policy-report} (RBAC, unmasked blockers,
 * exemptions, FK-drift detection, and table scoping).
 */
@SpringBootTest
@AutoConfigureMockMvc
class ExecutionParityAndPolicyReportTest {

    private static final String ADMIN = "admin@sdg.local";
    private static final String VIEWER = "auditor@sdg.local";
    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private static final String SCHEMA_DDL = """
            CREATE TABLE customers (
                id INT PRIMARY KEY,
                email VARCHAR(120) NOT NULL,
                ssn VARCHAR(20) NOT NULL,
                signup_date DATE NOT NULL
            );
            CREATE TABLE orders (
                order_id INT PRIMARY KEY,
                customer_id INT NOT NULL,
                amount DECIMAL(10, 2) NOT NULL,
                CONSTRAINT fk_orders_customer FOREIGN KEY (customer_id) REFERENCES customers (id)
            );
            """;

    @TempDir
    static Path tempRoot;

    private static H2ParityBridgeDriver bridgeDriver;

    @BeforeAll
    static void registerBridgeDriver() throws Exception {
        Driver h2Driver = DriverManager.getDriver("jdbc:h2:mem:probe");
        bridgeDriver = new H2ParityBridgeDriver(h2Driver);
        DriverManager.registerDriver(bridgeDriver);
    }

    @AfterAll
    static void deregisterBridgeDriver() throws Exception {
        if (bridgeDriver != null) {
            DriverManager.deregisterDriver(bridgeDriver);
        }
    }

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) {
        registry.add("sdg.storage-mode", () -> "filesystem");
        registry.add("sdg.auth.mode", () -> "dev");
        registry.add("sdg.allow-private-jdbc-hosts", () -> "true");
        registry.add("sdg.rate-limit.requests-per-minute", () -> "5000");
        registry.add("sdg.workspaces-dir", () -> tempRoot.resolve("workspaces").toString());
        registry.add("sdg.output-dir", () -> tempRoot.resolve("output").toString());
        registry.add("sdg.runs-dir", () -> tempRoot.resolve("runs").toString());
        registry.add("sdg.drivers-dir", () -> tempRoot.resolve("drivers").toString());
        registry.add("sdg.examples-dir", () -> tempRoot.resolve("examples").toString());
    }

    @Autowired
    MockMvc mvc;

    @Autowired
    SecurityRepository securityRepo;

    @Test
    void supportsParquetCompressionLogicalTypesWorkersAndRejectsInvalidOptions() throws Exception {
        String project = "parity-parquet-" + shortId();
        createProjectWithDdl(project);

        // 1. Invalid parquetCompression rejected with 400 ProblemDetail
        mvc.perform(post("/api/v1/projects/" + project + "/runs")
                        .header(DevPersonaFilter.HEADER_NAME, ADMIN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "formats": ["PARQUET"],
                                  "parquetCompression": "BROTLI"
                                }
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail", containsString("Unsupported parquetCompression")));

        // 2. Negative workers rejected with 400 ProblemDetail
        mvc.perform(post("/api/v1/projects/" + project + "/runs")
                        .header(DevPersonaFilter.HEADER_NAME, ADMIN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "formats": ["PARQUET"],
                                  "workers": -2
                                }
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail", containsString("workers")));

        // 3. Valid case-insensitive snappy + parquetLogicalTypes=true + workers=2
        String runId = startAndAwaitRun(project, """
                {
                  "formats": ["PARQUET"],
                  "seedOverride": 77,
                  "workers": 2,
                  "parquetCompression": "snappy",
                  "parquetLogicalTypes": true
                }
                """);

        Path parquetDir = tempRoot.resolve("output").resolve(project).resolve(runId).resolve("parquet");
        Path customersParquet = parquetDir.resolve("customers.parquet");
        Path ordersParquet = parquetDir.resolve("orders.parquet");
        assertThat(customersParquet).exists();
        assertThat(ordersParquet).exists();

        ParquetReadOptions readOpts = ParquetReadOptions.builder(new PlainParquetConfiguration()).build();
        try (ParquetFileReader reader = ParquetFileReader.open(new LocalInputFile(ordersParquet), readOpts)) {
            ParquetMetadata footer = reader.getFooter();
            CompressionCodecName codec = footer.getBlocks().getFirst().getColumns().getFirst().getCodec();
            assertThat(codec).isEqualTo(CompressionCodecName.SNAPPY);

            MessageType parquetSchema = footer.getFileMetaData().getSchema();
            assertThat(parquetSchema.getType("amount").getLogicalTypeAnnotation())
                    .isInstanceOf(LogicalTypeAnnotation.DecimalLogicalTypeAnnotation.class);
        }
        try (ParquetFileReader reader = ParquetFileReader.open(new LocalInputFile(customersParquet), readOpts)) {
            MessageType parquetSchema = reader.getFooter().getFileMetaData().getSchema();
            assertThat(parquetSchema.getType("signup_date").getLogicalTypeAnnotation())
                    .isEqualTo(LogicalTypeAnnotation.dateType());
        }

        // 4. Verify saved workspace config was NOT mutated by per-run workers override
        String savedCfgJson = mvc.perform(get("/api/v1/projects/" + project + "/config")
                        .header(DevPersonaFilter.HEADER_NAME, ADMIN))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        JsonNode savedCfg = MAPPER.readTree(savedCfgJson);
        assertThat(savedCfg.path("workers").isMissingNode() || savedCfg.path("workers").isNull()).isTrue();

        // 5. Default parquetLogicalTypes=false + workers=0 (auto) uses legacy string encoding & UNCOMPRESSED
        String legacyRunId = startAndAwaitRun(project, """
                {
                  "formats": ["PARQUET"],
                  "workers": 0,
                  "parquetLogicalTypes": false
                }
                """);
        Path legacyOrders = tempRoot.resolve("output").resolve(project).resolve(legacyRunId)
                .resolve("parquet").resolve("orders.parquet");
        try (ParquetFileReader reader = ParquetFileReader.open(new LocalInputFile(legacyOrders), readOpts)) {
            ParquetMetadata footer = reader.getFooter();
            assertThat(footer.getBlocks().getFirst().getColumns().getFirst().getCodec())
                    .isEqualTo(CompressionCodecName.UNCOMPRESSED);
            assertThat(footer.getFileMetaData().getSchema().getType("amount").getLogicalTypeAnnotation())
                    .isEqualTo(LogicalTypeAnnotation.stringType());
        }
    }

    @Test
    void honorsNoManifestFlagOnJdbcGenerationRuns() throws Exception {
        String project = "parity-jdbc-" + shortId();
        createProjectWithDdl(project);

        String h2Url = H2ParityBridgeDriver.PREFIX + shortId();
        try (Connection conn = DriverManager.getConnection(h2Url, "sa", "");
             Statement st = conn.createStatement()) {
            st.execute(SCHEMA_DDL);
        }

        // Run with noManifest=true -> skips rollback manifest
        String noManifestRunId = startAndAwaitRun(project, """
                {
                  "formats": ["JDBC"],
                  "jdbcUrl": "%s",
                  "username": "sa",
                  "password": "",
                  "loadMode": "CLEAN_AND_LOAD",
                  "noManifest": true
                }
                """.formatted(h2Url));

        mvc.perform(get("/api/v1/runs/" + noManifestRunId)
                        .header(DevPersonaFilter.HEADER_NAME, ADMIN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("COMPLETED"))
                .andExpect(jsonPath("$.hasManifest").value(false))
                .andExpect(jsonPath("$.manifestDataSources.length()").value(0));

        // Run with default noManifest=false -> records rollback manifest
        String withManifestRunId = startAndAwaitRun(project, """
                {
                  "formats": ["JDBC"],
                  "jdbcUrl": "%s",
                  "username": "sa",
                  "password": "",
                  "loadMode": "CLEAN_AND_LOAD",
                  "noManifest": false
                }
                """.formatted(h2Url));

        mvc.perform(get("/api/v1/runs/" + withManifestRunId)
                        .header(DevPersonaFilter.HEADER_NAME, ADMIN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("COMPLETED"))
                .andExpect(jsonPath("$.hasManifest").value(true))
                .andExpect(jsonPath("$.manifestDataSources", hasItem("default")));
    }

    @Test
    void evaluatesCopyMaskPolicyReportWithRbacBlockersExemptionsAndFkDrift() throws Exception {
        String project = "policy-rep-" + shortId();
        createProjectWithDdl(project);

        // 1. RBAC: Unassigned VIEWER is denied (403); once granted VIEWER (PROJECT_READ) gets 200 OK
        mvc.perform(post("/api/v1/projects/" + project + "/copy-mask/policy-report")
                        .header(DevPersonaFilter.HEADER_NAME, VIEWER))
                .andExpect(status().isForbidden());

        securityRepo.upsertMembership(
                project, SecurityRepository.PrincipalType.USER, VIEWER, ProjectRole.VIEWER, ADMIN);

        // 2. Omitted body defaults to saved MaskingConfig (empty) -> EMAIL & SSN reported as unmasked blockers
        mvc.perform(post("/api/v1/projects/" + project + "/copy-mask/policy-report")
                        .header(DevPersonaFilter.HEADER_NAME, VIEWER))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalTablesEvaluated").value(2))
                .andExpect(jsonPath("$.detectedPiiColumns").value(2))
                .andExpect(jsonPath("$.maskedColumns").value(0))
                .andExpect(jsonPath("$.exemptedColumns").value(0))
                .andExpect(jsonPath("$.unmaskedBlockers").value(2))
                .andExpect(jsonPath("$.fkDriftWarnings").value(0))
                .andExpect(jsonPath("$.passed").value(false))
                .andExpect(jsonPath("$.passedStrict").value(false))
                .andExpect(jsonPath("$.findings[*].status", hasItem("UNMASKED_BLOCKER")));

        // 3. Supply masksByTable (EMAIL) + exemptions (SSN) -> passes strictly
        mvc.perform(post("/api/v1/projects/" + project + "/copy-mask/policy-report")
                        .header(DevPersonaFilter.HEADER_NAME, VIEWER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "masksByTable": {
                                    "customers": { "email": "EMAIL" }
                                  },
                                  "exemptions": {
                                    "customers": { "ssn": "DPO-2026-42: Synthetic test values" }
                                  }
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.maskedColumns").value(1))
                .andExpect(jsonPath("$.exemptedColumns").value(1))
                .andExpect(jsonPath("$.unmaskedBlockers").value(0))
                .andExpect(jsonPath("$.fkDriftWarnings").value(0))
                .andExpect(jsonPath("$.passed").value(true))
                .andExpect(jsonPath("$.passedStrict").value(true))
                .andExpect(jsonPath("$.findings[*].status", hasItem("MASKED_SYNTHETIC")))
                .andExpect(jsonPath("$.findings[*].status", hasItem("EXEMPTED")));

        // 4. FK-drift detection: mask parent PK customers.id without masking child FK orders.customer_id
        mvc.perform(post("/api/v1/projects/" + project + "/copy-mask/policy-report")
                        .header(DevPersonaFilter.HEADER_NAME, VIEWER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "masksByTable": {
                                    "customers": {
                                      "id": "FPE_INTEGER",
                                      "email": "EMAIL",
                                      "ssn": "FPE_SSN"
                                    }
                                  }
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.unmaskedBlockers").value(0))
                .andExpect(jsonPath("$.fkDriftWarnings").value(1))
                .andExpect(jsonPath("$.passed").value(true))
                .andExpect(jsonPath("$.passedStrict").value(false))
                .andExpect(jsonPath("$.findings[?(@.fkCoherenceDrift == true)].column", hasItem("customer_id")))
                .andExpect(jsonPath("$.findings[?(@.fkCoherenceDrift == true)].status", hasItem("FK_DRIFT_WARNING")));

        // 5. includedTables scoping restricts evaluation to orders only (no PII columns)
        mvc.perform(post("/api/v1/projects/" + project + "/copy-mask/policy-report")
                        .header(DevPersonaFilter.HEADER_NAME, VIEWER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "includedTables": ["orders"]
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalTablesEvaluated").value(1))
                .andExpect(jsonPath("$.detectedPiiColumns").value(0))
                .andExpect(jsonPath("$.passed").value(true));
    }

    private void createProjectWithDdl(String project) throws Exception {
        mvc.perform(post("/api/v1/projects")
                        .header(DevPersonaFilter.HEADER_NAME, ADMIN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"" + project + "\",\"dialect\":\"GENERIC\",\"seed\":42,\"defaultRows\":5}"))
                .andExpect(status().isCreated());
        mvc.perform(post("/api/v1/projects/" + project + "/ddls/text")
                        .header(DevPersonaFilter.HEADER_NAME, ADMIN)
                        .param("filename", "schema.sql")
                        .contentType(MediaType.TEXT_PLAIN)
                        .content(SCHEMA_DDL))
                .andExpect(status().isOk());
    }

    private String startAndAwaitRun(String project, String bodyJson) throws Exception {
        MvcResult startRes = mvc.perform(post("/api/v1/projects/" + project + "/runs")
                        .header(DevPersonaFilter.HEADER_NAME, ADMIN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(bodyJson))
                .andExpect(status().isAccepted())
                .andReturn();
        String runId = MAPPER.readTree(startRes.getResponse().getContentAsString()).get("runId").asString();
        long deadline = System.currentTimeMillis() + 15_000L;
        while (System.currentTimeMillis() < deadline) {
            MvcResult poll = mvc.perform(get("/api/v1/runs/" + runId)
                            .header(DevPersonaFilter.HEADER_NAME, ADMIN))
                    .andExpect(status().isOk())
                    .andReturn();
            JsonNode node = MAPPER.readTree(poll.getResponse().getContentAsString());
            String st = node.get("status").asString();
            if ("COMPLETED".equals(st)) {
                return runId;
            }
            if ("FAILED".equals(st) || "CANCELLED".equals(st)) {
                throw new AssertionError("Run " + runId + " ended in " + st + ": " + node.path("error").asString());
            }
            Thread.sleep(40L);
        }
        throw new AssertionError("Timed out waiting for run " + runId + " to complete");
    }

    @Test
    void streamsBoundedArtifactPreviewAndServesProperContentTypes() throws Exception {
        String project = "artifact-preview-" + shortId();
        createProjectWithDdl(project);

        String runId = startAndAwaitRun(project, """
                { "formats": ["SQL"], "seedOverride": 7 }
                """);
        MvcResult runRes = mvc.perform(get("/api/v1/runs/" + runId)
                        .header(DevPersonaFilter.HEADER_NAME, ADMIN))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode completed = MAPPER.readTree(runRes.getResponse().getContentAsString());

        String sqlPath = null;
        for (JsonNode f : completed.path("exportedFiles")) {
            if (f.asString().endsWith(".sql")) {
                sqlPath = f.asString();
                break;
            }
        }
        assertThat(sqlPath).isNotNull();

        // 1. Bounded preview reads strictly maxBytes bytes with inline disposition and truncation headers
        MvcResult preview = mvc.perform(get("/api/v1/runs/{runId}/files/" + sqlPath, runId)
                        .param("maxBytes", "128")
                        .header(DevPersonaFilter.HEADER_NAME, ADMIN))
                .andExpect(status().isOk())
                .andReturn();
        assertThat(preview.getResponse().getContentType()).contains("text/plain");
        assertThat(preview.getResponse().getHeader("Content-Disposition")).startsWith("inline;");
        assertThat(preview.getResponse().getHeader("X-SDG-Truncated")).isEqualTo("true");
        assertThat(preview.getResponse().getContentAsByteArray().length).isLessThanOrEqualTo(128);
        assertThat(Long.parseLong(preview.getResponse().getHeader("X-SDG-Total-Bytes"))).isGreaterThan(128L);

        // 2. Full download serves text/plain;charset=UTF-8 (not application/octet-stream) with attachment disposition
        MvcResult full = mvc.perform(get("/api/v1/runs/{runId}/files/" + sqlPath, runId)
                        .header(DevPersonaFilter.HEADER_NAME, ADMIN))
                .andExpect(status().isOk())
                .andReturn();
        assertThat(full.getResponse().getContentType()).contains("text/plain");
        assertThat(full.getResponse().getHeader("Content-Disposition")).startsWith("attachment;");
        assertThat(full.getResponse().getContentAsByteArray().length).isGreaterThan(128);
    }

    private static String shortId() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    private static final class H2ParityBridgeDriver implements Driver {
        static final String PREFIX = "jdbc:db2://127.0.0.1:50000/h2parity_";
        private final Driver h2Driver;

        H2ParityBridgeDriver(Driver h2Driver) {
            this.h2Driver = h2Driver;
        }

        @Override
        public Connection connect(String url, Properties info) throws SQLException {
            if (!acceptsURL(url)) return null;
            String dbName = url.substring("jdbc:db2://127.0.0.1:50000/".length());
            return h2Driver.connect("jdbc:h2:mem:" + dbName + ";DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", info);
        }

        @Override
        public boolean acceptsURL(String url) {
            return url != null && url.startsWith(PREFIX);
        }

        @Override
        public DriverPropertyInfo[] getPropertyInfo(String url, Properties info) {
            return new DriverPropertyInfo[0];
        }

        @Override
        public int getMajorVersion() { return 1; }

        @Override
        public int getMinorVersion() { return 0; }

        @Override
        public boolean jdbcCompliant() { return false; }

        @Override
        public Logger getParentLogger() throws SQLFeatureNotSupportedException {
            throw new SQLFeatureNotSupportedException();
        }
    }
}
