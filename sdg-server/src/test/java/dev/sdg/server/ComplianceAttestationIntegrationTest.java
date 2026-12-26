package dev.sdg.server;

import dev.sdg.core.profiler.StatisticalProfile;
import dev.sdg.core.stats.ZcdpBudgetLedger;
import dev.sdg.server.compliance.ComplianceAttestationService;
import dev.sdg.server.security.DevPersonaFilter;
import dev.sdg.server.security.SdgPrincipal;
import dev.sdg.server.security.SdgPrincipalAuthenticationToken;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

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

    @Autowired
    ComplianceAttestationService attestationService;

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
                .andExpect(jsonPath("$.schemaVersion").value(2))
                .andExpect(jsonPath("$.kind").value("RUN_EXECUTION"))
                .andExpect(jsonPath("$.protectionClassification").value("SYNTHETIC_GENERATED"))
                .andExpect(jsonPath("$.piiLeakChecksFailed").value(0))
                .andExpect(jsonPath("$.integrity.algorithm").value("EdDSA"))
                .andExpect(jsonPath("$.integrity.kid").isNotEmpty())
                .andExpect(jsonPath("$.integrity.signature").isNotEmpty())
                .andExpect(jsonPath("$.integrity.jwksPath").value("/.well-known/jwks.json"))
                .andExpect(jsonPath("$.integrity.canonicalSha256").isNotEmpty())
                .andReturn();
        JsonNode cert = mapper.readTree(jsonRes.getResponse().getContentAsString());
        assertThat(cert.get("integrity").get("canonicalSha256").asString()).hasSize(64);
        String kid = cert.get("integrity").get("kid").asString();

        // Verify the signing key ID is published on the public JWKS endpoint
        mvc.perform(get("/.well-known/jwks.json"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.keys[0].kid").value(kid))
                .andExpect(jsonPath("$.keys[0].alg").value("EdDSA"));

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

        // Spoofing SERVER_ENFORCED_ZCDP over HTTP POST /profile/attestation MUST be clamped and unsigned
        mvc.perform(post("/api/v1/projects/att-demo/profile/attestation?format=json")
                        .header(DevPersonaFilter.HEADER_NAME, "admin")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "schemaVersion": 1,
                                  "sourceKind": "JDBC",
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
                                  "privacyEnvelope": {
                                    "trustTier": "SERVER_ENFORCED_ZCDP",
                                    "zcdpReceipt": {
                                      "rhoTotal": 0.1,
                                      "rhoSpent": 0.08,
                                      "delta": 1e-6,
                                      "effectiveEpsilon": 1.5,
                                      "queryCount": 3,
                                      "mechanism": "CKS20_DISCRETE_GAUSSIAN+JOINT_EXP_QUANTILES"
                                    },
                                    "algorithmVersion": "zcdp-cks20-v1"
                                  },
                                  "tables": [],
                                  "piiFindings": []
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.schemaVersion").value(2))
                .andExpect(jsonPath("$.kind").value("ZERO_PII_PROFILE"))
                .andExpect(jsonPath("$.protectionClassification").value("UNVERIFIED_CLIENT_IMPORT"))
                .andExpect(jsonPath("$.privacy.trustTier").value("UNVERIFIED_CLIENT_IMPORT"))
                .andExpect(jsonPath("$.rawRowsRetained").value(0))
                .andExpect(jsonPath("$.privacy.epsilon").value(1.5))
                .andExpect(jsonPath("$.integrity.signed").value(false))
                .andExpect(jsonPath("$.integrity.algorithm").doesNotExist())
                .andExpect(jsonPath("$.integrity.signature").doesNotExist())
                .andExpect(jsonPath("$.integrity.canonicalSha256").isNotEmpty());

        // CLIENT_SELF_ATTESTED_ZCDP over HTTP preserves self-attested classification but is NOT server-signed
        String selfAttestedPayload = """
                {
                  "schemaVersion": 1,
                  "sourceKind": "BROWSER_WASM",
                  "dialect": "DUCKDB",
                  "privacy": {
                    "differentialPrivacyEnabled": true,
                    "epsilon": 1.5,
                    "kAnonymityThreshold": 10,
                    "maxEnumCardinality": 25,
                    "maxSampleRowsPerTable": 5000,
                    "suppressPiiHistograms": true,
                    "seed": 42
                  },
                  "privacyEnvelope": {
                    "trustTier": "CLIENT_SELF_ATTESTED_ZCDP",
                    "algorithmVersion": "zcdp-cks20-v1"
                  },
                  "tables": [],
                  "piiFindings": []
                }
                """;
        mvc.perform(post("/api/v1/projects/att-demo/profile/attestation?format=json")
                        .header(DevPersonaFilter.HEADER_NAME, "admin")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(selfAttestedPayload))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.protectionClassification").value("CLIENT_SELF_ATTESTED_ZCDP"))
                .andExpect(jsonPath("$.privacy.trustTier").value("CLIENT_SELF_ATTESTED_ZCDP"))
                .andExpect(jsonPath("$.integrity.signed").value(false))
                .andExpect(jsonPath("$.integrity.signature").doesNotExist());

        mvc.perform(post("/api/v1/projects/att-demo/profile/attestation?format=markdown")
                        .header(DevPersonaFilter.HEADER_NAME, "admin")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(selfAttestedPayload))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("Not server-signed")));

        mvc.perform(post("/api/v1/projects/att-demo/profile/attestation?format=html")
                        .header(DevPersonaFilter.HEADER_NAME, "admin")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(selfAttestedPayload))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("Integrity (Not server-signed)")));

        // Server-produced SERVER_ENFORCED_ZCDP profile is classified ANONYMIZED_ZCDP_PROFILE and co-signed
        StatisticalProfile serverProfile = new StatisticalProfile(
                1, Instant.now().toString(), "JDBC", "POSTGRESQL",
                new StatisticalProfile.PrivacySettings(true, 1.5, 10, 25, 5000, true, 42L),
                List.of(), List.of(), List.of(),
                StatisticalProfile.PrivacyProfileEnvelope.serverEnforcedZcdp(
                        ZcdpBudgetLedger.fromEpsilon(1.5).receipt()));
        SdgPrincipal adminPrincipal = new SdgPrincipal(
                "dev-admin", "dev-switcher", "dev-admin", "admin@sdg.local", "Admin",
                true, Set.of(), SdgPrincipal.AuthMethod.DEV_SWITCHER, null, null);
        SecurityContextHolder.getContext().setAuthentication(new SdgPrincipalAuthenticationToken(adminPrincipal));
        try {
            Map<String, Object> serverCert = attestationService.buildProfileAttestation("att-demo", serverProfile);
            assertThat(serverCert.get("protectionClassification"))
                    .isEqualTo(ComplianceAttestationService.CLASSIFICATION_ANONYMIZED_ZCDP_PROFILE);
            assertThat(attestationService.verifyAttestation(serverCert)).isTrue();
        } finally {
            SecurityContextHolder.clearContext();
        }

        // Invalid epsilon (0, -1, NaN, Infinity, null) or kAnonymityThreshold <= 0 on CLIENT_SELF_ATTESTED_ZCDP
        // MUST be downgraded to UNVERIFIED_CLIENT_IMPORT and remain unsigned over HTTP /profile/attestation
        for (String badPrivacy : List.of(
                "{\"differentialPrivacyEnabled\":true,\"epsilon\":0,\"kAnonymityThreshold\":10,\"suppressPiiHistograms\":true}",
                "{\"differentialPrivacyEnabled\":true,\"epsilon\":-1,\"kAnonymityThreshold\":10,\"suppressPiiHistograms\":true}",
                "{\"differentialPrivacyEnabled\":true,\"epsilon\":\"NaN\",\"kAnonymityThreshold\":10,\"suppressPiiHistograms\":true}",
                "{\"differentialPrivacyEnabled\":true,\"epsilon\":\"Infinity\",\"kAnonymityThreshold\":10,\"suppressPiiHistograms\":true}",
                "{\"differentialPrivacyEnabled\":true,\"epsilon\":null,\"kAnonymityThreshold\":10,\"suppressPiiHistograms\":true}",
                "{\"differentialPrivacyEnabled\":true,\"epsilon\":1.5,\"kAnonymityThreshold\":0,\"suppressPiiHistograms\":true}",
                "{\"differentialPrivacyEnabled\":true,\"epsilon\":1.5,\"kAnonymityThreshold\":-5,\"suppressPiiHistograms\":true}"
        )) {
            String payload = """
                    {
                      "schemaVersion": 1,
                      "sourceKind": "BROWSER_WASM",
                      "dialect": "DUCKDB",
                      "privacy": %s,
                      "privacyEnvelope": {
                        "trustTier": "CLIENT_SELF_ATTESTED_ZCDP",
                        "algorithmVersion": "zcdp-cks20-v1"
                      },
                      "tables": [],
                      "piiFindings": []
                    }
                    """.formatted(badPrivacy);
            mvc.perform(post("/api/v1/projects/att-demo/profile/attestation?format=json")
                            .header(DevPersonaFilter.HEADER_NAME, "admin")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(payload))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.protectionClassification").value("UNVERIFIED_CLIENT_IMPORT"))
                    .andExpect(jsonPath("$.privacy.trustTier").value("UNVERIFIED_CLIENT_IMPORT"))
                    .andExpect(jsonPath("$.integrity.signed").value(false))
                    .andExpect(jsonPath("$.integrity.signature").doesNotExist());
        }
    }
}
