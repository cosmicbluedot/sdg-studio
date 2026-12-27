package dev.sdg.server.webhooks;

import dev.sdg.server.SdgProperties;
import dev.sdg.server.WorkspaceService;
import dev.sdg.server.security.AuthorizationService;
import dev.sdg.server.security.Permission;
import dev.sdg.server.security.SdgPrincipal;
import dev.sdg.server.storage.AuditStore;
import dev.sdg.server.webhooks.WebhookDeliveryDispatcher.AttemptResult;
import dev.sdg.server.webhooks.WebhookModels.DeliveryStatus;
import dev.sdg.server.webhooks.WebhookModels.StoredWebhook;
import dev.sdg.server.webhooks.WebhookModels.WebhookDeliveryRecord;
import dev.sdg.server.webhooks.WebhookModels.WebhookDeliveryView;
import dev.sdg.server.webhooks.WebhookModels.WebhookTestResult;
import dev.sdg.server.webhooks.WebhookModels.WebhookView;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.UUID;

/**
 * Manages outbound HMAC-SHA256 signed webhook registrations and test deliveries while delegating
 * outbox dispatch, backoff retries, and SSRF-validated HTTP delivery to {@link WebhookDeliveryDispatcher}.
 */
@Service
public class WebhookService {

    private static final Logger log = LoggerFactory.getLogger(WebhookService.class);
    static final long[] RETRY_DELAYS_MS = {1_000L, 4_000L, 16_000L};
    private static final int MAX_WEBHOOKS_PER_PROJECT = 25;
    /** Matches store CAS claim lease so a sibling replica cannot double-deliver an in-flight initial dispatch. */
    static final long INITIAL_DISPATCH_LEASE_MS = 30_000L;

    private final WebhookStore store;
    private final AuthorizationService authz;
    private final AuditStore auditStore;
    private final SdgProperties props;
    private final Clock clock;
    private final SecureRandom secureRandom = new SecureRandom();
    private final JsonMapper mapper = JsonMapper.builder().build();
    private final WebhookDeliveryDispatcher dispatcher;

    @Autowired
    public WebhookService(
            WebhookStore store,
            AuthorizationService authz,
            AuditStore auditStore,
            SdgProperties props,
            ObjectProvider<MeterRegistry> metersProvider
    ) {
        this(store, authz, auditStore, props, Clock.systemUTC(), RETRY_DELAYS_MS,
                metersProvider != null ? metersProvider.getIfAvailable() : null);
    }

    public WebhookService(
            WebhookStore store,
            AuthorizationService authz,
            AuditStore auditStore,
            SdgProperties props
    ) {
        this(store, authz, auditStore, props, Clock.systemUTC(), RETRY_DELAYS_MS, null);
    }

    WebhookService(
            WebhookStore store,
            AuthorizationService authz,
            AuditStore auditStore,
            SdgProperties props,
            Clock clock,
            long[] retryDelaysMs
    ) {
        this(store, authz, auditStore, props, clock, retryDelaysMs, null);
    }

    WebhookService(
            WebhookStore store,
            AuthorizationService authz,
            AuditStore auditStore,
            SdgProperties props,
            Clock clock,
            long[] retryDelaysMs,
            MeterRegistry meters
    ) {
        this.store = store;
        this.authz = authz;
        this.auditStore = auditStore;
        this.props = props;
        this.clock = clock != null ? clock : Clock.systemUTC();
        long[] effectiveDelays = (retryDelaysMs != null && retryDelaysMs.length > 0)
                ? retryDelaysMs.clone()
                : RETRY_DELAYS_MS;
        this.dispatcher = new WebhookDeliveryDispatcher(
                store, props, this.clock, effectiveDelays, mapper, meters);
    }

    public List<WebhookView> list(String projectName) {
        String safe = WorkspaceService.sanitizeWorkspaceName(projectName);
        authz.requirePermission(safe, Permission.PROJECT_READ);
        return store.listByProject(safe).stream().map(StoredWebhook::toMaskedView).toList();
    }

    public List<WebhookDeliveryView> listDeliveries(String projectName, String webhookId, int limit) {
        String safe = WorkspaceService.sanitizeWorkspaceName(projectName);
        authz.requirePermission(safe, Permission.PROJECT_READ);
        int safeLimit = limit <= 0 ? 50 : Math.min(limit, 200);
        String hookFilter = (webhookId != null && !webhookId.isBlank()) ? webhookId.trim() : null;
        return store.listDeliveries(safe, hookFilter, safeLimit).stream()
                .map(WebhookDeliveryRecord::toView)
                .toList();
    }

