package dev.sdg.it;

import com.sun.net.httpserver.HttpServer;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import dev.sdg.server.SdgProperties;
import dev.sdg.server.security.AuthorizationService;
import dev.sdg.server.security.InMemorySecurityRepository;
import dev.sdg.server.storage.LoggingAuditStore;
import dev.sdg.server.storage.MetaSchemaDdlExporter;
import dev.sdg.server.webhooks.JdbcWebhookStore;
import dev.sdg.server.webhooks.SdgDomainEvent;
import dev.sdg.server.webhooks.WebhookModels;
import dev.sdg.server.webhooks.WebhookModels.DeliveryStatus;
import dev.sdg.server.webhooks.WebhookModels.WebhookDeliveryRecord;
import dev.sdg.server.webhooks.WebhookModels.WebhookDeliveryView;
import dev.sdg.server.webhooks.WebhookModels.WebhookView;
import dev.sdg.server.webhooks.WebhookService;
import liquibase.integration.spring.SpringLiquibase;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Multi-replica webhook outbox integration test running real Liquibase changelogs against PostgreSQL 17
 * with two independent {@link WebhookService} + {@link JdbcWebhookStore} replicas sharing one database.
 */
@Testcontainers
class MultiReplicaOutboxIT {

    @Container
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:17-alpine");

    private record ReceivedDelivery(
            String eventType,
            String deliveryId,
            String timestamp,
            String signature,
            String body
    ) {}

    @BeforeAll
    static void runLiquibaseMigrations() throws Exception {
        try (HikariDataSource ds = createPool("liquibase-migrator")) {
            SpringLiquibase liquibase = new SpringLiquibase();
            liquibase.setDataSource(ds);
            liquibase.setResourceLoader(new DefaultResourceLoader());
            liquibase.setChangeLog("classpath:" + MetaSchemaDdlExporter.MASTER_CHANGELOG);
            liquibase.setShouldRun(true);
            liquibase.afterPropertiesSet();

            // Verify every required enterprise metadata table was created by Liquibase
            try (Connection conn = ds.getConnection(); Statement st = conn.createStatement()) {
                for (String table : MetaSchemaDdlExporter.REQUIRED_TABLES) {
                    st.execute("SELECT 1 FROM " + table + " WHERE 1 = 0");
                }
            }
        }
    }

