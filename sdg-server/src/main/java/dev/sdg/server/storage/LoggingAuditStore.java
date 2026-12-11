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
