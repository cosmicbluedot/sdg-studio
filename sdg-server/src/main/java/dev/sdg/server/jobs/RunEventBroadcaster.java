package dev.sdg.server.jobs;

import dev.sdg.server.ApiDtos;
import dev.sdg.server.SdgProperties;
import dev.sdg.server.security.ServerSecretService;
import dev.sdg.server.storage.RunRecord;
import dev.sdg.server.storage.RunStore;
import dev.sdg.server.storage.StorageConfiguration;
import dev.sdg.server.webhooks.SdgDomainEvent;
import dev.sdg.server.webhooks.WebhookModels;
import jakarta.annotation.PreDestroy;
import org.postgresql.PGConnection;
import org.postgresql.PGNotification;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

import javax.sql.DataSource;
import java.io.IOException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Manages live Server-Sent Event (SSE) subscriptions for running jobs with:
 * <ul>
 *   <li>30-minute stream timeout with 15-second keepalive comment heartbeats</li>
 *   <li>Monotonic event IDs and {@code Last-Event-ID} reconnection snapshot delivery</li>
 *   <li>Automatic cross-replica fan-out via PostgreSQL {@code LISTEN/NOTIFY} when backed by PostgreSQL</li>
 * </ul>
 */
@Component
public class RunEventBroadcaster {

    private static final Logger log = LoggerFactory.getLogger(RunEventBroadcaster.class);
    private static final long SSE_TIMEOUT_MS = 1_800_000L;
    private static final String PG_CHANNEL = "sdg_run_events";

    private record PgEnvelope(
            String origin,
            String runId,
            String status,
            String currentTable,
            long rowsEmitted,
            boolean terminal,
            long estimatedTargetRows,
            int completedTables,
            int totalTables
    ) {}

    private final RunStore runStore;
    private final ApplicationEventPublisher eventPublisher;
    private final DataSource pgDataSource;
    private final RedisRunEventRelay redisRelay;
    private final String instanceId = UUID.randomUUID().toString();
    private final AtomicLong eventSeq = new AtomicLong(1L);
    private final AtomicBoolean running = new AtomicBoolean(true);
    private final Map<String, CopyOnWriteArrayList<SseEmitter>> emittersByRun = new ConcurrentHashMap<>();
    private final JsonMapper mapper = JsonMapper.builder()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
            .build();
    private final Thread listenerThread;

    public RunEventBroadcaster(
            StorageConfiguration.StorageBackend backend,
            RunStore runStore,
            ApplicationEventPublisher eventPublisher,
            SdgProperties props,
            ServerSecretService secrets
    ) {
        this.runStore = runStore;
        this.eventPublisher = eventPublisher;
        String rawRedisUrl = props != null ? props.redisUrl() : "";
        String resolvedRedisUrl = (rawRedisUrl != null && !rawRedisUrl.isBlank())
                ? (secrets != null ? secrets.resolve(rawRedisUrl) : rawRedisUrl)
                : "";
        String label = backend != null && backend.engineLabel() != null
                ? backend.engineLabel().toLowerCase(Locale.ROOT)
                : "";
        if (!resolvedRedisUrl.isBlank()) {
            this.pgDataSource = null;
            this.listenerThread = null;
            this.redisRelay = new RedisRunEventRelay(resolvedRedisUrl, PG_CHANNEL, this::handlePgNotification);
            log.info("Enabled Redis Pub/Sub cross-replica SSE fan-out on channel '{}'", PG_CHANNEL);
        } else if (backend != null && backend.managedDataSource() != null && label.contains("postgresql")) {
            this.pgDataSource = backend.managedDataSource();
            this.redisRelay = null;
            this.listenerThread = Thread.ofVirtual().name("sdg-pg-sse-listener").start(this::listenLoop);
            log.info("Enabled PostgreSQL LISTEN/NOTIFY cross-replica SSE fan-out on channel '{}'", PG_CHANNEL);
        } else {
            this.pgDataSource = null;
            this.redisRelay = null;
            this.listenerThread = null;
        }
    }

    public boolean isCrossReplicaEnabled() {
        return pgDataSource != null || redisRelay != null;
    }

    public SseEmitter subscribe(RunRecord record) {
        return subscribe(record, null);
    }

    public SseEmitter subscribe(RunRecord record, String lastEventId) {
        String runId = record.runId();
        SseEmitter emitter = new SseEmitter(SSE_TIMEOUT_MS);
        CopyOnWriteArrayList<SseEmitter> list = emittersByRun.computeIfAbsent(runId, _ -> new CopyOnWriteArrayList<>());
        list.add(emitter);

        Runnable cleanup = () -> removeEmitter(runId, emitter);
        emitter.onCompletion(cleanup);
        emitter.onTimeout(cleanup);
        emitter.onError(_ -> cleanup.run());

        try {
            // Always send the authoritative current snapshot (including on Last-Event-ID reconnects)
            emitter.send(SseEmitter.event()
                    .id(nextEventId())
                    .name("status")
                    .data(record.toResponse()));
            if (record.isTerminal()) {
                emitter.complete();
                removeEmitter(runId, emitter);
            }
        } catch (IOException ignored) {
            removeEmitter(runId, emitter);
        }
        return emitter;
    }

    public void broadcast(RunRecord record) {
        ApiDtos.RunStatusResponse payload = record.toResponse();
        deliverLocal(record.runId(), payload, false);
        publishPgNotify(record, false);
    }

