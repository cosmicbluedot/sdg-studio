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

import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
class SdgServerIntegrationTest {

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

    @Test
    void seedsWorkspacesUploadsDdlPreviewsAndRunsAsyncGeneration() throws Exception {
        // 0. Branding & auth metadata returned by /api/auth/me
        mvc.perform(get("/api/auth/me"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.appName").value("SDG Studio"));

        // 1. Seeded example workspaces are immediately listed
        mvc.perform(get("/api/v1/projects"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[?(@.name=='banking-db2-zos')]").exists());

        // 2. Schema + JGraphT plan returned for DB2 z/OS workspace
        mvc.perform(get("/api/v1/projects/banking-db2-zos/schema"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.dialect").value("DB2_ZOS"))
                .andExpect(jsonPath("$.tables.length()").value(4));

        // 3. Instant in-memory preview works
        mvc.perform(post("/api/v1/projects/banking-db2-zos/preview")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"table\":\"CORE.MEMBER\",\"sampleSize\":5}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.rows.length()").value(5));

        // 4. Create custom workspace, upload DDL, refresh DDL & verify SchemaDiff
        mvc.perform(post("/api/v1/projects")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"custom-demo\",\"dialect\":\"POSTGRESQL\",\"seed\":7,\"defaultRows\":15}"))
                .andExpect(status().isCreated());

        mvc.perform(post("/api/v1/projects/custom-demo/ddls/text?filename=schema.sql")
                        .contentType(MediaType.TEXT_PLAIN)
                        .content("CREATE TABLE demo.item (id INT PRIMARY KEY, code VARCHAR(12) NOT NULL);"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.tables.length()").value(1));

        mvc.perform(post("/api/v1/projects/custom-demo/ddls/text?filename=schema.sql")
                        .contentType(MediaType.TEXT_PLAIN)
                        .content("CREATE TABLE demo.item (id INT PRIMARY KEY, code VARCHAR(9) NOT NULL, label VARCHAR(40));"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.diff.hasBreakingChanges").value(true));

        // 5. Launch async generation on Virtual Thread and poll until COMPLETED
        String genBody = mvc.perform(post("/api/v1/projects/custom-demo/runs")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"formats\":[\"SQL\",\"CSV\",\"PARQUET\"]}"))
                .andExpect(status().isAccepted())
                .andReturn().getResponse().getContentAsString();

        JsonNode created = JsonMapper.builder().build().readTree(genBody);
        String runId = created.get("runId").asString();
        assertThat(runId).startsWith("run-");

        JsonNode finalStatus = null;
        for (int i = 0; i < 150; i++) {
            String poll = mvc.perform(get("/api/v1/runs/" + runId))
                    .andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString();
            finalStatus = JsonMapper.builder().build().readTree(poll);
            String st = finalStatus.get("status").asString();
            if ("COMPLETED".equals(st) || "FAILED".equals(st)) break;
            Thread.sleep(100);
        }
        assertThat(finalStatus).isNotNull();
        assertThat(finalStatus.get("status").asString()).isEqualTo("COMPLETED");
        assertThat(finalStatus.get("exportedFiles").toString()).contains("sql/seed.sql", "csv/demo.item.csv", "parquet/demo.item.parquet");

        // 6. Runs are strictly scoped per project
        mvc.perform(get("/api/v1/projects/custom-demo/runs"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1));
        mvc.perform(get("/api/v1/projects/banking-db2-zos/runs"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(0));

        // 7. One-click ZIP download works
        mvc.perform(get("/api/v1/runs/" + runId + "/download-zip"))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Type", "application/zip"));

        // 8. Multi-datasource example workspace loads both DB2 z/OS and SQL Server data sources
        mvc.perform(get("/api/v1/projects/enterprise-multi-db/schema"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.dataSources.length()").value(2))
                .andExpect(jsonPath("$.tables.length()").value(3));

        // 9. Delete workspace cleans up project and its runs
        mvc.perform(delete("/api/v1/projects/custom-demo"))
                .andExpect(status().isNoContent());
        mvc.perform(get("/api/v1/projects/custom-demo/runs"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(0));
    }

    @Test
    void rejectsDriverUploadByDefaultInNoneAuthMode() throws Exception {
        MockMultipartFile jar = new MockMultipartFile(
                "file", "custom-driver.jar", "application/java-archive",
                new byte[]{0x50, 0x4B, 0x03, 0x04, 0x00, 0x00}
        );
        mvc.perform(multipart("/api/drivers/upload").file(jar))
                .andExpect(status().isForbidden())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("forbidden"))
                .andExpect(jsonPath("$.detail", containsString("SDG_ALLOW_DRIVER_UPLOAD")));
    }
}
