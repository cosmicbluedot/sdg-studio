package dev.sdg.server;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * End-to-end integration test exercising Database Metadata Storage (Liquibase 4.x + Spring JdbcClient),
 * optimistic locking (ETag / If-Match -> 409 Conflict), immutable revision history + non-destructive restore,
 * persistent run history in {@code sdg_runs}, and append-only audit logging in {@code sdg_audit_log}.
 */
@SpringBootTest
@AutoConfigureMockMvc
class JdbcStorageIntegrationTest {

    @TempDir
    static Path tempRoot;

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) {
        registry.add("sdg.storage-mode", () -> "database");
        registry.add("sdg.meta-db.url", () -> "jdbc:h2:mem:sdg_meta_test;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        registry.add("sdg.meta-db.username", () -> "sa");
        registry.add("sdg.meta-db.password", () -> "");
        registry.add("sdg.workspaces-dir", () -> tempRoot.resolve("workspaces").toString());
        registry.add("sdg.output-dir", () -> tempRoot.resolve("output").toString());
        registry.add("sdg.runs-dir", () -> tempRoot.resolve("runs").toString());
        registry.add("sdg.examples-dir", () -> Path.of("../examples").toAbsolutePath().normalize().toString());
    }

    @Autowired
    MockMvc mvc;

    @Test
    void databaseStorageSupportsLiquibaseRevisionsOptimisticLockingAndPersistentRuns() throws Exception {
        // 1. Metadata confirms database storage mode
        mvc.perform(get("/api/metadata"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.storageMode").value("database"));

        // 2. Seeded samples exist in sdg_projects with version = 1
        mvc.perform(get("/api/v1/projects"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[?(@.name=='live-pg-mysql-multi-db')].version").value(1));

        // 3. Create project, upload DDL, verify ETag + X-SDG-Version
        mvc.perform(post("/api/v1/projects")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"db-backed-demo\",\"dialect\":\"POSTGRESQL\",\"seed\":101,\"defaultRows\":10}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.version").value(1));

        mvc.perform(post("/api/v1/projects/db-backed-demo/ddls/text?filename=schema.sql")
                        .contentType(MediaType.TEXT_PLAIN)
                        .content("CREATE TABLE app.accounts (id INT PRIMARY KEY, acct_code VARCHAR(16) NOT NULL);"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.tables.length()").value(1));

        String v2Yaml = mvc.perform(get("/api/v1/projects/db-backed-demo/config/yaml"))
                .andExpect(status().isOk())
                .andExpect(header().string("X-SDG-Version", "2"))
                .andReturn().getResponse().getContentAsString();

        // 4. Update YAML with matching If-Match -> succeeds as v3
        String v3Yaml = v2Yaml.replace("seed: 101", "seed: 202");
        mvc.perform(put("/api/v1/projects/db-backed-demo/config/yaml")
                        .param("summary", "Changed seed to 202")
                        .header(HttpHeaders.IF_MATCH, "\"v2\"")
                        .contentType(MediaType.TEXT_PLAIN)
                        .content(v3Yaml))
                .andExpect(status().isOk())
                .andExpect(header().string("X-SDG-Version", "3"))
                .andExpect(jsonPath("$.seed").value(202));

        // 5. Concurrent stale save with If-Match: "v2" -> rejected with 409 Conflict!
        mvc.perform(put("/api/v1/projects/db-backed-demo/config/yaml")
                        .header(HttpHeaders.IF_MATCH, "\"v2\"")
                        .contentType(MediaType.TEXT_PLAIN)
                        .content(v2Yaml.replace("seed: 101", "seed: 999")))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.status").value(409))
                .andExpect(jsonPath("$.currentVersion").value(3))
                .andExpect(jsonPath("$.expectedVersion").value(2));

        // 6. Revision history lists v3, v2, v1; non-destructive restore of v2 creates v4 with seed 101
        mvc.perform(get("/api/v1/projects/db-backed-demo/revisions"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(3))
                .andExpect(jsonPath("$.data[0].revNo").value(3))
                .andExpect(jsonPath("$.data[0].changeSummary").value("Changed seed to 202"));

        mvc.perform(get("/api/v1/projects/db-backed-demo/revisions/2"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.configYaml").isNotEmpty());

        mvc.perform(post("/api/v1/projects/db-backed-demo/revisions/2/restore"))
                .andExpect(status().isOk())
                .andExpect(header().string("X-SDG-Version", "4"))
                .andExpect(jsonPath("$.seed").value(101));

        // 7. Async generation persists in sdg_runs
        String genBody = mvc.perform(post("/api/v1/projects/db-backed-demo/runs")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"formats\":[\"SQL\",\"CSV\"]}"))
                .andExpect(status().isAccepted())
                .andReturn().getResponse().getContentAsString();
        String runId = JsonMapper.builder().build().readTree(genBody).get("runId").asString();

        JsonNode finalStatus = null;
        for (int i = 0; i < 40; i++) {
            String poll = mvc.perform(get("/api/v1/runs/" + runId))
                    .andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString();
            finalStatus = JsonMapper.builder().build().readTree(poll);
            if ("COMPLETED".equals(finalStatus.get("status").asString())
                    || "FAILED".equals(finalStatus.get("status").asString())) break;
            Thread.sleep(100);
        }
        assertThat(finalStatus).isNotNull();
        assertThat(finalStatus.get("status").asString()).isEqualTo("COMPLETED");

        // 8. Audit log recorded create, save, restore, and run events
        mvc.perform(get("/api/v1/projects/db-backed-demo/audit"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[?(@.action=='PROJECT_CREATE')]").exists())
                .andExpect(jsonPath("$[?(@.action=='PROJECT_RESTORE')]").exists())
                .andExpect(jsonPath("$[?(@.action=='RUN_GENERATE_COMPLETED')]").exists());

        // 9. Clean delete removes project and runs
        mvc.perform(delete("/api/v1/projects/db-backed-demo"))
                .andExpect(status().isNoContent());
        mvc.perform(get("/api/v1/projects/db-backed-demo/runs"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(0));
    }
}