    @Test
    void deliversTenConcurrentEventsExactlyOnceAcrossTwoReplicasAndRecoversFrom503Backoff(@TempDir Path tempDir) throws Exception {
        CopyOnWriteArrayList<ReceivedDelivery> received = new CopyOnWriteArrayList<>();
        AtomicInteger receiverStatus = new AtomicInteger(200);
        HttpServer receiver = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        receiver.createContext("/hook", ex -> {
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            received.add(new ReceivedDelivery(
                    ex.getRequestHeaders().getFirst("X-SDG-Event"),
                    ex.getRequestHeaders().getFirst("X-SDG-Delivery"),
                    ex.getRequestHeaders().getFirst("X-SDG-Timestamp"),
                    ex.getRequestHeaders().getFirst("X-SDG-Signature"),
                    body
            ));
            ex.sendResponseHeaders(receiverStatus.get(), -1);
            ex.close();
        });
        receiver.start();

        SdgProperties props = testProps(tempDir);
        LoggingAuditStore auditStore = new LoggingAuditStore();
        AuthorizationService authz = new AuthorizationService(props, new InMemorySecurityRepository(), auditStore);

        try (HikariDataSource dsA = createPool("replica-a");
             HikariDataSource dsB = createPool("replica-b")) {
            JdbcClient jdbcA = JdbcClient.create(dsA);
            JdbcClient jdbcB = JdbcClient.create(dsB);
            JdbcWebhookStore storeA = new JdbcWebhookStore(jdbcA);
            JdbcWebhookStore storeB = new JdbcWebhookStore(jdbcB);

            String project = "outbox-it-" + UUID.randomUUID().toString().substring(0, 8);
            long nowMs = Instant.now().toEpochMilli();
            jdbcA.sql("""
                    INSERT INTO sdg_projects
                      (project_name, dialect, config_yaml, content_hash, version, is_sample, created_at, updated_at)
                    VALUES
                      (:project, 'POSTGRESQL', :yaml, 'hash-it', 1, FALSE, :now, :now)
                    """)
                    .param("project", project)
                    .param("yaml", "name: " + project)
                    .param("now", nowMs)
                    .update();

            WebhookService replicaA = new WebhookService(storeA, authz, auditStore, props);
            WebhookService replicaB = new WebhookService(storeB, authz, auditStore, props);
            try {
                String targetUrl = "http://127.0.0.1:" + receiver.getAddress().getPort() + "/hook";
                WebhookView hook = replicaA.create(
                        project, targetUrl, List.of(WebhookModels.EVENT_RUN_COMPLETED),
                        "whsec_real_pg_multi_replica_secret_01", true);

                // -----------------------------------------------------------------
                // Part 1: 10 concurrent domain events across both replicas + simultaneous polling on BOTH replicas
                // -----------------------------------------------------------------
                int eventCount = 10;
                CountDownLatch startGate = new CountDownLatch(1);
                List<Future<?>> tasks = new ArrayList<>();
                try (ExecutorService pool = Executors.newFixedThreadPool(12)) {
                    for (int i = 0; i < eventCount; i++) {
                        final int idx = i;
                        WebhookService targetReplica = (idx % 2 == 0) ? replicaA : replicaB;
                        tasks.add(pool.submit(() -> {
                            awaitGate(startGate);
                            targetReplica.onDomainEvent(new SdgDomainEvent(
                                    WebhookModels.EVENT_RUN_COMPLETED,
                                    project,
                                    Map.of("runId", "concurrent-run-" + idx)
                            ));
                        }));
                    }
                    // Simultaneously race processPendingDeliveries() on BOTH replicas while events are in flight
                    tasks.add(pool.submit(() -> {
                        awaitGate(startGate);
                        for (int p = 0; p < 5; p++) {
                            replicaA.processPendingDeliveries();
                        }
                    }));
                    tasks.add(pool.submit(() -> {
                        awaitGate(startGate);
                        for (int p = 0; p < 5; p++) {
                            replicaB.processPendingDeliveries();
                        }
                    }));

                    startGate.countDown();
                    for (Future<?> f : tasks) {
                        f.get(15, TimeUnit.SECONDS);
                    }
                }

                // Wait until all 10 durable outbox rows reach DELIVERED in PostgreSQL
                awaitAllDelivered(replicaA, project, hook.webhookId(), eventCount);

                // Extra simultaneous poll cycle on both replicas must claim 0 additional rows
                assertThat(replicaA.processPendingDeliveries()).isZero();
                assertThat(replicaB.processPendingDeliveries()).isZero();

                List<WebhookDeliveryView> phase1Logs = replicaB.listDeliveries(project, hook.webhookId(), 50);
                assertThat(phase1Logs).hasSize(eventCount);
                assertThat(phase1Logs).allSatisfy(d -> {
                    assertThat(d.status()).isEqualTo(DeliveryStatus.DELIVERED);
                    assertThat(d.attempts()).isEqualTo(1);
                    assertThat(d.lastStatusCode()).isEqualTo(200);
                    assertThat(d.lastError()).isNull();
                });

                // Exact-once HTTP delivery assertion: exactly 10 HTTP deliveries, 10 unique delivery IDs, valid HMAC signatures
                assertThat(received).hasSize(eventCount);
                Set<String> uniqueDeliveryIds = received.stream()
                        .map(ReceivedDelivery::deliveryId)
                        .collect(Collectors.toSet());
                assertThat(uniqueDeliveryIds).hasSize(eventCount);
                for (ReceivedDelivery req : received) {
                    assertThat(req.deliveryId()).isNotBlank();
                    assertThat(req.eventType()).isEqualTo(WebhookModels.EVENT_RUN_COMPLETED);
                    String expectedSig = "sha256=" + WebhookService.computeHmacSha256(
                            hook.signingSecret(), req.timestamp() + "." + req.body());
                    assertThat(req.signature()).isEqualTo(expectedSig);
                }

                // Also race 6 pre-enqueued due PENDING rows directly through BOTH replicas' CAS claimer
                received.clear();
                int racedDueCount = 6;
                Instant dueAt = Instant.now().minusSeconds(2);
                for (int i = 0; i < racedDueCount; i++) {
                    String dlvId = "dlv_cas_" + i + "_" + UUID.randomUUID().toString().substring(0, 8);
                    storeA.enqueueDelivery(new WebhookDeliveryRecord(
                            dlvId, hook.webhookId(), project, WebhookModels.EVENT_RUN_COMPLETED,
                            "{\"id\":\"" + dlvId + "\",\"event\":\"run.completed\",\"data\":{\"cas\":" + i + "}}",
                            DeliveryStatus.PENDING, 0, 4, dueAt, null, null, dueAt, dueAt
                    ));
                }
                CountDownLatch casGate = new CountDownLatch(1);
                int claimedA;
                int claimedB;
                try (ExecutorService casPool = Executors.newFixedThreadPool(2)) {
                    Future<Integer> fA = casPool.submit(() -> {
                        awaitGate(casGate);
                        return replicaA.processPendingDeliveries();
                    });
                    Future<Integer> fB = casPool.submit(() -> {
                        awaitGate(casGate);
                        return replicaB.processPendingDeliveries();
                    });
                    casGate.countDown();
                    claimedA = fA.get(15, TimeUnit.SECONDS);
                    claimedB = fB.get(15, TimeUnit.SECONDS);
                }
                assertThat(claimedA + claimedB).isEqualTo(racedDueCount);
                assertThat(received).hasSize(racedDueCount);
                assertThat(received.stream().map(ReceivedDelivery::deliveryId).collect(Collectors.toSet()))
                        .hasSize(racedDueCount);

                // -----------------------------------------------------------------
                // Part 2: Crash-recovery backoff retry (HTTP 503 on attempt 1 -> Replica A dies -> Replica B delivers 200)
                // -----------------------------------------------------------------
                received.clear();
                receiverStatus.set(503);

                replicaA.onDomainEvent(new SdgDomainEvent(
                        WebhookModels.EVENT_RUN_COMPLETED,
                        project,
                        Map.of("runId", "crash-recovery-run-1")
                ));

                WebhookDeliveryView retrying = awaitStatusMatching(
                        replicaB, project, hook.webhookId(), DeliveryStatus.RETRYING);
                assertThat(retrying.attempts()).isEqualTo(1);
                assertThat(retrying.lastStatusCode()).isEqualTo(503);
                assertThat(retrying.lastError()).isEqualTo("HTTP 503");
                assertThat(received).hasSize(1);
                String retryDeliveryId = retrying.deliveryId();

                // Simulate Replica A crash/shutdown before retry backoff elapses
                replicaA.shutdown();

                // Receiver recovers to 200; Replica B polls once the 1s exponential backoff elapses
                receiverStatus.set(200);
                int retried = awaitReplicaRetry(replicaB, 6_000L);
                assertThat(retried).isEqualTo(1);

                WebhookDeliveryView recovered = replicaB.listDeliveries(project, hook.webhookId(), 50).stream()
                        .filter(d -> d.deliveryId().equals(retryDeliveryId))
                        .findFirst()
                        .orElseThrow();
                assertThat(recovered.status()).isEqualTo(DeliveryStatus.DELIVERED);
                assertThat(recovered.attempts()).isEqualTo(2);
                assertThat(recovered.lastStatusCode()).isEqualTo(200);
                assertThat(recovered.lastError()).isNull();

                // Both attempts carried the identical delivery ID, payload, and valid HMAC-SHA256 signatures
                assertThat(received).hasSize(2);
                ReceivedDelivery attempt1 = received.get(0);
                ReceivedDelivery attempt2 = received.get(1);
                assertThat(attempt1.deliveryId()).isEqualTo(retryDeliveryId);
                assertThat(attempt2.deliveryId()).isEqualTo(retryDeliveryId);
                assertThat(attempt2.body()).isEqualTo(attempt1.body());
                assertThat(attempt2.signature()).isEqualTo(
                        "sha256=" + WebhookService.computeHmacSha256(
                                hook.signingSecret(), attempt2.timestamp() + "." + attempt2.body()));
            } finally {
                replicaA.shutdown();
                replicaB.shutdown();
            }
        } finally {
            receiver.stop(0);
        }
    }

