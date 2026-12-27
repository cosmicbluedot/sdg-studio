package dev.sdg.server.webhooks;

import dev.sdg.core.security.JdbcSecurityValidator;
import dev.sdg.server.SdgProperties;
import dev.sdg.server.webhooks.WebhookModels.DeliveryStatus;
import dev.sdg.server.webhooks.WebhookModels.StoredWebhook;
import dev.sdg.server.webhooks.WebhookModels.WebhookDeliveryRecord;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.json.JsonMapper;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;

/**
 * Package-private collaborator handling outbound HMAC-SHA256 webhook HTTP delivery,
 * virtual-thread dispatch, outbox lease recovery, exponential backoff retries, and SSRF validation.
 */
final class WebhookDeliveryDispatcher {

    private static final Logger log = LoggerFactory.getLogger(WebhookDeliveryDispatcher.class);
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(10);
    private static final int CLAIM_BATCH_SIZE = 50;
    private static final int MAX_ERROR_LENGTH = 512;

    record AttemptResult(boolean success, int statusCode, String error) {}

    private record ClaimedDispatch(WebhookDeliveryRecord delivery, Object token) {}

    private final WebhookStore store;
    private final SdgProperties props;
    private final Clock clock;
    private final long[] retryDelaysMs;
    private final JsonMapper mapper;
    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final Map<String, Object> inFlightDeliveries = new ConcurrentHashMap<>();
    private final Object deliveryStateLock = new Object();
    private final Counter deliveriesDelivered;
    private final Counter deliveriesRetried;
    private final Counter deliveriesDeadLettered;

    WebhookDeliveryDispatcher(
            WebhookStore store,
            SdgProperties props,
            Clock clock,
            long[] retryDelaysMs,
            JsonMapper mapper,
            MeterRegistry meters
    ) {
        this.store = store;
        this.props = props;
        this.clock = clock;
        this.retryDelaysMs = retryDelaysMs;
        this.mapper = mapper;
        if (meters != null) {
            this.deliveriesDelivered = Counter.builder("sdg.webhooks.deliveries")
                    .tag("outcome", "delivered")
                    .description("Total webhook deliveries by outcome")
                    .register(meters);
            this.deliveriesRetried = Counter.builder("sdg.webhooks.deliveries")
                    .tag("outcome", "retried")
                    .description("Total webhook deliveries by outcome")
                    .register(meters);
            this.deliveriesDeadLettered = Counter.builder("sdg.webhooks.deliveries")
                    .tag("outcome", "dead_letter")
                    .description("Total webhook deliveries by outcome")
                    .register(meters);
            Gauge.builder("sdg.webhooks.outbox.depth", this, WebhookDeliveryDispatcher::safeOutboxDepth)
                    .description("Pending or retrying webhook deliveries in the durable outbox")
                    .register(meters);
            Gauge.builder("sdg.webhooks.outbox.dead_letters", this, WebhookDeliveryDispatcher::safeOutboxDeadLetters)
                    .description("Terminal failed (dead-lettered) webhook deliveries in the outbox")
                    .register(meters);
            Gauge.builder("sdg.webhooks.inflight", inFlightDeliveries, Map::size)
                    .description("Webhook deliveries currently in flight on this replica")
                    .register(meters);
        } else {
            this.deliveriesDelivered = null;
            this.deliveriesRetried = null;
            this.deliveriesDeadLettered = null;
        }
    }

    private double safeOutboxDepth() {
        try {
            return store.outboxCounts().pendingOrRetrying();
        } catch (Exception e) {
            return 0.0;
        }
    }

    private double safeOutboxDeadLetters() {
        try {
            return store.outboxCounts().deadLetters();
        } catch (Exception e) {
            return 0.0;
        }
    }

