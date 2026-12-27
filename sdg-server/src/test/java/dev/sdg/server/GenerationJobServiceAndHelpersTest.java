package dev.sdg.server;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import dev.sdg.core.config.ColumnRuleConfig;
import dev.sdg.core.config.DataSourceConfig;
import dev.sdg.core.config.MaskingConfig;
import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.SmartRuleSuggester;
import dev.sdg.core.config.TableConfig;
import dev.sdg.core.config.TableMode;
import dev.sdg.core.config.ValidationIssue;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.generator.DataMasker;
import dev.sdg.core.generator.RunCancelledException;
import dev.sdg.exporters.BulkLoadMode;
import dev.sdg.exporters.ExportFormat;
import dev.sdg.exporters.JdbcBatchExporter;
import dev.sdg.exporters.JdbcCopyAndMaskRunner;
import dev.sdg.exporters.JdbcRunRollback;
import dev.sdg.server.jobs.CopyMaskOrchestrator;
import dev.sdg.server.jobs.GenerationOrchestrator;
import dev.sdg.server.jobs.RunEventBroadcaster;
import dev.sdg.server.security.AuthorizationService;
import dev.sdg.server.security.InMemorySecurityRepository;
import dev.sdg.server.security.ServerSecretService;
import dev.sdg.server.storage.ArtifactStore;
import dev.sdg.server.storage.FilesystemArtifactStore;
import dev.sdg.server.storage.FilesystemIdempotencyStore;
import dev.sdg.server.storage.FilesystemRunStore;
import dev.sdg.server.storage.FilesystemWorkspaceStore;
import dev.sdg.server.storage.LoggingAuditStore;
import dev.sdg.server.storage.OptimisticLockException;
import dev.sdg.server.storage.ProjectRevision;
import dev.sdg.server.storage.RunRecord;
import dev.sdg.server.storage.StorageConfiguration;
import dev.sdg.server.webhooks.SdgDomainEvent;
import dev.sdg.server.webhooks.WebhookModels;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.MDC;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.Status;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.DriverManager;
import java.sql.DriverPropertyInfo;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class GenerationJobServiceAndHelpersTest {

    private static final String CORE_DDL = """
            CREATE TABLE CUSTOMERS (
                ID INT PRIMARY KEY,
                EMAIL VARCHAR(120) NOT NULL,
                FULL_NAME VARCHAR(80) NOT NULL,
                STATUS VARCHAR(20) NOT NULL,
                MANAGER_ID INT NULL,
                CONSTRAINT FK_CUST_MGR FOREIGN KEY (MANAGER_ID) REFERENCES CUSTOMERS (ID)
            );
            CREATE TABLE ORDERS (
                ORDER_ID INT PRIMARY KEY,
                CUSTOMER_ID INT NOT NULL,
                AMOUNT DECIMAL(10, 2) NOT NULL,
                CONSTRAINT FK_ORD_CUST FOREIGN KEY (CUSTOMER_ID) REFERENCES CUSTOMERS (ID)
            );
            CREATE TABLE AUDIT_LOG (
                LOG_ID INT PRIMARY KEY,
                NOTE VARCHAR(100) NOT NULL
            );
            """;

    private static final String SIMPLE_DDL = """
            CREATE TABLE CUSTOMERS (
                ID INT PRIMARY KEY,
                EMAIL VARCHAR(120) NOT NULL,
                FULL_NAME VARCHAR(80) NOT NULL,
                STATUS VARCHAR(20) NOT NULL
            );
            CREATE TABLE ORDERS (
                ORDER_ID INT PRIMARY KEY,
                CUSTOMER_ID INT NOT NULL,
                AMOUNT DECIMAL(10, 2) NOT NULL,
                CONSTRAINT FK_ORD_CUST FOREIGN KEY (CUSTOMER_ID) REFERENCES CUSTOMERS (ID)
            );
            """;

    private static H2RootBridgeDriver bridgeDriver;

    @BeforeAll
    static void registerBridgeDriver() throws SQLException {
        Driver h2 = DriverManager.getDriver("jdbc:h2:mem:probe");
        bridgeDriver = new H2RootBridgeDriver(h2);
        DriverManager.registerDriver(bridgeDriver);
    }

    @AfterAll
    static void deregisterBridgeDriver() throws SQLException {
        if (bridgeDriver != null) {
            DriverManager.deregisterDriver(bridgeDriver);
            bridgeDriver = null;
        }
    }

    @TempDir
    Path tempDir;

    private SdgProperties props;
    private FilesystemWorkspaceStore wsStore;
    private FilesystemArtifactStore artifactStore;
    private FilesystemRunStore runStore;
    private FilesystemIdempotencyStore idempotencyStore;
    private LoggingAuditStore auditStore;
    private InMemorySecurityRepository secRepo;
    private AuthorizationService authz;
    private ServerSecretService secrets;
    private LiveDatabaseService liveDb;
    private DriverManagementService driverMgmt;
    private List<Object> domainEvents;
    private ApplicationEventPublisher eventPublisher;
    private WorkspaceService workspaceService;
    private RunEventBroadcaster broadcaster;
    private GenerationOrchestrator generationOrchestrator;
    private CopyMaskOrchestrator copyMaskOrchestrator;
    private SimpleMeterRegistry meters;
    private GenerationJobService jobService;

    @BeforeEach
    void setUp() throws Exception {
        props = createProps(tempDir, 4, true);
        wsStore = new FilesystemWorkspaceStore(props);
        artifactStore = new FilesystemArtifactStore(props);
        runStore = new FilesystemRunStore(artifactStore);
        idempotencyStore = new FilesystemIdempotencyStore(artifactStore);
        auditStore = new LoggingAuditStore();
        secRepo = new InMemorySecurityRepository();
        authz = new AuthorizationService(props, secRepo, auditStore);
        secrets = new ServerSecretService(props);
        liveDb = new LiveDatabaseService(secrets);
        driverMgmt = new DriverManagementService(props);
        domainEvents = new CopyOnWriteArrayList<>();
        eventPublisher = domainEvents::add;

        workspaceService = new WorkspaceService(
                props, wsStore, auditStore, secRepo, authz, liveDb, driverMgmt, eventPublisher
        );
        broadcaster = new RunEventBroadcaster(null, runStore, eventPublisher, props, secrets);
        generationOrchestrator = new GenerationOrchestrator(workspaceService, runStore, broadcaster, props, secrets);
        copyMaskOrchestrator = new CopyMaskOrchestrator(workspaceService, runStore, broadcaster, props, secrets);
        meters = new SimpleMeterRegistry();
        jobService = new GenerationJobService(
                workspaceService, runStore, auditStore, idempotencyStore, authz,
                broadcaster, generationOrchestrator, copyMaskOrchestrator, props, meters
        );

        workspaceService.createWorkspace(new ApiDtos.CreateWorkspaceRequest("job-ws", DialectType.GENERIC, 42L, 5));
        workspaceService.uploadDdl("job-ws", "schema.sql", SIMPLE_DDL, null);
    }

    @AfterEach
    void tearDown() {
        MDC.clear();
        if (jobService != null) {
            jobService.shutdown();
        }
        if (broadcaster != null) {
            broadcaster.shutdown();
        }
    }

    // -------------------------------------------------------------------------
    // GenerationJobService: execution, idempotency, artifacts, traversal, rollback
    // -------------------------------------------------------------------------

    @Test
    void generationIdempotencyReplayPayloadMismatchArtifactStreamingAndTraversalRejection() throws Exception {
        ApiDtos.GenerateRequest req1 = new ApiDtos.GenerateRequest(
                null, 99L, null, null, null, null, null, null, null, null,
                List.of("CUSTOMERS"), true, null, null, null
        );
        MDC.put(RequestIdFilter.MDC_KEY, "req-trace-42");
        ApiDtos.RunStatusResponse started = jobService.startGeneration("job-ws", req1, "idem-gen-1");
        MDC.remove(RequestIdFilter.MDC_KEY);

        assertThat(started.formats()).containsExactly(ExportFormat.SQL);

        // Wait for async virtual-thread execution to complete
        ApiDtos.RunStatusResponse completed = awaitTerminal(jobService, started.runId());
        assertThat(completed.status()).isEqualTo("COMPLETED");
        assertThat(completed.rowsEmitted()).isGreaterThan(0);
        assertThat(completed.exportedFiles()).isNotEmpty();

        // Same idempotency key + identical payload replays the authoritative run
        ApiDtos.RunStatusResponse replayed = jobService.startGeneration("job-ws", req1, "idem-gen-1");
        assertThat(replayed.runId()).isEqualTo(started.runId());
        assertThat(replayed.status()).isEqualTo("COMPLETED");

        // Same idempotency key + different payload -> 409 CONFLICT
        ApiDtos.GenerateRequest differentReq = new ApiDtos.GenerateRequest(
                List.of(ExportFormat.CSV), 777L, null, null, null, null, null, null, null, null,
                null, null, null, null, null
        );
        assertThatThrownBy(() -> jobService.startGeneration("job-ws", differentReq, "idem-gen-1"))
                .isInstanceOf(ResponseStatusException.class)
                .extracting(e -> ((ResponseStatusException) e).getStatusCode())
                .isEqualTo(HttpStatus.CONFLICT);

        // Two-arg overload works without idempotency key
        ApiDtos.RunStatusResponse second = jobService.startGeneration("job-ws", differentReq);
        ApiDtos.RunStatusResponse secondDone = awaitTerminal(jobService, second.runId());
        assertThat(secondDone.status()).isEqualTo("COMPLETED");

        // SSE subscriptions (both overloads)
        SseEmitter emitter1 = jobService.subscribe(started.runId());
        SseEmitter emitter2 = jobService.subscribe(started.runId(), "1");
        assertThat(emitter1).isNotNull();
        assertThat(emitter2).isNotNull();

        // File resolution, artifact streaming, and ZIP download
        String firstExported = completed.exportedFiles().getFirst();
        Path resolved = jobService.resolveArtifact(started.runId(), firstExported);
        assertThat(Files.isRegularFile(resolved)).isTrue();

        try (ArtifactStore.ArtifactStream stream = jobService.openArtifact(started.runId(), firstExported)) {
            assertThat(stream.contentLength()).isGreaterThan(0);
            String body = new String(stream.inputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertThat(body).isNotBlank();
        }

        ByteArrayOutputStream zipOut = new ByteArrayOutputStream();
        jobService.streamRunZip(started.runId(), zipOut);
        List<String> zipEntries = listZipEntries(zipOut.toByteArray());
        assertThat(zipEntries).isNotEmpty();

        // Path traversal rejected on both resolveArtifact and openArtifact
        assertThatThrownBy(() -> jobService.resolveArtifact(started.runId(), "../../etc/passwd"))
                .isInstanceOf(NoSuchElementException.class);
        assertThatThrownBy(() -> jobService.openArtifact(started.runId(), "../escape.sql"))
                .isInstanceOf(NoSuchElementException.class);

        // Listing runs filtered & unfiltered + CursorPage pagination
        List<ApiDtos.RunStatusResponse> wsRuns = jobService.listRuns("job-ws");
        List<ApiDtos.RunStatusResponse> allRuns = jobService.listRuns(null);
        assertThat(wsRuns).hasSizeGreaterThanOrEqualTo(2);
        assertThat(allRuns).hasSizeGreaterThanOrEqualTo(2);

        CursorPage<ApiDtos.RunStatusResponse> page1 = CursorPage.slice(wsRuns, null, 1);
        assertThat(page1.data()).hasSize(1);
        assertThat(page1.hasMore()).isTrue();
        assertThat(page1.nextCursor()).isNotBlank();

        CursorPage<ApiDtos.RunStatusResponse> page2 = CursorPage.slice(wsRuns, page1.nextCursor(), 1);
        assertThat(page2.data()).hasSize(1);
        assertThat(page2.data().getFirst().runId()).isNotEqualTo(page1.data().getFirst().runId());

        CursorPage<ApiDtos.RunStatusResponse> pastEnd = CursorPage.slice(wsRuns, CursorPage.encodeOffset(99), 10);
        assertThat(pastEnd.data()).isEmpty();
        assertThat(pastEnd.hasMore()).isFalse();

        assertThatThrownBy(() -> CursorPage.decodeOffset("not-valid-base64!!!"))
                .isInstanceOf(IllegalArgumentException.class);
        String badPrefix = java.util.Base64.getUrlEncoder().withoutPadding()
                .encodeToString("x:5".getBytes(StandardCharsets.UTF_8));
        assertThatThrownBy(() -> CursorPage.decodeOffset(badPrefix))
                .isInstanceOf(IllegalArgumentException.class);
        String negativeOffset = java.util.Base64.getUrlEncoder().withoutPadding()
                .encodeToString("o:-3".getBytes(StandardCharsets.UTF_8));
        assertThatThrownBy(() -> CursorPage.decodeOffset(negativeOffset))
                .isInstanceOf(IllegalArgumentException.class);

        // Missing run throws NoSuchElementException
        assertThatThrownBy(() -> jobService.getRun("run-does-not-exist"))
                .isInstanceOf(NoSuchElementException.class);

        // Cancelling terminal run is a no-op
        ApiDtos.RunStatusResponse stillDone = jobService.cancelRun(started.runId());
        assertThat(stillDone.status()).isEqualTo("COMPLETED");

        // Workspace cleanup removes runs
        jobService.removeRunsForWorkspace("job-ws");
        assertThat(jobService.listRuns("job-ws")).isEmpty();
    }

    @Test
    void concurrencyLimitRejectsWith429AndCancelPlusMaintenanceHandleActiveAndPendingRuns() throws Exception {
        SdgProperties singleSlotProps = createProps(tempDir.resolve("single"), 1, true);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        var externallyCancelled = new java.util.concurrent.atomic.AtomicBoolean(false);

        FilesystemArtifactStore localArtifacts = new FilesystemArtifactStore(singleSlotProps);
        FilesystemRunStore trackingRunStore = new FilesystemRunStore(localArtifacts) {
            @Override
            public boolean isCancelledExternally(String runId) {
                return externallyCancelled.get();
            }
        };
        GenerationOrchestrator blockingOrchestrator = new GenerationOrchestrator(
                workspaceService, trackingRunStore, broadcaster, singleSlotProps, secrets
        ) {
            @Override
            public void execute(RunRecord record, ProjectConfig cfg, ApiDtos.GenerateRequest req) {
                record.setStatus("RUNNING");
                entered.countDown();
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                if (record.isCancelRequested()) {
                    record.setStatus("CANCELLED");
                } else {
                    record.setStatus("COMPLETED");
                }
                record.setFinishedAt(Instant.now());
                trackingRunStore.persist(record);
                broadcaster.complete(record);
            }
        };

        GenerationJobService boundedService = new GenerationJobService(
                workspaceService, trackingRunStore, auditStore,
                new FilesystemIdempotencyStore(localArtifacts), authz,
                broadcaster, blockingOrchestrator, copyMaskOrchestrator, singleSlotProps, new SimpleMeterRegistry()
        );
        try {
            ApiDtos.GenerateRequest req = new ApiDtos.GenerateRequest(
                    List.of(ExportFormat.SQL), null, null, null, null, null, null,
                    null, null, null, null, null, null, null, null
            );
            ApiDtos.RunStatusResponse active = boundedService.startGeneration("job-ws", req);
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();

            // Second concurrent run hits Semaphore limit -> 429 TOO_MANY_REQUESTS
            assertThatThrownBy(() -> boundedService.startGeneration("job-ws", req))
                    .isInstanceOf(ResponseStatusException.class)
                    .extracting(e -> ((ResponseStatusException) e).getStatusCode())
                    .isEqualTo(HttpStatus.TOO_MANY_REQUESTS);

            // Maintenance heartbeat + external cancellation detection
            externallyCancelled.set(true);
            boundedService.maintainRunsAndIdempotency();

            // Cancel while RUNNING -> transitions to CANCELLING
            ApiDtos.RunStatusResponse cancelling = boundedService.cancelRun(active.runId());
            assertThat(cancelling.status()).isEqualTo("CANCELLING");

            release.countDown();
            ApiDtos.RunStatusResponse finished = awaitTerminal(boundedService, active.runId());
            assertThat(finished.status()).isEqualTo("CANCELLED");

            // Cancel a PENDING run transitions directly to CANCELLED
            RunRecord pending = new RunRecord(
                    "run-pending-1", "job-ws", List.of(ExportFormat.SQL),
                    trackingRunStore.allocateOutputDir("job-ws", "run-pending-1")
            );
            trackingRunStore.register(pending);
            ApiDtos.RunStatusResponse cancelledPending = boundedService.cancelRun("run-pending-1");
            assertThat(cancelledPending.status()).isEqualTo("CANCELLED");
            assertThat(cancelledPending.finishedAt()).isNotNull();
        } finally {
            release.countDown();
            boundedService.shutdown();
        }
    }

    @Test
    void jdbcGenerationRollbackAndCopyMaskSyncAsyncCancelAndFailurePaths() throws Exception {
        // 1. Real JDBC generation + surgical rollback via H2 bridge
        String genDbUrl = freshBridgeUrl("genrb");
        try (Connection c = DriverManager.getConnection(genDbUrl, "sa", "");
             Statement st = c.createStatement()) {
            st.execute(SIMPLE_DDL);
        }

        ApiDtos.GenerateRequest jdbcGenReq = new ApiDtos.GenerateRequest(
                List.of(ExportFormat.JDBC), 101L, genDbUrl, "sa", "",
                JdbcBatchExporter.LoadMode.APPEND, true, false, null, null,
                null, null, BulkLoadMode.JDBC_BATCH, false, false
        );
        ApiDtos.RunStatusResponse jdbcStarted = jobService.startGeneration("job-ws", jdbcGenReq);
        ApiDtos.RunStatusResponse jdbcDone = awaitTerminal(jobService, jdbcStarted.runId());
        assertThat(jdbcDone.status()).isEqualTo("COMPLETED");
        assertThat(jdbcDone.hasManifest()).isTrue();

        try (Connection c = DriverManager.getConnection(genDbUrl, "sa", "")) {
            assertThat(countRows(c, "CUSTOMERS")).isEqualTo(5);
        }

        JdbcRunRollback.RollbackResult rb = jobService.rollbackRun(
                jdbcStarted.runId(),
                new ApiDtos.RollbackRequest(genDbUrl, "sa", "", 100, null)
        );
        assertThat(rb.totalDeleted()).isGreaterThan(0);
        try (Connection c = DriverManager.getConnection(genDbUrl, "sa", "")) {
            assertThat(countRows(c, "CUSTOMERS")).isEqualTo(0);
            assertThat(countRows(c, "ORDERS")).isEqualTo(0);
        }

        // 2. Copy & Mask preview, sync run, and async run with idempotency via H2 bridge
        String srcUrl = freshBridgeUrl("cmsrc");
        String tgtUrl = freshBridgeUrl("cmtgt");
        seedSourceAndTarget(srcUrl, tgtUrl);

        Map<String, Map<String, DataMasker.MaskStrategy>> masks = Map.of(
                "CUSTOMERS", Map.of(
                        "EMAIL", DataMasker.MaskStrategy.EMAIL,
                        "FULL_NAME", DataMasker.MaskStrategy.FULL_NAME
                )
        );

        ApiDtos.CopyMaskPreviewRequest previewReq = new ApiDtos.CopyMaskPreviewRequest(
                null, srcUrl, "sa", "", DialectType.GENERIC, tgtUrl, "sa", "",
                MaskingConfig.FkHandlingMode.FK_COHERENT, 42L, "secret-key", 3,
                null, null, masks, null, null
        );
        JdbcCopyAndMaskRunner.DryRunPreview preview = jobService.previewCopyAndMask("job-ws", previewReq);
        assertThat(preview.tables()).isNotEmpty();

        ApiDtos.CopyMaskRequest syncReq = new ApiDtos.CopyMaskRequest(
                null, srcUrl, "sa", "", DialectType.GENERIC, tgtUrl, "sa", "",
                JdbcBatchExporter.LoadMode.CLEAN_AND_LOAD, true, false,
                MaskingConfig.FkHandlingMode.FK_COHERENT, false, true,
                List.of(ExportFormat.JDBC, ExportFormat.SQL), 42L, "secret-key",
                100, 50, 2, null, null, null, masks, null, null,
                BulkLoadMode.JDBC_BATCH, false, false
        );
        ApiDtos.CopyMaskResponse syncResp = jobService.runCopyAndMask("job-ws", syncReq);
        assertThat(syncResp.totalRowsCopied()).isEqualTo(5L);
        assertThat(syncResp.totalValuesMasked()).isGreaterThan(0L);
        assertThat(syncResp.piiLeakChecksFailed()).isZero();
        assertThat(syncResp.exportedFiles()).isNotEmpty();

        // Async copy-mask with idempotency replay + 409 conflict + 2-arg overload
        ApiDtos.CopyMaskRequest asyncReq = new ApiDtos.CopyMaskRequest(
                null, srcUrl, "sa", "", DialectType.GENERIC, null, null, null,
                null, true, false, MaskingConfig.FkHandlingMode.FK_COHERENT, false, true,
                null, 55L, "secret-key", 100, 50, 1, null, null, null, masks, null, null,
                BulkLoadMode.JDBC_BATCH, false, false
        );
        ApiDtos.RunStatusResponse asyncStarted = jobService.startCopyAndMaskAsync("job-ws", asyncReq, "idem-cm-1");
        ApiDtos.RunStatusResponse asyncDone = awaitTerminal(jobService, asyncStarted.runId());
        assertThat(asyncDone.status()).isEqualTo("COMPLETED");
        assertThat(asyncDone.copyMaskAudit()).isNotNull();

        ApiDtos.RunStatusResponse cmReplay = jobService.startCopyAndMaskAsync("job-ws", asyncReq, "idem-cm-1");
        assertThat(cmReplay.runId()).isEqualTo(asyncStarted.runId());

        ApiDtos.CopyMaskRequest asyncDifferent = new ApiDtos.CopyMaskRequest(
                null, srcUrl, "sa", "", DialectType.GENERIC, null, null, null,
                null, true, false, MaskingConfig.FkHandlingMode.IGNORE_FKS, false, true,
                List.of(ExportFormat.CSV), 88L, "secret-key", 100, 50, 1, null, null, null, masks, null, null,
                BulkLoadMode.JDBC_BATCH, false, false
        );
        assertThatThrownBy(() -> jobService.startCopyAndMaskAsync("job-ws", asyncDifferent, "idem-cm-1"))
                .isInstanceOf(ResponseStatusException.class)
                .extracting(e -> ((ResponseStatusException) e).getStatusCode())
                .isEqualTo(HttpStatus.CONFLICT);

        ApiDtos.RunStatusResponse twoArgAsync = jobService.startCopyAndMaskAsync("job-ws", asyncDifferent);
        assertThat(awaitTerminal(jobService, twoArgAsync.runId()).status()).isEqualTo("COMPLETED");

        // Async copy-mask CANCELLED and FAILED exception handlers
        CopyMaskOrchestrator failingOrch = new CopyMaskOrchestrator(workspaceService, runStore, broadcaster, props, secrets) {
            @Override
            public JdbcCopyAndMaskRunner.CopyMaskSummary execute(
                    RunRecord record, ProjectConfig cfg, ApiDtos.CopyMaskRequest req
            ) {
                if (req.seed() != null && req.seed() == 1L) {
                    throw new RunCancelledException();
                }
                throw new IllegalStateException("Connection failed password=MyLeakSecret123");
            }
        };
        GenerationJobService errorJobs = new GenerationJobService(
                workspaceService, runStore, auditStore, idempotencyStore, authz,
                broadcaster, generationOrchestrator, failingOrch, props, new SimpleMeterRegistry()
        );
        try {
            ApiDtos.CopyMaskRequest cancelReq = new ApiDtos.CopyMaskRequest(
                    null, srcUrl, "sa", "", DialectType.GENERIC, null, null, null,
                    null, true, false, MaskingConfig.FkHandlingMode.FK_COHERENT, false, true,
                    List.of(ExportFormat.SQL), 1L, null, 10, 10, 1, null, null, null, null, null, null,
                    null, false, false
            );
            ApiDtos.RunStatusResponse cancelledRun = awaitTerminal(errorJobs,
                    errorJobs.startCopyAndMaskAsync("job-ws", cancelReq).runId());
            assertThat(cancelledRun.status()).isEqualTo("CANCELLED");

            ApiDtos.CopyMaskRequest failReq = new ApiDtos.CopyMaskRequest(
                    null, srcUrl, "sa", "", DialectType.GENERIC, null, null, null,
                    null, true, false, MaskingConfig.FkHandlingMode.FK_COHERENT, false, true,
                    List.of(ExportFormat.SQL), 2L, null, 10, 10, 1, null, null, null, null, null, null,
                    null, false, false
            );
            ApiDtos.RunStatusResponse failedRun = awaitTerminal(errorJobs,
                    errorJobs.startCopyAndMaskAsync("job-ws", failReq).runId());
            assertThat(failedRun.status()).isEqualTo("FAILED");
            assertThat(failedRun.error()).contains("password=***").doesNotContain("MyLeakSecret123");
        } finally {
            errorJobs.shutdown();
        }
    }

    // -------------------------------------------------------------------------
    // WorkspaceFileAssetHelper & LiveDatabaseService: DDL/CSV, H2 introspection, profiling, redaction
    // -------------------------------------------------------------------------

    @Test
    void fileAssetsCsvHeadersFilenameSanitizationLiveIntrospectionProfilingAndCredentialRedaction() throws Exception {
        workspaceService.createWorkspace(new ApiDtos.CreateWorkspaceRequest("asset-ws", DialectType.GENERIC, 12L, 5));

        // Filename sanitization + DDL content retrieval + missing DDL error
        workspaceService.uploadDdl("asset-ws", "", SIMPLE_DDL, null);
        assertThat(workspaceService.getDdlContent("asset-ws", "schema.sql")).contains("CREATE TABLE CUSTOMERS");
        assertThatThrownBy(() -> workspaceService.getDdlContent("asset-ws", "missing.sql"))
                .isInstanceOf(NoSuchElementException.class);

        // Path traversal / absolute / backslash DDL paths are rejected; safe nested paths under ddls/ are preserved
        String extraTableDdl = "CREATE TABLE INVOICES (INV_ID INT PRIMARY KEY, TOTAL DECIMAL(10, 2));";
        assertThatThrownBy(() -> workspaceService.uploadDdl("asset-ws", "../../weird name/v2.sql", extraTableDdl, null))
                .isInstanceOf(SecurityException.class);
        ApiDtos.SchemaResponse drifted = workspaceService.uploadDdl("asset-ws", "sub dir/v2.sql", extraTableDdl, null);
        assertThat(drifted.diff()).isNotNull();
        assertThat(drifted.diff().addedTables()).isNotEmpty();
        assertThat(domainEvents)
                .filteredOn(e -> e instanceof SdgDomainEvent de && WebhookModels.EVENT_SCHEMA_DRIFT.equals(de.eventType()))
                .isNotEmpty();

        // Seed CSV upload & header reading (rows, header-only with quotes, empty, missing)
        String seedName = workspaceService.uploadSeedFile("asset-ws", "my data/users.csv",
                "id,email,region\n1,a@example.com,US\n2,b@example.com,EU\n");
        assertThat(seedName).isEqualTo("users.csv");
        assertThat(workspaceService.readCsvHeaders("asset-ws", "users.csv")).containsExactly("id", "email", "region");

        workspaceService.uploadSeedFile("asset-ws", "headers-only.csv", "\"code\", \"label\", \"\"\n");
        assertThat(workspaceService.readCsvHeaders("asset-ws", "headers-only.csv")).containsExactly("code", "label");

        workspaceService.uploadSeedFile("asset-ws", "empty.csv", "");
        assertThat(workspaceService.readCsvHeaders("asset-ws", "empty.csv")).isEmpty();
        assertThat(workspaceService.readCsvHeaders("asset-ws", "does-not-exist.csv")).isEmpty();

        // Live H2 bridge database for introspection, profiling, discovery & dependency resolution
        String liveUrlPlain = freshBridgeUrl("liveasset");
        String liveUrlWithPassword = liveUrlPlain + "?password=UltraSecretDbPassword";
        try (Connection c = DriverManager.getConnection(liveUrlPlain, "sa", "");
             Statement st = c.createStatement()) {
            st.execute(SIMPLE_DDL);
            st.execute("INSERT INTO CUSTOMERS VALUES (1, 'alice@acme.io', 'Alice', 'ACTIVE')");
            st.execute("INSERT INTO CUSTOMERS VALUES (2, 'bob@acme.io', 'Bob', 'PENDING')");
            st.execute("INSERT INTO ORDERS VALUES (10, 1, 99.50)");
            st.execute("INSERT INTO ORDERS VALUES (11, 2, 42.00)");
        }

        // LiveDatabaseService probes
        ApiDtos.DbTestResponse okTest = workspaceService.testConnection(
                new ApiDtos.DbConnectionRequest(liveUrlPlain, "sa", "", DialectType.GENERIC, null, null, null));
        assertThat(okTest.connected()).isTrue();
        assertThat(okTest.productName()).containsIgnoringCase("H2");

        ApiDtos.DbTestResponse badTest = workspaceService.testConnection(
                new ApiDtos.DbConnectionRequest("jdbc:sqlite:/tmp/nope", "sa", "", DialectType.GENERIC, null, null, null));
        assertThat(badTest.connected()).isFalse();
        assertThat(badTest.error()).isNotBlank();

        ApiDtos.DbDiscoverResponse schemas = workspaceService.discoverSchemas(
                new ApiDtos.DbConnectionRequest(liveUrlPlain, "sa", "", DialectType.GENERIC, null, null, null));
        assertThat(schemas.error()).isNull();
        assertThat(schemas.items()).contains("PUBLIC");

        ApiDtos.DbDiscoverResponse tables = workspaceService.discoverTables(
                new ApiDtos.DbConnectionRequest(liveUrlPlain, "sa", "", DialectType.GENERIC, List.of("PUBLIC"), null, null));
        assertThat(tables.error()).isNull();
        assertThat(tables.items()).anyMatch(t -> t.contains("CUSTOMERS")).anyMatch(t -> t.contains("ORDERS"));

        ApiDtos.ResolveDependenciesResponse depsUp = workspaceService.resolveTableDependencies(
                new ApiDtos.ResolveDependenciesRequest(
                        liveUrlPlain, "sa", "", DialectType.GENERIC, List.of("PUBLIC"),
                        List.of("PUBLIC.ORDERS"), true, false, 1
                ));
        assertThat(depsUp.error()).isNull();
        assertThat(depsUp.addedParents()).anyMatch(t -> t.contains("CUSTOMERS"));

        ApiDtos.ResolveDependenciesResponse depsDown = workspaceService.resolveTableDependencies(
                new ApiDtos.ResolveDependenciesRequest(
                        liveUrlPlain, "sa", "", DialectType.GENERIC, List.of("PUBLIC"),
                        List.of("PUBLIC.CUSTOMERS"), true, true, 2
                ));
        assertThat(depsDown.addedChildren()).anyMatch(t -> t.contains("ORDERS"));

        // Single-source live introspection & profiling
        ApiDtos.DbConnectionRequest singleReq = new ApiDtos.DbConnectionRequest(
                liveUrlWithPassword, "sa", "", DialectType.GENERIC, List.of("PUBLIC"), null, null);
        ApiDtos.SchemaResponse singleIntrospected = workspaceService.introspectLiveDb("asset-ws", singleReq);
        assertThat(singleIntrospected.tables()).hasSizeGreaterThanOrEqualTo(2);

        ProjectConfig profiledSingle = workspaceService.profileLiveDb("asset-ws", singleReq);
        assertThat(profiledSingle.getTables()).isNotEmpty();

        // Multi-datasource introspection & profiling + password redaction in saved DataSourceConfig
        workspaceService.addDataSource("asset-ws", new ApiDtos.AddDataSourceRequest("crm", "CRM DB", DialectType.GENERIC));
        ApiDtos.DbConnectionRequest dsReq = new ApiDtos.DbConnectionRequest(
                liveUrlWithPassword, "sa", "", DialectType.GENERIC,
                List.of("PUBLIC"), "crm", List.of("CUSTOMERS", "ORDERS"));
        ApiDtos.SchemaResponse dsIntrospected = workspaceService.introspectLiveDb("asset-ws", dsReq);
        assertThat(dsIntrospected.dataSources()).anySatisfy(ds -> {
            assertThat(ds.getId()).isEqualTo("crm");
            assertThat(ds.getJdbcUrl()).contains("password=***").doesNotContain("UltraSecretDbPassword");
            assertThat(ds.getSchemas()).containsExactly("PUBLIC");
            assertThat(ds.getIncludeTables()).containsExactly("CUSTOMERS", "ORDERS");
        });

        ProjectConfig profiledDs = workspaceService.profileLiveDb("asset-ws", dsReq);
        assertThat(profiledDs.findDataSource("crm")).isPresent();
        assertThat(profiledDs.findDataSource("crm").get().getJdbcUrl()).doesNotContain("UltraSecretDbPassword");

        // Unknown datasource id during DDL upload throws IllegalArgumentException
        assertThatThrownBy(() -> workspaceService.uploadDdl("asset-ws", "x.sql", SIMPLE_DDL, "no-such-ds"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("no-such-ds");
    }

    // -------------------------------------------------------------------------
    // WorkspaceSchemaConfigHelper, PreviewHelper, LifecycleHelper & DriverManagementService
    // -------------------------------------------------------------------------

    @Test
    void schemaConfigMultiDatasourceMappingsRevisionsQuickFixOptimisticLockAndPreviews() throws Exception {
        workspaceService.createWorkspace(new ApiDtos.CreateWorkspaceRequest("cfg-ws", DialectType.POSTGRESQL, 77L, 8));
        assertThat(workspaceService.getSchemaEpoch(null)).isZero();
        assertThat(workspaceService.getSchemaEpoch("cfg-ws")).isZero();

        workspaceService.uploadDdl("cfg-ws", "core.sql", CORE_DDL, null);
        assertThat(workspaceService.getSchemaEpoch("cfg-ws")).isGreaterThan(0L);

        // Configure a table rule BEFORE adding second data source to test automatic primary:: migration
        ProjectConfig cfg = workspaceService.getConfig("cfg-ws");
        TableConfig custCfg = new TableConfig();
        custCfg.setRows(20);
        ColumnRuleConfig emailRule = new ColumnRuleConfig();
        emailRule.setNullRate(0.30); // violates NOT NULL on EMAIL -> triggers QuickFix!
        custCfg.setColumns(new LinkedHashMap<>(Map.of("EMAIL", emailRule)));
        cfg.getTables().put("CUSTOMERS", custCfg);

        TableConfig skipAudit = new TableConfig();
        skipAudit.setMode(TableMode.SKIP);
        cfg.getTables().put("AUDIT_LOG", skipAudit);
        workspaceService.saveConfig("cfg-ws", cfg, 2, "Add customer rule");

        // Quick-fix validation + applyValidationFix
        List<ValidationIssue> issues = workspaceService.validateConfig("cfg-ws", null);
        ValidationIssue nullRateIssue = issues.stream()
                .filter(i -> i.quickFix() != null && "RESET_NULL_RATE".equals(i.quickFix().action()))
                .findFirst().orElseThrow();
        WorkspaceService.ApplyFixResult fixResult = workspaceService.applyValidationFix(
                "cfg-ws", null, nullRateIssue.quickFix());
        assertThat(fixResult.issues().stream()
                .noneMatch(i -> i.quickFix() != null && "RESET_NULL_RATE".equals(i.quickFix().action()))).isTrue();
        workspaceService.saveConfig("cfg-ws", fixResult.config());

        // Save config YAML (2-arg & 4-arg) + ETag / OptimisticLockException conflict
        int currentVersion = workspaceService.getVersion("cfg-ws");
        String yaml = workspaceService.getConfigYaml("cfg-ws");
        assertThatThrownBy(() -> workspaceService.saveConfigYaml("cfg-ws", yaml, currentVersion + 10, "stale edit"))
                .isInstanceOf(OptimisticLockException.class)
                .satisfies(ex -> {
                    OptimisticLockException ole = (OptimisticLockException) ex;
                    assertThat(ole.projectName()).isEqualTo("cfg-ws");
                    assertThat(ole.expectedVersion()).isEqualTo(currentVersion + 10);
                    assertThat(ole.currentVersion()).isEqualTo(currentVersion);
                });
        workspaceService.saveConfigYaml("cfg-ws", yaml);
        List<ProjectRevision> revisions = workspaceService.listRevisions("cfg-ws");
        assertThat(revisions).hasSizeGreaterThanOrEqualTo(3);
        assertThat(workspaceService.getRevision("cfg-ws", 1)).isPresent();

        // Preview table, missing table error, connected graph preview (incl. self-ref deferred update & SKIP), PII, smart rules
        ApiDtos.PreviewResponse tblPreview = workspaceService.previewTable(
                "cfg-ws", new ApiDtos.PreviewRequest("CUSTOMERS", 3, null));
        assertThat(tblPreview.rows()).hasSize(3);
        assertThatThrownBy(() -> workspaceService.previewTable("cfg-ws", new ApiDtos.PreviewRequest("NO_TABLE", 2, null)))
                .isInstanceOf(IllegalArgumentException.class);

        ApiDtos.GraphPreviewResponse graph = workspaceService.previewConnectedGraph(
                "cfg-ws", new ApiDtos.GraphPreviewRequest(4, List.of("CUSTOMERS"), true));
        assertThat(graph.tables()).isNotEmpty();
        assertThat(graph.tables().stream().noneMatch(t -> t.table().contains("AUDIT_LOG"))).isTrue();

        List<DataMasker.DetectedPiiColumn> pii = workspaceService.detectPiiColumns("cfg-ws");
        assertThat(pii).anyMatch(c -> c.column().equalsIgnoreCase("EMAIL"));

        SmartRuleSuggester.SuggestionResult drySuggestions = workspaceService.suggestSmartRules("cfg-ws", false);
        assertThat(drySuggestions).isNotNull();
        SmartRuleSuggester.SuggestionResult appliedSuggestions = workspaceService.suggestSmartRules("cfg-ws", true);
        assertThat(appliedSuggestions).isNotNull();

        // Multi-datasource addDataSource (migrates legacy to primary::) + duplicate check
        ApiDtos.SchemaResponse multiAdded = workspaceService.addDataSource(
                "cfg-ws", new ApiDtos.AddDataSourceRequest("billing", "", (dev.sdg.core.dialect.DialectId) null));
        assertThat(multiAdded.dataSources()).extracting(DataSourceConfig::getId)
                .containsExactly("primary", "billing");
        assertThat(workspaceService.getConfig("cfg-ws").getTables().keySet())
                .anyMatch(k -> k.startsWith("primary::"));

        assertThatThrownBy(() -> workspaceService.addDataSource(
                "cfg-ws", new ApiDtos.AddDataSourceRequest("billing", "Dup", DialectType.MYSQL)))
                .isInstanceOf(IllegalArgumentException.class);

        // Logical FK mapping add (named, replacement, auto-named, invalid validation) & remove
        ProjectConfig.LogicalForeignKeyConfig invalidMap = new ProjectConfig.LogicalForeignKeyConfig();
        invalidMap.setSourceTable("billing::INVOICES");
        invalidMap.setTargetTable("primary::CUSTOMERS");
        invalidMap.setSourceColumns(List.of("CUST_ID", "EXTRA"));
        invalidMap.setTargetColumns(List.of("ID"));
        assertThatThrownBy(() -> workspaceService.addMapping("cfg-ws", invalidMap))
                .isInstanceOf(IllegalArgumentException.class);

        ProjectConfig.LogicalForeignKeyConfig map1 = new ProjectConfig.LogicalForeignKeyConfig();
        map1.setName("FK_BILL_CUST");
        map1.setSourceTable("billing::INVOICES");
        map1.setSourceColumns(List.of("CUST_ID"));
        map1.setTargetTable("primary::CUSTOMERS");
        map1.setTargetColumns(List.of("ID"));
        workspaceService.addMapping("cfg-ws", map1);

        // Replace existing mapping by name (case-insensitive)
        ProjectConfig.LogicalForeignKeyConfig map1Replaced = new ProjectConfig.LogicalForeignKeyConfig();
        map1Replaced.setName("fk_bill_cust");
        map1Replaced.setSourceTable("billing::INVOICES");
        map1Replaced.setSourceColumns(List.of("CUSTOMER_ID"));
        map1Replaced.setTargetTable("primary::CUSTOMERS");
        map1Replaced.setTargetColumns(List.of("ID"));
        workspaceService.addMapping("cfg-ws", map1Replaced);

        // Auto-generated mapping name when blank
        ProjectConfig.LogicalForeignKeyConfig autoNamed = new ProjectConfig.LogicalForeignKeyConfig();
        autoNamed.setSourceTable("primary::ORDERS");
        autoNamed.setSourceColumns(List.of("CUSTOMER_ID"));
        autoNamed.setTargetTable("primary::CUSTOMERS");
        autoNamed.setTargetColumns(List.of("ID"));
        workspaceService.addMapping("cfg-ws", autoNamed);
        assertThat(workspaceService.getConfig("cfg-ws").getLogicalForeignKeys()).hasSize(2);

        String autoName = workspaceService.getConfig("cfg-ws").getLogicalForeignKeys().stream()
                .map(ProjectConfig.LogicalForeignKeyConfig::getName)
                .filter(n -> n.startsWith("MAP_"))
                .findFirst().orElseThrow();
        workspaceService.removeMapping("cfg-ws", autoName);
        assertThat(workspaceService.getConfig("cfg-ws").getLogicalForeignKeys()).hasSize(1);

        // removeDataSource prunes logical FKs referencing billing::
        workspaceService.removeDataSource("cfg-ws", "billing");
        ProjectConfig afterDsRemove = workspaceService.getConfig("cfg-ws");
        assertThat(afterDsRemove.getDataSources()).extracting(DataSourceConfig::getId).containsExactly("primary");
        assertThat(afterDsRemove.getLogicalForeignKeys()).isEmpty();

        // Reload from DDLs clears caches & snapshots and re-parses
        ApiDtos.SchemaResponse reloaded = workspaceService.reloadFromDdls("cfg-ws");
        assertThat(reloaded.tables()).hasSizeGreaterThanOrEqualTo(2);

        // Restore revision 1
        ProjectConfig restored = workspaceService.restoreRevision("cfg-ws", 1);
        assertThat(restored.getDataSources()).isEmpty();

        // Workspace ZIP export & import (both with YAML + collision suffix, and without YAML fallback)
        ByteArrayOutputStream exportedZip = new ByteArrayOutputStream();
        workspaceService.exportWorkspaceZip("cfg-ws", exportedZip);
        ApiDtos.WorkspaceSummary imported = workspaceService.importWorkspaceZip(
                "cfg-ws", new ByteArrayInputStream(exportedZip.toByteArray()));
        assertThat(imported.name()).isEqualTo("cfg-ws-2");

        ByteArrayOutputStream yamlLessZip = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(yamlLessZip)) {
            zos.putNextEntry(new ZipEntry("only.sql"));
            zos.write("CREATE TABLE T1 (ID INT PRIMARY KEY);".getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
        }
        ApiDtos.WorkspaceSummary fallbackImported = workspaceService.importWorkspaceZip(
                "", new ByteArrayInputStream(yamlLessZip.toByteArray()));
        assertThat(fallbackImported.name()).startsWith("imported-");

        // Rename & clone edge cases + audit listing
        assertThatThrownBy(() -> workspaceService.renameWorkspace("cfg-ws", "cfg-ws"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> workspaceService.renameWorkspace("cfg-ws", "cfg-ws-2"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> workspaceService.cloneWorkspace("cfg-ws", "cfg-ws-2"))
                .isInstanceOf(IllegalArgumentException.class);

        ApiDtos.WorkspaceSummary cloned = workspaceService.cloneWorkspace("cfg-ws", "cfg-ws-clone");
        assertThat(cloned.name()).isEqualTo("cfg-ws-clone");
        ApiDtos.WorkspaceSummary renamed = workspaceService.renameWorkspace("cfg-ws-clone", "cfg-ws-renamed");
        assertThat(renamed.name()).isEqualTo("cfg-ws-renamed");

        assertThat(workspaceService.listAuditEvents("cfg-ws", 20)).isNotEmpty();
        assertThat(workspaceService.listAuditEvents(null, 50)).isNotEmpty();
    }

    @Test
    void driverUploadValidationAndStorageHealthIndicatorPaths() throws Exception {
        // Driver upload validation (valid ZIP header, non-jar extension, invalid magic bytes, disabled policy)
        byte[] validZipJar = createMinimalJarBytes();
        ApiDtos.DriversResponse uploaded = workspaceService.uploadDriverJar("../evil/custom-driver.jar", validZipJar);
        assertThat(uploaded.uploadedJars()).contains("custom-driver.jar");

        assertThatThrownBy(() -> workspaceService.uploadDriverJar("readme.txt", validZipJar))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> workspaceService.uploadDriverJar("bad.jar", "not-a-zip".getBytes(StandardCharsets.UTF_8)))
                .isInstanceOf(SecurityException.class);

        SdgProperties disabledUploadProps = createProps(tempDir.resolve("noupload"), 2, false);
        DriverManagementService lockedDriverMgmt = new DriverManagementService(disabledUploadProps);
        assertThatThrownBy(() -> lockedDriverMgmt.uploadDriverJar("ok.jar", validZipJar))
                .isInstanceOf(SecurityException.class);

        // SdgStorageHealthIndicator: filesystem UP/DOWN and database UP/DOWN
        StorageConfiguration.StorageBackend fsBackend = new StorageConfiguration.StorageBackend(
                wsStore, runStore, auditStore, secRepo, null, idempotencyStore, null, null, "filesystem", null);
        Health fsUp = new SdgStorageHealthIndicator(fsBackend, artifactStore).health();
        assertThat(fsUp.getStatus()).isEqualTo(Status.UP);
        assertThat(fsUp.getDetails()).containsEntry("mode", "filesystem");

        ArtifactStore unhealthyArtifacts = new FilesystemArtifactStore(props) {
            @Override
            public boolean isHealthy() { return false; }
        };
        Health fsDown = new SdgStorageHealthIndicator(fsBackend, unhealthyArtifacts).health();
        assertThat(fsDown.getStatus()).isEqualTo(Status.DOWN);

        HikariConfig hc = new HikariConfig();
        hc.setJdbcUrl("jdbc:h2:mem:health_" + UUID.randomUUID().toString().replace("-", "") + ";DB_CLOSE_DELAY=-1");
        hc.setUsername("sa");
        hc.setPassword("");
        HikariDataSource ds = new HikariDataSource(hc);
        try {
            StorageConfiguration.StorageBackend dbBackend = new StorageConfiguration.StorageBackend(
                    wsStore, runStore, auditStore, secRepo, null, idempotencyStore, null, null, "H2", ds);
            Health dbUp = new SdgStorageHealthIndicator(dbBackend, artifactStore).health();
            assertThat(dbUp.getStatus()).isEqualTo(Status.UP);
            assertThat(dbUp.getDetails()).containsEntry("mode", "database").containsEntry("engine", "H2");

            Health dbArtifactDown = new SdgStorageHealthIndicator(dbBackend, unhealthyArtifacts).health();
            assertThat(dbArtifactDown.getStatus()).isEqualTo(Status.DOWN);

            ds.close();
            Health dbClosedDown = new SdgStorageHealthIndicator(dbBackend, artifactStore).health();
            assertThat(dbClosedDown.getStatus()).isEqualTo(Status.DOWN);
            assertThat(dbClosedDown.getDetails()).containsKey("error");
        } finally {
            if (!ds.isClosed()) ds.close();
        }
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private static SdgProperties createProps(Path root, int maxConcurrentRuns, boolean allowDriverUpload) {
        return new SdgProperties(
                "SDG Studio",
                root.resolve("workspaces").toString(),
                root.resolve("drivers").toString(),
                root.resolve("output").toString(),
                root.resolve("runs").toString(),
                root.resolve("examples").toString(),
                true, allowDriverUpload, false, true, List.of(), maxConcurrentRuns, 120, "filesystem",
                null, new SdgProperties.AuthProperties("none", null), null
        );
    }

    private static ApiDtos.RunStatusResponse awaitTerminal(GenerationJobService svc, String runId) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 10_000L;
        while (System.currentTimeMillis() < deadline) {
            ApiDtos.RunStatusResponse r = svc.getRun(runId);
            if (!"PENDING".equals(r.status()) && !"RUNNING".equals(r.status()) && !"CANCELLING".equals(r.status())) {
                return r;
            }
            Thread.sleep(30);
        }
        return svc.getRun(runId);
    }

    private static void seedSourceAndTarget(String srcUrl, String tgtUrl) throws SQLException {
        try (Connection src = DriverManager.getConnection(srcUrl, "sa", "");
             Statement st = src.createStatement()) {
            st.execute(SIMPLE_DDL);
            st.execute("INSERT INTO CUSTOMERS VALUES (1, 'alice@corp.io', 'Alice Smith', 'ACTIVE')");
            st.execute("INSERT INTO CUSTOMERS VALUES (2, 'bob@corp.io', 'Bob Jones', 'ACTIVE')");
            st.execute("INSERT INTO ORDERS VALUES (101, 1, 55.00)");
            st.execute("INSERT INTO ORDERS VALUES (102, 1, 75.50)");
            st.execute("INSERT INTO ORDERS VALUES (103, 2, 120.00)");
        }
        try (Connection tgt = DriverManager.getConnection(tgtUrl, "sa", "");
             Statement st = tgt.createStatement()) {
            st.execute(SIMPLE_DDL);
        }
    }

    private static int countRows(Connection conn, String table) throws SQLException {
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + table)) {
            return rs.next() ? rs.getInt(1) : 0;
        }
    }

    private static List<String> listZipEntries(byte[] zipBytes) throws Exception {
        List<String> names = new ArrayList<>();
        try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(zipBytes))) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                names.add(entry.getName());
            }
        }
        return names;
    }

    private static byte[] createMinimalJarBytes() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(out)) {
            zos.putNextEntry(new ZipEntry("META-INF/MANIFEST.MF"));
            zos.write("Manifest-Version: 1.0\r\n".getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
        }
        return out.toByteArray();
    }

    private static String freshBridgeUrl(String prefix) {
        return H2RootBridgeDriver.PREFIX + prefix + "_" + UUID.randomUUID().toString().replace("-", "");
    }

    private static final class H2RootBridgeDriver implements Driver {
        static final String PREFIX = "jdbc:db2://127.0.0.1:50000/h2root_";
        private final Driver h2Driver;

        H2RootBridgeDriver(Driver h2Driver) {
            this.h2Driver = h2Driver;
        }

        @Override
        public Connection connect(String url, Properties info) throws SQLException {
            if (!acceptsURL(url)) return null;
            String rest = url.substring("jdbc:db2://127.0.0.1:50000/".length());
            int cut = rest.length();
            for (char sep : new char[] {'?', ';', ':'}) {
                int idx = rest.indexOf(sep);
                if (idx >= 0 && idx < cut) cut = idx;
            }
            String dbName = rest.substring(0, cut);
            return h2Driver.connect("jdbc:h2:mem:" + dbName + ";DB_CLOSE_DELAY=-1", info);
        }

        @Override
        public boolean acceptsURL(String url) {
            return url != null && url.startsWith(PREFIX);
        }

        @Override
        public DriverPropertyInfo[] getPropertyInfo(String url, Properties info) {
            return new DriverPropertyInfo[0];
        }

        @Override
        public int getMajorVersion() { return 1; }

        @Override
        public int getMinorVersion() { return 0; }

        @Override
        public boolean jdbcCompliant() { return false; }

        @Override
        public Logger getParentLogger() throws SQLFeatureNotSupportedException {
            throw new SQLFeatureNotSupportedException();
        }
    }
}
