package dev.sdg.server;

import dev.sdg.core.config.FpeAlgorithm;
import dev.sdg.core.config.FpeColumnConfig;
import dev.sdg.core.config.MaskingConfig;
import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.TargetProjectionConfig;
import dev.sdg.core.dialect.DialectId;
import dev.sdg.core.generator.DataMasker;
import dev.sdg.core.generator.DataMasker.MaskStrategy;
import dev.sdg.core.generator.RowSink;
import dev.sdg.core.plugin.PluginRegistry;
import dev.sdg.core.plugin.PluginSinkContext;
import dev.sdg.core.plugin.RowSinkProvider;
import dev.sdg.core.security.JdbcSecurityValidator;
import dev.sdg.exporters.ExportFormat;
import dev.sdg.exporters.JdbcCopyAndMaskRunner;
import dev.sdg.server.jobs.CopyMaskOrchestrator;
import dev.sdg.server.jobs.GenerationOrchestrator;
import dev.sdg.server.jobs.RunEventBroadcaster;
import dev.sdg.server.security.AuthorizationService;
import dev.sdg.server.security.InMemorySecurityRepository;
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

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.DriverManager;
import java.sql.DriverPropertyInfo;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.logging.Logger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Tests server-mode DuckDB JDBC security validation and end-to-end orchestration
 * for Delta Lake, Debezium CDC, Document NDJSON, Elasticsearch _bulk, plugin sinks,
 * and Copy-Mask FPE sharing parity.
 */
class V011OrchestrationAndSecurityTest {

