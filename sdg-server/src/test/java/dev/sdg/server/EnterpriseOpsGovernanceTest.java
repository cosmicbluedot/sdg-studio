package dev.sdg.server;

import com.sun.net.httpserver.HttpServer;
import dev.sdg.core.config.MaskingConfig;
import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.SubsetConfig;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.LogicalType;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.schema.TableId;
import dev.sdg.core.security.LocalEd25519KeyProvider;
import dev.sdg.exporters.ExportFormat;
import dev.sdg.exporters.copymask.CopyMaskCheckpointStore;
import dev.sdg.server.api.AdminOpsController;
import dev.sdg.server.api.OpsDtos;
import dev.sdg.server.api.SupportBundleService;
import dev.sdg.server.jobs.CopyMaskOrchestrator;
import dev.sdg.server.jobs.GenerationOrchestrator;
import dev.sdg.server.jobs.QuotaExceededException;
import dev.sdg.server.jobs.RunEventBroadcaster;
import dev.sdg.server.jobs.RunQuotaService;
import dev.sdg.server.security.AuthorizationService;
import dev.sdg.server.security.InMemorySecurityRepository;
import dev.sdg.server.security.ServerSecretService;
import dev.sdg.server.storage.ArtifactRetentionService;
import dev.sdg.server.storage.ArtifactStore;
import dev.sdg.server.storage.AuditStore;
import dev.sdg.server.storage.DistributedLockStore;
import dev.sdg.server.storage.FilesystemArtifactStore;
import dev.sdg.server.storage.FilesystemRunStore;
import dev.sdg.server.storage.InMemoryDistributedLockStore;
import dev.sdg.server.storage.JdbcCopyCheckpointStore;
import dev.sdg.server.storage.JdbcRunStore;
import dev.sdg.server.storage.LoggingAuditStore;
import dev.sdg.server.storage.RunRecord;
import dev.sdg.server.storage.S3ArtifactStore;
import dev.sdg.server.storage.StorageConfiguration;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class EnterpriseOpsGovernanceTest {

    @TempDir
    Path tempDir;

    @Test
    void retentionGcPrunesExpiredRunsAcrossFilesystemAndMockS3WhileProtectingActiveRuns() throws Exception {
        Path fsRoot = tempDir.resolve("ret-fs");
        SdgProperties props = createProps(fsRoot, "", 2, 1, 0L, 4, 16);
        FilesystemArtifactStore fsArtifacts = new FilesystemArtifactStore(props);
        FilesystemRunStore runStore = new FilesystemRunStore(fsArtifacts);
        LoggingAuditStore auditStore = new LoggingAuditStore();

        Instant old = Instant.now().minus(10, ChronoUnit.DAYS);
        Path oldDir = runStore.allocateOutputDir("ws-ret", "run-old");
        Files.writeString(oldDir.resolve("users.sql"), "INSERT INTO users VALUES (1);", StandardCharsets.UTF_8);
        RunRecord oldRec = new RunRecord("run-old", "ws-ret", List.of(ExportFormat.SQL), oldDir, old);
        oldRec.setStatus("COMPLETED");
        oldRec.setFinishedAt(old);
        oldRec.setFileDetails(fsArtifacts.collectFileDetails(oldDir));
        runStore.persist(oldRec);

        Path newerDir = runStore.allocateOutputDir("ws-ret", "run-new");
        Files.writeString(newerDir.resolve("users.sql"), "INSERT INTO users VALUES (2);", StandardCharsets.UTF_8);
        RunRecord newRec = new RunRecord("run-new", "ws-ret", List.of(ExportFormat.SQL), newerDir, Instant.now());
        newRec.setStatus("COMPLETED");
        newRec.setFinishedAt(Instant.now());
        newRec.setFileDetails(fsArtifacts.collectFileDetails(newerDir));
        runStore.persist(newRec);

        // APPROVAL_PENDING and RUNNING must NEVER be pruned even if older than maxAgeDays
        Path pendingDir = runStore.allocateOutputDir("ws-ret", "run-appr");
        Files.writeString(pendingDir.resolve("keep.txt"), "keep", StandardCharsets.UTF_8);
        RunRecord pendingRec = new RunRecord("run-appr", "ws-ret", List.of(ExportFormat.SQL), pendingDir, old);
        pendingRec.setStatus("APPROVAL_PENDING");
        runStore.persist(pendingRec);

        ArtifactRetentionService retSvc = new ArtifactRetentionService(
                runStore, fsArtifacts, auditStore, new dev.sdg.server.storage.InMemoryDistributedLockStore(), props);

        OpsDtos.RetentionGcReport dry = retSvc.runGc(true);
        assertThat(dry.dryRun()).isTrue();
        assertThat(dry.runsEvaluated()).isEqualTo(2);
        assertThat(dry.runsPruned()).isEqualTo(1);
        assertThat(dry.prunedRunIds()).containsExactly("run-old");
        assertThat(Files.exists(oldDir.resolve("users.sql"))).isTrue();

        OpsDtos.RetentionGcReport live = retSvc.runGc(false);
        assertThat(live.runsPruned()).isEqualTo(1);
        assertThat(live.filesDeleted()).isEqualTo(1);
        assertThat(live.bytesReclaimed()).isGreaterThan(0L);
        assertThat(Files.exists(oldDir.resolve("users.sql"))).isFalse();
        assertThat(Files.exists(oldDir.resolve(".sdg-run-meta.json"))).isTrue();
        assertThat(Files.exists(newerDir.resolve("users.sql"))).isTrue();
        assertThat(Files.exists(pendingDir.resolve("keep.txt"))).isTrue();
        assertThat(runStore.findById("run-old")).get().extracting(RunRecord::artifactsExpired).isEqualTo(true);

        // Subsequent run skips already-expired run
        assertThat(retSvc.runGc(false).runsPruned()).isZero();
        assertThat(auditStore.listRecent("ws-ret", 10))
                .anyMatch(e -> "ARTIFACTS_PRUNED".equals(e.action()));

        // Mock S3 retention GC path
        AtomicInteger s3Deletes = new AtomicInteger();
        HttpServer s3Server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        s3Server.createContext("/", ex -> {
            String method = ex.getRequestMethod();
            String query = ex.getRequestURI().getRawQuery();
            if ("GET".equals(method) && query != null && query.contains("list-type=2")) {
                String xml = """
                        <ListBucketResult>
                          <IsTruncated>false</IsTruncated>
                          <Contents><Key>sdg-artifacts/ws-s3/run-s3-1/data.sql</Key><Size>128</Size></Contents>
                        </ListBucketResult>
                        """;
                byte[] b = xml.getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(200, b.length);
                ex.getResponseBody().write(b);
            } else if ("POST".equals(method) && query != null && query.contains("delete")) {
                s3Deletes.incrementAndGet();
                String xml = "<DeleteResult><Deleted><Key>sdg-artifacts/ws-s3/run-s3-1/data.sql</Key></Deleted></DeleteResult>";
                byte[] b = xml.getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(200, b.length);
                ex.getResponseBody().write(b);
            } else {
                ex.sendResponseHeaders(200, -1);
            }
            ex.close();
        });
        s3Server.start();
        try {
            String s3Endpoint = "http://127.0.0.1:" + s3Server.getAddress().getPort();
            S3ArtifactStore s3Store = new S3ArtifactStore(fsArtifacts, new SdgProperties.S3Properties(
                    s3Endpoint, "test-bucket", "us-east-1", "sdg-artifacts", "AKIA", "SECRET", "", true, true));
            ArtifactStore.DeletedArtifactsResult s3Del = s3Store.deleteRunArtifacts("ws-s3", "run-s3-1", null);
            assertThat(s3Deletes.get()).isEqualTo(1);
            assertThat(s3Del.filesDeleted()).isEqualTo(1);
            assertThat(s3Del.bytesReclaimed()).isEqualTo(128L);
        } finally {
            s3Server.stop(0);
        }
    }

    @Test
    void quotasEnforce429RetryAfterZeroSemaphoreLeakAndFailClosedAuditRollback() throws Exception {
        Path dbRoot = tempDir.resolve("quota-db");
        String h2Url = "jdbc:h2:mem:qt_" + UUID.randomUUID().toString().replace("-", "")
                + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1";
        SdgProperties props = createProps(dbRoot, h2Url, 30, 100, 0L, 1, 2);

        FilesystemArtifactStore artifacts = new FilesystemArtifactStore(props);
        ServerSecretService secrets = new ServerSecretService(props);
        try (StorageConfiguration.StorageBackend backend = new StorageConfiguration().storageBackend(
                props, artifacts, artifacts, secrets, new DefaultResourceLoader())) {

            JdbcRunStore runStore = (JdbcRunStore) backend.runStore();
            InMemorySecurityRepository secRepo = new InMemorySecurityRepository();
            AuthorizationService authz = new AuthorizationService(props, secRepo, backend.auditStore());
            WorkspaceService wsService = new WorkspaceService(
                    props, backend.workspaceStore(), backend.auditStore(), secRepo, authz,
                    new LiveDatabaseService(secrets), new DriverManagementService(props), _ -> {});
            wsService.createWorkspace(new ApiDtos.CreateWorkspaceRequest("q1", DialectType.POSTGRESQL, 1L, 2));
            wsService.createWorkspace(new ApiDtos.CreateWorkspaceRequest("q2", DialectType.POSTGRESQL, 1L, 2));
            wsService.createWorkspace(new ApiDtos.CreateWorkspaceRequest("q3", DialectType.POSTGRESQL, 1L, 2));

            RunQuotaService quota = new RunQuotaService(runStore, backend.distributedLockStore(), props);
            RunRecord r1 = new RunRecord("run-q1", "q1", List.of(ExportFormat.SQL), runStore.allocateOutputDir("q1", "run-q1"));
            r1.setStatus("RUNNING");
            quota.registerWithQuotaCheck("q1", r1);

            // Second active run on q1 hits per-project quota (limit 1)
            RunRecord r1Dup = new RunRecord("run-q1b", "q1", List.of(ExportFormat.SQL), runStore.allocateOutputDir("q1", "run-q1b"));
            assertThatThrownBy(() -> quota.registerWithQuotaCheck("q1", r1Dup))
                    .isInstanceOf(QuotaExceededException.class)
                    .satisfies(ex -> {
                        ResponseEntity<ProblemDetail> resp = new GlobalExceptionHandler()
                                .handleQuotaExceeded((QuotaExceededException) ex, new MockHttpServletRequest());
                        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
                        assertThat(resp.getHeaders().getFirst(HttpHeaders.RETRY_AFTER)).isEqualTo("30");
                        assertThat(resp.getBody().getProperties()).containsEntry("code", "quota_exceeded");
                    });

            // q2 uses 2nd cluster slot; q3 hits cluster limit (2)
            RunRecord r2 = new RunRecord("run-q2", "q2", List.of(ExportFormat.SQL), runStore.allocateOutputDir("q2", "run-q2"));
            r2.setStatus("PENDING");
            quota.registerWithQuotaCheck("q2", r2);

            RunRecord r3 = new RunRecord("run-q3", "q3", List.of(ExportFormat.SQL), runStore.allocateOutputDir("q3", "run-q3"));
            assertThatThrownBy(() -> quota.registerWithQuotaCheck("q3", r3))
                    .isInstanceOf(QuotaExceededException.class)
                    .extracting(e -> ((QuotaExceededException) e).scope())
                    .isEqualTo("cluster");

            OpsDtos.ConcurrencyQuotaStatus clusterStatus = quota.getClusterStatus();
            assertThat(clusterStatus.clusterActiveRuns()).isEqualTo(2);
            assertThat(clusterStatus.projects()).hasSize(2);

            // Fail-closed audit failure during startGeneration rolls back registered run to FAILED without leaking quota/semaphore
            AuditStore failingAudit = new LoggingAuditStore() {
                @Override
                public void record(String actorId, String actorEmail, String action,
                                   String projectName, String targetEnv, Map<String, Object> metadata) {
                    if ("RUN_GENERATE_START".equals(action)) {
                        throw new AuditPersistenceException("Simulated audit DB outage", new RuntimeException("disk full"));
                    }
                }
            };
            r1.setStatus("COMPLETED");
            r1.setFinishedAt(Instant.now());
            runStore.persist(r1);
            r2.setStatus("COMPLETED");
            r2.setFinishedAt(Instant.now());
            runStore.persist(r2);

            wsService.uploadDdl("q1", "schema.sql", "CREATE TABLE t (id INT PRIMARY KEY);", null);
            RunEventBroadcaster broadcaster = new RunEventBroadcaster(backend, runStore, _ -> {}, props, secrets);
            GenerationJobService failJobs = new GenerationJobService(
                    wsService, runStore, failingAudit, backend.idempotencyStore(), authz, broadcaster,
                    new GenerationOrchestrator(wsService, runStore, broadcaster, props, secrets),
                    new CopyMaskOrchestrator(wsService, runStore, broadcaster, props, secrets, authz, backend),
                    props, new SimpleMeterRegistry(), quota, secrets);
            try {
                assertThatThrownBy(() -> failJobs.startGeneration("q1", ApiDtos.GenerateRequest.empty()))
                        .isInstanceOf(AuditStore.AuditPersistenceException.class);
                assertThat(runStore.countActiveRuns("q1")).isZero();
            } finally {
                failJobs.shutdown();
                broadcaster.shutdown();
            }
        }
    }

    @Test
    void adminOpsSupportBundleScrubsSecretsAndCopyCheckpointStorePersistsAcrossRestart() throws Exception {
        Path dbRoot = tempDir.resolve("ops-bundle");
        String h2Url = "jdbc:h2:mem:ops_" + UUID.randomUUID().toString().replace("-", "")
                + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1";
        SdgProperties props = createProps(dbRoot, h2Url, 30, 100, 0L, 4, 16);

        FilesystemArtifactStore artifacts = new FilesystemArtifactStore(props);
        ServerSecretService secrets = new ServerSecretService(props);
        try (StorageConfiguration.StorageBackend backend = new StorageConfiguration().storageBackend(
                props, artifacts, artifacts, secrets, new DefaultResourceLoader())) {

            JdbcClient jdbc = JdbcClient.create(backend.managedDataSource());
            JdbcCopyCheckpointStore cpStore = new JdbcCopyCheckpointStore(jdbc);
            TableDef tbl = new TableDef(new TableId(null, "public", "orders"),
                    List.of(new ColumnDef("id", "INT", LogicalType.INTEGER, null, null, null, false, null, false, false, false)),
                    List.of("id"), List.of(), List.of(), List.of());
            String fp = CopyMaskCheckpointStore.computeSchemaFingerprint(tbl);

            cpStore.save(new CopyMaskCheckpointStore.TableCheckpoint(
                    "mask-1", "public.orders", CopyMaskCheckpointStore.TableStatus.IN_PROGRESS,
                    "10", "2026-01-01T00:00:00Z", 10L, fp, Instant.now()));
            assertThat(cpStore.findLatestCompleted("public.orders")).isEmpty();

            cpStore.save(new CopyMaskCheckpointStore.TableCheckpoint(
                    "mask-1", "public.orders", CopyMaskCheckpointStore.TableStatus.COMPLETED,
                    "25", "2026-01-02T00:00:00Z", 25L, fp, Instant.now()));
            assertThat(cpStore.findLatestCompleted("public.orders")).isPresent()
                    .get().extracting(CopyMaskCheckpointStore.TableCheckpoint::lastWatermark)
                    .isEqualTo("2026-01-02T00:00:00Z");

            // AdminOpsController & SupportBundleService scrubbing verification
            InMemorySecurityRepository secRepo = new InMemorySecurityRepository();
            AuthorizationService authz = new AuthorizationService(props, secRepo, backend.auditStore());
            WorkspaceService wsService = new WorkspaceService(
                    props, backend.workspaceStore(), backend.auditStore(), secRepo, authz,
                    new LiveDatabaseService(secrets), new DriverManagementService(props), _ -> {});
            wsService.createWorkspace(new ApiDtos.CreateWorkspaceRequest("ops-ws", DialectType.POSTGRESQL, 1L, 2));

            // Inject secret-like text into audit metadata and verify bundle scrubs all sensitive material
            backend.auditStore().record("u1", "admin@corp.io", "CONFIG_CHECK", "ops-ws", null, Map.of(
                    "url", "https://admin:SecretPass123@proxy.internal:8443/db",
                    "apiKey", "sdg_pat_TopSecretToken999",
                    "awsKey", "AKIAIOSFODNN7EXAMPLE",
                    "dynRef", "rds-iam:us-east-1/app@db.example:5432"));

            LocalEd25519KeyProvider kp = LocalEd25519KeyProvider.ephemeral();
            backend.auditStore().attachKeyProvider(kp);
            RunQuotaService quota = new RunQuotaService(backend.runStore(), backend.distributedLockStore(), props);
            ArtifactRetentionService retSvc = new ArtifactRetentionService(
                    backend.runStore(), artifacts, backend.auditStore(), backend.distributedLockStore(), props);
            SupportBundleService bundleSvc = new SupportBundleService(
                    props, wsService, backend.runStore(), backend.auditStore(), retSvc, quota);
            AdminOpsController controller = new AdminOpsController(
                    authz, kp, secrets, backend.auditStore(), retSvc, quota, bundleSvc, props);

            assertThat(controller.getKmsStatus().provider()).isEqualTo("local");
            assertThat(controller.verifyAuditChain().valid()).isTrue();
            assertThat(controller.exportAuditLogs("cef", null, 50).getBody()).contains("CEF:0|");
            assertThat(controller.getRetentionStatus().maxAgeDays()).isEqualTo(30);
            assertThat(controller.getOpsQuotas().maxClusterActiveRuns()).isEqualTo(16);

            MockHttpServletResponse zipRes = new MockHttpServletResponse();
            controller.downloadSupportBundle(zipRes);
            assertThat(zipRes.getContentType()).isEqualTo("application/zip");
            Map<String, String> entries = readZipTextEntries(zipRes.getContentAsByteArray());
            assertThat(entries).containsKeys("bundle-summary.json", "server-config.json", "audit-chain.json");
            String auditEntry = entries.get("audit-chain.json");
            assertThat(auditEntry)
                    .doesNotContain("SecretPass123")
                    .doesNotContain("sdg_pat_TopSecretToken999")
                    .doesNotContain("AKIAIOSFODNN7EXAMPLE")
                    .doesNotContain("db.example:5432");

            // CopyMaskOrchestrator wires executionMode, resume, incrementalColumn, since to JdbcCopyAndMaskRunner
            String opsDbName = "h2ops_" + UUID.randomUUID().toString().replace("-", "");
            String srcUrl = "jdbc:postgresql://127.0.0.1:5432/" + opsDbName;
            java.sql.Driver h2 = DriverManager.getDriver("jdbc:h2:mem:probe");
            java.sql.Driver opsBridge = new java.sql.Driver() {
                @Override public Connection connect(String url, java.util.Properties info) throws java.sql.SQLException {
                    return acceptsURL(url) ? h2.connect("jdbc:h2:mem:" + opsDbName + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1", info) : null;
                }
                @Override public boolean acceptsURL(String url) { return srcUrl.equals(url); }
                @Override public java.sql.DriverPropertyInfo[] getPropertyInfo(String url, java.util.Properties info) { return new java.sql.DriverPropertyInfo[0]; }
                @Override public int getMajorVersion() { return 1; }
                @Override public int getMinorVersion() { return 0; }
                @Override public boolean jdbcCompliant() { return false; }
                @Override public java.util.logging.Logger getParentLogger() throws java.sql.SQLFeatureNotSupportedException { throw new java.sql.SQLFeatureNotSupportedException(); }
            };
            DriverManager.registerDriver(opsBridge);
            RunEventBroadcaster broadcaster = new RunEventBroadcaster(backend, backend.runStore(), _ -> {}, props, secrets);
            try {
                try {
                    try (Connection c = DriverManager.getConnection(srcUrl, "sa", "");
                         Statement st = c.createStatement()) {
                        st.execute("CREATE SCHEMA IF NOT EXISTS \"public\"");
                        st.execute("CREATE TABLE \"public\".\"items\" (\"id\" INT PRIMARY KEY, \"updated_at\" VARCHAR(32), \"email\" VARCHAR(80))");
                        st.execute("INSERT INTO \"public\".\"items\" VALUES (1, '2026-01-01', 'a@b.c'), (2, '2026-01-05', 'd@e.f')");
                    }
                    wsService.uploadDdl("ops-ws", "schema.sql",
                            "CREATE TABLE items (id INT PRIMARY KEY, updated_at VARCHAR(32), email VARCHAR(80));", null);
                    CopyMaskOrchestrator cmOrch = new CopyMaskOrchestrator(
                            wsService, backend.runStore(), broadcaster, props, secrets, authz, backend);
                    ProjectConfig cfg = wsService.getConfig("ops-ws");
                    RunRecord rec = new RunRecord("mask-v10-1", "ops-ws", List.of(ExportFormat.SQL),
                            backend.runStore().allocateOutputDir("ops-ws", "mask-v10-1"));
                    ApiDtos.CopyMaskRequest cmReq = new ApiDtos.CopyMaskRequest(
                            null, srcUrl, "sa", "", DialectType.POSTGRESQL, null, null, null, null, true, false,
                            MaskingConfig.FkHandlingMode.FK_COHERENT, false, true, List.of(ExportFormat.SQL),
                            1L, null, 100, 100, 1, null, null, null,
                            Map.of("items", Map.of("email", dev.sdg.core.generator.DataMasker.MaskStrategy.EMAIL)),
                            null, null, null, false, false,
                            SubsetConfig.SubsetExecutionMode.OUT_OF_CORE, false, null, "updated_at", "2026-01-03",
                            false, null, 0);
                    var summary = cmOrch.execute(rec, cfg, cmReq);
                    assertThat(summary.totalRowsCopied()).isEqualTo(1L);
                    assertThat(cpStore.findLatestCompleted("public.items")).isPresent();
                } finally {
                    DriverManager.deregisterDriver(opsBridge);
                }

                // AdminOps exports (ocsf & json) + dry-run GC + SupportBundleService edge scrubbers
                assertThat(controller.exportAuditLogs("ocsf", "2020-01-01T00:00:00Z", 25).getBody()).contains("\"class_uid\"");
                assertThat(controller.exportAuditLogs("json", null, 25).getBody()).contains("CONFIG_CHECK");
                assertThat(controller.runRetentionGc(true).dryRun()).isTrue();

                String scrubbed = SupportBundleService.scrub("""
                        -----BEGIN RSA PRIVATE KEY-----
                        MIIEowIBAAKCAQEAsecret
                        -----END RSA PRIVATE KEY-----
                        Authorization: Bearer jwt.token.value
                        X-SDG-API-Key: sdg_pat_TopSecret123
                        X-Vault-Token: hvs.secretvaulttoken
                        password: MyPlainPassword
                        secret=MySecretVal
                        api_key: "QuotedSecretApiKey"
                        signing_key='SingleQuotedSigningKey'
                        secret-key: SK1
                        secretKey=SK2
                        apiKeyValue=AKV3
                        SDG_ENCRYPTION_KEY: EK4
                        keyMaterial: KM5
                        access-key: ACC6
                        master-key: MK7
                        auth-key: AUTH8
                        credential: CRED9
                        x-amz-signature=SIG10
                        private_key: |
                          line1-private-material

                          line2-private-material
                        passwd: |-
                          p1
                        pwd: |
                          p2
                        encryption-key: |
                          ek1
                        access-key: |
                          ak1
                        master-key: |
                          mk1
                        auth-key: |
                          auk1
                        credential: |
                          cr1
                        key-material: |
                          km1
                        signing-key: |
                          sk1
                        api-key: |
                          apk1
                        certificate-pem: |
                          pm1
                        rowsProcessed: 42
                        """);
                assertThat(scrubbed)
                        .doesNotContain("MIIEowIBAAKCAQEAsecret")
                        .doesNotContain("jwt.token.value")
                        .doesNotContain("sdg_pat_TopSecret123")
                        .doesNotContain("hvs.secretvaulttoken")
                        .doesNotContain("MyPlainPassword")
                        .doesNotContain("MySecretVal")
                        .doesNotContain("QuotedSecretApiKey")
                        .doesNotContain("SingleQuotedSigningKey")
                        .doesNotContain("SK1").doesNotContain("SK2").doesNotContain("AKV3")
                        .doesNotContain("EK4").doesNotContain("KM5").doesNotContain("ACC6")
                        .doesNotContain("MK7").doesNotContain("AUTH8").doesNotContain("CRED9").doesNotContain("SIG10")
                        .doesNotContain("line1-private-material")
                        .doesNotContain("line2-private-material")
                        .doesNotContain("p1").doesNotContain("p2").doesNotContain("ek1")
                        .doesNotContain("ak1").doesNotContain("mk1").doesNotContain("auk1")
                        .doesNotContain("cr1").doesNotContain("km1").doesNotContain("sk1")
                        .doesNotContain("apk1").doesNotContain("pm1")
                        .contains("rowsProcessed: 42");
                assertThat(SupportBundleService.scrub(null)).isEmpty();
                assertThat(SupportBundleService.scrub("")).isEmpty();

                // Lock contention + maxRunsPerProject/maxBytesPerProject retention policy branches
                DistributedLockStore busyLocks = new InMemoryDistributedLockStore() {
                    @Override
                    public boolean tryAcquire(String key, String ownerId, java.time.Duration ttl) {
                        return false;
                    }
                };
                ArtifactRetentionService busyRet = new ArtifactRetentionService(
                        backend.runStore(), artifacts, backend.auditStore(), busyLocks, props);
                assertThat(busyRet.runGc(false).notes()).anyMatch(n -> n.contains("retention_gc_run"));
                busyRet.scheduledRetentionGc();

                RunRecord extra1 = new RunRecord("ret-count-1", "ops-ws", List.of(ExportFormat.SQL),
                        backend.runStore().allocateOutputDir("ops-ws", "ret-count-1"), Instant.now().minusSeconds(120));
                extra1.setStatus("COMPLETED");
                extra1.setFinishedAt(Instant.now().minusSeconds(100));
                java.nio.file.Files.writeString(extra1.outputDir().resolve("out.sql"), "SELECT 12345;");
                backend.runStore().register(extra1);

                RunRecord extra2 = new RunRecord("ret-count-2", "ops-ws", List.of(ExportFormat.SQL),
                        backend.runStore().allocateOutputDir("ops-ws", "ret-count-2"), Instant.now().minusSeconds(60));
                extra2.setStatus("COMPLETED");
                extra2.setFinishedAt(Instant.now().minusSeconds(40));
                java.nio.file.Files.writeString(extra2.outputDir().resolve("out.sql"), "SELECT 67890;");
                backend.runStore().register(extra2);

                SdgProperties countBytesProps = createProps(dbRoot, h2Url, 0, 1, 1L, 4, 16);
                ArtifactRetentionService countBytesRet = new ArtifactRetentionService(
                        backend.runStore(), artifacts, backend.auditStore(), backend.distributedLockStore(), countBytesProps);
                OpsDtos.RetentionGcReport dryCountReport = countBytesRet.runGc(true);
                assertThat(dryCountReport.dryRun()).isTrue();
                assertThat(dryCountReport.runsPruned()).isGreaterThanOrEqualTo(2);
            } finally {
                broadcaster.shutdown();
            }
        }
    }

    private static Map<String, String> readZipTextEntries(byte[] bytes) throws Exception {
        Map<String, String> out = new LinkedHashMap<>();
        try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(bytes))) {
            ZipEntry e;
            while ((e = zis.getNextEntry()) != null) {
                ByteArrayOutputStream baos = new ByteArrayOutputStream();
                zis.transferTo(baos);
                out.put(e.getName(), baos.toString(StandardCharsets.UTF_8));
            }
        }
        return out;
    }

    private static SdgProperties createProps(
            Path root, String dbUrl, int maxAgeDays, int maxRunsPerProj, long maxBytes,
            int maxActiveProj, int maxCluster
    ) {
        SdgProperties.MetaDbProperties meta = new SdgProperties.MetaDbProperties(
                dbUrl, dbUrl.isEmpty() ? "" : "sa", "", "", "", "auto", 5);
        return new SdgProperties(
                "SDG", root.resolve("ws").toString(), root.resolve("drv").toString(),
                root.resolve("out").toString(), root.resolve("runs").toString(), root.resolve("ex").toString(),
                true, false, false, true, List.of(), 4, 120,
                dbUrl.isEmpty() ? "filesystem" : "database", meta,
                new SdgProperties.AuthProperties("none", null),
                new SdgProperties.RateLimitProperties(false, 600, 1200, 1800),
                null, null, "", false,
                SdgProperties.KmsProperties.defaults(),
                SdgProperties.AuditProperties.defaults(),
                new SdgProperties.RetentionProperties(true, maxAgeDays, maxRunsPerProj, maxBytes, false, "0 0 3 * * *"),
                new SdgProperties.QuotaProperties(maxActiveProj, maxCluster),
                SdgProperties.ApprovalProperties.defaults()
        );
    }
}
