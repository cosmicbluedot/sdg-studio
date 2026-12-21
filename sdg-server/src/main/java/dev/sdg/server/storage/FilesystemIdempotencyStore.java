package dev.sdg.server.storage;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Local-filesystem implementation of {@link IdempotencyStore} persisted under
 * {@code <runsDir>/_idempotency/entries.json} so replay keys survive restarts in filesystem mode.
 */
public class FilesystemIdempotencyStore implements IdempotencyStore {

    private static final Logger log = LoggerFactory.getLogger(FilesystemIdempotencyStore.class);
    private static final int MAX_ENTRIES = 2_048;
    private static final TypeReference<List<StoredResponse>> LIST_TYPE = new TypeReference<>() {};

    private final Path file;
    private final ReentrantLock lock = new ReentrantLock();
    private final Map<String, StoredResponse> entries = new LinkedHashMap<>();
    private final JsonMapper mapper = JsonMapper.builder()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
            .build();

    public FilesystemIdempotencyStore(FilesystemArtifactStore artifactStore) {
        this.file = artifactStore.runsRoot().resolve("_idempotency").resolve("entries.json");
        load();
    }

    @Override
    public Optional<StoredResponse> find(String scope, String key) {
        String s = IdempotencyStore.normalizeScope(scope);
        String k = IdempotencyStore.normalizeKey(key);
        if (k == null) return Optional.empty();
        Instant now = Instant.now();
        lock.lock();
        try {
            String composite = s + "\0" + k;
            StoredResponse existing = entries.get(composite);
            if (existing == null) return Optional.empty();
            if (!existing.expiresAt().isAfter(now)) {
                entries.remove(composite);
                return Optional.empty();
            }
            return Optional.of(existing);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void save(String scope, String key, String requestHash, int statusCode, String responseJson, Duration ttl) {
        String s = IdempotencyStore.normalizeScope(scope);
        String k = IdempotencyStore.normalizeKey(key);
        if (k == null) return;
        Instant now = Instant.now();
        Instant expires = now.plus(ttl.toMillis() < 1_000L ? Duration.ofSeconds(1) : ttl);
        lock.lock();
        try {
            String composite = s + "\0" + k;
            StoredResponse existing = entries.get(composite);
            if (existing != null && existing.expiresAt().isAfter(now)) {
                return;
            }
            entries.entrySet().removeIf(e -> !e.getValue().expiresAt().isAfter(now));
            while (entries.size() >= MAX_ENTRIES) {
                String oldest = entries.keySet().iterator().next();
                entries.remove(oldest);
            }
            entries.put(composite, new StoredResponse(s, k, requestHash, statusCode, responseJson, now, expires));
            flush();
        } finally {
            lock.unlock();
        }
    }

    @Override
    public int purgeExpired(Instant now) {
        lock.lock();
        try {
            int before = entries.size();
            entries.entrySet().removeIf(e -> !e.getValue().expiresAt().isAfter(now));
            int removed = before - entries.size();
            if (removed > 0) flush();
            return removed;
        } finally {
            lock.unlock();
        }
    }

    private void load() {
        if (!Files.isRegularFile(file)) return;
        try {
            List<StoredResponse> list = mapper.readValue(Files.readString(file, StandardCharsets.UTF_8), LIST_TYPE);
            Instant now = Instant.now();
            if (list != null) {
                for (StoredResponse r : list) {
                    if (r != null && r.expiresAt() != null && r.expiresAt().isAfter(now)) {
                        entries.put(r.scope() + "\0" + r.key(), r);
                    }
                }
            }
        } catch (Exception e) {
            log.warn("Could not load filesystem idempotency cache {}: {}", file, e.getMessage());
        }
    }

    private void flush() {
        try {
            Files.createDirectories(Objects.requireNonNull(file.getParent()));
            Path tmp = file.resolveSibling("entries.json.tmp");
            Files.writeString(tmp, mapper.writeValueAsString(new ArrayList<>(entries.values())), StandardCharsets.UTF_8);
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (Exception e) {
            log.warn("Could not flush filesystem idempotency cache {}: {}", file, e.getMessage());
        }
    }
}
