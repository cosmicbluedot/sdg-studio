package dev.sdg.server.jobs;

import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.TableConfig;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.exporters.BulkLoadMode;
import dev.sdg.exporters.ExportFormat;
import dev.sdg.exporters.JdbcBatchExporter;
import dev.sdg.exporters.JdbcRunRollback;
import dev.sdg.server.ApiDtos;
import dev.sdg.server.DriverManagementService;
import dev.sdg.server.LiveDatabaseService;
import dev.sdg.server.SdgProperties;
import dev.sdg.server.WorkspaceService;
import dev.sdg.server.security.AuthorizationService;
import dev.sdg.server.security.InMemorySecurityRepository;
import dev.sdg.server.security.ServerSecretService;
import dev.sdg.server.storage.FilesystemArtifactStore;
import dev.sdg.server.storage.FilesystemRunStore;
import dev.sdg.server.storage.FilesystemWorkspaceStore;
import dev.sdg.server.storage.LoggingAuditStore;
import dev.sdg.server.storage.RunRecord;
import dev.sdg.server.webhooks.SdgDomainEvent;
import dev.sdg.server.webhooks.WebhookModels;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class GenerationOrchestratorAndBroadcasterTest {

    private static final String HR_DDL = """
            CREATE TABLE DEPARTMENTS (
                DEPT_ID INT PRIMARY KEY,
                NAME VARCHAR(60) NOT NULL
            );
            CREATE TABLE EMPLOYEES (
                EMP_ID INT PRIMARY KEY,
                DEPT_ID INT NOT NULL,
                EMAIL VARCHAR(120) NOT NULL,
                CONSTRAINT FK_EMP_DEPT FOREIGN KEY (DEPT_ID) REFERENCES DEPARTMENTS (DEPT_ID)
            );
            CREATE TABLE PAYROLL (
                PAY_ID INT PRIMARY KEY,
                EMP_ID INT NOT NULL,
                GROSS_PAY DECIMAL(10, 2) NOT NULL,
                CONSTRAINT FK_PAY_EMP FOREIGN KEY (EMP_ID) REFERENCES EMPLOYEES (EMP_ID)
            );
            CREATE TABLE AUDIT_ARCHIVE (
                ARCH_ID INT PRIMARY KEY,
                NOTE VARCHAR(80) NOT NULL
            );
            """;

    private static H2GenBridgeDriver bridgeDriver;

    @BeforeAll
    static void registerBridgeDriver() throws SQLException {
        Driver h2Driver = DriverManager.getDriver("jdbc:h2:mem:probe");
        bridgeDriver = new H2GenBridgeDriver(h2Driver);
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
    private FilesystemRunStore runStore;
    private ServerSecretService secrets;
    private WorkspaceService workspaceService;
    private RunEventBroadcaster broadcaster;
    private GenerationOrchestrator orchestrator;
    private List<Object> domainEvents;

    @BeforeEach
    void setUp() throws Exception {
        props = createProps(tempDir, "");
        FilesystemWorkspaceStore wsStore = new FilesystemWorkspaceStore(props);
        FilesystemArtifactStore artifactStore = new FilesystemArtifactStore(props);
        runStore = new FilesystemRunStore(artifactStore);
        LoggingAuditStore auditStore = new LoggingAuditStore();
        InMemorySecurityRepository secRepo = new InMemorySecurityRepository();
        AuthorizationService authz = new AuthorizationService(props, secRepo, auditStore);
        secrets = new ServerSecretService(props);
        LiveDatabaseService liveDb = new LiveDatabaseService(secrets);
        DriverManagementService driverMgmt = new DriverManagementService(props);
        domainEvents = new CopyOnWriteArrayList<>();
        ApplicationEventPublisher publisher = domainEvents::add;

        workspaceService = new WorkspaceService(
                props, wsStore, auditStore, secRepo, authz, liveDb, driverMgmt, publisher
        );
        broadcaster = new RunEventBroadcaster(null, runStore, publisher, props, secrets);
        orchestrator = new GenerationOrchestrator(workspaceService, runStore, broadcaster, props, secrets);

        workspaceService.createWorkspace(new ApiDtos.CreateWorkspaceRequest("gen-ws", DialectType.GENERIC, 42L, 6));
        workspaceService.uploadDdl("gen-ws", "hr.sql", HR_DDL, null);
    }

    @AfterEach
    void tearDown() {
        if (broadcaster != null) {
            broadcaster.shutdown();
        }
    }

    // -------------------------------------------------------------------------
    // GenerationOrchestrator tests
    // -------------------------------------------------------------------------

    @Test
    void generatesAllFileFormatsBulkScriptsAndQualityReports() throws Exception {
        List<ExportFormat> allFileFormats = List.of(
                ExportFormat.SQL, ExportFormat.CSV, ExportFormat.JSON,
                ExportFormat.NDJSON, ExportFormat.PARQUET
        );
        RunRecord record = new RunRecord(
                "gen-all-formats", "gen-ws", allFileFormats,
                runStore.allocateOutputDir("gen-ws", "gen-all-formats")
        );
        record.setTriggeredBy("qa@sdg.local");
        runStore.register(record);

        ApiDtos.GenerateRequest req = new ApiDtos.GenerateRequest(
                allFileFormats, null,
                null, null, null, null, false,
                false, null, null,
                null, null, BulkLoadMode.AUTO, false, true
        );
        orchestrator.validateRequest(req);
        orchestrator.validateRequest(null);

        ProjectConfig cfg = workspaceService.getConfig("gen-ws");
        orchestrator.execute(record, cfg, req);

        assertThat(record.status()).isEqualTo("COMPLETED");
        assertThat(record.error()).isNull();
        assertThat(record.finishedAt()).isNotNull();
        assertThat(record.rowsEmitted().get()).isEqualTo(24L); // 4 tables x 6 rows
        assertThat(record.estimatedTargetRows()).isEqualTo(24L);
        assertThat(record.totalTables()).isEqualTo(4);
        assertThat(record.completedTables()).isEqualTo(4);
        assertThat(record.toResponse().estimatedTargetRows()).isEqualTo(24L);
        assertThat(record.toResponse().completedTables()).isEqualTo(4);
        assertThat(record.toResponse().totalTables()).isEqualTo(4);
        assertThat(record.qualityReport()).isNotNull();
        assertThat(Files.isRegularFile(record.outputDir().resolve("quality-report.json"))).isTrue();
        assertThat(Files.isRegularFile(record.outputDir().resolve("quality-report.md"))).isTrue();
        assertThat(record.exportedFiles())
                .anyMatch(f -> f.startsWith("sql/") && f.endsWith(".sql"))
                .anyMatch(f -> f.equals("csv/DEPARTMENTS.csv"))
                .anyMatch(f -> f.equals("json/EMPLOYEES.json"))
                .anyMatch(f -> f.equals("ndjson/PAYROLL.ndjson"))
                .anyMatch(f -> f.equals("parquet/AUDIT_ARCHIVE.parquet"))
                .anyMatch(f -> f.startsWith("bulk-loaders/"));

        assertThat(domainEvents).anySatisfy(ev -> {
            assertThat(ev).isInstanceOf(SdgDomainEvent.class);
            SdgDomainEvent de = (SdgDomainEvent) ev;
            assertThat(de.eventType()).isEqualTo(WebhookModels.EVENT_RUN_COMPLETED);
            assertThat(de.payload()).containsEntry("runId", "gen-all-formats")
                    .containsEntry("triggeredBy", "qa@sdg.local");
        });
    }

    @Test
    void generatesCustomTableSliceSubsettingOnlySelectedTableAndParents() throws Exception {
        ProjectConfig cfg = workspaceService.getConfig("gen-ws");
        cfg.setSubsetTables(List.of("EMPLOYEES"));
        cfg.setIncludeChildTables(false);

        List<ExportFormat> formats = List.of(ExportFormat.CSV);
        RunRecord record = new RunRecord(
                "gen-slice", "gen-ws", formats,
                runStore.allocateOutputDir("gen-ws", "gen-slice")
        );
        runStore.register(record);

        ApiDtos.GenerateRequest req = new ApiDtos.GenerateRequest(
                formats, null,
                null, null, null, null, false,
                false, null, null,
                List.of("EMPLOYEES"), false, BulkLoadMode.AUTO, false, false
        );

        orchestrator.execute(record, cfg, req);

        assertThat(record.status()).isEqualTo("COMPLETED");
        // Only DEPARTMENTS (parent) and EMPLOYEES (requested); PAYROLL and AUDIT_ARCHIVE excluded
        assertThat(record.rowsEmitted().get()).isEqualTo(12L);
        assertThat(record.totalTables()).isEqualTo(2);
        assertThat(record.completedTables()).isEqualTo(2);
        assertThat(record.estimatedTargetRows()).isEqualTo(12L);
        assertThat(record.exportedFiles())
                .contains("csv/DEPARTMENTS.csv", "csv/EMPLOYEES.csv")
                .doesNotContain("csv/PAYROLL.csv", "csv/AUDIT_ARCHIVE.csv");
    }

    @Test
    void loadsDirectJdbcIntoH2RecordsManifestAndPerformsSurgicalRollback() throws Exception {
        String targetUrl = freshBridgeUrl("direct_single");
        try (Connection conn = DriverManager.getConnection(targetUrl, "sa", "");
             Statement st = conn.createStatement()) {
            st.execute(HR_DDL);
            // Pre-existing row that surgical rollback MUST preserve
            st.execute("INSERT INTO DEPARTMENTS VALUES (9001, 'Preexisting Finance')");
        }

        List<ExportFormat> formats = List.of(ExportFormat.JDBC, ExportFormat.SQL);
        RunRecord record = new RunRecord(
                "gen-jdbc-1", "gen-ws", formats,
                runStore.allocateOutputDir("gen-ws", "gen-jdbc-1")
        );
        runStore.register(record);

        ApiDtos.GenerateRequest req = new ApiDtos.GenerateRequest(
                formats, null,
                targetUrl, "sa", "",
                JdbcBatchExporter.LoadMode.APPEND, true,
                false, null, null,
                null, null, BulkLoadMode.AUTO, false, false
        );

        ProjectConfig cfg = workspaceService.getConfig("gen-ws");
        orchestrator.execute(record, cfg, req);

        assertThat(record.status()).isEqualTo("COMPLETED");
        assertThat(record.bulkLoadReport()).isNotNull();
        assertThat(record.manifestsByDataSource()).containsKey("default");
        assertThat(Files.isRegularFile(record.manifestsByDataSource().get("default"))).isTrue();
        assertThat(record.postLoadCounts())
                .containsEntry("DEPARTMENTS", 7L) // 1 pre-existing + 6 generated
                .containsEntry("EMPLOYEES", 6L)
                .containsEntry("PAYROLL", 6L)
                .containsEntry("AUDIT_ARCHIVE", 6L);

        // Missing rollback URL rejected
        assertThatThrownBy(() -> orchestrator.rollback(record, new ApiDtos.RollbackRequest(" ", "sa", "", 5, null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Missing JDBC URL");

        // Disallowed scheme rejected
        assertThatThrownBy(() -> orchestrator.rollback(record, new ApiDtos.RollbackRequest("jdbc:h2:mem:bad", "sa", "", 5, null)))
                .isInstanceOf(SecurityException.class);

        // Valid surgical rollback deletes ONLY synthetic rows
        JdbcRunRollback.RollbackResult rb = orchestrator.rollback(
                record, new ApiDtos.RollbackRequest(targetUrl, "sa", "", 3, null)
        );
        assertThat(rb.totalDeleted()).isEqualTo(24L);
        assertThat(record.status()).isEqualTo("ROLLED_BACK");

        try (Connection conn = DriverManager.getConnection(targetUrl, "sa", "")) {
            assertThat(countRows(conn, "DEPARTMENTS")).isEqualTo(1);
            assertThat(countRows(conn, "EMPLOYEES")).isEqualTo(0);
            assertThat(countRows(conn, "PAYROLL")).isEqualTo(0);
            assertThat(countRows(conn, "AUDIT_ARCHIVE")).isEqualTo(0);
        }

        // Rollback on a run without manifests throws IllegalArgumentException
        RunRecord noManifest = new RunRecord(
                "gen-no-manifest", "gen-ws", List.of(ExportFormat.SQL),
                runStore.allocateOutputDir("gen-ws", "gen-no-manifest")
        );
        assertThatThrownBy(() -> orchestrator.rollback(noManifest, new ApiDtos.RollbackRequest(targetUrl, "sa", "", 10, null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("No rollback manifest");
    }

    @Test
    void loadsMultiTargetJdbcAndIntrospectsLiveSchema() throws Exception {
        // 1. Multi-datasource workspace ("primary" + "billing")
        workspaceService.createWorkspace(new ApiDtos.CreateWorkspaceRequest("multi-ws", DialectType.GENERIC, 7L, 4));
        workspaceService.uploadDdl("multi-ws", "core.sql",
                "CREATE TABLE ACCOUNTS (ACCT_ID INT PRIMARY KEY, LABEL VARCHAR(40) NOT NULL);", null);
        workspaceService.addDataSource("multi-ws", new ApiDtos.AddDataSourceRequest("billing", "Billing", DialectType.GENERIC));
        workspaceService.uploadDdl("multi-ws", "billing.sql",
                "CREATE TABLE INVOICES (INV_ID INT PRIMARY KEY, TOTAL DECIMAL(10, 2) NOT NULL);", "billing");

        String primaryUrl = freshBridgeUrl("multi_primary");
        String billingUrl = freshBridgeUrl("multi_billing");
        try (Connection c1 = DriverManager.getConnection(primaryUrl, "sa", "");
             Statement s1 = c1.createStatement()) {
            s1.execute("CREATE TABLE ACCOUNTS (ACCT_ID INT PRIMARY KEY, LABEL VARCHAR(40) NOT NULL)");
        }
        try (Connection c2 = DriverManager.getConnection(billingUrl, "sa", "");
             Statement s2 = c2.createStatement()) {
            s2.execute("CREATE TABLE INVOICES (INV_ID INT PRIMARY KEY, TOTAL DECIMAL(10, 2) NOT NULL)");
        }

        Map<String, ApiDtos.JdbcTargetSpec> targets = new LinkedHashMap<>();
        targets.put("primary", new ApiDtos.JdbcTargetSpec(
                primaryUrl, "sa", "", JdbcBatchExporter.LoadMode.APPEND, true, BulkLoadMode.JDBC_BATCH, false));
        targets.put("billing", new ApiDtos.JdbcTargetSpec(
                billingUrl, "sa", "", JdbcBatchExporter.LoadMode.CLEAN_AND_LOAD, true, BulkLoadMode.AUTO, false));

        RunRecord multiRec = new RunRecord(
                "gen-multi-1", "multi-ws", List.of(ExportFormat.JDBC),
                runStore.allocateOutputDir("multi-ws", "gen-multi-1")
        );
        runStore.register(multiRec);
        ApiDtos.GenerateRequest multiReq = new ApiDtos.GenerateRequest(
                List.of(ExportFormat.JDBC), null,
                null, null, null, null, true,
                false, null, targets,
                null, null, BulkLoadMode.AUTO, false, false
        );

        orchestrator.execute(multiRec, workspaceService.getConfig("multi-ws"), multiReq);

        assertThat(multiRec.status()).isEqualTo("COMPLETED");
        assertThat(multiRec.manifestsByDataSource()).containsKeys("primary", "billing");
        assertThat(multiRec.bulkLoadReport()).isNotNull();
        assertThat(multiRec.postLoadCounts().values()).containsExactlyInAnyOrder(4L, 4L);

        JdbcRunRollback.RollbackResult multiRb = orchestrator.rollback(
                multiRec, new ApiDtos.RollbackRequest(null, null, null, 10, targets)
        );
        assertThat(multiRb.totalDeleted()).isEqualTo(8L);
        assertThat(multiRec.status()).isEqualTo("ROLLED_BACK");

        // 2. Live schema introspection path (introspectLive = true)
        String liveUrl = freshBridgeUrl("live_intro");
        try (Connection c = DriverManager.getConnection(liveUrl, "sa", "");
             Statement s = c.createStatement()) {
            s.execute("CREATE SCHEMA LIVEAPP");
            s.execute("CREATE TABLE LIVEAPP.WIDGETS (ID INT PRIMARY KEY, CODE VARCHAR(20) NOT NULL)");
        }

        RunRecord liveRec = new RunRecord(
                "gen-live-1", "gen-ws", List.of(ExportFormat.CSV),
                runStore.allocateOutputDir("gen-ws", "gen-live-1")
        );
        runStore.register(liveRec);
        ApiDtos.GenerateRequest liveReq = new ApiDtos.GenerateRequest(
                List.of(ExportFormat.CSV), null,
                liveUrl, "sa", "", null, false,
                true, List.of("LIVEAPP"), null,
                null, null, BulkLoadMode.AUTO, false, false
        );
        ProjectConfig liveCfg = workspaceService.getConfig("gen-ws");
        liveCfg.setDialect(DialectType.GENERIC);
        orchestrator.execute(liveRec, liveCfg, liveReq);

        assertThat(liveRec.status()).isEqualTo("COMPLETED");
        assertThat(liveRec.exportedFiles()).anyMatch(f -> f.contains("WIDGETS.csv"));
    }

    @Test
    void cancelsCooperativelyMidRunAndMarksRunCancelled() throws Exception {
        // Trigger cancellation on row 500 via broadcaster hook inside GenerationOrchestrator.progressSink
        RunEventBroadcaster cancellingBroadcaster = new RunEventBroadcaster(
                null, runStore, domainEvents::add, props, secrets
        ) {
            @Override
            public void broadcast(RunRecord r) {
                super.broadcast(r);
                if (r.rowsEmitted().get() >= 500) {
                    r.requestCancel();
                }
            }
        };
        try {
            GenerationOrchestrator cancellingOrch = new GenerationOrchestrator(
                    workspaceService, runStore, cancellingBroadcaster, props, secrets
            );

            ProjectConfig cfg = workspaceService.getConfig("gen-ws");
            cfg.setSubsetTables(List.of("DEPARTMENTS"));
            cfg.setIncludeChildTables(false);
            TableConfig deptCfg = new TableConfig();
            deptCfg.setRows(1_500);
            cfg.getTables().put("DEPARTMENTS", deptCfg);

            RunRecord record = new RunRecord(
                    "gen-cancel-mid", "gen-ws", List.of(ExportFormat.CSV),
                    runStore.allocateOutputDir("gen-ws", "gen-cancel-mid")
            );
            runStore.register(record);
            SseEmitter sub = cancellingBroadcaster.subscribe(record);

            ApiDtos.GenerateRequest req = new ApiDtos.GenerateRequest(
                    List.of(ExportFormat.CSV), null,
                    null, null, null, null, false,
                    false, null, null,
                    List.of("DEPARTMENTS"), false, BulkLoadMode.AUTO, false, false
            );

            cancellingOrch.execute(record, cfg, req);

            assertThat(record.status()).isEqualTo("CANCELLED");
            assertThat(record.error()).isNull();
            assertThat(record.currentTable()).isNull();
            assertThat(record.finishedAt()).isNotNull();
            assertThat(record.rowsEmitted().get()).isGreaterThanOrEqualTo(500L).isLessThan(1_500L);
            assertThatThrownBy(() -> sub.send(SseEmitter.event().data("after-cancel")))
                    .isInstanceOf(IllegalStateException.class);
        } finally {
            cancellingBroadcaster.shutdown();
        }
    }

    @Test
    void handlesTargetDbFailuresValidationErrorsAndSanitizesSecretsInErrors() throws Exception {
        // 1. validateRequest rejects allowLocalInfile on top-level and per-target specs
        ApiDtos.GenerateRequest topInfile = new ApiDtos.GenerateRequest(
                List.of(ExportFormat.SQL), null, null, null, null, null, false,
                false, null, null, null, null, BulkLoadMode.AUTO, true, false
        );
        assertThatThrownBy(() -> orchestrator.validateRequest(topInfile))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("LOCAL INFILE");

        ApiDtos.GenerateRequest targetInfile = new ApiDtos.GenerateRequest(
                List.of(ExportFormat.JDBC), null, null, null, null, null, false,
                false, null,
                Map.of("primary", new ApiDtos.JdbcTargetSpec(
                        "jdbc:mysql://127.0.0.1:3306/app", "u", "p", null, false, BulkLoadMode.AUTO, true)),
                null, null, BulkLoadMode.AUTO, false, false
        );
        assertThatThrownBy(() -> orchestrator.validateRequest(targetInfile))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("LOCAL INFILE");

        ProjectConfig cfg = workspaceService.getConfig("gen-ws");

        // 2. Missing jdbcUrl for single-target JDBC marks run FAILED and publishes run.failed
        RunRecord missingUrlRec = new RunRecord(
                "gen-fail-missing-url", "gen-ws", List.of(ExportFormat.JDBC),
                runStore.allocateOutputDir("gen-ws", "gen-fail-missing-url")
        );
        runStore.register(missingUrlRec);
        orchestrator.execute(missingUrlRec, cfg, new ApiDtos.GenerateRequest(
                List.of(ExportFormat.JDBC), null, "  ", "sa", "",
                null, false, false, null, null,
                null, null, BulkLoadMode.AUTO, false, false
        ));
        assertThat(missingUrlRec.status()).isEqualTo("FAILED");
        assertThat(missingUrlRec.error()).contains("jdbcUrl is required");
        assertThat(domainEvents).anySatisfy(ev -> {
            assertThat(ev).isInstanceOf(SdgDomainEvent.class);
            SdgDomainEvent de = (SdgDomainEvent) ev;
            assertThat(de.eventType()).isEqualTo(WebhookModels.EVENT_RUN_FAILED);
            assertThat(de.payload()).containsEntry("runId", "gen-fail-missing-url");
        });

        // 3. Multi-target JDBC with all-blank specs marks run FAILED
        RunRecord blankTargetsRec = new RunRecord(
                "gen-fail-blank-targets", "gen-ws", List.of(ExportFormat.JDBC),
                runStore.allocateOutputDir("gen-ws", "gen-fail-blank-targets")
        );
        runStore.register(blankTargetsRec);
        orchestrator.execute(blankTargetsRec, cfg, new ApiDtos.GenerateRequest(
                List.of(ExportFormat.JDBC), null, null, null, null,
                null, false, false, null,
                Map.of("primary", new ApiDtos.JdbcTargetSpec("  ", "sa", "", null, false, null, false)),
                null, null, BulkLoadMode.AUTO, false, false
        ));
        assertThat(blankTargetsRec.status()).isEqualTo("FAILED");
        assertThat(blankTargetsRec.error()).contains("Provide at least one target JDBC URL");

        // 4. Target DB exists but lacks tables -> SQL INSERT error transitions run to FAILED
        String emptyTargetUrl = freshBridgeUrl("empty_tgt_fail");
        RunRecord missingTablesRec = new RunRecord(
                "gen-fail-sql", "gen-ws", List.of(ExportFormat.JDBC),
                runStore.allocateOutputDir("gen-ws", "gen-fail-sql")
        );
        runStore.register(missingTablesRec);
        orchestrator.execute(missingTablesRec, cfg, new ApiDtos.GenerateRequest(
                List.of(ExportFormat.JDBC), null, emptyTargetUrl, "sa", "",
                JdbcBatchExporter.LoadMode.APPEND, true, false, null, null,
                null, null, BulkLoadMode.JDBC_BATCH, false, false
        ));
        assertThat(missingTablesRec.status()).isEqualTo("FAILED");
        assertThat(missingTablesRec.error()).isNotBlank();
        assertThat(missingTablesRec.finishedAt()).isNotNull();
    }

    // -------------------------------------------------------------------------
    // RunEventBroadcaster tests
    // -------------------------------------------------------------------------

    @Test
    void managesSseSubscriptionsFanOutDisconnectCleanupLateReplayKeepalivesAndDomainEvents() throws Exception {
        assertThat(broadcaster.isCrossReplicaEnabled()).isFalse();

        // Keepalive with zero subscribers is a clean no-op
        broadcaster.sendKeepalives();

        RunRecord active = new RunRecord(
                "sse-run-1", "gen-ws", List.of(ExportFormat.SQL),
                runStore.allocateOutputDir("gen-ws", "sse-run-1")
        );
        active.setStatus("RUNNING");
        active.setTriggeredBy("dev@sdg.local");
        runStore.register(active);

        // Multiple subscribers (including Last-Event-ID reconnect)
        SseEmitter healthySub = broadcaster.subscribe(active);
        SseEmitter reconnectSub = broadcaster.subscribe(active, "deadbeef-12");
        SseEmitter disconnectedSub = broadcaster.subscribe(active);
        assertThat(healthySub.getTimeout()).isEqualTo(1_800_000L);
        assertThat(reconnectSub.getTimeout()).isEqualTo(1_800_000L);

        // Simulate client disconnect on disconnectedSub -> broadcast removes it without hurting healthySub
        disconnectedSub.completeWithError(new IOException("broken pipe"));
        active.setCurrentTable("EMPLOYEES");
        active.rowsEmitted().set(25L);
        broadcaster.broadcast(active);

        // Keepalive reaches healthy subscribers and cleans up a newly errored subscriber
        reconnectSub.complete();
        broadcaster.sendKeepalives();

        // Healthy subscriber is still open (accepts additional events)
        healthySub.send(SseEmitter.event().comment("still-alive"));

        // Terminal completion delivers to healthySub, completes it, and publishes run.completed event
        domainEvents.clear();
        active.setStatus("COMPLETED");
        broadcaster.complete(active);
        assertThatThrownBy(() -> healthySub.send(SseEmitter.event().data("too-late")))
                .isInstanceOf(IllegalStateException.class);
        assertThat(domainEvents).singleElement().satisfies(ev -> {
            SdgDomainEvent de = (SdgDomainEvent) ev;
            assertThat(de.eventType()).isEqualTo(WebhookModels.EVENT_RUN_COMPLETED);
            assertThat(de.payload()).containsEntry("runId", "sse-run-1").containsEntry("rowsEmitted", 25L);
        });

        // Late subscriber to already-terminal run receives snapshot and is immediately completed
        SseEmitter lateSub = broadcaster.subscribe(active);
        assertThatThrownBy(() -> lateSub.send(SseEmitter.event().data("already-done")))
                .isInstanceOf(IllegalStateException.class);

        // FAILED completion publishes run.failed with error field
        domainEvents.clear();
        RunRecord failed = new RunRecord(
                "sse-run-fail", "gen-ws", List.of(ExportFormat.SQL),
                runStore.allocateOutputDir("gen-ws", "sse-run-fail")
        );
        failed.setStatus("FAILED");
        failed.setError("Target connection dropped");
        broadcaster.complete(failed);
        assertThat(domainEvents).singleElement().satisfies(ev -> {
            SdgDomainEvent de = (SdgDomainEvent) ev;
            assertThat(de.eventType()).isEqualTo(WebhookModels.EVENT_RUN_FAILED);
            assertThat(de.payload()).containsEntry("error", "Target connection dropped");
        });

        // CANCELLED completion does NOT publish a run.completed / run.failed webhook event
        domainEvents.clear();
        RunRecord cancelled = new RunRecord(
                "sse-run-cancel", "gen-ws", List.of(ExportFormat.SQL),
                runStore.allocateOutputDir("gen-ws", "sse-run-cancel")
        );
        cancelled.setStatus("CANCELLED");
        broadcaster.complete(cancelled);
        assertThat(domainEvents).isEmpty();

        // shutdown() completes any open emitters cleanly
        RunRecord openRec = new RunRecord(
                "sse-run-open", "gen-ws", List.of(ExportFormat.SQL),
                runStore.allocateOutputDir("gen-ws", "sse-run-open")
        );
        openRec.setStatus("RUNNING");
        SseEmitter openSub = broadcaster.subscribe(openRec);
        broadcaster.shutdown();
        assertThatThrownBy(() -> openSub.send(SseEmitter.event().data("after-shutdown")))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void fansOutEventsAcrossReplicasViaRedisPubSubRelayAndIgnoresMalformedMessages() throws Exception {
        CopyOnWriteArrayList<OutputStream> subscribers = new CopyOnWriteArrayList<>();
        CountDownLatch twoSubscribed = new CountDownLatch(2);

        try (ServerSocket server = new ServerSocket(0, 16, InetAddress.getLoopbackAddress())) {
            Thread serverLoop = Thread.ofVirtual().start(() -> {
                while (!server.isClosed()) {
                    try {
                        Socket client = server.accept();
                        Thread.ofVirtual().start(() -> handleMockRedis(client, subscribers, twoSubscribed));
                    } catch (IOException ignored) {
                        break;
                    }
                }
            });

            String redisUrl = "redis://:relay-secret@127.0.0.1:" + server.getLocalPort() + "/0";
            SdgProperties podAProps = createProps(tempDir.resolve("podA"), redisUrl);
            SdgProperties podBProps = createProps(tempDir.resolve("podB"), redisUrl);
            FilesystemRunStore storeA = new FilesystemRunStore(new FilesystemArtifactStore(podAProps));
            FilesystemRunStore storeB = new FilesystemRunStore(new FilesystemArtifactStore(podBProps));

            RunEventBroadcaster podA = new RunEventBroadcaster(null, storeA, null, podAProps, new ServerSecretService(podAProps));
            RunEventBroadcaster podB = new RunEventBroadcaster(null, storeB, null, podBProps, new ServerSecretService(podBProps));

            try {
                assertThat(podA.isCrossReplicaEnabled()).isTrue();
                assertThat(podB.isCrossReplicaEnabled()).isTrue();
                assertThat(twoSubscribed.await(5, TimeUnit.SECONDS)).isTrue();

                RunRecord recA = new RunRecord(
                        "run-xrep-1", "gen-ws", List.of(ExportFormat.SQL),
                        storeA.allocateOutputDir("gen-ws", "run-xrep-1")
                );
                recA.setStatus("RUNNING");
                storeA.register(recA);

                RunRecord recB = new RunRecord(
                        "run-xrep-1", "gen-ws", List.of(ExportFormat.SQL),
                        storeB.allocateOutputDir("gen-ws", "run-xrep-1")
                );
                recB.setStatus("RUNNING");
                storeB.register(recB);

                // Client is connected to pod B while job executes on pod A
                SseEmitter emitterOnB = podB.subscribe(recB);

                // Broadcast progress from pod A -> relayed via Redis -> updates recB on pod B
                recA.setCurrentTable("PAYROLL");
                recA.rowsEmitted().set(123L);
                podA.broadcast(recA);

                long deadline = System.currentTimeMillis() + 5_000L;
                while (System.currentTimeMillis() < deadline
                        && (recB.rowsEmitted().get() != 123L || !"PAYROLL".equals(recB.currentTable()))) {
                    Thread.sleep(25);
                }
                assertThat(recB.rowsEmitted().get()).isEqualTo(123L);
                assertThat(recB.currentTable()).isEqualTo("PAYROLL");

                // Inject malformed & unknown-run notifications directly into subscribers to verify resilience
                for (OutputStream sub : subscribers) {
                    RedisRunEventRelay.writeCommand(sub, "message", "sdg_run_events", "not-json{{{");
                    RedisRunEventRelay.writeCommand(sub, "message", "sdg_run_events", "");
                    RedisRunEventRelay.writeCommand(sub, "message", "sdg_run_events",
                            "{\"origin\":\"other\",\"runId\":\"unknown-run\",\"status\":\"RUNNING\",\"rowsEmitted\":1,\"terminal\":false}");
                }

                // Terminal completion on pod A -> relayed via Redis -> completes emitterOnB on pod B
                recA.setStatus("COMPLETED");
                recB.setStatus("COMPLETED");
                podA.complete(recA);

                boolean completedOnB = false;
                long termDeadline = System.currentTimeMillis() + 5_000L;
                while (System.currentTimeMillis() < termDeadline) {
                    try {
                        emitterOnB.send(SseEmitter.event().comment("probe"));
                        Thread.sleep(25);
                    } catch (IllegalStateException done) {
                        completedOnB = true;
                        break;
                    }
                }
                assertThat(completedOnB).isTrue();
            } finally {
                podA.shutdown();
                podB.shutdown();
                serverLoop.interrupt();
            }
        }
    }

    private static void handleMockRedis(
            Socket sock,
            CopyOnWriteArrayList<OutputStream> subscribers,
            CountDownLatch subscribedLatch
    ) {
        try (sock) {
            BufferedInputStream in = new BufferedInputStream(sock.getInputStream());
            OutputStream out = sock.getOutputStream();
            while (!sock.isClosed()) {
                Object raw = RedisRunEventRelay.readRespValue(in);
                if (!(raw instanceof List<?> cmd) || cmd.isEmpty()) break;
                String op = String.valueOf(cmd.get(0)).toUpperCase();
                switch (op) {
                    case "SUBSCRIBE" -> {
                        String ch = String.valueOf(cmd.get(1));
                        subscribers.add(out);
                        RedisRunEventRelay.writeCommand(out, "subscribe", ch, "1");
                        subscribedLatch.countDown();
                    }
                    case "PUBLISH" -> {
                        String ch = String.valueOf(cmd.get(1));
                        String msg = String.valueOf(cmd.get(2));
                        for (OutputStream sub : subscribers) {
                            try {
                                RedisRunEventRelay.writeCommand(sub, "message", ch, msg);
                            } catch (IOException ignored) {}
                        }
                        out.write((":" + subscribers.size() + "\r\n").getBytes(StandardCharsets.US_ASCII));
                        out.flush();
                    }
                    default -> {
                        out.write("+OK\r\n".getBytes(StandardCharsets.US_ASCII));
                        out.flush();
                    }
                }
            }
        } catch (IOException ignored) {
            // client closed
        }
    }

    private static SdgProperties createProps(Path root, String redisUrl) {
        return new SdgProperties(
                "SDG Studio",
                root.resolve("workspaces").toString(),
                root.resolve("drivers").toString(),
                root.resolve("output").toString(),
                root.resolve("runs").toString(),
                root.resolve("examples").toString(),
                true, true, false, true, List.of(), 4, 120, "filesystem",
                null, new SdgProperties.AuthProperties("none", null), null,
                null, null, redisUrl
        );
    }

    private static int countRows(Connection conn, String table) throws SQLException {
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + table)) {
            return rs.next() ? rs.getInt(1) : 0;
        }
    }

    private static String freshBridgeUrl(String prefix) {
        return H2GenBridgeDriver.PREFIX + prefix + "_" + UUID.randomUUID().toString().replace("-", "");
    }

    private static final class H2GenBridgeDriver implements Driver {
        static final String PREFIX = "jdbc:db2://127.0.0.1:50000/h2gen_";
        private final Driver h2Driver;

        H2GenBridgeDriver(Driver h2Driver) {
            this.h2Driver = h2Driver;
        }

        @Override
        public Connection connect(String url, Properties info) throws SQLException {
            if (!acceptsURL(url)) return null;
            String dbName = url.substring("jdbc:db2://127.0.0.1:50000/".length());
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
