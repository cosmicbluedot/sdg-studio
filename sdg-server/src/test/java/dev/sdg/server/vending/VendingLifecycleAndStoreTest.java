package dev.sdg.server.vending;

import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.TableConfig;
import dev.sdg.core.config.TableMode;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.exporters.BulkLoadMode;
import dev.sdg.server.ApiDtos;
import dev.sdg.server.DriverManagementService;
import dev.sdg.server.LiveDatabaseService;
import dev.sdg.server.SdgProperties;
import dev.sdg.server.WorkspaceService;
import dev.sdg.server.security.AuthorizationService;
import dev.sdg.server.security.InMemorySecurityRepository;
import dev.sdg.server.security.ServerSecretService;
import dev.sdg.server.storage.FilesystemArtifactStore;
import dev.sdg.server.storage.FilesystemIdempotencyStore;
import dev.sdg.server.storage.FilesystemRunStore;
import dev.sdg.server.storage.FilesystemWorkspaceStore;
import dev.sdg.server.storage.InMemoryDistributedLockStore;
import dev.sdg.server.storage.LoggingAuditStore;
import dev.sdg.server.storage.RunRecord;
import dev.sdg.server.storage.StorageConfiguration;
import dev.sdg.server.vending.VendingModels.CheckoutRequest;
import dev.sdg.server.vending.VendingModels.CheckoutResponse;
import dev.sdg.server.vending.VendingModels.EphemeralJdbcTarget;
import dev.sdg.server.vending.VendingModels.LeaseStatus;
import dev.sdg.server.vending.VendingModels.LeaseView;
import dev.sdg.server.vending.VendingModels.OutputFormat;
import dev.sdg.server.vending.VendingModels.PoolCounts;
import dev.sdg.server.vending.VendingModels.RefillResponse;
import dev.sdg.server.vending.VendingModels.ReleaseRequest;
import dev.sdg.server.vending.VendingModels.ReleaseResponse;
import dev.sdg.server.vending.VendingModels.SaveScenarioRequest;
import dev.sdg.server.vending.VendingModels.ScenarioSummary;
import dev.sdg.server.vending.VendingModels.SeedMode;
import dev.sdg.server.vending.VendingModels.StoredLease;
import dev.sdg.server.vending.VendingModels.VendPayload;
import dev.sdg.server.vending.VendingModels.VendRequest;
import dev.sdg.server.vending.VendingModels.VendResponse;
import dev.sdg.server.vending.VendingModels.VendingScenario;
import dev.sdg.server.webhooks.SdgDomainEvent;
import dev.sdg.server.webhooks.WebhookModels;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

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
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.logging.Logger;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class VendingLifecycleAndStoreTest {

    private static final String VENDING_DDL = """
            CREATE TABLE ACCOUNTS (
                ID INT PRIMARY KEY,
                EMAIL VARCHAR(120) NOT NULL,
                BALANCE DECIMAL(10, 2) NOT NULL,
                OPENED_DATE DATE NOT NULL,
                OPENED_TIME TIME NULL,
                CREATED_TS TIMESTAMP NOT NULL,
                RAW_TOKEN VARBINARY(32) NULL
            );
            CREATE TABLE TRANSACTIONS (
                TX_ID INT PRIMARY KEY,
                ACCOUNT_ID INT NOT NULL,
                AMOUNT DECIMAL(10, 2) NOT NULL,
                CONSTRAINT FK_TX_ACCT FOREIGN KEY (ACCOUNT_ID) REFERENCES ACCOUNTS (ID)
            );
            CREATE TABLE IGNORED_AUDIT (
                ID INT PRIMARY KEY,
                NOTE VARCHAR(60) NOT NULL
            );
            """;

    private static final String SELF_REF_DDL = """
            CREATE TABLE ORG_NODES (
                NODE_ID INT PRIMARY KEY,
                PARENT_NODE_ID INT NULL,
                LABEL VARCHAR(40) NOT NULL,
                CONSTRAINT FK_ORG_PARENT FOREIGN KEY (PARENT_NODE_ID) REFERENCES ORG_NODES (NODE_ID)
            );
            """;

    private static H2VendingBridgeDriver bridgeDriver;

    @BeforeAll
    static void registerBridgeDriver() throws SQLException {
        Driver h2 = DriverManager.getDriver("jdbc:h2:mem:probe");
        bridgeDriver = new H2VendingBridgeDriver(h2);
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
    private FilesystemArtifactStore artifactStore;
    private FilesystemRunStore runStore;
    private FilesystemVendingStore vendingStore;
    private FilesystemIdempotencyStore idempotencyStore;
    private InMemoryDistributedLockStore lockStore;
    private LoggingAuditStore auditStore;
    private AuthorizationService authz;
    private ServerSecretService secrets;
    private WorkspaceService workspaceService;
    private List<Object> domainEvents;
    private VendingService vendingService;
    private VendingExecutionHelper executionHelper;

    @BeforeEach
    void setUp() throws Exception {
        props = createProps(tempDir, "filesystem", "");
        FilesystemWorkspaceStore wsStore = new FilesystemWorkspaceStore(props);
        artifactStore = new FilesystemArtifactStore(props);
        runStore = new FilesystemRunStore(artifactStore);
        vendingStore = new FilesystemVendingStore(artifactStore);
        idempotencyStore = new FilesystemIdempotencyStore(artifactStore);
        lockStore = new InMemoryDistributedLockStore();
        auditStore = new LoggingAuditStore();
        InMemorySecurityRepository secRepo = new InMemorySecurityRepository();
        authz = new AuthorizationService(props, secRepo, auditStore);
        secrets = new ServerSecretService(props);
        LiveDatabaseService liveDb = new LiveDatabaseService(secrets);
        DriverManagementService driverMgmt = new DriverManagementService(props);
        domainEvents = new CopyOnWriteArrayList<>();
        ApplicationEventPublisher publisher = domainEvents::add;

        workspaceService = new WorkspaceService(
                props, wsStore, auditStore, secRepo, authz, liveDb, driverMgmt, publisher
        );
        vendingService = new VendingService(
                workspaceService, vendingStore, runStore, auditStore, idempotencyStore,
                lockStore, authz, props, secrets, new SimpleMeterRegistry(), publisher
        );
        executionHelper = new VendingExecutionHelper(workspaceService, runStore, props, secrets);

        workspaceService.createWorkspace(new ApiDtos.CreateWorkspaceRequest("vend-ws", DialectType.GENERIC, 42L, 4));
        workspaceService.uploadDdl("vend-ws", "schema.sql", VENDING_DDL, null);

        ProjectConfig cfg = workspaceService.getConfig("vend-ws");
        TableConfig acctCfg = new TableConfig();
        acctCfg.setRows(10);
        cfg.getTables().put("ACCOUNTS", acctCfg);
        TableConfig skipCfg = new TableConfig();
        skipCfg.setMode(TableMode.SKIP);
        cfg.getTables().put("IGNORED_AUDIT", skipCfg);
        workspaceService.saveConfig("vend-ws", cfg);
    }

    @AfterEach
    void tearDown() {
        if (vendingService != null) {
            vendingService.shutdown();
        }
    }

    @Test
    void parsesVendingModelEnumsComputesPoolTotalsAndSanitizesSlugs() {
        assertThat(OutputFormat.parseOrDefault(null, OutputFormat.JSON)).isEqualTo(OutputFormat.JSON);
        assertThat(OutputFormat.parseOrDefault(" ", OutputFormat.CSV)).isEqualTo(OutputFormat.CSV);
        assertThat(OutputFormat.parseOrDefault("sql", OutputFormat.JSON)).isEqualTo(OutputFormat.SQL);
        assertThat(SeedMode.parseOrDefault(null, SeedMode.SEQUENTIAL)).isEqualTo(SeedMode.SEQUENTIAL);
        assertThat(SeedMode.parseOrDefault(" ", SeedMode.FIXED)).isEqualTo(SeedMode.FIXED);
        assertThat(SeedMode.parseOrDefault("random", SeedMode.SEQUENTIAL)).isEqualTo(SeedMode.RANDOM);
        assertThat(new PoolCounts(2, 1, 3, 1).total()).isEqualTo(7);

        assertThat(VendingService.sanitizeSlug("  My -- Fancy Scenario!!  ")).isEqualTo("my-fancy-scenario");
        assertThat(VendingService.sanitizeSlug("a".repeat(80))).hasSize(64);
        assertThatThrownBy(() -> VendingService.sanitizeSlug("")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> VendingService.sanitizeSlug("!!!")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> vendingService.createScenario("vend-ws", null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> vendingService.updateScenario("vend-ws", "x", null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void vendsStatelessJsonSqlCsvWithIdempotencyReplayConflictAndSelfRefCycles() throws Exception {
        VendResponse defaultJson = vendingService.vendStateless("vend-ws", null, null);
        assertThat(defaultJson.format()).isEqualTo(OutputFormat.JSON);
        assertThat(defaultJson.tables()).containsKey("ACCOUNTS").doesNotContainKey("IGNORED_AUDIT");

        VendRequest sqlReq = new VendRequest(2, 1001L, List.of("ACCOUNTS"), true, OutputFormat.SQL);
        VendResponse sqlResp = vendingService.vendStateless("vend-ws", sqlReq, "idem-v-1");
        assertThat(sqlResp.format()).isEqualTo(OutputFormat.SQL);
        assertThat(sqlResp.formattedText()).contains("INSERT INTO");
        assertThat(sqlResp.formattedFiles()).isNotEmpty();
        assertThat(sqlResp.tables()).isEmpty();
        assertThat(sqlResp.replayedFromIdempotencyKey()).isFalse();

        VendResponse replayed = vendingService.vendStateless("vend-ws", sqlReq, "idem-v-1");
        assertThat(replayed.vendId()).isEqualTo(sqlResp.vendId());
        assertThat(replayed.replayedFromIdempotencyKey()).isTrue();

        VendRequest csvReq = new VendRequest(2, 2002L, List.of("ACCOUNTS"), false, OutputFormat.CSV);
        assertThatThrownBy(() -> vendingService.vendStateless("vend-ws", csvReq, "idem-v-1"))
                .isInstanceOf(ResponseStatusException.class)
                .extracting(e -> ((ResponseStatusException) e).getStatusCode())
                .isEqualTo(HttpStatus.CONFLICT);

        VendResponse csvResp = vendingService.vendStateless("vend-ws", csvReq, null);
        assertThat(csvResp.format()).isEqualTo(OutputFormat.CSV);
        assertThat(csvResp.formattedText()).isNull();
        assertThat(csvResp.formattedFiles()).isNotEmpty();

        workspaceService.createWorkspace(new ApiDtos.CreateWorkspaceRequest("vend-cycle-ws", DialectType.GENERIC, 9L, 3));
        workspaceService.uploadDdl("vend-cycle-ws", "cycle.sql", SELF_REF_DDL, null);
        VendResponse cycleResp = vendingService.vendStateless(
                "vend-cycle-ws", new VendRequest(3, 9L, null, true, OutputFormat.JSON), null);
        assertThat(cycleResp.tables().get("ORG_NODES")).hasSize(3);
    }

    @Test
    void validatesEphemeralJdbcTargetsAndFormatsCustomMultiTableSqlPayload() throws Exception {
        String dbUrl = freshBridgeUrl("exec_val");
        EphemeralJdbcTarget validTarget = new EphemeralJdbcTarget(
                dbUrl, "sa", "", DialectType.GENERIC, true, BulkLoadMode.JDBC_BATCH, false);
        executionHelper.validateEphemeralTarget(validTarget);

        EphemeralJdbcTarget badSchemeTarget = new EphemeralJdbcTarget(
                "jdbc:sqlite:/tmp/x.db", "sa", "", DialectType.GENERIC, true, BulkLoadMode.JDBC_BATCH, false);
        assertThatThrownBy(() -> executionHelper.validateEphemeralTarget(badSchemeTarget))
                .isInstanceOf(SecurityException.class);

        EphemeralJdbcTarget infileTarget = new EphemeralJdbcTarget(
                dbUrl, "sa", "", DialectType.MYSQL, true, BulkLoadMode.AUTO, true);
        assertThatThrownBy(() -> executionHelper.validateEphemeralTarget(infileTarget))
                .isInstanceOf(SecurityException.class);

        VendingExecutionHelper.ProjectSnapshot snap = executionHelper.resolveSnapshot("vend-ws");
        ProjectConfig cfg = executionHelper.prepareVendingConfig(snap, 77L, 2, null, true);
        VendPayload customPayload = customTypedPayload();

        VendingExecutionHelper.FormattedOutput sqlMulti = executionHelper.formatPayload(
                snap.schema(), cfg, null, customPayload, OutputFormat.SQL);
        assertThat(sqlMulti.text()).contains("ACCOUNTS").contains("TRANSACTIONS");

        assertThatThrownBy(() -> executionHelper.seedPayloadToTargetDb(
                "vend-ws", snap.schema(), cfg, customPayload, infileTarget, "tester"))
                .isInstanceOf(SecurityException.class);
    }

    @Test
    void seedsTypedPayloadToEphemeralH2RollsBackSurgicallyAndHandlesErrors() throws Exception {
        String dbUrl = freshBridgeUrl("exec_seed");
        try (Connection c = DriverManager.getConnection(dbUrl, "sa", "");
             Statement st = c.createStatement()) {
            st.execute(VENDING_DDL);
        }
        EphemeralJdbcTarget validTarget = new EphemeralJdbcTarget(
                dbUrl, "sa", "", DialectType.GENERIC, true, BulkLoadMode.JDBC_BATCH, false);

        VendingExecutionHelper.ProjectSnapshot snap = executionHelper.resolveSnapshot("vend-ws");
        ProjectConfig cfg = executionHelper.prepareVendingConfig(snap, 77L, 2, null, true);
        VendPayload customPayload = customTypedPayload();

        String manifestRunId = executionHelper.seedPayloadToTargetDb(
                "vend-ws", snap.schema(), cfg, customPayload, validTarget, "tester");
        assertThat(manifestRunId).startsWith("vend-");

        try (Connection c = DriverManager.getConnection(dbUrl, "sa", "")) {
            assertThat(countRows(c, "ACCOUNTS")).isEqualTo(2);
            assertThat(countRows(c, "TRANSACTIONS")).isEqualTo(1);
        }

        long deleted = executionHelper.rollbackVendedRun(manifestRunId, validTarget);
        assertThat(deleted).isEqualTo(3L);
        try (Connection c = DriverManager.getConnection(dbUrl, "sa", "")) {
            assertThat(countRows(c, "ACCOUNTS")).isZero();
            assertThat(countRows(c, "TRANSACTIONS")).isZero();
        }
        assertThat(runStore.findById(manifestRunId)).isPresent()
                .get().extracting(RunRecord::status).isEqualTo("ROLLED_BACK");

        assertThatThrownBy(() -> executionHelper.rollbackVendedRun("vend-missing", validTarget))
                .isInstanceOf(NoSuchElementException.class);
        RunRecord noManifest = new RunRecord("vend-nomanifest", "vend-ws", List.of(),
                runStore.allocateOutputDir("vend-ws", "vend-nomanifest"));
        runStore.register(noManifest);
        assertThatThrownBy(() -> executionHelper.rollbackVendedRun("vend-nomanifest", validTarget))
                .isInstanceOf(IllegalStateException.class);

        EphemeralJdbcTarget emptyTarget = new EphemeralJdbcTarget(
                freshBridgeUrl("emptyfail"), "sa", "", DialectType.GENERIC, true, BulkLoadMode.JDBC_BATCH, false);
        assertThatThrownBy(() -> executionHelper.seedPayloadToTargetDb(
                "vend-ws", snap.schema(), cfg, customPayload, emptyTarget, "tester"))
                .isInstanceOf(Exception.class);
    }

    @Test
    void filesystemVendingStoreManagesScenariosUniqueSlugsAndSeedSequences() throws Exception {
        FilesystemVendingStore store = new FilesystemVendingStore(
                new FilesystemArtifactStore(createProps(tempDir.resolve("fs-vend-scn"), "filesystem", "")));
        Instant now = Instant.now();

        store.saveScenario(burnScenario("scn-burn", "proj-1", "burn-scn", now));
        store.saveScenario(reuseScenario("scn-reuse", "proj-1", "reuse-scn", now));

        assertThat(store.listScenarios("proj-1")).extracting(VendingScenario::slug)
                .containsExactly("burn-scn", "reuse-scn");
        assertThat(store.findScenarioBySlug("proj-1", "BURN-SCN")).isPresent();
        assertThat(store.findScenarioById("scn-burn")).isPresent();

        VendingScenario dupSlug = new VendingScenario(
                "scn-other", "proj-1", "burn-scn", "Dup", null,
                List.of(), true, 1, OutputFormat.JSON, SeedMode.SEQUENTIAL, null, 1L,
                60, false, 0, false, "bob", now, now);
        assertThatThrownBy(() -> store.saveScenario(dupSlug)).isInstanceOf(IllegalArgumentException.class);

        assertThat(store.allocateSeedSequence("scn-burn", 3)).isEqualTo(1L);
        assertThat(store.allocateSeedSequence("scn-burn", 2)).isEqualTo(4L);
        assertThatThrownBy(() -> store.allocateSeedSequence("scn-missing", 1))
                .isInstanceOf(NoSuchElementException.class);
    }

    @Test
    void filesystemVendingStoreClaimsConcurrentlyWithExclusivityAndFiltersLeases() throws Exception {
        FilesystemVendingStore store = new FilesystemVendingStore(
                new FilesystemArtifactStore(createProps(tempDir.resolve("fs-vend-claim"), "filesystem", "")));
        Instant now = Instant.now();
        store.saveScenario(burnScenario("scn-burn", "proj-1", "burn-scn", now));

        for (int i = 0; i < 4; i++) {
            store.insertLease(new StoredLease(
                    "lse-pool-" + i, "scn-burn", "proj-1", LeaseStatus.AVAILABLE,
                    100L + i, "{}", Map.of("ACCOUNTS", 1), null, null, null,
                    now.plusMillis(i), null, null));
        }

        try (ExecutorService exec = Executors.newFixedThreadPool(8)) {
            List<Callable<Optional<StoredLease>>> tasks = new ArrayList<>();
            for (int t = 0; t < 8; t++) {
                final int idx = t;
                tasks.add(() -> store.claimNextAvailable(
                        "scn-burn", "worker-" + idx, now, now.plusSeconds(120), "key-" + idx));
            }
            List<Future<Optional<StoredLease>>> results = exec.invokeAll(tasks);
            List<StoredLease> claimed = new ArrayList<>();
            for (Future<Optional<StoredLease>> f : results) {
                f.get().ifPresent(claimed::add);
            }
            assertThat(claimed).hasSize(4);
            Set<String> distinctIds = claimed.stream().map(StoredLease::leaseId).collect(Collectors.toSet());
            assertThat(distinctIds).hasSize(4);
        }

        assertThat(store.findActiveByIdempotencyKey("scn-burn", "")).isEmpty();
        assertThat(store.findActiveByIdempotencyKey("scn-burn", "no-such-key")).isEmpty();
        assertThat(store.listLeases("proj-1", "scn-burn", 0)).hasSize(4);
        assertThat(store.listLeases("proj-1", null, 2)).hasSize(2);
    }

    @Test
    void filesystemVendingStoreExpiresOverdueLeasesReloadsRenamesAndHandlesCorruptState() throws Exception {
        Path fsRoot = tempDir.resolve("fs-vend-exp");
        FilesystemArtifactStore localArtifacts = new FilesystemArtifactStore(createProps(fsRoot, "filesystem", ""));
        FilesystemVendingStore store = new FilesystemVendingStore(localArtifacts);
        Instant now = Instant.now();
        Instant past = now.minusSeconds(30);
        Instant future = now.plusSeconds(300);

        store.saveScenario(burnScenario("scn-burn", "proj-1", "burn-scn", now));
        store.saveScenario(reuseScenario("scn-reuse", "proj-1", "reuse-scn", now));

        store.insertLease(new StoredLease(
                "lse-burn-live", "scn-burn", "proj-1", LeaseStatus.CHECKED_OUT,
                0L, "{}", Map.of(), "h0", "k-burn-live", null, now, now, future));
        store.insertLease(new StoredLease(
                "lse-exp-db", "scn-burn", "proj-1", LeaseStatus.CHECKED_OUT,
                1L, "{}", Map.of(), "h1", "k-db", "vend-run-9", past, past, past));
        store.insertLease(new StoredLease(
                "lse-exp-burn", "scn-burn", "proj-1", LeaseStatus.CHECKED_OUT,
                2L, "{}", Map.of(), "h2", "k-burn", null, past, past, past));
        store.insertLease(new StoredLease(
                "lse-exp-reuse", "scn-reuse", "proj-1", LeaseStatus.CHECKED_OUT,
                3L, "{}", Map.of(), "h3", "k-reuse", null, past, past, past));
        store.insertLease(new StoredLease(
                "lse-active", "scn-reuse", "proj-1", LeaseStatus.CHECKED_OUT,
                4L, "{}", Map.of(), "h4", "k-live", null, now, now, future));

        assertThat(store.findActiveByIdempotencyKey("scn-reuse", "k-live")).isPresent();
        assertThat(store.expireOverdueLeases(now)).isEqualTo(3);

        assertThat(store.findLease("lse-exp-db").orElseThrow().status()).isEqualTo(LeaseStatus.EXPIRED_PENDING_ROLLBACK);
        assertThat(store.findLease("lse-exp-burn").orElseThrow().status()).isEqualTo(LeaseStatus.CONSUMED);
        assertThat(store.findLease("lse-exp-reuse").orElseThrow().status()).isEqualTo(LeaseStatus.AVAILABLE);
        assertThat(store.findLease("lse-active").orElseThrow().status()).isEqualTo(LeaseStatus.CHECKED_OUT);

        PoolCounts burnCounts = store.countByStatus("scn-burn");
        assertThat(burnCounts.checkedOut()).isEqualTo(1);
        assertThat(burnCounts.consumed()).isEqualTo(1);
        assertThat(burnCounts.expiredPendingRollback()).isEqualTo(1);
        assertThat(store.countByStatus("scn-reuse").available()).isEqualTo(1);

        FilesystemVendingStore reloaded = new FilesystemVendingStore(localArtifacts);
        assertThat(reloaded.listScenarios("proj-1")).hasSize(2);
        assertThat(reloaded.findLease("lse-exp-db")).isPresent();

        reloaded.renameProject(null, "x");
        reloaded.renameProject("proj-1", "proj-2");
        assertThat(reloaded.listScenarios("proj-1")).isEmpty();
        assertThat(reloaded.listScenarios("proj-2")).hasSize(2);
        assertThat(reloaded.findLease("lse-active").orElseThrow().projectName()).isEqualTo("proj-2");

        assertThat(reloaded.deleteLease("lse-active")).isTrue();
        assertThat(reloaded.deleteLease("lse-missing")).isFalse();
        assertThat(reloaded.deleteScenario("scn-reuse")).isTrue();
        assertThat(reloaded.deleteScenario("scn-missing")).isFalse();

        reloaded.deleteForProject(null);
        reloaded.deleteForProject("proj-2");
        assertThat(reloaded.listScenarios("proj-2")).isEmpty();
        assertThat(reloaded.listLeases("proj-2", null, 50)).isEmpty();

        Path stateFile = localArtifacts.runsRoot().resolve("_vending").resolve("state.json");
        Files.writeString(stateFile, "{corrupt-json", StandardCharsets.UTF_8);
        FilesystemVendingStore corruptRecovered = new FilesystemVendingStore(localArtifacts);
        assertThat(corruptRecovered.listScenarios("proj-2")).isEmpty();
    }

    @Test
    void strictPoolRejectsEmptyCheckoutRefillsAndSupportsIdempotentCheckoutAndRenew() throws Exception {
        ScenarioSummary strict = vendingService.createScenario("vend-ws", new SaveScenarioRequest(
                null, "Strict Pool", "Manual refill only", List.of("ACCOUNTS"), true,
                2, OutputFormat.JSON, SeedMode.SEQUENTIAL, null, 300, false, 2, false
        ));
        assertThat(strict.scenario().slug()).isEqualTo("strict-pool");
        assertThat(vendingService.listScenarios("vend-ws")).hasSize(1);

        assertThatThrownBy(() -> vendingService.checkout("vend-ws", "strict-pool", null, null))
                .isInstanceOf(ResponseStatusException.class)
                .extracting(e -> ((ResponseStatusException) e).getStatusCode())
                .isEqualTo(HttpStatus.CONFLICT);

        RefillResponse refilled = vendingService.refillPool("vend-ws", "strict-pool", null);
        assertThat(refilled.added()).isEqualTo(2);
        assertThat(refilled.counts().available()).isEqualTo(2);

        CheckoutResponse co1 = vendingService.checkout(
                "vend-ws", "strict-pool", new CheckoutRequest("qa-runner-1", 120, OutputFormat.SQL, null), "co-idem-1");
        assertThat(co1.servedFromPool()).isTrue();
        assertThat(co1.replayedFromIdempotencyKey()).isFalse();
        assertThat(co1.formattedText()).contains("INSERT INTO");

        CheckoutResponse co1Replay = vendingService.checkout(
                "vend-ws", "strict-pool", new CheckoutRequest("qa-runner-1", 120, OutputFormat.JSON, null), "co-idem-1");
        assertThat(co1Replay.lease().leaseId()).isEqualTo(co1.lease().leaseId());
        assertThat(co1Replay.replayedFromIdempotencyKey()).isTrue();

        LeaseView renewed1 = vendingService.renewLease("vend-ws", co1.lease().leaseId(), 600);
        assertThat(renewed1.expiresAt()).isAfter(co1.lease().expiresAt());
        LeaseView renewedDefault = vendingService.renewLease("vend-ws", co1.lease().leaseId(), null);
        assertThat(renewedDefault.status()).isEqualTo(LeaseStatus.CHECKED_OUT);

        assertThat(vendingService.listLeases("vend-ws", "strict-pool", 10)).hasSize(2);
        assertThat(vendingService.listLeases("vend-ws", null, null)).hasSize(2);
    }

    @Test
    void releaseReturnsOrBurnsLeaseHandlesConflictsAndRestoresPoolItemOnDbFailure() throws Exception {
        ScenarioSummary strict = vendingService.createScenario("vend-ws", new SaveScenarioRequest(
                null, "Strict Pool", "Manual refill only", List.of("ACCOUNTS"), true,
                2, OutputFormat.JSON, SeedMode.SEQUENTIAL, null, 300, false, 2, false
        ));
        vendingService.refillPool("vend-ws", "strict-pool", null);

        CheckoutResponse co1 = vendingService.checkout(
                "vend-ws", "strict-pool", new CheckoutRequest("qa-runner-1", 120, OutputFormat.JSON, null), null);
        ReleaseResponse returned = vendingService.releaseLease(
                "vend-ws", co1.lease().leaseId(), new ReleaseRequest(false, null, null));
        assertThat(returned.lease().status()).isEqualTo(LeaseStatus.AVAILABLE);
        ReleaseResponse alreadyAvail = vendingService.releaseLease("vend-ws", co1.lease().leaseId(), null);
        assertThat(alreadyAvail.message()).contains("already AVAILABLE");

        assertThatThrownBy(() -> vendingService.renewLease("vend-ws", co1.lease().leaseId(), 120))
                .isInstanceOf(ResponseStatusException.class)
                .extracting(e -> ((ResponseStatusException) e).getStatusCode())
                .isEqualTo(HttpStatus.CONFLICT);
        assertThatThrownBy(() -> vendingService.renewLease("vend-ws", "lse-nope", 120))
                .isInstanceOf(NoSuchElementException.class);
        assertThatThrownBy(() -> vendingService.renewLease("other-ws", co1.lease().leaseId(), 120))
                .isInstanceOf(NoSuchElementException.class);

        CheckoutResponse coBurn = vendingService.checkout(
                "vend-ws", "strict-pool", new CheckoutRequest("qa-burn", 120, OutputFormat.JSON, null), null);
        ReleaseResponse burned = vendingService.releaseLease(
                "vend-ws", coBurn.lease().leaseId(), new ReleaseRequest(true, null, null));
        assertThat(burned.lease().status()).isEqualTo(LeaseStatus.CONSUMED);

        EphemeralJdbcTarget brokenDb = new EphemeralJdbcTarget(
                freshBridgeUrl("brokenpool"), "sa", "", DialectType.GENERIC, true, BulkLoadMode.JDBC_BATCH, false);
        assertThatThrownBy(() -> vendingService.checkout(
                "vend-ws", "strict-pool", new CheckoutRequest("qa-fail", 120, OutputFormat.JSON, brokenDb), null))
                .isInstanceOf(Exception.class);
        assertThat(vendingStore.countByStatus(strict.scenario().scenarioId()).available()).isEqualTo(1);
    }

    @Test
    void autoReplenishHandlesOnDemandFailureAndAllThreeDbReleasePaths() throws Exception {
        vendingService.createScenario("vend-ws", new SaveScenarioRequest(
                "auto-ondemand", "Auto On-Demand", "Auto pool", List.of(), true,
                1, OutputFormat.JSON, SeedMode.RANDOM, null, 120, true, 1, true
        ));

        EphemeralJdbcTarget brokenDb = new EphemeralJdbcTarget(
                freshBridgeUrl("brokenod"), "sa", "", DialectType.GENERIC, true, BulkLoadMode.JDBC_BATCH, false);
        assertThatThrownBy(() -> vendingService.checkout(
                "vend-ws", "auto-ondemand", new CheckoutRequest("qa-fail-od", 120, OutputFormat.JSON, brokenDb), null))
                .isInstanceOf(Exception.class);

        vendingService.updateScenario("vend-ws", "auto-ondemand", new SaveScenarioRequest(
                null, "Auto Fixed", "Updated", List.of(), true,
                1, OutputFormat.JSON, SeedMode.FIXED, 555L, 120, true, 1, true
        ));

        String dbUrl = freshBridgeUrl("leasedb");
        try (Connection c = DriverManager.getConnection(dbUrl, "sa", "");
             Statement st = c.createStatement()) {
            st.execute(VENDING_DDL);
        }
        EphemeralJdbcTarget dbTarget = new EphemeralJdbcTarget(
                dbUrl, "sa", "", DialectType.GENERIC, true, BulkLoadMode.JDBC_BATCH, false);

        CheckoutResponse dbCo1 = vendingService.checkout(
                "vend-ws", "auto-ondemand", new CheckoutRequest("ci-1", 120, OutputFormat.JSON, dbTarget), null);
        assertThat(dbCo1.lease().manifestRunId()).isNotBlank();
        ReleaseResponse rbResp = vendingService.releaseLease(
                "vend-ws", dbCo1.lease().leaseId(), new ReleaseRequest(null, null, dbTarget));
        assertThat(rbResp.rolledBackRows()).isGreaterThan(0L);
        assertThat(rbResp.lease().status()).isEqualTo(LeaseStatus.CONSUMED);

        CheckoutResponse dbCo2 = vendingService.checkout(
                "vend-ws", "auto-ondemand", new CheckoutRequest("ci-2", 120, OutputFormat.JSON, dbTarget), null);
        ReleaseResponse skipResp = vendingService.releaseLease(
                "vend-ws", dbCo2.lease().leaseId(), new ReleaseRequest(null, true, null));
        assertThat(skipResp.rolledBackRows()).isZero();
        assertThat(skipResp.lease().status()).isEqualTo(LeaseStatus.CONSUMED);
        assertThat(skipResp.message()).contains("without DB rollback");

        String dbUrl2 = freshBridgeUrl("leasedb2");
        try (Connection c = DriverManager.getConnection(dbUrl2, "sa", "");
             Statement st = c.createStatement()) {
            st.execute(VENDING_DDL);
        }
        EphemeralJdbcTarget dbTarget2 = new EphemeralJdbcTarget(
                dbUrl2, "sa", "", DialectType.GENERIC, true, BulkLoadMode.JDBC_BATCH, false);
        CheckoutResponse dbCo3 = vendingService.checkout(
                "vend-ws", "auto-ondemand", new CheckoutRequest("ci-3", 120, OutputFormat.JSON, dbTarget2), null);
        ReleaseResponse pendingRbResp = vendingService.releaseLease(
                "vend-ws", dbCo3.lease().leaseId(), new ReleaseRequest(null, false, null));
        assertThat(pendingRbResp.lease().status()).isEqualTo(LeaseStatus.EXPIRED_PENDING_ROLLBACK);
        assertThat(domainEvents)
                .filteredOn(e -> e instanceof SdgDomainEvent de
                        && WebhookModels.EVENT_LEASE_EXPIRED_ROLLBACK.equals(de.eventType()))
                .isNotEmpty();

        Thread.sleep(200);
    }

    @Test
    void reapsExpiredLeasesAndDeletesScenarioAndWorkspaceState() throws Exception {
        vendingService.createScenario("vend-ws", new SaveScenarioRequest(
                "strict-pool", "Strict Pool", null, List.of("ACCOUNTS"), true,
                1, OutputFormat.JSON, SeedMode.SEQUENTIAL, null, 300, false, 1, false
        ));
        ScenarioSummary autoScn = vendingService.createScenario("vend-ws", new SaveScenarioRequest(
                "auto-ondemand", "Auto On-Demand", null, List.of(), true,
                1, OutputFormat.JSON, SeedMode.FIXED, 555L, 120, true, 1, true
        ));

        StoredLease overdue = new StoredLease(
                "lse-reap-me", autoScn.scenario().scenarioId(), "vend-ws", LeaseStatus.CHECKED_OUT,
                1L, "{}", Map.of(), "old-holder", null, null,
                Instant.now().minusSeconds(100), Instant.now().minusSeconds(100), Instant.now().minusSeconds(10));
        vendingStore.insertLease(overdue);

        vendingService.reapExpiredLeases();
        assertThat(vendingStore.findLease("lse-reap-me").orElseThrow().status()).isEqualTo(LeaseStatus.CONSUMED);

        vendingService.deleteScenario("vend-ws", "strict-pool");
        assertThat(vendingService.listScenarios("vend-ws")).hasSize(1);
        vendingService.deleteForWorkspace(null);
        vendingService.deleteForWorkspace("vend-ws");
        assertThat(vendingService.listScenarios("vend-ws")).isEmpty();
    }

    @Test
    void jdbcVendingStoreClaimsWithAnsiFetchLooksUpIdempotencyAndListsLeasesInBothDialects() throws Exception {
        Path dbRoot = tempDir.resolve("jdbc-vend-list");
        try (StorageConfiguration.StorageBackend backend = openLiquibaseBackend(dbRoot, "sdg_vend_list")) {
            JdbcVendingStore store = (JdbcVendingStore) backend.vendingStore();
            JdbcClient jdbc = JdbcClient.create(backend.managedDataSource());
            TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(backend.managedDataSource()));
            JdbcVendingStore ansiStore = new JdbcVendingStore(jdbc, tx, "DB2", true);

            backend.workspaceStore().createWorkspace("jproj-1", "name: jproj-1\ndialect: GENERIC\n");

            Instant now = Instant.now();
            Instant past = now.minusSeconds(20);
            store.saveScenario(jdbcBurnScenario(now));
            store.saveScenario(jdbcReuseScenario(now));

            assertThat(store.claimNextAvailable("j-scn-1", "w1", now, now.plusSeconds(60), null)).isEmpty();
            assertThat(store.findActiveByIdempotencyKey("j-scn-1", "  ")).isEmpty();

            store.insertLease(new StoredLease(
                    "j-lse-avail", "j-scn-1", "jproj-1", LeaseStatus.AVAILABLE,
                    10L, "{}", Map.of("ACCOUNTS", 1), null, null, null, now, null, null));
            store.insertLease(new StoredLease(
                    "j-lse-exp-db", "j-scn-1", "jproj-1", LeaseStatus.CHECKED_OUT,
                    11L, "{}", Map.of(), "h1", "ik-1", "vend-r-1", past, past, past));
            store.insertLease(new StoredLease(
                    "j-lse-exp-burn", "j-scn-1", "jproj-1", LeaseStatus.CHECKED_OUT,
                    12L, "{}", Map.of(), "h2", "ik-2", null, past, past, past));
            store.insertLease(new StoredLease(
                    "j-lse-exp-reuse", "j-scn-2", "jproj-1", LeaseStatus.CHECKED_OUT,
                    13L, "{}", Map.of(), "h3", "ik-3", null, past, past, past));

            Optional<StoredLease> claimed = ansiStore.claimNextAvailable(
                    "j-scn-1", "worker-ansi", now, now.plusSeconds(120), "idem-jdbc-1");
            assertThat(claimed).isPresent();
            assertThat(store.findActiveByIdempotencyKey("j-scn-1", "idem-jdbc-1")).isPresent();

            assertThat(store.listLeases("jproj-1", "j-scn-1", 10)).hasSize(3);
            assertThat(store.listLeases("jproj-1", null, 0)).hasSize(4);
            assertThat(ansiStore.listLeases("jproj-1", "j-scn-1", 2)).hasSize(2);
            assertThat(ansiStore.listLeases("jproj-1", null, 5)).hasSize(4);
        }
    }

    @Test
    void jdbcVendingStoreExpiresOverdueLeasesAcrossAllBranchesRenamesAndDeletesProject() throws Exception {
        Path dbRoot = tempDir.resolve("jdbc-vend-exp");
        try (StorageConfiguration.StorageBackend backend = openLiquibaseBackend(dbRoot, "sdg_vend_exp")) {
            JdbcVendingStore store = (JdbcVendingStore) backend.vendingStore();

            backend.workspaceStore().createWorkspace("jproj-1", "name: jproj-1\ndialect: GENERIC\n");
            backend.workspaceStore().createWorkspace("jproj-2", "name: jproj-2\ndialect: GENERIC\n");

            Instant now = Instant.now();
            Instant past = now.minusSeconds(20);
            store.saveScenario(jdbcBurnScenario(now));
            store.saveScenario(jdbcReuseScenario(now));

            store.insertLease(new StoredLease(
                    "j-lse-avail", "j-scn-1", "jproj-1", LeaseStatus.AVAILABLE,
                    10L, "{}", Map.of("ACCOUNTS", 1), null, null, null, now, null, null));
            store.insertLease(new StoredLease(
                    "j-lse-exp-db", "j-scn-1", "jproj-1", LeaseStatus.CHECKED_OUT,
                    11L, "{}", Map.of(), "h1", "ik-1", "vend-r-1", past, past, past));
            store.insertLease(new StoredLease(
                    "j-lse-exp-burn", "j-scn-1", "jproj-1", LeaseStatus.CHECKED_OUT,
                    12L, "{}", Map.of(), "h2", "ik-2", null, past, past, past));
            store.insertLease(new StoredLease(
                    "j-lse-exp-reuse", "j-scn-2", "jproj-1", LeaseStatus.CHECKED_OUT,
                    13L, "{}", Map.of(), "h3", "ik-3", null, past, past, past));

            assertThat(store.expireOverdueLeases(now)).isEqualTo(3);
            assertThat(store.findLease("j-lse-exp-db").orElseThrow().status()).isEqualTo(LeaseStatus.EXPIRED_PENDING_ROLLBACK);
            assertThat(store.findLease("j-lse-exp-burn").orElseThrow().status()).isEqualTo(LeaseStatus.CONSUMED);
            assertThat(store.findLease("j-lse-exp-reuse").orElseThrow().status()).isEqualTo(LeaseStatus.AVAILABLE);

            store.renameProject(null, "x");
            store.renameProject("jproj-1", "jproj-2");
            assertThat(store.listScenarios("jproj-2")).hasSize(2);
            assertThat(store.deleteLease("j-lse-avail")).isTrue();
            assertThat(store.deleteLease("j-lse-missing")).isFalse();
            store.deleteForProject(null);
            store.deleteForProject("jproj-2");
            assertThat(store.listScenarios("jproj-2")).isEmpty();
        }
    }

    private static VendPayload customTypedPayload() {
        Map<String, Object> row1 = new LinkedHashMap<>();
        row1.put("ID", 1);
        row1.put("EMAIL", "alice@vend.io");
        row1.put("BALANCE", "1234.56");
        row1.put("OPENED_DATE", "2026-03-15T00:00:00");
        row1.put("OPENED_TIME", "09:30:45");
        row1.put("CREATED_TS", "2026-03-15 09:30:45");
        row1.put("RAW_TOKEN", Base64.getEncoder().encodeToString("tok-1".getBytes(StandardCharsets.UTF_8)));

        Map<String, Object> row2 = new LinkedHashMap<>();
        row2.put("ID", 2);
        row2.put("EMAIL", "bob@vend.io");
        row2.put("BALANCE", "50.00");
        row2.put("OPENED_DATE", "2026-04-01");
        row2.put("OPENED_TIME", null);
        row2.put("CREATED_TS", "2026-04-01T12:00:00");
        row2.put("RAW_TOKEN", null);

        Map<String, Object> tx1 = new LinkedHashMap<>();
        tx1.put("TX_ID", 101);
        tx1.put("ACCOUNT_ID", 1);
        tx1.put("AMOUNT", "42.25");

        return new VendPayload(
                77L, 5L, true,
                Map.of("ACCOUNTS", List.copyOf(row1.keySet()), "TRANSACTIONS", List.copyOf(tx1.keySet())),
                Map.of("ACCOUNTS", List.of(row1, row2), "TRANSACTIONS", List.of(tx1)),
                Map.of("ACCOUNTS", 2, "TRANSACTIONS", 1),
                false
        );
    }

    private static VendingScenario burnScenario(String id, String project, String slug, Instant now) {
        return new VendingScenario(
                id, project, slug, "Burn Scenario", "desc",
                List.of(), true, 1, OutputFormat.JSON, SeedMode.SEQUENTIAL, null, 1L,
                60, true, 4, false, "alice", now, now);
    }

    private static VendingScenario reuseScenario(String id, String project, String slug, Instant now) {
        return new VendingScenario(
                id, project, slug, "Reuse Scenario", null,
                List.of(), true, 1, OutputFormat.JSON, SeedMode.FIXED, 99L, 1L,
                60, false, 4, false, "alice", now, now);
    }

    private static VendingScenario jdbcBurnScenario(Instant now) {
        return new VendingScenario(
                "j-scn-1", "jproj-1", "j-burn", "J Burn", "desc",
                List.of("ACCOUNTS"), true, 2, OutputFormat.JSON, SeedMode.SEQUENTIAL, null, 1L,
                120, true, 2, false, "alice", now, now);
    }

    private static VendingScenario jdbcReuseScenario(Instant now) {
        return new VendingScenario(
                "j-scn-2", "jproj-1", "j-reuse", "J Reuse", null,
                List.of(), true, 1, OutputFormat.SQL, SeedMode.FIXED, 7L, 1L,
                120, false, 2, false, "alice", now, now);
    }

    private static StorageConfiguration.StorageBackend openLiquibaseBackend(Path dbRoot, String prefix) throws Exception {
        String h2Url = "jdbc:h2:mem:" + prefix + "_" + UUID.randomUUID().toString().replace("-", "")
                + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1";
        SdgProperties dbProps = createProps(dbRoot, "database", h2Url);
        FilesystemArtifactStore artifacts = new FilesystemArtifactStore(dbProps);
        ServerSecretService dbSecrets = new ServerSecretService(dbProps);
        return new StorageConfiguration().storageBackend(
                dbProps, artifacts, artifacts, dbSecrets, new DefaultResourceLoader());
    }

    private static SdgProperties createProps(Path root, String storageMode, String metaDbUrl) {
        SdgProperties.MetaDbProperties meta = "database".equals(storageMode)
                ? new SdgProperties.MetaDbProperties(metaDbUrl, "sa", "", "", "", "auto", 5)
                : null;
        return new SdgProperties(
                "SDG Studio",
                root.resolve("workspaces").toString(),
                root.resolve("drivers").toString(),
                root.resolve("output").toString(),
                root.resolve("runs").toString(),
                root.resolve("examples").toString(),
                true, true, false, true, List.of(), 4, 120, storageMode,
                meta, new SdgProperties.AuthProperties("none", null), null
        );
    }

    private static int countRows(Connection conn, String table) throws SQLException {
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + table)) {
            return rs.next() ? rs.getInt(1) : 0;
        }
    }

    private static String freshBridgeUrl(String prefix) {
        return H2VendingBridgeDriver.PREFIX + prefix + "_" + UUID.randomUUID().toString().replace("-", "");
    }

    private static final class H2VendingBridgeDriver implements Driver {
        static final String PREFIX = "jdbc:db2://127.0.0.1:50000/h2vend_";
        private final Driver h2Driver;

        H2VendingBridgeDriver(Driver h2Driver) {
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
