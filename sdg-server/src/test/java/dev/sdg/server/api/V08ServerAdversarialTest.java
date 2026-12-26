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

import java.nio.file.Path;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Adversarial API probes for DomainPackV1Controller path traversal / malformed packId
 * and GenerateRequest chaos boundary validation.
 */
@SpringBootTest
@AutoConfigureMockMvc
class V08ServerAdversarialTest {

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
    void rejectsPathTraversalPackIdsAndInvalidChaosBoundsWith400() throws Exception {
        for (String badPack : new String[]{
                "../../etc/passwd",
                "../banking-ledger",
                "banking-ledger.yaml"
        }) {
            mvc.perform(post("/api/v1/projects/enterprise-invariants/packs/apply")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"packId\":\"" + badPack + "\",\"save\":false}"))
                    .andExpect(status().isBadRequest());
        }

        // Blank @NotBlank packId rejected cleanly with 422 Unprocessable Entity
        mvc.perform(post("/api/v1/projects/enterprise-invariants/packs/apply")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"packId\":\"   \",\"save\":false}"))
                .andExpect(status().is(422));

        // Project name traversal blocked cleanly with 4xx (not 500)
        mvc.perform(post("/api/v1/projects/..%2f..%2fetc/packs/apply")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"packId\":\"BANKING_LEDGER\",\"save\":false}"))
                .andExpect(status().is4xxClientError());

        // Chaos rate > 0.5 rejected with 400
        mvc.perform(post("/api/v1/projects/enterprise-invariants/runs")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "formats": ["SQL"],
                                  "chaosConfig": { "enabled": true, "rate": 0.9 }
                                }
                                """))
                .andExpect(status().isBadRequest());

        // Chaos negative maxInjections rejected with 400
        mvc.perform(post("/api/v1/projects/enterprise-invariants/runs")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "formats": ["SQL"],
                                  "chaosConfig": { "enabled": true, "rate": 0.1, "maxInjections": -1 }
                                }
                                """))
                .andExpect(status().isBadRequest());
    }
}
