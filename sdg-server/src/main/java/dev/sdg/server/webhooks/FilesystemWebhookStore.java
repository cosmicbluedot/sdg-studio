package dev.sdg.server.webhooks;

import dev.sdg.core.security.SecretCipher;
import dev.sdg.server.storage.FilesystemArtifactStore;
import dev.sdg.server.webhooks.WebhookModels.DeliveryStatus;
import dev.sdg.server.webhooks.WebhookModels.StoredWebhook;
import dev.sdg.server.webhooks.WebhookModels.WebhookDeliveryRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Stream;

/**
 * Local-filesystem implementation of {@link WebhookStore} persisted under
 * {@code <runsDir>/_webhooks/webhooks.json} and per-project delivery outbox logs under
 * {@code <runsDir>/_webhooks/deliveries/<project>.json}.
 */
public class FilesystemWebhookStore implements WebhookStore {

    private static final Logger log = LoggerFactory.getLogger(FilesystemWebhookStore.class);
    private static final TypeReference<List<StoredWebhook>> LIST_TYPE = new TypeReference<>() {};
    private static final TypeReference<List<WebhookDeliveryRecord>> DELIVERY_LIST_TYPE = new TypeReference<>() {};
    private static final long CLAIM_LEASE_MS = 30_000L;
    private static final int MAX_TERMINAL_DELIVERIES_PER_PROJECT = 500;

    private final Path file;
    private final Path deliveriesDir;
    private final SecretCipher secretCipher;
    private final ReentrantLock lock = new ReentrantLock();
    private final Map<String, StoredWebhook> byId = new LinkedHashMap<>();
    private final Map<String, WebhookDeliveryRecord> deliveriesById = new LinkedHashMap<>();
    private final JsonMapper mapper = JsonMapper.builder()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
            .build();

    public FilesystemWebhookStore(FilesystemArtifactStore artifactStore) {
        this(artifactStore, SecretCipher.noop());
    }

