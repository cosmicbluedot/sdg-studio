package dev.sdg.server.webhooks;

import dev.sdg.core.security.SecretCipher;
import dev.sdg.server.webhooks.WebhookModels.DeliveryStatus;
import dev.sdg.server.webhooks.WebhookModels.StoredWebhook;
import dev.sdg.server.webhooks.WebhookModels.WebhookDeliveryRecord;
import org.springframework.jdbc.core.ResultSetExtractor;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * JDBC implementation of {@link WebhookStore} backed by {@code sdg_webhooks} and the
 * durable delivery outbox table {@code sdg_webhook_deliveries}.
 */
public class JdbcWebhookStore implements WebhookStore {

    private static final TypeReference<List<String>> LIST_STRING = new TypeReference<>() {};
    private static final long CLAIM_LEASE_MS = 30_000L;

    private final JdbcClient jdbc;
    private final SecretCipher secretCipher;
    private final JsonMapper mapper = JsonMapper.builder().build();

    public JdbcWebhookStore(JdbcClient jdbc) {
        this(jdbc, SecretCipher.noop());
    }

    public JdbcWebhookStore(JdbcClient jdbc, SecretCipher secretCipher) {
        this.jdbc = jdbc;
        this.secretCipher = secretCipher != null ? secretCipher : SecretCipher.noop();
    }

    @Override
    public List<StoredWebhook> listByProject(String projectName) {
        return jdbc.sql("""
                SELECT webhook_id, project_name, target_url, signing_secret, events_json, enabled, created_by, created_at, updated_at
                FROM sdg_webhooks
                WHERE project_name = :project
                ORDER BY created_at DESC
                """)
                .param("project", projectName)
                .query(this::mapRow)
                .list();
    }

    @Override
    public Optional<StoredWebhook> findById(String projectName, String webhookId) {
        return jdbc.sql("""
                SELECT webhook_id, project_name, target_url, signing_secret, events_json, enabled, created_by, created_at, updated_at
                FROM sdg_webhooks
                WHERE project_name = :project AND webhook_id = :id
                """)
                .param("project", projectName)
                .param("id", webhookId)
                .query(this::mapRow)
                .optional();
    }

    @Override
    public void save(StoredWebhook w) {
        String eventsJson = mapper.writeValueAsString(w.events());
        String storedSecret = secretCipher.encrypt(w.signingSecret(), aad(w.projectName(), w.webhookId()));
        int updated = jdbc.sql("""
                UPDATE sdg_webhooks
                SET target_url = :url, signing_secret = :secret, events_json = :events,
                    enabled = :enabled, updated_at = :updatedAt
                WHERE project_name = :project AND webhook_id = :id
                """)
                .param("url", w.targetUrl())
                .param("secret", storedSecret)
                .param("events", eventsJson)
                .param("enabled", w.enabled())
                .param("updatedAt", w.updatedAt().toEpochMilli())
                .param("project", w.projectName())
                .param("id", w.webhookId())
                .update();
        if (updated == 0) {
            jdbc.sql("""
                    INSERT INTO sdg_webhooks
                      (webhook_id, project_name, target_url, signing_secret, events_json, enabled, created_by, created_at, updated_at)
                    VALUES
                      (:id, :project, :url, :secret, :events, :enabled, :createdBy, :createdAt, :updatedAt)
                    """)
                    .param("id", w.webhookId())
                    .param("project", w.projectName())
                    .param("url", w.targetUrl())
                    .param("secret", storedSecret)
                    .param("events", eventsJson)
                    .param("enabled", w.enabled())
                    .param("createdBy", w.createdBy())
                    .param("createdAt", w.createdAt().toEpochMilli())
                    .param("updatedAt", w.updatedAt().toEpochMilli())
                    .update();
        }
    }

    @Override
    public boolean delete(String projectName, String webhookId) {
        return jdbc.sql("DELETE FROM sdg_webhooks WHERE project_name = :project AND webhook_id = :id")
                .param("project", projectName)
                .param("id", webhookId)
                .update() > 0;
    }

    @Override
    public void deleteByProject(String projectName) {
        jdbc.sql("DELETE FROM sdg_webhooks WHERE project_name = :project")
                .param("project", projectName)
                .update();
    }

