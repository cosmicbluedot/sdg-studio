package dev.sdg.server;

import dev.sdg.server.security.DevPersonaFilter;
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
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
class ComplianceAttestationIntegrationTest {

    @TempDir
    static Path tempRoot;

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("sdg.storage-mode", () -> "filesystem");
        r.add("sdg.auth.mode", () -> "dev");
        r.add("sdg.workspaces-dir", () -> tempRoot.resolve("ws").toString());
        r.add("sdg.runs-dir", () -> tempRoot.resolve("runs").toString());
        r.add("sdg.output-dir", () -> tempRoot.resolve("out").toString());
        r.add("sdg.drivers-dir", () -> tempRoot.resolve("drivers").toString());
        r.add("sdg.examples-dir", () -> tempRoot.resolve("examples").toString());
    }

    @Autowired
    MockMvc mvc;

    private final JsonMapper mapper = JsonMapper.builder().build();

    @Test
    void producesHashedJsonMarkdownAndHtmlAttestationsForRunAndProfile() throws Exception {
        mvc.perform(post("/api/v1/projects")
                        .header(DevPersonaFilter.HEADER_NAME, "admin")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"att-demo\",\"dialect\":\"POSTGRESQL\",\"defaultRows\":3}"))
                .andExpect(status().isCreated());

        mvc.perform(post("/api/v1/projects/att-demo/ddls/text?filename=s.sql")
                        .header(DevPersonaFilter.HEADER_NAME, "admin")
                        .contentType(MediaType.TEXT_PLAIN)
                        .content("CREATE TABLE users (id INT PRIMARY KEY, email VARCHAR(80));"))
                .andExpect(status().isOk());

        MvcResult start = mvc.perform(post("/api/v1/projects/att-demo/runs")
                        .header(DevPersonaFilter.HEADER_NAME, "admin")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"formats\":[\"SQL\"]}"))
                .andExpect(status().isAccepted())
                .andReturn();
        String runId = mapper.readTree(start.getResponse().getContentAsString()).get("runId").asText();

        long deadline = System.currentTimeMillis() + 10_000L;
        while (System.currentTimeMillis() < deadline) {
            String st = mapper.readTree(mvc.perform(get("/api/v1/runs/" + runId)
                            .header(DevPersonaFilter.HEADER_NAME, "admin"))
                    .andReturn().getResponse().getContentAsString()).get("status").asText();
            if ("COMPLETED".equals(st)) break;
            Thread.sleep(50);
        }

        MvcResult jsonRes = mvc.perform(get("/api/v1/runs/" + runId + "/attestation?format=json")
                        .header(DevPersonaFilter.HEADER_NAME, "admin"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.kind").value("RUN_EXECUTION"))
                .andExpect(jsonPath("$.piiLeakChecksFailed").value(0))
                .andExpect(jsonPath("$.integrity.canonicalSha256").isNotEmpty())
                .andReturn();
        JsonNode cert = mapper.readTree(jsonRes.getResponse().getContentAsString());
        assertThat(cert.get("integrity").get("canonicalSha256").asText()).hasSize(64);

        mvc.perform(get("/api/v1/runs/" + runId + "/attestation?format=markdown")
                        .header(DevPersonaFilter.HEADER_NAME, "admin"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("# SDG Studio PII Compliance Attestation")))
                .andExpect(content().string(containsString(runId)));

        mvc.perform(get("/api/v1/runs/" + runId + "/attestation?format=html")
                        .header(DevPersonaFilter.HEADER_NAME, "admin"))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_HTML))
                .andExpect(content().string(containsString("PII Compliance Attestation Certificate")));

        mvc.perform(post("/api/v1/projects/att-demo/profile/attestation?format=json")
                        .header(DevPersonaFilter.HEADER_NAME, "admin")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "schemaVersion": 1,
                                  "sourceKind": "CSV",
                                  "dialect": "POSTGRESQL",
                                  "privacy": {
                                    "differentialPrivacyEnabled": true,
                                    "epsilon": 1.5,
                                    "kAnonymityThreshold": 10,
                                    "maxEnumCardinality": 25,
                                    "maxSampleRowsPerTable": 5000,
                                    "suppressPiiHistograms": true,
                                    "seed": 42
                                  },
                                  "tables": [],
                                  "piiFindings": []
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.kind").value("ZERO_PII_PROFILE"))
                .andExpect(jsonPath("$.rawRowsRetained").value(0))
                .andExpect(jsonPath("$.privacy.epsilon").value(1.5))
                .andExpect(jsonPath("$.integrity.canonicalSha256").isNotEmpty());
    }
}