    private static final String SCHEMA_DDL = """
            CREATE TABLE CUSTOMERS (
                ID INT PRIMARY KEY,
                FULL_NAME VARCHAR(80) NOT NULL,
                EMAIL VARCHAR(120) NOT NULL,
                ACCT_CODE VARCHAR(20) NOT NULL
            );
            CREATE TABLE ORDERS (
                ORDER_ID INT PRIMARY KEY,
                CUSTOMER_ID INT NOT NULL REFERENCES CUSTOMERS(ID),
                AMOUNT DECIMAL(10,2) NOT NULL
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
    private LiveDatabaseService liveDb;
    private GenerationOrchestrator genOrchestrator;
    private CopyMaskOrchestrator copyMaskOrchestrator;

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
        new WebConfig(props);
        FilesystemWorkspaceStore wsStore = new FilesystemWorkspaceStore(props);
        FilesystemArtifactStore artifactStore = new FilesystemArtifactStore(props);
        runStore = new FilesystemRunStore(artifactStore);
        LoggingAuditStore auditStore = new LoggingAuditStore();
        InMemorySecurityRepository secRepo = new InMemorySecurityRepository();
        AuthorizationService authz = new AuthorizationService(props, secRepo, auditStore);
        ServerSecretService secrets = new ServerSecretService(props);
        liveDb = new LiveDatabaseService(secrets);
        DriverManagementService driverMgmt = new DriverManagementService(props);

        workspaceService = new WorkspaceService(
                props, wsStore, auditStore, secRepo, authz, liveDb, driverMgmt, e -> {}
        );
        broadcaster = new RunEventBroadcaster(null, runStore, e -> {}, props, secrets);
        genOrchestrator = new GenerationOrchestrator(workspaceService, runStore, broadcaster, props, null, null);
        copyMaskOrchestrator = new CopyMaskOrchestrator(workspaceService, runStore, broadcaster, props, secrets);
    }

    @AfterEach
    void tearDown() {
        if (broadcaster != null) {
            broadcaster.shutdown();
        }
    }

    @Test
    void serverModeRejectsFileBackedDuckDbUrlsWhileAllowingInMemory() {
        assertThat(JdbcSecurityValidator.isServerMode()).isTrue();
        JdbcSecurityValidator.validateJdbcUrl("jdbc:duckdb::memory:");
        JdbcSecurityValidator.validateJdbcUrl("jdbc:duckdb:");

        ApiDtos.DbTestResponse fileResp = liveDb.testConnection(
                new ApiDtos.DbConnectionRequest("jdbc:duckdb:/tmp/secret.duckdb", null, null,
                        DialectId.DUCKDB, List.of(), null, List.of()));
        assertThat(fileResp.connected()).isFalse();
        assertThat(fileResp.error()).containsIgnoringCase("duckdb");

        assertThatThrownBy(() -> liveDb.discoverSchemas(
                new ApiDtos.DbConnectionRequest("jdbc:duckdb:/tmp/secret.duckdb", null, null,
                        DialectId.DUCKDB, List.of(), null, List.of())))
                .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> liveDb.discoverSchemas(
                new ApiDtos.DbConnectionRequest("jdbc:duckdb:local.duckdb", null, null,
                        DialectId.DUCKDB, List.of(), null, List.of())))
                .isInstanceOf(SecurityException.class);
    }

    @Test
    void validatesSecretResolvedJdbcUrlsBeforeOpeningCopyMaskConnections() throws Exception {
        Map<String, String> fakeEnv = Map.of(
                "SDG_DB_UNSAFE_SRC", "jdbc:duckdb:/etc/passwd",
                "SDG_DB_VALID_SRC", H2BridgeDriver.PREFIX + "secret_ok_" + UUID.randomUUID().toString().replace("-", ""),
                "SDG_DB_UNSAFE_TGT", "jdbc:h2:mem:evil"
        );
        ServerSecretService customSecrets = new ServerSecretService(props, null, fakeEnv::get, null);
        CopyMaskOrchestrator secretOrchestrator =
                new CopyMaskOrchestrator(workspaceService, runStore, broadcaster, props, customSecrets);

        workspaceService.createWorkspace(new ApiDtos.CreateWorkspaceRequest("sec-cm-ws", DialectId.GENERIC, 7L, 4));
        workspaceService.uploadDdl("sec-cm-ws", "schema.sql", SCHEMA_DDL, null);
        ProjectConfig cfg = workspaceService.getConfig("sec-cm-ws");

        ApiDtos.CopyMaskRequest secretSrcReq = new ApiDtos.CopyMaskRequest(
                null, "env:SDG_DB_UNSAFE_SRC", "sa", "", DialectId.GENERIC,
                "env:SDG_DB_UNSAFE_TGT", "sa", "", null, false, false,
                MaskingConfig.FkHandlingMode.IGNORE_FKS, false, true,
                List.of(ExportFormat.JDBC), 7L, "secret", 10, 10, 1,
                List.of(), Map.of(), Map.of(), Map.of(), null, Map.of(),
                null, false, false, null, false, null, null, null, false, null, null, List.of());
        secretOrchestrator.validateRequest(secretSrcReq);

        RunRecord rec1 = new RunRecord("sec-cm-1", "sec-cm-ws", List.of(ExportFormat.JDBC),
                runStore.allocateOutputDir("sec-cm-ws", "sec-cm-1"));
        assertThatThrownBy(() -> secretOrchestrator.execute(rec1, cfg, secretSrcReq))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("DuckDB");

        ApiDtos.CopyMaskRequest secretTgtReq = new ApiDtos.CopyMaskRequest(
                null, "env:SDG_DB_VALID_SRC", "sa", "", DialectId.GENERIC,
                "env:SDG_DB_UNSAFE_TGT", "sa", "", null, false, false,
                MaskingConfig.FkHandlingMode.IGNORE_FKS, false, true,
                List.of(ExportFormat.JDBC), 7L, "secret", 10, 10, 1,
                List.of(), Map.of(), Map.of(), Map.of(), null, Map.of(),
                null, false, false, null, false, null, null, null, false, null, null, List.of());
        secretOrchestrator.validateRequest(secretTgtReq);

        RunRecord rec2 = new RunRecord("sec-cm-2", "sec-cm-ws", List.of(ExportFormat.JDBC),
                runStore.allocateOutputDir("sec-cm-ws", "sec-cm-2"));
        assertThatThrownBy(() -> secretOrchestrator.execute(rec2, cfg, secretTgtReq))
                .isInstanceOf(SecurityException.class)
                .hasMessageMatching(".*(Explicitly denied JDBC URL scheme|Unsupported or disallowed JDBC scheme).*");

        ApiDtos.CopyMaskPreviewRequest previewReq = new ApiDtos.CopyMaskPreviewRequest(
                null, "env:SDG_DB_UNSAFE_SRC", "sa", "", DialectId.GENERIC,
                null, null, null, null, 7L, "secret", 2,
                List.of(), Map.of(), Map.of(), null, Map.of());
        assertThatThrownBy(() -> secretOrchestrator.preview("sec-cm-ws", previewReq))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("DuckDB");
    }

    @Test
    void orchestratesDeltaCdcDocumentElasticsearchAndPluginFormatsWithCopyMaskFpeParity() throws Exception {
        List<String> capturedPluginRows = new ArrayList<>();
        PluginRegistry.registerRowSinkProvider(new RowSinkProvider() {
            @Override public String formatId() { return "v11_test_plugin"; }
            @Override public String displayName() { return "V11 Test Plugin"; }
            @Override
            public RowSink create(PluginSinkContext ctx) {
                Path outFile = ctx.outputDir().resolve("plugin-test.txt");
                return row -> {
                    synchronized (capturedPluginRows) {
                        capturedPluginRows.add(row.tableId().name() + ":" + row.values().size());
                    }
                    try {
                        Files.createDirectories(ctx.outputDir());
                        Files.writeString(outFile, String.join("\n", capturedPluginRows), StandardCharsets.UTF_8);
                    } catch (Exception ex) {
                        throw new RuntimeException(ex);
                    }
                };
            }
        });

        workspaceService.createWorkspace(new ApiDtos.CreateWorkspaceRequest("proj-ws", DialectId.GENERIC, 42L, 4));
        workspaceService.uploadDdl("proj-ws", "schema.sql", SCHEMA_DDL, null);

        ProjectConfig cfg = workspaceService.getConfig("proj-ws");
        cfg.setDefaultRows(4);
        cfg.setTargetProjections(List.of(
                docProjection("doc-orders", TargetProjectionConfig.ProjectionType.DOCUMENT_NDJSON),
                streamProjection("cdc-orders", TargetProjectionConfig.ProjectionType.CDC_DEBEZIUM, "sdg.test"),
                streamProjection("es-orders", TargetProjectionConfig.ProjectionType.ELASTICSEARCH_BULK, "sdg_idx")
        ));
        workspaceService.saveConfig("proj-ws", cfg);

        List<ExportFormat> formats = List.of(
                ExportFormat.DELTA,
                ExportFormat.CDC_DEBEZIUM,
                ExportFormat.DOCUMENT_NDJSON,
                ExportFormat.ELASTICSEARCH_BULK
        );

        // 1. Synthetic Generation across Delta, CDC, Document NDJSON, Elasticsearch, and SPI plugin
        Path genOutDir = runStore.allocateOutputDir("proj-ws", "gen-v11");
        RunRecord genRecord = new RunRecord("gen-v11", "proj-ws", formats, genOutDir);
        runStore.register(genRecord);
        genOrchestrator.execute(genRecord, cfg, new ApiDtos.GenerateRequest(
                formats, 42L, null, null, null, null, false, false, null, null,
                null, false, dev.sdg.exporters.BulkLoadMode.AUTO, false, false, false,
                null, null, null, null, null, null, null, List.of("v11_test_plugin")));

        assertThat(genRecord.status()).isEqualTo("COMPLETED");
        assertThat(genRecord.exportedFiles())
                .anyMatch(p -> p.contains("_delta_log"))
                .anyMatch(p -> p.endsWith(".parquet"))
                .anyMatch(p -> p.startsWith("debezium-cdc/") && p.endsWith(".ndjson"))
                .anyMatch(p -> p.startsWith("documents/") && p.endsWith(".ndjson"))
                .anyMatch(p -> p.startsWith("elasticsearch/") && p.endsWith(".bulk.ndjson"))
                .anyMatch(p -> p.endsWith("plugin-test.txt"));

        // 2. Copy & Mask with FPE sharing + parallelism=4 (auto-falls back to sequential because document projector is stateful)
        String srcBridge = H2BridgeDriver.PREFIX + "v11cm_" + UUID.randomUUID().toString().replace("-", "");
        try (Connection src = DriverManager.getConnection(srcBridge, "sa", "");
             Statement st = src.createStatement()) {
            st.execute(SCHEMA_DDL);
            st.execute("INSERT INTO CUSTOMERS VALUES (1001, 'Alice Secret', 'alice@corp.real', 'ACCT-1111')");
            st.execute("INSERT INTO CUSTOMERS VALUES (1002, 'Bob Secret', 'bob@corp.real', 'ACCT-2222')");
            st.execute("INSERT INTO ORDERS VALUES (501, 1001, 99.50)");
            st.execute("INSERT INTO ORDERS VALUES (502, 1002, 149.75)");
        }

        FpeColumnConfig acctFpe = FpeColumnConfig.of("shared-v11-acct", 5, 0);
        Map<String, Map<String, MaskStrategy>> masks = Map.of("CUSTOMERS", Map.of(
                "FULL_NAME", MaskStrategy.FULL_NAME,
                "EMAIL", MaskStrategy.EMAIL,
                "ACCT_CODE", MaskStrategy.FPE_FORMAT));

        Path cmOutDir = runStore.allocateOutputDir("proj-ws", "cm-v11");
        RunRecord cmRecord = new RunRecord("cm-v11", "proj-ws", formats, cmOutDir);
        runStore.register(cmRecord);
        ApiDtos.CopyMaskRequest cmReq = new ApiDtos.CopyMaskRequest(
                null, srcBridge, "sa", "", DialectId.GENERIC,
                null, null, null, null, false, false,
                MaskingConfig.FkHandlingMode.IGNORE_FKS, false, true,
                formats, 42L, "shared-v11-secret", 50, 10, 4,
                List.of("CUSTOMERS", "ORDERS"), Map.of(), Map.of(), masks, null,
                Map.of("CUSTOMERS", Map.of("ACCT_CODE", acctFpe)),
                dev.sdg.exporters.BulkLoadMode.AUTO, false, false,
                null, false, null, null, null, false, null, null, List.of("v11_test_plugin"));

        JdbcCopyAndMaskRunner.CopyMaskSummary summary = copyMaskOrchestrator.execute(cmRecord, cfg, cmReq);
        assertThat(cmRecord.status()).isEqualTo("COMPLETED");
        assertThat(summary.totalRowsCopied()).isEqualTo(4L);
        assertThat(cmRecord.exportedFiles())
                .anyMatch(p -> p.contains("_delta_log"))
                .anyMatch(p -> p.startsWith("debezium-cdc/") && p.endsWith(".ndjson"))
                .anyMatch(p -> p.startsWith("documents/") && p.endsWith(".ndjson"))
                .anyMatch(p -> p.startsWith("elasticsearch/") && p.endsWith(".bulk.ndjson"))
                .anyMatch(p -> p.endsWith("plugin-test.txt"));

        // Verify FPE deterministic 1:1 parity inside emitted CDC & Document JSON payloads
        String cdcText = Files.readString(cmOutDir.resolve("debezium-cdc").resolve("sdg.test.CUSTOMERS.ndjson"));
        String docText = Files.readString(cmOutDir.resolve("documents").resolve("customers.ndjson"));
        assertThat(cdcText).doesNotContain("ACCT-1111").doesNotContain("alice@corp.real");
        assertThat(docText).doesNotContain("ACCT-1111").doesNotContain("alice@corp.real");
        String firstCdcLine = cdcText.lines().findFirst().orElseThrow();
        var cdcJson = tools.jackson.databind.json.JsonMapper.builder().build().readTree(firstCdcLine);
        String maskedAcct = cdcJson.path("payload").path("after").path("ACCT_CODE").asText();
        assertThat(maskedAcct).startsWith("ACCT-").isNotEqualTo("ACCT-1111");
        assertThat(docText).contains(maskedAcct);

        // 3. Validate unknown plugin format rejection & default projections when targetProjections is empty
        assertThatThrownBy(() -> genOrchestrator.validateRequest(new ApiDtos.GenerateRequest(
                List.of(ExportFormat.CSV), null, null, null, null, null, false, false, null, null,
                null, false, null, false, false, false, null, null, null, null, null, null, null,
                List.of("nonexistent_plugin"))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Unknown plugin RowSinkProvider");

        cfg.setTargetProjections(List.of());
        workspaceService.saveConfig("proj-ws", cfg);
        Path defOutDir = runStore.allocateOutputDir("proj-ws", "gen-def-proj");
        RunRecord defRecord = new RunRecord("gen-def-proj", "proj-ws", formats, defOutDir);
        runStore.register(defRecord);
        genOrchestrator.execute(defRecord, cfg, new ApiDtos.GenerateRequest(
                formats, 42L, null, null, null, null, false, false, null, null,
                null, false, dev.sdg.exporters.BulkLoadMode.AUTO, false, false, false,
                null, null, null, null, null, null, null, List.of("  ")));
        assertThat(defRecord.status()).isEqualTo("COMPLETED");
    }

    private static TargetProjectionConfig docProjection(String id, TargetProjectionConfig.ProjectionType type) {
        TargetProjectionConfig cfg = new TargetProjectionConfig();
        cfg.setId(id);
        cfg.setType(type);
        cfg.setRootTable("CUSTOMERS");
        cfg.setEmbedChildren(List.of("ORDERS"));
        return cfg;
    }

    private static TargetProjectionConfig streamProjection(
            String id, TargetProjectionConfig.ProjectionType type, String prefix
    ) {
        TargetProjectionConfig cfg = new TargetProjectionConfig();
        cfg.setId(id);
        cfg.setType(type);
        if (type == TargetProjectionConfig.ProjectionType.CDC_DEBEZIUM) {
            cfg.setTopicPrefix(prefix);
        } else {
            cfg.setIndexPrefix(prefix);
        }
        return cfg;
    }

    private static final class H2BridgeDriver implements Driver {
        static final String PREFIX = "jdbc:db2://127.0.0.1:50000/h2v11_";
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

        @Override public boolean acceptsURL(String url) { return url != null && url.startsWith(PREFIX); }
        @Override public DriverPropertyInfo[] getPropertyInfo(String url, Properties info) { return new DriverPropertyInfo[0]; }
        @Override public int getMajorVersion() { return 1; }
        @Override public int getMinorVersion() { return 0; }
        @Override public boolean jdbcCompliant() { return false; }
        @Override public Logger getParentLogger() throws SQLFeatureNotSupportedException { throw new SQLFeatureNotSupportedException(); }
    }
}
