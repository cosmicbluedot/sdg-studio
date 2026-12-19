package dev.sdg.server;

import dev.sdg.server.storage.MetaSchemaDdlExporter;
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

import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
class VendingJdbcIntegrationTest {

    @TempDir
    static Path tempRoot;

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) {
        registry.add("sdg.storage-mode", () -> "database");
        registry.add("sdg.meta-db.url", () -> "jdbc:h2:mem:sdg_vend_jdbc;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        registry.add("sdg.meta-db.username", () -> "sa");
        registry.add("sdg.meta-db.password", () -> "");
        registry.add("sdg.workspaces-dir", () -> tempRoot.resolve("workspaces").toString());
        registry.add("sdg.output-dir", () -> tempRoot.resolve("output").toString());
        registry.add("sdg.runs-dir", () -> tempRoot.resolve("runs").toString());
        registry.add("sdg.examples-dir", () -> Path.of("../examples").toAbsolutePath().normalize().toString());
    }

    @Autowired MockMvc mvc;
    private final JsonMapper mapper = JsonMapper.builder().build();

    @Test
    void jdbcVendingStoreSupportsLiquibaseAtomicCasCheckoutAndBurnAfterUse() throws Exception {
        assertThat(MetaSchemaDdlExporter.REQUIRED_TABLES)
                .contains("sdg_vend_scenarios", "sdg_vend_leases");

        mvc.perform(post("/api/v1/projects")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"vend-db-ws\",\"dialect\":\"POSTGRESQL\",\"seed\":7,\"defaultRows\":4}"))
                .andExpect(status().isCreated());

        mvc.perform(post("/api/v1/projects/vend-db-ws/ddls/text?filename=s.sql")
                        .contentType(MediaType.TEXT_PLAIN)
                        .content("CREATE TABLE users (id INT PRIMARY KEY, name VARCHAR(60));"))
                .andExpect(status().isOk());

        mvc.perform(post("/api/v1/projects/vend-db-ws/scenarios")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "slug": "burn-user",
                                  "displayName": "Burn User",
                                  "rowsPerTable": 1,
                                  "poolTargetSize": 6,
                                  "burnAfterUse": true,
                                  "autoReplenish": false
                                }
                                """))
                .andExpect(status().isCreated());

        mvc.perform(post("/api/v1/projects/vend-db-ws/scenarios/burn-user/refill")
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.added").value(6));

        Set<String> claimed = ConcurrentHashMap.newKeySet();
        CountDownLatch gate = new CountDownLatch(1);
        try (ExecutorService exec = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < 6; i++) {
                final int idx = i;
                futures.add(exec.submit(() -> {
                    gate.await();
                    String body = mvc.perform(post("/api/v1/projects/vend-db-ws/scenarios/burn-user/checkout")
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content("{\"holder\":\"jdbc-w-" + idx + "\"}"))
                            .andExpect(status().isOk())
                            .andReturn().getResponse().getContentAsString();
                    JsonNode n = mapper.readTree(body);
                    assertThat(n.get("servedFromPool").asBoolean()).isTrue();
                    claimed.add(n.get("lease").get("leaseId").asText());
                    return null;
                }));
            }
            gate.countDown();
            for (Future<?> f : futures) f.get(15, TimeUnit.SECONDS);
        }
        assertThat(claimed).hasSize(6);

        // Pool now empty -> 409
        mvc.perform(post("/api/v1/projects/vend-db-ws/scenarios/burn-user/checkout")
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isConflict());

        // Release honors burnAfterUse=true -> CONSUMED
        String firstLease = claimed.iterator().next();
        mvc.perform(post("/api/v1/projects/vend-db-ws/leases/" + firstLease + "/release")
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.lease.status").value("CONSUMED"));

        mvc.perform(get("/api/v1/projects/vend-db-ws/scenarios"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].counts.checkedOut").value(5))
                .andExpect(jsonPath("$[0].counts.consumed").value(1));
    }
}
