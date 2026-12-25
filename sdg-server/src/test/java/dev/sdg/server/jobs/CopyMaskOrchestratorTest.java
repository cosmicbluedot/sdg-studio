package dev.sdg.server.jobs;

import dev.sdg.core.config.FpeColumnConfig;
import dev.sdg.core.config.MaskingConfig;
import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.SubsetConfig;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.generator.DataMasker;
import dev.sdg.core.generator.DataMasker.MaskStrategy;
import dev.sdg.core.generator.RunCancelledException;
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
import java.time.LocalDate;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Logger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CopyMaskOrchestratorTest {

    private static final String SCHEMA_DDL = """
            CREATE TABLE CUSTOMERS (
                ID INT PRIMARY KEY,
                FULL_NAME VARCHAR(80) NOT NULL,
                EMAIL VARCHAR(120) NOT NULL,
                ACCT_CODE VARCHAR(20) NOT NULL,
                SSN VARCHAR(20) NOT NULL,
                BIRTH_DATE DATE NOT NULL,
                NOTES VARCHAR(100) NULL
            );
            CREATE TABLE PRODUCTS (
                PROD_ID INT PRIMARY KEY,
                SKU VARCHAR(24) NOT NULL,
                TITLE VARCHAR(80) NOT NULL
            );
            CREATE TABLE ORDERS (
                ORDER_ID INT PRIMARY KEY,
                CUSTOMER_ID INT NOT NULL,
                PROD_ID INT NOT NULL,
                ORDER_YEAR INT NOT NULL,
                AMOUNT DECIMAL(10, 2) NOT NULL,
                CONSTRAINT FK_ORDERS_CUST FOREIGN KEY (CUSTOMER_ID) REFERENCES CUSTOMERS (ID),
                CONSTRAINT FK_ORDERS_PROD FOREIGN KEY (PROD_ID) REFERENCES PRODUCTS (PROD_ID)
            );
            """;

    private static H2BridgeDriver bridgeDriver;

    @BeforeAll
    static void registerBridgeDriver() throws SQLException {
        Driver h2Driver = DriverManager.getDriver("jdbc:h2:mem:probe");
        bridgeDriver = new H2BridgeDriver(h2Driver);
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
    private RunEventBroadcaster broadcaster;
    private WorkspaceService workspaceService;
    private CopyMaskOrchestrator orchestrator;
    private List<Object> domainEvents;

    @BeforeEach
    void setUp() throws Exception {
        props = new SdgProperties(
                "SDG Studio",
                tempDir.resolve("workspaces").toString(),
                tempDir.resolve("drivers").toString(),
                tempDir.resolve("output").toString(),
                tempDir.resolve("runs").toString(),
                tempDir.resolve("examples").toString(),
                true, true, false, true, List.of(), 4, 120, "filesystem",
                null, new SdgProperties.AuthProperties("none", null), null
        );
        FilesystemWorkspaceStore wsStore = new FilesystemWorkspaceStore(props);
        FilesystemArtifactStore artifactStore = new FilesystemArtifactStore(props);
        runStore = new FilesystemRunStore(artifactStore);
        LoggingAuditStore auditStore = new LoggingAuditStore();
        InMemorySecurityRepository secRepo = new InMemorySecurityRepository();
        AuthorizationService authz = new AuthorizationService(props, secRepo, auditStore);
        ServerSecretService secrets = new ServerSecretService(props);
        LiveDatabaseService liveDb = new LiveDatabaseService(secrets);
        DriverManagementService driverMgmt = new DriverManagementService(props);
        domainEvents = new CopyOnWriteArrayList<>();
        ApplicationEventPublisher publisher = domainEvents::add;

        workspaceService = new WorkspaceService(
                props, wsStore, auditStore, secRepo, authz, liveDb, driverMgmt, publisher
        );
        broadcaster = new RunEventBroadcaster(null, runStore, publisher, props, secrets);
        orchestrator = new CopyMaskOrchestrator(workspaceService, runStore, broadcaster, props, secrets);

        workspaceService.createWorkspace(new ApiDtos.CreateWorkspaceRequest("cm-ws", DialectType.GENERIC, 42L, 10));
        workspaceService.uploadDdl("cm-ws", "schema.sql", SCHEMA_DDL, null);
    }

    @AfterEach
    void tearDown() {
        if (broadcaster != null) {
            broadcaster.shutdown();
        }
    }

    @Test
    void executesSequentialCopyAndMaskAcrossStrategiesExportsAndVerifiesFkIntegrity() throws Exception {
        String srcUrl = freshH2Url("seq_src");
        String tgtUrl = freshH2Url("seq_tgt");
        seedSourceAndTarget(srcUrl, tgtUrl);

        Map<String, Map<String, MaskStrategy>> masks = new LinkedHashMap<>();
        masks.put("CUSTOMERS", Map.of(
                "ID", MaskStrategy.FPE_INTEGER,
                "FULL_NAME", MaskStrategy.FULL_NAME,
                "EMAIL", MaskStrategy.EMAIL,
                "ACCT_CODE", MaskStrategy.FPE_FORMAT,
                "SSN", MaskStrategy.HASH_PRESERVE_FORMAT,
                "BIRTH_DATE", MaskStrategy.DATE_SHIFT,
                "NOTES", MaskStrategy.NULLIFY
        ));
        masks.put("ORDERS", Map.of(
                "CUSTOMER_ID", MaskStrategy.FPE_INTEGER
        ));

        FpeColumnConfig sharedIdFpe = FpeColumnConfig.of("shared_cust_id", null, null);
        FpeColumnConfig acctFpe = FpeColumnConfig.of("acct", 4, 0);
        Map<String, Map<String, FpeColumnConfig>> fpeOpts = Map.of(
                "CUSTOMERS", Map.of("ID", sharedIdFpe, "ACCT_CODE", acctFpe),
                "ORDERS", Map.of("CUSTOMER_ID", sharedIdFpe)
        );

        List<ExportFormat> formats = List.of(
                ExportFormat.JDBC, ExportFormat.SQL, ExportFormat.CSV,
                ExportFormat.JSON, ExportFormat.NDJSON, ExportFormat.PARQUET
        );
        RunRecord record = new RunRecord(
                "mask-seq-1", "cm-ws", formats, runStore.allocateOutputDir("cm-ws", "mask-seq-1")
        );
        runStore.register(record);
        SseEmitter subscriber = broadcaster.subscribe(record);

        ApiDtos.CopyMaskRequest req = new ApiDtos.CopyMaskRequest(
                null,
                srcUrl, "sa", "", DialectType.GENERIC,
                tgtUrl, "sa", "",
                JdbcBatchExporter.LoadMode.APPEND, true, false,
                MaskingConfig.FkHandlingMode.FK_COHERENT, false, true,
                formats, 42L, "master-key", 100, 10, 1,
                List.of(), Map.of(), Map.of(),
                masks, null, fpeOpts,
                BulkLoadMode.AUTO, false, true
        );

        ProjectConfig cfg = workspaceService.getConfig("cm-ws");
        JdbcCopyAndMaskRunner.CopyMaskSummary summary = orchestrator.execute(record, cfg, req);

        // Run status, audit summary, post-load counts, manifest, and exported files
        assertThat(record.status()).isEqualTo("COMPLETED");
        assertThat(record.finishedAt()).isNotNull();
        assertThat(record.currentTable()).isNull();
        assertThat(summary.totalRowsCopied()).isEqualTo(11L); // 3 customers + 2 products + 6 orders
        assertThat(summary.totalValuesMasked()).isGreaterThan(0L);
        assertThat(summary.piiLeakChecksFailed()).isZero();
        assertThat(summary.parallelismUsed()).isEqualTo(1);
        assertThat(summary.fkMode()).isEqualTo(MaskingConfig.FkHandlingMode.FK_COHERENT);
        assertThat(summary.rowsByTable())
                .containsEntry("CUSTOMERS", 3L)
                .containsEntry("PRODUCTS", 2L)
                .containsEntry("ORDERS", 6L);
        assertThat(summary.maskedColumns()).isNotEmpty();

        assertThat(record.rowsEmitted().get()).isEqualTo(11L);
        assertThat(record.copyMaskAudit()).isNotNull();
        assertThat(record.copyMaskAudit().totalRowsCopied()).isEqualTo(11L);
        assertThat(record.copyMaskAudit().piiLeakChecksFailed()).isZero();
        assertThat(record.copyMaskAudit().bulkLoadReport()).isNotNull();
        assertThat(record.postLoadCounts())
                .containsEntry("CUSTOMERS", 3L)
                .containsEntry("PRODUCTS", 2L)
                .containsEntry("ORDERS", 6L);
        assertThat(record.manifestsByDataSource()).containsKey("default");
        assertThat(Files.isRegularFile(record.manifestsByDataSource().get("default"))).isTrue();
        assertThat(record.exportedFiles())
                .anyMatch(f -> f.startsWith("sql/"))
                .anyMatch(f -> f.startsWith("csv/"))
                .anyMatch(f -> f.startsWith("json/"))
                .anyMatch(f -> f.startsWith("ndjson/"))
                .anyMatch(f -> f.startsWith("parquet/"))
                .anyMatch(f -> f.startsWith("bulk-loaders/"));

        // Subscriber completed and domain event published
        assertThatThrownBy(() -> subscriber.send(SseEmitter.event().data("after-complete")))
                .isInstanceOf(IllegalStateException.class);
        assertThat(domainEvents).anySatisfy(ev -> {
            assertThat(ev).isInstanceOf(SdgDomainEvent.class);
            SdgDomainEvent de = (SdgDomainEvent) ev;
            assertThat(de.eventType()).isEqualTo(WebhookModels.EVENT_RUN_COMPLETED);
            assertThat(de.projectName()).isEqualTo("cm-ws");
        });

        // Verify target H2 database rows are masked and FK-coherent
        DataMasker verifierMasker = new DataMasker(42L, Locale.US, "master-key");
        try (Connection tgt = DriverManager.getConnection(tgtUrl, "sa", "");
             Statement st = tgt.createStatement()) {
            assertThat(countRows(tgt, "CUSTOMERS")).isEqualTo(3);
            assertThat(countRows(tgt, "PRODUCTS")).isEqualTo(2);
            assertThat(countRows(tgt, "ORDERS")).isEqualTo(6);

            Set<Integer> maskedCustIds = new HashSet<>();
            Set<Integer> decryptedIds = new HashSet<>();
            Set<LocalDate> originalDates = Set.of(
                    LocalDate.of(1990, 5, 15), LocalDate.of(1985, 8, 20), LocalDate.of(1992, 11, 3)
            );
            Set<String> originalSsns = Set.of("123-45-6789", "987-65-4321", "555-44-3333");

            try (ResultSet rs = st.executeQuery(
                    "SELECT ID, EMAIL, ACCT_CODE, SSN, BIRTH_DATE, NOTES FROM CUSTOMERS")) {
                while (rs.next()) {
                    int mId = rs.getInt(1);
                    String email = rs.getString(2);
                    String acct = rs.getString(3);
                    String ssn = rs.getString(4);
                    LocalDate dob = rs.getDate(5).toLocalDate();
                    String notes = rs.getString(6);

                    maskedCustIds.add(mId);
                    decryptedIds.add((Integer) verifierMasker.unmaskValue(mId, MaskStrategy.FPE_INTEGER, sharedIdFpe));
                    assertThat(email).endsWith("@example.test").doesNotContain("corp.real");
                    assertThat(acct).startsWith("CUST-");
                    assertThat(ssn).matches("\\d{3}-\\d{2}-\\d{4}").isNotIn(originalSsns);
                    assertThat(dob).isNotIn(originalDates);
                    assertThat(notes).isNull();
                }
            }
            assertThat(decryptedIds).containsExactlyInAnyOrder(1001, 1002, 1003);

            // Every ORDERS.CUSTOMER_ID matches an encrypted CUSTOMERS.ID (FK integrity preserved)
            try (ResultSet rs = st.executeQuery("SELECT CUSTOMER_ID FROM ORDERS")) {
                int orderRows = 0;
                while (rs.next()) {
                    assertThat(maskedCustIds).contains(rs.getInt(1));
                    orderRows++;
                }
                assertThat(orderRows).isEqualTo(6);
            }
        }
    }

    @Test
    void executesParallelMigrationWithCleanAndLoadAndWritesSharedManifest() throws Exception {
        String srcUrl = freshH2Url("par_src");
        String tgtUrl = freshH2Url("par_tgt");
        seedSourceAndTarget(srcUrl, tgtUrl);

        // Insert stale rows into target that CLEAN_AND_LOAD must wipe first
        try (Connection tgt = DriverManager.getConnection(tgtUrl, "sa", "");
             Statement st = tgt.createStatement()) {
            st.execute("INSERT INTO CUSTOMERS VALUES (9999, 'Stale User', 'stale@old.local', 'STAL-0001', '000-00-0000', DATE '1970-01-01', 'old')");
            st.execute("INSERT INTO PRODUCTS VALUES (99, 'SKU-OLD', 'Old Item')");
            st.execute("INSERT INTO ORDERS VALUES (9999, 9999, 99, 2020, 1.00)");
        }

        List<ExportFormat> formats = List.of(ExportFormat.JDBC, ExportFormat.CSV);
        RunRecord record = new RunRecord(
                "mask-par-1", "cm-ws", formats, runStore.allocateOutputDir("cm-ws", "mask-par-1")
        );
        runStore.register(record);

        ApiDtos.CopyMaskRequest req = new ApiDtos.CopyMaskRequest(
                null,
                srcUrl, "sa", "", DialectType.GENERIC,
                tgtUrl, "sa", "",
                JdbcBatchExporter.LoadMode.CLEAN_AND_LOAD, true, false,
                MaskingConfig.FkHandlingMode.FK_COHERENT, false, true,
                formats, 77L, "par-secret", 100, 10, 2,
                List.of(), Map.of(), Map.of(),
                Map.of("CUSTOMERS", Map.of(
                        "EMAIL", MaskStrategy.EMAIL,
                        "FULL_NAME", MaskStrategy.FULL_NAME,
                        "SSN", MaskStrategy.SSN,
                        "BIRTH_DATE", MaskStrategy.DATE_SHIFT,
                        "NOTES", MaskStrategy.TEXT_REDACT)),
                null, Map.of(),
                BulkLoadMode.AUTO, false, false
        );

        ProjectConfig cfg = workspaceService.getConfig("cm-ws");
        JdbcCopyAndMaskRunner.CopyMaskSummary summary = orchestrator.execute(record, cfg, req);

        assertThat(record.status()).isEqualTo("COMPLETED");
        assertThat(summary.totalRowsCopied()).isEqualTo(11L);
        assertThat(summary.piiLeakChecksFailed()).isZero();
        assertThat(record.bulkLoadReport()).isNotNull();
        assertThat(record.bulkLoadReport().tables()).hasSize(3);
        assertThat(record.manifestsByDataSource()).containsKey("default");
        assertThat(Files.isRegularFile(record.manifestsByDataSource().get("default"))).isTrue();

        try (Connection tgt = DriverManager.getConnection(tgtUrl, "sa", "")) {
            assertThat(countRows(tgt, "CUSTOMERS")).isEqualTo(3);
            assertThat(countRows(tgt, "ORDERS")).isEqualTo(6);
            try (Statement st = tgt.createStatement();
                 ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM CUSTOMERS WHERE ID = 9999")) {
                rs.next();
                assertThat(rs.getInt(1)).isZero();
            }
        }
    }

    @Test
    void executesSubsetWithWhereClauseCleanAndLoadAndAutoPiiFallback() throws Exception {
        String srcUrl = freshH2Url("sub_src");
        String tgtUrl = freshH2Url("sub_tgt");
        seedSourceAndTarget(srcUrl, tgtUrl);

        // Pre-populate target with a row to confirm CLEAN_AND_LOAD clears it before loading the subset
        try (Connection tgt = DriverManager.getConnection(tgtUrl, "sa", "");
             Statement st = tgt.createStatement()) {
            st.execute("INSERT INTO CUSTOMERS VALUES (8888, 'Old Target', 'old@target.local', 'OLD-0001', '111-11-1111', DATE '1980-01-01', 'stale')");
        }

        SubsetConfig subset = new SubsetConfig();
        subset.setEnabled(true);
        subset.setAnchorTable("ORDERS");
        subset.setMode(SubsetConfig.SampleMode.WHERE_ONLY);
        subset.setWhereClause("ORDER_YEAR = 2026");
        subset.setIncludeUpward(true);
        subset.setIncludeDownward(true);
        // Leave subset.seed null to exercise CopyMaskOrchestrator.withDefaultSeed(...)
        subset.setSeed(null);

        List<ExportFormat> formats = List.of(ExportFormat.JDBC);
        RunRecord record = new RunRecord(
                "mask-sub-1", "cm-ws", formats, runStore.allocateOutputDir("cm-ws", "mask-sub-1")
        );
        runStore.register(record);

        // masksByTable = null + empty saved masking exercises auto PII detection fallback
        ApiDtos.CopyMaskRequest req = new ApiDtos.CopyMaskRequest(
                null,
                srcUrl, "sa", "", DialectType.GENERIC,
                tgtUrl, "sa", "",
                JdbcBatchExporter.LoadMode.CLEAN_AND_LOAD, true, false,
                MaskingConfig.FkHandlingMode.FK_COHERENT, false, true,
                formats, 99L, "subset-secret", 100, 10, 1,
                List.of(), Map.of(), Map.of(),
                null, subset, Map.of(),
                BulkLoadMode.JDBC_BATCH, false, false
        );

        ProjectConfig cfg = workspaceService.getConfig("cm-ws");
        JdbcCopyAndMaskRunner.CopyMaskSummary summary = orchestrator.execute(record, cfg, req);

        assertThat(record.status()).isEqualTo("COMPLETED");
        assertThat(summary.rowsByTable())
                .containsEntry("ORDERS", 3L)
                .containsEntry("CUSTOMERS", 2L) // Only customers 1001 & 1002 placed 2026 orders
                .containsEntry("PRODUCTS", 1L); // Only product 1 referenced by 2026 orders
        assertThat(summary.totalValuesMasked()).isGreaterThan(0L);
        assertThat(summary.piiLeakChecksFailed()).isZero();

        try (Connection tgt = DriverManager.getConnection(tgtUrl, "sa", "")) {
            assertThat(countRows(tgt, "CUSTOMERS")).isEqualTo(2);
            assertThat(countRows(tgt, "ORDERS")).isEqualTo(3);
            assertThat(countRows(tgt, "PRODUCTS")).isEqualTo(1);
            try (Statement st = tgt.createStatement();
                 ResultSet rs = st.executeQuery("SELECT EMAIL, FULL_NAME FROM CUSTOMERS")) {
                while (rs.next()) {
                    assertThat(rs.getString(1)).endsWith("@example.test").doesNotContain("corp.real");
                    assertThat(rs.getString(2)).doesNotContain("Real");
                }
            }
        }
    }

    @Test
    void executesPreflightDryRunPreviewWithAndWithoutTargetAndSavedMaskingPolicy() throws Exception {
        String srcBridge = freshBridgeUrl("prev_src");
        String tgtBridge = freshBridgeUrl("prev_tgt");
        seedSourceAndTarget(srcBridge, tgtBridge);

        // Persist a saved masking policy on workspace config to test fallback resolution
        ProjectConfig cfg = workspaceService.getConfig("cm-ws");
        MaskingConfig saved = new MaskingConfig();
        saved.setSeed(55L);
        saved.setFkMode(MaskingConfig.FkHandlingMode.FK_COHERENT);
        saved.setTables(Map.of(
                "CUSTOMERS", Map.of(
                        "EMAIL", MaskStrategy.EMAIL,
                        "FULL_NAME", MaskStrategy.FULL_NAME
                )
        ));
        cfg.setMasking(saved);
        workspaceService.saveConfig("cm-ws", cfg);

        SubsetConfig subset = new SubsetConfig();
        subset.setEnabled(true);
        subset.setAnchorTable("ORDERS");
        subset.setMode(SubsetConfig.SampleMode.WHERE_ONLY);
        subset.setWhereClause("ORDER_YEAR = 2026");

        // 1. Preview with both source and target DBs (verifies pre-flight target compatibility + saved masks)
        ApiDtos.CopyMaskPreviewRequest withTargetReq = new ApiDtos.CopyMaskPreviewRequest(
                null,
                srcBridge, "sa", "", DialectType.GENERIC,
                tgtBridge, "sa", "",
                null, null, "preview-secret", 3,
                List.of(), Map.of(), null, subset, null
        );
        JdbcCopyAndMaskRunner.DryRunPreview withTarget = orchestrator.preview("cm-ws", withTargetReq);
        assertThat(withTarget.zeroPiiLeakVerified()).isTrue();
        assertThat(withTarget.targetChecked()).isTrue();
        assertThat(withTarget.fkMode()).isEqualTo(MaskingConfig.FkHandlingMode.FK_COHERENT);
        assertThat(withTarget.tables()).isNotEmpty();
        assertThat(withTarget.tables()).allSatisfy(tp -> assertThat(tp.targetTableExists()).isTrue());

        // 2. Preview without target DB and explicit includedTables + whereClause + masks
        ApiDtos.CopyMaskPreviewRequest sourceOnlyReq = new ApiDtos.CopyMaskPreviewRequest(
                null,
                srcBridge, "sa", "", null,
                null, null, null,
                MaskingConfig.FkHandlingMode.IGNORE_FKS, 123L, "preview-secret", 2,
                List.of("CUSTOMERS"), Map.of("CUSTOMERS", "ID <= 1002"),
                Map.of("CUSTOMERS", Map.of("EMAIL", MaskStrategy.EMAIL)),
                null, Map.of()
        );
        JdbcCopyAndMaskRunner.DryRunPreview sourceOnly = orchestrator.preview("cm-ws", sourceOnlyReq);
        assertThat(sourceOnly.targetChecked()).isFalse();
        assertThat(sourceOnly.zeroPiiLeakVerified()).isTrue();
        assertThat(sourceOnly.tables()).hasSize(1);
        assertThat(sourceOnly.tables().getFirst().table()).isEqualTo("CUSTOMERS");
        assertThat(sourceOnly.tables().getFirst().sourcePreviewed()).isEqualTo(2L);

        // 3. Preview rejects disallowed JDBC scheme
        ApiDtos.CopyMaskPreviewRequest badUrlReq = new ApiDtos.CopyMaskPreviewRequest(
                null,
                "jdbc:h2:mem:blocked_preview", "sa", "", DialectType.GENERIC,
                null, null, null,
                null, null, null, 2, null, null, null, null, null
        );
        assertThatThrownBy(() -> orchestrator.preview("cm-ws", badUrlReq))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("Unsupported or disallowed JDBC scheme");
    }

    @Test
    void validatesRequestsAndEnforcesSecurityAndPolicyGuards() throws Exception {
        // 1. Invalid / disallowed JDBC scheme
        assertThatThrownBy(() -> orchestrator.validateRequest(requestWithUrls(
                "jdbc:h2:mem:not_allowed", null, List.of(ExportFormat.SQL), false, false)))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("Unsupported or disallowed JDBC scheme");

        // 2. Blocked cloud metadata SSRF host
        assertThatThrownBy(() -> orchestrator.validateRequest(requestWithUrls(
                "jdbc:postgresql://169.254.169.254:5432/app", null, List.of(ExportFormat.SQL), false, false)))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("metadata");

        // 3. MySQL LOAD DATA LOCAL INFILE disabled by server policy
        assertThatThrownBy(() -> orchestrator.validateRequest(requestWithUrls(
                "jdbc:mysql://127.0.0.1:3306/src", null, List.of(ExportFormat.SQL), false, true)))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("LOCAL INFILE");

        // 4. JDBC output selected without targetJdbcUrl
        assertThatThrownBy(() -> orchestrator.validateRequest(requestWithUrls(
                "jdbc:postgresql://127.0.0.1:5432/src", "  ", List.of(ExportFormat.JDBC), false, false)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("targetJdbcUrl is required");

        // 5. Same source and target rejected unless allowSameDatabase=true
        assertThatThrownBy(() -> orchestrator.validateRequest(requestWithUrls(
                "jdbc:postgresql://127.0.0.1:5432/same_db",
                "jdbc:postgresql://127.0.0.1:5432/same_db",
                List.of(ExportFormat.JDBC), false, false)))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("Safety Guard");

        // 6. Explicit allowSameDatabase=true passes
        orchestrator.validateRequest(requestWithUrls(
                "jdbc:postgresql://127.0.0.1:5432/same_db",
                "jdbc:postgresql://127.0.0.1:5432/same_db",
                List.of(ExportFormat.JDBC), true, false));

        // 7. Distinct valid PostgreSQL URLs pass
        orchestrator.validateRequest(requestWithUrls(
                "jdbc:postgresql://127.0.0.1:5432/src_db",
                "jdbc:postgresql://127.0.0.1:5432/tgt_db",
                List.of(ExportFormat.JDBC), false, false));

        // 8. execute() also guards allowLocalInfile policy directly
        RunRecord policyRec = new RunRecord(
                "mask-policy-1", "cm-ws", List.of(ExportFormat.SQL),
                runStore.allocateOutputDir("cm-ws", "mask-policy-1")
        );
        ApiDtos.CopyMaskRequest localInfileReq = requestWithUrls(
                freshH2Url("pol_src"), null, List.of(ExportFormat.SQL), false, true);
        ProjectConfig cfg = workspaceService.getConfig("cm-ws");
        assertThatThrownBy(() -> orchestrator.execute(policyRec, cfg, localInfileReq))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("LOCAL INFILE");
    }

    @Test
    void handlesDisableTargetFksNativeOnlyFailureConnectionFailureAndCooperativeCancellation() throws Exception {
        String srcUrl = freshBridgeUrl("err_src");
        String tgtUrl = freshBridgeUrl("err_tgt");
        seedSourceAndTarget(srcUrl, tgtUrl);
        ProjectConfig cfg = workspaceService.getConfig("cm-ws");

        // 1. DISABLE_TARGET_FKS exercises TargetFkManager suspend + close + warning aggregation
        RunRecord fkRec = new RunRecord(
                "mask-fk-1", "cm-ws", List.of(ExportFormat.JDBC),
                runStore.allocateOutputDir("cm-ws", "mask-fk-1")
        );
        runStore.register(fkRec);
        ApiDtos.CopyMaskRequest disableFkReq = new ApiDtos.CopyMaskRequest(
                null,
                srcUrl, "sa", "", DialectType.GENERIC,
                tgtUrl, "sa", "",
                JdbcBatchExporter.LoadMode.CLEAN_AND_LOAD, true, false,
                MaskingConfig.FkHandlingMode.DISABLE_TARGET_FKS, false, true,
                List.of(ExportFormat.JDBC), 42L, "s", 100, 10, 1,
                List.of(), Map.of(), Map.of(),
                Map.of("CUSTOMERS", Map.of(
                        "EMAIL", MaskStrategy.EMAIL,
                        "FULL_NAME", MaskStrategy.FULL_NAME,
                        "SSN", MaskStrategy.SSN,
                        "BIRTH_DATE", MaskStrategy.DATE_SHIFT,
                        "NOTES", MaskStrategy.TEXT_REDACT)),
                null, Map.of(),
                BulkLoadMode.JDBC_BATCH, false, false
        );
        JdbcCopyAndMaskRunner.CopyMaskSummary fkSummary = orchestrator.execute(fkRec, cfg, disableFkReq);
        assertThat(fkRec.status()).isEqualTo("COMPLETED");
        assertThat(fkSummary.fkMode()).isEqualTo(MaskingConfig.FkHandlingMode.DISABLE_TARGET_FKS);
        assertThat(fkSummary.warnings()).anyMatch(w -> w.contains("Skipped FK suspend"));

        // 2. Parallel NATIVE_ONLY fails cleanly when native bulk loader is unavailable on H2
        RunRecord nativeRec = new RunRecord(
                "mask-native-fail", "cm-ws", List.of(ExportFormat.JDBC),
                runStore.allocateOutputDir("cm-ws", "mask-native-fail")
        );
        runStore.register(nativeRec);
        ApiDtos.CopyMaskRequest nativeOnlyReq = new ApiDtos.CopyMaskRequest(
                null,
                freshH2Url("nat_src"), "sa", "", DialectType.GENERIC,
                tgtUrl, "sa", "",
                JdbcBatchExporter.LoadMode.APPEND, true, false,
                MaskingConfig.FkHandlingMode.FK_COHERENT, false, true,
                List.of(ExportFormat.JDBC), 42L, "s", 100, 10, 2,
                List.of(), Map.of(), Map.of(), null, null, Map.of(),
                BulkLoadMode.NATIVE_ONLY, false, false
        );
        seedSourceAndTarget(nativeOnlyReq.sourceJdbcUrl(), freshH2Url("unused_tgt"));
        assertThatThrownBy(() -> orchestrator.execute(nativeRec, cfg, nativeOnlyReq))
                .hasMessageContaining("NATIVE_ONLY");

        // 3. Connection failure when source DB does not exist
        RunRecord connFailRec = new RunRecord(
                "mask-conn-fail", "cm-ws", List.of(ExportFormat.SQL),
                runStore.allocateOutputDir("cm-ws", "mask-conn-fail")
        );
        runStore.register(connFailRec);
        ApiDtos.CopyMaskRequest missingDbReq = new ApiDtos.CopyMaskRequest(
                null,
                "jdbc:h2:mem:nonexistent_db_" + UUID.randomUUID().toString().replace("-", "") + ";IFEXISTS=TRUE",
                "sa", "", DialectType.GENERIC,
                null, null, null,
                null, true, false,
                MaskingConfig.FkHandlingMode.FK_COHERENT, false, true,
                List.of(ExportFormat.SQL), 42L, "s", 100, 10, 1,
                List.of(), Map.of(), Map.of(), null, null, Map.of(),
                BulkLoadMode.AUTO, false, false
        );
        assertThatThrownBy(() -> orchestrator.execute(connFailRec, cfg, missingDbReq))
                .isInstanceOf(SQLException.class);

        // 4. Cooperative cancellation transitions run to CANCELLED and completes subscribers
        RunRecord cancelRec = new RunRecord(
                "mask-cancel-1", "cm-ws", List.of(ExportFormat.SQL),
                runStore.allocateOutputDir("cm-ws", "mask-cancel-1")
        );
        runStore.register(cancelRec);
        SseEmitter cancelSub = broadcaster.subscribe(cancelRec);
        cancelRec.requestCancel();

        ApiDtos.CopyMaskRequest cancelReq = new ApiDtos.CopyMaskRequest(
                null,
                srcUrl, "sa", "", DialectType.GENERIC,
                null, null, null,
                null, true, false,
                MaskingConfig.FkHandlingMode.FK_COHERENT, false, true,
                List.of(ExportFormat.SQL), 42L, "s", 100, 10, 1,
                List.of(), Map.of(), Map.of(), null, null, Map.of(),
                BulkLoadMode.AUTO, false, false
        );
        assertThatThrownBy(() -> orchestrator.execute(cancelRec, cfg, cancelReq))
                .isInstanceOf(RunCancelledException.class);
        assertThat(cancelRec.status()).isEqualTo("CANCELLED");
        assertThat(cancelRec.error()).isNull();
        assertThat(cancelRec.currentTable()).isNull();
        assertThat(cancelRec.finishedAt()).isNotNull();
        assertThatThrownBy(() -> cancelSub.send(SseEmitter.event().data("after-cancel")))
                .isInstanceOf(IllegalStateException.class);
    }

    private static ApiDtos.CopyMaskRequest requestWithUrls(
            String srcUrl,
            String tgtUrl,
            List<ExportFormat> formats,
            boolean allowSameDatabase,
            boolean allowLocalInfile
    ) {
        return new ApiDtos.CopyMaskRequest(
                null,
                srcUrl, "sa", "", DialectType.GENERIC,
                tgtUrl, "sa", "",
                JdbcBatchExporter.LoadMode.APPEND, true, allowSameDatabase,
                MaskingConfig.FkHandlingMode.FK_COHERENT, false, true,
                formats, 42L, "s", 100, 10, 1,
                List.of(), Map.of(), Map.of(), Map.of(), null, Map.of(),
                BulkLoadMode.AUTO, allowLocalInfile, false
        );
    }

    private static void seedSourceAndTarget(String srcUrl, String tgtUrl) throws SQLException {
        try (Connection src = DriverManager.getConnection(srcUrl, "sa", "");
             Statement st = src.createStatement()) {
            st.execute(SCHEMA_DDL);
            st.execute("INSERT INTO CUSTOMERS VALUES (1001, 'Alice Real', 'alice@corp.real', 'CUST-0001', '123-45-6789', DATE '1990-05-15', 'vip customer')");
            st.execute("INSERT INTO CUSTOMERS VALUES (1002, 'Bob Real', 'bob@corp.real', 'CUST-0002', '987-65-4321', DATE '1985-08-20', 'internal note')");
            st.execute("INSERT INTO CUSTOMERS VALUES (1003, 'Carol Real', 'carol@corp.real', 'CUST-0003', '555-44-3333', DATE '1992-11-03', 'legacy note')");

            st.execute("INSERT INTO PRODUCTS VALUES (1, 'SKU-100', 'Widget Alpha')");
            st.execute("INSERT INTO PRODUCTS VALUES (2, 'SKU-200', 'Widget Beta')");

            st.execute("INSERT INTO ORDERS VALUES (501, 1001, 1, 2026, 49.99)");
            st.execute("INSERT INTO ORDERS VALUES (502, 1001, 1, 2026, 89.50)");
            st.execute("INSERT INTO ORDERS VALUES (503, 1002, 1, 2026, 120.00)");
            st.execute("INSERT INTO ORDERS VALUES (504, 1002, 2, 2024, 30.00)");
            st.execute("INSERT INTO ORDERS VALUES (505, 1003, 2, 2024, 75.00)");
            st.execute("INSERT INTO ORDERS VALUES (506, 1003, 2, 2024, 19.95)");
        }
        try (Connection tgt = DriverManager.getConnection(tgtUrl, "sa", "");
             Statement st = tgt.createStatement()) {
            st.execute(SCHEMA_DDL);
        }
    }

    private static int countRows(Connection conn, String table) throws SQLException {
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + table)) {
            return rs.next() ? rs.getInt(1) : 0;
        }
    }

    private static String freshH2Url(String prefix) {
        return "jdbc:h2:mem:cm_" + prefix + "_" + UUID.randomUUID().toString().replace("-", "") + ";DB_CLOSE_DELAY=-1";
    }

    private static String freshBridgeUrl(String prefix) {
        return H2BridgeDriver.PREFIX + prefix + "_" + UUID.randomUUID().toString().replace("-", "");
    }

    private static final class H2BridgeDriver implements Driver {
        static final String PREFIX = "jdbc:db2://127.0.0.1:50000/h2cm_";
        private final Driver h2Driver;

        H2BridgeDriver(Driver h2Driver) {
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
