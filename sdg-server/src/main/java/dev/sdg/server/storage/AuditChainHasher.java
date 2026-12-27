package dev.sdg.server.storage;

import dev.sdg.core.security.KeyProvider;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;

/**
 * Computes and verifies SHA-256 hash-chain links and periodic {@link KeyProvider}
 * cryptographic checkpoints for {@code sdg_audit_log}.
 */
public final class AuditChainHasher {

    public static final String GENESIS_PREV_HASH = "0".repeat(64);
    private static final String CHECKPOINT_SCOPE = "audit-chain";

    private AuditChainHasher() {}

    public static String computeEntryHash(
            long seqNo,
            long occurredAtMillis,
            String actorId,
            String actorEmail,
            String action,
            String projectName,
            String targetEnv,
            String metadataJson,
            String prevHash
    ) {
        String canonical = seqNo
                + "|" + occurredAtMillis
                + "|" + nullSafe(actorId)
                + "|" + nullSafe(actorEmail)
                + "|" + nullSafe(action)
                + "|" + nullSafe(projectName)
                + "|" + nullSafe(targetEnv)
                + "|" + nullSafe(metadataJson)
                + "|" + nullSafe(prevHash);
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(canonical.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    public static boolean hashesEqual(String a, String b) {
        if (a == null || b == null) return false;
        return MessageDigest.isEqual(
                a.getBytes(StandardCharsets.UTF_8),
                b.getBytes(StandardCharsets.UTF_8));
    }

    public static String signCheckpoint(KeyProvider keyProvider, long seqNo, String entryHash) {
        if (keyProvider == null || entryHash == null || entryHash.isBlank()) {
            return null;
        }
        KeyProvider.SigningKey active = keyProvider.activeSigningKey(CHECKPOINT_SCOPE);
        byte[] payload = checkpointPayload(seqNo, entryHash);
        byte[] sig = keyProvider.sign(active.kid(), payload);
        return active.kid() + ":" + Base64.getEncoder().encodeToString(sig);
    }

    public static boolean verifyCheckpoint(
            KeyProvider keyProvider,
            long seqNo,
            String entryHash,
            String checkpointSig
    ) {
        if (checkpointSig == null || checkpointSig.isBlank()) {
            return true;
        }
        if (keyProvider == null) {
            return true;
        }
        int colon = checkpointSig.indexOf(':');
        if (colon <= 0 || colon >= checkpointSig.length() - 1) {
            return false;
        }
        String kid = checkpointSig.substring(0, colon);
        String b64 = checkpointSig.substring(colon + 1);
        try {
            byte[] sig = Base64.getDecoder().decode(b64);
            return keyProvider.verify(kid, checkpointPayload(seqNo, entryHash), sig);
        } catch (Exception e) {
            return false;
        }
    }

    public static AuditStore.AuditVerificationResult verifyEntries(
            List<AuditStore.AuditChainEntry> entries,
            KeyProvider keyProvider
    ) {
        if (entries == null || entries.isEmpty()) {
            return new AuditStore.AuditVerificationResult(
                    true, 0L, 0, null, null, null,
                    "Audit hash chain is valid (0 chained entries).",
                    java.time.Instant.now());
        }
        String expectedPrev = GENESIS_PREV_HASH;
        long expectedSeq = 1L;
        int checkpointsVerified = 0;
        Long latestSeq = null;
        String latestHash = null;

        for (AuditStore.AuditChainEntry e : entries) {
            if (e.seqNo() != expectedSeq) {
                return broken(entries.indexOf(e), checkpointsVerified, latestSeq, latestHash, e.seqNo(),
                        "Sequence gap or out-of-order seq_no at " + e.seqNo() + " (expected " + expectedSeq + ").");
            }
            if (!hashesEqual(expectedPrev, e.prevHash())) {
                return broken(entries.indexOf(e), checkpointsVerified, latestSeq, latestHash, e.seqNo(),
                        "Broken prev_hash link at seq_no " + e.seqNo() + ".");
            }
            String recomputed = computeEntryHash(
                    e.seqNo(),
                    e.occurredAt().toEpochMilli(),
                    e.actorId(),
                    e.actorEmail(),
                    e.action(),
                    e.projectName(),
                    e.targetEnv(),
                    e.metadataJson(),
                    e.prevHash()
            );
            if (!hashesEqual(recomputed, e.entryHash())) {
                return broken(entries.indexOf(e), checkpointsVerified, latestSeq, latestHash, e.seqNo(),
                        "Hash mismatch (tampered payload) at seq_no " + e.seqNo() + ".");
            }
            if (e.checkpointSig() != null && !e.checkpointSig().isBlank()) {
                if (!verifyCheckpoint(keyProvider, e.seqNo(), e.entryHash(), e.checkpointSig())) {
                    return broken(entries.indexOf(e), checkpointsVerified, latestSeq, latestHash, e.seqNo(),
                            "Invalid checkpoint signature at seq_no " + e.seqNo() + ".");
                }
                checkpointsVerified++;
            }
            expectedPrev = e.entryHash();
            expectedSeq++;
            latestSeq = e.seqNo();
            latestHash = e.entryHash();
        }
        return new AuditStore.AuditVerificationResult(
                true,
                entries.size(),
                checkpointsVerified,
                latestSeq,
                latestHash,
                null,
                "Audit hash chain verified (" + entries.size() + " entries, "
                        + checkpointsVerified + " checkpoints).",
                java.time.Instant.now());
    }

    private static AuditStore.AuditVerificationResult broken(
            long checkedSoFar,
            int checkpointsVerified,
            Long latestSeq,
            String latestHash,
            long brokenSeq,
            String message
    ) {
        return new AuditStore.AuditVerificationResult(
                false,
                checkedSoFar,
                checkpointsVerified,
                latestSeq,
                latestHash,
                brokenSeq,
                message,
                java.time.Instant.now());
    }

    private static byte[] checkpointPayload(long seqNo, String entryHash) {
        return ("sdg-audit-checkpoint-v1|" + seqNo + "|" + entryHash).getBytes(StandardCharsets.UTF_8);
    }

    private static String nullSafe(String s) {
        return s == null ? "" : s;
    }
}
