package dev.sdg.server;

import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.security.SecretCipher;
import dev.sdg.exporters.ExportFormat;
import dev.sdg.exporters.JdbcBatchExporter;
import dev.sdg.server.api.OpsDtos;
import dev.sdg.server.api.RunApprovalController;
import dev.sdg.server.jobs.CopyMaskOrchestrator;
import dev.sdg.server.jobs.DeferredRunPayloadCodec;
import dev.sdg.server.jobs.GenerationOrchestrator;
import dev.sdg.server.jobs.QuotaExceededException;
import dev.sdg.server.jobs.RunApprovalService;
import dev.sdg.server.jobs.RunEventBroadcaster;
import dev.sdg.server.jobs.RunQuotaService;
import dev.sdg.server.security.AuthorizationService;
import dev.sdg.server.security.InMemorySecurityRepository;
import dev.sdg.server.security.ProjectRole;
import dev.sdg.server.security.SdgPrincipal;
import dev.sdg.server.security.SdgPrincipalAuthenticationToken;
import dev.sdg.server.security.SecurityRepository;
import dev.sdg.server.security.ServerSecretService;
import dev.sdg.server.storage.FilesystemArtifactStore;
import dev.sdg.server.storage.FilesystemIdempotencyStore;
import dev.sdg.server.storage.FilesystemRunStore;
import dev.sdg.server.storage.FilesystemWorkspaceStore;
import dev.sdg.server.storage.InMemoryDistributedLockStore;
import dev.sdg.server.storage.JdbcAuditStore;
import dev.sdg.server.storage.JdbcDistributedLockStore;
import dev.sdg.server.storage.JdbcRunStore;
import dev.sdg.server.storage.LoggingAuditStore;
import dev.sdg.server.storage.RunRecord;
import dev.sdg.server.storage.RunStore;
import dev.sdg.server.storage.StorageConfiguration;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.server.ResponseStatusException;

