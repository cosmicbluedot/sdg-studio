package dev.sdg.core.generator;

/**
 * Thrown cooperatively when a generation or Copy &amp; Mask run is cancelled by a caller.
 */
public final class RunCancelledException extends RuntimeException {

    public RunCancelledException() {
        super("Run cancelled");
    }

    public RunCancelledException(String message) {
        super(message);
    }
}