    void enqueueAndDispatch(SdgDomainEvent event) {
        List<StoredWebhook> hooks;
        try {
            hooks = store.listByProject(event.projectName());
        } catch (Exception e) {
            log.debug("Skipping webhook dispatch for {}: {}", event.projectName(), e.getMessage());
            return;
        }
        for (StoredWebhook hook : hooks) {
            if (!hook.enabled() || !hook.events().contains(event.eventType())) continue;
            String deliveryId = "dlv_" + UUID.randomUUID().toString().replace("-", "");
            Instant now = clock.instant();
            Map<String, Object> envelope = buildEnvelope(event.eventType(), event.projectName(), deliveryId,
                    event.payload() != null ? event.payload() : Map.of(), now);
            String payloadJson = mapper.writeValueAsString(envelope);
            WebhookDeliveryRecord record = new WebhookDeliveryRecord(
                    deliveryId,
                    hook.webhookId(),
                    event.projectName(),
                    event.eventType(),
                    payloadJson,
                    DeliveryStatus.PENDING,
                    0,
                    retryDelaysMs.length + 1,
                    now.plusMillis(WebhookService.INITIAL_DISPATCH_LEASE_MS),
                    null,
                    null,
                    now,
                    now
            );
            Object attemptToken = new Object();
            synchronized (deliveryStateLock) {
                inFlightDeliveries.put(deliveryId, attemptToken);
                try {
                    store.enqueueDelivery(record);
                } catch (Exception e) {
                    inFlightDeliveries.remove(deliveryId, attemptToken);
                    log.warn("Could not enqueue webhook delivery {} for project '{}': {}",
                            deliveryId, event.projectName(), e.getMessage());
                    continue;
                }
            }
            try {
                executor.submit(() -> {
                    try {
                        dispatchDelivery(record, hook, attemptToken);
                    } finally {
                        synchronized (deliveryStateLock) {
                            inFlightDeliveries.remove(deliveryId, attemptToken);
                        }
                    }
                });
            } catch (RejectedExecutionException rex) {
                synchronized (deliveryStateLock) {
                    inFlightDeliveries.remove(deliveryId, attemptToken);
                    try {
                        store.updateDelivery(new WebhookDeliveryRecord(
                                record.deliveryId(),
                                record.webhookId(),
                                record.projectName(),
                                record.eventType(),
                                record.payloadJson(),
                                DeliveryStatus.PENDING,
                                record.attempts(),
                                record.maxAttempts(),
                                now,
                                record.lastStatusCode(),
                                record.lastError(),
                                record.createdAt(),
                                clock.instant()
                        ));
                    } catch (Exception updateErr) {
                        log.debug("Could not release initial lease for {}: {}", deliveryId, updateErr.getMessage());
                    }
                }
                log.debug("Webhook executor shutting down; delivery {} durably persisted for recovery", deliveryId);
            }
        }
    }

    int processPendingDeliveries() {
        List<ClaimedDispatch> toDispatch = new ArrayList<>();
        synchronized (deliveryStateLock) {
            List<WebhookDeliveryRecord> due;
            try {
                due = store.claimDueDeliveries(clock.instant(), CLAIM_BATCH_SIZE);
            } catch (Exception e) {
                log.debug("Skipping scheduled webhook retry poll: {}", e.getMessage());
                return 0;
            }
            for (WebhookDeliveryRecord delivery : due) {
                Object token = new Object();
                if (inFlightDeliveries.putIfAbsent(delivery.deliveryId(), token) == null) {
                    toDispatch.add(new ClaimedDispatch(delivery, token));
                }
            }
        }
        if (toDispatch.isEmpty()) {
            return 0;
        }

        List<Future<?>> futures = new ArrayList<>(toDispatch.size());
        int dispatched = 0;
        for (ClaimedDispatch item : toDispatch) {
            dispatched++;
            try {
                futures.add(executor.submit(() -> {
                    try {
                        dispatchDelivery(item.delivery(), null, item.token());
                    } finally {
                        synchronized (deliveryStateLock) {
                            inFlightDeliveries.remove(item.delivery().deliveryId(), item.token());
                        }
                    }
                }));
            } catch (RejectedExecutionException rex) {
                synchronized (deliveryStateLock) {
                    inFlightDeliveries.remove(item.delivery().deliveryId(), item.token());
                }
                dispatched--;
                log.debug("Webhook executor shutting down; leaving delivery {} for recovery",
                        item.delivery().deliveryId());
            }
        }
        for (Future<?> f : futures) {
            try {
                f.get();
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                break;
            } catch (ExecutionException ee) {
                Throwable cause = ee.getCause();
                log.warn("Webhook delivery task failed unexpectedly: {}",
                        cause != null ? cause.getMessage() : ee.getMessage());
            }
        }
        return dispatched;
    }

