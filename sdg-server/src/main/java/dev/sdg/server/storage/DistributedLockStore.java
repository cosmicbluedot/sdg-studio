package dev.sdg.server.storage;

import java.time.Duration;

/**
 * Lightweight lease-based distributed lock contract preventing duplicate background work
 * (such as vending pool replenishment) across horizontally scaled SDG Server replicas.
 */
public interface DistributedLockStore {

    boolean tryAcquire(String lockKey, String ownerId, Duration ttl);

    void release(String lockKey, String ownerId);
}
