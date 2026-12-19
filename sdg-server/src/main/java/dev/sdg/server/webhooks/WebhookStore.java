package dev.sdg.server.webhooks;

import dev.sdg.server.webhooks.WebhookModels.StoredWebhook;

import java.util.List;
import java.util.Optional;

public interface WebhookStore {

    List<StoredWebhook> listByProject(String projectName);

    Optional<StoredWebhook> findById(String projectName, String webhookId);

    void save(StoredWebhook webhook);

    boolean delete(String projectName, String webhookId);

    void deleteByProject(String projectName);
}