    public void complete(RunRecord record) {
        ApiDtos.RunStatusResponse payload = record.toResponse();
        deliverLocal(record.runId(), payload, true);
        publishPgNotify(record, true);
        if (eventPublisher != null && ("COMPLETED".equals(record.status()) || "FAILED".equals(record.status()))) {
            String eventType = "COMPLETED".equals(record.status())
                    ? WebhookModels.EVENT_RUN_COMPLETED
                    : WebhookModels.EVENT_RUN_FAILED;
            java.util.Map<String, Object> data = new java.util.LinkedHashMap<>();
            data.put("runId", record.runId());
            data.put("status", record.status());
            data.put("rowsEmitted", record.rowsEmitted().get());
            data.put("triggeredBy", record.triggeredBy());
            if (record.error() != null) data.put("error", record.error());
            eventPublisher.publishEvent(new SdgDomainEvent(eventType, record.workspace(), data));
        }
    }

    @Scheduled(fixedDelay = 15_000)
    public void sendKeepalives() {
        if (emittersByRun.isEmpty()) return;
        for (Map.Entry<String, CopyOnWriteArrayList<SseEmitter>> entry : emittersByRun.entrySet()) {
            String runId = entry.getKey();
            CopyOnWriteArrayList<SseEmitter> list = entry.getValue();
            for (SseEmitter emitter : list) {
                try {
                    emitter.send(SseEmitter.event().comment("keepalive"));
                } catch (Exception e) {
                    removeEmitter(runId, emitter);
                }
            }
        }
    }

    @PreDestroy
    public void shutdown() {
        running.set(false);
        if (redisRelay != null) {
            redisRelay.close();
        }
        if (listenerThread != null) {
            listenerThread.interrupt();
        }
        for (CopyOnWriteArrayList<SseEmitter> list : emittersByRun.values()) {
            for (SseEmitter emitter : list) {
                try {
                    emitter.complete();
                } catch (Exception ex) {
                    log.debug("Failed completing SSE emitter on shutdown: {}", ex.getMessage());
                }
            }
        }
        emittersByRun.clear();
    }

    private void deliverLocal(String runId, ApiDtos.RunStatusResponse payload, boolean terminal) {
        CopyOnWriteArrayList<SseEmitter> list = terminal ? emittersByRun.remove(runId) : emittersByRun.get(runId);
        if (list == null || list.isEmpty()) return;
        String id = nextEventId();
        for (SseEmitter emitter : list) {
            try {
                emitter.send(SseEmitter.event().id(id).name("status").data(payload));
                if (terminal) {
                    emitter.complete();
                }
            } catch (Exception e) {
                if (!terminal) {
                    removeEmitter(runId, emitter);
                }
            }
        }
    }

    private void publishPgNotify(RunRecord record, boolean terminal) {
        if (pgDataSource == null && redisRelay == null) return;
        try {
            String json = mapper.writeValueAsString(new PgEnvelope(
                    instanceId,
                    record.runId(),
                    record.status(),
                    record.currentTable(),
                    record.rowsEmitted().get(),
                    terminal,
                    record.estimatedTargetRows(),
                    record.completedTables(),
                    record.totalTables()
            ));
            if (redisRelay != null) {
                redisRelay.publish(json);
                return;
            }
            try (Connection c = pgDataSource.getConnection();
                 PreparedStatement ps = c.prepareStatement("SELECT pg_notify(?, ?)")) {
                ps.setString(1, PG_CHANNEL);
                ps.setString(2, json);
                ps.execute();
            }
        } catch (Exception e) {
            log.debug("Cross-replica SSE publish skipped for run {}: {}", record.runId(), e.getMessage());
        }
    }

    private void listenLoop() {
        while (running.get() && !Thread.currentThread().isInterrupted()) {
            try (Connection conn = pgDataSource.getConnection()) {
                PGConnection pgConn = conn.unwrap(PGConnection.class);
                try (Statement st = conn.createStatement()) {
                    st.execute("LISTEN " + PG_CHANNEL);
                }
                while (running.get() && !Thread.currentThread().isInterrupted()) {
                    PGNotification[] notes = pgConn.getNotifications(5_000);
                    if (notes == null) continue;
                    for (PGNotification note : notes) {
                        handlePgNotification(note.getParameter());
                    }
                }
            } catch (Exception e) {
                if (!running.get() || Thread.currentThread().isInterrupted()) break;
                log.debug("PostgreSQL SSE listener reconnecting after error: {}", e.getMessage());
                try {
                    Thread.sleep(2_000);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
    }

    private void handlePgNotification(String raw) {
        if (raw == null || raw.isBlank()) return;
        try {
            PgEnvelope env = mapper.readValue(raw, PgEnvelope.class);
            if (env == null || instanceId.equals(env.origin())) return;
            if (!emittersByRun.containsKey(env.runId())) return;
            runStore.findById(env.runId()).ifPresent(rec -> {
                if (!env.terminal()) {
                    rec.setStatus(env.status());
                    rec.setCurrentTable(env.currentTable());
                    rec.rowsEmitted().set(env.rowsEmitted());
                    rec.setEstimatedTargetRows(env.estimatedTargetRows());
                    rec.setCompletedTables(env.completedTables());
                    rec.setTotalTables(env.totalTables());
                }
                deliverLocal(env.runId(), rec.toResponse(), env.terminal() || rec.isTerminal());
            });
        } catch (Exception e) {
            log.debug("Ignoring malformed PostgreSQL SSE notification: {}", e.getMessage());
        }
    }

    private String nextEventId() {
        return instanceId.substring(0, 8) + "-" + eventSeq.getAndIncrement();
    }

    private void removeEmitter(String runId, SseEmitter emitter) {
        CopyOnWriteArrayList<SseEmitter> list = emittersByRun.get(runId);
        if (list != null) {
            list.remove(emitter);
            if (list.isEmpty()) {
                emittersByRun.remove(runId, list);
            }
        }
    }
}
