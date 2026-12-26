package dev.sdg.server;

import dev.sdg.exporters.ExportFormat;
import dev.sdg.server.jobs.CopyMaskOrchestrator;
import dev.sdg.server.jobs.GenerationOrchestrator;
import dev.sdg.server.jobs.RunEventBroadcaster;
import dev.sdg.server.security.AuthorizationService;
import dev.sdg.server.security.InMemorySecurityRepository;
import dev.sdg.server.security.ProjectRole;
import dev.sdg.server.security.SdgPrincipal;
import dev.sdg.server.security.SecurityRepository;
import dev.sdg.server.storage.AuditStore;
import dev.sdg.server.storage.DistributedLockStore;
import dev.sdg.server.storage.FilesystemArtifactStore;
import dev.sdg.server.storage.IdempotencyStore;
import dev.sdg.server.storage.JdbcRunStore;
import dev.sdg.server.storage.RunRecord;
import dev.sdg.server.storage.RunStore;
import dev.sdg.server.storage.StorageConfiguration;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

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
    @Autowired WorkspaceService workspaceService;
    @Autowired AuditStore auditStore;
    @Autowired IdempotencyStore idempotencyStore;
    @Autowired RunEventBroadcaster broadcaster;
    @Autowired GenerationOrchestrator generationOrchestrator;
    @Autowired CopyMaskOrchestrator copyMaskOrchestrator;
    @Autowired SdgProperties props;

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

    @Test
    void paginatesRunsViaSqlCursorSupportsRbacFilteringAndServesBoundedRangeMaxBytesPreviews() throws Exception {
        mvc.perform(post("/api/v1/projects")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"plat-page-a\",\"dialect\":\"POSTGRESQL\",\"seed\":1,\"defaultRows\":1}"))
                .andExpect(status().isCreated());
        mvc.perform(post("/api/v1/projects")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"plat-page-b\",\"dialect\":\"POSTGRESQL\",\"seed\":2,\"defaultRows\":1}"))
                .andExpect(status().isCreated());

        Instant base = Instant.now().minusSeconds(300);
        for (int i = 1; i <= 3; i++) {
            String runId = "run-pa-" + i;
            Path outDir = runStore.allocateOutputDir("plat-page-a", runId);
            if (i == 1) {
                Files.writeString(outDir.resolve("utf8.sql"), "SELECT 'héllo-world-0123456789';", StandardCharsets.UTF_8);
            }
            RunRecord rec = new RunRecord(runId, "plat-page-a", List.of(ExportFormat.SQL), outDir, base.plusSeconds(i * 10L));
            rec.setStatus("COMPLETED");
            rec.setFinishedAt(base.plusSeconds(i * 10L + 1));
            if (i == 1) {
                rec.setFileDetails(runStore.collectFileDetails(outDir));
                rec.setExportedFiles(List.of("utf8.sql"));
            }
            runStore.persist(rec);
        }
        RunRecord rb1 = new RunRecord("run-pb-1", "plat-page-b", List.of(ExportFormat.SQL),
                runStore.allocateOutputDir("plat-page-b", "run-pb-1"), base.plusSeconds(25));
        rb1.setStatus("COMPLETED");
        rb1.setFinishedAt(base.plusSeconds(26));
        runStore.persist(rb1);

        // 1. Project-scoped SQL cursor pagination
        String p1Str = mvc.perform(get("/api/v1/projects/plat-page-a/runs?limit=2"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(2))
                .andExpect(jsonPath("$.hasMore").value(true))
                .andExpect(jsonPath("$.total").value(3))
                .andReturn().getResponse().getContentAsString();
        JsonNode p1 = mapper.readTree(p1Str);
        assertThat(p1.get("data").get(0).get("runId").asText()).isEqualTo("run-pa-3");
        assertThat(p1.get("data").get(1).get("runId").asText()).isEqualTo("run-pa-2");

        String p2Str = mvc.perform(get("/api/v1/projects/plat-page-a/runs?limit=2&cursor=" + p1.get("nextCursor").asText()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.hasMore").value(false))
                .andExpect(jsonPath("$.total").value(3))
                .andReturn().getResponse().getContentAsString();
        assertThat(mapper.readTree(p2Str).get("data").get(0).get("runId").asText()).isEqualTo("run-pa-1");

        // 2. Global /api/v1/runs invalid cursor -> 400 and huge near-MAX_VALUE cursor -> empty page (no overflow)
        mvc.perform(get("/api/v1/runs?cursor=bad-cursor"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("bad_request"));

        String nearMaxCursor = CursorPage.encodeOffset(Integer.MAX_VALUE - 1);
        mvc.perform(get("/api/v1/runs?cursor=" + nearMaxCursor))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data").isEmpty())
                .andExpect(jsonPath("$.hasMore").value(false));

        // 3. Bounded ?maxBytes= preview over Range API sets truncation + total headers & avoids splitting UTF-8
        MvcResult previewRes = mvc.perform(get("/api/v1/runs/run-pa-1/files/utf8.sql?maxBytes=10"))
                .andExpect(status().isOk())
                .andReturn();
        assertThat(previewRes.getResponse().getHeader("X-SDG-Truncated")).isEqualTo("true");
        assertThat(Long.parseLong(previewRes.getResponse().getHeader("X-SDG-Total-Bytes")))
                .isEqualTo("SELECT 'héllo-world-0123456789';".getBytes(StandardCharsets.UTF_8).length);
        assertThat(previewRes.getResponse().getContentAsByteArray().length).isLessThanOrEqualTo(10);

        // 4. Non-admin / API_TOKEN RBAC pagination in dev/oidc mode never fast-paths unfiltered runs
        SdgProperties devAuthProps = new SdgProperties(
                props.appName(), props.workspacesDir(), props.driversDir(), props.outputDir(),
                props.runsDir(), props.examplesDir(), true, false, false, true,
                List.of(), 4, 120, props.storageMode(), props.metaDb(),
                new SdgProperties.AuthProperties("dev", null), props.rateLimit()
        );
        InMemorySecurityRepository secRepo = new InMemorySecurityRepository();
        secRepo.upsertMembership("plat-page-a", SecurityRepository.PrincipalType.USER, "dev@sdg.local", ProjectRole.EDITOR, "admin");
        AuthorizationService rbacAuthz = new AuthorizationService(devAuthProps, secRepo, auditStore);
        GenerationJobService rbacJobService = new GenerationJobService(
                workspaceService, runStore, auditStore, idempotencyStore, rbacAuthz,
                broadcaster, generationOrchestrator, copyMaskOrchestrator, devAuthProps, new SimpleMeterRegistry()
        );
        try {
            SdgPrincipal nonAdmin = new SdgPrincipal(
                    "u-dev-editor", "dev", "u-dev-editor", "dev@sdg.local", "Dev Editor",
                    false, Set.of(), SdgPrincipal.AuthMethod.DEV_SWITCHER, null, null
            );
            SecurityContextHolder.getContext().setAuthentication(
                    new UsernamePasswordAuthenticationToken(nonAdmin, null, List.of()));
            List<String> seenIds = new ArrayList<>();
            String cursor = null;
            do {
                CursorPage<ApiDtos.RunStatusResponse> page = rbacJobService.listRunsPage(null, cursor, 2);
                assertThat(page.total()).isEqualTo(3);
                assertThat(page.data()).allMatch(r -> "plat-page-a".equals(r.workspace()));
                page.data().forEach(r -> seenIds.add(r.runId()));
                cursor = page.nextCursor();
            } while (cursor != null);
            assertThat(seenIds).containsExactly("run-pa-3", "run-pa-2", "run-pa-1");

            CursorPage<ApiDtos.RunStatusResponse> nearMaxRbacPage = rbacJobService.listRunsPage(null, nearMaxCursor, 10);
            assertThat(nearMaxRbacPage.data()).isEmpty();
            assertThat(nearMaxRbacPage.hasMore()).isFalse();
            assertThat(nearMaxRbacPage.total()).isEqualTo(3);

            // API_TOKEN with appAdmin=true flag must STILL respect tokenProjectScope
            SdgPrincipal scopedToken = new SdgPrincipal(
                    "tok-1", "api-token", "tok-1", "ci@sdg.local", "CI Token",
                    true, Set.of(), SdgPrincipal.AuthMethod.API_TOKEN, "plat-page-b", ProjectRole.VIEWER
            );
            SecurityContextHolder.getContext().setAuthentication(
                    new UsernamePasswordAuthenticationToken(scopedToken, null, List.of()));
            CursorPage<ApiDtos.RunStatusResponse> tokenPage = rbacJobService.listRunsPage(null, null, 10);
            assertThat(tokenPage.total()).isEqualTo(1);
            assertThat(tokenPage.data()).extracting(ApiDtos.RunStatusResponse::runId).containsExactly("run-pb-1");
        } finally {
            SecurityContextHolder.clearContext();
            rbacJobService.shutdown();
        }
    }
}
