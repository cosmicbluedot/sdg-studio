package dev.sdg.server.webhooks;

import dev.sdg.server.webhooks.WebhookModels.StoredWebhook;
import dev.sdg.server.webhooks.WebhookModels.WebhookDeliveryRecord;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

public interface WebhookStore {

    List<StoredWebhook> listByProject(String projectName);

    Optional<StoredWebhook> findById(String projectName, String webhookId);

    void save(StoredWebhook webhook);

    boolean delete(String projectName, String webhookId);

    void deleteByProject(String projectName);

    void enqueueDelivery(WebhookDeliveryRecord delivery);

    List<WebhookDeliveryRecord> claimDueDeliveries(Instant now, int limit);

    void updateDelivery(WebhookDeliveryRecord delivery);

    List<WebhookDeliveryRecord> listDeliveries(String projectName, String webhookId, int limit);
}
