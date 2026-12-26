package dev.sdg.server;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
class ProfilerControllerIntegrationTest {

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
    void profilesCsvImportsProfileScansPiiAndHealsDriftWithoutMutatingSavedWorkspace() throws Exception {
        mvc.perform(post("/api/v1/projects")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"phase2-ws\",\"dialect\":\"POSTGRESQL\",\"seed\":42,\"defaultRows\":20}"))
                .andExpect(status().isCreated());

        mvc.perform(post("/api/v1/projects/phase2-ws/ddls/text?filename=schema.sql")
                        .contentType(MediaType.TEXT_PLAIN)
                        .content("""
                                CREATE TABLE customers (
                                    id BIGINT PRIMARY KEY,
                                    email VARCHAR(120),
                                    ssn VARCHAR(20),
                                    tier VARCHAR(20) NOT NULL,
                                    spend DECIMAL(10,2)
                                );
                                """))
                .andExpect(status().isOk());

        String initialConfig = mvc.perform(get("/api/v1/projects/phase2-ws/config"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        // 1. Multipart CSV profiling (zero raw PII returned, saved config untouched)
        StringBuilder csv = new StringBuilder("id,email,ssn,tier,spend\n");
        for (int i = 1; i <= 40; i++) {
            csv.append(i).append(',')
                    .append("person").append(i % 3).append("@hidden.example,")
                    .append("234-56-789").append(i % 3).append(',')
                    .append(i == 1 ? "RARE_SECRET_TIER" : (i % 2 == 0 ? "PRO" : "FREE")).append(',')
                    .append(10.0 + i * 3.5).append('\n');
        }
        MockMultipartFile file = new MockMultipartFile(
                "files", "customers.csv", "text/csv", csv.toString().getBytes(StandardCharsets.UTF_8)
        );
        String csvResp = mvc.perform(multipart("/api/v1/projects/phase2-ws/profile/csv")
                        .file(file)
                        .param("privacy", "{\"differentialPrivacyEnabled\":true,\"epsilon\":2.0,\"kAnonymityThreshold\":5,\"maxEnumCardinality\":25,\"maxSampleRowsPerTable\":1000,\"suppressPiiHistograms\":true,\"seed\":42}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.saved").value(false))
                .andExpect(jsonPath("$.profile.sourceKind").value("CSV"))
                .andExpect(jsonPath("$.profile.tables.length()").value(1))
                .andReturn().getResponse().getContentAsString();

        assertThat(csvResp).doesNotContain("hidden.example");
        assertThat(csvResp).doesNotContain("234-56-789");
        assertThat(csvResp).doesNotContain("RARE_SECRET_TIER");

        // 2. Air-gapped profile.json import (re-applying returned profile with applyMaskingPolicy=true)
        JsonNode csvNode = mapper.readTree(csvResp);
        ObjectNode importReq = mapper.createObjectNode();
        importReq.set("profile", csvNode.get("profile"));
        ObjectNode opts = importReq.putObject("options");
        opts.put("applyCurves", true);
        opts.put("applyCategories", true);
        opts.put("applyNullRates", true);
        opts.put("applySeasonality", true);
        opts.put("applyCorrelations", true);
        opts.put("applyNullGroups", true);
        opts.put("applyCardinalities", true);
        opts.put("applyCategoricalDeps", true);
        opts.put("applyTimeSeries", true);
        opts.put("applyAutoPii", true);
        opts.put("applyMaskingPolicy", true);
        opts.put("overwriteExisting", false);

        mvc.perform(post("/api/v1/projects/phase2-ws/profile/import")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(importReq)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.profile.privacyEnvelope.trustTier").value("UNVERIFIED_CLIENT_IMPORT"))
                .andExpect(jsonPath("$.applyResult.updatedConfig.masking.tables['public.customers'].email").value("EMAIL"))
                .andExpect(jsonPath("$.applyResult.updatedConfig.tables['public.customers'].columns.ssn.provider").value("id.testSsn"));

        // 2b. Importing CLIENT_SELF_ATTESTED_ZCDP preserves tier iff DP controls are valid
        ObjectNode selfAttestedProfile = (ObjectNode) csvNode.get("profile").deepCopy();
        selfAttestedProfile.putObject("privacyEnvelope")
                .put("trustTier", "CLIENT_SELF_ATTESTED_ZCDP")
                .put("algorithmVersion", "zcdp-cks20-v1");
        ObjectNode selfImportReq = mapper.createObjectNode();
        selfImportReq.set("profile", selfAttestedProfile);
        mvc.perform(post("/api/v1/projects/phase2-ws/profile/import")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(selfImportReq)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.profile.privacyEnvelope.trustTier").value("CLIENT_SELF_ATTESTED_ZCDP"));

        // 2c. Importing CLIENT_SELF_ATTESTED_ZCDP with invalid epsilon (0, -1, NaN, Infinity, null) or k <= 0 clamps to UNVERIFIED_CLIENT_IMPORT
        for (String badPrivacy : List.of(
                "{\"differentialPrivacyEnabled\":true,\"epsilon\":0,\"kAnonymityThreshold\":5,\"suppressPiiHistograms\":true}",
                "{\"differentialPrivacyEnabled\":true,\"epsilon\":-1,\"kAnonymityThreshold\":5,\"suppressPiiHistograms\":true}",
                "{\"differentialPrivacyEnabled\":true,\"epsilon\":\"NaN\",\"kAnonymityThreshold\":5,\"suppressPiiHistograms\":true}",
                "{\"differentialPrivacyEnabled\":true,\"epsilon\":\"Infinity\",\"kAnonymityThreshold\":5,\"suppressPiiHistograms\":true}",
                "{\"differentialPrivacyEnabled\":true,\"epsilon\":null,\"kAnonymityThreshold\":5,\"suppressPiiHistograms\":true}",
                "{\"differentialPrivacyEnabled\":true,\"epsilon\":1.5,\"kAnonymityThreshold\":0,\"suppressPiiHistograms\":true}",
                "{\"differentialPrivacyEnabled\":true,\"epsilon\":1.5,\"kAnonymityThreshold\":-3,\"suppressPiiHistograms\":true}"
        )) {
            ObjectNode badProfile = (ObjectNode) csvNode.get("profile").deepCopy();
            badProfile.set("privacy", mapper.readTree(badPrivacy));
            badProfile.putObject("privacyEnvelope")
                    .put("trustTier", "CLIENT_SELF_ATTESTED_ZCDP")
                    .put("algorithmVersion", "zcdp-cks20-v1");
            ObjectNode badImportReq = mapper.createObjectNode();
            badImportReq.set("profile", badProfile);
            mvc.perform(post("/api/v1/projects/phase2-ws/profile/import")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(mapper.writeValueAsString(badImportReq)))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.profile.privacyEnvelope.trustTier").value("UNVERIFIED_CLIENT_IMPORT"));
        }

        // 3. Auto-PII scan & draft-only apply
        String scanResp = mvc.perform(post("/api/v1/projects/phase2-ws/pii/scan"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.findings.length()").value(2))
                .andReturn().getResponse().getContentAsString();

        ObjectNode applyPii = mapper.createObjectNode();
        applyPii.set("findings", mapper.readTree(scanResp).get("findings"));
        applyPii.put("applyGenerationRules", true);
        applyPii.put("applyMaskingPolicy", true);
        applyPii.put("overwriteExisting", false);

        mvc.perform(post("/api/v1/projects/phase2-ws/pii/apply")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(applyPii)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.generationRulesAdded").value(2))
                .andExpect(jsonPath("$.maskingRulesAdded").value(2));

        // 4. Schema drift impact & draft-only auto-heal
        String impactBody = """
                {
                  "diff": {
                    "addedTables": [],
                    "removedTables": [{"dataSource": null, "schema": "public", "name": "dropped_tbl"}],
                    "columnChanges": [{
                      "tableId": {"dataSource": null, "schema": "public", "name": "customers"},
                      "columnName": "tier",
                      "kind": "NULLABILITY_TIGHTENED",
                      "details": "NULL -> NOT NULL",
                      "breaking": true
                    }],
                    "constraintChanges": [],
                    "warnings": []
                  },
                  "config": {
                    "name": "phase2-ws",
                    "dialect": "POSTGRESQL",
                    "tables": {
                      "public.dropped_tbl": { "rows": 10 },
                      "public.customers": {
                        "columns": {
                          "tier": { "type": "STRING", "nullRate": 0.3 },
                          "gone_col": { "type": "RANGE", "min": 1, "max": 5 }
                        }
                      }
                    }
                  }
                }
                """;
        mvc.perform(post("/api/v1/projects/phase2-ws/schema/drift-impact")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(impactBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2));

        String healBody = """
                {
                  "config": {
                    "name": "phase2-ws",
                    "dialect": "POSTGRESQL",
                    "tables": {
                      "public.dropped_tbl": { "rows": 10 },
                      "public.customers": {
                        "columns": {
                          "tier": { "type": "STRING", "nullRate": 0.3 },
                          "gone_col": { "type": "RANGE", "min": 1, "max": 5 }
                        }
                      }
                    }
                  }
                }
                """;
        mvc.perform(post("/api/v1/projects/phase2-ws/schema/drift-heal")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(healBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.actionsTaken.length()").value(3))
                .andExpect(jsonPath("$.healedConfig.tables['public.dropped_tbl']").doesNotExist())
                .andExpect(jsonPath("$.healedConfig.tables['public.customers'].columns.gone_col").doesNotExist())
                .andExpect(jsonPath("$.healedConfig.tables['public.customers'].columns.tier.nullRate").value(0.0));

        // 5. Verify saved workspace config was NEVER mutated by any draft call above
        String afterConfig = mvc.perform(get("/api/v1/projects/phase2-ws/config"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(afterConfig).isEqualTo(initialConfig);
    }
}
