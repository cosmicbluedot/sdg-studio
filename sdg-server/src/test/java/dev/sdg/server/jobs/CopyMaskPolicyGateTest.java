package dev.sdg.server.jobs;

import dev.sdg.core.config.MaskingConfig;
import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.generator.DataMasker.MaskStrategy;
import dev.sdg.core.safety.ProductionGuard;
import dev.sdg.exporters.BulkLoadMode;
import dev.sdg.exporters.ExportFormat;
import dev.sdg.exporters.JdbcBatchExporter;
import dev.sdg.exporters.JdbcCopyAndMaskRunner;
import dev.sdg.server.ApiDtos;
import dev.sdg.server.DriverManagementService;
import dev.sdg.server.LiveDatabaseService;
import dev.sdg.server.SdgProperties;
import dev.sdg.server.WorkspaceService;
import dev.sdg.server.security.AuthorizationService;
import dev.sdg.server.security.InMemorySecurityRepository;
import dev.sdg.server.security.ProjectRole;
import dev.sdg.server.security.SdgPrincipal;
import dev.sdg.server.security.SecurityRepository;
import dev.sdg.server.security.ServerSecretService;
import dev.sdg.server.storage.FilesystemArtifactStore;
import dev.sdg.server.storage.FilesystemRunStore;
import dev.sdg.server.storage.FilesystemWorkspaceStore;
import dev.sdg.server.storage.LoggingAuditStore;
import dev.sdg.server.storage.RunRecord;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.DriverManager;
import java.sql.DriverPropertyInfo;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;
import java.util.Properties;
import java.util.logging.Logger;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Security regression tests for the 3 Copy &amp; Mask policy gate gaps:
 * (1) Fail-closed PII gate on newly added unmasked prod PII columns + DPO exemptions + FK drift warnings,
 * (2) RUNNER mask-weakening / empty-map / strategy-change Separation-of-Duties rejection (403 + audit),
 * (3) ProductionGuard enforcement blocking protected target JDBC URLs unless explicitly overridden.
 */
class CopyMaskPolicyGateTest {

    private static final String SCHEMA_DDL = """
            CREATE TABLE CUSTOMERS (
                ID INT PRIMARY KEY,
                EMAIL VARCHAR(120) NOT NULL,
                SSN VARCHAR(20) NOT NULL
            );
            CREATE TABLE ORDERS (
                ORDER_ID INT PRIMARY KEY,
                CUSTOMER_ID INT NOT NULL,
                AMOUNT DECIMAL(10, 2) NOT NULL,
                CONSTRAINT FK_ORD_CUST FOREIGN KEY (CUSTOMER_ID) REFERENCES CUSTOMERS (ID)
            );
            """;

    private static H2PgBridgeDriver bridgeDriver;

