package dev.sdg.server.storage;

import dev.sdg.core.security.KeyProvider;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Append-only compliance audit store for SDG Studio actions (project saves, restores, deletes,
 * generation runs, Copy &amp; Mask migrations, approvals, retention GC, and RBAC changes).
 */
public interface AuditStore {

    record AuditEvent(
            String eventId,
            Instant occurredAt,
            String actorId,
            String actorEmail,
            String action,
            String projectName,
            String targetEnv,
            Map<String, Object> metadata
    ) {}

    record AuditChainEntry(
            long seqNo,
            String eventId,
            Instant occurredAt,
            String actorId,
            String actorEmail,
            String action,
            String projectName,
            String targetEnv,
            String metadataJson,
            String prevHash,
            String entryHash,
            int ocsfClassUid,
            int severityId,
            String checkpointSig
    ) {}

    record AuditVerificationResult(
            boolean valid,
            long entriesChecked,
            int checkpointsVerified,
            Long latestSeqNo,
            String latestEntryHash,
            Long firstBrokenSeqNo,
            String message,
            Instant verifiedAt
    ) {}

    class AuditPersistenceException extends RuntimeException {
        public AuditPersistenceException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    void record(
            String actorId,
            String actorEmail,
            String action,
            String projectName,
            String targetEnv,
            Map<String, Object> metadata
    );

    default void record(String action, String projectName, Map<String, Object> metadata) {
        record("local-user", "local@sdg.studio", action, projectName, null, metadata);
    }

    List<AuditEvent> listRecent(String projectName, int limit);

    PageResponse<AuditEvent> searchPage(
            Set<String> allowedProjectsOrNullForAll,
            String query,
            String category,
            int page,
            int size
    );

    long countEvents(Set<String> allowedProjectsOrNullForAll);

    default void attachKeyProvider(KeyProvider keyProvider) {}

    default AuditVerificationResult verifyChain() {
        return new AuditVerificationResult(
                true, 0L, 0, null, null, null,
                "Audit hash-chain verification is not supported by this store.", Instant.now());
    }

    default List<AuditChainEntry> listChainEntries(Instant since, int limit) {
        return List.of();
    }
}
