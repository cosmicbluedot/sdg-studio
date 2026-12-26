package dev.sdg.server.api;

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

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
class PackAndChaosApiIntegrationTest {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    @TempDir
    static Path tempRoot;

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) {
        registry.add("sdg.storage-mode", () -> "filesystem");
        registry.add("sdg.auth.mode", () -> "none");
        registry.add("sdg.rate-limit.requests-per-minute", () -> "5000");
        registry.add("sdg.workspaces-dir", () -> tempRoot.resolve("workspaces").toString());
        registry.add("sdg.output-dir", () -> tempRoot.resolve("output").toString());
        registry.add("sdg.runs-dir", () -> tempRoot.resolve("runs").toString());
        registry.add("sdg.drivers-dir", () -> tempRoot.resolve("drivers").toString());
        registry.add("sdg.examples-dir", () -> Path.of("../examples").toAbsolutePath().normalize().toString());
    }

    @Autowired
    MockMvc mvc;

    @Test
    void listsFiveBuiltInPacksAndAppliesPackToProject() throws Exception {
        mvc.perform(get("/api/v1/packs"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.packs.length()").value(5))
                .andExpect(jsonPath("$.packs[0].id").value("BANKING_LEDGER"))
                .andExpect(jsonPath("$.packs[0].ruleCount").isNumber());

        mvc.perform(post("/api/v1/projects")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"pack-api-proj\",\"dialect\":\"POSTGRESQL\",\"seed\":2026,\"defaultRows\":20}"))
                .andExpect(status().isCreated());

        mvc.perform(post("/api/v1/projects/pack-api-proj/ddls/text")
                        .param("filename", "schema.sql")
                        .contentType(MediaType.TEXT_PLAIN)
                        .content("""
                                CREATE TABLE subscribers (
                                    id INT PRIMARY KEY,
                                    country VARCHAR(4) NOT NULL,
                                    currency VARCHAR(4) NOT NULL,
                                    msisdn VARCHAR(32),
                                    postal_code VARCHAR(16),
                                    timezone VARCHAR(48),
                                    activated_at DATE NOT NULL,
                                    terminated_at DATE
                                );
                                CREATE TABLE cdr_records (
                                    id INT PRIMARY KEY,
                                    subscriber_id INT NOT NULL REFERENCES subscribers(id),
                                    event_date DATE NOT NULL,
                                    data_mb DECIMAL(12, 2) NOT NULL,
                                    overage_charge DECIMAL(12, 2) NOT NULL,
                                    latency_ms DOUBLE PRECISION NOT NULL
                                );
                                """))
                .andExpect(status().isOk());

        // Dry-run apply (save=false)
        mvc.perform(post("/api/v1/projects/pack-api-proj/packs/apply")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"packId\":\"telco-cdr\",\"save\":false}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.packId").value("TELCO_CDR"))
                .andExpect(jsonPath("$.saved").value(false))
                .andExpect(jsonPath("$.tablesUpdated").value(2))
                .andExpect(jsonPath("$.rulesAdded").isNumber())
                .andExpect(jsonPath("$.issues").isEmpty());

        // Saved apply (save=true default)
        mvc.perform(post("/api/v1/projects/pack-api-proj/packs/apply")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"packId\":\"TELCO_CDR\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.saved").value(true))
                .andExpect(jsonPath("$.version").isNumber())
                .andExpect(jsonPath("$.config.holidayCalendar.presets[0]").value("US_FEDERAL"));

        // Unknown pack rejected with 400
        mvc.perform(post("/api/v1/projects/pack-api-proj/packs/apply")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"packId\":\"NON_EXISTENT\"}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void runWithChaosConfigExposesChaosManifestAndBlocksUnsafeJdbcChaos() throws Exception {
        // maxInjections < 1 rejected synchronously with 400 Bad Request (aligned with ProjectConfigRuleValidator)
        mvc.perform(post("/api/v1/projects/enterprise-invariants/runs")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "formats": ["SQL"],
                                  "chaosConfig": {
                                    "enabled": true,
                                    "rate": 0.2,
                                    "maxInjections": 0
                                  }
                                }
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value(org.hamcrest.Matchers.containsString("chaosConfig.maxInjections must be >= 1")));

        // Unsafe JDBC chaos rejected with 400 Bad Request by JdbcChaosGuard
        mvc.perform(post("/api/v1/projects/enterprise-invariants/runs")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "formats": ["JDBC"],
                                  "jdbcUrl": "jdbc:h2:mem:chaos_guard_api",
                                  "chaosConfig": {
                                    "enabled": true,
                                    "rate": 0.2,
                                    "modes": ["BAD_DATE_FORMAT"],
                                    "allowConstraintViolations": false
                                  }
                                }
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value(org.hamcrest.Matchers.containsString("allowConstraintViolations")));

        // File export (SQL + PARQUET native logical) with BAD_DATE_FORMAT chaos succeeds and populates chaosManifest
        MvcResult accepted = mvc.perform(post("/api/v1/projects/enterprise-invariants/runs")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "formats": ["SQL", "PARQUET"],
                                  "parquetLogicalTypes": true,
                                  "subsetTables": ["public.service_plans"],
                                  "includeChildTables": false,
                                  "chaosConfig": {
                                    "enabled": true,
                                    "rate": 0.5,
                                    "modes": ["BAD_DATE_FORMAT"]
                                  }
                                }
                                """))
                .andExpect(status().isAccepted())
                .andReturn();

        String runId = MAPPER.readTree(accepted.getResponse().getContentAsString()).get("runId").asString();
        JsonNode runNode = awaitTerminalRun(runId);
        assertThat(runNode.get("status").asString()).isEqualTo("COMPLETED");
        assertThat(runNode.path("chaosManifest").path("enabled").asBoolean()).isTrue();
        assertThat(runNode.path("chaosManifest").path("totalInjections").asLong()).isGreaterThan(0L);
        assertThat(runNode.path("chaosManifest").path("countsByMode").path("BAD_DATE_FORMAT").asLong())
                .isGreaterThan(0L);
        assertThat(runNode.path("qualityReport").path("chaosManifest").path("totalInjections").asLong())
                .isEqualTo(runNode.path("chaosManifest").path("totalInjections").asLong());
    }

    private JsonNode awaitTerminalRun(String runId) throws Exception {
        long deadline = System.currentTimeMillis() + 15_000L;
        while (System.currentTimeMillis() < deadline) {
            MvcResult res = mvc.perform(get("/api/v1/runs/" + runId))
                    .andExpect(status().isOk())
                    .andReturn();
            JsonNode node = MAPPER.readTree(res.getResponse().getContentAsString());
            String st = node.get("status").asString();
            if (!"PENDING".equals(st) && !"RUNNING".equals(st) && !"CANCELLING".equals(st)) {
                return node;
            }
            Thread.sleep(40L);
        }
        throw new AssertionError("Run did not finish within timeout: " + runId);
    }
}
