package dev.sdg.server;

import dev.sdg.server.vending.VendingService;
import dev.sdg.server.vending.VendingStore;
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
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
class VendingApiIntegrationTest {

    @TempDir
    static Path tempRoot;

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) {
        registry.add("sdg.workspaces-dir", () -> tempRoot.resolve("workspaces").toString());
        registry.add("sdg.output-dir", () -> tempRoot.resolve("output").toString());
        registry.add("sdg.runs-dir", () -> tempRoot.resolve("runs").toString());
        registry.add("sdg.examples-dir", () -> Path.of("../examples").toAbsolutePath().normalize().toString());
    }

    @Autowired MockMvc mvc;
    @Autowired VendingStore vendingStore;
    @Autowired VendingService vendingService;

    private final JsonMapper mapper = JsonMapper.builder().build();

    @Test
    void exercisesStatelessVendConcurrentPoolCheckoutOpenApiDriversAndBulkScripts() throws Exception {
        mvc.perform(post("/api/v1/projects")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"phase4-ws\",\"dialect\":\"POSTGRESQL\",\"seed\":42,\"defaultRows\":5}"))
                .andExpect(status().isCreated());

        mvc.perform(post("/api/v1/projects/phase4-ws/ddls/text?filename=schema.sql")
                        .contentType(MediaType.TEXT_PLAIN)
                        .content("""
                                CREATE TABLE customers (id INT PRIMARY KEY, email VARCHAR(120));
                                CREATE TABLE orders (id INT PRIMARY KEY, customer_id INT REFERENCES customers(id));
                                """))
                .andExpect(status().isOk());

        // 1. Stateless JSON vend + idempotency replay
        String v1Body = mvc.perform(post("/api/v1/projects/phase4-ws/vend")
                        .header("Idempotency-Key", "idem-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"rowsPerTable\":2,\"format\":\"JSON\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.replayedFromIdempotencyKey").value(false))
                .andExpect(jsonPath("$.tables['public.customers'].length()").value(2))
                .andReturn().getResponse().getContentAsString();
        JsonNode v1 = mapper.readTree(v1Body);

        mvc.perform(post("/api/v1/projects/phase4-ws/vend")
                        .header("Idempotency-Key", "idem-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"rowsPerTable\":2,\"format\":\"JSON\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.vendId").value(v1.get("vendId").asText()))
                .andExpect(jsonPath("$.seed").value(v1.get("seed").asLong()))
                .andExpect(jsonPath("$.replayedFromIdempotencyKey").value(true));

        // 2. Stateless SQL & CSV formats
        mvc.perform(post("/api/v1/projects/phase4-ws/vend")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"rowsPerTable\":1,\"format\":\"SQL\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.formattedText").value(org.hamcrest.Matchers.containsString("INSERT INTO")));

        String csvBody = mvc.perform(post("/api/v1/projects/phase4-ws/vend")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"rowsPerTable\":1,\"format\":\"CSV\"}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(mapper.readTree(csvBody).get("formattedFiles").size()).isGreaterThanOrEqualTo(2);

        // 3. Create scenario (no auto-replenish, pool of 8) + duplicate slug -> 400
        String scenJson = """
                {
                  "slug": "fresh-buyer",
                  "displayName": "Fresh Buyer",
                  "rowsPerTable": 1,
                  "outputFormat": "JSON",
                  "seedMode": "SEQUENTIAL",
                  "defaultTtlSeconds": 300,
                  "burnAfterUse": false,
                  "poolTargetSize": 8,
                  "autoReplenish": false
                }
                """;
        mvc.perform(post("/api/v1/projects/phase4-ws/scenarios")
                        .contentType(MediaType.APPLICATION_JSON).content(scenJson))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.scenario.slug").value("fresh-buyer"));

        mvc.perform(post("/api/v1/projects/phase4-ws/scenarios")
                        .contentType(MediaType.APPLICATION_JSON).content(scenJson))
                .andExpect(status().isBadRequest());

        // 4. Refill pool to 8
        mvc.perform(post("/api/v1/projects/phase4-ws/scenarios/fresh-buyer/refill")
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.added").value(8))
                .andExpect(jsonPath("$.counts.available").value(8));

        // 5. 10 concurrent checkouts -> 8 unique leases (distinct seeds), 2 conflicts
        Set<String> leaseIds = ConcurrentHashMap.newKeySet();
        Set<Long> seeds = ConcurrentHashMap.newKeySet();
        List<Integer> statuses = Collections.synchronizedList(new ArrayList<>());
        CountDownLatch startGate = new CountDownLatch(1);
        try (ExecutorService exec = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < 10; i++) {
                final int idx = i;
                futures.add(exec.submit(() -> {
                    startGate.await();
                    MvcResult res = mvc.perform(post("/api/v1/projects/phase4-ws/scenarios/fresh-buyer/checkout")
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content("{\"holder\":\"worker-" + idx + "\"}"))
                            .andReturn();
                    int code = res.getResponse().getStatus();
                    statuses.add(code);
                    if (code == 200) {
                        JsonNode n = mapper.readTree(res.getResponse().getContentAsString());
                        leaseIds.add(n.get("lease").get("leaseId").asText());
                        seeds.add(n.get("lease").get("seed").asLong());
                    }
                    return null;
                }));
            }
            startGate.countDown();
            for (Future<?> f : futures) f.get(15, TimeUnit.SECONDS);
        }
        assertThat(statuses.stream().filter(c -> c == 200).count()).isEqualTo(8);
        assertThat(statuses.stream().filter(c -> c == 409).count()).isEqualTo(2);
        assertThat(leaseIds).hasSize(8);
        assertThat(seeds).hasSize(8);

        // 6. Renew & release back to AVAILABLE, plus burn release -> CONSUMED
        List<String> leasedList = new ArrayList<>(leaseIds);
        mvc.perform(post("/api/v1/projects/phase4-ws/leases/" + leasedList.get(0) + "/renew")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"ttlSeconds\":600}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CHECKED_OUT"));

        mvc.perform(post("/api/v1/projects/phase4-ws/leases/" + leasedList.get(0) + "/release")
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.lease.status").value("AVAILABLE"));

        mvc.perform(post("/api/v1/projects/phase4-ws/leases/" + leasedList.get(1) + "/release")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"burn\":true}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.lease.status").value("CONSUMED"));

        // 7. Checkout idempotency replay
        String co1 = mvc.perform(post("/api/v1/projects/phase4-ws/scenarios/fresh-buyer/checkout")
                        .header("Idempotency-Key", "co-idem-1")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"holder\":\"retry-worker\"}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        String expectedLeaseId = mapper.readTree(co1).get("lease").get("leaseId").asText();
        mvc.perform(post("/api/v1/projects/phase4-ws/scenarios/fresh-buyer/checkout")
                        .header("Idempotency-Key", "co-idem-1")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"holder\":\"retry-worker\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.lease.leaseId").value(expectedLeaseId))
                .andExpect(jsonPath("$.replayedFromIdempotencyKey").value(true));

        // 8. Expire overdue leases
        int expired = vendingStore.expireOverdueLeases(Instant.now().plusSeconds(10_000));
        assertThat(expired).isGreaterThanOrEqualTo(6);
        vendingService.reapExpiredLeases();

        // 9. OpenAPI 3.1 + Drivers bulkLoaderCapability
        mvc.perform(get("/api/v1/openapi.json"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.openapi").value("3.1.0"));

        mvc.perform(get("/api/drivers"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.dialects[0].bulkLoaderCapability").isNotEmpty());

        // 10. CSV generation with generateBulkScripts=true emits bulk-loaders script
        String runBody = mvc.perform(post("/api/v1/projects/phase4-ws/runs")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"formats\":[\"CSV\"],\"generateBulkScripts\":true}"))
                .andExpect(status().isAccepted())
                .andReturn().getResponse().getContentAsString();
        String runId = mapper.readTree(runBody).get("runId").asText();
        JsonNode finalRun = null;
        for (int i = 0; i < 40; i++) {
            String poll = mvc.perform(get("/api/v1/runs/" + runId)).andReturn().getResponse().getContentAsString();
            finalRun = mapper.readTree(poll);
            if ("COMPLETED".equals(finalRun.get("status").asText())) break;
            Thread.sleep(100);
        }
        assertThat(finalRun).isNotNull();
        assertThat(finalRun.get("status").asText()).isEqualTo("COMPLETED");
        List<String> files = new ArrayList<>();
        finalRun.get("exportedFiles").forEach(n -> files.add(n.asText()));
        assertThat(files).anyMatch(f -> f.contains("bulk-loaders/load-postgresql.sql"));
    }
}