    private void dispatchDelivery(WebhookDeliveryRecord delivery, StoredWebhook preloadedHook, Object attemptToken) {
        StoredWebhook hook = preloadedHook != null
                ? preloadedHook
                : store.findById(delivery.projectName(), delivery.webhookId()).orElse(null);
        Instant attemptTime = clock.instant();
        if (hook == null || !hook.enabled()) {
            safeUpdateDelivery(new WebhookDeliveryRecord(
                    delivery.deliveryId(),
                    delivery.webhookId(),
                    delivery.projectName(),
                    delivery.eventType(),
                    delivery.payloadJson(),
                    DeliveryStatus.FAILED,
                    delivery.attempts(),
                    delivery.maxAttempts(),
                    attemptTime,
                    delivery.lastStatusCode(),
                    hook == null ? "Webhook deleted before delivery" : "Webhook disabled before delivery",
                    delivery.createdAt(),
                    attemptTime
            ), attemptToken);
            return;
        }

        AttemptResult res = deliverOnce(hook, delivery.eventType(), delivery.deliveryId(), delivery.payloadJson());
        Instant finishedAt = clock.instant();
        int newAttempts = delivery.attempts() + 1;
        Integer statusCode = res.statusCode() > 0 ? res.statusCode() : null;

        if (res.success()) {
            if (deliveriesDelivered != null) deliveriesDelivered.increment();
            safeUpdateDelivery(new WebhookDeliveryRecord(
                    delivery.deliveryId(),
                    delivery.webhookId(),
                    delivery.projectName(),
                    delivery.eventType(),
                    delivery.payloadJson(),
                    DeliveryStatus.DELIVERED,
                    newAttempts,
                    delivery.maxAttempts(),
                    finishedAt,
                    statusCode,
                    null,
                    delivery.createdAt(),
                    finishedAt
            ), attemptToken);
            return;
        }

        String error = truncateError(res.error());
        if (newAttempts < delivery.maxAttempts()) {
            if (deliveriesRetried != null) deliveriesRetried.increment();
            long delayMs = retryDelayForAttempt(newAttempts - 1);
            Instant nextAttempt = finishedAt.plusMillis(delayMs);
            safeUpdateDelivery(new WebhookDeliveryRecord(
                    delivery.deliveryId(),
                    delivery.webhookId(),
                    delivery.projectName(),
                    delivery.eventType(),
                    delivery.payloadJson(),
                    DeliveryStatus.RETRYING,
                    newAttempts,
                    delivery.maxAttempts(),
                    nextAttempt,
                    statusCode,
                    error,
                    delivery.createdAt(),
                    finishedAt
            ), attemptToken);
        } else {
            if (deliveriesDeadLettered != null) deliveriesDeadLettered.increment();
            safeUpdateDelivery(new WebhookDeliveryRecord(
                    delivery.deliveryId(),
                    delivery.webhookId(),
                    delivery.projectName(),
                    delivery.eventType(),
                    delivery.payloadJson(),
                    DeliveryStatus.FAILED,
                    newAttempts,
                    delivery.maxAttempts(),
                    finishedAt,
                    statusCode,
                    error,
                    delivery.createdAt(),
                    finishedAt
            ), attemptToken);
            log.warn("Webhook delivery {} ({}) to project '{}' failed after {} attempts: status={} err={}",
                    delivery.deliveryId(), delivery.eventType(), hook.projectName(), newAttempts, res.statusCode(), error);
        }
    }

