package dev.sdg.server.storage;

import dev.sdg.core.security.KeyProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.locks.ReentrantLock;

/**
 * In-memory ring-buffer + hash-chained + structured SLF4J implementation of {@link AuditStore}
 * for filesystem storage mode.
 */
public class LoggingAuditStore implements AuditStore {

    private static final Logger log = LoggerFactory.getLogger("SDG_AUDIT");
    private static final int MAX_BUFFER = 500;

    private final Deque<AuditEvent> recent = new ConcurrentLinkedDeque<>();
    private final Deque<AuditChainEntry> chained = new ConcurrentLinkedDeque<>();
    private final ReentrantLock chainLock = new ReentrantLock();
    private final JsonMapper json = JsonMapper.builder().build();
    private final int checkpointInterval;
    private volatile KeyProvider keyProvider;
    private long seqCounter = 0L;
    private String lastHash = AuditChainHasher.GENESIS_PREV_HASH;

    public LoggingAuditStore() {
        this(100);
    }

    public LoggingAuditStore(int checkpointInterval) {
        this.checkpointInterval = Math.max(0, checkpointInterval);
    }

    @Override
    public void attachKeyProvider(KeyProvider keyProvider) {
        this.keyProvider = keyProvider;
    }

    @Override
    public void record(
            String actorId,
            String actorEmail,
            String action,
            String projectName,
            String targetEnv,
            Map<String, Object> metadata
    ) {
        String eventId = UUID.randomUUID().toString();
        Instant now = Instant.now();
        long occurredMs = now.toEpochMilli();
        Map<String, Object> safeMeta = metadata != null ? Map.copyOf(metadata) : Map.of();
        String metaJson = safeMeta.isEmpty() ? null : json.writeValueAsString(safeMeta);

        AuditEvent ev = new AuditEvent(
                eventId, now, actorId, actorEmail, action, projectName, targetEnv, safeMeta);

        chainLock.lock();
        try {
            long nextSeq = ++seqCounter;
            String prevHash = lastHash;
            String entryHash = AuditChainHasher.computeEntryHash(
                    nextSeq, occurredMs, actorId, actorEmail, action, projectName, targetEnv, metaJson, prevHash);
            KeyProvider kp = this.keyProvider;
            String checkpointSig = (kp != null && checkpointInterval > 0 && nextSeq % checkpointInterval == 0)
                    ? AuditChainHasher.signCheckpoint(kp, nextSeq, entryHash)
                    : null;
            lastHash = entryHash;

            AuditChainEntry entry = new AuditChainEntry(
                    nextSeq, eventId, now, actorId, actorEmail, action, projectName, targetEnv,
                    metaJson, prevHash, entryHash,
                    AuditSiemFormatter.ocsfClassUid(action),
                    AuditSiemFormatter.severityId(action),
                    checkpointSig);
            chained.addLast(entry);
            while (chained.size() > MAX_BUFFER) {
                chained.pollFirst();
            }

            recent.addFirst(ev);
            while (recent.size() > MAX_BUFFER) {
                recent.pollLast();
            }
        } finally {
            chainLock.unlock();
        }
        log.info("AUDIT action={} project={} actor={} env={} meta={}",
                action, projectName, actorEmail != null ? actorEmail : actorId, targetEnv, safeMeta);
    }

