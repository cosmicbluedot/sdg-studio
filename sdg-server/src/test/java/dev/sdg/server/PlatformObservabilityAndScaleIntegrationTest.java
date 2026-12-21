package dev.sdg.server;

import dev.sdg.exporters.ExportFormat;
import dev.sdg.server.storage.DistributedLockStore;
import dev.sdg.server.storage.FilesystemArtifactStore;
import dev.sdg.server.storage.JdbcRunStore;
import dev.sdg.server.storage.RunRecord;
import dev.sdg.server.storage.RunStore;
import dev.sdg.server.storage.StorageConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
class PlatformObservabilityAndScaleIntegrationTest {

    @TempDir
    static Path tempRoot;

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) {
        registry.add("sdg.storage-mode", () -> "database");
        registry.add("sdg.meta-db.url", () -> "jdbc:h2:mem:sdg_platform_test;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        registry.add("sdg.meta-db.username", () -> "sa");
        registry.add("sdg.meta-db.password", () -> "");
        registry.add("sdg.workspaces-dir", () -> tempRoot.resolve("workspaces").toString());
        registry.add("sdg.output-dir", () -> tempRoot.resolve("output").toString());
        registry.add("sdg.runs-dir", () -> tempRoot.resolve("runs").toString());
        registry.add("sdg.examples-dir", () -> Path.of("../examples").toAbsolutePath().normalize().toString());
    }

    @Autowired MockMvc mvc;
    @Autowired StorageConfiguration.StorageBackend backend;
    @Autowired DistributedLockStore lockStore;
    @Autowired RunStore runStore;
    @Autowired FilesystemArtifactStore artifactStore;

    private final JsonMapper mapper = JsonMapper.builder().build();

    @Test
    void exposesActuatorProbesStorageHealthAndPrometheusMetrics() throws Exception {
        mvc.perform(get("/actuator/health"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UP"));

        mvc.perform(get("/actuator/health/liveness"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UP"));

        mvc.perform(get("/actuator/health/readiness"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UP"));

        mvc.perform(get("/actuator/prometheus"))
                .andExpect(status().isOk())
                .andExpect(result -> assertThat(result.getResponse().getContentAsString())
                        .contains("sdg_runs_started_total")
                        .contains("sdg_runs_active")
                        .contains("sdg_vend_requests_total")
                        .contains("sdg_webhooks_outbox_depth")
                        .contains("sdg_webhooks_outbox_dead_letters")
                        .contains("sdg_webhooks_deliveries_total"));
    }

    @Test
    void persistsIdempotencyKeysAcrossGenerateAndVendAndRejectsPayloadMismatch() throws Exception {
        mvc.perform(post("/api/v1/projects")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"plat-idem\",\"dialect\":\"POSTGRESQL\",\"seed\":11,\"defaultRows\":2}"))
                .andExpect(status().isCreated());

        mvc.perform(post("/api/v1/projects/plat-idem/ddls/text?filename=schema.sql")
                        .contentType(MediaType.TEXT_PLAIN)
                        .content("CREATE TABLE orders (id INT PRIMARY KEY, note VARCHAR(50));"))
                .andExpect(status().isOk());

        // Async generate idempotency replay
        String g1 = mvc.perform(post("/api/v1/projects/plat-idem/runs")
                        .header("Idempotency-Key", "gen-key-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"formats\":[\"SQL\"]}"))
                .andExpect(status().isAccepted())
                .andReturn().getResponse().getContentAsString();
        String runId1 = mapper.readTree(g1).get("runId").asText();

        String g2 = mvc.perform(post("/api/v1/projects/plat-idem/runs")
                        .header("Idempotency-Key", "gen-key-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"formats\":[\"SQL\"]}"))
                .andExpect(status().isAccepted())
                .andReturn().getResponse().getContentAsString();
        assertThat(mapper.readTree(g2).get("runId").asText()).isEqualTo(runId1);

        // Same key with different payload -> 409 Conflict
        mvc.perform(post("/api/v1/projects/plat-idem/runs")
                        .header("Idempotency-Key", "gen-key-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"formats\":[\"CSV\"]}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("conflict"));

        // Stateless vend persistent idempotency + in-memory SQL/CSV formatting
        String v1 = mvc.perform(post("/api/v1/projects/plat-idem/vend")
                        .header("Idempotency-Key", "vend-key-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"rowsPerTable\":2,\"format\":\"SQL\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.replayedFromIdempotencyKey").value(false))
                .andExpect(jsonPath("$.formattedText", containsString("INSERT INTO")))
                .andReturn().getResponse().getContentAsString();
        String vendId1 = mapper.readTree(v1).get("vendId").asText();

        mvc.perform(post("/api/v1/projects/plat-idem/vend")
                        .header("Idempotency-Key", "vend-key-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"rowsPerTable\":2,\"format\":\"SQL\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.vendId").value(vendId1))
                .andExpect(jsonPath("$.replayedFromIdempotencyKey").value(true));

        mvc.perform(post("/api/v1/projects/plat-idem/vend")
                        .header("Idempotency-Key", "vend-key-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"rowsPerTable\":3,\"format\":\"SQL\"}"))
                .andExpect(status().isConflict());

        // CSV in-memory vending
        String csvResp = mvc.perform(post("/api/v1/projects/plat-idem/vend")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"rowsPerTable\":1,\"format\":\"CSV\"}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(mapper.readTree(csvResp).get("formattedFiles").toString()).contains("id,note");

        // Verify persisted rows exist in sdg_idempotency_keys
        long persistedCount = JdbcClient.create(backend.managedDataSource())
                .sql("SELECT COUNT(*) FROM sdg_idempotency_keys")
                .query(Long.class)
                .single();
        assertThat(persistedCount).isGreaterThanOrEqualTo(2);

        // Wait for runId1 to settle
        long deadline = System.currentTimeMillis() + 10_000L;
        while (System.currentTimeMillis() < deadline) {
            String st = mapper.readTree(mvc.perform(get("/api/v1/runs/" + runId1))
                    .andReturn().getResponse().getContentAsString()).get("status").asText();
            if (!"PENDING".equals(st) && !"RUNNING".equals(st)) break;
            Thread.sleep(40);
        }
    }

    @Test
    void supportsCursorPaginationOnCanonicalProjectsEndpoint() throws Exception {
        // Canonical v1 list returns CursorPage {data, nextCursor, hasMore, total}
        String allStr = mvc.perform(get("/api/v1/projects"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data").isArray())
                .andReturn().getResponse().getContentAsString();
        JsonNode allPage = mapper.readTree(allStr);
        JsonNode allItems = allPage.get("data");
        assertThat(allItems.isArray()).isTrue();
        assertThat(allItems.size()).isGreaterThanOrEqualTo(3);
        assertThat(allPage.get("total").asInt()).isEqualTo(allItems.size());

        // Paginated slice 1
        String p1Str = mvc.perform(get("/api/v1/projects?limit=2"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(2))
                .andExpect(jsonPath("$.hasMore").value(true))
                .andExpect(jsonPath("$.nextCursor").isNotEmpty())
                .andExpect(jsonPath("$.total").value(allItems.size()))
                .andReturn().getResponse().getContentAsString();
        JsonNode p1 = mapper.readTree(p1Str);
        String cursor = p1.get("nextCursor").asText();

        // Paginated slice 2 starts where slice 1 ended
        String p2Str = mvc.perform(get("/api/v1/projects?limit=2&cursor=" + cursor))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        JsonNode p2 = mapper.readTree(p2Str);
        assertThat(p2.get("data").get(0).get("name").asText())
                .isEqualTo(allItems.get(2).get("name").asText());

        // Invalid cursor -> 400 ProblemDetail
        mvc.perform(get("/api/v1/projects?cursor=not-a-valid-cursor"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("bad_request"));
    }

    @Test
    void enforcesDistributedLocksRunCancellationAndPeerSafeStaleRecovery() throws Exception {
        // Distributed lock exclusivity & owner check
        assertThat(lockStore.tryAcquire("refill:s1", "replica-a", Duration.ofSeconds(30))).isTrue();
        assertThat(lockStore.tryAcquire("refill:s1", "replica-b", Duration.ofSeconds(30))).isFalse();
        lockStore.release("refill:s1", "replica-b"); // wrong owner cannot release
        assertThat(lockStore.tryAcquire("refill:s1", "replica-b", Duration.ofSeconds(30))).isFalse();
        lockStore.release("refill:s1", "replica-a");
        assertThat(lockStore.tryAcquire("refill:s1", "replica-b", Duration.ofSeconds(30))).isTrue();
        lockStore.release("refill:s1", "replica-b");

        // Cancel endpoint transitions a PENDING run to CANCELLED
        mvc.perform(post("/api/v1/projects")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"plat-cancel\",\"dialect\":\"POSTGRESQL\",\"seed\":1,\"defaultRows\":1}"))
                .andExpect(status().isCreated());
        RunRecord pending = new RunRecord("run-cancel-1", "plat-cancel", List.of(ExportFormat.SQL),
                runStore.allocateOutputDir("plat-cancel", "run-cancel-1"));
        runStore.register(pending);

        mvc.perform(post("/api/v1/runs/run-cancel-1/cancel"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CANCELLED"));

        // Peer-safe startup reconciliation does NOT kill a peer replica's fresh RUNNING run
        JdbcClient jdbc = JdbcClient.create(backend.managedDataSource());
        long now = Instant.now().toEpochMilli();
        jdbc.sql("""
                INSERT INTO sdg_runs (run_id, project_name, run_kind, run_status, started_at, heartbeat_at,
                                      claimed_by, triggered_by, formats_json, rows_emitted)
                VALUES ('run-peer-live', 'plat-cancel', 'GENERATE', 'RUNNING', :now, :now,
                        'other-replica-host', 'alice@example.com', '["SQL"]', 50)
                """)
                .param("now", now)
                .update();
        jdbc.sql("""
                INSERT INTO sdg_runs (run_id, project_name, run_kind, run_status, started_at, heartbeat_at,
                                      claimed_by, triggered_by, formats_json, rows_emitted)
                VALUES ('run-peer-dead', 'plat-cancel', 'GENERATE', 'RUNNING', :old, :old,
                        'dead-replica-host', 'bob@example.com', '["SQL"]', 10)
                """)
                .param("old", now - 600_000L)
                .update();

        new JdbcRunStore(jdbc, artifactStore, 120);

        String liveStatus = jdbc.sql("SELECT run_status FROM sdg_runs WHERE run_id = 'run-peer-live'")
                .query(String.class).single();
        String deadStatus = jdbc.sql("SELECT run_status FROM sdg_runs WHERE run_id = 'run-peer-dead'")
                .query(String.class).single();
        assertThat(liveStatus).isEqualTo("RUNNING");
        assertThat(deadStatus).isEqualTo("INTERRUPTED");
    }
}
