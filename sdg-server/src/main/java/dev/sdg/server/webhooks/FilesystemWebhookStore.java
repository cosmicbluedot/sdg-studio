package dev.sdg.server.webhooks;

import dev.sdg.core.security.SecretCipher;
import dev.sdg.server.storage.FilesystemArtifactStore;
import dev.sdg.server.webhooks.WebhookModels.StoredWebhook;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Local-filesystem implementation of {@link WebhookStore} persisted under
 * {@code <runsDir>/_webhooks/webhooks.json}.
 */
public class FilesystemWebhookStore implements WebhookStore {

    private static final Logger log = LoggerFactory.getLogger(FilesystemWebhookStore.class);
    private static final TypeReference<List<StoredWebhook>> LIST_TYPE = new TypeReference<>() {};

    private final Path file;
    private final SecretCipher secretCipher;
    private final ReentrantLock lock = new ReentrantLock();
    private final Map<String, StoredWebhook> byId = new LinkedHashMap<>();
    private final JsonMapper mapper = JsonMapper.builder()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
            .build();

    public FilesystemWebhookStore(FilesystemArtifactStore artifactStore) {
        this(artifactStore, SecretCipher.noop());
    }

    public FilesystemWebhookStore(FilesystemArtifactStore artifactStore, SecretCipher secretCipher) {
        this.file = artifactStore.runsRoot().resolve("_webhooks").resolve("webhooks.json");
        this.secretCipher = secretCipher != null ? secretCipher : SecretCipher.noop();
        load();
    }

    @Override
    public List<StoredWebhook> listByProject(String projectName) {
        lock.lock();
        try {
            return byId.values().stream()
                    .filter(w -> projectName.equals(w.projectName()))
                    .sorted(Comparator.comparing(StoredWebhook::createdAt).reversed())
                    .toList();
        } finally {
            lock.unlock();
        }
    }

    @Override
    public Optional<StoredWebhook> findById(String projectName, String webhookId) {
        lock.lock();
        try {
            StoredWebhook w = byId.get(webhookId);
            return (w != null && projectName.equals(w.projectName())) ? Optional.of(w) : Optional.empty();
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void save(StoredWebhook webhook) {
        lock.lock();
        try {
            byId.put(webhook.webhookId(), webhook);
            persist();
        } finally {
            lock.unlock();
        }
    }

    @Override
    public boolean delete(String projectName, String webhookId) {
        lock.lock();
        try {
            StoredWebhook existing = byId.get(webhookId);
            if (existing == null || !projectName.equals(existing.projectName())) return false;
            byId.remove(webhookId);
            persist();
            return true;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void deleteByProject(String projectName) {
        lock.lock();
        try {
            boolean removed = byId.values().removeIf(w -> projectName.equals(w.projectName()));
            if (removed) persist();
        } finally {
            lock.unlock();
        }
    }

    private void load() {
        if (!Files.exists(file)) return;
        try {
            String raw = Files.readString(file, StandardCharsets.UTF_8);
            for (StoredWebhook w : mapper.readValue(raw, LIST_TYPE)) {
                String plainSecret = secretCipher.decrypt(w.signingSecret(), aad(w.projectName(), w.webhookId()));
                byId.put(w.webhookId(), new StoredWebhook(
                        w.webhookId(), w.projectName(), w.targetUrl(), plainSecret,
                        w.events(), w.enabled(), w.createdBy(), w.createdAt(), w.updatedAt()));
            }
        } catch (Exception e) {
            log.warn("Could not read webhooks file {}: {}", file, e.getMessage());
        }
    }

    private void persist() {
        try {
            Files.createDirectories(file.getParent());
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            List<StoredWebhook> toWrite = byId.values().stream()
                    .map(w -> new StoredWebhook(
                            w.webhookId(), w.projectName(), w.targetUrl(),
                            secretCipher.encrypt(w.signingSecret(), aad(w.projectName(), w.webhookId())),
                            w.events(), w.enabled(), w.createdBy(), w.createdAt(), w.updatedAt()))
                    .toList();
            Files.writeString(tmp, mapper.writerWithDefaultPrettyPrinter()
                    .writeValueAsString(new ArrayList<>(toWrite)), StandardCharsets.UTF_8);
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (Exception e) {
            log.warn("Could not persist webhooks file {}: {}", file, e.getMessage());
        }
    }

    private static String aad(String projectName, String webhookId) {
        return "sdg_webhooks:" + projectName + ":" + webhookId;
    }
}