    @Override
    public void enqueueDelivery(WebhookDeliveryRecord d) {
        jdbc.sql("""
                INSERT INTO sdg_webhook_deliveries
                  (delivery_id, webhook_id, project_name, event_type, payload_json, status,
                   attempts, max_attempts, next_attempt_at, last_status_code, last_error,
                   created_at, updated_at)
                VALUES
                  (:deliveryId, :webhookId, :project, :eventType, :payloadJson, :status,
                   :attempts, :maxAttempts, :nextAttemptAt, :lastStatusCode, :lastError,
                   :createdAt, :updatedAt)
                """)
                .param("deliveryId", d.deliveryId())
                .param("webhookId", d.webhookId())
                .param("project", d.projectName())
                .param("eventType", d.eventType())
                .param("payloadJson", d.payloadJson())
                .param("status", d.status().name())
                .param("attempts", d.attempts())
                .param("maxAttempts", d.maxAttempts())
                .param("nextAttemptAt", d.nextAttemptAt().toEpochMilli())
                .param("lastStatusCode", d.lastStatusCode(), Types.INTEGER)
                .param("lastError", truncate(d.lastError(), 512), Types.VARCHAR)
                .param("createdAt", d.createdAt().toEpochMilli())
                .param("updatedAt", d.updatedAt().toEpochMilli())
                .update();
    }

    @Override
    public List<WebhookDeliveryRecord> claimDueDeliveries(Instant now, int limit) {
        int cap = Math.max(1, Math.min(limit, 200));
        long nowMs = now.toEpochMilli();
        long leaseUntilMs = nowMs + CLAIM_LEASE_MS;
        int candidateCap = Math.min(cap * 2, 400);

        List<WebhookDeliveryRecord> candidates = jdbc.sql("""
                SELECT delivery_id, webhook_id, project_name, event_type, payload_json, status,
                       attempts, max_attempts, next_attempt_at, last_status_code, last_error,
                       created_at, updated_at
                FROM sdg_webhook_deliveries
                WHERE status IN ('PENDING', 'RETRYING') AND next_attempt_at <= :now
                ORDER BY next_attempt_at ASC, created_at ASC
                """)
                .param("now", nowMs)
                .query(deliveryListExtractor(candidateCap));

        List<WebhookDeliveryRecord> claimed = new ArrayList<>(Math.min(cap, candidates.size()));
        Instant leaseUntil = Instant.ofEpochMilli(leaseUntilMs);
        for (WebhookDeliveryRecord candidate : candidates) {
            if (claimed.size() >= cap) break;
            int updated = jdbc.sql("""
                    UPDATE sdg_webhook_deliveries
                    SET next_attempt_at = :leaseUntil, updated_at = :now
                    WHERE delivery_id = :id
                      AND status IN ('PENDING', 'RETRYING')
                      AND next_attempt_at <= :now
                    """)
                    .param("leaseUntil", leaseUntilMs)
                    .param("now", nowMs)
                    .param("id", candidate.deliveryId())
                    .update();
            if (updated == 1) {
                claimed.add(new WebhookDeliveryRecord(
                        candidate.deliveryId(),
                        candidate.webhookId(),
                        candidate.projectName(),
                        candidate.eventType(),
                        candidate.payloadJson(),
                        candidate.status(),
                        candidate.attempts(),
                        candidate.maxAttempts(),
                        leaseUntil,
                        candidate.lastStatusCode(),
                        candidate.lastError(),
                        candidate.createdAt(),
                        now
                ));
            }
        }
        return List.copyOf(claimed);
    }

    @Override
    public void updateDelivery(WebhookDeliveryRecord d) {
        jdbc.sql("""
                UPDATE sdg_webhook_deliveries
                SET status = :status,
                    attempts = :attempts,
                    max_attempts = :maxAttempts,
                    next_attempt_at = :nextAttemptAt,
                    last_status_code = :lastStatusCode,
                    last_error = :lastError,
                    updated_at = :updatedAt
                WHERE delivery_id = :deliveryId
                """)
                .param("status", d.status().name())
                .param("attempts", d.attempts())
                .param("maxAttempts", d.maxAttempts())
                .param("nextAttemptAt", d.nextAttemptAt().toEpochMilli())
                .param("lastStatusCode", d.lastStatusCode(), Types.INTEGER)
                .param("lastError", truncate(d.lastError(), 512), Types.VARCHAR)
                .param("updatedAt", d.updatedAt().toEpochMilli())
                .param("deliveryId", d.deliveryId())
                .update();
    }