    @Override
    public AuditVerificationResult verifyChain() {
        List<AuditChainEntry> snapshot;
        chainLock.lock();
        try {
            snapshot = List.copyOf(chained);
        } finally {
            chainLock.unlock();
        }
        if (snapshot.isEmpty() || snapshot.getFirst().seqNo() == 1L) {
            return AuditChainHasher.verifyEntries(snapshot, keyProvider);
        }
        // Ring buffer wrapped past MAX_BUFFER; verify contiguous tail from first retained entry
        String prev = snapshot.getFirst().prevHash();
        long expectedSeq = snapshot.getFirst().seqNo();
        int checkpoints = 0;
        for (AuditChainEntry e : snapshot) {
            if (e.seqNo() != expectedSeq || !AuditChainHasher.hashesEqual(prev, e.prevHash())) {
                return new AuditVerificationResult(false, snapshot.size(), checkpoints,
                        snapshot.getLast().seqNo(), snapshot.getLast().entryHash(), e.seqNo(),
                        "Broken chain in ring buffer at seq_no " + e.seqNo(), Instant.now());
            }
            String recomputed = AuditChainHasher.computeEntryHash(
                    e.seqNo(), e.occurredAt().toEpochMilli(), e.actorId(), e.actorEmail(),
                    e.action(), e.projectName(), e.targetEnv(), e.metadataJson(), e.prevHash());
            if (!AuditChainHasher.hashesEqual(recomputed, e.entryHash())) {
                return new AuditVerificationResult(false, snapshot.size(), checkpoints,
                        snapshot.getLast().seqNo(), snapshot.getLast().entryHash(), e.seqNo(),
                        "Hash mismatch at seq_no " + e.seqNo(), Instant.now());
            }
            if (e.checkpointSig() != null && !e.checkpointSig().isBlank()) {
                if (!AuditChainHasher.verifyCheckpoint(keyProvider, e.seqNo(), e.entryHash(), e.checkpointSig())) {
                    return new AuditVerificationResult(false, snapshot.size(), checkpoints,
                            snapshot.getLast().seqNo(), snapshot.getLast().entryHash(), e.seqNo(),
                            "Invalid checkpoint signature at seq_no " + e.seqNo(), Instant.now());
                }
                checkpoints++;
            }
            prev = e.entryHash();
            expectedSeq++;
        }
        return new AuditVerificationResult(
                true, snapshot.size(), checkpoints,
                snapshot.getLast().seqNo(), snapshot.getLast().entryHash(), null,
                "Audit hash chain verified (" + snapshot.size() + " entries, " + checkpoints + " checkpoints).",
                Instant.now());
    }

    @Override
    public List<AuditChainEntry> listChainEntries(Instant since, int limit) {
        int cap = Math.max(1, Math.min(limit, MAX_BUFFER));
        List<AuditChainEntry> snapshot;
        chainLock.lock();
        try {
            snapshot = List.copyOf(chained);
        } finally {
            chainLock.unlock();
        }
        return snapshot.stream()
                .filter(e -> since == null || !e.occurredAt().isBefore(since))
                .limit(cap)
                .toList();
    }

    @Override
    public List<AuditEvent> listRecent(String projectName, int limit) {
        int cap = Math.max(1, Math.min(limit, MAX_BUFFER));
        return recent.stream()
                .filter(e -> projectName == null || projectName.isBlank()
                        || projectName.equalsIgnoreCase(e.projectName()))
                .limit(cap)
                .toList();
    }

    @Override
    public PageResponse<AuditEvent> searchPage(
            Set<String> allowedProjectsOrNullForAll,
            String query,
            String category,
            int page,
            int size
    ) {
        String q = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        String cat = category == null ? "ALL" : category.trim().toUpperCase(Locale.ROOT);
        List<AuditEvent> filtered = recent.stream()
                .filter(e -> allowedProjectsOrNullForAll == null
                        || (e.projectName() != null && allowedProjectsOrNullForAll.contains(e.projectName())))
                .filter(e -> q.isEmpty()
                        || (e.action() != null && e.action().toLowerCase(Locale.ROOT).contains(q))
                        || (e.projectName() != null && e.projectName().toLowerCase(Locale.ROOT).contains(q))
                        || (e.actorEmail() != null && e.actorEmail().toLowerCase(Locale.ROOT).contains(q)))
                .filter(e -> matchesCategory(e.action(), cat))
                .toList();
        return PageResponse.sliceList(filtered, page, size);
    }

    @Override
    public long countEvents(Set<String> allowedProjectsOrNullForAll) {
        if (allowedProjectsOrNullForAll == null) return recent.size();
        return recent.stream()
                .filter(e -> e.projectName() != null && allowedProjectsOrNullForAll.contains(e.projectName()))
                .count();
    }

    private static boolean matchesCategory(String action, String cat) {
        if ("ALL".equals(cat) || action == null) return true;
        String up = action.toUpperCase(Locale.ROOT);
        return switch (cat) {
            case "SECURITY" -> up.contains("DENIED") || up.contains("VIOLATION") || up.contains("TOKEN");
            case "RBAC" -> up.contains("MEMBER") || up.contains("TEAM") || up.contains("APP_ADMIN");
            case "PROJECT" -> up.startsWith("PROJECT_") || up.contains("RUN") || up.contains("MASK");
            default -> true;
        };
    }
}