import java.nio.file.Path;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class FourEyesApprovalGateTest {

    @TempDir
    Path tempDir;

    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void approvalPendingExcludesQuotaSemaphoreReaperAndEncryptsDeferredCredentials() throws Exception {
        Path dbRoot = tempDir.resolve("jdbc-four-eyes");
        String h2Url = "jdbc:h2:mem:fe_" + UUID.randomUUID().toString().replace("-", "")
                + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1";
        SdgProperties.SecretProperties secProps = new SdgProperties.SecretProperties(
                true, List.of("SDG_"), false, "/run/secrets", "", "", "", "", "", "",
                "four-eyes-test-aes-key-material", "us-east-1", "", "", "", "");
        SdgProperties props = createProps(dbRoot, h2Url, "oidc", secProps, 1, 1, 16, false);

        FilesystemArtifactStore artifacts = new FilesystemArtifactStore(props);
        ServerSecretService secrets = new ServerSecretService(props);
        try (StorageConfiguration.StorageBackend backend = new StorageConfiguration().storageBackend(
                props, artifacts, artifacts, secrets, new DefaultResourceLoader())) {

            JdbcRunStore runStore = (JdbcRunStore) backend.runStore();
            JdbcClient jdbc = JdbcClient.create(backend.managedDataSource());
            InMemorySecurityRepository secRepo = new InMemorySecurityRepository();
            AuthorizationService authz = new AuthorizationService(props, secRepo, backend.auditStore());
            WorkspaceService wsService = new WorkspaceService(
                    props, backend.workspaceStore(), backend.auditStore(), secRepo, authz,
                    new LiveDatabaseService(secrets), new DriverManagementService(props), _ -> {});
            setPrincipal(principal("u-approver", "approver@corp.example", true));
            wsService.createWorkspace(new ApiDtos.CreateWorkspaceRequest("fe-proj", DialectType.POSTGRESQL, 7L, 3));
            wsService.uploadDdl("fe-proj", "schema.sql", "CREATE TABLE users (id INT PRIMARY KEY);", null);

            RunEventBroadcaster broadcaster = new RunEventBroadcaster(backend, runStore, _ -> {}, props, secrets);
            GenerationOrchestrator genOrch = new GenerationOrchestrator(wsService, runStore, broadcaster, props, secrets);
            CopyMaskOrchestrator maskOrch = new CopyMaskOrchestrator(wsService, runStore, broadcaster, props, secrets, authz, backend);
            RunQuotaService quota = new RunQuotaService(runStore, backend.distributedLockStore(), props);
            GenerationJobService jobs = new GenerationJobService(
                    wsService, runStore, backend.auditStore(), backend.idempotencyStore(), authz,
                    broadcaster, genOrch, maskOrch, props, new SimpleMeterRegistry(), quota, secrets);
            RunApprovalService approvalSvc = new RunApprovalService(
                    runStore, backend.auditStore(), authz, secRepo, quota, jobs, broadcaster, secrets, props);

            try {
                SdgPrincipal requester = principal("u-req", "req@corp.example", false);
                SdgPrincipal adminSameEmail = principal("u-req-2", "req@corp.example", true);
                SdgPrincipal adminSameUserId = principal("u-req", "other@corp.example", true);
                SdgPrincipal distinctAdmin = principal("u-approver", "approver@corp.example", true);

                secRepo.upsertMembership("fe-proj", SecurityRepository.PrincipalType.USER,
                        "req@corp.example", ProjectRole.RUNNER, "system");
                secRepo.upsertMembership("fe-proj", SecurityRepository.PrincipalType.USER,
                        "approver@corp.example", ProjectRole.PROJECT_ADMIN, "system");

                // Submit two APPROVAL_PENDING runs even though maxConcurrentRuns=1 and maxActiveRunsPerProject=1
                setPrincipal(requester);
                ApiDtos.GenerateRequest deferredReq1 = new ApiDtos.GenerateRequest(
                        List.of(ExportFormat.SQL), null, "jdbc:h2:mem:dummy", "sa", "SuperSecretLiteral123!",
                        null, null, null, null, null, null, null, null, null, null, null,
                        null, null, null, null, null, true, "Prod approval needed");
                ApiDtos.RunStatusResponse pending1 = jobs.startGeneration("fe-proj", deferredReq1);
                ApiDtos.RunStatusResponse pending2 = jobs.startGeneration("fe-proj", deferredReq1);
                assertThat(pending1.status()).isEqualTo("APPROVAL_PENDING");
                assertThat(pending2.status()).isEqualTo("APPROVAL_PENDING");
                assertThat(pending1.approvalRequired()).isTrue();
                assertThat(pending1.requestedByUserId()).isEqualTo("u-req");

                // Deferred credentials MUST be encrypted at rest in sdg_runs.deferred_request_json
                String storedDeferred = jdbc.sql("SELECT deferred_request_json FROM sdg_runs WHERE run_id = :id")
                        .param("id", pending1.runId()).query(String.class).single();
                assertThat(storedDeferred).contains(SecretCipher.PREFIX_V2).doesNotContain("SuperSecretLiteral123!");

                // APPROVAL_PENDING excluded from quota and reaper and startup recovery
                assertThat(runStore.countActiveRuns("fe-proj")).isZero();
                jdbc.sql("UPDATE sdg_runs SET heartbeat_at = :old WHERE run_id = :id")
                        .param("old", Instant.now().minusSeconds(3600).toEpochMilli())
                        .param("id", pending1.runId()).update();
                assertThat(runStore.reclaimStaleRuns(Instant.now().minusSeconds(60))).isZero();
                JdbcRunStore restarted = new JdbcRunStore(jdbc, artifacts, 120, false);
                assertThat(restarted.findById(pending1.runId())).get()
                        .extracting(RunRecord::status).isEqualTo("APPROVAL_PENDING");

                // Four-eyes self-approval blocked across userId, email, same-user API token, and missing-owner token
                setPrincipal(requester);
                assertThatThrownBy(() -> approvalSvc.approveRun(pending1.runId(), "self"))
                        .isInstanceOf(SecurityException.class);
                setPrincipal(adminSameEmail);
                assertThatThrownBy(() -> approvalSvc.approveRun(pending1.runId(), "same-email"))
                        .isInstanceOf(SecurityException.class);
                setPrincipal(adminSameUserId);
                assertThatThrownBy(() -> approvalSvc.approveRun(pending1.runId(), "same-userid"))
                        .isInstanceOf(SecurityException.class);

                SecurityRepository.CreatedApiToken ownTok = secRepo.createApiToken(
                        "req-tok", "u-req", "fe-proj", ProjectRole.PROJECT_ADMIN, null);
                setPrincipal(apiTokenPrincipal(ownTok.token().tokenId(), "req-tok", "fe-proj", ProjectRole.PROJECT_ADMIN));
                assertThatThrownBy(() -> approvalSvc.approveRun(pending1.runId(), "own-tok"))
                        .isInstanceOf(SecurityException.class);

                // Distinct admin lists pending approvals, rejects pending2, and approves pending1
                setPrincipal(distinctAdmin);
                List<OpsDtos.ApprovalPending> pendingList = approvalSvc.listPendingApprovals("fe-proj");
                assertThat(pendingList).hasSize(2);

                ApiDtos.RunStatusResponse rejected = approvalSvc.rejectRun(pending2.runId(), "Wrong window");
                assertThat(rejected.status()).isEqualTo("REJECTED");
                assertThat(rejected.rejectionReason()).isEqualTo("Wrong window");
                assertThatThrownBy(() -> approvalSvc.approveRun(pending2.runId(), "late"))
                        .isInstanceOf(ResponseStatusException.class)
                        .extracting(e -> ((ResponseStatusException) e).getStatusCode())
                        .isEqualTo(HttpStatus.CONFLICT);

                // Simulate quota saturation during approve -> 429 WITHOUT changing APPROVAL_PENDING
                RunRecord activeBlocker = new RunRecord("run-block-1", "fe-proj", List.of(ExportFormat.SQL),
                        runStore.allocateOutputDir("fe-proj", "run-block-1"));
                activeBlocker.setStatus("RUNNING");
                runStore.register(activeBlocker);
                assertThatThrownBy(() -> approvalSvc.approveRun(pending1.runId(), "saturated"))
                        .isInstanceOf(QuotaExceededException.class);
                assertThat(runStore.findById(pending1.runId())).get()
                        .extracting(RunRecord::status).isEqualTo("APPROVAL_PENDING");
                activeBlocker.setStatus("COMPLETED");
                activeBlocker.setFinishedAt(Instant.now());
                runStore.persist(activeBlocker);

                // Distinct API token owner CAN approve
                SecurityRepository.CreatedApiToken distinctTok = secRepo.createApiToken(
                        "approver-tok", "u-approver", "fe-proj", ProjectRole.PROJECT_ADMIN, null);
                setPrincipal(apiTokenPrincipal(distinctTok.token().tokenId(), "approver-tok", "fe-proj", ProjectRole.PROJECT_ADMIN));

                // Use a valid H2 generate request with no JDBC load so execution completes cleanly
                RunRecord pending3 = new RunRecord("run-ok-3", "fe-proj", List.of(ExportFormat.SQL),
                        runStore.allocateOutputDir("fe-proj", "run-ok-3"));
                pending3.setStatus("APPROVAL_PENDING");
                pending3.setApprovalRequired(true);
                pending3.setApprovalReason("Needs prod rollout");
                pending3.setRequestedByUserId("u-req");
                pending3.setTriggeredBy("req@corp.example");
                ApiDtos.GenerateRequest sqlOnly = new ApiDtos.GenerateRequest(
                        List.of(ExportFormat.SQL), null, null, null, null, null, null, null, null, null,
                        null, null, null, null, null, null, null, null, null, null, null, true, "OK");
                pending3.setDeferredRequestJson(new dev.sdg.server.jobs.DeferredRunPayloadCodec(secrets.secretCipher())
                        .encodeGeneration("run-ok-3", sqlOnly));
                runStore.register(pending3);

                ApiDtos.RunStatusResponse approved = approvalSvc.approveRun("run-ok-3", "LGTM");
                assertThat(approved.approvedBy()).isNotBlank();
                assertThat(approved.approvedAt()).isNotNull();
                assertThat(approved.approvalReason()).isEqualTo("Needs prod rollout | Approved: LGTM");
                assertThat(new JdbcRunStore(jdbc, artifacts, 120, false).findById("run-ok-3"))
                        .get().extracting(RunRecord::approvalReason)
                        .isEqualTo("Needs prod rollout | Approved: LGTM");

                // Second concurrent approve -> 409 Conflict
                assertThatThrownBy(() -> approvalSvc.approveRun("run-ok-3", "dup"))
                        .isInstanceOf(ResponseStatusException.class)
                        .extracting(e -> ((ResponseStatusException) e).getStatusCode())
                        .isEqualTo(HttpStatus.CONFLICT);

                // Wait for dispatched run to settle
                long deadline = System.currentTimeMillis() + 10_000L;
                while (System.currentTimeMillis() < deadline) {
                    if (runStore.findById("run-ok-3").map(RunRecord::isTerminal).orElse(false)) break;
                    Thread.sleep(30L);
                }
                assertThat(runStore.findById("run-ok-3")).get()
                        .extracting(RunRecord::status).isEqualTo("COMPLETED");

                // Cancel from APPROVAL_PENDING -> CANCELLED
                setPrincipal(requester);
                ApiDtos.RunStatusResponse cancelled = jobs.cancelRun(pending1.runId());
                assertThat(cancelled.status()).isEqualTo("CANCELLED");

                // TTL expiration -> REJECTED
                RunRecord stalePending = new RunRecord("run-ttl-1", "fe-proj", List.of(ExportFormat.SQL),
                        runStore.allocateOutputDir("fe-proj", "run-ttl-1"),
                        Instant.now().minus(100, ChronoUnit.HOURS));
                stalePending.setStatus("APPROVAL_PENDING");
                runStore.register(stalePending);
                assertThat(runStore.expirePendingApprovals(Instant.now().minus(72, ChronoUnit.HOURS))).isEqualTo(1);
                assertThat(runStore.findById("run-ttl-1")).get()
                        .extracting(RunRecord::status).isEqualTo("REJECTED");
            } finally {
                jobs.shutdown();
                broadcaster.shutdown();
            }
        }
    }

    @Test
    void failClosedDeferredCredentialsWhenEncryptionDisabledAndOpenModeSelfApprovalGuard() throws Exception {
        Path fsRoot = tempDir.resolve("fs-open-failclosed");
        SdgProperties.SecretProperties noEncProps = new SdgProperties.SecretProperties(
                true, List.of("SDG_"), false, "/run/secrets", "", "", "", "", "", "",
                "", "us-east-1", "", "", "", "");
        SdgProperties props = createProps(fsRoot, "", "none", noEncProps, 4, 4, 16, false);

        FilesystemArtifactStore artifacts = new FilesystemArtifactStore(props);
        FilesystemRunStore runStore = new FilesystemRunStore(artifacts);
        LoggingAuditStore auditStore = new LoggingAuditStore();
        InMemorySecurityRepository secRepo = new InMemorySecurityRepository();
        AuthorizationService authz = new AuthorizationService(props, secRepo, auditStore);
        ServerSecretService secrets = new ServerSecretService(props);
        WorkspaceService wsService = new WorkspaceService(
                props, new FilesystemWorkspaceStore(props), auditStore, secRepo, authz,
                new LiveDatabaseService(secrets), new DriverManagementService(props), _ -> {});
        wsService.createWorkspace(new ApiDtos.CreateWorkspaceRequest("open-ws", DialectType.POSTGRESQL, 1L, 2));
        wsService.uploadDdl("open-ws", "schema.sql", "CREATE TABLE items (id INT PRIMARY KEY);", null);

        RunEventBroadcaster broadcaster = new RunEventBroadcaster(null, runStore, _ -> {}, props, secrets);
        GenerationOrchestrator genOrch = new GenerationOrchestrator(wsService, runStore, broadcaster, props, secrets);
        CopyMaskOrchestrator maskOrch = new CopyMaskOrchestrator(wsService, runStore, broadcaster, props, secrets, authz);
        RunQuotaService quota = new RunQuotaService(runStore, new InMemoryDistributedLockStore(), props);
        GenerationJobService jobs = new GenerationJobService(
                wsService, runStore, auditStore, new FilesystemIdempotencyStore(artifacts), authz,
                broadcaster, genOrch, maskOrch, props, new SimpleMeterRegistry(), quota, secrets);
        RunApprovalService approvalSvc = new RunApprovalService(
                runStore, auditStore, authz, secRepo, quota, jobs, broadcaster, secrets, props);
        RunApprovalController controller = new RunApprovalController(approvalSvc, quota, authz);

        try {
            // Literal password with SecretCipher disabled MUST fail closed
            ApiDtos.CopyMaskRequest literalPwdMask = new ApiDtos.CopyMaskRequest(
                    null, "jdbc:postgresql://127.0.0.1:5432/src", "sa", "PlaintextSecret!", DialectType.GENERIC,
                    null, null, null, null, false, false, null, false, true,
                    List.of(ExportFormat.SQL), 1L, null, 10, 10, 1, null, null, null, null, null, null,
                    null, false, false, null, false, null, null, null, true, "test", null);
            assertThatThrownBy(() -> jobs.startCopyAndMaskAsync("open-ws", literalPwdMask))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("SDG_ENCRYPTION_KEY");

            // Named secret reference (env:/vault:/rds-iam:) IS allowed without SecretCipher
            ApiDtos.CopyMaskRequest refPwdMask = new ApiDtos.CopyMaskRequest(
                    null, "jdbc:postgresql://127.0.0.1:5432/src", "sa", "env:SDG_DB_PASS", DialectType.GENERIC,
                    null, null, null, null, false, false, null, false, true,
                    List.of(ExportFormat.SQL), 1L, null, 10, 10, 1, null, null, null, null, null, null,
                    null, false, false, null, false, null, null, null, true, "named-ref", null);
            ApiDtos.RunStatusResponse pendingRef = jobs.startCopyAndMaskAsync("open-ws", refPwdMask);
            assertThat(pendingRef.status()).isEqualTo("APPROVAL_PENDING");

            // OPEN mode self-approval blocked with 403 unless allowSelfApprovalInNoneMode=true
            assertThatThrownBy(() -> controller.approveRun(pendingRef.runId(), new OpsDtos.ApproveRunRequest("self")))
                    .isInstanceOf(SecurityException.class);
            assertThat(controller.listPendingApprovals("open-ws")).hasSize(1);
            assertThat(controller.getProjectQuotas("open-ws").projectActiveRuns()).isZero();

            // Cancel vs reject paths & missing runId
            ApiDtos.RunStatusResponse rejected = controller.rejectRun(pendingRef.runId(), null);
            assertThat(rejected.status()).isEqualTo("REJECTED");
            assertThat(rejected.rejectionReason()).contains("Rejected by");
            assertThatThrownBy(() -> controller.rejectRun(pendingRef.runId(), new OpsDtos.RejectRunRequest("again")))
                    .isInstanceOf(ResponseStatusException.class);
        } finally {
            jobs.shutdown();
            broadcaster.shutdown();
        }
    }

    @Test
    void deferredPayloadCodecEncryptsJdbcTargetsAndCopyMaskSecretsWithFailClosedDecryption() {
        SecretCipher cipher = SecretCipher.fromKeyMaterial("codec-passphrase-123");
        DeferredRunPayloadCodec codec = new DeferredRunPayloadCodec(cipher);

        Map<String, ApiDtos.JdbcTargetSpec> targets = new LinkedHashMap<>();
        targets.put("primary", new ApiDtos.JdbcTargetSpec(
                "jdbc:postgresql://127.0.0.1:5432/app", "u1", "LitTargetPwd!",
                JdbcBatchExporter.LoadMode.APPEND, false, null, false, false));
        targets.put("skipped", null);
        ApiDtos.GenerateRequest genReq = new ApiDtos.GenerateRequest(
                List.of(ExportFormat.SQL), null, "jdbc:postgresql://127.0.0.1:5432/app", "u1", "env:DB_PW",
                null, null, null, null, targets, null, null, null, null, null, null, null, null, null, null,
                null, true, "Needs review");
        String encodedGen = codec.encodeGeneration("run-codec-1", genReq);
        assertThat(encodedGen).contains(SecretCipher.PREFIX_V2).doesNotContain("LitTargetPwd!");
        DeferredRunPayloadCodec.DeferredEnvelope decodedGen = codec.decode("run-codec-1", encodedGen);
        assertThat(decodedGen.generateRequest().jdbcTargets().get("primary").password()).isEqualTo("LitTargetPwd!");
        assertThat(decodedGen.generateRequest().jdbcTargets().get("skipped")).isNull();
        assertThat(decodedGen.generateRequest().password()).isEqualTo("env:DB_PW");

        ApiDtos.CopyMaskRequest cmReq = new ApiDtos.CopyMaskRequest(
                null, "jdbc:postgresql://127.0.0.1:5432/src", "srcu", "SrcPass!", DialectType.POSTGRESQL,
                "jdbc:postgresql://127.0.0.1:5432/dst", "dstu", "vault:secret/data/db#pw", null, false, false,
                null, false, true, List.of(ExportFormat.SQL), 1L, "MaskSecretKey!", 100, 50, 1,
                null, null, null, null, null, null, null, false, false, null, false, null, null, null,
                true, "Copy mask prod", 30);
        String encodedCm = codec.encodeCopyMask("run-codec-2", cmReq);
        assertThat(encodedCm).doesNotContain("SrcPass!").doesNotContain("MaskSecretKey!");
        DeferredRunPayloadCodec.DeferredEnvelope decodedCm = codec.decode("run-codec-2", encodedCm);
        assertThat(decodedCm.copyMaskRequest().sourcePassword()).isEqualTo("SrcPass!");
        assertThat(decodedCm.copyMaskRequest().targetPassword()).isEqualTo("vault:secret/data/db#pw");
        assertThat(decodedCm.copyMaskRequest().maskSecret()).isEqualTo("MaskSecretKey!");

        DeferredRunPayloadCodec noopCodec = new DeferredRunPayloadCodec(SecretCipher.noop());
        assertThatThrownBy(() -> noopCodec.decode("run-codec-2", encodedCm))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("SDG_ENCRYPTION_KEY");
        assertThatThrownBy(() -> noopCodec.decode("run-codec-2", " "))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> noopCodec.decode("run-codec-2", "{\"kind\":\"UNKNOWN\"}"))
                .isInstanceOf(IllegalStateException.class);

        // Policy triggers: requiredForProd, requiredForCopyMask, protectedHostPatterns, allowProdOverride
        SdgProperties prodApprovalProps = createProps(tempDir.resolve("pol"), "", "none", null, 1, 1, 1, true);
        prodApprovalProps = new SdgProperties(
                "SDG", prodApprovalProps.workspacesDir(), prodApprovalProps.driversDir(),
                prodApprovalProps.outputDir(), prodApprovalProps.runsDir(), prodApprovalProps.examplesDir(),
                true, false, false, true, List.of(), 1, 120, "filesystem",
                prodApprovalProps.metaDb(), prodApprovalProps.auth(), prodApprovalProps.rateLimit(),
                null, null, "", false, SdgProperties.KmsProperties.defaults(),
                SdgProperties.AuditProperties.defaults(), SdgProperties.RetentionProperties.defaults(),
                SdgProperties.QuotaProperties.defaults(), new SdgProperties.ApprovalProperties(true, true, 72, true));
        ProjectConfig cfg = new ProjectConfig();
        cfg.setProtectedHostPatterns(List.of(".*prod-db\\.corp.*"));
        ApiDtos.GenerateRequest prodHostGen = new ApiDtos.GenerateRequest(
                List.of(ExportFormat.SQL), null, "jdbc:postgresql://prod-db.corp:5432/app", "u", null,
                null, false, null, null, targets, null, null, null, null, null, null, null, null, null, null,
                null, false, null);
        assertThat(DeferredRunPayloadCodec.isApprovalRequiredForGeneration(prodApprovalProps, cfg, prodHostGen)).isTrue();
        ApiDtos.GenerateRequest targetOverrideGen = new ApiDtos.GenerateRequest(
                List.of(ExportFormat.SQL), null, null, null, null,
                null, false, null, null, Map.of("prod", new ApiDtos.JdbcTargetSpec(
                        "jdbc:postgresql://dev:5432/app", "u", null, null, true, null, false, false)),
                null, null, null, null, null, null, null, null, null, null, null, false, null);
        assertThat(DeferredRunPayloadCodec.isApprovalRequiredForGeneration(prodApprovalProps, cfg, targetOverrideGen)).isTrue();
        assertThat(DeferredRunPayloadCodec.isApprovalRequiredForCopyMask(prodApprovalProps, cfg, cmReq)).isTrue();
    }

    @Test
    void concurrentApproveAtQuotaOneReturns409AndAuditFailureImmediatelyMarksFailed() throws Exception {
        Path fsRoot = tempDir.resolve("conc-and-audit-fail");
        SdgProperties props = createProps(fsRoot, "", "oidc", null, 4, 1, 4, false);
        FilesystemArtifactStore artifacts = new FilesystemArtifactStore(props);
        FilesystemRunStore runStore = new FilesystemRunStore(artifacts);
        LoggingAuditStore auditStore = new LoggingAuditStore();
        InMemorySecurityRepository secRepo = new InMemorySecurityRepository();
        AuthorizationService authz = new AuthorizationService(props, secRepo, auditStore);
        ServerSecretService secrets = new ServerSecretService(props);
        WorkspaceService wsService = new WorkspaceService(
                props, new FilesystemWorkspaceStore(props), auditStore, secRepo, authz,
                new LiveDatabaseService(secrets), new DriverManagementService(props), _ -> {});
        SdgPrincipal admin1 = principal("u-adm-1", "adm1@corp.example", true);
        SdgPrincipal admin2 = principal("u-adm-2", "adm2@corp.example", true);
        setPrincipal(admin1);
        wsService.createWorkspace(new ApiDtos.CreateWorkspaceRequest("q1-proj", DialectType.POSTGRESQL, 1L, 2));
        wsService.uploadDdl("q1-proj", "schema.sql", "CREATE TABLE t (id INT PRIMARY KEY);", null);

        RunEventBroadcaster broadcaster = new RunEventBroadcaster(null, runStore, _ -> {}, props, secrets);
        GenerationOrchestrator genOrch = new GenerationOrchestrator(wsService, runStore, broadcaster, props, secrets);
        CopyMaskOrchestrator maskOrch = new CopyMaskOrchestrator(wsService, runStore, broadcaster, props, secrets, authz);
        RunQuotaService quota = new RunQuotaService(runStore, new InMemoryDistributedLockStore(), props);
        GenerationJobService jobs = new GenerationJobService(
                wsService, runStore, auditStore, new FilesystemIdempotencyStore(artifacts), authz,
                broadcaster, genOrch, maskOrch, props, new SimpleMeterRegistry(), quota, secrets);
        RunApprovalService approvalSvc = new RunApprovalService(
                runStore, auditStore, authz, secRepo, quota, jobs, broadcaster, secrets, props);

        try {
            RunRecord pending = new RunRecord("run-race-1", "q1-proj", List.of(ExportFormat.SQL),
                    runStore.allocateOutputDir("q1-proj", "run-race-1"));
            pending.setStatus("APPROVAL_PENDING");
            pending.setRequestedByUserId("u-req");
            pending.setTriggeredBy("req@corp.example");
            pending.setDeferredRequestJson(new DeferredRunPayloadCodec(SecretCipher.noop())
                    .encodeGeneration("run-race-1", ApiDtos.GenerateRequest.empty()));
            runStore.register(pending);

            CountDownLatch ready = new CountDownLatch(2);
            CountDownLatch go = new CountDownLatch(1);
            List<Throwable> errors = new CopyOnWriteArrayList<>();
            List<String> okStatuses = new CopyOnWriteArrayList<>();
            try (var pool = Executors.newFixedThreadPool(2)) {
                for (SdgPrincipal p : List.of(admin1, admin2)) {
                    pool.submit(() -> {
                        setPrincipal(p);
                        ready.countDown();
                        go.await();
                        try {
                            okStatuses.add(approvalSvc.approveRun("run-race-1", "race").status());
                        } catch (Throwable t) {
                            errors.add(t);
                        } finally {
                            SecurityContextHolder.clearContext();
                        }
                        return null;
                    });
                }
                assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
                go.countDown();
                pool.shutdown();
                assertThat(pool.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
            }
            assertThat(okStatuses).hasSize(1);
            assertThat(errors).hasSize(1).first()
                    .isInstanceOf(ResponseStatusException.class)
                    .extracting(e -> ((ResponseStatusException) e).getStatusCode())
                    .isEqualTo(HttpStatus.CONFLICT);
            long waitEnd = System.currentTimeMillis() + 5000L;
            while (System.currentTimeMillis() < waitEnd && runStore.countActiveRuns("q1-proj") > 0) {
                Thread.sleep(20L);
            }

            // Fail-closed audit exception during approveRun must NOT leak PENDING quota slot
            dev.sdg.server.storage.AuditStore failingAudit = new LoggingAuditStore() {
                @Override
                public void record(String actorId, String actorEmail, String action,
                                   String projectName, String targetEnv, Map<String, Object> meta) {
                    if ("RUN_APPROVED".equals(action)) {
                        throw new AuditPersistenceException("Audit write failed", new RuntimeException("io"));
                    }
                }
            };
            RunApprovalService failApprovalSvc = new RunApprovalService(
                    runStore, failingAudit, authz, secRepo, quota, jobs, broadcaster, secrets, props);
            RunRecord failPending = new RunRecord("run-audit-fail-1", "q1-proj", List.of(ExportFormat.SQL),
                    runStore.allocateOutputDir("q1-proj", "run-audit-fail-1"));
            failPending.setStatus("APPROVAL_PENDING");
            failPending.setRequestedByUserId("u-req");
            failPending.setTriggeredBy("req@corp.example");
            failPending.setDeferredRequestJson(new DeferredRunPayloadCodec(SecretCipher.noop())
                    .encodeGeneration("run-audit-fail-1", ApiDtos.GenerateRequest.empty()));
            runStore.register(failPending);

            setPrincipal(admin1);
            assertThatThrownBy(() -> failApprovalSvc.approveRun("run-audit-fail-1", "go"))
                    .isInstanceOf(dev.sdg.server.storage.AuditStore.AuditPersistenceException.class);
            assertThat(runStore.findById("run-audit-fail-1")).get()
                    .extracting(RunRecord::status).isEqualTo("FAILED");
            assertThat(runStore.countActiveRuns("q1-proj")).isZero();
        } finally {
            jobs.shutdown();
            broadcaster.shutdown();
        }
    }

    private static void setPrincipal(SdgPrincipal p) {
        SecurityContextHolder.getContext().setAuthentication(new SdgPrincipalAuthenticationToken(p));
    }

    private static SdgPrincipal principal(String userId, String email, boolean appAdmin) {
        return new SdgPrincipal(userId, "https://idp.example", userId, email, email,
                appAdmin, Set.of(), SdgPrincipal.AuthMethod.OIDC_SESSION, null, null);
    }

    private static SdgPrincipal apiTokenPrincipal(String tokenId, String name, String scope, ProjectRole role) {
        return new SdgPrincipal("token:" + tokenId, "sdg-api-token", tokenId,
                "token:" + name + "@sdg.local", "API Token", false, Set.of(),
                SdgPrincipal.AuthMethod.API_TOKEN, scope, role);
    }

    private static SdgProperties createProps(
            Path root, String dbUrl, String authMode, SdgProperties.SecretProperties secretProps,
            int maxConcurrent, int maxPerProject, int maxCluster, boolean allowSelfInNone
    ) {
        SdgProperties.MetaDbProperties meta = new SdgProperties.MetaDbProperties(
                dbUrl, dbUrl.isEmpty() ? "" : "sa", "", "", "", "auto", 5);
        SdgProperties.AuthProperties auth = new SdgProperties.AuthProperties(authMode, null);
        return new SdgProperties(
                "SDG", root.resolve("ws").toString(), root.resolve("drv").toString(),
                root.resolve("out").toString(), root.resolve("runs").toString(), root.resolve("ex").toString(),
                true, false, false, true, List.of(), maxConcurrent, 120,
                dbUrl.isEmpty() ? "filesystem" : "database", meta, auth,
                new SdgProperties.RateLimitProperties(false, 600, 1200, 1800),
                null, secretProps, "", false,
                SdgProperties.KmsProperties.defaults(),
                SdgProperties.AuditProperties.defaults(),
                SdgProperties.RetentionProperties.defaults(),
                new SdgProperties.QuotaProperties(maxPerProject, maxCluster),
                new SdgProperties.ApprovalProperties(false, false, 72, allowSelfInNone)
        );
    }
}