    private static HikariDataSource createPool(String poolName) {
        HikariConfig hc = new HikariConfig();
        hc.setPoolName(poolName);
        hc.setJdbcUrl(postgres.getJdbcUrl());
        hc.setUsername(postgres.getUsername());
        hc.setPassword(postgres.getPassword());
        hc.setMaximumPoolSize(6);
        return new HikariDataSource(hc);
    }

    private static void awaitGate(CountDownLatch gate) {
        try {
            gate.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
    }

    private static void awaitAllDelivered(
            WebhookService service,
            String project,
            String webhookId,
            int expectedCount
    ) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 15_000L;
        while (System.currentTimeMillis() < deadline) {
            List<WebhookDeliveryView> rows = service.listDeliveries(project, webhookId, 50);
            long deliveredCount = rows.stream().filter(d -> d.status() == DeliveryStatus.DELIVERED).count();
            if (deliveredCount >= expectedCount) {
                return;
            }
            Thread.sleep(50L);
        }
        throw new AssertionError("Timed out waiting for " + expectedCount + " DELIVERED rows; latest="
                + service.listDeliveries(project, webhookId, 50));
    }

    private static WebhookDeliveryView awaitStatusMatching(
            WebhookService service,
            String project,
            String webhookId,
            DeliveryStatus status
    ) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 10_000L;
        while (System.currentTimeMillis() < deadline) {
            for (WebhookDeliveryView view : service.listDeliveries(project, webhookId, 50)) {
                if (view.status() == status) {
                    return view;
                }
            }
            Thread.sleep(50L);
        }
        throw new AssertionError("Timed out waiting for delivery status " + status + "; latest="
                + service.listDeliveries(project, webhookId, 50));
    }

    private static int awaitReplicaRetry(WebhookService replica, long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            int dispatched = replica.processPendingDeliveries();
            if (dispatched > 0) {
                return dispatched;
            }
            Thread.sleep(100L);
        }
        return 0;
    }

    private static SdgProperties testProps(Path tempDir) {
        return new SdgProperties(
                "SDG Outbox IT",
                tempDir.resolve("workspaces").toString(),
                tempDir.resolve("drivers").toString(),
                tempDir.resolve("output").toString(),
                tempDir.resolve("runs").toString(),
                tempDir.resolve("examples").toString(),
                true,
                false,
                false,
                true,
                List.of("http://localhost:*"),
                4,
                120,
                "database",
                null,
                new SdgProperties.AuthProperties("none", null),
                null
        );
    }
}