    public FilesystemWebhookStore(FilesystemArtifactStore artifactStore, SecretCipher secretCipher) {
        Path root = artifactStore.runsRoot().resolve("_webhooks");
        this.file = root.resolve("webhooks.json");
        this.deliveriesDir = root.resolve("deliveries");
        this.secretCipher = secretCipher != null ? secretCipher : SecretCipher.noop();
        load();
        loadDeliveries();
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
            boolean removedDeliveries = deliveriesById.values().removeIf(
                    d -> projectName.equals(d.projectName()) && webhookId.equals(d.webhookId()));
            if (removedDeliveries) {
                persistDeliveriesForProject(projectName);
            }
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
            boolean removedDeliveries = deliveriesById.values().removeIf(d -> projectName.equals(d.projectName()));
            if (removedDeliveries) {
                try {
                    Files.deleteIfExists(projectDeliveriesFile(projectName));
                } catch (IOException e) {
                    log.warn("Could not delete webhook deliveries file for {}: {}", projectName, e.getMessage());
                }
            }
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void enqueueDelivery(WebhookDeliveryRecord delivery) {
        lock.lock();
        try {
            deliveriesById.put(delivery.deliveryId(), delivery);
            pruneProjectDeliveries(delivery.projectName());
            persistDeliveriesForProject(delivery.projectName());
        } finally {
            lock.unlock();
        }
    }

    @Override
    public List<WebhookDeliveryRecord> claimDueDeliveries(Instant now, int limit) {
        lock.lock();
        try {
            int cap = Math.max(1, Math.min(limit, 200));
            List<WebhookDeliveryRecord> due = deliveriesById.values().stream()
                    .filter(d -> (d.status() == DeliveryStatus.PENDING || d.status() == DeliveryStatus.RETRYING)
                            && !d.nextAttemptAt().isAfter(now))
                    .sorted(Comparator.comparing(WebhookDeliveryRecord::nextAttemptAt)
                            .thenComparing(WebhookDeliveryRecord::createdAt))
                    .limit(cap)
                    .toList();
            if (due.isEmpty()) {
                return List.of();
            }
            Instant leaseUntil = now.plusMillis(CLAIM_LEASE_MS);
            List<WebhookDeliveryRecord> claimed = new ArrayList<>(due.size());
            Set<String> touchedProjects = new LinkedHashSet<>();
            for (WebhookDeliveryRecord d : due) {
                WebhookDeliveryRecord leased = new WebhookDeliveryRecord(
                        d.deliveryId(),
                        d.webhookId(),
                        d.projectName(),
                        d.eventType(),
                        d.payloadJson(),
                        d.status(),
                        d.attempts(),
                        d.maxAttempts(),
                        leaseUntil,
                        d.lastStatusCode(),
                        d.lastError(),
                        d.createdAt(),
                        now
                );
                deliveriesById.put(leased.deliveryId(), leased);
                claimed.add(leased);
                touchedProjects.add(leased.projectName());
            }
            for (String project : touchedProjects) {
                persistDeliveriesForProject(project);
            }
            return List.copyOf(claimed);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void updateDelivery(WebhookDeliveryRecord delivery) {
        lock.lock();
        try {
            if (!deliveriesById.containsKey(delivery.deliveryId())) {
                return;
            }
            deliveriesById.put(delivery.deliveryId(), delivery);
            pruneProjectDeliveries(delivery.projectName());
            persistDeliveriesForProject(delivery.projectName());
        } finally {
            lock.unlock();
        }
    }

    @Override
    public List<WebhookDeliveryRecord> listDeliveries(String projectName, String webhookId, int limit) {
        lock.lock();
        try {
            int cap = limit <= 0 ? 50 : Math.min(limit, 200);
            boolean filterHook = webhookId != null && !webhookId.isBlank();
            return deliveriesById.values().stream()
                    .filter(d -> projectName.equals(d.projectName()))
                    .filter(d -> !filterHook || webhookId.equals(d.webhookId()))
                    .sorted(Comparator.comparing(WebhookDeliveryRecord::createdAt).reversed()
                            .thenComparing(WebhookDeliveryRecord::deliveryId, Comparator.reverseOrder()))
                    .limit(cap)
                    .toList();
        } finally {
            lock.unlock();
        }
    }

    @Override
    public OutboxCounts outboxCounts() {
        lock.lock();
        try {
            long pending = 0L;
            long dead = 0L;
            for (WebhookDeliveryRecord d : deliveriesById.values()) {
                if (d.status() == DeliveryStatus.PENDING || d.status() == DeliveryStatus.RETRYING) {
                    pending++;
                } else if (d.status() == DeliveryStatus.FAILED) {
                    dead++;
                }
            }
            return new OutboxCounts(pending, dead);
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

    private void loadDeliveries() {
        if (!Files.isDirectory(deliveriesDir)) return;
        try (Stream<Path> files = Files.list(deliveriesDir)) {
            files.filter(p -> Files.isRegularFile(p) && Objects.requireNonNull(p.getFileName()).toString().endsWith(".json"))
                    .forEach(p -> {
                        try {
                            String raw = Files.readString(p, StandardCharsets.UTF_8);
                            for (WebhookDeliveryRecord d : mapper.readValue(raw, DELIVERY_LIST_TYPE)) {
                                if (d != null && d.deliveryId() != null) {
                                    deliveriesById.put(d.deliveryId(), d);
                                }
                            }
                        } catch (Exception e) {
                            log.warn("Could not read webhook deliveries file {}: {}", p, e.getMessage());
                        }
                    });
        } catch (IOException e) {
            log.warn("Could not scan webhook deliveries directory {}: {}", deliveriesDir, e.getMessage());
        }
    }

    private void pruneProjectDeliveries(String projectName) {
        List<WebhookDeliveryRecord> terminal = deliveriesById.values().stream()
                .filter(d -> projectName.equals(d.projectName()))
                .filter(d -> d.status() == DeliveryStatus.DELIVERED || d.status() == DeliveryStatus.FAILED)
                .sorted(Comparator.comparing(WebhookDeliveryRecord::createdAt))
                .toList();
        int excess = terminal.size() - MAX_TERMINAL_DELIVERIES_PER_PROJECT;
        for (int i = 0; i < excess; i++) {
            deliveriesById.remove(terminal.get(i).deliveryId());
        }
    }

    private void persist() {
        try {
            List<StoredWebhook> toWrite = byId.values().stream()
                    .map(w -> new StoredWebhook(
                            w.webhookId(), w.projectName(), w.targetUrl(),
                            secretCipher.encrypt(w.signingSecret(), aad(w.projectName(), w.webhookId())),
                            w.events(), w.enabled(), w.createdBy(), w.createdAt(), w.updatedAt()))
                    .toList();
            atomicWriteJson(file, new ArrayList<>(toWrite));
        } catch (Exception e) {
            log.warn("Could not persist webhooks file {}: {}", file, e.getMessage());
        }
    }

    private void persistDeliveriesForProject(String projectName) {
        try {
            Path target = projectDeliveriesFile(projectName);
            List<WebhookDeliveryRecord> projectRecords = deliveriesById.values().stream()
                    .filter(d -> projectName.equals(d.projectName()))
                    .sorted(Comparator.comparing(WebhookDeliveryRecord::createdAt))
                    .toList();
            if (projectRecords.isEmpty()) {
                Files.deleteIfExists(target);
                return;
            }
            atomicWriteJson(target, new ArrayList<>(projectRecords));
        } catch (Exception e) {
            log.warn("Could not persist webhook deliveries for {}: {}", projectName, e.getMessage());
        }
    }

    private void atomicWriteJson(Path target, Object payload) throws IOException {
        Files.createDirectories(Objects.requireNonNull(target.getParent()));
        Path tmp = target.resolveSibling(Objects.requireNonNull(target.getFileName()) + ".tmp");
        Files.writeString(tmp, mapper.writerWithDefaultPrettyPrinter()
                .writeValueAsString(payload), StandardCharsets.UTF_8);
        try {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private Path projectDeliveriesFile(String projectName) {
        String safe = projectName.replaceAll("[^A-Za-z0-9._-]", "_");
        if (safe.isBlank() || ".".equals(safe) || "..".equals(safe)) {
            safe = "project";
        }
        Path base = deliveriesDir.toAbsolutePath().normalize();
        Path resolved = base.resolve(safe + ".json").normalize();
        if (!resolved.startsWith(base)) {
            throw new IllegalArgumentException("Invalid project name for webhook deliveries file");
        }
        return resolved;
    }

    private static String aad(String projectName, String webhookId) {
        return "sdg_webhooks:" + projectName + ":" + webhookId;
    }
}
