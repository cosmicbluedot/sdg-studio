package dev.sdg.server.storage;

import java.time.Duration;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Single-node in-memory {@link DistributedLockStore} used in filesystem storage mode.
 */
public class InMemoryDistributedLockStore implements DistributedLockStore {

    private record Lease(String ownerId, long expiresAtMs) {}

    private final ConcurrentHashMap<String, Lease> locks = new ConcurrentHashMap<>();

    @Override
    public boolean tryAcquire(String lockKey, String ownerId, Duration ttl) {
        long now = System.currentTimeMillis();
        long expires = now + Math.max(1_000L, ttl.toMillis());
        Lease next = new Lease(ownerId, expires);
        Lease result = locks.compute(lockKey, (_, existing) -> {
            if (existing == null || existing.expiresAtMs() <= now || existing.ownerId().equals(ownerId)) {
                return next;
            }
            return existing;
        });
        return result == next;
    }

    @Override
    public void release(String lockKey, String ownerId) {
        locks.computeIfPresent(lockKey, (_, existing) -> existing.ownerId().equals(ownerId) ? null : existing);
    }
}
