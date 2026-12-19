package dev.sdg.server;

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

import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
class StatsControllerIntegrationTest {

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

    private final JsonMapper mapper = JsonMapper.builder().build();

    @Test
    void previewsCurvesScattersAndRepairsMatrices() throws Exception {
        mvc.perform(post("/api/stats/preview-curve")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "logicalType": "DECIMAL",
                                  "min": 0,
                                  "max": 10000,
                                  "buckets": 24,
                                  "sampleCount": 5,
                                  "rule": { "type": "RANGE", "distribution": "LOG_NORMAL", "median": 500, "p90": 2500, "zeroRate": 0.2 }
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.distribution").value("LOG_NORMAL"))
                .andExpect(jsonPath("$.temporal").value(false))
                .andExpect(jsonPath("$.points.length()").value(24))
                .andExpect(jsonPath("$.samples.length()").value(5))
                .andExpect(jsonPath("$.summary.zeroRate").value(0.2));

        mvc.perform(post("/api/stats/preview-curve")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "logicalType": "DATE",
                                  "buckets": 12,
                                  "sampleCount": 4,
                                  "rule": {
                                    "type": "RANGE",
                                    "startDate": "2025-01-01",
                                    "endDate": "2025-12-31",
                                    "distribution": "SEASONAL",
                                    "seasonalPattern": { "preset": "Q4_RETAIL" }
                                  }
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.distribution").value("SEASONAL"))
                .andExpect(jsonPath("$.temporal").value(true))
                .andExpect(jsonPath("$.points.length()").value(12));

        // Dynamic parent/FK SpEL date bounds (e.g. #fk['plan_id']['eff_date']) should return illustrative preview cleanly
        mvc.perform(post("/api/stats/preview-curve")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "logicalType": "DATE",
                                  "buckets": 28,
                                  "sampleCount": 5,
                                  "rule": {
                                    "type": "RANGE",
                                    "startDate": "#fk['plan_id']['eff_date']",
                                    "endDate": "#fk['plan_id']['exp_date']"
                                  }
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.distribution").value("UNIFORM"))
                .andExpect(jsonPath("$.temporal").value(true))
                .andExpect(jsonPath("$.points.length()").value(28))
                .andExpect(jsonPath("$.samples.length()").value(5));

        String scatterBody = mvc.perform(post("/api/stats/preview-scatter")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "minX": 300, "maxX": 850,
                                  "minY": 3, "maxY": 24,
                                  "r": -0.80,
                                  "count": 150,
                                  "seed": 42
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.points.length()").value(150))
                .andReturn().getResponse().getContentAsString();
        assertThat(mapper.readTree(scatterBody).get("observedR").asDouble()).isLessThan(-0.55);

        mvc.perform(post("/api/stats/repair-matrix")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "variables": ["a", "b", "c"],
                                  "correlations": [
                                    { "columnA": "a", "columnB": "b", "r": 0.95 },
                                    { "columnA": "b", "columnB": "c", "r": 0.95 },
                                    { "columnA": "a", "columnB": "c", "r": -0.95 }
                                  ]
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.wasModified").value(true))
                .andExpect(jsonPath("$.correlations.length()").value(3));
    }

    @Test
    void validatesDraftAndAppliesQuickFixWithoutMutatingSavedProject() throws Exception {
        mvc.perform(post("/api/v1/projects")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"stats-fix-ws\",\"dialect\":\"POSTGRESQL\",\"seed\":7,\"defaultRows\":20}"))
                .andExpect(status().isCreated());

        mvc.perform(post("/api/v1/projects/stats-fix-ws/ddls/text")
                        .contentType(MediaType.TEXT_PLAIN)
                        .content("CREATE TABLE acct (id BIGINT PRIMARY KEY, score INT NOT NULL CHECK (score BETWEEN 300 AND 850));"))
                .andExpect(status().isOk());

        ObjectNode draft = mapper.createObjectNode();
        draft.put("name", "stats-fix-ws");
        draft.put("dialect", "POSTGRESQL");
        draft.put("seed", 7);
        draft.put("defaultRows", 20);
        ObjectNode tables = draft.putObject("tables");
        ObjectNode acct = tables.putObject("acct");
        ObjectNode cols = acct.putObject("columns");
        ObjectNode score = cols.putObject("score");
        score.put("type", "RANGE");
        score.put("min", 900);
        score.put("max", 1000);
        score.put("nullRate", 0.25);

        String valResp = mvc.perform(post("/api/v1/projects/stats-fix-ws/validate")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(draft)))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        JsonNode issues = mapper.readTree(valResp);
        assertThat(issues.size()).isGreaterThanOrEqualTo(2);

        JsonNode nullFix = null;
        for (JsonNode iss : issues) {
            if ("NULL_RATE_ON_NOT_NULL".equals(iss.get("code").asText())) {
                nullFix = iss.get("quickFix");
            }
        }
        assertThat(nullFix).isNotNull();

        ObjectNode fixReq = mapper.createObjectNode();
        fixReq.set("config", draft);
        fixReq.set("quickFix", nullFix);

        String fixedResp = mvc.perform(post("/api/v1/projects/stats-fix-ws/validate/apply-fix")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(fixReq)))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        JsonNode fixedNode = mapper.readTree(fixedResp);
        assertThat(fixedNode.at("/config/tables/acct/columns/score/nullRate").asDouble()).isEqualTo(0.0);
        assertThat(fixedNode.get("issues").toString()).doesNotContain("NULL_RATE_ON_NOT_NULL");

        // Verify saved project on disk was NOT mutated by draft quick-fix
        String savedBody = mvc.perform(get("/api/v1/projects/stats-fix-ws/config"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(savedBody).doesNotContain("\"nullRate\"");
    }

    @Test
    void fitsPastedSamplesAndSupportsStudentTScatterPreview() throws Exception {
        // Left-skewed Beta(6, 1.2) sample
        var rng = new java.util.SplittableRandom(55L);
        var beta = new dev.sdg.core.stats.BetaDistribution(0.0, 100.0, 6.0, 1.2, 0.0);
        StringBuilder betaArr = new StringBuilder("[");
        for (int i = 0; i < 600; i++) {
            if (i > 0) betaArr.append(',');
            betaArr.append(String.format(java.util.Locale.ROOT, "%.2f", beta.sample(rng)));
        }
        betaArr.append(']');
        mvc.perform(post("/api/stats/fit-samples")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"samples\":" + betaArr + ",\"discrete\":false}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.recommendedDistribution").value("BETA"))
                .andExpect(jsonPath("$.suggestedRule.distribution").value("BETA"))
                .andExpect(jsonPath("$.fitScorePct").isNumber());

        // Discrete Poisson(3.0) sample
        var pois = new dev.sdg.core.stats.PoissonDistribution(0, 20, 3.0, 0.0);
        StringBuilder poisArr = new StringBuilder("[");
        for (int i = 0; i < 600; i++) {
            if (i > 0) poisArr.append(',');
            poisArr.append((int) pois.sample(rng));
        }
        poisArr.append(']');
        mvc.perform(post("/api/stats/fit-samples")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"samples\":" + poisArr + ",\"discrete\":true}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.recommendedDistribution").value("POISSON"))
                .andExpect(jsonPath("$.suggestedRule.distribution").value("POISSON"));

        // Student-t scatter preview with tailDegreesOfFreedom = 3.0
        mvc.perform(post("/api/stats/preview-scatter")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "minX": 0, "maxX": 100,
                                  "minY": 0, "maxY": 100,
                                  "r": 0.70,
                                  "tailDegreesOfFreedom": 3.0,
                                  "count": 120,
                                  "seed": 99
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.points.length()").value(120));

        // Time-series drift sparkline preview
        String driftBody = mvc.perform(post("/api/stats/preview-drift")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "min": 0, "max": 5000,
                                  "start": 1000,
                                  "autocorrelation": 0.90,
                                  "driftPerStep": 50,
                                  "shockStdDev": 100,
                                  "paths": 3,
                                  "steps": 24,
                                  "seed": 42
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.paths.length()").value(3))
                .andExpect(jsonPath("$.paths[0].length()").value(24))
                .andReturn().getResponse().getContentAsString();
        for (JsonNode path : mapper.readTree(driftBody).get("paths")) {
            for (JsonNode v : path) {
                assertThat(v.asDouble()).isBetween(0.0, 5000.0);
            }
        }
    }
}