    private void safeUpdateDelivery(WebhookDeliveryRecord updated, Object attemptToken) {
        synchronized (deliveryStateLock) {
            try {
                store.updateDelivery(updated);
            } catch (Exception e) {
                log.warn("Could not update webhook delivery {} status {}: {}",
                        updated.deliveryId(), updated.status(), e.getMessage());
            } finally {
                inFlightDeliveries.remove(updated.deliveryId(), attemptToken);
            }
        }
    }

    private long retryDelayForAttempt(int failureIndex) {
        int idx = Math.max(0, Math.min(failureIndex, retryDelaysMs.length - 1));
        return retryDelaysMs[idx];
    }

    AttemptResult deliverOnce(StoredWebhook hook, String eventType, String deliveryId, String payloadJson) {
        try {
            URI uri = validateTargetUrl(hook.targetUrl(), props.isPrivateJdbcHostsAllowed());
            String timestamp = String.valueOf(clock.instant().getEpochSecond());
            String signature = "sha256=" + computeHmacSha256(hook.signingSecret(), timestamp + "." + payloadJson);

            HttpRequest req = HttpRequest.newBuilder(uri)
                    .timeout(REQUEST_TIMEOUT)
                    .header("Content-Type", "application/json")
                    .header("User-Agent", "SDG-Studio-Webhooks/1.0")
                    .header("X-SDG-Event", eventType)
                    .header("X-SDG-Delivery", deliveryId)
                    .header("X-SDG-Timestamp", timestamp)
                    .header("X-SDG-Signature", signature)
                    .POST(HttpRequest.BodyPublishers.ofString(payloadJson, StandardCharsets.UTF_8))
                    .build();

            HttpResponse<Void> resp = httpClient.send(req, HttpResponse.BodyHandlers.discarding());
            int code = resp.statusCode();
            return new AttemptResult(code >= 200 && code < 300, code, code >= 300 ? "HTTP " + code : null);
        } catch (Exception e) {
            return new AttemptResult(false, 0, JdbcSecurityValidator.sanitizeErrorMessage(e.getMessage()));
        }
    }

    static String computeHmacSha256(String secret, String message) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] raw = mac.doFinal(message.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(raw);
        } catch (Exception e) {
            throw new IllegalStateException("HMAC-SHA256 signing failed", e);
        }
    }

    static URI validateTargetUrl(String rawUrl, boolean allowPrivateHosts) {
        if (rawUrl == null || rawUrl.isBlank()) {
            throw new IllegalArgumentException("targetUrl is required");
        }
        String trimmed = rawUrl.trim();
        if (trimmed.length() > 1024) {
            throw new IllegalArgumentException("targetUrl must be at most 1024 characters");
        }
        URI uri;
        try {
            uri = URI.create(trimmed);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("targetUrl is not a valid URL");
        }
        String scheme = uri.getScheme() != null ? uri.getScheme().toLowerCase(Locale.ROOT) : "";
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            throw new IllegalArgumentException("targetUrl must use http or https scheme");
        }
        if (uri.getUserInfo() != null) {
            throw new IllegalArgumentException("targetUrl must not embed credentials");
        }
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            throw new IllegalArgumentException("targetUrl must include a hostname");
        }
        JdbcSecurityValidator.validateHost(host, allowPrivateHosts);
        return uri;
    }

    static Map<String, Object> buildEnvelope(
            String eventType,
            String projectName,
            String deliveryId,
            Map<String, Object> data,
            Instant timestamp
    ) {
        Map<String, Object> env = new LinkedHashMap<>();
        env.put("id", deliveryId);
        env.put("event", eventType);
        env.put("project", projectName);
        env.put("timestamp", timestamp.toString());
        env.put("data", data);
        return env;
    }

    static String truncateError(String error) {
        if (error == null) return null;
        return error.length() <= MAX_ERROR_LENGTH ? error : error.substring(0, MAX_ERROR_LENGTH);
    }

    void shutdown() {
        executor.shutdownNow();
    }
}
