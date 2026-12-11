package dev.sdg.server.storage;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentLinkedDeque;

/**
 * In-memory ring-buffer + structured SLF4J implementation of {@link AuditStore} for filesystem mode.
 */
public class LoggingAuditStore implements AuditStore {

    private static final Logger log = LoggerFactory.getLogger("SDG_AUDIT");
    private static final int MAX_BUFFER = 500;

    private final Deque<AuditEvent> recent = new ConcurrentLinkedDeque<>();

    @Override
    public void record(
            String actorId,
            String actorEmail,
            String action,
            String projectName,
            String targetEnv,
            Map<String, Object> metadata
    ) {
        AuditEvent ev = new AuditEvent(
                UUID.randomUUID().toString(),
                Instant.now(),
                actorId,
                actorEmail,
                action,
                projectName,
                targetEnv,
                metadata != null ? Map.copyOf(metadata) : Map.of()
        );
        recent.addFirst(ev);
        while (recent.size() > MAX_BUFFER) {
            recent.pollLast();
        }
        log.info("AUDIT action={} project={} actor={} env={} meta={}",
                action, projectName, actorEmail != null ? actorEmail : actorId, targetEnv, ev.metadata());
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
}