    public WebhookView create(String projectName, String targetUrl, List<String> events, String optionalSecret, Boolean enabled) {
        String safe = WorkspaceService.sanitizeWorkspaceName(projectName);
        authz.requirePermission(safe, Permission.PROJECT_EDIT);
        SdgPrincipal caller = authz.currentPrincipal();

        URI uri = WebhookDeliveryDispatcher.validateTargetUrl(targetUrl, props.isPrivateJdbcHostsAllowed());
        List<String> normalizedEvents = normalizeEvents(events);
        if (store.listByProject(safe).size() >= MAX_WEBHOOKS_PER_PROJECT) {
            throw new IllegalArgumentException("Maximum of " + MAX_WEBHOOKS_PER_PROJECT + " webhooks per project reached.");
        }

        String secret = (optionalSecret != null && !optionalSecret.isBlank())
                ? optionalSecret.trim()
                : generateSigningSecret();
        if (secret.length() < 16 || secret.length() > 128) {
            throw new IllegalArgumentException("Signing secret must be between 16 and 128 characters.");
        }

        Instant now = clock.instant();
        StoredWebhook webhook = new StoredWebhook(
                UUID.randomUUID().toString(),
                safe,
                uri.toString(),
                secret,
                normalizedEvents,
                enabled == null || enabled,
                caller.actorLabel(),
                now,
                now
        );
        store.save(webhook);
        auditStore.record(caller.userId(), caller.email(), "WEBHOOK_CREATE", safe, null,
                Map.of("webhookId", webhook.webhookId(), "host", uri.getHost(), "events", normalizedEvents));
        return webhook.toRevealedView();
    }

    public void delete(String projectName, String webhookId) {
        String safe = WorkspaceService.sanitizeWorkspaceName(projectName);
        authz.requirePermission(safe, Permission.PROJECT_EDIT);
        SdgPrincipal caller = authz.currentPrincipal();
        if (!store.delete(safe, webhookId)) {
            throw new NoSuchElementException("Webhook not found: " + webhookId);
        }
        auditStore.record(caller.userId(), caller.email(), "WEBHOOK_DELETE", safe, null,
                Map.of("webhookId", webhookId));
    }

    public void deleteForProject(String projectName) {
        if (projectName == null || projectName.isBlank()) return;
        store.deleteByProject(WorkspaceService.sanitizeWorkspaceName(projectName));
    }

    public WebhookTestResult sendTest(String projectName, String webhookId) {
        String safe = WorkspaceService.sanitizeWorkspaceName(projectName);
        authz.requirePermission(safe, Permission.PROJECT_EDIT);
        StoredWebhook webhook = store.findById(safe, webhookId)
                .orElseThrow(() -> new NoSuchElementException("Webhook not found: " + webhookId));
        String deliveryId = "dlv_" + UUID.randomUUID().toString().replace("-", "");
        Instant startedAt = clock.instant();
        Map<String, Object> body = WebhookDeliveryDispatcher.buildEnvelope(
                WebhookModels.EVENT_TEST_PING, safe, deliveryId,
                Map.of("message", "Test delivery from SDG Studio", "webhookId", webhookId), startedAt);
        String payloadJson = mapper.writeValueAsString(body);
        long start = System.nanoTime();
        AttemptResult result = dispatcher.deliverOnce(webhook, WebhookModels.EVENT_TEST_PING, deliveryId, payloadJson);
        long ms = Math.max(1L, (System.nanoTime() - start) / 1_000_000L);
        Instant finishedAt = clock.instant();
        try {
            store.enqueueDelivery(new WebhookDeliveryRecord(
                    deliveryId,
                    webhookId,
                    safe,
                    WebhookModels.EVENT_TEST_PING,
                    payloadJson,
                    result.success() ? DeliveryStatus.DELIVERED : DeliveryStatus.FAILED,
                    1,
                    1,
                    finishedAt,
                    result.statusCode() > 0 ? result.statusCode() : null,
                    WebhookDeliveryDispatcher.truncateError(result.error()),
                    startedAt,
                    finishedAt
            ));
        } catch (Exception e) {
            log.debug("Could not persist test webhook delivery {}: {}", deliveryId, e.getMessage());
        }
        return new WebhookTestResult(webhookId, deliveryId, result.success(), result.statusCode(), ms, result.error());
    }

    @EventListener
    public void onDomainEvent(SdgDomainEvent event) {
        if (event == null || event.projectName() == null || event.eventType() == null) return;
        dispatcher.enqueueAndDispatch(event);
    }

    /**
     * Claims due {@code PENDING} / {@code RETRYING} webhook deliveries from persistent storage and
     * dispatches them so retries survive pod restarts without holding virtual threads asleep.
     *
     * @return number of due deliveries dispatched during this poll cycle
     */
    @Scheduled(fixedDelayString = "${sdg.webhooks.retry-poll-ms:5000}")
    public int processPendingDeliveries() {
        return dispatcher.processPendingDeliveries();
    }

    public static String computeHmacSha256(String secret, String message) {
        return WebhookDeliveryDispatcher.computeHmacSha256(secret, message);
    }

    private static List<String> normalizeEvents(List<String> events) {
        if (events == null || events.isEmpty()) {
            throw new IllegalArgumentException("At least one webhook event is required");
        }
        List<String> clean = events.stream()
                .filter(e -> e != null && !e.isBlank())
                .map(e -> e.trim().toLowerCase(Locale.ROOT))
                .distinct()
                .toList();
        if (clean.isEmpty()) {
            throw new IllegalArgumentException("At least one webhook event is required");
        }
        for (String ev : clean) {
            if (!WebhookModels.SUPPORTED_EVENTS.contains(ev)) {
                throw new IllegalArgumentException("Unsupported webhook event '" + ev + "'. Supported: "
                        + String.join(", ", WebhookModels.SUPPORTED_EVENTS));
            }
        }
        return clean;
    }

    private String generateSigningSecret() {
        byte[] bytes = new byte[24];
        secureRandom.nextBytes(bytes);
        return "whsec_" + HexFormat.of().formatHex(bytes);
    }

    @PreDestroy
    public void shutdown() {
        dispatcher.shutdown();
    }
}