    @Override
    public List<WebhookDeliveryRecord> listDeliveries(String projectName, String webhookId, int limit) {
        int cap = limit <= 0 ? 50 : Math.min(limit, 200);
        if (webhookId != null && !webhookId.isBlank()) {
            return jdbc.sql("""
                    SELECT delivery_id, webhook_id, project_name, event_type, payload_json, status,
                           attempts, max_attempts, next_attempt_at, last_status_code, last_error,
                           created_at, updated_at
                    FROM sdg_webhook_deliveries
                    WHERE project_name = :project AND webhook_id = :webhookId
                    ORDER BY created_at DESC, delivery_id DESC
                    """)
                    .param("project", projectName)
                    .param("webhookId", webhookId)
                    .query(deliveryListExtractor(cap));
        }
        return jdbc.sql("""
                SELECT delivery_id, webhook_id, project_name, event_type, payload_json, status,
                       attempts, max_attempts, next_attempt_at, last_status_code, last_error,
                       created_at, updated_at
                FROM sdg_webhook_deliveries
                WHERE project_name = :project
                ORDER BY created_at DESC, delivery_id DESC
                """)
                .param("project", projectName)
                .query(deliveryListExtractor(cap));
    }

    @Override
    public OutboxCounts outboxCounts() {
        long pending = jdbc.sql("""
                SELECT COUNT(*) FROM sdg_webhook_deliveries
                WHERE status IN ('PENDING', 'RETRYING')
                """).query(Long.class).single();
        long dead = jdbc.sql("""
                SELECT COUNT(*) FROM sdg_webhook_deliveries
                WHERE status = 'FAILED'
                """).query(Long.class).single();
        return new OutboxCounts(pending, dead);
    }

    private ResultSetExtractor<List<WebhookDeliveryRecord>> deliveryListExtractor(int cap) {
        return rs -> {
            List<WebhookDeliveryRecord> out = new ArrayList<>(Math.min(cap, 32));
            while (out.size() < cap && rs.next()) {
                out.add(mapDeliveryRow(rs));
            }
            return List.copyOf(out);
        };
    }

    private StoredWebhook mapRow(ResultSet rs, int rowNum) throws SQLException {
        String rawEvents = rs.getString("events_json");
        List<String> events = rawEvents != null && !rawEvents.isBlank()
                ? mapper.readValue(rawEvents, LIST_STRING)
                : List.of();
        String webhookId = rs.getString("webhook_id");
        String projectName = rs.getString("project_name");
        String signingSecret = secretCipher.decrypt(rs.getString("signing_secret"), aad(projectName, webhookId));
        return new StoredWebhook(
                webhookId,
                projectName,
                rs.getString("target_url"),
                signingSecret,
                List.copyOf(events),
                rs.getBoolean("enabled"),
                rs.getString("created_by"),
                Instant.ofEpochMilli(rs.getLong("created_at")),
                Instant.ofEpochMilli(rs.getLong("updated_at"))
        );
    }

    private WebhookDeliveryRecord mapDeliveryRow(ResultSet rs) throws SQLException {
        Object rawStatusCode = rs.getObject("last_status_code");
        Integer lastStatusCode = rawStatusCode instanceof Number n ? n.intValue() : null;
        return new WebhookDeliveryRecord(
                rs.getString("delivery_id"),
                rs.getString("webhook_id"),
                rs.getString("project_name"),
                rs.getString("event_type"),
                rs.getString("payload_json"),
                DeliveryStatus.valueOf(rs.getString("status")),
                rs.getInt("attempts"),
                rs.getInt("max_attempts"),
                Instant.ofEpochMilli(rs.getLong("next_attempt_at")),
                lastStatusCode,
                rs.getString("last_error"),
                Instant.ofEpochMilli(rs.getLong("created_at")),
                Instant.ofEpochMilli(rs.getLong("updated_at"))
        );
    }

    private static String truncate(String s, int max) {
        if (s == null) return null;
        return s.length() <= max ? s : s.substring(0, max);
    }

    private static String aad(String projectName, String webhookId) {
        return "sdg_webhooks:" + projectName + ":" + webhookId;
    }
}
