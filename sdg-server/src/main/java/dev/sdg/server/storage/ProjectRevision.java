package dev.sdg.server.storage;

import java.time.Instant;

/**
 * Immutable snapshot of a saved project YAML configuration revision.
 */
public record ProjectRevision(
        String revisionId,
        String projectName,
        int revNo,
        String contentHash,
        String changeSummary,
        String createdBy,
        Instant createdAt,
        String configYaml
) {
    /** Returns a lightweight summary without the full YAML body for fast revision listings. */
    public ProjectRevision withoutYaml() {
        return new ProjectRevision(revisionId, projectName, revNo, contentHash, changeSummary, createdBy, createdAt, null);
    }
}
