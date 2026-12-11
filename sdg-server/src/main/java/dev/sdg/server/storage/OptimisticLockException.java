package dev.sdg.server.storage;

/**
 * Thrown when a client attempts to overwrite a project configuration using a stale version / ETag.
 * Mapped to HTTP 409 Conflict by {@code GlobalExceptionHandler}.
 */
public class OptimisticLockException extends RuntimeException {

    private final String projectName;
    private final int expectedVersion;
    private final int currentVersion;

    public OptimisticLockException(String projectName, int expectedVersion, int currentVersion) {
        super("Project '" + projectName + "' was updated concurrently (expected v" + expectedVersion
                + ", current is v" + currentVersion + "). Reload the latest version before saving.");
        this.projectName = projectName;
        this.expectedVersion = expectedVersion;
        this.currentVersion = currentVersion;
    }

    public String projectName() { return projectName; }
    public int expectedVersion() { return expectedVersion; }
    public int currentVersion() { return currentVersion; }
}
