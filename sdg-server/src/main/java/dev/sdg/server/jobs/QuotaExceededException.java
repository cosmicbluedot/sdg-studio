package dev.sdg.server.jobs;

/**
 * Thrown when per-project or cluster-wide active run concurrency quotas are saturated.
 * Mapped to HTTP {@code 429 Too Many Requests} with {@code Retry-After: 30}.
 */
public class QuotaExceededException extends RuntimeException {

    public static final int DEFAULT_RETRY_AFTER_SECONDS = 30;

    private final String scope;
    private final String projectName;
    private final int active;
    private final int limit;
    private final int retryAfterSeconds;

    public QuotaExceededException(String scope, String projectName, int active, int limit) {
        this(scope, projectName, active, limit, DEFAULT_RETRY_AFTER_SECONDS);
    }

    public QuotaExceededException(String scope, String projectName, int active, int limit, int retryAfterSeconds) {
        super(buildMessage(scope, projectName, active, limit));
        this.scope = scope;
        this.projectName = projectName;
        this.active = active;
        this.limit = limit;
        this.retryAfterSeconds = Math.max(1, retryAfterSeconds);
    }

    public String scope() { return scope; }
    public String projectName() { return projectName; }
    public int active() { return active; }
    public int limit() { return limit; }
    public int retryAfterSeconds() { return retryAfterSeconds; }

    private static String buildMessage(String scope, String projectName, int active, int limit) {
        if ("project".equals(scope)) {
            return "Project concurrency quota exceeded for '" + projectName
                    + "' (" + active + "/" + limit + " active runs). Retry after 30s.";
        }
        return "Cluster concurrency quota exceeded (" + active + "/" + limit + " active runs). Retry after 30s.";
    }
}
