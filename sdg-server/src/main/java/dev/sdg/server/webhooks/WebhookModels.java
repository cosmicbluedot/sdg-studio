package dev.sdg.server.webhooks;

import java.time.Instant;
import java.util.List;
import java.util.Set;

/**
 * Domain records and response views for outbound HMAC-SHA256 signed webhooks
 * and their durable delivery outbox log.
 */
public final class WebhookModels {

    private WebhookModels() {}

    public static final String EVENT_RUN_COMPLETED = "run.completed";
    public static final String EVENT_RUN_FAILED = "run.failed";
    public static final String EVENT_SCHEMA_DRIFT = "schema.drift_detected";
    public static final String EVENT_LEASE_EXPIRED_ROLLBACK = "lease.expired_pending_rollback";
    public static final String EVENT_TEST_PING = "webhook.test";

    public static final Set<String> SUPPORTED_EVENTS = Set.of(
            EVENT_RUN_COMPLETED,
            EVENT_RUN_FAILED,
            EVENT_SCHEMA_DRIFT,
            EVENT_LEASE_EXPIRED_ROLLBACK
    );

    public enum DeliveryStatus {
        PENDING,
        RETRYING,
        DELIVERED,
        FAILED
    }

    public record StoredWebhook(
            String webhookId,
            String projectName,
            String targetUrl,
            String signingSecret,
            List<String> events,
            boolean enabled,
            String createdBy,
            Instant createdAt,
            Instant updatedAt
    ) {
        public WebhookView toMaskedView() {
            return new WebhookView(
                    webhookId, projectName, targetUrl, maskSecret(signingSecret),
                    events, enabled, createdBy, createdAt, updatedAt
            );
        }

        public WebhookView toRevealedView() {
            return new WebhookView(
                    webhookId, projectName, targetUrl, signingSecret,
                    events, enabled, createdBy, createdAt, updatedAt
            );
        }

        private static String maskSecret(String secret) {
            if (secret == null || secret.isBlank()) return "";
            if (secret.length() <= 10) return "****";
            return secret.substring(0, 6) + "••••" + secret.substring(secret.length() - 4);
        }
    }

    public record WebhookView(
            String webhookId,
            String projectName,
            String targetUrl,
            String signingSecret,
            List<String> events,
            boolean enabled,
            String createdBy,
            Instant createdAt,
            Instant updatedAt
    ) {}

    public record WebhookTestResult(
            String webhookId,
            String deliveryId,
            boolean delivered,
            int statusCode,
            long durationMs,
            String error
    ) {}

    public record WebhookDeliveryRecord(
            String deliveryId,
            String webhookId,
            String projectName,
            String eventType,
            String payloadJson,
            DeliveryStatus status,
            int attempts,
            int maxAttempts,
            Instant nextAttemptAt,
            Integer lastStatusCode,
            String lastError,
            Instant createdAt,
            Instant updatedAt
    ) {
        public WebhookDeliveryView toView() {
            return new WebhookDeliveryView(
                    deliveryId,
                    webhookId,
                    projectName,
                    eventType,
                    status,
                    attempts,
                    maxAttempts,
                    nextAttemptAt,
                    lastStatusCode,
                    lastError,
                    createdAt,
                    updatedAt
            );
        }
    }

    public record WebhookDeliveryView(
            String deliveryId,
            String webhookId,
            String projectName,
            String eventType,
            DeliveryStatus status,
            int attempts,
            int maxAttempts,
            Instant nextAttemptAt,
            Integer lastStatusCode,
            String lastError,
            Instant createdAt,
            Instant updatedAt
    ) {}
}
