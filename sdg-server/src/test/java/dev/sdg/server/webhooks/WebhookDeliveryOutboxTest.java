package dev.sdg.server.webhooks;

import com.sun.net.httpserver.HttpServer;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import dev.sdg.server.SdgProperties;
import dev.sdg.server.security.AuthorizationService;
import dev.sdg.server.security.InMemorySecurityRepository;
import dev.sdg.server.storage.FilesystemArtifactStore;
import dev.sdg.server.storage.LoggingAuditStore;
import dev.sdg.server.storage.MetaSchemaDdlExporter;
import dev.sdg.server.webhooks.WebhookModels.DeliveryStatus;
import dev.sdg.server.webhooks.WebhookModels.WebhookDeliveryRecord;
import dev.sdg.server.webhooks.WebhookModels.WebhookDeliveryView;
import dev.sdg.server.webhooks.WebhookModels.WebhookView;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import liquibase.integration.spring.SpringLiquibase;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class WebhookDeliveryOutboxTest {

    private record ReceivedRequest(String event, String deliveryId, String timestamp, String signature, String body) {}

    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> now;

        MutableClock(Instant initial) {
            this.now = new AtomicReference<>(initial);
        }

        void advanceMillis(long millis) {
            now.updateAndGet(cur -> cur.plusMillis(millis));
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now.get();
        }
    }

    @Test
    void enqueuesDurablyPersistsBackoffAndRecoversAcrossSimulatedPodRestartOnFilesystem(@TempDir Path tempDir) throws Exception {
        SdgProperties props = testProps(tempDir);
        FilesystemArtifactStore artifactStore = new FilesystemArtifactStore(props);
        LoggingAuditStore auditStore = new LoggingAuditStore();
        AuthorizationService authz = new AuthorizationService(props, new InMemorySecurityRepository(), auditStore);

        Instant t0 = Instant.parse("2026-01-15T10:00:00Z");
        MutableClock clock = new MutableClock(t0);

        AtomicInteger responseStatus = new AtomicInteger(503);
        CopyOnWriteArrayList<ReceivedRequest> received = new CopyOnWriteArrayList<>();
        HttpServer receiver = startReceiver(responseStatus, received);

        FilesystemWebhookStore store1 = new FilesystemWebhookStore(artifactStore);
        WebhookService service1 = new WebhookService(store1, authz, auditStore, props, clock, WebhookService.RETRY_DELAYS_MS);
        WebhookService service2 = null;
        try {
            String url = "http://127.0.0.1:" + receiver.getAddress().getPort() + "/hook";
            WebhookView hook = service1.create("orders", url, List.of(WebhookModels.EVENT_RUN_COMPLETED), null, true);

            service1.onDomainEvent(new SdgDomainEvent(
                    WebhookModels.EVENT_RUN_COMPLETED, "orders", Map.of("runId", "run-fs-1")));

            WebhookDeliveryView retrying = awaitDeliveryStatus(
                    service1, "orders", hook.webhookId(), DeliveryStatus.RETRYING);
            assertThat(retrying.attempts()).isEqualTo(1);
            assertThat(retrying.maxAttempts()).isEqualTo(4);
            assertThat(retrying.lastStatusCode()).isEqualTo(503);
            assertThat(retrying.lastError()).isEqualTo("HTTP 503");
            assertThat(retrying.nextAttemptAt()).isEqualTo(t0.plusMillis(1_000L));

            // Not due yet at +500ms
            clock.advanceMillis(500L);
            assertThat(service1.processPendingDeliveries()).isZero();

            // Simulate pod restart: shut down service1 and reload store from disk into fresh service2
            service1.shutdown();
            FilesystemWebhookStore store2 = new FilesystemWebhookStore(artifactStore);
            service2 = new WebhookService(store2, authz, auditStore, props, clock, WebhookService.RETRY_DELAYS_MS);

            // Receiver recovers and backoff window elapses
            responseStatus.set(200);
            clock.advanceMillis(500L);

            int processed = service2.processPendingDeliveries();
            assertThat(processed).isEqualTo(1);

            List<WebhookDeliveryView> logs = service2.listDeliveries("orders", hook.webhookId(), 10);
            assertThat(logs).hasSize(1);
            WebhookDeliveryView delivered = logs.getFirst();
            assertThat(delivered.deliveryId()).isEqualTo(retrying.deliveryId());
            assertThat(delivered.status()).isEqualTo(DeliveryStatus.DELIVERED);
            assertThat(delivered.attempts()).isEqualTo(2);
            assertThat(delivered.lastStatusCode()).isEqualTo(200);
            assertThat(delivered.lastError()).isNull();

            // Both attempts carried the identical delivery ID and payload, and retry signature is valid
            assertThat(received).hasSize(2);
            ReceivedRequest first = received.get(0);
            ReceivedRequest retry = received.get(1);
            assertThat(retry.deliveryId()).isEqualTo(first.deliveryId());
            assertThat(retry.body()).isEqualTo(first.body());
            assertThat(retry.signature()).isEqualTo(
                    "sha256=" + WebhookService.computeHmacSha256(hook.signingSecret(), retry.timestamp() + "." + retry.body()));
        } finally {
            service1.shutdown();
            if (service2 != null) service2.shutdown();
            receiver.stop(0);
        }
    }

    @Test
    void exhaustsExponentialBackoffAndTransitionsToFailed(@TempDir Path tempDir) throws Exception {
        SdgProperties props = testProps(tempDir);
        FilesystemArtifactStore artifactStore = new FilesystemArtifactStore(props);
        LoggingAuditStore auditStore = new LoggingAuditStore();
        AuthorizationService authz = new AuthorizationService(props, new InMemorySecurityRepository(), auditStore);

        Instant t0 = Instant.parse("2026-01-15T12:00:00Z");
        MutableClock clock = new MutableClock(t0);

        AtomicInteger responseStatus = new AtomicInteger(500);
        CopyOnWriteArrayList<ReceivedRequest> received = new CopyOnWriteArrayList<>();
        HttpServer receiver = startReceiver(responseStatus, received);

        FilesystemWebhookStore store = new FilesystemWebhookStore(artifactStore);
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        WebhookService service = new WebhookService(store, authz, auditStore, props, clock, WebhookService.RETRY_DELAYS_MS, meters);
        try {
            String url = "http://127.0.0.1:" + receiver.getAddress().getPort() + "/hook";
            WebhookView hook = service.create("billing", url, List.of(WebhookModels.EVENT_RUN_FAILED), null, true);

            service.onDomainEvent(new SdgDomainEvent(
                    WebhookModels.EVENT_RUN_FAILED, "billing", Map.of("runId", "run-fail-1")));

            WebhookDeliveryView after1 = awaitDeliveryStatus(service, "billing", hook.webhookId(), DeliveryStatus.RETRYING);
            assertThat(after1.attempts()).isEqualTo(1);
            assertThat(after1.nextAttemptAt()).isEqualTo(t0.plusMillis(1_000L));
            assertThat(meters.get("sdg.webhooks.outbox.depth").gauge().value()).isEqualTo(1.0);
            assertThat(meters.get("sdg.webhooks.outbox.dead_letters").gauge().value()).isEqualTo(0.0);

            // Attempt 2 (+1s) -> backoff 4s
            clock.advanceMillis(1_000L);
            assertThat(service.processPendingDeliveries()).isEqualTo(1);
            WebhookDeliveryView after2 = service.listDeliveries("billing", hook.webhookId(), 10).getFirst();
            assertThat(after2.status()).isEqualTo(DeliveryStatus.RETRYING);
            assertThat(after2.attempts()).isEqualTo(2);
            assertThat(after2.nextAttemptAt()).isEqualTo(clock.instant().plusMillis(4_000L));

            // Attempt 3 (+4s) -> backoff 16s
            clock.advanceMillis(4_000L);
            assertThat(service.processPendingDeliveries()).isEqualTo(1);
            WebhookDeliveryView after3 = service.listDeliveries("billing", hook.webhookId(), 10).getFirst();
            assertThat(after3.status()).isEqualTo(DeliveryStatus.RETRYING);
            assertThat(after3.attempts()).isEqualTo(3);
            assertThat(after3.nextAttemptAt()).isEqualTo(clock.instant().plusMillis(16_000L));

            // Attempt 4 (+16s) -> terminal FAILED
            clock.advanceMillis(16_000L);
            assertThat(service.processPendingDeliveries()).isEqualTo(1);
            WebhookDeliveryView after4 = service.listDeliveries("billing", hook.webhookId(), 10).getFirst();
            assertThat(after4.status()).isEqualTo(DeliveryStatus.FAILED);
            assertThat(after4.attempts()).isEqualTo(4);
            assertThat(after4.lastStatusCode()).isEqualTo(500);
            assertThat(after4.lastError()).isEqualTo("HTTP 500");

            // Never retried again after terminal FAILED
            clock.advanceMillis(60_000L);
            assertThat(service.processPendingDeliveries()).isZero();
            assertThat(received).hasSize(4);
            assertThat(meters.get("sdg.webhooks.outbox.depth").gauge().value()).isEqualTo(0.0);
            assertThat(meters.get("sdg.webhooks.outbox.dead_letters").gauge().value()).isEqualTo(1.0);
            assertThat(meters.get("sdg.webhooks.deliveries").tag("outcome", "retried").counter().count()).isEqualTo(3.0);
            assertThat(meters.get("sdg.webhooks.deliveries").tag("outcome", "dead_letter").counter().count()).isEqualTo(1.0);
        } finally {
            service.shutdown();
            receiver.stop(0);
        }
    }

    @Test
    void persistsOutboxAndRecoversAcrossRestartInH2LiquibaseJdbcStore(@TempDir Path tempDir) throws Exception {
        // Verify portable Liquibase offline DDL across dialects
        for (String dialect : List.of("postgresql", "mysql", "mssql", "db2", "oracle")) {
            String ddl = MetaSchemaDdlExporter.exportSql(dialect, null);
            assertThat(ddl)
                    .as("DDL for dialect %s must define sdg_webhook_deliveries and indexes", dialect)
                    .containsIgnoringCase("sdg_webhook_deliveries")
                    .containsIgnoringCase("idx_sdg_wh_dlv_due")
                    .containsIgnoringCase("idx_sdg_wh_dlv_hook");
        }

        HikariConfig hc = new HikariConfig();
        hc.setJdbcUrl("jdbc:h2:mem:sdg_wh_outbox_jdbc_test;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        hc.setUsername("sa");
        hc.setPassword("");

        AtomicInteger responseStatus = new AtomicInteger(502);
        CopyOnWriteArrayList<ReceivedRequest> received = new CopyOnWriteArrayList<>();
        HttpServer receiver = startReceiver(responseStatus, received);

        WebhookService service1 = null;
        WebhookService service2 = null;
        try (HikariDataSource ds = new HikariDataSource(hc)) {
            SpringLiquibase liquibase = new SpringLiquibase();
            liquibase.setDataSource(ds);
            liquibase.setResourceLoader(new DefaultResourceLoader());
            liquibase.setChangeLog("classpath:db/changelog/db.changelog-master.yaml");
            liquibase.setShouldRun(true);
            liquibase.afterPropertiesSet();

            JdbcClient jdbc = JdbcClient.create(ds);
            Instant t0 = Instant.parse("2026-01-15T14:00:00Z");
            MutableClock clock = new MutableClock(t0);

            jdbc.sql("""
                    INSERT INTO sdg_projects
                      (project_name, dialect, config_yaml, content_hash, version, is_sample, created_at, updated_at)
                    VALUES
                      ('orders-jdbc', 'POSTGRESQL', 'name: orders-jdbc', 'hash-1', 1, FALSE, :now, :now)
                    """)
                    .param("now", t0.toEpochMilli())
                    .update();

            SdgProperties props = testProps(tempDir);
            LoggingAuditStore auditStore = new LoggingAuditStore();
            AuthorizationService authz = new AuthorizationService(props, new InMemorySecurityRepository(), auditStore);

            JdbcWebhookStore store1 = new JdbcWebhookStore(jdbc);
            service1 = new WebhookService(store1, authz, auditStore, props, clock, WebhookService.RETRY_DELAYS_MS);

            String url = "http://127.0.0.1:" + receiver.getAddress().getPort() + "/hook";
            WebhookView hook = service1.create("orders-jdbc", url, List.of(WebhookModels.EVENT_RUN_COMPLETED), null, true);

            service1.onDomainEvent(new SdgDomainEvent(
                    WebhookModels.EVENT_RUN_COMPLETED, "orders-jdbc", Map.of("runId", "run-jdbc-1")));

            WebhookDeliveryView retrying = awaitDeliveryStatus(
                    service1, "orders-jdbc", hook.webhookId(), DeliveryStatus.RETRYING);
            assertThat(retrying.attempts()).isEqualTo(1);
            assertThat(retrying.lastStatusCode()).isEqualTo(502);

            // Confirm direct row in sdg_webhook_deliveries
            String dbStatus = jdbc.sql("SELECT status FROM sdg_webhook_deliveries WHERE delivery_id = :id")
                    .param("id", retrying.deliveryId())
                    .query(String.class)
                    .single();
            assertThat(dbStatus).isEqualTo("RETRYING");
            assertThat(store1.outboxCounts().pendingOrRetrying()).isEqualTo(1L);
            assertThat(store1.outboxCounts().deadLetters()).isZero();

            // Simulate pod restart with a brand new JdbcWebhookStore + WebhookService over the same DB
            service1.shutdown();
            JdbcWebhookStore store2 = new JdbcWebhookStore(jdbc);
            service2 = new WebhookService(store2, authz, auditStore, props, clock, WebhookService.RETRY_DELAYS_MS);

            responseStatus.set(200);
            clock.advanceMillis(1_000L);
            assertThat(service2.processPendingDeliveries()).isEqualTo(1);

            WebhookDeliveryView delivered = service2.listDeliveries("orders-jdbc", hook.webhookId(), 10).getFirst();
            assertThat(delivered.status()).isEqualTo(DeliveryStatus.DELIVERED);
            assertThat(delivered.attempts()).isEqualTo(2);
            assertThat(delivered.lastStatusCode()).isEqualTo(200);
            assertThat(delivered.lastError()).isNull();

            // Verify claimDueDeliveries lease exclusivity prevents duplicate concurrent claims
            Instant claimTime = clock.instant();
            store2.enqueueDelivery(new WebhookDeliveryRecord(
                    "dlv_lease_check",
                    hook.webhookId(),
                    "orders-jdbc",
                    WebhookModels.EVENT_RUN_COMPLETED,
                    "{\"id\":\"dlv_lease_check\"}",
                    DeliveryStatus.PENDING,
                    0,
                    4,
                    claimTime,
                    null,
                    null,
                    claimTime,
                    claimTime
            ));
            assertThat(store2.claimDueDeliveries(claimTime, 10))
                    .extracting(WebhookDeliveryRecord::deliveryId)
                    .containsExactly("dlv_lease_check");
            assertThat(store2.claimDueDeliveries(claimTime, 10)).isEmpty();

            // Verify FK ON DELETE CASCADE cleans up delivery rows when webhook is deleted
            service2.delete("orders-jdbc", hook.webhookId());
            long remaining = jdbc.sql("SELECT COUNT(*) FROM sdg_webhook_deliveries WHERE webhook_id = :id")
                    .param("id", hook.webhookId())
                    .query(Long.class)
                    .single();
            assertThat(remaining).isZero();
        } finally {
            if (service1 != null) service1.shutdown();
            if (service2 != null) service2.shutdown();
            receiver.stop(0);
        }
    }

    @Test
    void multiReplicaPollDoesNotDoubleDeliverInFlightInitialDispatchAndRecoversOnShutdown(
            @TempDir Path tempDir
    ) throws Exception {
        CountDownLatch requestArrived = new CountDownLatch(1);
        CountDownLatch releaseResponse = new CountDownLatch(1);
        AtomicInteger totalCalls = new AtomicInteger();

        HttpServer slowReceiver = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        slowReceiver.createContext("/hook", ex -> {
            ex.getRequestBody().readAllBytes();
            int callNo = totalCalls.incrementAndGet();
            if (callNo == 1) {
                requestArrived.countDown();
                try {
                    releaseResponse.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
            }
            ex.sendResponseHeaders(200, -1);
            ex.close();
        });
        slowReceiver.start();

        SdgProperties props = testProps(tempDir);
        FilesystemArtifactStore artifactStore = new FilesystemArtifactStore(props);
        LoggingAuditStore auditStore = new LoggingAuditStore();
        AuthorizationService authz = new AuthorizationService(props, new InMemorySecurityRepository(), auditStore);
        FilesystemWebhookStore sharedStore = new FilesystemWebhookStore(artifactStore);
        MutableClock clock = new MutableClock(Instant.parse("2026-12-20T05:00:00Z"));

        WebhookService replicaA = new WebhookService(
                sharedStore, authz, auditStore, props, clock, new long[]{1_000L});
        WebhookService replicaB = new WebhookService(
                sharedStore, authz, auditStore, props, clock, new long[]{1_000L});
        try {
            WebhookView hook = replicaA.create(
                    "multi-replica",
                    "http://127.0.0.1:" + slowReceiver.getAddress().getPort() + "/hook",
                    List.of(WebhookModels.EVENT_RUN_COMPLETED),
                    "multi-replica-secret-1234567890",
                    true
            );

            // 1. Replica A dispatches immediately with a 30s visibility lease; Replica B polling at 'now' claims 0 rows
            replicaA.onDomainEvent(new SdgDomainEvent(WebhookModels.EVENT_RUN_COMPLETED, "multi-replica", Map.of("runId", "r-1")));
            assertThat(requestArrived.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(replicaB.processPendingDeliveries()).isZero();

            releaseResponse.countDown();
            WebhookDeliveryView delivered = awaitDeliveryStatus(replicaA, "multi-replica", hook.webhookId(), DeliveryStatus.DELIVERED);
            assertThat(delivered.attempts()).isEqualTo(1);
            assertThat(totalCalls.get()).isEqualTo(1);

            // 2. When Replica A's executor is shut down (RejectedExecutionException), lease resets to 'now' so Replica B recovers immediately
            replicaA.shutdown();
            replicaA.onDomainEvent(new SdgDomainEvent(WebhookModels.EVENT_RUN_COMPLETED, "multi-replica", Map.of("runId", "r-2")));
            assertThat(replicaB.processPendingDeliveries()).isEqualTo(1);
            assertThat(totalCalls.get()).isEqualTo(2);
        } finally {
            releaseResponse.countDown();
            replicaA.shutdown();
            replicaB.shutdown();
            slowReceiver.stop(0);
        }
    }

    private static WebhookDeliveryView awaitDeliveryStatus(
            WebhookService service,
            String projectName,
            String webhookId,
            DeliveryStatus expected
    ) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5_000L;
        while (System.currentTimeMillis() < deadline) {
            List<WebhookDeliveryView> rows = service.listDeliveries(projectName, webhookId, 10);
            if (!rows.isEmpty() && rows.getFirst().status() == expected) {
                return rows.getFirst();
            }
            Thread.sleep(25L);
        }
        List<WebhookDeliveryView> latest = service.listDeliveries(projectName, webhookId, 10);
        throw new AssertionError("Timed out waiting for status " + expected + "; latest deliveries=" + latest);
    }

    private static HttpServer startReceiver(
            AtomicInteger responseStatus,
            CopyOnWriteArrayList<ReceivedRequest> received
    ) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/hook", ex -> {
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            received.add(new ReceivedRequest(
                    ex.getRequestHeaders().getFirst("X-SDG-Event"),
                    ex.getRequestHeaders().getFirst("X-SDG-Delivery"),
                    ex.getRequestHeaders().getFirst("X-SDG-Timestamp"),
                    ex.getRequestHeaders().getFirst("X-SDG-Signature"),
                    body
            ));
            ex.sendResponseHeaders(responseStatus.get(), -1);
            ex.close();
        });
        server.start();
        return server;
    }

    private static SdgProperties testProps(Path tempDir) {
        return new SdgProperties(
                "SDG Test",
                tempDir.resolve("workspaces").toString(),
                tempDir.resolve("drivers").toString(),
                tempDir.resolve("output").toString(),
                tempDir.resolve("runs").toString(),
                tempDir.resolve("examples").toString(),
                true,
                true,
                false,
                true,
                List.of("http://localhost:*"),
                4,
                120,
                "filesystem",
                null,
                new SdgProperties.AuthProperties("none", null),
                null
        );
    }
}