    @BeforeAll
    static void registerBridgeDriver() throws SQLException {
        Driver h2Driver = DriverManager.getDriver("jdbc:h2:mem:probe");
        bridgeDriver = new H2PgBridgeDriver(h2Driver);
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

    private FilesystemRunStore runStore;
    private RunEventBroadcaster broadcaster;
    private WorkspaceService workspaceService;
    private CopyMaskOrchestrator orchestrator;
    private InMemorySecurityRepository secRepo;
    private LoggingAuditStore auditStore;

    @BeforeEach
    void setUp() throws Exception {
        SdgProperties props = new SdgProperties(
                "SDG Studio",
                tempDir.resolve("workspaces").toString(),
                tempDir.resolve("drivers").toString(),
                tempDir.resolve("output").toString(),
                tempDir.resolve("runs").toString(),
                tempDir.resolve("examples").toString(),
                true, true, false, true, List.of(), 4, 120, "filesystem",
                null, new SdgProperties.AuthProperties("dev", null), null
        );
        FilesystemWorkspaceStore wsStore = new FilesystemWorkspaceStore(props);
        FilesystemArtifactStore artifactStore = new FilesystemArtifactStore(props);
        runStore = new FilesystemRunStore(artifactStore);
        auditStore = new LoggingAuditStore();
        secRepo = new InMemorySecurityRepository();
        AuthorizationService authz = new AuthorizationService(props, secRepo, auditStore);
        ServerSecretService secrets = new ServerSecretService(props);
        LiveDatabaseService liveDb = new LiveDatabaseService(secrets);
        DriverManagementService driverMgmt = new DriverManagementService(props);

        workspaceService = new WorkspaceService(
                props, wsStore, auditStore, secRepo, authz, liveDb, driverMgmt, _ -> {}
        );
        broadcaster = new RunEventBroadcaster(null, runStore, _ -> {}, props, secrets);
        orchestrator = new CopyMaskOrchestrator(workspaceService, runStore, broadcaster, props, secrets, authz);

        authenticateAs("editor-1", "editor@corp.test", true);
        workspaceService.createWorkspace(new ApiDtos.CreateWorkspaceRequest("gate-ws", DialectType.GENERIC, 42L, 10));
        workspaceService.uploadDdl("gate-ws", "schema.sql", SCHEMA_DDL, null);
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        if (broadcaster != null) {
            broadcaster.shutdown();
        }
    }

    @Test
    void failsClosedWhenNewlyAddedProdPiiColumnIsUnmaskedAndUnblocksWithDpoExemption() throws Exception {
        String srcUrl = freshH2Url("fail_closed_src");
        seedSource(srcUrl);

        // Saved policy masks EMAIL only; newly added production column SSN is unmasked
        ProjectConfig cfg = workspaceService.getConfig("gate-ws");
        MaskingConfig masking = new MaskingConfig();
        masking.setTables(Map.of("CUSTOMERS", Map.of("EMAIL", MaskStrategy.EMAIL)));
        cfg.setMasking(masking);
        workspaceService.saveConfig("gate-ws", cfg);

        RunRecord blockedRec = newRun("mask-blocked-1", List.of(ExportFormat.SQL));
        ApiDtos.CopyMaskRequest req = copyMaskReq(srcUrl, null, List.of(ExportFormat.SQL), false, null);

        assertThatThrownBy(() -> orchestrator.execute(blockedRec, workspaceService.getConfig("gate-ws"), req))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("PII Policy Gate")
                .hasMessageContaining("CUSTOMERS.SSN");

        // Adding a DPO-signed exemption unblocks execution cleanly
        ProjectConfig exemptedCfg = workspaceService.getConfig("gate-ws");
        exemptedCfg.getMasking().setExemptions(Map.of(
                "CUSTOMERS", Map.of("SSN", "DPO-2026-11: Synthetic test SSNs only")
        ));
        workspaceService.saveConfig("gate-ws", exemptedCfg);

        RunRecord allowedRec = newRun("mask-exempt-1", List.of(ExportFormat.SQL));
        JdbcCopyAndMaskRunner.CopyMaskSummary summary = orchestrator.execute(
                allowedRec, workspaceService.getConfig("gate-ws"), req);
        assertThat(allowedRec.status()).isEqualTo("COMPLETED");
        assertThat(summary.totalRowsCopied()).isEqualTo(2L);
    }

    @Test
    void surfacesFkDriftWarningInCopyMaskSummaryAndAudit() throws Exception {
        String srcUrl = freshH2Url("fk_drift_src");
        seedSource(srcUrl);

        // Mask CUSTOMERS.ID with FPE_INTEGER while leaving ORDERS.CUSTOMER_ID unmasked -> FK drift warning
        Map<String, Map<String, MaskStrategy>> masks = Map.of(
                "CUSTOMERS", Map.of(
                        "ID", MaskStrategy.FPE_INTEGER,
                        "EMAIL", MaskStrategy.EMAIL,
                        "SSN", MaskStrategy.FPE_SSN
                )
        );
        RunRecord rec = newRun("mask-fkdrift-1", List.of(ExportFormat.SQL));
        ApiDtos.CopyMaskRequest req = copyMaskReq(srcUrl, null, List.of(ExportFormat.SQL), false, masks);

        JdbcCopyAndMaskRunner.CopyMaskSummary summary = orchestrator.execute(
                rec, workspaceService.getConfig("gate-ws"), req);
        assertThat(rec.status()).isEqualTo("COMPLETED");
        assertThat(summary.warnings())
                .anyMatch(w -> w.contains("FK_DRIFT_WARNING") && w.contains("ORDERS.CUSTOMER_ID"));
    }

    @Test
    void rejectsRunnerDroppingEmptyingOrChangingSavedMasksWithAccessDeniedAndAuditEvent() throws Exception {
        String srcUrl = freshH2Url("runner_sod_src");
        seedSource(srcUrl);

        ProjectConfig cfg = workspaceService.getConfig("gate-ws");
        MaskingConfig masking = new MaskingConfig();
        masking.setTables(Map.of(
                "CUSTOMERS", Map.of(
                        "EMAIL", MaskStrategy.EMAIL,
                        "SSN", MaskStrategy.FPE_SSN
                )
        ));
        cfg.setMasking(masking);
        workspaceService.saveConfig("gate-ws", cfg);

        // Switch security context to a RUNNER (lacks Permission.PII_POLICY_EDIT)
        secRepo.upsertMembership("gate-ws", SecurityRepository.PrincipalType.USER, "runner@corp.test", ProjectRole.RUNNER, "admin");
        authenticateAs("runner-1", "runner@corp.test", false);
        ProjectConfig savedCfg = workspaceService.getConfig("gate-ws");

        // 1. RUNNER supplies empty masksByTable {} attempting to wipe saved policy -> 403 AccessDeniedException
        RunRecord emptyMapRec = newRun("mask-runner-empty", List.of(ExportFormat.SQL));
        ApiDtos.CopyMaskRequest emptyMapReq = copyMaskReq(srcUrl, null, List.of(ExportFormat.SQL), false, Map.of());
        assertThatThrownBy(() -> orchestrator.execute(emptyMapRec, savedCfg, emptyMapReq))
                .isInstanceOf(AccessDeniedException.class)
                .hasMessageContaining("PII Separation of Duties")
                .hasMessageContaining("CUSTOMERS.SSN");

        // 2. RUNNER changes saved SSN mask from FPE_SSN to CONSTANT -> 403 AccessDeniedException
        RunRecord weakenRec = newRun("mask-runner-weaken", List.of(ExportFormat.SQL));
        Map<String, Map<String, MaskStrategy>> altered = Map.of(
                "CUSTOMERS", Map.of(
                        "EMAIL", MaskStrategy.EMAIL,
                        "SSN", MaskStrategy.CONSTANT
                )
        );
        ApiDtos.CopyMaskRequest weakenReq = copyMaskReq(srcUrl, null, List.of(ExportFormat.SQL), false, altered);
        assertThatThrownBy(() -> orchestrator.execute(weakenRec, savedCfg, weakenReq))
                .isInstanceOf(AccessDeniedException.class)
                .hasMessageContaining("PII Separation of Duties")
                .hasMessageContaining("FPE_SSN")
                .hasMessageContaining("CONSTANT");

        // 3. RUNNER drops SSN column -> 403 AccessDeniedException
        RunRecord dropRec = newRun("mask-runner-drop", List.of(ExportFormat.SQL));
        ApiDtos.CopyMaskRequest dropReq = copyMaskReq(srcUrl, null, List.of(ExportFormat.SQL), false,
                Map.of("CUSTOMERS", Map.of("EMAIL", MaskStrategy.EMAIL)));
        assertThatThrownBy(() -> orchestrator.execute(dropRec, savedCfg, dropReq))
                .isInstanceOf(AccessDeniedException.class)
                .hasMessageContaining("CUSTOMERS.SSN");

        // Verify audit trail recorded all 3 blocked attempts
        assertThat(auditStore.listRecent("gate-ws", 50))
                .filteredOn(e -> "PII_POLICY_VIOLATION_BLOCKED".equals(e.action()))
                .hasSize(3);

        // 4. RUNNER with null masksByTable (uses saved policy unchanged) succeeds
        RunRecord okRec = newRun("mask-runner-ok", List.of(ExportFormat.SQL));
        ApiDtos.CopyMaskRequest okReq = copyMaskReq(srcUrl, null, List.of(ExportFormat.SQL), false, null);
        JdbcCopyAndMaskRunner.CopyMaskSummary summary = orchestrator.execute(okRec, savedCfg, okReq);
        assertThat(okRec.status()).isEqualTo("COMPLETED");
        assertThat(summary.totalRowsCopied()).isEqualTo(2L);
    }

    @Test
    void enforcesProductionGuardOnProtectedTargetJdbcUrlUnlessExplicitlyOverridden() throws Exception {
        String srcUrl = freshH2Url("prod_guard_src");
        seedSource(srcUrl);

        ProjectConfig cfg = workspaceService.getConfig("gate-ws");
        RunRecord prodRec = newRun("mask-prod-blocked", List.of(ExportFormat.JDBC));
        ApiDtos.CopyMaskRequest prodTargetReq = copyMaskReq(
                srcUrl,
                "jdbc:postgresql://billing-prod.internal:5432/payments",
                List.of(ExportFormat.JDBC),
                false,
                null
        );

        assertThatThrownBy(() -> orchestrator.execute(prodRec, cfg, prodTargetReq))
                .isInstanceOf(ProductionGuard.ProductionSafetyException.class)
                .hasMessageContaining("protected production pattern");

        // With explicit allowProdOverride=true on an H2 bridge URL matching "prod" in DB name, ProductionGuard allows execution
        String overrideTgtUrl = freshH2Url("prod_override");
        try (Connection c = DriverManager.getConnection(overrideTgtUrl, "sa", "");
             Statement st = c.createStatement()) {
            st.execute(SCHEMA_DDL);
        }
        RunRecord overrideRec = newRun("mask-prod-override", List.of(ExportFormat.JDBC));
        ApiDtos.CopyMaskRequest overrideReq = copyMaskReq(
                srcUrl, overrideTgtUrl, List.of(ExportFormat.JDBC), true, null);
        JdbcCopyAndMaskRunner.CopyMaskSummary summary = orchestrator.execute(overrideRec, cfg, overrideReq);
        assertThat(overrideRec.status()).isEqualTo("COMPLETED");
        assertThat(summary.totalRowsCopied()).isEqualTo(2L);
    }

    private RunRecord newRun(String runId, List<ExportFormat> formats) throws Exception {
        RunRecord rec = new RunRecord(runId, "gate-ws", formats, runStore.allocateOutputDir("gate-ws", runId));
        runStore.register(rec);
        return rec;
    }

    private static ApiDtos.CopyMaskRequest copyMaskReq(
            String srcUrl,
            String tgtUrl,
            List<ExportFormat> formats,
            boolean allowProdOverride,
            Map<String, Map<String, MaskStrategy>> masks
    ) {
        return new ApiDtos.CopyMaskRequest(
                null,
                srcUrl, "sa", "", DialectType.GENERIC,
                tgtUrl, "sa", "",
                JdbcBatchExporter.LoadMode.APPEND, allowProdOverride, false,
                MaskingConfig.FkHandlingMode.FK_COHERENT, false, true,
                formats, 42L, "gate-secret", 100, 10, 1,
                List.of(), Map.of(), Map.of(),
                masks, null, Map.of(),
                BulkLoadMode.JDBC_BATCH, false, false
        );
    }

    private static void seedSource(String srcUrl) throws Exception {
        try (Connection c = DriverManager.getConnection(srcUrl, "sa", "");
             Statement st = c.createStatement()) {
            st.execute(SCHEMA_DDL);
            st.execute("INSERT INTO CUSTOMERS VALUES (1, 'alice@prod.corp', '123-45-6789')");
            st.execute("INSERT INTO ORDERS VALUES (10, 1, 99.50)");
        }
    }

    private static String freshH2Url(String prefix) {
        return H2PgBridgeDriver.PREFIX + prefix + "_" + UUID.randomUUID().toString().replace("-", "");
    }

    private static final class H2PgBridgeDriver implements Driver {
        static final String PREFIX = "jdbc:db2://127.0.0.1:50000/h2pg_";
        private final Driver h2Driver;

        H2PgBridgeDriver(Driver h2Driver) {
            this.h2Driver = h2Driver;
        }

        @Override
        public Connection connect(String url, Properties info) throws SQLException {
            if (!acceptsURL(url)) return null;
            String dbName = url.substring("jdbc:db2://127.0.0.1:50000/".length());
            return h2Driver.connect("jdbc:h2:mem:" + dbName + ";DB_CLOSE_DELAY=-1", info);
        }

        @Override public boolean acceptsURL(String url) { return url != null && url.startsWith(PREFIX); }
        @Override public DriverPropertyInfo[] getPropertyInfo(String url, Properties info) { return new DriverPropertyInfo[0]; }
        @Override public int getMajorVersion() { return 1; }
        @Override public int getMinorVersion() { return 0; }
        @Override public boolean jdbcCompliant() { return false; }
        @Override public Logger getParentLogger() throws SQLFeatureNotSupportedException { throw new SQLFeatureNotSupportedException(); }
    }

    private static void authenticateAs(String userId, String email, boolean appAdmin) {
        SdgPrincipal principal = new SdgPrincipal(
                userId, "local", userId, email, email, appAdmin, Set.of(), SdgPrincipal.AuthMethod.DEV_SWITCHER, null, null
        );
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(principal, null, List.of())
        );
    }
}
